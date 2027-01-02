//! Capture native model selections under the shared revision gate and load outside it.

use std::path::{Path, PathBuf};

use jni::objects::{JClass, JObject, JString};
use jni::JNIEnv;

use crate::assets;

use super::{
    automatic_threads, install_engine, reuse_or_load, take_stale_model, verify_carried_selection,
    with_selection_gate, AndroidSelectionGate, Engine, LanguageDetector, LoadStatus, ModelSource,
    SpeechModel, Weights, CANARY_FLASH_LANGUAGE_REQUIRED,
};

/// File in filesDir naming the imported GGUF (a file under `models/`) to use
/// instead of the bundled model. Absent or empty = bundled model.
const ACTIVE_MODEL_FILE: &str = "active_model";
/// File in filesDir with an optional language hint — a locale like `en-US`
/// or `auto`. Absent or empty = let the model autodetect.
const MODEL_LANGUAGE_FILE: &str = "model_language";
/// File in filesDir listing the languages the user speaks (`en,de`). With two or more and the
/// language-ID model installed, each recognition run detects among exactly those languages and
/// uses the winner as its hint. Otherwise only `model_language` applies.
const MODEL_LANGUAGES_FILE: &str = "model_languages";
/// Marker file in filesDir: when present, models that support translation
/// (e.g. Whisper) translate speech to English instead of transcribing it.
/// Ignored by models without translation support.
const MODEL_TRANSLATE_FILE: &str = "model_translate";
/// Optional file in filesDir with the CPU thread count for inference.
/// Absent/invalid/0 = default (all cores).
const MODEL_THREADS_FILE: &str = "model_threads";

/// Reads a single-value config file (trimmed); `None` if absent or empty.
fn read_config(path: &Path) -> Option<String> {
    let s = std::fs::read_to_string(path).ok()?;
    let s = s.trim();
    if s.is_empty() {
        None
    } else {
        Some(s.to_string())
    }
}

/// Finds other installed `.tzf.gz` language packs in `models/`, sorted deterministically by name.
fn discover_companion_packs(files_dir: &Path, active_path: &Path) -> Vec<(PathBuf, Vec<String>)> {
    let Ok(entries) = std::fs::read_dir(files_dir.join("models")) else {
        return Vec::new();
    };
    let mut found: Vec<(String, PathBuf, Vec<String>)> = entries
        .filter_map(|entry| entry.ok())
        .filter_map(|entry| {
            let path = entry.path();
            if path == active_path || !path.is_file() || !crate::tiny_asr::is_pack(&path) {
                return None;
            }
            let name = path.file_name()?.to_str()?.to_string();
            let langs = crate::language_selection::pack_filename_languages(&name);
            if langs.is_empty() {
                return None;
            }
            Some((name, path, langs))
        })
        .collect();
    found.sort_by(|a, b| a.0.cmp(&b.0));
    found.into_iter().map(|(_, path, langs)| (path, langs)).collect()
}

pub(super) struct PackInventory {
    pub(super) companions: Vec<(PathBuf, Vec<String>)>,
    pub(super) detectors: Vec<(DetectorKind, PathBuf)>,
    pub(super) exact: bool,
}

impl PackInventory {
    pub(super) fn discover(files_dir: &Path, active: &Path, languages: &[String]) -> Self {
        Self {
            companions: if languages.len() >= 2 {
                discover_companion_packs(files_dir, active)
            } else {
                Vec::new()
            },
            detectors: detector_candidates(files_dir, true),
            exact: false,
        }
    }
}

pub(super) fn same_language_order(actual: &[String], expected: &[String]) -> bool {
    use crate::language_selection::recognition_code;
    actual.len() == expected.len() && actual.iter().zip(expected).all(|(got, wanted)| {
        recognition_code(got) == recognition_code(wanted)
    })
}

/// The Android adapter must use the same short lock that writers use, in both
/// the capture and publish phases. It calls `apply` only with the current
/// revision equal to `expected`, and returns after releasing the lock.
pub(super) trait SelectionRevisionGate {
    fn with_current<T>(
        &mut self,
        expected: u64,
        apply: impl FnOnce() -> T,
    ) -> Result<Option<T>, String>;
}

/// A prepared selection is authoritative only for its committed revision.
/// Capture under the Java selection lock. Read weights outside it.
struct TinyAsrLoadSnapshot {
    revision: u64,
    files_dir: PathBuf,
    languages: Vec<String>,
    pins: PinnedPackSelection,
}

struct PinnedPackSelection {
    primary: PinnedPackInput,
    companions: Vec<PinnedCompanion>,
    detector: Option<(DetectorKind, PinnedPackInput)>,
}

struct PinnedCompanion {
    input: PinnedPackInput,
    languages: Vec<String>,
}

impl PinnedPackSelection {
    /// Loader paths are derived from descriptors owned by this selection.
    fn inventory(&self) -> PackInventory {
        PackInventory {
            companions: self.companions.iter()
                .map(|pack| (pack.input.load_path(), pack.languages.clone()))
                .collect(),
            detectors: self.detector.iter()
                .map(|(kind, input)| (*kind, input.load_path()))
                .collect(),
            exact: true,
        }
    }

    fn still_current(&self) -> bool {
        std::iter::once(&self.primary)
            .chain(self.companions.iter().map(|pack| &pack.input))
            .chain(self.detector.iter().map(|(_, input)| input))
            .all(|input| input.identity.matches(&input.path))
    }
}

