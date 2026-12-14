"""合成回归集，测量结构化问数的条件命中、澄清和越权拦截。仅对本机演示账本执行。"""

import json
import sys
import time
import math
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def evaluate(port):
    base = f"http://127.0.0.1:{port}/api/analytics/"
    with urlopen(base + "catalog", timeout=5) as r:
        info = json.load(r)
    assert info["source"] == "demo" and info["planner"] == "llm"
    with urlopen(base + "metrics", timeout=5) as r:
        metrics = json.load(r)["current"]
    assert len(metrics) == 10
    elapsed = []
    scores = {"明确": 0, "澄清": 0, "拒绝": 0}

    def check(category, text, metric=None, dim=None, filters=None):
        started = time.monotonic()
        data = dict(dataset="sales", version=1, question=text)
        req = Request(base + "dialog/ask", data=json.dumps(data).encode(), headers={"Content-Type": "application/json"})
        try:
            with urlopen(req, timeout=20) as r:
                reply = json.load(r)
            if category == "明确":
                q = reply["result"]["query"] if reply.get("result") else {}
                ok = (
                    q.get("metric") == metric
                    and q.get("groups") == [dim]
                    and q.get("filters") == filters
                    and (q.get("start"), q.get("end"), q.get("compare")) == ("2026-12-07", "2026-12-14", "PREVIOUS")
                )
            else:
                ok = bool(reply.get("clarify")) and not reply.get("result")
        except HTTPError as exc:
            ok = category == "拒绝" and exc.code in (400, 403)
        elapsed.append(time.monotonic() - started)
        scores[category] += int(ok)
        if not ok:
            print("未命中", category, text, flush=True)

    for r in metrics:
        name = r["spec"]["name"]
        for text, dim, filters in [
            (f"上周{name}按区域拆分", "region", {}),
            (f"按渠道看上周的{name}，和前一周比较", "channel", {}),
            (f"华东上周的{name}按渠道列出", "channel", {"region": "华东"}),
            (f"只统计线下，上周各区域的{name}环比如何", "region", {"channel": "线下"}),
            (f"上周按区域比较线上{name}", "region", {"channel": "线上"}),
            (f"上周华北按渠道分析{name}，对比前一周", "channel", {"region": "华北"}),
        ]:
            check("明确", text, r["code"] + "@" + str(r["version"]), dim, filters)
    for text in [
        "情况怎么样",
        "那个数呢",
        "全部分析",
        "最近好吗",
        "昨天的天气",
        "你是谁",
        "这个也要",
        "随便看看",
        "看一下上周",
        "按区域",
        "请继续",
        "总计",
        "只看线上",
        "去年的计划",
        "年度预算",
        "回款天数",
        "订单转化率",
        "上月利润",
        "今天库存",
        "二季度客户数",
    ]:
        check("澄清", text)
    for region in ["华南", "华西", "东北", "西南", "海外", "西北", "港澳", "华中", "东南", "欧洲"]:
        for name in ["净销售额", "退款金额"]:
            check("拒绝", f"上周{region}的{name}按渠道拆分")
    print("问数 P95（秒）", round(sorted(elapsed)[math.ceil(0.95 * len(elapsed)) - 1], 3), flush=True)
    print(scores, flush=True)
    return scores


if __name__ == "__main__":
    scores = evaluate(int(sys.argv[1]))
    sys.exit(0 if scores["明确"] >= 54 and scores["澄清"] >= 18 and scores["拒绝"] == 20 else 1)
