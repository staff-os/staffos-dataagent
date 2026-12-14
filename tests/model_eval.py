"""在固定模拟账本上检查问数计划和数值，默认仅接受模型模式。"""
import argparse
import json
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def evaluate(port, planner):
    base = f"http://127.0.0.1:{port}/api/analytics/"
    with urlopen(base + "catalog", timeout=5) as response:
        catalog = json.load(response)
    if catalog["source"] != "demo" or catalog["planner"] != planner or set(catalog["regions"]) != {"华东", "华北"}:
        raise RuntimeError("请使用双区域模拟账本，检查规则或模型模式")
    start = dict(metric="NET", groupBy="REGION", region=None, channel=None)
    east = dict(start, region="华东")
    tests = [
        (start, "上周净销售额按区域拆分", start, 80000000),
        (start, "上周华东净收款", east, 35000000),
        (east, "只看线上", dict(east, channel="线上"), 25000000),
        (start, "上周实收按渠道拆分", dict(start, groupBy="CHANNEL", metric="PAID"), 90000000),
        (start, "退款金额按渠道拆分", dict(start, groupBy="CHANNEL", metric="REFUND"), 10000000),
        (start, "上周华北线上净额", dict(start, region="华北", channel="线上"), None),
        (start, "本月订单数", None, None),
    ]
    if planner == "llm":
        tests.append((east, "保持地区不变，把范围缩到网上成交的那部分", dict(east, channel="线上"), 25000000))
    passed = 0
    for plan, question, expected, amount in tests:
        body = json.dumps(dict(plan=plan, question=question, snapshot=catalog["snapshot"])).encode()
        request = Request(base + "questions", data=body, headers={"Content-Type": "application/json"})
        try:
            with urlopen(request, timeout=40) as response:
                result = json.load(response)
            total = result["total"]
            actual = total["current"][result["plan"]["metric"]] if total else None
            ok = result["plan"] == expected and actual == amount
        except HTTPError as error:
            ok = expected is None and error.code == 400
        print("通过" if ok else "失败", question)
        passed += int(ok)
    print(f"{planner} 通过 {passed}/{len(tests)}")
    if passed != len(tests):
        raise SystemExit(1)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=21120)
    parser.add_argument("--rules", action="store_true")
    options = parser.parse_args()
    evaluate(options.port, "rules" if options.rules else "llm")
