//! Energy-based speech endpointing, shared by the voice popup's auto-stop and
//! the RecognitionService, and trimming of quiet stretches around finished
//! recordings before they are transcribed.
//!
//! Works on fixed 20 ms frames (callback buffer sizes differ between devices)
//! and compares each frame's energy to an adaptive noise floor: a low
//! percentile of the last two seconds. Because the floor follows the quiet
//! parts of whatever is recorded, it adapts to loud steady background noise
//! (fan, car, café) as well as to quiet or loud microphones, instead of
//! relying on absolute thresholds that some devices never cross. Time is
//! measured in audio samples, so the result doesn't depend on thread timing.

use std::collections::VecDeque;

/// 20 ms frames.
const FRAME: usize = 320;
/// Noise floor window: the last 2 s of frames.
const FLOOR_FRAMES: usize = 100;
/// Percentile of the window used as the floor (robust to dropout frames).
const FLOOR_PERCENTILE: f32 = 0.1;
/// A frame is voiced this far above the noise floor.
const SPEECH_DB: f32 = 10.0;
/// ...and above this absolute level (ignores near-silent hiss).
const MIN_SPEECH_DB: f32 = -55.0;
/// Consecutive voiced frames (60 ms) that count as speech, not a click.
const MIN_VOICED_RUN: u32 = 3;
/// Frames below this are digital silence (many devices deliver zeros while
/// the input stream warms up); they would drag the noise floor far below the
/// real background, so they are skipped.
const DIGITAL_SILENCE_DB: f32 = -90.0;

/// Audio kept before the first and after the last nonzero sample in stage 1.
const TRIM_MARGIN: usize = 16_000;
/// Quiet stretches shorter than this are left alone.
const MIN_TRIM: usize = 2 * 16_000;

/// Initial edge window (4 s) used to estimate local stationary ambient statistics.
/// Spans full cycles of slow AM (>= 0.25 Hz) while remaining half of the minimum
/// trimmable ambient edge length.
const AMBIENT_ANCHOR_FRAMES: usize = 200;
/// Minimum contiguous stationary edge (8 s) required before ambient trimming is
/// eligible. Leaves short/medium ambient pauses and multi-second quiet lead-ins
/// untouched while trimming stationary edge runs of at least 8 s.
const AMBIENT_MIN_EDGE_FRAMES: usize = 400;
/// Context retained on an ambient-trimmed edge (2 s) to protect soft onsets/tails.
const AMBIENT_KEEP_MARGIN: usize = 2 * 16_000;
/// Step size (1 s) for sliding 4 s macro-block continuity checks.
const AMBIENT_BLOCK_STEP_FRAMES: usize = 50;

/// Maximum inter-decile spread (p90 - p10, dB) in the 4 s local edge anchor.
const MAX_ANCHOR_SPREAD_DB: f64 = 16.0;
/// Maximum upper RMS tail (max - p90, dB) in the 4 s anchor (rejects short transients).
const MAX_ANCHOR_UPPER_TAIL_DB: f64 = 7.5;
/// Maximum excursion above median (max - p50, dB) in the 4 s anchor (rejects short words).
const MAX_ANCHOR_PEAK_ABOVE_MEDIAN_DB: f64 = 12.0;
/// Maximum upper peak tail (peak_max - peak_p90, dB) in the 4 s anchor.
const MAX_ANCHOR_PEAK_TAIL_DB: f64 = 8.5;
/// Maximum per-frame crest factor (peak_db - rms_db, dB); AM-invariant spike guard.
const MAX_ANCHOR_CREST_DB: f64 = 18.0;
// Allow a small crest variation after the validated stationary anchor.
const MAX_WALK_CREST_DB: f64 = 18.5;

/// Clamps for anchor-tail-scaled single-frame walk headroom above anchor p90.
const WALK_RMS_TOL_MIN_DB: f64 = 4.5;
const WALK_RMS_TOL_MAX_DB: f64 = 8.5;
const WALK_PEAK_TOL_MIN_DB: f64 = 5.0;
const WALK_PEAK_TOL_MAX_DB: f64 = 9.5;

/// Two-sided drift bounds for sliding 4 s macro-blocks relative to the edge anchor.
const BLOCK_MAX_RISE_P50_DB: f64 = 5.5;
const BLOCK_MAX_DROP_P50_DB: f64 = 6.5;
const BLOCK_MAX_RISE_P90_DB: f64 = 5.5;
const BLOCK_MAX_DROP_P90_DB: f64 = 5.5;

/// Minimum interior peak RMS above the trimmed edge's p90 (dB) required to confirm
/// that louder interior audio exists (prevents trimming pure noise or quiet phrases).
const MIN_INTERIOR_CONTRAST_DB: f64 = 12.0;

/// Returns `true` only for exact IEEE-754 digital zero (`+0.0` or `-0.0`).
/// Any nonzero quantized sample (including 1 LSB of PCM16 or PCM24), near-zero
/// finite sample, or non-finite sample (`NaN`, `±inf`) returns `false` so it
/// is never classified as removable digital silence.
#[inline]
fn is_digital_silence(sample: f32) -> bool {
    sample == 0.0
}

#[derive(Clone, Copy)]
enum EdgeDirection {
    Leading,
    Trailing,
}

#[derive(Clone, Copy)]
struct FrameStats {
    rms_db: f64,
    peak_db: f64,
}

impl FrameStats {
    #[inline]
    fn from_frame(frame: &[f32]) -> Option<Self> {
        if frame.is_empty() {
            return None;
        }
        let mut sum_sq: f64 = 0.0;
        let mut peak: f64 = 0.0;
        for &sample in frame {
            if !sample.is_finite() {
                return None;
            }
            let v = (sample as f64).abs();
            sum_sq += v * v;
            if v > peak {
                peak = v;
            }
        }
        if peak == 0.0 || sum_sq == 0.0 {
            return None;
        }
        let mean_sq = sum_sq / (frame.len() as f64);
        if mean_sq == 0.0 || !mean_sq.is_finite() {
            return None;
        }
        let rms_db = 10.0 * mean_sq.log10();
        let peak_db = 20.0 * peak.log10();
        if !rms_db.is_finite() || !peak_db.is_finite() {
            return None;
        }
        Some(FrameStats { rms_db, peak_db })
    }

