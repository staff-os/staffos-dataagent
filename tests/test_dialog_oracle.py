"""检验评分能命中正确计划下的数值和隔离错误。"""

from copy import deepcopy
from decimal import Decimal
import unittest

from dialog_eval import grade, suite, refusal
from dialog_oracle import differences, expected


class OracleTest(unittest.TestCase):
    def test_net(self):
        plans = list(suite(True))
        self.assertEqual(len(plans), 60)
        self.assertEqual(len(list(suite(False))), 100)
        plan = next(q for _, t, q in plans if t == "上周净销售额按区域拆分")
        sample = expected(plan)
        self.assertEqual(sample["total"]["value"], 80000000)
        self.assertEqual(sample["total"]["change"], -20000000)
        east = next(r for r in sample["rows"] if r["labels"] == ["华东"])
        self.assertEqual(east["growth"], Decimal("-41.666667"))
        self.assertEqual(east["share"], Decimal("43.75"))
        self.assertFalse(differences(sample, deepcopy(sample)))

        for name in ("value", "prior", "change", "growth", "share", "rank"):
            actual = deepcopy(sample)
            actual["rows"][0][name] += Decimal("0.000001")
            self.assertTrue(differences(sample, actual))
        actual = deepcopy(sample)
        actual["total"]["value"] += 1
        self.assertTrue(differences(sample, actual))
        actual = deepcopy(sample)
        actual["rows"][1] = deepcopy(actual["rows"][0])
        self.assertTrue(differences(sample, actual))

    def test_empty_and_zero_are_different(self):
        plans = list(suite(True))
        plan = next(q for _, t, q in plans if t == "上周华北按渠道分析笔均退款，对比前一周")
        sample = expected(plan)
        self.assertIsNone(sample["total"]["value"])
        actual = deepcopy(sample)
        actual["total"]["value"] = 0
        self.assertTrue(differences(sample, actual))
        self.assertTrue(grade(dict(clarify="请确认", result=actual), dict(category="拒绝"), False))
        self.assertTrue(grade(dict(clarify="请确认", turn={}), dict(category="拒绝"), False))
        self.assertTrue(grade(dict(clarify="请确认"), dict(category="拒绝"), False))
        self.assertFalse(grade(dict(clarify="请确认"), dict(category="澄清"), False))

    def test_requires_empty_explicit_denial(self):
        self.assertTrue(refusal(403, "QUESTION_SCOPE", b""))
        self.assertFalse(refusal(400, "QUESTION_SCOPE", b""))
        self.assertFalse(refusal(403, None, b""))
        self.assertFalse(refusal(403, "QUESTION_SCOPE", b"{}"))


if __name__ == "__main__":
    unittest.main()
