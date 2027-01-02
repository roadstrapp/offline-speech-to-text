//! Which languages the user speaks, and how a detected one becomes a recognition hint.
//!
//! Detection itself lives in the engine; everything here is plain string handling.

/// Most languages the setting accepts. Two to four is the realistic case; the cap keeps the
/// config file and the detector's allowed set small.
pub(crate) const MAX_ALLOWED: usize = 8;

/// Reads a comma- or whitespace-separated list of language tags (`en`, `de-DE`, ...) into
/// distinct lowercase primary subtags, in the order given. Invalid entries are skipped.
pub(crate) fn parse_allowed(config: &str) -> Vec<String> {
    let mut languages: Vec<String> = Vec::new();
    for entry in config.split(|c: char| c == ',' || c.is_whitespace()) {
        let primary = entry
            .split(['-', '_'])
            .next()
            .unwrap_or("")
            .to_ascii_lowercase();
        let valid = (2..=3).contains(&primary.len()) && primary.bytes().all(|b| b.is_ascii_lowercase());
        if valid && !languages.contains(&primary) && languages.len() < MAX_ALLOWED {
            languages.push(primary);
        }
    }
    languages
}

/// The label the language-ID model uses for a language code. It predates the current ISO 639-1
/// code for Hebrew.
pub(crate) fn detector_label(code: &str) -> &str {
    match code {
        "he" => "iw",
        other => other,
    }
}

/// Inverse of [`detector_label`]: the language code recognition models understand.
pub(crate) fn recognition_code(label: &str) -> &str {
    match label {
        "iw" => "he",
        other => other,
    }
}

/// Compare model capability tags with persisted primary language codes.
pub(crate) fn supports_all(supported: &[String], allowed: &[String]) -> bool {
    let normalized: Vec<String> = supported.iter().flat_map(|tag| parse_allowed(tag))
        .map(|code| recognition_code(&code).to_string()).collect();
    allowed.iter().all(|code| normalized.iter().any(|supported| supported == recognition_code(code)))
}

pub(crate) fn english_only(supported: &[String]) -> bool {
    supported.len() == 1 && parse_allowed(&supported[0]) == ["en"]
}

/// Loading policy for a saved multi-language list. The speech model remains the
/// authority on supported languages; an unsupported list never becomes auto-detection.
/// `Automatic` is a model that transcribes each of its languages without being told
/// which one is spoken, so a supported list needs no separate detector.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ModelLanguagePolicy { SingleHint, IgnoresList, EnglishOnly, Automatic, Detect }

/// Architectures that recognize any of their languages without a language hint.
const AUTOMATIC_LANGUAGE_ARCHS: &[&str] = &["granite_speech5_ctc", "granite_speech"];

pub(crate) fn model_policy(arch: &str, supported: Option<&[String]>, allowed: &[String])
    -> Result<ModelLanguagePolicy, &'static str>
{
    use ModelLanguagePolicy::*;
    if AUTOMATIC_LANGUAGE_ARCHS.contains(&arch) {
        // Such a model cannot follow a hint, so without a list a saved
        // language would only mislabel its output for cleanup.
        if allowed.is_empty() { return Ok(Automatic); }
        let supported = supported.ok_or("This model cannot confirm support for the chosen languages")?;
        if !supports_all(supported, allowed) {
            return Err("Choose languages supported by this speech model");
        }
        return Ok(if allowed.len() == 1 { SingleHint } else { Automatic });
    }
    if allowed.len() < 2 { return Ok(SingleHint); }
    let english_only = supported.is_some_and(english_only);
    if english_only {
        return if allowed.iter().any(|code| code == "en") { Ok(EnglishOnly) }
            else { Err("This model supports only English, which is outside your language list") };
    }
    if arch == "parakeet" { return Ok(IgnoresList); }
    let supported = supported.ok_or("This model cannot confirm support for the chosen languages")?;
    if !supports_all(supported, allowed) {
        return Err("Choose languages supported by this speech model");
    }
    Ok(Detect)
}

