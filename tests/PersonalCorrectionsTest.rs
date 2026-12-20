#[allow(dead_code)]
#[path = "../src/granite_acoustic.rs"]
mod granite_acoustic;
#[path = "../src/personal_corrections.rs"]
mod personal_corrections;
#[allow(dead_code)]
#[path = "../src/preferred_terms.rs"]
mod preferred_terms;
#[path = "../src/transcript_guard.rs"]
mod transcript_guard;

#[test]
fn exact_rules_are_case_insensitive_bounded_and_longest_first() {
    let rules = personal_corrections::parse(
        "marmot => Marmot\nmarmot protocol => Marmot Protocol\nipf => IPF\n",
    )
    .unwrap();
    assert_eq!(
        personal_corrections::apply("marmot protocol uses ipf and MARMOT", &rules),
        "Marmot Protocol uses IPF and Marmot"
    );
}

#[test]
fn confirmed_white_noise_alias_preserves_white_mice() {
    let rules = personal_corrections::parse("white mise => White Noise\n").unwrap();
    assert_eq!(
        personal_corrections::apply("white mise and ordinary white mice", &rules),
        "White Noise and ordinary white mice"
    );
}

#[test]
fn rules_do_not_chain_or_replace_inside_other_words() {
    let rules =
        personal_corrections::parse("marmot => Marmot Protocol\nprotocol => PROTOCOL\n").unwrap();
    assert_eq!(
        personal_corrections::apply("marmot protocol marmotized", &rules),
        "Marmot Protocol PROTOCOL marmotized"
    );
}

#[test]
fn urls_emails_and_quotations_are_preserved() {
    let rules = personal_corrections::parse("marmot => Marmot\nipf => IPF\n").unwrap();
    assert_eq!(
        personal_corrections::apply(
            "marmot https://marmot.example a@ipf.dev \"marmot\" 'ipf and marmot' “ipf” ‘marmot’",
            &rules,
        ),
        "Marmot https://marmot.example a@ipf.dev \"marmot\" 'ipf and marmot' “ipf” ‘marmot’"
    );
}

#[test]
fn apostrophes_do_not_hide_following_corrections() {
    let rules = personal_corrections::parse("marmot => Marmot\nipf => IPF\n").unwrap();
    assert_eq!(
        personal_corrections::apply("I'm with marmot at James' ipf meetup", &rules),
        "I'm with Marmot at James' IPF meetup"
    );
}