    #[inline]
    fn crest_db(self) -> f64 {
        self.peak_db - self.rms_db
    }
}

#[inline]
fn edge_frame(inner: &[f32], dir: EdgeDirection, frame_idx: usize) -> &[f32] {
    match dir {
        EdgeDirection::Leading => {
            let start = frame_idx * FRAME;
            &inner[start..start + FRAME]
        }
        EdgeDirection::Trailing => {
            let end = inner.len() - frame_idx * FRAME;
            &inner[end - FRAME..end]
        }
    }
}

#[inline]
fn quantile_sorted(sorted: &[f64], p: f64) -> f64 {
    debug_assert!(!sorted.is_empty());
    let idx = ((sorted.len() - 1) as f64 * p).round() as usize;
    sorted[idx.min(sorted.len() - 1)]
}

struct EdgeCandidate {
    stop_samples: usize,
    p90_db: f64,
}

/// Walks strictly inward from one edge of `inner`, stopping at the first frame
/// or sliding 4 s block that breaks local stationary continuity relative to the
/// outermost 4 s anchor. Returns `Some` only when at least `AMBIENT_MIN_EDGE_FRAMES`
/// (8 s) of continuous stationary edge is verified.
fn find_stationary_edge(inner: &[f32], dir: EdgeDirection) -> Option<EdgeCandidate> {
    let n_frames = inner.len() / FRAME;
    if n_frames < AMBIENT_MIN_EDGE_FRAMES {
        return None;
    }

    let mut recent_rms = VecDeque::with_capacity(AMBIENT_ANCHOR_FRAMES);
    let mut rms_sorted = Vec::with_capacity(AMBIENT_ANCHOR_FRAMES);
    let mut peak_sorted = Vec::with_capacity(AMBIENT_ANCHOR_FRAMES);

    for i in 0..AMBIENT_ANCHOR_FRAMES {
        let stats = FrameStats::from_frame(edge_frame(inner, dir, i))?;
        if stats.crest_db() > MAX_ANCHOR_CREST_DB {
            return None;
        }
        recent_rms.push_back(stats.rms_db);
        rms_sorted.push(stats.rms_db);
        peak_sorted.push(stats.peak_db);
    }

    rms_sorted.sort_by(f64::total_cmp);
    peak_sorted.sort_by(f64::total_cmp);

    let anchor_p10 = quantile_sorted(&rms_sorted, 0.10);
    let anchor_p50 = quantile_sorted(&rms_sorted, 0.50);
    let anchor_p90 = quantile_sorted(&rms_sorted, 0.90);
    let anchor_rms_max = *rms_sorted.last()?;

    let anchor_peak_p90 = quantile_sorted(&peak_sorted, 0.90);
    let anchor_peak_max = *peak_sorted.last()?;

    let anchor_spread = anchor_p90 - anchor_p10;
    let anchor_upper_tail = (anchor_rms_max - anchor_p90).max(0.0);
    let anchor_peak_above_median = anchor_rms_max - anchor_p50;
    let anchor_peak_tail = (anchor_peak_max - anchor_peak_p90).max(0.0);

    if anchor_spread > MAX_ANCHOR_SPREAD_DB
        || anchor_upper_tail > MAX_ANCHOR_UPPER_TAIL_DB
        || anchor_peak_above_median > MAX_ANCHOR_PEAK_ABOVE_MEDIAN_DB
        || anchor_peak_tail > MAX_ANCHOR_PEAK_TAIL_DB
    {
        return None;
    }

    let walk_rms_tol = (1.5 * anchor_upper_tail + 3.5)
        .clamp(WALK_RMS_TOL_MIN_DB, WALK_RMS_TOL_MAX_DB);
    let walk_peak_tol = (1.5 * anchor_peak_tail + 3.5)
        .clamp(WALK_PEAK_TOL_MIN_DB, WALK_PEAK_TOL_MAX_DB);

    let rms_ceil = anchor_p90 + walk_rms_tol;
    let peak_ceil = anchor_peak_p90 + walk_peak_tol;

    let mut scratch = rms_sorted;
    let mut stop_frame = n_frames;

    for i in AMBIENT_ANCHOR_FRAMES..n_frames {
        let Some(stats) = FrameStats::from_frame(edge_frame(inner, dir, i)) else {
            stop_frame = i;
            break;
        };

        if stats.rms_db > rms_ceil
            || stats.peak_db > peak_ceil
            || stats.crest_db() > MAX_WALK_CREST_DB
        {
            stop_frame = i;
            break;
        }

        recent_rms.pop_front();
        recent_rms.push_back(stats.rms_db);

        if (i + 1) % AMBIENT_BLOCK_STEP_FRAMES == 0 {
            scratch.clear();
            scratch.extend(recent_rms.iter().copied());
            scratch.sort_by(f64::total_cmp);

            let block_p50 = quantile_sorted(&scratch, 0.50);
            let block_p90 = quantile_sorted(&scratch, 0.90);

            let p50_ok = block_p50 >= anchor_p50 - BLOCK_MAX_DROP_P50_DB
                && block_p50 <= anchor_p50 + BLOCK_MAX_RISE_P50_DB;
            let p90_ok = block_p90 >= anchor_p90 - BLOCK_MAX_DROP_P90_DB
                && block_p90 <= anchor_p90 + BLOCK_MAX_RISE_P90_DB;

            if !p50_ok || !p90_ok {
                stop_frame = i + 1 - AMBIENT_ANCHOR_FRAMES;
                break;
            }
        }
    }

    if stop_frame < AMBIENT_MIN_EDGE_FRAMES {
        return None;
    }

    Some(EdgeCandidate {
        stop_samples: stop_frame * FRAME,
        p90_db: anchor_p90,
    })
}

