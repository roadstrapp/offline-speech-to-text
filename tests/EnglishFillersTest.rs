#[allow(dead_code)]
#[path = "../src/dictation_artifacts.rs"]
mod dictation_artifacts;
#[path = "../src/english_fillers.rs"]
mod english_fillers;
#[allow(dead_code)]
#[path = "../src/granite_acoustic.rs"]
mod granite_acoustic;
#[path = "../src/personal_corrections.rs"]
mod personal_corrections;
#[path = "../src/preferred_terms.rs"]
mod preferred_terms;
#[path = "../src/transcript_cleanup.rs"]
mod transcript_cleanup;
use transcript_cleanup::OutputLanguage;
#[path = "../src/transcript_guard.rs"]
mod transcript_guard;

#[test]
fn recapitalization_preserves_offsets_across_unicode_case_changes() {
    for (raw, expected) in [
        ("Ready. Uh ﬁle. Uh ﬁle.", "Ready. FIle. FIle."),
        ("Ready. Uh ɐbc. Uh ɐbc.", "Ready. Ɐbc. Ɐbc."),
        ("Um Uh\nﬁle", "\nFIle"),
    ] {
        assert_eq!(english_fillers::remove_fillers(raw), expected);
    }
    let raw = "Um Uh\nﬁle";
    let start = raw.find('ﬁ').unwrap();
    assert_eq!(
        english_fillers::remove_with_protected_owned(raw.to_owned(), &[start..raw.len()]),
        "\nﬁle",
    );
}

#[test]
fn filler_period_cleanup_keeps_sentence_boundaries_and_same_line_words() {
    for (raw, expected) in [
        ("It's ready. Um. We can go.", "It's ready. We can go."),
        ("Done. Um. iOS works.", "Done. iOS works."),
        ("Done. um. over", "Done. Over"),
        ("Ready? Um. Yes.", "Ready? Yes."),
        ("Ready. Um.", "Ready."),
        ("Ready. Um.   ", "Ready."),
        ("Ready. Um. Uh. Next", "Ready. Next"),
        ("Ready. Um. Uh.", "Ready."),
        ("Ready!Uh um um. iOS works.", "Ready! iOS works."),
        ("Ready. Uh (uh) um. iOS works.", "Ready. iOS works."),
        ("I think uh. We can go.", "I think. We can go."),
        ("I think uh um. We can go.", "I think. We can go."),
        ("I, uh, uh. Okay", "I. Okay"),
        ("I think um... yes.", "I think... yes."),
        ("I think um? Yes.", "I think? Yes."),
        ("Ready. Um. \nNext", "Ready.\nNext"),
        ("Ready. Um. Uh. \r\nNext", "Ready.\r\nNext"),
    ] {
        assert_eq!(transcript_cleanup::finish(raw.to_owned(), OutputLanguage::English, None, None), expected, "{raw:?}");
    }
    for raw in [
        "Ready.\nUm. Next", "I think\n  uh. Next", "Ready.\n, uh. Next",
        "I thought... um. Then I stopped.", "Well… Um. Tell me.",
        "Ready. Um. . . we can go.", "Ready. Um. … we can go.",
        "Read J. Um. I went.", "See U.S. Um. We can go.", "NASA. Um. Okay.",
        "Version 3.5. Um.", "See example.info.\tUm. We can go.",
        "Read folder/ready. Um. We can go.", "Ready., Um. Next", "Note: um. Next",
        "He said \"ready.\" Um. Next", "He said \"Um.\" and left.",
    ] {
        assert_eq!(transcript_cleanup::finish(raw.to_owned(), OutputLanguage::English, None, None), raw);
    }
}