#[test]
fn on_by_default_with_explicit_off_and_safe_invalid_files() {
    assert!(personal_corrections::parse("nip 46 => NIP 47\n").is_err());
    assert!(personal_corrections::parse("marmot => \"Marmot\"\n").is_err());
    assert!(personal_corrections::parse("marmot\n").is_err());
    assert!(personal_corrections::parse("cedar => \u{a0}\u{202f}\n").is_err());

    let root = std::env::temp_dir().join(format!(
        "ostt-personal-corrections-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&root).unwrap();
    assert_eq!(personal_corrections::load(&root), None);
    std::fs::write(root.join(personal_corrections::FILE_NAME), "ipf => IPF\n").unwrap();
    let loaded = personal_corrections::load(&root).unwrap();
    assert_eq!(personal_corrections::apply("ipf", &loaded), "IPF");
    let disabled = root.join(personal_corrections::DISABLED_FILE_NAME);
    std::fs::write(&disabled, "1\n").unwrap();
    assert_eq!(personal_corrections::load(&root), None);
    std::fs::remove_file(disabled).unwrap();
    let rule_file = root.join(personal_corrections::FILE_NAME);
    std::fs::write(
        &rule_file,
        "roughly ½ => Roughly Half\n\u{a0} => Nonbreaking Source\n\
         nonbreaking target => \u{2007}\u{202f}\nipf => IPF\n",
    )
    .unwrap();
    let loaded = personal_corrections::load(&root).unwrap();
    assert_eq!(
        personal_corrections::apply("roughly ½ and ipf and nonbreaking target", &loaded),
        "roughly ½ and IPF and nonbreaking target"
    );

    std::fs::write(
        &rule_file,
        "cedar\u{a0}field => \u{a0}\ncedar\u{202f}field => Cedar\u{202f}Field\n",
    )
    .unwrap();
    let loaded = personal_corrections::load(&root).unwrap();
    assert_eq!(
        personal_corrections::apply(
            "cedar field, cedar\u{a0}field, cedar\u{202f}field",
            &loaded,
        ),
        "cedar field, cedar\u{a0}field, Cedar\u{202f}Field",
    );
    std::fs::write(
        &rule_file,
        "cedar\u{a0}field => \u{a0}\ncedar field => Cedar\u{a0}Field\n",
    )
    .unwrap();
    let loaded = personal_corrections::load(&root).unwrap();
    assert_eq!(
        personal_corrections::apply("cedar field", &loaded),
        "Cedar\u{a0}Field",
    );
    for rejected in [
        "\u{a0} => Nonbreaking Source\n",
        "bad data\nipf => IPF\n",
        "nonbreaking target => \u{2007}\u{202f}\n",
        "nonbreaking target => \u{2007}\u{202f}\nNONBREAKING TARGET => Another\nipf => IPF\n",
        "empty side => \nipf => IPF\n",
        "roughly ½ => Roughly Half\nROUGHLY ½ => Roughly ½\nipf => IPF\n",
        "roughly ½ => \"Roughly Half\"\nipf => IPF\n",
        "roughly ½ => Roughly Half\n",
    ] {
        std::fs::write(&rule_file, rejected).unwrap();
        assert_eq!(personal_corrections::load(&root), None);
    }
    std::fs::remove_dir_all(root).unwrap();
}

#[test]
fn nonbreaking_spaces_preserve_distinct_stored_forms() {
    let rules = personal_corrections::parse(
        "cedar field => CedarField\ncedar\u{a0}field => Cedar\u{a0}Field\n\
         cedar\u{2007}field => Cedar\u{2007}Field\ncedar\u{202f}field => Cedar\u{202f}Field\n",
    )
    .unwrap();
    assert_eq!(
        personal_corrections::apply(
            "cedar field, cedar\u{a0}field, cedar\u{2007}field, cedar\u{202f}field",
            &rules
        ),
        "CedarField, Cedar\u{a0}Field, Cedar\u{2007}Field, Cedar\u{202f}Field"
    );
}

#[test]
fn unambiguous_nonbreaking_forms_keep_historical_ordinary_space_behavior() {
    let rules = personal_corrections::parse(
        "cedar\u{a0}field => Cedar\u{a0}Field\nriver view => River\u{202f}View\n",
    )
    .unwrap();
    assert_eq!(
        personal_corrections::apply(
            "cedar field, cedar\u{a0}field and river view",
            &rules
        ),
        "Cedar Field, Cedar\u{a0}Field and River View"
    );
}

#[test]
fn legacy_nonbreaking_aliases_keep_file_order_when_equal_length_rules_overlap() {
    let legacy = "A\u{a0}İ => First\n";
    let ordinary = "a i => Second\n";
    let input = "A i\u{307}";
    for padding in [String::new(), numbered_rules(100)] {
        let earlier_alias =
            personal_corrections::parse(&format!("{legacy}{ordinary}{padding}")).unwrap();
        assert_eq!(personal_corrections::apply(input, &earlier_alias), "First");

        let later_alias =
            personal_corrections::parse(&format!("{ordinary}{legacy}{padding}")).unwrap();
        assert_eq!(
            personal_corrections::apply(input, &later_alias),
            "Second\u{307}"
        );
    }
}

#[test]
fn conflicting_legacy_aliases_leave_the_ordinary_space_form_unmatched() {
    let rules = personal_corrections::parse(
        "cedar\u{a0}field => CedarField\ncedar\u{202f}field => CedarGrove\nriver view => RiverView\n",
    )
    .unwrap();
    assert_eq!(
        personal_corrections::apply(
            "cedar field, cedar\u{a0}field, cedar\u{202f}field and river view",
            &rules
        ),
        "cedar field, CedarField, CedarGrove and RiverView"
    );
}

#[test]
fn protects_the_entire_match_and_literal_identifiers() {
    let rules =
        personal_corrections::parse("white noise => WhiteNoise\nmarmot => Marmot\n").unwrap();
    for input in [
        "white noise@example.com",
        "white noise.dev",
        "marmot.dev",
        "`marmot`",
        "white noise://host",
        "white \"noise\"",
        "‘marmot’",
    ] {
        assert_eq!(personal_corrections::apply(input, &rules), input);
    }
    assert_eq!(
        personal_corrections::apply("l‘homme uses marmot, James’ marmot", &rules),
        "l‘homme uses Marmot, James’ Marmot"
    );
}

#[test]
fn unicode_fold_expansion_and_multibyte_replacement_offsets_are_safe() {
    let rules = personal_corrections::parse("İpek => Person\nwhite noise => WN\n").unwrap();
    assert_eq!(
        personal_corrections::apply("i\u{307}pek and white noise", &rules),
        "Person and WN"
    );
    let input = "éclair white noise@example.com and white noise";
    let (text, ranges) = personal_corrections::apply_with_ranges(input, &rules);
    assert_eq!(text, "éclair white noise@example.com and WN");
    assert_eq!(&text[ranges[0].clone()], "WN");
}

#[test]
fn long_protected_tokens_and_many_quotes_remain_unchanged() {
    let rules = personal_corrections::parse("marmot => Marmot\n").unwrap();
    let input = format!(
        "https://{} {} marmot",
        "marmot".repeat(10000),
        "‘marmot’ ".repeat(2000)
    );
    let expected = format!(
        "https://{} {} Marmot",
        "marmot".repeat(10000),
        "‘marmot’ ".repeat(2000)
    );
    assert_eq!(personal_corrections::apply(&input, &rules), expected);
}

#[test]
fn contextual_greek_lowercase_matches_whole_source_and_preserves_literals() {
    let rules = personal_corrections::parse("κόσμος => Planète\n").unwrap();
    assert_eq!(
        personal_corrections::apply("ΚΌΣΜΟΣ και κόσμος", &rules),
        "Planète και Planète"
    );
    assert_eq!(
        personal_corrections::apply("κόσμοσι \"ΚΌΣΜΟΣ\" /ΚΌΣΜΟΣ", &rules),
        "κόσμοσι \"ΚΌΣΜΟΣ\" /ΚΌΣΜΟΣ"
    );
}

#[test]
fn large_dictionaries_preserve_matching_priority_protection_and_joins() {
    let rows = "cedar => Bright\ncedar felt => Cedar Field\ncedar feels => Cedar Field\n\
                κόσμος => Planète\nκόσμοσ => World\nİpek => Person\ni => I\n";
    let small = personal_corrections::parse(rows).unwrap();
    let large = personal_corrections::parse(&format!("{rows}{}", numbered_rules(100))).unwrap();
    let input = "cedar felt cedar feels cedar felt.dev cedar heron ΚΌΣΜΟΣ κόσμοσ \
                 i\u{307}pek i and \"cedar feels\"";
    let mut small_joins = vec![3, 5, input.find("ΚΌΣΜΟΣ").unwrap(), input.len()];
    let mut large_joins = small_joins.clone();
    let expected = personal_corrections::apply_with_joins(input, &small, &mut small_joins);
    assert_eq!(
        expected.0,
        "Cedar Field Cedar Field Bright felt.dev Bright heron Planète World Person I and \"cedar feels\""
    );
    assert_eq!(
        personal_corrections::apply_with_joins(input, &large, &mut large_joins),
        expected
    );
    assert_eq!(large_joins, small_joins);
}

#[test]
fn upper_limit_accepts_all_rules_and_rejects_larger_inputs() {
    let rows = |count| {
        use std::fmt::Write;
        let mut rows = String::new();
        for index in 0..count {
            let key: String = (0..4)
                .map(|place| (b'a' + (index / 26usize.pow(place) % 26) as u8) as char)
                .collect();
            writeln!(rows, "{key} => X").unwrap();
        }
        rows
    };
    let rules = personal_corrections::parse(&rows(32_768)).unwrap();
    assert_eq!(
        personal_corrections::apply("aaaa and hmwb but imwb", &rules),
        "X and X but imwb"
    );
    assert!(personal_corrections::parse(&rows(32_769)).is_err());
    assert!(personal_corrections::parse(&" ".repeat(384 * 1024 + 1)).is_err());
}

fn numbered_rules(count: usize) -> String {
    use std::fmt::Write;
    let mut rules = String::new();
    for index in 0..count {
        writeln!(rules, "term{index} => Term{index}").unwrap();
    }
    rules
}