struct PinnedPackInput {
    path: PathBuf,
    file: std::fs::File,
    identity: crate::granite_acoustic::Identity,
}

impl PinnedPackInput {
    fn open(path: PathBuf) -> std::io::Result<Self> {
        let file = std::fs::File::open(&path)?;
        let metadata = file.metadata()?;
        if !metadata.is_file() {
            return Err(std::io::ErrorKind::InvalidInput.into());
        }
        let identity = crate::granite_acoustic::Identity::new(metadata);
        Ok(Self { path, file, identity })
    }

    // Both native loaders accept paths. This path remains bound to the file
    // opened under the gate, including while a writer renames the installed path.
    fn load_path(&self) -> PathBuf {
        use std::os::fd::AsRawFd;
        PathBuf::from(format!("/proc/self/fd/{}", self.file.as_raw_fd()))
    }
}

struct TinyAsrSelection {
    languages: Vec<String>,
    packs: Vec<SelectedPack>,
    detector: Option<DetectorKind>,
}

struct SelectedPack {
    name: String,
    languages: Vec<String>,
}

impl SelectedPack {
    fn installed_path(&self, files_dir: &Path) -> PathBuf {
        files_dir.join("models").join(&self.name)
    }
}

impl TinyAsrSelection {
    /// Read the journaled strict selection against the markers and revision
    /// already read under the gate. The format is the publisher's five-line
    /// `tinyasr_active_selection` record. Carry it across unrelated revisions
    /// only when the markers still agree and every named file has its receipt.
    fn parse(
        record: &str,
        committed_revision: u64,
        active: &str,
        allowed: &[String],
        verify_carried: impl FnOnce(&[&str], &str) -> Result<bool, String>,
    ) -> Result<Option<Self>, String> {
        use crate::language_selection::{pack_filename_languages, parse_allowed, MAX_LOADED_PACKS};

        let invalid = || "Invalid TinyASR selection".to_string();
        if record.len() as u64 > MAX_SELECTION_RECORD_BYTES {
            return Err(invalid());
        }
        let body = record.strip_suffix('\n').ok_or_else(invalid)?;
        let mut lines = body.split('\n');
        let (Some("1"), Some(revision), Some(language_list), Some(packs), Some(detector), None) =
            (lines.next(), lines.next(), lines.next(), lines.next(), lines.next(), lines.next())
        else {
            return Err(invalid());
        };
        let parsed_revision = revision.parse::<u64>().map_err(|_| invalid())?;
        if parsed_revision == 0 || parsed_revision > committed_revision
            || parsed_revision.to_string() != revision
        {
            return Err(invalid());
        }
        let languages = parse_allowed(language_list);
        if languages.is_empty() || languages.join(",") != language_list {
            return Err(invalid());
        }
        let pack_names: Vec<_> = packs.split(',').collect();
        if pack_names.len() > MAX_LOADED_PACKS
            || pack_names.iter().enumerate().any(|(i, name)| pack_names[..i].contains(name))
        {
            return Err(invalid());
        }
        let mut packs = Vec::new();
        for name in &pack_names {
            let codes = pack_filename_languages(name);
            if codes.is_empty() {
                return Err(invalid());
            }
            packs.push(SelectedPack { name: name.to_string(), languages: codes });
        }
        let detector_kind = match (detector, languages.len()) {
            ("", 1) => None,
            (name, n) if n >= 2 => Some(
                DetectorKind::PREFERENCE.into_iter()
                    .find(|kind| kind.file_name() == name)
                    .ok_or_else(invalid)?,
            ),
            _ => return Err(invalid()),
        };
        if pack_names[0] != active || languages != allowed {
            if parsed_revision < committed_revision {
                return Ok(None);
            }
            return Err(invalid());
        }
        // Only a later revision can represent an intentional deletion.
        if parsed_revision < committed_revision && !verify_carried(&pack_names, detector)? {
            return Ok(None);
        }
        Ok(Some(Self { languages, packs, detector: detector_kind }))
    }

    fn pin(self, files_dir: &Path, revision: u64) -> Result<TinyAsrLoadSnapshot, String> {
        let open = |path| PinnedPackInput::open(path).map_err(|_| unavailable_input());
        let mut packs = self.packs.into_iter();
        let primary = packs.next().expect("nonempty parsed selection");
        let primary = open(primary.installed_path(files_dir))?;
        let mut companions = Vec::new();
        for pack in packs {
            let input = open(pack.installed_path(files_dir))?;
            companions.push(PinnedCompanion { input, languages: pack.languages });
        }
        let detector = self.detector
            .map(|kind| open(kind.installed_path(files_dir)).map(|input| (kind, input)))
            .transpose()?;
        Ok(TinyAsrLoadSnapshot {
            revision,
            files_dir: files_dir.to_path_buf(),
            languages: self.languages,
            pins: PinnedPackSelection { primary, companions, detector },
        })
    }

    /// Ordered committed basenames for provider readiness. Only the installed
    /// paths are checked here; the runtime opens and validates the model data.
    fn installed_names(self, files_dir: &Path) -> Option<Vec<String>> {
        let mut names = Vec::with_capacity(self.packs.len() + 1);
        for pack in self.packs {
            if !pack.installed_path(files_dir).is_file() {
                return None;
            }
            names.push(pack.name);
        }
        let detector = match self.detector {
            Some(kind) if kind.installed_path(files_dir).is_file() => kind.file_name(),
            Some(_) => return None,
            None => "",
        };
        names.push(detector.to_string());
        Some(names)
    }
}