fn max_finite_frame_rms_db(samples: &[f32]) -> Option<f64> {
    let mut max_db: Option<f64> = None;
    for chunk in samples.chunks(FRAME) {
        if let Some(stats) = FrameStats::from_frame(chunk) {
            max_db = Some(match max_db {
                Some(prev) => prev.max(stats.rms_db),
                None => stats.rms_db,
            });
        }
    }
    max_db
}

/// The part of a finished recording worth transcribing.
///
/// Stage 1 trims leading and trailing exact digital silence (`+0.0` / `-0.0`),
/// keeping `TRIM_MARGIN` (1 s) and leaving cuts shorter than `MIN_TRIM` (2 s)
/// untouched. Returns `0..0` if the recording is empty or contains only digital
/// zeros.
///
/// Stage 2 applies a strictly local, scale-invariant edge-continuity walk (no
/// absolute dB gate, no global noise floor, and no short-transient suppression)
/// to trim only demonstrably long (>= 8 s) stationary or slowly AM-modulated
/// ambient padding when clearly louder interior audio exists (+12 dB above the
/// edge's p90), keeping `AMBIENT_KEEP_MARGIN` (2 s) on each ambient-trimmed edge.
/// Weak speech within roughly 5 dB of the ambient envelope may be indistinguishable
/// from noise; this is an energy-based heuristic, not a speech classifier.
pub fn speech_range(samples: &[f32]) -> std::ops::Range<usize> {
    let Some(first_nz) = samples.iter().position(|&x| !is_digital_silence(x)) else {
        return 0..0;
    };
    let last_nz = samples[first_nz..]
        .iter()
        .rposition(|&x| !is_digital_silence(x))
        .map_or(first_nz, |offset| first_nz + offset);

    let zero_active_start = (first_nz / FRAME) * FRAME;
    let zero_active_end = (last_nz / FRAME + 1).saturating_mul(FRAME).min(samples.len());

    let mut start = zero_active_start.saturating_sub(TRIM_MARGIN);
    let mut end = zero_active_end.saturating_add(TRIM_MARGIN).min(samples.len());
    if start < MIN_TRIM {
        start = 0;
    }
    if samples.len() - end < MIN_TRIM {
        end = samples.len();
    }

    let inner = &samples[first_nz..=last_nz];
    if inner.len() < AMBIENT_MIN_EDGE_FRAMES * FRAME {
        return start..end;
    }

    let lead = find_stationary_edge(inner, EdgeDirection::Leading);
    let trail = find_stationary_edge(inner, EdgeDirection::Trailing);
    if lead.is_none() && trail.is_none() {
        return start..end;
    }

    let lead_stop = lead.as_ref().map_or(0, |c| c.stop_samples);
    let trail_stop = trail.as_ref().map_or(0, |c| c.stop_samples);
    let interior_end = inner.len().saturating_sub(trail_stop);
    if lead_stop >= interior_end {
        return start..end;
    }

    let Some(interior_max_db) = max_finite_frame_rms_db(&inner[lead_stop..interior_end]) else {
        return start..end;
    };

    if let Some(c) = lead {
        if interior_max_db >= c.p90_db + MIN_INTERIOR_CONTRAST_DB {
            let kept = first_nz + c.stop_samples.saturating_sub(AMBIENT_KEEP_MARGIN);
            let ambient_start = (kept / FRAME) * FRAME;
            if ambient_start >= MIN_TRIM {
                start = start.max(ambient_start);
            }
        }
    }

    if let Some(c) = trail {
        if interior_max_db >= c.p90_db + MIN_INTERIOR_CONTRAST_DB {
            let kept = (last_nz + 1)
                .saturating_sub(c.stop_samples)
                .saturating_add(AMBIENT_KEEP_MARGIN);
            let ambient_end = (kept.saturating_add(FRAME - 1) / FRAME)
                .saturating_mul(FRAME)
                .min(samples.len());
            if samples.len() - ambient_end >= MIN_TRIM {
                end = end.min(ambient_end);
            }
        }
    }

    if start >= end {
        return 0..samples.len();
    }
    start..end
}

/// The sample range of voiced runs, without the padding used for trimming.
pub fn voiced_range(samples: &[f32]) -> Option<std::ops::Range<usize>> {
    let (first, last) = voiced_frames(samples).flatten()?;
    Some(first * FRAME..(last * FRAME).min(samples.len()))
}

/// The first and end frame of speech: `None` for digital silence only, `Some(None)`
/// when nothing stands out from the floor.
fn voiced_frames(samples: &[f32]) -> Option<Option<(usize, usize)>> {
    let mut prev: Option<f32> = None;
    let smoothed: Vec<Option<f32>> = samples
        .chunks(FRAME)
        .map(|frame| {
            let energy = frame.iter().map(|x| x * x).sum::<f32>() / frame.len() as f32;
            let db = 10.0 * (energy + 1e-10).log10();
            if db < DIGITAL_SILENCE_DB {
                prev = None;
                return None;
            }
            let s = prev.map_or(db, |p| 0.5 * p + 0.5 * db);
            prev = Some(s);
            Some(s)
        })
        .collect();

    let mut live: Vec<f32> = smoothed.iter().flatten().copied().collect();
    if live.is_empty() {
        return None;
    }
    live.sort_by(|a, b| a.total_cmp(b));
    let floor = if smoothed.iter().any(Option::is_none) {
        DIGITAL_SILENCE_DB
    } else {
        live[((live.len() - 1) as f32 * FLOOR_PERCENTILE) as usize]
    };

    let (mut first, mut last, mut run) = (None, 0, 0);
    for (i, s) in smoothed.iter().enumerate() {
        let voiced = s.is_some_and(|s| s > floor + SPEECH_DB && s > MIN_SPEECH_DB);
        run = if voiced { run + 1 } else { 0 };
        if run >= MIN_VOICED_RUN as usize {
            first.get_or_insert(i + 1 - run);
            last = i + 1;
        }
    }
    Some(first.map(|first| (first, last)))
}