#[test]
fn filler_period_cleanup_respects_protected_bytes_and_language() {
    let raw = "Ready. Um. We can go.";
    let filler = raw.find("Um.").unwrap();
    for range in [filler + 2..filler + 3, filler + 3..filler + 4] {
        assert_eq!(english_fillers::remove_with_protected_owned(raw.to_owned(), &[range]), raw);
    }
    let raw = "I think uh um. We can go.";
    let space_after_think = raw.find(" uh").unwrap();
    assert_eq!(english_fillers::remove_with_protected_owned(raw.to_owned(), &[space_after_think..space_after_think + 1]),
        "I think um. We can go.");

    let raw = "I think that you are ready. Um. They should go.";
    let finish = |language| transcript_cleanup::finish(raw.to_owned(), language, None, None);
    assert_eq!(finish(OutputLanguage::Unknown), "I think that you are ready. They should go.");
    assert_eq!(finish(OutputLanguage::Other), raw);
}

#[test]
fn filler_chains_leave_dictionary_and_caller_spellings_intact() {
    let rules = personal_corrections::parse("brand => iOS\nstatus => Ready.\n").unwrap();
    let finish = |raw: &str| transcript_cleanup::finish(raw.to_owned(), OutputLanguage::English, None, Some(&rules));
    assert_eq!(finish("Ready!Uh um um. brand works."), "Ready! iOS works.");
    assert_eq!(finish("Ready. Uh (uh) brand works."), "Ready. iOS works.");
    assert_eq!(finish("Ready. Uh uh? brand works."), "Ready.? iOS works.");
    assert_eq!(finish("Um.\r\nUh Um. . brand works."), ". iOS works.");
    assert_eq!(finish("status Um. brand works."), "Ready. iOS works.");
    let terms = vec!["iOS".to_owned()];
    assert_eq!(transcript_cleanup::finish("Ready. Um. IOS works.".to_owned(), OutputLanguage::English, Some(&terms), None), "Ready. iOS works.");
    assert_eq!(transcript_cleanup::finish_request("Ready!Uh Um uh. IOS works.".to_owned(), OutputLanguage::English, None, None, &[], &terms), "Ready! IOS works.");
}

#[test]
fn final_cleanup_preserves_explicit_intent_and_remaps_changed_offsets() {
    let rules =
        personal_corrections::parse("uh huh => acknowledgement\nintent => Um\nbrand => iOS\n")
            .unwrap();
    let terms = vec!["Parakeet".to_string(), "UM".to_string()];
    let finish = |text: &str, english| {
        transcript_cleanup::finish(text.to_string(), if english { OutputLanguage::English } else { OutputLanguage::Other }, Some(&terms), Some(&rules))
    };
    assert_eq!(
        finish("uh huh um we agree", true),
        "acknowledgement UM we agree"
    );
    assert_eq!(finish("enpop intent uh end", true), "enpop Um end");
    assert_eq!(finish("parakeat intent uh end", true), "Parakeet Um end");
    assert_eq!(finish("paraket intent uh end", true), "Parakeet Um end");
    assert_eq!(finish("Uh, brand works", true), "iOS works");
    assert_eq!(finish("Uh\nbrand works", true), "\niOS works");
    assert_eq!(finish("Uh,\nbrand works", true), "\niOS works");
    assert_eq!(finish("I uh think um so", false), "I uh think UM so");
    let raw = "um, `uh` and folder/um are literal";
    assert_eq!(
        transcript_cleanup::finish(raw.to_string(), OutputLanguage::English, None, None),
        "`uh` and folder/um are literal"
    );
}

#[test]
fn earlier_length_changing_preferred_names_preserve_later_correction_ranges() {
    let rules = personal_corrections::parse("intent => Uh um\n").unwrap();
    let terms = vec!["npub".to_string()];
    let text = "en pop intent uh finish";
    assert_eq!(
        transcript_cleanup::finish(text.to_string(), OutputLanguage::English, Some(&terms), Some(&rules)),
        "npub Uh um finish"
    );
}

#[test]
fn corrections_match_raw_text_without_filler_induced_rule_chaining() {
    let rules = personal_corrections::parse("alpha beta => intended\n").unwrap();
    assert_eq!(
        transcript_cleanup::finish("alpha uh beta".to_string(), OutputLanguage::English, None, Some(&rules)),
        "alpha beta"
    );
}

