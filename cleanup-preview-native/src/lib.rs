use cleanup_tagger::{Asr, Tagger};
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring};
use jni::JNIEnv;
use std::path::Path;
use std::sync::{Mutex, MutexGuard};
use std::time::{Duration, Instant};

static TAGGER: Mutex<Option<Tagger>> = Mutex::new(None);

fn model_slot() -> MutexGuard<'static, Option<Tagger>> {
    TAGGER.lock().unwrap_or_else(|poison| {
        let mut slot = poison.into_inner();
        *slot = None;
        TAGGER.clear_poison();
        slot
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_notune_transcribe_CleanupPreviewModel_cleanNative(
    mut env: JNIEnv<'_>,
    _: JClass<'_>,
    folder: JString<'_>,
    text: JString<'_>,
    parakeet: jboolean,
    protected_terms: JString<'_>,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Option<String> {
        let folder: String = env.get_string(&folder).ok()?.into();
        let text: String = env.get_string(&text).ok()?.into();
        let protected_raw: String = if protected_terms.is_null() {
            String::new()
        } else {
            env.get_string(&protected_terms).ok()?.into()
        };
        if text.is_empty() || text.len() > 32_768 {
            return None;
        }
        let terms: Vec<String> = protected_raw
            .lines()
            .map(str::trim)
            .filter(|t| !t.is_empty() && t.chars().count() <= 80)
            .take(128)
            .map(str::to_owned)
            .collect();
        let deadline = Instant::now() + Duration::from_secs(15);
        let mut slot = model_slot();
        if slot.is_none() {
            *slot = Some(Tagger::load(Path::new(&folder)).ok()?);
        }
        let model = slot.as_ref()?;
        let asr = if parakeet != 0 {
            Asr::Parakeet
        } else {
            Asr::Qwen3
        };
        let output = model
            .cleanup_conservative(&text, asr, false, &terms, Some(deadline))
            .ok()?;
        if Instant::now() >= deadline {
            return None;
        }
        Some(output.text)
    }));
    match result {
        Ok(Some(candidate)) => env
            .new_string(candidate)
            .map_or(std::ptr::null_mut(), |s| s.into_raw()),
        Err(_) => {
            // Reset a possibly poisoned/broken model before any later attempt.
            let _ = std::panic::catch_unwind(|| {
                *model_slot() = None;
            });
            std::ptr::null_mut()
        }
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_notune_transcribe_CleanupPreviewModel_releaseNative(
    _: JNIEnv<'_>,
    _: JClass<'_>,
) {
    let _ = std::panic::catch_unwind(|| {
        *model_slot() = None;
    });
}
