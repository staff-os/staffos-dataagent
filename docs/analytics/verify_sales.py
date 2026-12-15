"""复核方案中的模拟收退款账本。仅在内存中运行，不连接真实业务系统。"""

import sqlite3
import unittest
from decimal import Decimal, ROUND_HALF_UP


# 一万元对应一百万分。流水用正金额，类型决定加减方向。
UNIT = 1_000_000
PREVIOUS, CURRENT, END = "2026-11-30", "2026-12-07", "2026-12-14"
EVENTS = [
    # 租户、事件、原单、入账日、区域、渠道、类型、金额（万元）、状态
    (1, 1, "A", PREVIOUS, "华东", "线上", "收", 25, "成功"),
    (1, 2, "B", "2026-12-01", "华东", "线上", "收", 25, "成功"),
    (1, 3, "C", "2026-12-02", "华东", "线下", "收", 15, "成功"),
    (1, 4, "A", "2026-12-03", "华东", "线上", "退", 5, "成功"),
    (1, 5, "D", "2026-12-06", "华北", "线下", "收", 40, "成功"),
    (1, 6, "E", CURRENT, "华东", "线上", "收", 35, "成功"),
    (1, 7, "F", "2026-12-08", "华东", "线下", "收", 10, "成功"),
    (1, 8, "A", "2026-12-09", "华东", "线上", "退", 7, "成功"),
    (1, 9, "A", "2026-12-10", "华东", "线上", "退", 3, "成功"),
    (1, 10, "G", "2026-12-13", "华北", "线下", "收", 45, "成功"),
    (1, 11, "H", CURRENT, "华东", "线上", "收", 90, "撤销"),
    (1, 12, "I", END, "华东", "线上", "收", 80, "成功"),
    (2, 1, "A", CURRENT, "华东", "线上", "收", 99, "成功"),
]


def totals(db, tenant, regions, start, end, channel=None):
    # 模拟服务端提供的区域范围，空范围直接拒绝。
    if not regions:
        raise PermissionError("未授予区域")
    slots = ",".join("?" for _ in regions)
    sql = f"""
        SELECT SUM(CASE WHEN kind='收' THEN cents ELSE 0 END),
               SUM(CASE WHEN kind='退' THEN cents ELSE 0 END),
               COUNT(DISTINCT CASE WHEN kind='收' THEN order_id END),
               COUNT(DISTINCT CASE WHEN kind='退' THEN order_id END)
          FROM ledger
         WHERE tenant=? AND region IN ({slots}) AND posted>=? AND posted<?
           AND state='成功' AND (? IS NULL OR channel=?)
    """
    return db.execute(sql, (tenant, *regions, start, end, channel, channel)).fetchone()


def net(row):
    return None if row[0] is None else row[0] - row[1]


def change_pct(value, base):
    if base is None or base <= 0 or value is None:
        return None
    return (Decimal(value - base) * 100 / base).quantize(Decimal("0.01"), ROUND_HALF_UP)


class SalesExample(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.execute("""CREATE TABLE ledger(
            tenant INTEGER, event_id INTEGER, order_id TEXT, posted TEXT,
            region TEXT, channel TEXT, kind TEXT, cents INTEGER, state TEXT,
            PRIMARY KEY (tenant, event_id))""")
        self.db.executemany("INSERT INTO ledger VALUES (?,?,?,?,?,?,?,?,?)",
                            [(*e[:7], e[7] * UNIT, e[8]) for e in EVENTS])

    def periods(self, *regions, channel=None, tenant=1):
        return tuple(totals(self.db, tenant, regions, a, b, channel)
                     for a, b in [(PREVIOUS, CURRENT), (CURRENT, END)])

    def test_regions_and_reconciliation(self):
        differences = []
        for regions, previous, current, pct in [
            (("华东",), 60, 35, "-41.67"),
            (("华北",), 40, 45, "12.50"),
            (("华东", "华北"), 100, 80, "-20.00"),
        ]:
            a, b = map(net, self.periods(*regions))
            self.assertEqual((a, b), (previous * UNIT, current * UNIT))
            self.assertEqual(change_pct(b, a), Decimal(pct))
            differences.append(b - a)
        self.assertEqual(sum(differences[:2]), differences[2])

    def test_same_amount_and_multiple_refunds(self):
        old, new = self.periods("华东")
        self.assertEqual(old, (65 * UNIT, 5 * UNIT, 3, 1))
        self.assertEqual(new, (45 * UNIT, 10 * UNIT, 2, 1))

    def test_channel_drill(self):
        self.assertEqual(list(map(net, self.periods("华东", channel="线上"))),
                         [45 * UNIT, 25 * UNIT])

    def test_weekly_review(self):
        # 区域贡献包含抵消项，两种华东拆分都应分别对平同一笔差额。
        def delta(*regions, channel=None):
            before, after = map(net, self.periods(*regions, channel=channel))
            return after - before

        total = delta("华东", "华北")
        east, north = delta("华东"), delta("华北")
        self.assertEqual((east * 100, north * 100), (125 * total, -25 * total))
        old, new = self.periods("华东")
        self.assertEqual((new[0] - old[0]) - (new[1] - old[1]), east)
        online, offline = (delta("华东", channel=name) for name in ("线上", "线下"))
        self.assertEqual((online, offline), (-20 * UNIT, -5 * UNIT))
        self.assertEqual(online + offline, east)

    def test_tenants_and_empty_grant(self):
        self.assertEqual(net(self.periods("华东", tenant=2)[1]), 99 * UNIT)
        with self.assertRaises(PermissionError):
            self.periods()

    def test_empty_and_nonpositive_base(self):
        self.assertIsNone(net(self.periods("华北", channel="线上")[1]))
        for base in (None, 0, -10):
            self.assertIsNone(change_pct(100, base))

    def test_unique_event_per_tenant(self):
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("INSERT INTO ledger SELECT * FROM ledger WHERE tenant=1 AND event_id=1")


if __name__ == "__main__":
    unittest.main(verbosity=2)