pub struct Endpointer {
    partial: Vec<f32>,
    /// Smoothed frame energies (dB) of the floor window.
    history: VecDeque<f32>,
    smoothed: Option<f32>,
    voiced_run: u32,
    speech_started: bool,
}

impl Default for Endpointer {
    fn default() -> Self {
        Self::new()
    }
}

impl Endpointer {
    pub fn new() -> Self {
        Endpointer {
            partial: Vec::with_capacity(FRAME),
            history: VecDeque::with_capacity(FLOOR_FRAMES + 1),
            smoothed: None,
            voiced_run: 0,
            speech_started: false,
        }
    }

    /// Feeds 16 kHz samples. Returns true when this call detected the start
    /// of speech (only once per endpointer).
    pub fn push(&mut self, samples: &[f32]) -> bool {
        let was_started = self.speech_started;
        let mut rest = samples;
        while !rest.is_empty() {
            let take = (FRAME - self.partial.len()).min(rest.len());
            self.partial.extend_from_slice(&rest[..take]);
            rest = &rest[take..];
            if self.partial.len() == FRAME {
                let energy = self.partial.iter().map(|x| x * x).sum::<f32>() / FRAME as f32;
                self.partial.clear();
                self.frame(10.0 * (energy + 1e-10).log10());
            }
        }
        !was_started && self.speech_started
    }

    fn frame(&mut self, db: f32) {
        if db < DIGITAL_SILENCE_DB {
            self.voiced_run = 0;
            self.smoothed = None;
            return;
        }
        // Light smoothing so single noisy frames don't decide anything.
        let s = match self.smoothed {
            Some(prev) => 0.5 * prev + 0.5 * db,
            None => db,
        };
        self.smoothed = Some(s);

        // Bootstrap immediate normal-volume speech without learning it as
        // background. Quiet input still establishes its own adaptive floor.
        let floor = self.floor().unwrap_or(if s > -34.0 { -55.0 } else { s });
        let voiced = s > floor + SPEECH_DB && s > MIN_SPEECH_DB;
        self.voiced_run = if voiced { self.voiced_run + 1 } else { 0 };
        if self.voiced_run >= MIN_VOICED_RUN {
            self.speech_started = true;
        }

        // Never let a sustained utterance replace the noise history: otherwise
        // two seconds of speech becomes its own floor and triggers auto-stop.
        if !voiced {
            self.history.push_back(s);
            if self.history.len() > FLOOR_FRAMES {
                self.history.pop_front();
            }
        }
    }

    fn floor(&self) -> Option<f32> {
        if self.history.is_empty() {
            return None;
        }
        let mut sorted: Vec<f32> = self.history.iter().copied().collect();
        sorted.sort_by(|a, b| a.total_cmp(b));
        let idx = ((sorted.len() - 1) as f32 * FLOOR_PERCENTILE) as usize;
        Some(sorted[idx])
    }

    pub fn is_voiced(&self) -> bool {
        self.speech_started && self.voiced_run >= MIN_VOICED_RUN
    }

