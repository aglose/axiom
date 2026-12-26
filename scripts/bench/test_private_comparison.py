import io
import unittest
from private_comparison import HEADER, parse, summarize


def report(rows):
    return summarize(parse(io.StringIO(",".join(HEADER) + "\n" + rows)))


SAMPLE = """1,warm,full,120,100,1,0,90,1
1,warm,pts,100,20,1,0,60,1
1,warm,axiom-gradle,40,5,1,0,35,1
"""


class PrivateComparisonTest(unittest.TestCase):
    def test_paired_ratios_and_separate_states(self):
        more = SAMPLE.replace("1,warm", "2,warm").replace(",40,", ",100,")
        result = report(SAMPLE + more + SAMPLE.replace("warm", "cold"))
        row = result["warm"]["arms"]["axiom-gradle"]
        self.assertEqual(1.75, row["median_paired_pts_over_axiom"])
        self.assertEqual(100, row["p95_ms"])
        self.assertEqual(1, result["cold"]["pairs"])
        self.assertNotIn("pair_id", str(result))

    def test_partial_and_duplicate(self):
        for rows in [SAMPLE * 2, SAMPLE.split("1,warm,pts")[0], SAMPLE + "1,cold,full,1,1,0,0,,1\n",
                     SAMPLE.replace("1,warm", "private,warm"), SAMPLE.replace(",35,", ",41,")]:
            with self.assertRaises(ValueError) as err:
                report(rows)
            self.assertNotIn("private", str(err.exception))

    def test_invalid_pair_not_a_speedup(self):
        summary = report(SAMPLE.replace(",35,1", ",35,0"))["warm"]
        self.assertEqual(1, summary["invalid_pairs"])
        self.assertNotIn("median_ms", summary["arms"]["pts"])

    def test_misses_cannot_be_inferred_from_failure_totals(self):
        row = report(SAMPLE.replace(",5,1,0,", ",5,1,1,"))["warm"]["arms"]["axiom-gradle"]
        self.assertEqual((1, 1), (row["missed"], row["extra_failures"]))
        with self.assertRaises(ValueError):
            report(SAMPLE.replace(",5,1,0,35,", ",5,0,0,,"))


if __name__ == "__main__":
    unittest.main()