fn unavailable_input() -> String {
    "A selected TinyASR file is unavailable".to_string()
}

impl TinyAsrLoadSnapshot {
    /// Returns the Ready status only after installation under the shared gate.
    /// A discarded success or error yields `None` and leaves the current engine
    /// intact. The caller can recapture when the app is ready to try again.
    fn load_and_publish(
        self,
        translate: bool,
        threads: Option<i32>,
        previous: Option<SpeechModel>,
        gate: &mut impl SelectionRevisionGate,
    ) -> Result<Option<&'static str>, String> {
        let Self { revision, files_dir, languages, pins } = self;
        let primary = &pins.primary;
        let speech_model = reuse_or_load(
            previous,
            |model| model.source.matches_identity(&primary.path, &primary.identity),
            || {
                let weights = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    crate::tiny_asr::Model::open(&primary.load_path())
                })).map_err(|_| "model loader rejected this file".to_string())??;
                Ok::<_, String>(SpeechModel {
                    source: ModelSource { path: primary.path.clone(), identity: Some(primary.identity.clone()) },
                    weights: Weights::TinyAsr(weights),
                })
            },
        );
        let candidate = speech_model.and_then(|model| Engine::load_pack(
            model, None, &languages, translate, threads.unwrap_or_else(|| automatic_threads(2)), files_dir,
            pins.inventory(),
        ));
        let installed = publish_if_current(revision, || pins.still_current(), candidate, gate, |engine| {
            (engine.ready_status, install_engine(engine, revision))
        })?;
        // Dropping the previous engine may free large weights. Do it after the gate is released.
        Ok(installed.map(|(status, _previous)| status))
    }
}

/// The uninstalled candidate stays outside the lock if the revision or any
/// captured file identity changed, including a companion under the same name.
fn publish_if_current<T, U>(
    revision: u64,
    inputs_current: impl FnOnce() -> bool,
    candidate: Result<T, String>,
    gate: &mut impl SelectionRevisionGate,
    install: impl FnOnce(T) -> U,
) -> Result<Option<U>, String> {
    let mut candidate = Some(candidate);
    let outcome = gate.with_current(revision, || {
        if !inputs_current() {
            return Ok(None);
        }
        candidate.take().expect("one publication attempt").map(|model| Some(install(model)))
    })?;
    Ok(outcome.transpose()?.flatten())
}

/// Opens the companions that `plan` routes languages to, as `(language, 0 = active pack, else 1 + companion)`.
/// A companion that fails to open is left out and the plan is made again: another pack may have its languages.
pub(super) fn open_companions<M>(
    mut installed: Vec<(PathBuf, Vec<String>)>,
    plan: impl Fn(&[(PathBuf, Vec<String>)]) -> Result<Vec<(String, Option<PathBuf>)>, &'static str>,
    open: impl Fn(&Path, &[String]) -> Result<M, String>,
) -> Result<(Vec<M>, Vec<(String, usize)>), String> {
    let mut opened: Vec<(PathBuf, M)> = Vec::new();
    loop {
        let planned = plan(&installed)?;
        let wanted = |path: &Path| planned.iter().any(|(_, owner)| owner.as_deref() == Some(path));
        opened.retain(|(path, _)| wanted(path));
        let next = installed.iter().position(|(path, _)| wanted(path) && !opened.iter().any(|(p, _)| p == path));
        let Some(next) = next else {
            let routes = planned.iter().map(|(language, owner)| {
                let companion = owner.as_ref().and_then(|path| opened.iter().position(|(p, _)| p == path));
                (language.clone(), companion.map_or(0, |index| index + 1))
            }).collect();
            return Ok((opened.into_iter().map(|(_, model)| model).collect(), routes));
        };
        let (path, languages) = &installed[next];
        match open(path, languages) {
            Ok(model) => opened.push((path.clone(), model)),
            Err(e) => {
                log::warn!("skipping companion pack {}: {}", path.display(), e);
                installed.remove(next);
            }
        }
    }
}

/// A multi-language choice requires a usable detector; failure must not silently enable
/// unrestricted recognition. TinyASR packs prefer the compact `tinylid.bin.gz` detector and
/// fall back to the GGUF detector when already installed. Other models use only the GGUF one,
/// as `SpokenLanguages.detectorInstalled` tells the user.
#[derive(Clone, Copy)]
pub(super) enum DetectorKind { TinyLid, Gguf }

impl DetectorKind {
    const PREFERENCE: [Self; 2] = [Self::TinyLid, Self::Gguf];

    fn file_name(self) -> &'static str {
        match self {
            Self::TinyLid => "tinylid.bin.gz",
            Self::Gguf => "lang-id-voxlingua107-ecapa-Q8_0.gguf",
        }
    }

    fn installed_path(self, files_dir: &Path) -> PathBuf {
        files_dir.join("aux-models").join(self.file_name())
    }
}

pub(super) fn detector_candidates(files_dir: &Path, language_pack: bool) -> Vec<(DetectorKind, PathBuf)> {
    let kinds = if language_pack { &DetectorKind::PREFERENCE[..] } else { &[DetectorKind::Gguf] };
    kinds.iter().map(|kind| (*kind, kind.installed_path(files_dir))).collect()
}

