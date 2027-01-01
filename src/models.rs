use crate::engine;
use jni::objects::JObject;
use jni::JNIEnv;
use std::sync::{Arc, Condvar, Mutex};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

// A later selection supersedes a deferred refresh. All load paths consult
// the current active marker instead of retaining a stale descriptor.
static RELOAD_GENERATION: AtomicU64 = AtomicU64::new(0);
static PENDING_DOWNLOAD: AtomicU64 = AtomicU64::new(0);
static DOWNLOAD_RELOAD_WAKE: (Mutex<u64>, Condvar) = (Mutex::new(0), Condvar::new());

/// Called after releasing a capture reservation so deferred warmup can retry immediately.
pub(crate) fn wake_deferred_download_reload() {
    let (wake, changed) = &DOWNLOAD_RELOAD_WAKE;
    let mut sequence = wake.lock().unwrap();
    *sequence = sequence.wrapping_add(1);
    changed.notify_all();
}

fn wait_for_reload_wake(observed: u64) -> u64 {
    let (wake, changed) = &DOWNLOAD_RELOAD_WAKE;
    let sequence = wake.lock().unwrap();
    // Keep retrying if a model load or another short reservation delayed invalidation.
    let (sequence, _) = changed
        .wait_timeout_while(sequence, Duration::from_secs(1), |sequence| *sequence == observed)
        .unwrap();
    *sequence
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum PendingDownloadRefresh {
    Applied,
    DeferredForSubtitles,
    WaitingForModel,
}

impl PendingDownloadRefresh {
    fn permits_new_capture(self) -> bool {
        // Playback subtitles and microphone recording have always been
        // independent. Keep both usable on the old engine until both end.
        self != Self::WaitingForModel
    }
}

/// A download may invalidate the engine only between microphone recordings
/// and while playback subtitles are inactive. Existing jobs retain their Arc.
fn refresh_pending_download(reserve_idle_capture: bool) -> PendingDownloadRefresh {
    use PendingDownloadRefresh::*;
    if PENDING_DOWNLOAD.load(Ordering::SeqCst) == 0 {
        return Applied;
    }
    let apply = || {
        let pending = PENDING_DOWNLOAD.load(Ordering::SeqCst);
        if pending == 0 {
            return true;
        }
        if RELOAD_GENERATION.load(Ordering::SeqCst) == pending && !engine::try_reset() {
            return false;
        }
        let _ = PENDING_DOWNLOAD.compare_exchange(pending, 0, Ordering::SeqCst, Ordering::SeqCst);
        true
    };
    match crate::subtitle::with_inactive_subtitles(|| {
        if reserve_idle_capture {
            // Reserve capture while the subtitle-state mutex is held through reset,
            // so subtitle startup cannot race the reservation.
            crate::voice_session::with_idle_capture(apply)
        } else {
            // The caller already owns capture at its claim or release boundary.
            apply()
        }
    }) {
        Some(true) => Applied,
        None if crate::subtitle::subtitles_active() => DeferredForSubtitles,
        _ => WaitingForModel,
    }
}

/// The release boundary may apply the refresh while it still owns capture.
pub(crate) fn try_apply_pending_download() {
    refresh_pending_download(false);
}

/// For a new microphone session, allow legacy concurrency with subtitles,
/// but do not pin an old in-flight engine load when subtitles are inactive.
pub(crate) fn allow_capture_with_pending_download() -> bool {
    refresh_pending_download(false).permits_new_capture()
}

#[cfg(test)]
mod download_refresh_tests {
    use super::PendingDownloadRefresh::*;

    #[test]
    fn pending_download_does_not_block_microphone_while_subtitles_are_active() {
        assert!(DeferredForSubtitles.permits_new_capture());
        assert_ne!(DeferredForSubtitles, Applied);
        assert!(Applied.permits_new_capture());
        assert!(!WaitingForModel.permits_new_capture());
    }
}

/// Called after the user changes the model selection (or language hint):
/// drops the current engine and reloads with the new selection, reporting
/// progress via the activity's `onStatusUpdate` callback.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_ModelsActivity_reloadModelNative(
    env: JNIEnv,
    _this: JObject,
    activity: JObject,
) {
    android_logger::init_once(
        android_logger::Config::default().with_max_level(log::LevelFilter::Off),
    );
    let vm = match env.get_java_vm() {
        Ok(vm) => Arc::new(vm),
        Err(_) => return,
    };
    let activity_ref = match env.new_global_ref(&activity) {
        Ok(r) => r,
        Err(_) => return,
    };
    let generation = RELOAD_GENERATION.fetch_add(1, Ordering::SeqCst) + 1;
    std::thread::spawn(move || {
        if RELOAD_GENERATION.load(Ordering::SeqCst) != generation { return; }
        engine::reset();
        let _ = engine::ensure_loaded_from_thread(&vm, &activity_ref);
    });
}

/// A model installed while another app is recording must not drop the live
/// shared engine. Existing caller/file jobs retain their engine Arc, and the
/// microphone owner and subtitle state guard non-pinned work.
fn reload_downloaded_model(env: JNIEnv, target: JObject) {
    let Ok(vm) = env.get_java_vm() else { return };
    let Ok(target_ref) = env.new_global_ref(target) else { return };
    let generation = RELOAD_GENERATION.fetch_add(1, Ordering::SeqCst) + 1;
    PENDING_DOWNLOAD.store(generation, Ordering::SeqCst);
    std::thread::spawn(move || {
        let mut observed = *DOWNLOAD_RELOAD_WAKE.0.lock().unwrap();
        loop {
            if RELOAD_GENERATION.load(Ordering::SeqCst) != generation { return; }
            if refresh_pending_download(true) == PendingDownloadRefresh::Applied {
                break;
            }
            if let Ok(mut env) = vm.attach_current_thread() {
                if let Ok(status) = env.new_string("Waiting for recording or model load...") {
                    let _ = env.call_method(target_ref.as_obj(), "onStatusUpdate",
                        "(Ljava/lang/String;)V", &[(&status).into()]);
                }
            }
            observed = wait_for_reload_wake(observed);
        }
        // A killed process will load the installed marker naturally on restart.
        if RELOAD_GENERATION.load(Ordering::SeqCst) != generation { return; }
        let _ = engine::ensure_loaded_from_thread(&Arc::new(vm), &target_ref);
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_ModelsActivity_reloadDownloadedModelNative(
    env: JNIEnv,
    _activity: JObject,
    target: JObject,
) {
    reload_downloaded_model(env, target);
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_ModelDownloadService_modelInstalledInBackgroundNative(
    env: JNIEnv,
    _service: JObject,
    target: JObject,
) {
    reload_downloaded_model(env, target);
}

/// Read-only identity check; does not load, reset, or log model paths.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_ModelsActivity_loadedModelPathNative(
    env: JNIEnv,
    _this: JObject,
) -> jni::sys::jstring {
    engine::loaded_model_path()
        .and_then(|path| env.new_string(path.to_string_lossy().as_ref()).ok())
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// Qualification readback of the actual loaded generation, threads and language-ID policy.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_ModelsActivity_loadedModelConfigurationNative(
    env: JNIEnv,
    _this: JObject,
) -> jni::sys::jstring {
    engine::loaded_model_configuration()
        .and_then(|configuration| env.new_string(configuration).ok())
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
