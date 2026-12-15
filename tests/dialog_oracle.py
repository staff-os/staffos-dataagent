"""独立复算模拟账本。按分记账，保留空值。期望值不从指标接口、查询计划或 SQL 生成。"""

from decimal import Decimal, ROUND_HALF_UP

# 对应 11 月 30 日及 12 月 7 日开始的两个完整自然周。只列租户 1 的成功流水。
PAST = [
    ("华东", "线上", "PAY", 25000000), ("华东", "线上", "PAY", 25000000),
    ("华东", "线下", "PAY", 15000000), ("华东", "线上", "REFUND", 5000000),
    ("华北", "线下", "PAY", 40000000),
]
NOW = [
    ("华东", "线上", "PAY", 35000000), ("华东", "线下", "PAY", 10000000),
    ("华东", "线上", "REFUND", 7000000), ("华东", "线上", "REFUND", 3000000),
    ("华北", "线下", "PAY", 45000000),
]
METRICS = {
    "PAID@1": "实收金额", "REFUND@1": "退款金额", "NET@2": "净销售额",
    "PAY_COUNT@1": "收款笔数", "RETURN_COUNT@1": "退款笔数", "PAY_AVG@1": "笔均收款",
    "RETURN_AVG@1": "笔均退款", "RETURN_RATE@1": "退款金额占比",
    "PAY_MIN@1": "最小单笔收款", "PAY_MAX@1": "最大单笔收款",
}
ADDITIVE = {"PAID@1", "REFUND@1", "NET@2", "PAY_COUNT@1", "RETURN_COUNT@1"}
INDEX = {"region": 0, "channel": 1}
NUMBERS = ("value", "prior", "change", "growth", "share", "rank")


def cases():
    for key, name in METRICS.items():
        for text, dim, filters in [
            (f"上周{name}按区域拆分", "region", {}),
            (f"按渠道看上周的{name}，和前一周比较", "channel", {}),
            (f"华东上周的{name}按渠道列出", "channel", {"region": "华东"}),
            (f"只统计线下，上周各区域的{name}环比如何", "region", {"channel": "线下"}),
            (f"上周按区域比较线上{name}", "region", {"channel": "线上"}),
            (f"上周华北按渠道分析{name}，对比前一周", "channel", {"region": "华北"}),
        ]:
            yield text, dict(metric=key, time="posted_day", groups=[dim], filters=filters,
                             start="2026-12-07", end="2026-12-14", compare="PREVIOUS")


def ratio(a, b):
    if a is None or not b:
        return None
    return (Decimal(a) / b).quantize(Decimal("0.000001"), rounding=ROUND_HALF_UP)


def value(events, metric):
    if not events:
        return None
    pay = [e[3] for e in events if e[2] == "PAY"]
    refunds = [e[3] for e in events if e[2] == "REFUND"]
    return {
        "PAID@1": sum(pay), "REFUND@1": sum(refunds), "NET@2": sum(pay) - sum(refunds),
        "PAY_COUNT@1": len(pay), "RETURN_COUNT@1": len(refunds),
        "PAY_AVG@1": ratio(sum(pay), len(pay)), "RETURN_AVG@1": ratio(sum(refunds), len(refunds)),
        "RETURN_RATE@1": ratio(sum(refunds)*100, sum(pay)),
        "PAY_MIN@1": min(pay, default=None), "PAY_MAX@1": max(pay, default=None),
    }[metric]


def expected(query):
    metric = query["metric"]
    dim = INDEX[query["groups"][0]]
    filters = query["filters"]
    periods = [[e for e in rows if all(e[INDEX[k]] == v for k, v in filters.items())] for rows in (NOW, PAST)]
    labels = sorted({e[dim] for rows in periods for e in rows})
    parts = {k: [value([e for e in rows if e[dim] == k], metric) for rows in periods] for k in labels}
    overall = [value(rows, metric) for rows in periods]

    def item(v, prior, label=None):
        change = v - prior if v is not None and prior is not None else None
        growth = ratio(change*100, prior) if change is not None and prior > 0 else None
        share = rank = None
        if label is not None and v is not None:
            if metric in ADDITIVE and overall[0] and overall[0] > 0:
                share = ratio(v*100, overall[0])
            rank = 1 + sum(x is not None and x > v for x, _ in parts.values())
        return dict(labels=[label] if label is not None else [], value=v, prior=prior,
                    change=change, growth=growth, share=share, rank=rank)

    return dict(query=query, batch="demo-20261213", prior=dict(start="2026-11-30", end="2026-12-07"),
                total=item(*overall), rows=[item(*parts[k], k) for k in labels])


def project(result):
    # 只保存固定模拟题的计划、批次和数值，排除会话、原始响应及模型文本。
    def row(item):
        return {k: item[k] for k in ("labels", *NUMBERS) if k in item}
    return dict(query=result.get("query"), batch=result.get("batch"), prior=result.get("prior"),
                total=row(result.get("total") or {}), rows=[row(r) for r in result.get("rows", [])])


def differences(reference, actual):
    errors = [k for k in ("query", "batch", "prior") if reference[k] != actual.get(k)]

    def compare(label, target, observed):
        if observed.get("labels") != target["labels"]:
            errors.append(f"{label}.labels")
        for key in NUMBERS:
            if key not in observed or isinstance(observed[key], bool) or observed[key] != target[key]:
                errors.append(f"{label}.{key}")

    compare("合计", reference["total"], actual["total"])
    if len(actual["rows"]) != len(reference["rows"]):
        errors.append("分组个数")
    for row in reference["rows"]:
        matches = [r for r in actual["rows"] if r.get("labels") == row["labels"]]
        label = row["labels"][0]
        if len(matches) != 1:
            errors.append(label + "缺失或重复")
        else:
            compare(label, row, matches[0])
    return errors
