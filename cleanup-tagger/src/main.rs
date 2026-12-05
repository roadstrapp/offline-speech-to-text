use cleanup_tagger::{Asr, Tagger};
use serde::Deserialize;
use std::{
    io::{self, BufRead},
    path::PathBuf,
    time::Instant,
};

#[derive(Deserialize)]
struct Input {
    #[serde(default)]
    id: serde_json::Value,
    text: String,
    #[serde(default)]
    asr: Asr,
    #[serde(default)]
    casual: bool,
    #[serde(default)]
    protected_terms: Vec<String>,
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let folder = PathBuf::from(
        std::env::args_os()
            .nth(1)
            .ok_or("usage: cleanup_tagger MODEL_FOLDER < input.ndjson")?,
    );
    let conservative = std::env::args_os()
        .nth(2)
        .is_some_and(|arg| arg == "--conservative");
    let start = Instant::now();
    let tagger = Tagger::load(&folder)?;
    eprintln!("model_load_ms={:.3}", start.elapsed().as_secs_f64() * 1000.);
    for line in io::stdin().lock().lines() {
        let input: Input = serde_json::from_str(&line?)?;
        let start = Instant::now();
        let cleanup = if conservative {
            Tagger::cleanup_conservative
        } else {
            Tagger::cleanup
        };
        let result = cleanup(
            &tagger,
            &input.text,
            input.asr,
            input.casual,
            &input.protected_terms,
            None,
        );
        let latency_ms = start.elapsed().as_secs_f64() * 1000.;
        let output = match result {
            Ok(result) => {
                serde_json::json!({"id":input.id, "raw":input.text, "rendered":result.text, "actions":result.actions, "restored":result.restored, "latency_ms":latency_ms})
            }
            Err(error) => {
                serde_json::json!({"id":input.id, "raw":input.text, "rendered":input.text, "error":error, "latency_ms":latency_ms})
            }
        };
        println!("{output}");
    }
    Ok(())
}
