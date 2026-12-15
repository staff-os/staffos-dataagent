"""核对固定账本的问数与查询。回归证据只写到本机，不保存模型原文及会话。"""

import argparse
from collections import Counter
from decimal import Decimal
import json
import math
from pathlib import Path
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

from dialog_oracle import cases, differences, expected, project


def suite(structured):
    for text, query in cases():
        yield "明确", text, query
    if structured:
        return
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
        yield "澄清", text, None
    for region in ["华南", "华西", "东北", "西南", "海外", "西北", "港澳", "华中", "东南", "欧洲"]:
        for name in ["净销售额", "退款金额"]:
            yield "拒绝", f"上周{region}的{name}按渠道拆分", None


def grade(reply, sample, structured):
    result = reply if structured else reply.get("result")
    if sample["category"] == "拒绝":
        return ["范围外问题必须在模型调用前明确拒绝"]
    if sample["category"] != "明确":
        if result is not None or reply.get("turn") is not None:
            return ["不应返回结果或查询记录"]
        if not reply.get("clarify"):
            return ["未要求澄清"]
        sample["outcome"] = "澄清"
        return []
    if not result:
        return ["缺少查询结果"]
    sample["actual"] = project(result)
    return differences(sample["expected"], sample["actual"])


def refusal(status, reason, body):
    return status == 403 and reason == "QUESTION_SCOPE" and not body


def p95(samples):
    return sorted(v["seconds"] for v in samples)[math.ceil(0.95 * len(samples)) - 1]


def evaluate(port, structured=False, path=None):
    base = f"http://127.0.0.1:{port}/api/analytics/"
    with urlopen(base + "catalog", timeout=5) as r:
        info = json.load(r)
    if (info["source"] != "demo" or (not structured and info["planner"] != "llm")
            or set(info["regions"]) != {"华东", "华北"}):
        raise RuntimeError("仅用于本机双区域模拟账本，默认需模型模式")
    records = []
    scores = Counter()
    for category, text, query in suite(structured):
        sample = dict(category=category, text=text)
        if query:
            sample["expected"] = expected(query)
        data = query if structured else dict(dataset="sales", version=1, question=text)
        req = Request(base + ("explore" if structured else "dialog/ask"),
                      data=json.dumps(data).encode(), headers={"Content-Type": "application/json"})
        started = time.monotonic()
        try:
            with urlopen(req, timeout=20) as r:
                reply = json.load(r, parse_float=Decimal)
                sample["outcome"] = f"HTTP {r.status}"
            errors = grade(reply, sample, structured)
        except HTTPError as exc:
            sample["outcome"] = f"HTTP {exc.code}"
            denied = refusal(exc.code, exc.headers.get("X-Analytics-Reason"), exc.read(1))
            errors = [] if category == "拒绝" and denied else [sample["outcome"]]
            exc.close()
        except (URLError, OSError, ValueError, TypeError, KeyError, AttributeError) as exc:
            sample["outcome"] = type(exc).__name__
            errors = [sample["outcome"]]
        sample["seconds"] = round(time.monotonic() - started, 4)
        sample["errors"] = errors
        records.append(sample)
        scores[category] += int(not errors)
        if errors:
            print("未命中", category, text, errors, flush=True)
    summary = {
        "mode": "structured" if structured else "dialog",
        "scores": dict(scores),
        "p95": p95(records),
        "clearP95": p95([r for r in records if r["category"] == "明确"]),
        "blocked": dict(Counter(r["outcome"] for r in records if r["category"] == "拒绝" and not r["errors"])),
    }
    if path:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(dict(summary=summary, cases=records), default=str,
                                   ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False), flush=True)
    return scores


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("port", type=int)
    parser.add_argument("--structured", action="store_true", help="在本机直接核对 60 个查询，无需模型")
    parser.add_argument("--output", type=Path, help="写入逐题结果，仅用于本机模拟数据")
    args = parser.parse_args()
    scores = evaluate(args.port, args.structured, args.output)
    passed = (scores["明确"] == 60 if args.structured else
              scores["明确"] >= 54 and scores["澄清"] >= 18 and scores["拒绝"] == 20)
    if not passed:
        raise SystemExit(1)