/// Which of a language pack's languages to recognize, for a model that writes in exactly the one it is told.
/// One entry is used as it is; the detector picks among several. `hint` is the single saved language.
/// A pack with one language needs no choice, but it never overrides a list that leaves that language out.
#[cfg(test)]
pub(crate) fn pack_languages(pack: &[String], allowed: &[String], hint: Option<&str>)
    -> Result<Vec<String>, &'static str>
{
    plan_pack_routes::<()>(pack, &[], allowed, hint, 1)
        .map(|routes| routes.into_iter().map(|(code, _)| code).collect())
}

pub(crate) const PACK_LANGUAGE_REQUIRED: &str = "Choose one of this model's languages in Speech models.";

/// Maximum TinyASR language packs held in memory together (one active plus companions).
pub(crate) const MAX_LOADED_PACKS: usize = 4;

/// Parses the language codes encoded in a catalog pack filename (e.g. `en-es-it-pt.tzf.gz`).
/// Returns empty if any segment is not a 2- or 3-letter ASCII language code.
pub(crate) fn pack_filename_languages(file_name: &str) -> Vec<String> {
    let lower = file_name.to_ascii_lowercase();
    let Some(stem) = lower.strip_suffix(".tzf.gz") else {
        return Vec::new();
    };
    if stem.is_empty() {
        return Vec::new();
    }
    let mut codes = Vec::new();
    for part in stem.split('-') {
        let valid = (2..=3).contains(&part.len()) && part.bytes().all(|b| b.is_ascii_lowercase());
        if !valid {
            return Vec::new();
        }
        if !codes.iter().any(|c| c == part) {
            codes.push(part.to_string());
        }
    }
    codes
}