pub(super) fn open_detector(
    candidates: Vec<(DetectorKind, PathBuf)>,
    languages: &[String],
    threads: i32,
    exact: bool,
) -> Result<Option<LanguageDetector>, String> {
    if languages.len() < 2 {
        return Ok(None);
    }
    let mut any_present = false;
    for (kind, path) in candidates {
        if !path.is_file() {
            continue;
        }
        any_present = true;
        let opened = match kind {
            DetectorKind::TinyLid => LanguageDetector::open_tiny_lid(&path, languages, threads),
            DetectorKind::Gguf => LanguageDetector::open_transcribe_cpp(&path, languages, threads, exact),
        };
        match opened {
            Ok(detector) => return Ok(Some(detector)),
            Err(e) => log::warn!("language detector {} unavailable: {}", path.display(), e),
        }
    }
    if !any_present {
        return Err("Download the language detector or choose a single language".to_string());
    }
    Err("Language detector unavailable; download it again or choose one language".to_string())
}

const ACTIVE_TINY_ASR_SELECTION: &str = "tinyasr_active_selection";
const MAX_SELECTION_RECORD_BYTES: u64 = 1024;

struct LoadConfiguration {
    active: Option<String>,
    hint: Option<String>,
    languages: Vec<String>,
    translate: bool,
    threads: Option<i32>,
    exact: Option<TinyAsrSelection>,
}