    #[cfg(test)]
    pub fn speech_started(&self) -> bool {
        self.speech_started
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SR: usize = 16_000;
    const PCM16_LSB: f32 = 1.0 / 32_768.0; // -90.309 dBFS
    const PCM24_LSB: f32 = 1.0 / 8_388_608.0; // -138.47 dBFS

    /// Deterministic non-zero steady noise (never hits exact 0.0).
    /// RMS is ~0.589 * peak (-4.60 dB below peak).
    fn steady_noise(len: usize, peak: f32) -> Vec<f32> {
        (0..len)
            .map(|i| (((i % 7) as f32) - 3.5) * (peak / 3.5))
            .collect()
    }

    /// Deterministic Paul-Kellet 1/f pink noise with optional sinusoidal AM
    /// modulation, normalized to `target_rms_db` before AM.
    fn am_pink_noise(
        len: usize,
        target_rms_db: f32,
        am_depth: f32,
        am_hz: f32,
        mut state: u64,
    ) -> Vec<f32> {
        let mut next_uniform = || -> f32 {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            let u = ((state >> 40) as f32) / ((1u32 << 24) as f32);
            2.0 * u - 1.0
        };
        let mut next_gauss = || -> f32 {
            (next_uniform()
                + next_uniform()
                + next_uniform()
                + next_uniform()
                + next_uniform()
                + next_uniform())
                * 0.70710677
        };

        let (mut b0, mut b1, mut b2) = (0.0_f32, 0.0_f32, 0.0_f32);
        let mut step_pink = |white: f32| -> f32 {
            b0 = 0.99765 * b0 + white * 0.0990460;
            b1 = 0.96300 * b1 + white * 0.2965164;
            b2 = 0.57000 * b2 + white * 1.0526913;
            b0 + b1 + b2 + white * 0.1848
        };

        // Warm up IIR filter state so the edge begins stationary.
        for _ in 0..2048 {
            let w = next_gauss();
            let _ = step_pink(w);
        }

        let mut buf = Vec::with_capacity(len);
        let mut sum_sq: f64 = 0.0;
        for _ in 0..len {
            let w = next_gauss();
            let p = step_pink(w);
            sum_sq += (p as f64) * (p as f64);
            buf.push(p);
        }

        let rms = (sum_sq / (len.max(1) as f64)).sqrt().max(1e-12);
        let target_rms = 10.0_f64.powf(target_rms_db as f64 / 20.0);
        let scale = (target_rms / rms) as f32;

        for (i, slot) in buf.iter_mut().enumerate() {
            let t = i as f32 / SR as f32;
            let env = 1.0 + am_depth * (2.0 * std::f32::consts::PI * am_hz * t).sin();
            *slot *= scale * env;
        }
        buf
    }

    /// Deterministic syllabic speech proxy: alternating 160 ms voiced tones and
    /// 140 ms quiet valleys (-34 dB down); a 2 s proxy ends on a 40 ms valley.
    fn speech_like_phrase(len: usize, peak: f32) -> Vec<f32> {
        let cycle = (0.30 * SR as f32) as usize;
        let voiced = (0.16 * SR as f32) as usize;
        (0..len)
            .map(|i| {
                let t = i as f32 / SR as f32;
                let tone = 0.6 * (2.0 * std::f32::consts::PI * 220.0 * t).sin()
                    + 0.4 * (2.0 * std::f32::consts::PI * 440.0 * t).sin();
                let amp = if i % cycle < voiced { peak } else { peak * 0.02 };
                amp * tone
            })
            .collect()
    }

    // -------------------------------------------------------------------------
    // Prior r2 exact-zero invariants (all preserved unchanged)
    // -------------------------------------------------------------------------

    #[test]
    fn preserves_40ms_early_sound_before_main_speech() {
        let mut samples = vec![0.0; 12 * SR];
        samples[SR..SR + 2 * FRAME].fill(0.05);
        samples[7 * SR..8 * SR].fill(0.1);

        assert_eq!(speech_range(&samples), 0..9 * SR);
        assert_eq!(voiced_range(&samples), Some(7 * SR..8 * SR));
    }

    #[test]
    fn preserves_40ms_inverse_tail_after_main_speech() {
        let mut samples = vec![0.0; 12 * SR];
        samples[4 * SR..5 * SR].fill(0.1);
        samples[11 * SR - 2 * FRAME..11 * SR].fill(0.05);

        assert_eq!(speech_range(&samples), 3 * SR..12 * SR);
        assert_eq!(voiced_range(&samples), Some(4 * SR..5 * SR));
    }

    #[test]
    fn distinguishes_true_zero_from_single_pcm16_and_quantized_audio() {
        assert_eq!(speech_range(&vec![0.0; 10 * SR]), 0..0);
        assert_eq!(speech_range(&vec![-0.0; 10 * SR]), 0..0);

        for &(idx, val) in &[
            (5 * SR, PCM16_LSB),
            (5 * SR, -PCM16_LSB),
            (5 * SR + 17, PCM16_LSB),
            (5 * SR, PCM24_LSB),
        ] {
            let mut samples = vec![0.0; 10 * SR];
            samples[idx] = val;
            let r = speech_range(&samples);
            assert_eq!(r, 4 * SR..(6 * SR + FRAME));
            assert!(r.contains(&idx));
        }

        let mut anchored = vec![0.0; 12 * SR];
        anchored[SR] = PCM16_LSB;
        anchored[7 * SR..8 * SR].fill(0.1);
        assert_eq!(speech_range(&anchored), 0..9 * SR);

        let near_zero = vec![1e-6_f32; 10 * SR];
        assert_eq!(speech_range(&near_zero), 0..10 * SR);
    }

    #[test]
    fn preserves_quiet_sustained_audio_with_or_without_loud_anchor() {
        let mut quiet_only = vec![0.0; 12 * SR];
        quiet_only[4 * SR..8 * SR].fill(5e-4);
        assert_eq!(speech_range(&quiet_only), 3 * SR..9 * SR);

        let mut quiet_then_loud = vec![0.0; 12 * SR];
        quiet_then_loud[SR..6 * SR].fill(5e-4);
        quiet_then_loud[7 * SR..8 * SR].fill(0.2);
        assert_eq!(speech_range(&quiet_then_loud), 0..9 * SR);

        // 7 s constant quiet before loud anchor (< 8 s ambient minimum): untouched.
        let mut constant_quiet_with_anchor = vec![5e-4; 10 * SR];
        constant_quiet_with_anchor[7 * SR..8 * SR].fill(0.2);
        assert_eq!(speech_range(&constant_quiet_with_anchor), 0..10 * SR);
    }

    #[test]
    fn trims_long_padding_and_respects_margin_and_min_trim_boundaries() {
        let mut long_padded = vec![0.0; 62 * SR];
        long_padded[30 * SR..32 * SR].fill(0.1);
        assert_eq!(speech_range(&long_padded), 29 * SR..33 * SR);

        let mut exact_cut = vec![0.0; 7 * SR];
        exact_cut[3 * SR..4 * SR].fill(0.1);
        assert_eq!(speech_range(&exact_cut), 2 * SR..5 * SR);

        let pad = TRIM_MARGIN + MIN_TRIM - 1;
        let mut below_cut = vec![0.0; pad + SR + pad];
        below_cut[pad..pad + SR].fill(0.1);
        assert_eq!(speech_range(&below_cut), 0..below_cut.len());
    }

    #[test]
    fn preserves_steady_noise_edges_and_trims_only_outer_digital_zeros() {
        let noise_only = steady_noise(12 * SR, 0.002);
        assert_eq!(speech_range(&noise_only), 0..12 * SR);

        // 5 s steady noise each side (< 8 s minimum ambient edge): untouched.
        let mut noisy_with_speech = steady_noise(12 * SR, 0.002);
        noisy_with_speech[5 * SR..7 * SR].fill(0.1);
        assert_eq!(speech_range(&noisy_with_speech), 0..12 * SR);

        let mut zero_padded_noise = vec![0.0; 12 * SR];
        zero_padded_noise[4 * SR..8 * SR].copy_from_slice(&steady_noise(4 * SR, 0.002));
        assert_eq!(speech_range(&zero_padded_noise), 3 * SR..9 * SR);
    }

    #[test]
    fn empty_and_all_digital_silence_return_empty_range() {
        assert_eq!(speech_range(&[]), 0..0);
        assert_eq!(speech_range(&[0.0]), 0..0);
        assert_eq!(speech_range(&[-0.0]), 0..0);
        assert_eq!(speech_range(&vec![0.0; 100]), 0..0);
        assert_eq!(speech_range(&vec![0.0; 10 * SR]), 0..0);

        let mixed_zeros: Vec<f32> = (0..10 * SR)
            .map(|i| if i % 2 == 0 { 0.0 } else { -0.0 })
            .collect();
        assert_eq!(speech_range(&mixed_zeros), 0..0);
    }

    #[test]
    fn handles_nonfinite_samples_without_panic_or_poisoning() {
        assert_eq!(speech_range(&vec![f32::NAN; 5 * SR]), 0..5 * SR);
        assert_eq!(speech_range(&vec![f32::INFINITY; 5 * SR]), 0..5 * SR);
        assert_eq!(speech_range(&vec![f32::NEG_INFINITY; 5 * SR]), 0..5 * SR);

        for bad in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            let mut s = vec![0.0; 10 * SR];
            s[5 * SR] = bad;
            assert_eq!(speech_range(&s), 4 * SR..(6 * SR + FRAME));
        }

        let mut early_nan = vec![0.0; 12 * SR];
        early_nan[SR] = f32::NAN;
        early_nan[7 * SR..8 * SR].fill(0.1);
        assert_eq!(speech_range(&early_nan), 0..9 * SR);

        let mut late_nan = vec![0.0; 12 * SR];
        late_nan[4 * SR..5 * SR].fill(0.1);
        late_nan[11 * SR] = f32::NAN;
        assert_eq!(speech_range(&late_nan), 3 * SR..12 * SR);
    }

