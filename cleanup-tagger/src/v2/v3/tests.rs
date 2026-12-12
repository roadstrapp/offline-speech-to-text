use super::*;
use serde_json::json;

fn fixture() -> String {
    json!({
        "schema_version":3,"max_seq_len":512,"expected_folded_matmuls":45,"prefix_tokens":false,
        "action_crf":{"start":vec![0.;15],"end":vec![0.;15],"trans":vec![vec![0.;15];15]},
        "punct_pair":{"weight":vec![vec![0.;131];9],"bias":vec![0.;9]},
        "decode":{"delete_openers":true,"min_punct_edit_prob":0.5},
        "schema":{"heads":{
            "action":crf::ACTION_NAMES,"punct_edit":config::PUNCT_NAMES,"case_edit":config::CASE_NAMES,
            "span":super::super::decode::SPAN_NAMES
        }}
    }).to_string()
}
pub(in crate::v2) fn config() -> Config {
    Config::parse(&fixture()).unwrap()
}
fn keep(count: usize) -> Vec<Logits> {
    (0..count)
        .map(|_| {
            let mut l = Logits::default();
            l.action[0] = 20.;
            l.case[0] = 20.;
            l.span[0] = 20.;
            l
        })
        .collect()
}
#[test]
fn schema_rejects_wrong_versions_dimensions_labels_and_thresholds() {
    let c = config();
    assert_eq!(c.expected_folded_matmuls, 45);
    assert_eq!(config::OUTPUTS.len(), 5);
    for (from, to) in [
        ("\"schema_version\":3", "\"schema_version\":4"),
        ("B_OPENER", "DELETE_OPENER"),
        ("\"max_seq_len\":512", "\"max_seq_len\":2"),
    ] {
        assert!(Config::parse(&fixture().replace(from, to)).is_err());
    }
    let mut j: serde_json::Value = serde_json::from_str(&fixture()).unwrap();
    j["punct_pair"]["weight"] = json!([[1.]]);
    assert!(Config::parse(&j.to_string()).is_err());
    assert!(Logits::from_heads(&[vec![0.; 15]], 1).is_err());
    let heads: Vec<_> = config::WIDTHS.iter().map(|w| vec![0.; 2 * w]).collect();
    assert_eq!(Logits::from_heads(&heads, 2).unwrap().len(), 2);
    let mut bad = heads;
    bad[0][0] = f32::NAN;
    assert!(Logits::from_heads(&bad, 2).is_err());
}
#[test]
fn all_keep_is_byte_identical_and_unpunctuated_nonseams_cannot_change() {
    let mut c = config();
    c.punct_pair.bias[0] = 20.;
    for text in [
        "  So—um—the “useState”\t",
        "中文 and English。",
        "--no-verify  https://x.test/a--b",
        "“hi,” she said.",
    ] {
        let atoms = Atoms::new(text);
        let logits = keep(atoms.items.len());
        for asr in [Asr::Qwen3, Asr::Apple] {
            assert_eq!(
                decode(&atoms, &logits, &c, asr, &ProtectedTerms::default())
                    .unwrap()
                    .0,
                text
            );
        }
    }
}
#[test]
fn surviving_pairs_strip_only_the_deletion_seam_and_keep_code() {
    let atoms = Atoms::new("We can, uh, ship");
    let mut logits = keep(4);
    logits[2].action[0] = 0.;
    logits[2].action[3] = 20.;
    let mut c = config();
    c.punct_pair.bias[1] = 20.;
    let (text, states, _) =
        decode(&atoms, &logits, &c, Asr::Qwen3, &ProtectedTerms::default()).unwrap();
    assert_eq!(text, "We can ship");
    assert_eq!(states, [0, 0, 3, 0]);
    let atoms = Atoms::new("useState uh, works");
    let mut logits = keep(3);
    logits[1].action[0] = 0.;
    logits[1].action[3] = 20.;
    logits[0].case[0] = 0.;
    logits[0].case[3] = 20.;
    c.punct_pair.bias[1] = 0.;
    c.punct_pair.bias[3] = 20.;
    assert_eq!(
        decode(&atoms, &logits, &c, Asr::Qwen3, &ProtectedTerms::default())
            .unwrap()
            .0,
        "useState works"
    );
}
#[test]
fn a_protected_atom_restores_the_entire_structural_span() {
    let atoms = Atoms::new("I useState now");
    let mut logits = keep(3);
    logits[0].action = [0.; 15];
    logits[0].action[8] = 20.;
    logits[1].action = [0.; 15];
    logits[1].action[10] = 20.;
    let result = decode(
        &atoms,
        &logits,
        &config(),
        Asr::Qwen3,
        &ProtectedTerms::default(),
    )
    .unwrap();
    assert_eq!(result.0, "I useState now");
    assert_eq!(result.1, [0, 0, 0]);
    assert_eq!(result.2, 2);
}