impl LoadConfiguration {
    fn capture(
        files_dir: &Path, revision: u64,
        verify_carried: impl FnOnce(&[&str], &str) -> Result<bool, String>,
    ) -> Result<Self, String> {
        use std::io::Read;
        let active = read_config(&files_dir.join(ACTIVE_MODEL_FILE));
        let hint = read_config(&files_dir.join(MODEL_LANGUAGE_FILE))
            .filter(|hint| !hint.eq_ignore_ascii_case("auto"));
        let language_list = read_config(&files_dir.join(MODEL_LANGUAGES_FILE));
        let languages = language_list.as_deref()
            .map(crate::language_selection::parse_allowed)
            .unwrap_or_default();
        let exact = match std::fs::File::open(files_dir.join(ACTIVE_TINY_ASR_SELECTION)) {
            Ok(file) => {
                let mut record = String::new();
                file.take(MAX_SELECTION_RECORD_BYTES + 1).read_to_string(&mut record)
                    .map_err(|_| "Cannot read TinyASR selection".to_string())?;
                let strict_languages = match (language_list.as_ref(), hint.as_ref()) {
                    (None, Some(fixed)) => std::slice::from_ref(fixed),
                    _ => &languages,
                };
                TinyAsrSelection::parse(
                    &record, revision, active.as_deref().unwrap_or(""), strict_languages, verify_carried,
                )?
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
            Err(_) => return Err("Cannot read TinyASR selection".to_string()),
        };

        Ok(Self {
            active,
            hint,
            languages,
            translate: files_dir.join(MODEL_TRANSLATE_FILE).exists(),
            threads: read_config(&files_dir.join(MODEL_THREADS_FILE))
                .and_then(|value| value.parse::<i32>().ok())
                .filter(|&threads| threads > 0),
            exact,
        })
    }

    fn load_legacy(
        &self, env: &mut JNIEnv, target: &JObject, files_dir: &Path,
        mut previous: Option<SpeechModel>, report_status: LoadStatus,
    ) -> Result<Engine, String> {
        if let Some(name) = &self.active {
            let path = files_dir.join("models").join(name);
            report_status(env, target, &format!("Loading model {name}..."));
            match Engine::load(
                &path, self.hint.clone(), &self.languages, self.translate, self.threads,
                files_dir.to_path_buf(), previous.take(),
            ) {
                Ok(engine) => return Ok(engine),
                Err(error) => {
                    log::error!("Imported model {} failed to load: {}", path.display(), error);
                    if self.languages.len() >= 2 || error == CANARY_FLASH_LANGUAGE_REQUIRED
                        || crate::tiny_asr::is_pack(&path)
                    {
                        return Err(error);
                    }
                    report_status(env, target, &format!(
                        "Error loading {name}: {error} — using built-in model"
                    ));
                }
            }
        }

        report_status(env, target, "Checking assets...");
        let path = assets::extract_builtin_model(env, target).map_err(|error| {
            if error.to_string() == assets::MISSING_BUNDLED_MODEL_ERROR {
                "No speech model installed. Open the app to download one.".to_string()
            } else {
                format!("Asset error: {error}")
            }
        })?;
        report_status(env, target, "Loading model...");
        match Engine::load(
            &path, self.hint.clone(), &self.languages, self.translate, self.threads,
            files_dir.to_path_buf(), previous,
        ) {
            Ok(engine) => Ok(engine),
            Err(error) => {
                assets::invalidate_builtin_model(&path);
                Err(format!("Model error: {error}"))
            }
        }
    }
}

fn installed_tiny_asr_routes(
    files_dir: &Path,
    revision: u64,
    verify_carried: impl FnOnce(&[&str], &str) -> Result<bool, String>,
) -> Result<Option<Vec<String>>, String> {
    // Missing files in a valid selection are an actionable setup state. An
    // absent selection still allows legacy discovery, and invalid records fail.
    Ok(LoadConfiguration::capture(files_dir, revision, verify_carried)?
        .exact
        .map(|selection| selection.installed_names(files_dir).unwrap_or_default()))
}

/// The caller already owns this Java guard. Do not enter the gate again.
#[no_mangle]
pub extern "system" fn Java_dev_notune_transcribe_NativeSelectionBridge_readTinyAsrRoutes(
    mut env: JNIEnv, _class: JClass, directory: JString, guard: JObject,
) -> jni::sys::jobjectArray {
    let result = (|| -> Result<jni::sys::jobjectArray, String> {
        let directory: String = env.get_string(&directory).map_err(|error| error.to_string())?.into();
        let revision = env.get_field(&guard, "revision", "J")
            .and_then(|value| value.j()).map_err(|error| error.to_string())?;
        let revision = u64::try_from(revision).map_err(|_| "Invalid model selection revision".to_string())?;
        let names = installed_tiny_asr_routes(Path::new(&directory), revision, |packs, detector| {
            verify_carried_selection(&mut env, &guard, packs, detector)
        })?;
        let Some(names) = names else { return Ok(std::ptr::null_mut()); };
        let array = env.new_object_array(names.len() as i32, "java/lang/String", JObject::null())
            .map_err(|error| error.to_string())?;
        for (index, name) in names.into_iter().enumerate() {
            let name = env.new_string(name).map_err(|error| error.to_string())?;
            env.set_object_array_element(&array, index as i32, name)
                .map_err(|error| error.to_string())?;
        }
        Ok(array.into_raw())
    })();
    match result {
        Ok(array) => array,
        Err(message) => {
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            let _ = env.throw_new("java/io/IOException", message);
            std::ptr::null_mut()
        }
    }
}

pub(super) fn do_load(
    env: &mut JNIEnv, target: &JObject, files_dir: &Path, mut previous: Option<SpeechModel>,
    report_status: LoadStatus,
) -> Result<(), String> {
    for _ in 0..3 {
        let (revision, configuration, snapshot) = with_selection_gate(
            env, target, files_dir, |revision, held| {
                let mut configuration = LoadConfiguration::capture(files_dir, revision, |packs, detector| {
                    verify_carried_selection(held.env, &held.guard, packs, detector)
                })?;
                let snapshot = configuration.exact.take()
                    .map(|selection| selection.pin(files_dir, revision))
                    .transpose()?;
                Ok((revision, configuration, snapshot))
            },
        )?;
        // The configuration is valid and the load reservation is held. Do
        // not release a usable engine if the selection itself cannot be read.
        let previous = previous.take().or_else(take_stale_model);
        let accepted = if let Some(snapshot) = snapshot {
            report_status(env, target, "Loading TinyASR packs...");
            let mut gate = AndroidSelectionGate { env, target, files_dir };
            snapshot.load_and_publish(configuration.translate, configuration.threads, previous, &mut gate)?.is_some()
        } else {
            let candidate = configuration.load_legacy(env, target, files_dir, previous, report_status);
            let mut gate = AndroidSelectionGate { env, target, files_dir };
            publish_if_current(revision, || true, candidate, &mut gate, |engine| {
                install_engine(engine, revision)
            })?.is_some()
        };
        if accepted {
            return Ok(());
        }
    }
    Err("Model selection changed during loading; try again".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::tests::SelectionFiles;

    const TINY_LID_MODEL_PATH: &str = "aux-models/tinylid.bin.gz";

    #[derive(Clone, Default)]
    struct TestSelectionGate(std::sync::Arc<std::sync::Mutex<u64>>);

    impl SelectionRevisionGate for TestSelectionGate {
        fn with_current<T>(
            &mut self,
            expected: u64,
            apply: impl FnOnce() -> T,
        ) -> Result<Option<T>, String> {
            let held = self.0.lock().unwrap();
            Ok((*held == expected).then(apply))
        }
    }

    fn unexpected_receipt_check(_: &[&str], _: &str) -> Result<bool, String> {
        panic!("receipt check outside a carried TinyASR selection");
    }

    fn capture_pinned(
        record: &str, revision: u64, active: &str, languages: &[String], files_dir: &Path,
        verify_carried: impl FnOnce(&[&str], &str) -> Result<bool, String>,
    ) -> Result<Option<TinyAsrLoadSnapshot>, String> {
        TinyAsrSelection::parse(record, revision, active, languages, verify_carried)?
            .map(|selection| selection.pin(files_dir, revision))
            .transpose()
    }

    #[test]
    fn unrelated_revision_keeps_only_the_receipted_tiny_asr_routes() {
        let files = SelectionFiles::new();
        let primary = "fr-de.tzf.gz";
        let companion = "en-ru-uk.tzf.gz";
        files.put(ACTIVE_MODEL_FILE, primary.as_bytes());
        files.put(MODEL_LANGUAGES_FILE, b"de,en");
        files.put(ACTIVE_TINY_ASR_SELECTION,
            format!("1\n5\nde,en\n{primary},{companion}\ntinylid.bin.gz\n").as_bytes());
        files.put(&format!("models/{primary}"), b"German");
        let selected = files.put(&format!("models/{companion}"), b"Selected English");
        files.put(TINY_LID_MODEL_PATH, b"Selected detector");
        let alternative = files.put("models/en-es-it-pt.tzf.gz", b"Unreceipted English");
        let verify = |packs: &[&str], detector: &str| {
            assert_eq!(packs, [primary, companion]);
            assert_eq!(detector, "tinylid.bin.gz");
            Ok(true)
        };

        // Legacy discovery would prefer the lexically earlier English pack.
        let legacy = super::discover_companion_packs(&files.0, &files.0.join("models").join(primary));
        assert_eq!(legacy[0].0, alternative);
        assert_eq!(
            installed_tiny_asr_routes(&files.0, 6, verify).unwrap().unwrap(),
            [primary, companion, "tinylid.bin.gz"],
        );
        let exact = LoadConfiguration::capture(&files.0, 6, verify).unwrap().exact.unwrap()
            .pin(&files.0, 6).unwrap();
        assert_eq!(exact.revision, 6);
        assert_eq!(exact.languages, ["de", "en"]);
        assert_eq!(exact.pins.companions[0].input.path, selected);
        assert_eq!(exact.pins.detector.as_ref().unwrap().1.path, files.0.join(TINY_LID_MODEL_PATH));

        std::fs::remove_file(&selected).unwrap();
        let removed = LoadConfiguration::capture(&files.0, 7, |packs, detector| {
            verify(packs, detector)?;
            Ok(selected.exists())
        }).unwrap();
        assert!(removed.exact.is_none());
        assert!(installed_tiny_asr_routes(&files.0, 7, |packs, detector| {
            verify(packs, detector)?;
            Ok(false)
        }).unwrap().is_none());
        assert!(installed_tiny_asr_routes(&files.0, 5, unexpected_receipt_check)
            .unwrap().unwrap().is_empty());
        // Receipt acceptance alone still cannot open a missing file.
        assert!(installed_tiny_asr_routes(&files.0, 7, verify).unwrap().unwrap().is_empty());
        let missing = LoadConfiguration::capture(&files.0, 7, verify).unwrap().exact.unwrap();
        assert!(missing.pin(&files.0, 7).is_err());
        files.put(&format!("models/{companion}"), b"Unreceipted replacement");
        let unverified = LoadConfiguration::capture(&files.0, 8, |packs, detector| {
            verify(packs, detector)?;
            Err("Missing companion receipt".into())
        });
        assert!(matches!(unverified, Err(error) if error == "Missing companion receipt"));

        files.put(MODEL_LANGUAGES_FILE, b"en,de");
        let changed = LoadConfiguration::capture(&files.0, 9, unexpected_receipt_check).unwrap();
        assert!(changed.exact.is_none());
    }

    #[test]
    fn exact_provider_inventory_requires_the_committed_pack_and_detector_files() {
        let files = SelectionFiles::new();
        let primary = "fr-de.tzf.gz";
        let companion = "en-ru-uk.tzf.gz";
        let detector = "tinylid.bin.gz";
        files.put(ACTIVE_MODEL_FILE, primary.as_bytes());
        files.put(MODEL_LANGUAGES_FILE, b"de,en");
        files.put(ACTIVE_TINY_ASR_SELECTION,
            format!("1\n5\nde,en\n{primary},{companion}\n{detector}\n").as_bytes());
        let installed_primary = files.put(&format!("models/{primary}"), b"German");
        let installed_companion = files.put(&format!("models/{companion}"), b"English and Russian");
        let installed_detector = files.put(TINY_LID_MODEL_PATH, b"TinyLID");
        files.put("models/en-es-it-pt.tzf.gz", b"Other English and Spanish");
        files.put("aux-models/lang-id-voxlingua107-ecapa-Q8_0.gguf", b"Other detector");

        let routes = || installed_tiny_asr_routes(&files.0, 5, unexpected_receipt_check);
        assert_eq!(routes().unwrap().unwrap(), [primary, companion, detector]);
        for missing in [installed_primary, installed_companion, installed_detector] {
            let removed = files.0.join("removed");
            std::fs::rename(&missing, &removed).unwrap();
            assert!(routes().unwrap().unwrap().is_empty());
            let selection = LoadConfiguration::capture(&files.0, 5, unexpected_receipt_check)
                .unwrap().exact.unwrap();
            assert!(matches!(selection.pin(&files.0, 5), Err(message) if message == unavailable_input()));
            std::fs::rename(removed, missing).unwrap();
        }
    }

    #[test]
    fn a_single_pack_publication_captures_the_fixed_language_without_a_list() {
        let files = SelectionFiles::new();
        let primary = "en-es-it-pt.tzf.gz";
        files.put(ACTIVE_MODEL_FILE, primary.as_bytes());
        files.put(MODEL_LANGUAGE_FILE, b"en");
        files.put(ACTIVE_TINY_ASR_SELECTION, format!("1\n5\nen\n{primary}\n\n").as_bytes());
        files.put(&format!("models/{primary}"), b"primary");

        let configuration = LoadConfiguration::capture(&files.0, 5, unexpected_receipt_check).unwrap();
        assert!(configuration.languages.is_empty());
        assert_eq!(configuration.hint.as_deref(), Some("en"));
        let exact = configuration.exact.unwrap();
        assert_eq!(exact.languages, ["en"]);
        assert!(exact.detector.is_none());
        assert_eq!(
            installed_tiny_asr_routes(&files.0, 5, unexpected_receipt_check).unwrap().unwrap(),
            [primary, ""],
        );
    }

    #[test]
    fn exact_pack_snapshot_requires_matching_markers_and_pins_only_named_files() {
        let files = SelectionFiles::new();
        let en = "en-es-it-pt.tzf.gz";
        let fr_de = "fr-de.tzf.gz";
        let languages = ["en", "de"].map(String::from);
        let record = format!("1\n5\nen,de\n{en},{fr_de}\ntinylid.bin.gz\n");
        assert!(capture_pinned(&record, 6, fr_de, &languages, &files.0, unexpected_receipt_check).unwrap().is_none());
        assert!(capture_pinned(&record, 4, en, &languages, &files.0, unexpected_receipt_check).is_err());
        assert!(capture_pinned(&record, 5, en, &languages, &files.0, unexpected_receipt_check).is_err());

        let primary = files.put(&format!("models/{en}"), b"primary");
        let companion = files.put(&format!("models/{fr_de}"), b"companion");
        let detector = files.put(TINY_LID_MODEL_PATH, b"detector");
        files.put("models/de.tzf.gz", b"unrelated pack");
        let snapshot = capture_pinned(&record, 5, en, &languages, &files.0, unexpected_receipt_check).unwrap().unwrap();
        assert_eq!(snapshot.languages, languages);
        let pins = &snapshot.pins;
        assert_eq!(pins.primary.path, primary);
        assert_eq!(pins.companions.len(), 1);
        let pinned_companion = &pins.companions[0].input;
        assert_eq!(pinned_companion.path, companion);
        let (kind, pinned_detector) = pins.detector.as_ref().unwrap();
        assert!(matches!(kind, DetectorKind::TinyLid));
        assert_eq!(pinned_detector.path, detector);
        let inventory = pins.inventory();
        assert_eq!(inventory.companions[0].0, pinned_companion.load_path());
        assert_eq!(inventory.detectors[0].1, pinned_detector.load_path());
        assert!(inventory.exact);

        for malformed in [
            record.trim_end_matches('\n').to_string(),
            record.replace("en,de", "en,de,de"),
            record.replace("en,de", "de,en"),
            record.replace(fr_de, &format!("{en},{fr_de}")),
            record.replace(fr_de, "../outside.tzf.gz"),
            record.replace("tinylid.bin.gz", ""),
            record.replace("tinylid.bin.gz", "other.bin.gz"),
            format!("{record}supplement\n"),
        ] {
            assert!(capture_pinned(&malformed, 5, en, &languages, &files.0, unexpected_receipt_check).is_err());
        }
        let one = format!("1\n5\nen\n{en}\n\n");
        assert!(capture_pinned(&one, 5, en, &languages[..1], &files.0, unexpected_receipt_check)
            .unwrap().unwrap().pins.detector.is_none());
    }

    #[test]
    fn a_same_primary_pack_change_during_load_cannot_publish() {
        use crate::granite_acoustic::ModelFile;
        use std::{fs, sync::mpsc, thread, time::Duration};

        let files = SelectionFiles::new();
        let en = "en-es-it-pt.tzf.gz";
        let fr_de = "fr-de.tzf.gz";
        let languages = ["en", "de"].map(String::from);
        let record = |revision| format!("1\n{revision}\nen,de\n{en},{fr_de}\ntinylid.bin.gz\n");
        let primary = files.put(&format!("models/{en}"), b"primary");
        let companion = files.put(&format!("models/{fr_de}"), b"old pack");
        let detector = files.put(TINY_LID_MODEL_PATH, b"detector");
        let replacement = files.put("replacement", b"new pack");
        let primary_unchanged = ModelFile::snapshot(&primary).unwrap().identity;
        let mut gate = TestSelectionGate::default();
        *gate.0.lock().unwrap() = 5;
        let mut worker_gate = gate.clone();
        let snapshot = {
            let held = gate.0.lock().unwrap();
            capture_pinned(&record(*held), *held, en, &languages, &files.0, unexpected_receipt_check)
                .unwrap().unwrap()
        };
        let (loaded, at_pause) = mpsc::sync_channel(0);
        let (resume, after_write) = mpsc::sync_channel(0);
        let worker = thread::spawn(move || {
            // The decoder has read the old companion and is paused before the engine swap.
            let companion = &snapshot.pins.companions[0].input;
            let decoded = fs::read(companion.load_path()).unwrap();
            assert_eq!(decoded, b"old pack");
            loaded.send(()).unwrap();
            after_write.recv_timeout(Duration::from_secs(5)).unwrap();
            assert_eq!(fs::read(&companion.path).unwrap(), b"new pack");
            assert_eq!(fs::read(companion.load_path()).unwrap(), b"old pack");
            let discarded = publish_if_current(
                snapshot.revision, || snapshot.pins.still_current(), Ok(decoded), &mut worker_gate,
                |_| panic!("installed an engine for an obsolete companion"),
            ).unwrap();
            assert_eq!(discarded, None::<()>);
            assert_eq!(publish_if_current(
                snapshot.revision, || snapshot.pins.still_current(), Err::<(), _>("obsolete model error".into()),
                &mut worker_gate, |_| panic!("installed an obsolete failure"),
            ).unwrap(), None::<()>);
        });
        at_pause.recv_timeout(Duration::from_secs(5)).unwrap();
        {
            let mut held = gate.0.lock().unwrap();
            fs::rename(replacement, &companion).unwrap();
            *held = 6;
        }
        resume.send(()).unwrap();
        worker.join().unwrap();
        assert!(primary_unchanged.matches(&primary));

        let current = {
            let held = gate.0.lock().unwrap();
            capture_pinned(&record(*held), *held, en, &languages, &files.0, unexpected_receipt_check)
                .unwrap().unwrap()
        };
        let fresh = fs::read(&companion).unwrap();
        assert_eq!(publish_if_current(current.revision, || current.pins.still_current(), Ok(fresh), &mut gate,
            |weights| weights).unwrap().unwrap(), b"new pack");

        for path in [companion, detector] {
            let snapshot = {
                let held = gate.0.lock().unwrap();
                capture_pinned(&record(*held), *held, en, &languages, &files.0, unexpected_receipt_check)
                    .unwrap().unwrap()
            };
            let replacement = files.put("replacement-again", b"replaced");
            fs::rename(replacement, &path).unwrap();
            assert_eq!(publish_if_current(
                snapshot.revision, || snapshot.pins.still_current(), Ok(()), &mut gate,
                |_| panic!("installed an engine after replacing {}", path.display()),
            ).unwrap(), None::<()>);
        }
    }

    #[test]
    #[ignore = "requires pinned en-es-it-pt.tzf.gz, fr-de.tzf.gz and tinylid.bin.gz fixtures"]
    fn exact_pack_load_routes_english_and_german_with_the_pinned_detector() {
        use super::super::{get_engine, reset};
        use std::fs;
        let files = SelectionFiles::new();
        let packs_dir = PathBuf::from(std::env::var_os("OSTT_TINY_ASR_TEST_PACKS").unwrap());
        for name in ["en-es-it-pt.tzf.gz", "fr-de.tzf.gz"] {
            fs::copy(packs_dir.join(name), files.0.join("models").join(name)).unwrap();
        }
        let tiny_lid = PathBuf::from(std::env::var_os("OSTT_TINY_ASR_TEST_TINYLID").unwrap());
        fs::copy(tiny_lid, files.0.join(TINY_LID_MODEL_PATH)).unwrap();

        let mut gate = TestSelectionGate::default();
        *gate.0.lock().unwrap() = 3;
        let languages = ["en", "de"].map(String::from);
        let capture = || capture_pinned(
            "1\n3\nen,de\nen-es-it-pt.tzf.gz,fr-de.tzf.gz\ntinylid.bin.gz\n",
            3, "en-es-it-pt.tzf.gz", &languages, &files.0, unexpected_receipt_check,
        ).unwrap().unwrap();
        assert_eq!(capture().load_and_publish(false, Some(2), None, &mut gate).unwrap(), Some("Ready"));
        let installed = get_engine().unwrap();
        {
            let engine = installed.lock().unwrap();
            assert_eq!(engine.pack_routes, [("en".to_string(), 0), ("de".to_string(), 1)]);
            assert_eq!(engine.detector.as_ref().unwrap().allowed, languages);
            assert!(super::super::current_engine(4).is_none());
            assert!(std::sync::Arc::ptr_eq(&installed, &super::super::current_engine(3).unwrap().0));
            let identity = engine.speech_model.source.identity.as_ref().unwrap().request_key();
            let mut request = super::super::RecognitionRequest {
                language: Some("de".into()),
                model_identity: Some(format!("2|{identity}")),
                ..Default::default()
            };
            assert!(engine.begin_request_transcription(&request).is_err());
            request.model_identity = Some(format!("3|{identity}"));
            assert!(engine.begin_request_transcription(&request).is_ok());
        }
        files.put("models/fr-de.tzf.gz", b"damaged");
        assert!(capture().load_and_publish(false, Some(2), None, &mut gate).is_err());
        assert!(std::sync::Arc::ptr_eq(&installed, &get_engine().unwrap()));

        *gate.0.lock().unwrap() = 4;
        files.put(super::ACTIVE_MODEL_FILE, b"en-es-it-pt.tzf.gz");
        files.put(super::MODEL_LANGUAGE_FILE, b"en");
        files.put(super::ACTIVE_TINY_ASR_SELECTION, b"1\n4\nen\nen-es-it-pt.tzf.gz\n\n");
        let selection = LoadConfiguration::capture(&files.0, 4, unexpected_receipt_check).unwrap()
            .exact.unwrap().pin(&files.0, 4).unwrap();
        drop(installed);
        let reusable = super::super::take_stale_model().unwrap();
        assert!(selection.pins.primary.identity.matches(&reusable.source.path));
        assert_eq!(selection.load_and_publish(false, Some(2), Some(reusable), &mut gate).unwrap(), Some("Ready"));
        assert!(super::super::current_engine(3).is_none());
        let now = super::super::current_engine(4).unwrap().0;
        let engine = now.lock().unwrap();
        assert_eq!(engine.pack_routes, [("en".to_string(), 0)]);
        assert!(engine.detector.is_none());
        reset();
    }

    #[test]
    fn a_damaged_companion_leaves_its_languages_to_another_pack() {
        let list = |codes: &[&str]| codes.iter().map(|c| c.to_string()).collect::<Vec<_>>();
        let installed = vec![
            (PathBuf::from("en-es-it-pt.tzf.gz"), list(&["en", "es", "it", "pt"])),
            (PathBuf::from("en-ru-uk.tzf.gz"), list(&["en", "ru", "uk"])),
        ];
        let route = |broken: &[&str]| {
            open_companions(
                installed.clone(),
                |packs| crate::language_selection::plan_pack_routes(
                    &list(&["pl", "cs", "sk"]), packs, &list(&["sk", "en"]), None, 4),
                |path, _| match path.to_str().unwrap() {
                    name if broken.contains(&name) => Err("damaged".to_string()),
                    name => Ok(name.to_string()),
                },
            ).unwrap()
        };
        let sk_en = |pack| vec![("sk".to_string(), 0), ("en".to_string(), pack)];
        assert_eq!(route(&[]), (list(&["en-es-it-pt.tzf.gz"]), sk_en(1)));
        assert_eq!(route(&["en-es-it-pt.tzf.gz"]), (list(&["en-ru-uk.tzf.gz"]), sk_en(1)));
        assert_eq!(route(&["en-es-it-pt.tzf.gz", "en-ru-uk.tzf.gz"]), (vec![], vec![("sk".to_string(), 0)]));
    }
}
