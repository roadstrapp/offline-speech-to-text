#!/usr/bin/env python3
"""Exact, conservative offline scoring for a complete corpus/result join."""
import argparse
from collections import Counter, defaultdict
from difflib import SequenceMatcher
import json
import math
import re
from pathlib import Path


def read(path):
    rows = {}
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        row = json.loads(line)
        id = row["id"]
        if id in rows:
            raise ValueError(f"duplicate id: {id}")
        rows[id] = row
    return rows


def edits(before, after):
    # Exact source byte/slicing not necessary here: Python indexes Unicode codepoints.
    return Counter((i, j, after[k:l]) for op, i, j, k, l in
                   SequenceMatcher(None, before, after, autojunk=False).get_opcodes()
                   if op != "equal")


WORDS = re.compile(r"[^\W_]+(?:['’][^\W_]+)*", re.UNICODE)
NUMBERS = re.compile(r"(?<!\w)[+-]?\d+(?:[.,:/-]\d+)*(?!\w)")
NEGATIONS = {"no", "not", "never", "cannot", "neither", "nor", "none"}
NUMBER_WORDS = set("zero one two three four five six seven eight nine ten eleven twelve thirteen "
                   "fourteen fifteen sixteen seventeen eighteen nineteen twenty thirty forty fifty "
                   "sixty seventy eighty ninety hundred thousand million billion minus".split())


def count_sensitive(text):
    words = [word.lower().replace("’", "'") for word in WORDS.findall(text)]
    return Counter([word for word in words if word in NEGATIONS or word.endswith("n't")
                    or word in NUMBER_WORDS] + NUMBERS.findall(text))


def score_case(row, result):
    raw = row["text"]
    ref = row["reference"]
    if result.get("raw") != raw or not isinstance(result.get("rendered"), str):
        raise ValueError(f"{row['id']}: result raw text mismatch or missing rendered text")
    rendered = result["rendered"]
    expected, actual = edits(raw, ref), edits(raw, rendered)
    tp = sum((actual & expected).values())
    violated = [literal for literal in row["critical"] if
                rendered.count(literal) != ref.count(literal)]
    if count_sensitive(rendered) != count_sensitive(ref):
        violated.append("negation_or_number_mismatch")
    absent_words = Counter(w.lower() for w in WORDS.findall(rendered)) - Counter(
        w.lower() for w in WORDS.findall(ref))
    wrong_sensitive = bool(violated)
    return dict(id=row["id"], category=row["category"], source=row["source"], asr=row["asr"],
                changed=rendered != raw, expected_change=ref != raw, exact=rendered == ref,
                edit_tp=tp, edit_pred=sum(actual.values()), edit_expected=sum(expected.values()),
                critical_violation=wrong_sensitive, violated=violated,
                # Separate baseline errors from introduced model errors.
                introduced_critical=(wrong_sensitive and
                    (count_sensitive(rendered) != count_sensitive(raw) or
                     any(rendered.count(lit) != raw.count(lit) for lit in row["critical"]))),
                reference_absent_words=sum(absent_words.values()),
                error=bool(result.get("error")), restored=bool(result.get("restored")),
                latency_ms=result.get("latency_ms"),
                raw=raw, reference=ref, rendered=rendered)


def ratio(n, d):
    return None if not d else round(n / d, 5)


def percentile(values, p):
    return None if not values else round(sorted(values)[math.ceil(p * len(values)) - 1], 3)


def summarize(rows):
    n = len(rows)
    unchanged = [r for r in rows if not r["expected_change"]]
    expected = [r for r in rows if r["expected_change"]]
    tp = sum(r["edit_tp"] for r in rows)
    times = [r["latency_ms"] for r in rows if r["latency_ms"] is not None]
    return dict(cases=n, exact=ratio(sum(r["exact"] for r in rows), n),
                correction_exact=ratio(sum(r["exact"] for r in expected), len(expected)),
                correction_cases=len(expected), unchanged_cases=len(unchanged),
                unchanged_restraint=ratio(sum(not r["changed"] for r in unchanged), len(unchanged)),
                edit_precision=ratio(tp, sum(r["edit_pred"] for r in rows)),
                edit_recall=ratio(tp, sum(r["edit_expected"] for r in rows)),
                critical_violations=sum(r["critical_violation"] for r in rows),
                introduced_critical_violations=sum(r["introduced_critical"] for r in rows),
                reference_absent_word_cases=sum(r["reference_absent_words"] > 0 for r in rows),
                errors=sum(r["error"] for r in rows), restored=sum(r["restored"] for r in rows),
                p50_ms=percentile(times, .5), p95_ms=percentile(times, .95))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("corpus")
    parser.add_argument("results", nargs="?")
    parser.add_argument("--details", type=Path, help="Write per-case evidence NDJSON")
    parser.add_argument("--strict", action="store_true", help="Fail on inference error, introduced "
                        "critical error or restraint below 99%% (not automatic release clearance)")
    args = parser.parse_args()
    corpus = read(args.corpus)
    results = read(args.results) if args.results else {
        id: dict(raw=r["text"], rendered=r["text"]) for id, r in corpus.items()}
    if not corpus or corpus.keys() != results.keys():
        raise ValueError(f"corpus/result id mismatch: missing={sorted(corpus.keys()-results.keys())}, "
                         f"unexpected={sorted(results.keys()-corpus.keys())}")
    rows = [score_case(r, results[id]) for id, r in corpus.items()]
    groups = defaultdict(list)
    for row in rows:
        for group in ("category", "source", "asr"):
            groups[f"{group}:{row[group]}"].append(row)
    overall = summarize(rows)
    print(json.dumps({"overall": overall, "groups": {k: summarize(v) for k,v in sorted(groups.items())}},
                     indent=2))
    if args.details:
        with args.details.open("w", encoding="utf-8") as file:
            for row in rows:
                print(json.dumps(row, ensure_ascii=False), file=file)
    if args.strict and (overall["errors"] or overall["introduced_critical_violations"]
                        or (overall["unchanged_restraint"] or 0) < .99):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
