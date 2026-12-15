"""用 Python 独立复算百万行压测数据，逐项核对两期合计及各区域、渠道。"""

from collections import defaultdict
from datetime import date, timedelta
from decimal import Decimal, ROUND_HALF_UP
import json
import sys
from urllib.request import Request, urlopen


def expected():
    totals = defaultdict(lambda: [0, 0, 0, 0, 0, 20000])
    for n in range(1, 1000001):
        prior = n % 14 >= 7
        amount = 10000 + n % 1000
        group = ("华东" if n % 3 == 0 else "华北", "线上" if n % 5 < 2 else "线下")
        for key in [(), group]:
            row = totals[prior, key]
            if n % 11 == 0:
                row[1] += amount
                row[3] += 1
            else:
                row[0] += amount
                row[2] += 1
                row[4] = max(amount, row[4])
                row[5] = min(amount, row[5])

    def ratio(a, b):
        return (Decimal(a) / b).quantize(Decimal("0.000001"), rounding=ROUND_HALF_UP)

    return {
        key: {
            "PAID@1": paid,
            "REFUND@1": refund,
            "NET@2": paid - refund,
            "PAY_COUNT@1": payments,
            "RETURN_COUNT@1": returns,
            "PAY_AVG@1": ratio(paid, payments),
            "RETURN_AVG@1": ratio(refund, returns),
            "RETURN_RATE@1": ratio(100 * refund, paid),
            "PAY_MAX@1": high,
            "PAY_MIN@1": low,
        }
        for key, (paid, refund, payments, returns, high, low) in totals.items()
    }


def verify(origin):
    def call(path, payload=None):
        request = Request(
            origin + "/api/analytics/" + path,
            data=json.dumps(payload).encode() if payload else None,
            headers={
                "Origin": origin,
                "Content-Type": "application/json",
                "X-Analytics-Request": "1",
                "Cookie": "STAFFOS_SID=load0",
            },
        )
        with urlopen(request, timeout=50) as response:
            return json.load(response, parse_float=Decimal)

    reference = expected()
    end = date.fromisoformat(call("metrics")["end"])
    checked = 0
    for metric in reference[False, ()]:
        result = call(
            "explore",
            dict(
                metric=metric,
                groups=["region", "channel"],
                filters={},
                time="posted_day",
                start=str(end - timedelta(days=7)),
                end=str(end),
                compare="PREVIOUS",
            ),
        )
        assert result["batch"] == "pg-test" and len(result["rows"]) == 4
        rows = {tuple(row["labels"]): row for row in [result["total"], *result["rows"]]}
        assert len(rows) == 5
        for (prior, group), values in reference.items():
            actual = rows[group]["prior" if prior else "value"]
            assert actual == values[metric], (metric, group, prior, actual, values[metric])
            checked += 1
    assert checked == 100
    print("百万行两期、各分组和总计核对通过", checked)
    return checked


if __name__ == "__main__":
    verify("http://127.0.0.1:" + str(int(sys.argv[1])))