    #[test]
    fn frame_alignment_handles_sine_zero_crossing_and_live_endpointer_is_unchanged() {
        let mut sine = vec![0.0; 12 * SR];
        for (i, slot) in sine[5 * SR..7 * SR].iter_mut().enumerate() {
            *slot = 0.1 * (2.0 * std::f32::consts::PI * 440.0 * i as f32 / SR as f32).sin();
        }
        assert_eq!(speech_range(&sine), 4 * SR..8 * SR);

        let mut ep = Endpointer::new();
        assert!(!ep.push(&vec![0.0; SR]));
        assert!(!ep.speech_started());
        assert!(!ep.is_voiced());

        assert!(!ep.push(&vec![0.1; 2 * FRAME]));
        assert!(!ep.speech_started());

        assert!(!ep.push(&vec![0.0; FRAME]));
        assert!(ep.push(&vec![0.1; 3 * FRAME]));
        assert!(ep.speech_started());
        assert!(ep.is_voiced());

        assert!(!ep.push(&vec![0.1; FRAME]));
        assert!(ep.is_voiced());
    }

    // -------------------------------------------------------------------------
    // New r3 adversarial tests
    // -------------------------------------------------------------------------

    #[test]
    fn trims_long_stationary_padding_both_sides_single_sided_and_unaligned() {
        // 20 s stationary noise + 2 s speech + 20 s stationary noise => 2 s margin each side.
        let mut both = steady_noise(42 * SR, 0.001);
        both[20 * SR..22 * SR].fill(0.1);
        assert_eq!(speech_range(&both), 18 * SR..24 * SR);

        // Single-sided 30 s leading stationary padding.
        let mut lead_only = steady_noise(32 * SR, 0.001);
        lead_only[30 * SR..32 * SR].fill(0.1);
        assert_eq!(speech_range(&lead_only), 28 * SR..32 * SR);

        // Single-sided 30 s trailing stationary padding.
        let mut trail_only = steady_noise(32 * SR, 0.001);
        trail_only[0..2 * SR].fill(0.1);
        assert_eq!(speech_range(&trail_only), 0..4 * SR);

        // Non-frame-aligned length (42 s + 17 samples): both edges still trim cleanly.
        let mut unaligned = steady_noise(42 * SR + 17, 0.001);
        unaligned[20 * SR..22 * SR].fill(0.1);
        assert_eq!(speech_range(&unaligned), 18 * SR..(24 * SR + FRAME));

        // Exact time-reversal symmetry on asymmetric long padding.
        let mut asym = steady_noise(42 * SR, 0.001);
        asym[15 * SR..17 * SR].fill(0.1);
        let r = speech_range(&asym);
        let rev: Vec<f32> = asym.iter().rev().copied().collect();
        let r_rev = speech_range(&rev);
        assert_eq!(r, 13 * SR..19 * SR);
        assert_eq!(r_rev, (asym.len() - r.end)..(asym.len() - r.start));
    }

    #[test]
    fn trims_long_am_pink_noise_padding_and_preserves_pure_am_pink() {
        // 30 s -65 dBFS AM pink noise on each side of a 2 s real-level phrase.
        let mut both_65 = am_pink_noise(62 * SR, -65.0, 0.5, 0.5, 0x1234_5678_9abc_def0);
        let phrase = speech_like_phrase(2 * SR, 0.08);
        let last_voiced = 98 * FRAME; // Last 40 ms is the proxy’s quiet valley.
        for (dst, &src) in both_65[30 * SR..32 * SR].iter_mut().zip(phrase.iter()) {
            *dst += src;
        }
        let r = speech_range(&both_65);
        assert!(r.start >= 27 * SR && r.start <= 28 * SR, "got {r:?}");
        assert!(r.end >= 30 * SR + last_voiced + AMBIENT_KEEP_MARGIN && r.end <= 35 * SR, "got {r:?}");

        // Deeper, slower AM pink noise (65% depth, 0.25 Hz / 4 s period) at -65 dBFS.
        let mut deep_am = am_pink_noise(62 * SR, -65.0, 0.65, 0.25, 0x0fed_cba9_8765_4321);
        for (dst, &src) in deep_am[30 * SR..32 * SR].iter_mut().zip(phrase.iter()) {
            *dst += src;
        }
        let r_deep = speech_range(&deep_am);
        assert!(r_deep.start >= 27 * SR && r_deep.start <= 28 * SR, "got {r_deep:?}");
        assert!(r_deep.end >= 30 * SR + last_voiced + AMBIENT_KEEP_MARGIN && r_deep.end <= 35 * SR, "got {r_deep:?}");

        // -55 dBFS 30 s single-sided AM pink noise + 2 s phrase.
        let mut single_55 = am_pink_noise(32 * SR, -55.0, 0.5, 0.5, 0x1122_3344_5566_7788);
        for (dst, &src) in single_55[30 * SR..32 * SR].iter_mut().zip(phrase.iter()) {
            *dst += src;
        }
        let r_55 = speech_range(&single_55);
        assert!(r_55.start >= 27 * SR && r_55.start <= 28 * SR, "got {r_55:?}");
        assert_eq!(r_55.end, 32 * SR);

        // -45 dBFS 15 s both-sided AM pink noise + 2 s phrase.
        let mut both_45 = am_pink_noise(32 * SR, -45.0, 0.5, 0.5, 0x8877_6655_4433_2211);
        let loud_phrase = speech_like_phrase(2 * SR, 0.2);
        for (dst, &src) in both_45[15 * SR..17 * SR].iter_mut().zip(loud_phrase.iter()) {
            *dst += src;
        }
        let r_45 = speech_range(&both_45);
        assert!(r_45.start >= 12 * SR && r_45.start <= 13 * SR, "got {r_45:?}");
        assert!(r_45.end >= 15 * SR + last_voiced + AMBIENT_KEEP_MARGIN && r_45.end <= 20 * SR, "got {r_45:?}");

        // Pure 30 s -65 dBFS AM pink noise alone (no interior audio): untouched.
        let pure_am = am_pink_noise(30 * SR, -65.0, 0.5, 0.5, 0xdead_beef_cafe_babe);
        assert_eq!(speech_range(&pure_am), 0..30 * SR);
    }

