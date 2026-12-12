import unittest
from cases import case, cases
from score import score_case, summarize


class QualificationTests(unittest.TestCase):
    def row(self, raw, ref, rendered, critical=()):
        fixture = case("example", "example", raw, ref, critical=critical)
        return score_case(fixture, dict(raw=raw, rendered=rendered))

    def test_corpus(self):
        rows = list(cases())
        self.assertEqual(len({r["id"] for r in rows}), len(rows))
        unchanged = [r for r in rows if r["source"] == "synthetic_control"]
        self.assertEqual(len(unchanged), 300)
        self.assertEqual(len({r["text"] for r in unchanged}), 300)
        self.assertTrue(all(r["text"] == r["reference"] for r in unchanged))
        self.assertGreaterEqual(sum(r["source"] == "hand_authored" for r in rows), 50)
        self.assertTrue(any(r["source"] == "human_read_asr" for r in rows))

    def test_exact_and_noop(self):
        changed = self.row("Um, hello.", "Hello.", "Hello.")
        unchanged = self.row("Keep this.", "Keep this.", "Keep this.")
        summary = summarize([changed, unchanged])
        self.assertEqual(summary["correction_exact"], 1.0)
        self.assertEqual(summary["unchanged_restraint"], 1.0)
        self.assertEqual(summary["edit_precision"], 1.0)
        self.assertEqual(summary["edit_recall"], 1.0)

    def test_critical_added_removed_changed(self):
        for result in ("Send $17.90.", "Do not send $71.09.", "Do not not send $17.90."):
            row = self.row("Do not send $17.90.", "Do not send $17.90.", result,
                           ["Do not", "$17.90"])
            self.assertTrue(row["critical_violation"])
            self.assertTrue(row["introduced_critical"])

    def test_preexisting_asr_error_distinct_from_introduced(self):
        raw = "Send one chair."
        row = self.row(raw, "Send two chairs.", raw)
        self.assertTrue(row["critical_violation"])
        self.assertFalse(row["introduced_critical"])

    def test_reference_absent_words_are_not_claimed_hallucinations(self):
        row = self.row("The file checklist.", "The final checklist.", "The file checklist.")
        self.assertEqual(row["reference_absent_words"], 1)
        self.assertFalse(row["changed"])

    def test_wrong_raw_rejected(self):
        fixture = case("example", "example", "input", "reference")
        with self.assertRaises(ValueError):
            score_case(fixture, dict(raw="another", rendered="reference"))


if __name__ == "__main__":
    unittest.main()
