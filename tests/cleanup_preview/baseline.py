#!/usr/bin/env python3
"""Run the current source filler-only baseline; output compatible NDJSON."""
import argparse
import json
from pathlib import Path
import subprocess
import tempfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("corpus")
args = parser.parse_args()

with tempfile.TemporaryDirectory(prefix="ostt-cleanup-baseline-") as tmp:
    exe = str(Path(tmp) / "baseline")
    subprocess.run(["rustc", "--edition", "2021", "-Awarnings",
                    str(Path(__file__).with_name("baseline.rs")), "-o", exe], check=True)
    for line in Path(args.corpus).read_text(encoding="utf-8").splitlines():
        case = json.loads(line)
        mode = "english"
        if case["category"] == "mixed_language":
            mode = "other"
        elif case.get("detected_language") == "Unknown":
            mode = "unknown"
        rendered = subprocess.check_output(
            [exe, mode, case["text"], *case["protected_terms"]], encoding="utf-8"
        )
        print(json.dumps(dict(id=case["id"], raw=case["text"], rendered=rendered),
                         ensure_ascii=False))
