"""独立本机压测，使用临时数据库和模拟网关，真实数据库聚合，模型调用保持隔离。"""

import argparse
import concurrent.futures
import json
import math
import tempfile
import threading
import time
from collections import defaultdict
from datetime import date, timedelta
from pathlib import Path
from urllib.request import Request, urlopen
from integration import integration
from verify_benchmark import verify


def seed(sql, rollup):
    sql("""
    CREATE TABLE load_event AS SELECT 1::bigint AS tenant_id, 'pg-test'::text AS batch_id,
        b.monday-1-(n%14) AS posted_day, CASE WHEN n%3=0 THEN '华东' ELSE '华北' END AS region,
        CASE WHEN n%5<2 THEN '线上' ELSE '线下' END AS channel,
        CASE WHEN n%11=0 THEN 'REFUND' ELSE 'PAY' END AS kind, (10000+n%1000)::bigint AS amount_cents,
        'SUCCESS'::text AS state FROM batches b CROSS JOIN generate_series(1,1000000) n;
    ANALYZE load_event;
    DROP VIEW sales_event_v;
    CREATE VIEW sales_event_v AS SELECT * FROM load_event;
    GRANT SELECT ON sales_event_v TO reader;
    """)
    if rollup:
        sql(Path("deploy/rollup.sql").read_text(encoding="utf8") + "\nGRANT SELECT ON sales_rollup_v TO reader;")


def benchmark(origin, sql, seconds, rollup, output):
    seed(sql, rollup)

    def call(i, path, data=None):
        headers = {
            "Cookie": "STAFFOS_SID=load" + str(i),
            "Origin": origin,
            "X-Analytics-Request": "1",
            "Content-Type": "application/json",
        }
        req = Request(
            origin + "/api/analytics/" + path, headers=headers, data=json.dumps(data).encode() if data else None
        )
        with urlopen(req, timeout=50) as r:
            return json.load(r)

    end = date.fromisoformat(call(0, "metrics")["end"])
    query = dict(
        metric="NET@2",
        groups=["region"],
        filters={},
        time="posted_day",
        start=str(end - timedelta(days=7)),
        end=str(end),
        compare="PREVIOUS",
    )
    tasks = [("explore", query)] + [
        ("boards/render", dict(id=name, revision=1, filters={})) for name in ("overview", "returns")
    ]
    stats = defaultdict(list)
    errors = defaultdict(int)
    barrier = threading.Barrier(20)

    def run(i):
        barrier.wait(timeout=20)
        start = time.monotonic()
        n = 0
        while time.monotonic() - start < seconds:
            path, payload = tasks[(n + i) % len(tasks)]
            category = ("cold" if n < 3 else "warm") + "_" + payload.get("id", "query")
            before = time.monotonic()
            try:
                data = call(i, path, payload)
                if path == "explore":
                    assert data["total"]["value"] > 0
                else:
                    assert len(data) == 3 and data[0]["batch"] == "pg-test"
                stats[category].append(round(time.monotonic() - before, 4))
            except Exception as e:
                errors[category + "_" + str(getattr(e, "code", type(e).__name__))] += 1
            n += 1
            time.sleep(max(0, 1 - (time.monotonic() - before)))

    def summary():
        rows = {}
        for name, times in list(stats.items()):
            values = sorted(times)
            if values:
                rows[name] = {"count": len(values), "p95": values[math.ceil(len(values) * 0.95) - 1], "max": values[-1]}
        return {
            "seconds": round(time.monotonic() - began),
            "users": 20,
            "events": 1000000,
            "errors": dict(errors),
            "cases": rows,
        }

    began = time.monotonic()
    with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
        futures = [pool.submit(run, i) for i in range(20)]
        while not all(f.done() for f in futures):
            concurrent.futures.wait(futures, timeout=30)
            output.write_text(json.dumps(summary(), indent=2), encoding="utf8")
        for f in futures:
            f.result()
    report = summary()
    print(report)
    # 保留错误计数并继续检查业务数值，性能异常和金额差异分别判定。
    request = Request(origin + "/api/analytics/operations", headers={
        "Origin":origin, "Cookie":"STAFFOS_SID=manager", "X-Analytics-Request":"1",
    })
    with urlopen(request,timeout=20) as response:
        counters = json.load(response)
        report["ledger"] = counters.get("ledger")
        report["cache"] = counters["cache"]
    output.write_text(json.dumps(report,indent=2),encoding="utf8")
    report["verified"] = verify(origin)
    output.write_text(json.dumps(report,indent=2),encoding="utf8")
    assert not errors and len(stats) == 6 and report["verified"] == 100


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("seconds", type=int, nargs="?", default=1800)
    parser.add_argument("--rollup", action="store_true", help="使用预汇总视图")
    parser.add_argument("--offline", action="store_true", help="使用离线交付镜像")
    args = parser.parse_args()
    if args.seconds < 3:
        parser.error("运行时间至少为 3 秒")
    suffix = ("-offline" if args.offline else "") + ("-rollup" if args.rollup else "")
    output = Path("target") / ("performance" + suffix + ".json")
    output.parent.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent.resolve()) as temp:
        integration(
            temp,
            lambda origin, sql: benchmark(origin, sql, args.seconds, args.rollup, output),
            args.rollup,
            args.offline,
        )