#[test]
fn preview_keeps_saved_entry_case_and_allows_punctuation_around_it() {
    let atoms = Atoms::new("npub found white Noise and White mice");
    let mut logits = keep(atoms.items.len());
    for (index, edit) in [(0, 1), (1, 1), (2, 1), (3, 2), (5, 2)] {
        logits[index].case = [0.; 4];
        logits[index].case[edit] = 20.;
    }
    let mut c = config();
    c.punct_pair.weight[3][0] = 20.;
    for index in [0, 2, 3, 6] {
        logits[index].left[0] = 1.;
    }
    let saved = ProtectedTerms::new(["npub", "White Noise"]);
    assert_eq!(
        decode_with_policy(&atoms, &logits, &c, Asr::Parakeet, &saved, true)
            .unwrap()
            .0,
        "npub. Found white Noise. and white mice."
    );
}

#[test]
fn preview_uses_complete_saved_entries_with_literal_internal_boundaries() {
    let saved = ProtectedTerms::new(["White Noise"]);
    for (raw, expected) in [
        ("(white Noise),", "(white Noise),"),
        ("White Noise!", "White Noise!"),
        ("White, Noise", "white, noise"),
        ("White—Noise", "white—noise"),
        ("White Noises", "white noises"),
    ] {
        let atoms = Atoms::new(raw);
        let mut logits = keep(atoms.items.len());
        for logit in &mut logits {
            logit.case = [0.; 4];
            logit.case[2] = 20.;
        }
        assert_eq!(
            decode_with_policy(&atoms, &logits, &config(), Asr::Qwen3, &saved, true)
                .unwrap()
                .0,
            expected
        );
    }
}

#[test]
fn preview_keeps_saved_punctuation_and_edits_surrounding_text() {
    let mut c = config();
    c.punct_pair.bias[1] = 20.;
    for (raw, saved, expected) in [
        ("Refer to One—Two.", "One—Two", "refer to One—Two"),
        ("Refer to One—Two.", "One Two", "refer to one two"),
        ("Refer to One Two.", "One—Two", "refer to one two"),
        ("Look at one--Two.", "One--Two", "look at one--Two"),
        ("—one is here.", "—One", "—one is here"),
        ("—one is here.", "One", "—ONE is here"),
        ("Look at One— now.", "One—", "look at One— now"),
        ("Look at One!— now.", "One—", "look at one now"),
        (
            "Send it to Yahoo! after lunch.",
            "Yahoo!",
            "send it to Yahoo! after lunch",
        ),
        (
            "Send it to Yahoo! after lunch.",
            "Yahoo",
            "send it to Yahoo after lunch",
        ),
        (
            "Send it to (Yahoo!,) after lunch.",
            "Yahoo!",
            "send it to (Yahoo!) after lunch",
        ),
    ] {
        let atoms = Atoms::new(raw);
        let mut logits = keep(atoms.items.len());
        for logit in &mut logits {
            logit.case = [0.; 4];
            logit.case[2] = 20.;
        }
        if raw.starts_with('—') {
            logits[0].case = [0., 0., 0., 20.];
        }
        let saved_terms = ProtectedTerms::new([saved]);
        assert_eq!(
            decode_with_policy(&atoms, &logits, &c, Asr::Qwen3, &saved_terms, true)
                .unwrap()
                .0,
            expected,
            "{raw:?} with saved term {saved:?}"
        );
    }
}