#[test]
fn clearly_english_text_is_cleaned_when_the_model_reports_no_language() {
    let text = "And he also has some kind of training for flow state for the masses. Uh look it up and tell me what it is.";
    assert_eq!(
        transcript_cleanup::finish(text.to_string(), OutputLanguage::Unknown, None, None),
        "And he also has some kind of training for flow state for the masses. Look it up and tell me what it is."
    );
    // Not enough evidence of English: leave `uh`/`um` alone.
    assert_eq!(
        transcript_cleanup::finish("Das ist um zehn Uhr".to_string(), OutputLanguage::Unknown, None, None),
        "Das ist um zehn Uhr"
    );
}

#[test]
fn non_english_language_evidence_prevents_english_guessing() {
    for text in ["Se for um problema, quando for possível", "Das Meeting um zehn is about the release and the deadline"] {
        assert_eq!(transcript_cleanup::finish(text.to_string(), OutputLanguage::Other, None, None), text);
    }
    assert_eq!(OutputLanguage::English.combine(OutputLanguage::Other), OutputLanguage::Other);
    assert_eq!(OutputLanguage::Unknown.combine(OutputLanguage::Other), OutputLanguage::Other);
}

#[test]
fn portuguese_article_is_preserved_even_when_language_is_unknown() {
    let text = "Se for um problema, quando for possível";
    assert_eq!(transcript_cleanup::finish(text.to_string(), OutputLanguage::Unknown, None, None), text);
}

#[test]
fn english_names_inside_portuguese_do_not_unlock_english_cleanup() {
    for text in ["O show do The Who dura aprox. duas horas.", "Quero um ingresso para The Who."] {
        assert_eq!(transcript_cleanup::finish(text.to_string(), OutputLanguage::Unknown, None, None), text);
    }
}

#[test]
fn adjacent_fillers_do_not_recapitalize_an_explicit_correction() {
    let rules = personal_corrections::parse("brand => iOS").unwrap();
    assert_eq!(transcript_cleanup::finish("Uh um, brand works".to_string(),
        OutputLanguage::English, None, Some(&rules)), "iOS works");
}

#[test]
fn recapitalization_preserves_later_offsets_and_comma_case() {
    assert_eq!(english_fillers::remove_fillers("Uh, ǰump. Uh, next"), "J\u{030c}ump. Next");
    assert_eq!(english_fillers::remove_fillers("He said, Uh, the plan"), "He said, the plan");
}

#[test]
fn request_words_apply_after_corrections_and_the_users_words_and_before_fillers() {
    let rules = personal_corrections::parse("brand => iOS\n").unwrap();
    let own = vec!["Nostr".to_string()];
    let request = vec!["IOS".to_string(), "NOSTR".to_string(), "DroneBoard".to_string(), "UM".to_string()];
    let finish = |text: &str, request: &[String]| {
        transcript_cleanup::finish_request(
            text.to_string(), OutputLanguage::English, Some(&own), Some(&rules), &[], request)
    };
    // The user's correction and word keep their spelling; the request adds its own word,
    // while an ordinary caller hint cannot protect a spoken filler from removal.
    assert_eq!(finish("brand uh noster and droneboard um", &request), "iOS Nostr and DroneBoard");
    // No request words: the result is the ordinary one.
    assert_eq!(
        finish("brand uh noster and droneboard um", &[]),
        transcript_cleanup::finish_with_joins(
            "brand uh noster and droneboard um".to_string(), OutputLanguage::English, Some(&own), Some(&rules), &[])
    );
    assert_eq!(finish("brand uh noster and droneboard um", &[]), "iOS Nostr and droneboard");
    // A request alone, without any list of the user's.
    assert_eq!(
        transcript_cleanup::finish_request(
            "open droneboard".to_string(), OutputLanguage::Other, None, None, &[], &request),
        "open DroneBoard"
    );
}
