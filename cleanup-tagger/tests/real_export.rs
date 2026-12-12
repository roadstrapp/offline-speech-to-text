use cleanup_tagger::{Asr, Tagger};
use std::{
    path::Path,
    time::{Duration, Instant},
};

/// Run only against the separately obtained, pinned schema-3 ONNX archive.
#[test]
#[ignore = "requires HEX_CLEANUP_MODEL_DIR"]
fn real_model_changes_text_and_keeps_structured_surfaces() {
    let folder = std::env::var("HEX_CLEANUP_MODEL_DIR").unwrap();
    let start = Instant::now();
    let model = Tagger::load(Path::new(&folder)).expect("load and warm up real export");
    eprintln!("load_ms={}", start.elapsed().as_millis());
    let mut changed = 0;
    let terms = vec!["useState".into()];
    for asr in [Asr::Qwen3, Asr::Parakeet, Asr::Apple] {
        for casual in [false, true] {
            for text in [
                "We can, uh, ship today.",
                "Keep useState and --no-verify unchanged.",
                "Let's meet at 1830.",
                "Send the report on Tuesday, no wait, Wednesday.",
            ] {
                let start = Instant::now();
                let result = model.cleanup(text, asr, casual, &terms, None).unwrap();
                assert!(!result.text.is_empty());
                if text.contains("useState") {
                    assert_eq!(result.text, text);
                }
                changed += usize::from(result.text != text);
                eprintln!(
                    "{} casual={casual} latency_ms={:.3} {text:?} -> {:?} actions={:?}",
                    asr.name(),
                    start.elapsed().as_secs_f64() * 1e3,
                    result.text,
                    result.actions
                );
            }
        }
    }
    for asr in [Asr::Qwen3, Asr::Parakeet] {
        for raw in [
            "We should put the blue folder on the top shelf.",
            "Do not send $17.90 to the old address.",
            "Keep useState and --no-verify unchanged.",
        ] {
            assert_eq!(
                model
                    .cleanup_conservative(raw, asr, false, &[], None)
                    .unwrap()
                    .text,
                raw
            );
        }
        assert_eq!(
            model
                .cleanup_conservative("We can, uh, ship today.", asr, false, &[], None)
                .unwrap()
                .text,
            "We can ship today."
        );
    }
    let prefix = "npub is the public key";
    assert_eq!(
        model
            .cleanup_conservative(prefix, Asr::Qwen3, false, &["npub".into()], None)
            .unwrap()
            .text,
        prefix
    );
    let split_term = "Call One—um now.";
    for (saved, expected) in [
        (vec!["One—um".into()], split_term),
        (vec![], "Call One now."),
    ] {
        assert_eq!(
            model
                .cleanup_conservative(split_term, Asr::Qwen3, false, &saved, None)
                .unwrap()
                .text,
            expected
        );
    }
    assert!(changed > 0, "real inference must exercise edits");
    let whitespace = " \n\t  \n ";
    assert_eq!(
        model
            .cleanup(whitespace, Asr::Qwen3, false, &[], None)
            .unwrap()
            .text,
        whitespace
    );
    assert!(
        model
            .cleanup(
                "We can ship.",
                Asr::Qwen3,
                false,
                &[],
                Some(Instant::now() - Duration::from_secs(1))
            )
            .is_err()
    );
    let long = "We can verify the build before we ship today. ".repeat(80);
    let result = model.cleanup(&long, Asr::Qwen3, false, &[], None).unwrap();
    assert_eq!(result.actions[0].len(), long.split_whitespace().count());
}