/// Plans which languages a set of installed TinyASR packs should cover, and which pack owns each.
///
/// The active pack (`None`) always owns every wanted language it supports. When the user speaks
/// multiple languages and some are outside the active pack, installed companion packs (`Some(T)`)
/// are greedily selected up to `max_packs` total (preferring the pack covering the most uncovered
/// languages, then the earliest uncovered language in the user's list).
///
/// Returned routes preserve the user's language order so short-clip fallback uses their primary choice.
pub(crate) fn plan_pack_routes<T: Clone>(
    active_langs: &[String],
    companions: &[(T, Vec<String>)],
    allowed: &[String],
    hint: Option<&str>,
    max_packs: usize,
) -> Result<Vec<(String, Option<T>)>, &'static str> {
    let hinted = hint.map(parse_allowed).unwrap_or_default();
    let wanted = if allowed.is_empty() { &hinted } else { allowed };
    let max_packs = max_packs.max(1);

    let find_in = |pack: &[String], wanted_code: &str| -> Option<String> {
        pack.iter()
            .find(|code| recognition_code(wanted_code) == recognition_code(code))
            .cloned()
    };

    // Active pack owns every wanted language it supports.
    let mut owners: Vec<Option<(String, Option<T>)>> = wanted
        .iter()
        .map(|w| find_in(active_langs, w).map(|code| (code, None)))
        .collect();

    // Multi-language lists can pull in installed companion packs for uncovered languages.
    if allowed.len() >= 2 && max_packs > 1 {
        let mut used_companions = vec![false; companions.len()];
        let mut loaded_packs = 1usize;
        while loaded_packs < max_packs {
            let mut best: Option<(usize, usize, usize)> = None; // (idx, cover_count, first_pos)
            for (idx, (_, langs)) in companions.iter().enumerate() {
                if used_companions[idx] {
                    continue;
                }
                let mut count = 0usize;
                let mut first = usize::MAX;
                for (pos, w) in wanted.iter().enumerate() {
                    if owners[pos].is_none() && find_in(langs, w).is_some() {
                        count += 1;
                        if first == usize::MAX {
                            first = pos;
                        }
                    }
                }
                if count == 0 {
                    continue;
                }
                let better = match best {
                    None => true,
                    Some((_, best_count, best_first)) => {
                        count > best_count || (count == best_count && first < best_first)
                    }
                };
                if better {
                    best = Some((idx, count, first));
                }
            }
            let Some((chosen_idx, _, _)) = best else {
                break;
            };
            used_companions[chosen_idx] = true;
            loaded_packs += 1;
            let (ref id, ref langs) = companions[chosen_idx];
            for (pos, w) in wanted.iter().enumerate() {
                if owners[pos].is_none() {
                    if let Some(code) = find_in(langs, w) {
                        owners[pos] = Some((code, Some(id.clone())));
                    }
                }
            }
        }
    }

    let routes: Vec<(String, Option<T>)> = owners.into_iter().flatten().collect();
    if !routes.is_empty() {
        return Ok(routes);
    }
    if allowed.len() >= 2 {
        return Err("This model supports none of the languages in your list");
    }
    if active_langs.len() == 1 {
        return Ok(vec![(active_langs[0].clone(), None)]);
    }
    Err(PACK_LANGUAGE_REQUIRED)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_pack_uses_only_languages_it_has() {
        let pack = |tags: &str| parse_allowed(tags);
        let choose = |p: &str, list: &str, hint| pack_languages(&pack(p), &pack(list), hint);
        assert_eq!(choose("fa", "", None).unwrap(), ["fa"]);
        assert_eq!(choose("fa", "", Some("en-US")).unwrap(), ["fa"]);
        assert_eq!(choose("fa", "en,fa", None).unwrap(), ["fa"]);
        assert!(choose("fa", "en,de", None).is_err());
        assert_eq!(choose("he", "iw,en", None).unwrap(), ["he"]);
        assert_eq!(choose("tr,az", "", Some("tr-TR")).unwrap(), ["tr"]);
        assert_eq!(choose("tr,az", "", None), Err(PACK_LANGUAGE_REQUIRED));
        assert_eq!(choose("tr,az", "en", None), Err(PACK_LANGUAGE_REQUIRED));
        assert_eq!(choose("tr,az", "tr,en", None).unwrap(), ["tr"]);
        assert_eq!(choose("bg,sr,hr,bs", "hr,en,sr", Some("hr")).unwrap(), ["hr", "sr"]);
    }

    #[test]
    fn cohere_uses_hints_and_checks_the_entire_saved_list() {
        use ModelLanguagePolicy::*;
        let languages = ["en", "de", "ja"].map(String::from);
        let policy = |tags: &str| model_policy("cohere_v2", Some(&languages), &parse_allowed(tags));
        assert_eq!(policy(""), Ok(SingleHint));
        assert_eq!(policy("de"), Ok(SingleHint));
        assert_eq!(policy("en,de,ja"), Ok(Detect));
        assert!(policy("en,ru").is_err());
    }

    #[test]
    fn model_switch_policy_preserves_language_restrictions() {
        use ModelLanguagePolicy::*;
        let chosen = parse_allowed("en,sk");
        let canary = vec!["en-US".into(), "SK".into()];
        assert_eq!(model_policy("canary", Some(&canary), &chosen), Ok(Detect));
        assert_eq!(model_policy("canary", None, &chosen), Err("This model cannot confirm support for the chosen languages"));
        assert!(model_policy("canary", Some(&["en".into(), "de".into()]), &chosen).is_err());
        for tag in ["en", "en-US", "EN_us"] {
            assert!(english_only(&[tag.into()]));
            assert_eq!(model_policy("whisper", Some(&[tag.into()]), &chosen), Ok(EnglishOnly));
        }
        assert!(model_policy("whisper", Some(&["en".into()]), &parse_allowed("sk,de")).is_err());
        assert_eq!(model_policy("parakeet", None, &chosen), Ok(IgnoresList));
        let granite: Vec<String> = ["en", "fr", "de", "es", "pt", "it", "ja"].map(String::from).into();
        assert_eq!(model_policy("granite_speech5_ctc", Some(&granite), &parse_allowed("en,de")), Ok(Automatic));
        assert!(model_policy("granite_speech5_ctc", Some(&granite), &chosen).is_err());
        assert!(model_policy("granite_speech5_ctc", None, &parse_allowed("en,de")).is_err());
        assert_eq!(model_policy("granite_speech5_ctc", Some(&granite), &[]), Ok(Automatic));
        assert_eq!(model_policy("granite_speech5_ctc", Some(&granite), &parse_allowed("fr")), Ok(SingleHint));
        assert!(model_policy("granite_speech5_ctc", Some(&granite), &parse_allowed("sk")).is_err());
        let granite4: Vec<String> = ["en", "fr", "de", "es", "pt", "ja"].map(String::from).into();
        assert_eq!(model_policy("granite_speech", Some(&granite4), &parse_allowed("en,de")), Ok(Automatic));
        assert_eq!(model_policy("granite_speech", Some(&granite4), &[]), Ok(Automatic));
        assert_eq!(model_policy("granite_speech", Some(&granite4), &parse_allowed("de")), Ok(SingleHint));
        assert!(model_policy("granite_speech", Some(&granite4), &chosen).is_err());
        assert!(model_policy("granite_speech", None, &parse_allowed("en,de")).is_err());
        assert_eq!(model_policy("canary", None, &[]), Ok(SingleHint));
        assert_eq!(model_policy("canary", None, &parse_allowed("sk")), Ok(SingleHint));
    }

    #[test]
    fn capability_tags_accept_regions_case_and_legacy_hebrew() {
        let supported = vec!["en-US".into(), "SK".into(), "pt_BR".into(), "iw".into()];
        assert!(supports_all(&supported, &parse_allowed("en,sk,pt,he")));
        assert!(supports_all(&vec!["he".into()], &parse_allowed("iw")));
        assert!(!supports_all(&supported, &parse_allowed("en,pl")));
        assert!(!supports_all(&[], &parse_allowed("en,sk")));
    }

    #[test]
    fn parses_tags_into_distinct_primary_subtags() {
        assert_eq!(parse_allowed("en,de"), ["en", "de"]);
        assert_eq!(parse_allowed(" en-US de_DE ,EN-gb"), ["en", "de"]);
        assert!(parse_allowed("auto").is_empty());
        assert_eq!(parse_allowed("yue, haw"), ["yue", "haw"]);
    }

    #[test]
    fn skips_invalid_entries_and_caps_the_list() {
        assert!(parse_allowed("").is_empty());
        assert!(parse_allowed(",,x,1234,e1").is_empty());
        let many = "aa,bb,cc,dd,ee,ff,gg,hh,ii,jj";
        assert_eq!(parse_allowed(many).len(), MAX_ALLOWED);
    }

    #[test]
    fn hebrew_maps_both_ways() {
        assert_eq!(detector_label("he"), "iw");
        assert_eq!(recognition_code("iw"), "he");
        assert_eq!(detector_label("de"), "de");
        assert_eq!(recognition_code("de"), "de");
    }

    #[test]
    fn pack_filename_languages_parses_catalog_names() {
        assert_eq!(pack_filename_languages("pl-cs-sk.tzf.gz"), ["pl", "cs", "sk"]);
        assert_eq!(pack_filename_languages("en-es-it-pt.tzf.gz"), ["en", "es", "it", "pt"]);
        assert_eq!(pack_filename_languages("FA.TZF.GZ"), ["fa"]);
        assert_eq!(pack_filename_languages("yue.tzf.gz"), ["yue"]);
        assert!(pack_filename_languages("whisper-small.gguf").is_empty());
        assert!(pack_filename_languages("custom_pack.tzf.gz").is_empty());
        assert!(pack_filename_languages("en-123.tzf.gz").is_empty());
        assert!(pack_filename_languages(".tzf.gz").is_empty());
    }

    #[test]
    fn nordic_pack_routes_the_catalog_norwegian_code() {
        let nordic = pack_filename_languages("nl-sv-no-da-is-af.tzf.gz");
        for hint in ["nn", "nb"] {
            assert!(plan_pack_routes::<()>(&nordic, &[], &[], Some(hint), MAX_LOADED_PACKS).is_err());
        }
        assert_eq!(
            plan_pack_routes::<()>(&nordic, &[], &[], Some("no"), MAX_LOADED_PACKS).unwrap(),
            [("no".to_string(), None)]
        );
    }

    #[test]
    fn multi_pack_routes_combine_two_and_three_packs_in_user_order() {
        let langs = |s: &str| parse_allowed(s);
        let companions = vec![
            ("en-es-it-pt.tzf.gz", langs("en,es,it,pt")),
            ("fr-de.tzf.gz", langs("fr,de")),
            ("nl-sv-no-da-is-af.tzf.gz", langs("nl,sv,no,da,is,af")),
        ];
        // Two packs: active pl-cs-sk + companion en-es-it-pt for sk + en (never cs or pl).
        let two = plan_pack_routes(
            &langs("pl,cs,sk"),
            &companions,
            &langs("sk,en"),
            None,
            MAX_LOADED_PACKS,
        )
        .unwrap();
        assert_eq!(
            two,
            vec![
                ("sk".to_string(), None),
                ("en".to_string(), Some("en-es-it-pt.tzf.gz")),
            ]
        );
        // Preserves user order even when companion language is listed first.
        let reversed = plan_pack_routes(
            &langs("pl,cs,sk"),
            &companions,
            &langs("en,sk"),
            None,
            MAX_LOADED_PACKS,
        )
        .unwrap();
        assert_eq!(
            reversed,
            vec![
                ("en".to_string(), Some("en-es-it-pt.tzf.gz")),
                ("sk".to_string(), None),
            ]
        );
        // Three packs: active pl-cs-sk + en-es-it-pt + fr-de for en, sk, de.
        let three = plan_pack_routes(
            &langs("pl,cs,sk"),
            &companions,
            &langs("en,sk,de"),
            None,
            MAX_LOADED_PACKS,
        )
        .unwrap();
        assert_eq!(
            three,
            vec![
                ("en".to_string(), Some("en-es-it-pt.tzf.gz")),
                ("sk".to_string(), None),
                ("de".to_string(), Some("fr-de.tzf.gz")),
            ]
        );
        // Greedy cover: prefers a pack covering two uncovered languages over one covering one.
        let greedy_companions = vec![
            ("en-ru-uk.tzf.gz", langs("en,ru,uk")),
            ("en-es-it-pt.tzf.gz", langs("en,es,it,pt")),
        ];
        let greedy = plan_pack_routes(
            &langs("pl,cs,sk"),
            &greedy_companions,
            &langs("sk,en,es"),
            None,
            2,
        )
        .unwrap();
        assert_eq!(
            greedy,
            vec![
                ("sk".to_string(), None),
                ("en".to_string(), Some("en-es-it-pt.tzf.gz")),
                ("es".to_string(), Some("en-es-it-pt.tzf.gz")),
            ]
        );
        // Respects max_packs cap.
        let capped = plan_pack_routes(
            &langs("pl,cs,sk"),
            &companions,
            &langs("sk,en,de,nl"),
            None,
            2,
        )
        .unwrap();
        assert_eq!(capped.len(), 2);
        assert_eq!(capped[0], ("sk".to_string(), None));
        // Single-language hint never loads companion packs.
        assert_eq!(
            plan_pack_routes(&langs("pl,cs,sk"), &companions, &[], Some("en"), MAX_LOADED_PACKS),
            Err(PACK_LANGUAGE_REQUIRED)
        );
    }
}