    #[test]
    fn preserves_short_transients_both_sides_inside_long_ambient_and_am_pink() {
        // Leading 40 ms transient inside anchor (1.0 s) on 20 s stationary noise.
        let mut lead_anchor = steady_noise(42 * SR, 0.001);
        lead_anchor[SR..SR + 2 * FRAME].fill(0.01);
        lead_anchor[20 * SR..22 * SR].fill(0.1);
        assert_eq!(speech_range(&lead_anchor), 0..24 * SR);

        // Mirror: trailing 40 ms transient inside anchor (40.96..41.0 s).
        let mut trail_anchor = steady_noise(42 * SR, 0.001);
        trail_anchor[20 * SR..22 * SR].fill(0.1);
        trail_anchor[41 * SR - 2 * FRAME..41 * SR].fill(0.01);
        assert_eq!(speech_range(&trail_anchor), 18 * SR..42 * SR);

        // Mid-padding leading 40 ms transient at 12.0 s: walk halts at 12.0 s, never skips to 20 s.
        let mut lead_mid = steady_noise(42 * SR, 0.001);
        lead_mid[12 * SR..12 * SR + 2 * FRAME].fill(0.01);
        lead_mid[20 * SR..22 * SR].fill(0.1);
        assert_eq!(speech_range(&lead_mid), 10 * SR..24 * SR);

        // Mirror: mid-padding trailing 40 ms transient at 29.96..30.0 s.
        let mut trail_mid = steady_noise(42 * SR, 0.001);
        trail_mid[20 * SR..22 * SR].fill(0.1);
        trail_mid[30 * SR - 2 * FRAME..30 * SR].fill(0.01);
        assert_eq!(speech_range(&trail_mid), 18 * SR..32 * SR);

        // 40 ms transient (-40 dBFS) at 1.0 s inside 30 s -65 dBFS AM pink noise.
        let mut am_transient = am_pink_noise(62 * SR, -65.0, 0.5, 0.5, 0x2468_ace0_1357_9bdf);
        am_transient[SR..SR + 2 * FRAME].fill(0.01);
        am_transient[30 * SR..32 * SR].fill(0.08);
        let r = speech_range(&am_transient);
        assert_eq!(r.start, 0);
        assert!(r.end >= 34 * SR && r.end <= 35 * SR, "got {r:?}");
    }

    #[test]
    fn preserves_quiet_word_with_loud_anchor_without_55db_gate() {
        // -75 dBFS steady noise (peak 3.02e-4 => rms ~1.78e-4 = -75 dBFS),
        // quiet 0.5 s word at -62 dBFS (well below stock MIN_SPEECH_DB = -55 dB) at 15.0..15.5 s,
        // loud anchor (-15 dBFS) at 25.5..27.5 s, trailing 15 s noise.
        let mut buf = steady_noise(42 * SR + SR / 2, 3.02e-4);
        buf[15 * SR..15 * SR + SR / 2].fill(8e-4); // -61.9 dBFS
        buf[25 * SR + SR / 2..27 * SR + SR / 2].fill(0.18); // -14.9 dBFS

        // Stock voiced_range misses the -62 dBFS word due to MIN_SPEECH_DB = -55 dB.
        assert_eq!(
            voiced_range(&buf),
            // Stock smoother carries one frame past the loud anchor.
            Some((25 * SR + SR / 2)..(27 * SR + SR / 2 + FRAME))
        );
        // r3 stops at the -62 dBFS word, trimming only pure outer noise.
        assert_eq!(speech_range(&buf), 13 * SR..(29 * SR + SR / 2));

        // Quiet opening word (0..2.1 s at -68 dBFS, +7 dB above -75 dBFS floor) before
        // 15 s noise and loud anchor: caught by two-sided sliding block drop check.
        let mut opening_quiet = steady_noise(19 * SR, 3.02e-4);
        opening_quiet[0..(2 * SR + SR / 10)].fill(4e-4); // -68 dBFS
        opening_quiet[17 * SR..19 * SR].fill(0.18);
        let r_open = speech_range(&opening_quiet);
        assert_eq!(r_open.start, 0);
        assert_eq!(r_open.end, 19 * SR);

        // A roughly +6.1 dB opening exceeds only the p90 drop threshold.
        let mut opening_p90 = steady_noise(19 * SR, 3.02e-4);
        opening_p90[0..(2 * SR + SR / 10)].fill(3.6e-4);
        opening_p90[17 * SR..19 * SR].fill(0.18);
        assert_eq!(speech_range(&opening_p90), 0..19 * SR);

        // Subtle sustained quiet word (+8 dB above -75 dBFS pink noise for 2 s at 14..16 s)
        // before loud anchor at 20..22 s: preserved by block-rise / frame check.
        let mut subtle = am_pink_noise(22 * SR, -75.0, 0.0, 0.0, 0x3141_5926_5358_9793);
        subtle[14 * SR..16 * SR].fill(4.5e-4); // -66.9 dBFS
        subtle[20 * SR..22 * SR].fill(0.18);
        let r_subtle = speech_range(&subtle);
        assert!(r_subtle.start <= 12 * SR, "quiet word clipped: {r_subtle:?}");
        assert_eq!(r_subtle.end, 22 * SR);
    }