#[test]
fn preview_keeps_hesitation_shaped_atoms_inside_saved_delimiters() {
    let mut c = config();
    c.punct_pair.bias[1] = 20.;
    let saved = ProtectedTerms::new(["One—Um"]);
    for (raw, filler, expected) in [
        ("Call One—Um now.", 2, "Call One—Um now."),
        ("Call Um now.", 1, "Call now"),
    ] {
        let atoms = Atoms::new(raw);
        let mut logits = keep(atoms.items.len());
        logits[filler].action = [0.; 15];
        logits[filler].action[3] = 20.;
        assert_eq!(
            decode_with_policy(&atoms, &logits, &c, Asr::Qwen3, &saved, true)
                .unwrap()
                .0,
            expected,
        );
    }
}

#[test]
fn tail_terminal_migration_and_surface_masks_are_delta_only() {
    let atoms = Atoms::new("Ship it, uh.  ");
    let mut logits = keep(3);
    logits[2].action = [0.; 15];
    logits[2].action[3] = 20.;
    let mut c = config();
    c.punct_pair.bias[3] = 20.;
    assert_eq!(
        decode(&atoms, &logits, &c, Asr::Qwen3, &ProtectedTerms::default())
            .unwrap()
            .0,
        "Ship it.  "
    );

    // A colon is not an allowed Qwen seam edit, even with dominant logits.
    c.punct_pair.bias[3] = 0.;
    c.punct_pair.bias[6] = 40.;
    assert_eq!(
        decode(&atoms, &logits, &c, Asr::Qwen3, &ProtectedTerms::default())
            .unwrap()
            .0,
        "Ship it,  "
    );

    // Parakeet can punctuate an unpunctuated gap, not overwrite a raw comma.
    let atoms = Atoms::new("We can, ship");
    c.punct_pair.bias[6] = 0.;
    c.punct_pair.bias[3] = 20.;
    let text = decode(
        &atoms,
        &keep(3),
        &c,
        Asr::Parakeet,
        &ProtectedTerms::default(),
    )
    .unwrap()
    .0;
    assert_eq!(text, "We. can, ship.");
}

#[test]
fn itn_tail_uses_the_next_survivor_and_never_formats_half_a_run() {
    let atoms = Atoms::new("two hundred uh.");
    let mut logits = keep(3);
    logits[0].span[0] = 0.;
    logits[0].span[1] = 20.;
    logits[1].span[0] = 0.;
    logits[1].span[2] = 20.;
    logits[2].action = [0.; 15];
    logits[2].action[3] = 20.;
    let mut c = config();
    c.punct_pair.bias[3] = 20.;
    assert_eq!(
        decode(&atoms, &logits, &c, Asr::Qwen3, &ProtectedTerms::default())
            .unwrap()
            .0,
        "200."
    );

    logits[1].action = [0.; 15];
    logits[1].action[3] = 20.;
    c.punct_pair.bias[3] = 0.;
    c.punct_pair.bias[0] = 20.;
    assert_eq!(
        decode(&atoms, &logits, &c, Asr::Qwen3, &ProtectedTerms::default())
            .unwrap()
            .0,
        "two"
    );
}

