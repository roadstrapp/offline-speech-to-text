//! Reuse the current deterministic filler pass with no vocabulary/correction
//! rules; selected literals already have their desired spelling in each fixture.
#[path = "../../src/english_fillers.rs"]
mod english_fillers;
#[path = "../../src/transcript_guard.rs"]
mod transcript_guard;

fn main() {
    let mut args = std::env::args().skip(1);
    let mode = args.next().expect("language mode");
    let text = args.next().expect("input text");
    let mut protected = Vec::new();
    for term in args {
        if !term.is_empty() {
            for (offset, _) in text.match_indices(&term) {
                protected.push(offset..offset + term.len());
            }
        }
    }
    let clean = if mode == "english"
        || (mode == "unknown" && english_fillers::looks_english(&text))
    {
        english_fillers::remove_with_protected_owned(text, &protected)
    } else {
        text
    };
    print!("{clean}");
}