    #[test]
    fn preserves_quiet_entire_phrase_and_trims_only_quieter_outer_noise() {
        // 20 s quiet syllabic phrase (-65 dBFS peak, below -55 dB), no loud anchor: untouched.
        let quiet_phrase = speech_like_phrase(20 * SR, 8e-4);
        assert_eq!(speech_range(&quiet_phrase), 0..20 * SR);

        // 20 s constant quiet audio (-66 dBFS), no loud anchor: untouched.
        let quiet_const = vec![5e-4; 20 * SR];
        assert_eq!(speech_range(&quiet_const), 0..20 * SR);

        // 20 s -85 dBFS room noise + 3 s quiet -65 dBFS phrase + 20 s -85 dBFS room noise:
        // outer room noise trimmed while the entire -65 dBFS phrase is preserved.
        let mut quiet_in_room = steady_noise(43 * SR, 1e-4); // ~ -84.6 dBFS RMS
        let phrase = speech_like_phrase(3 * SR, 8e-4);
        for (dst, &src) in quiet_in_room[20 * SR..23 * SR].iter_mut().zip(phrase.iter()) {
            *dst += src;
        }
        let r = speech_range(&quiet_in_room);
        assert!(r.start >= 17 * SR && r.start <= 18 * SR, "got {r:?}");
        assert!(r.end >= 24 * SR && r.end <= 26 * SR, "got {r:?}");
    }

    #[test]
    fn handles_nonfinite_inside_long_ambient_padding() {
        // Long all-nonfinite buffers stay untouched.
        for bad in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            assert_eq!(speech_range(&vec![bad; 20 * SR]), 0..20 * SR);
        }

        // Nonfinite inside leading anchor (1 s) halts leading trim while trailing trims.
        for bad in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            let mut s = steady_noise(42 * SR, 0.001);
            s[SR] = bad;
            s[20 * SR..22 * SR].fill(0.1);
            assert_eq!(speech_range(&s), 0..24 * SR);
        }

        // Mid-padding NaN at 12 s halts leading walk at 12 s and is preserved with 2 s margin.
        let mut mid_nan = steady_noise(42 * SR, 0.001);
        mid_nan[12 * SR] = f32::NAN;
        mid_nan[20 * SR..22 * SR].fill(0.1);
        assert_eq!(speech_range(&mid_nan), 10 * SR..24 * SR);

        // NaN inside speech interior does not poison interior contrast confirmation.
        let mut inner_nan = steady_noise(42 * SR, 0.001);
        inner_nan[20 * SR..22 * SR].fill(0.1);
        inner_nan[20 * SR] = f32::NAN;
        assert_eq!(speech_range(&inner_nan), 18 * SR..24 * SR);
    }

    #[test]
    fn handles_one_sample_extremes_without_overflow_underflow_or_clipping() {
        let subnormal = f32::from_bits(1);

        // 1-sample buffers across full IEEE-754 range.
        assert_eq!(speech_range(&[0.0]), 0..0);
        assert_eq!(speech_range(&[-0.0]), 0..0);
        for val in [
            subnormal,
            -subnormal,
            f32::MIN_POSITIVE,
            1.0,
            f32::MAX,
            f32::MIN,
            f32::NAN,
            f32::INFINITY,
            f32::NEG_INFINITY,
        ] {
            assert_eq!(speech_range(&[val]), 0..1);
        }

        // Single extreme sample in 10 s zeros: preserved with exact-zero margin.
        for val in [subnormal, f32::MIN_POSITIVE, f32::MAX, -f32::MAX] {
            let mut s = vec![0.0; 10 * SR];
            s[5 * SR] = val;
            let r = speech_range(&s);
            assert_eq!(r, 4 * SR..(6 * SR + FRAME));
            assert!(r.contains(&(5 * SR)));
        }

        // Single-sample spikes (including 0.004 which moves 20 ms RMS by only +0.58 dB,
        // caught by peak_db, up through f32::MAX) inside 20 s stationary noise.
        for spike in [0.004_f32, 0.02, 1.0, f32::MAX] {
            // Inside leading anchor (1.0 s).
            let mut lead_a = steady_noise(42 * SR, 0.001);
            lead_a[SR] = spike;
            lead_a[20 * SR..22 * SR].fill(0.1);
            assert_eq!(speech_range(&lead_a), 0..24 * SR);

            // Mid leading walk (12.0 s).
            let mut lead_m = steady_noise(42 * SR, 0.001);
            lead_m[12 * SR] = spike;
            lead_m[20 * SR..22 * SR].fill(0.1);
            assert_eq!(speech_range(&lead_m), 10 * SR..24 * SR);

            // Inside trailing anchor (41.0 s).
            let mut trail_a = steady_noise(42 * SR, 0.001);
            trail_a[20 * SR..22 * SR].fill(0.1);
            trail_a[41 * SR] = spike;
            assert_eq!(speech_range(&trail_a), 18 * SR..42 * SR);
        }

        // Long uniform extreme-magnitude buffers: no f64 overflow/underflow, untouched.
        assert_eq!(speech_range(&vec![f32::MAX; 20 * SR]), 0..20 * SR);
        assert_eq!(speech_range(&vec![subnormal; 20 * SR]), 0..20 * SR);
    }
}