#[test]
fn punctuated_asr_repairs_raw_clause_marks_with_its_own_threshold() {
    for asr in [Asr::Qwen3, Asr::Apple] {
        for (raw, edit, case_at, case_edit, expected) in [
            ("It runs. For an hour", 1, 2, 2, "It runs for an hour"),
            ("An hour, maybe later", 3, 2, 1, "An hour. Maybe later"),
            ("It runs. for an hour", 2, 0, 0, "It runs, for an hour"),
        ] {
            let atoms = Atoms::new(raw);
            let mut logits = keep(atoms.items.len());
            logits[case_at].case = [0.; 4];
            logits[case_at].case[case_edit] = 20.;
            let mut c = config();
            c.punct_pair.bias[edit] = 20.;
            assert_eq!(
                decode(&atoms, &logits, &c, asr, &ProtectedTerms::default())
                    .unwrap()
                    .0,
                expected
            );
            // Lower confidence must retain the recognizer's punctuation.
            c.punct_pair.bias[edit] = 2.;
            assert_eq!(
                decode(
                    &atoms,
                    &keep(atoms.items.len()),
                    &c,
                    asr,
                    &ProtectedTerms::default()
                )
                .unwrap()
                .0,
                raw
            );
        }
        let atoms = Atoms::new("plain words stay");
        let mut c = config();
        c.punct_pair.bias[3] = 20.;
        assert_eq!(
            decode(&atoms, &keep(3), &c, asr, &ProtectedTerms::default())
                .unwrap()
                .0,
            "plain words stay"
        );
    }
    let mut json: serde_json::Value = serde_json::from_str(&fixture()).unwrap();
    assert_eq!(config().decode.min_nonseam_punct_edit_prob, 0.85);
    json["decode"]["min_nonseam_punct_edit_prob"] = json!(1.1);
    assert!(Config::parse(&json.to_string()).is_err());
}

#[test]
fn integer_seam_punctuation_is_editable_but_structured_tokens_are_locked() {
    for (word, expected) in [
        ("1800,", "1800?"),
        ("2026.", "2026?"),
        ("3.14,", "3.14,"),
        ("v3.6,", "v3.6,"),
        ("useState,", "useState,"),
        ("main.rs,", "main.rs,"),
        ("a_b,", "a_b,"),
        ("a-b,", "a-b,"),
        ("x@y.test,", "x@y.test,"),
    ] {
        let raw = format!("{word} uh");
        let atoms = Atoms::new(&raw);
        let mut logits = keep(2);
        logits[1].action = [0.; 15];
        logits[1].action[3] = 20.;
        let mut c = config();
        c.punct_pair.bias[4] = 20.;
        assert_eq!(
            decode(&atoms, &logits, &c, Asr::Qwen3, &ProtectedTerms::default())
                .unwrap()
                .0,
            expected
        );
    }
}

#[test]
fn v3_formats_anchored_clocks_without_changing_other_whitespace() {
    let raw = "  at 1800\tand from 9 to 17, 30 local  ";
    let atoms = Atoms::new(raw);
    let mut c = config();
    c.punct_pair.bias[0] = 20.;
    assert_eq!(
        decode(
            &atoms,
            &keep(atoms.items.len()),
            &c,
            Asr::Qwen3,
            &ProtectedTerms::default()
        )
        .unwrap()
        .0,
        "  at 18:00\tand from 9:00 to 17:30 local  "
    );
}

#[test]
fn itn_outputs_lock_casing_and_punctuation() {
    for (raw, span, expected) in [
        ("use state", 7, "useState"),
        ("priya at example dot com", 3, "priya@example.com"),
        ("foo underscore bar", 7, "foo_bar"),
    ] {
        let atoms = Atoms::new(raw);
        for case in [1, 3] {
            let mut logits = keep(atoms.items.len());
            for (i, row) in logits.iter_mut().enumerate() {
                row.span = [0.; 11];
                row.span[if i == 0 { span } else { span + 1 }] = 20.;
            }
            logits[0].case = [0.; 4];
            logits[0].case[case] = 20.;
            assert_eq!(
                decode(
                    &atoms,
                    &logits,
                    &config(),
                    Asr::Qwen3,
                    &ProtectedTerms::default()
                )
                .unwrap()
                .0,
                expected
            );
        }
    }
}

#[test]
fn eos_cannot_add_layout_and_cjk_punctuation_is_locked() {
    for edit in [7, 8] {
        let atoms = Atoms::new("hello uh");
        let mut logits = keep(2);
        logits[1].action = [0.; 15];
        logits[1].action[3] = 20.;
        let mut c = config();
        c.punct_pair.bias[edit] = 30.;
        assert_eq!(
            decode(
                &atoms,
                &logits,
                &c,
                Asr::Parakeet,
                &ProtectedTerms::default()
            )
            .unwrap()
            .0,
            "hello"
        );
    }
    let atoms = Atoms::new("中文。");
    let mut c = config();
    c.punct_pair.bias[3] = 30.;
    assert_eq!(
        decode(
            &atoms,
            &keep(atoms.items.len()),
            &c,
            Asr::Parakeet,
            &ProtectedTerms::default()
        )
        .unwrap()
        .0,
        "中文。"
    );
}

#[test]
fn conservative_policy_keeps_whole_line_when_meaningful_deletion_is_vetoed() {
    let atoms = Atoms::new("We should put, uh, the folder away.");
    let mut logits = keep(atoms.items.len());
    // Wrong high-confidence restart/opener and real filler are separated
    // by a kept token. Don't reinterpret the weak filler score on "We".
    logits[0].action = [0.; 15];
    logits[0].action[1] = 30.;
    logits[0].action[3] = 5.;
    logits[1].action = [0.; 15];
    logits[1].action[2] = 30.;
    logits[3].action = [0.; 15];
    logits[3].action[3] = 30.;
    let mut c = config();
    c.punct_pair.bias[1] = 20.;
    // Model expected "Put" to become the first word of the sentence.
    logits[2].case[0] = 0.;
    logits[2].case[1] = 30.;
    let (text, states, _) = decode_with_policy(
        &atoms,
        &logits,
        &c,
        Asr::Qwen3,
        &ProtectedTerms::default(),
        true,
    )
    .unwrap();
    assert_eq!(text, "We should put, uh, the folder away.");
    assert_eq!(states, [0, 0, 0, 0, 0, 0, 0]);
}

#[test]
fn conservative_policy_keeps_acronyms_quotes_and_entire_mixed_span() {
    for text in ["ER now", "UM now", "\"um\" now", "um well now", "10 um now"] {
        let atoms = Atoms::new(text);
        let mut logits = keep(atoms.items.len());
        let filler = usize::from(text.starts_with("10 "));
        logits[filler].action = [0.; 15];
        logits[filler].action[3] = 30.;
        if text.starts_with("um well") {
            // Adjacent non-filler deletion means the complete proposed span
            // is rejected, even when one atom is an allowed hesitation.
            logits[1].action = [0.; 15];
            logits[1].action[3] = 30.;
        }
        let mut c = config();
        c.punct_pair.bias[0] = 20.;
        let (_, states, _) = decode_with_policy(
            &atoms,
            &logits,
            &c,
            Asr::Qwen3,
            &ProtectedTerms::default(),
            true,
        )
        .unwrap();
        assert!(states.iter().all(|&state| state == 0), "{text}: {states:?}");
    }
}

#[test]
fn conservative_policy_does_not_promote_a_weak_hesitation_prediction() {
    let atoms = Atoms::new("um now");
    let mut logits = keep(atoms.items.len());
    logits[0].action = [0.; 15];
    logits[0].action[7] = 30.;
    logits[0].action[3] = 5.;
    let c = config();
    let protected = ProtectedTerms::default();
    let (_, raw, _) = decode(&atoms, &logits, &c, Asr::Qwen3, &protected).unwrap();
    assert_eq!(raw, [7, 0]);
    let (_, conservative, _) =
        decode_with_policy(&atoms, &logits, &c, Asr::Qwen3, &protected, true).unwrap();
    assert_eq!(conservative, [0, 0]);
}
