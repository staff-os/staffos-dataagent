"""在独立 Compose 项目测试 StaffOS 模式。只使用合成数据和临时口令。"""

import json
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
import sys
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from playwright.sync_api import expect, sync_playwright


def verify(origin):
    def call(path, payload=None, sid="analyst", expected=200, origin_header=origin):
        headers = {"Content-Type": "application/json", "X-Analytics-Request": "1", "Origin": origin_header}
        if sid:
            headers["Cookie"] = "irrelevant=1; STAFFOS_SID=" + sid
        body = None if payload is None else json.dumps(payload).encode()
        req = Request(origin + "/api/analytics/" + path, data=body, headers=headers)
        try:
            with urlopen(req, timeout=30) as response:
                assert response.status == expected, (path, response.status, expected)
                return json.load(response)
        except HTTPError as exc:
            assert exc.code == expected, (path, exc.code, expected, exc.read())

    for sid in ("", "expired", "change", "mismatch"):
        call("catalog", sid=sid, expected=401)
    for sid in ("hidden", "missing", "unassigned"):
        call("catalog", sid=sid, expected=403)
    info = call("catalog")
    assert info["canAsk"] and not info["boards"] and not info["dialog"]
    assert info["regions"] == ["华东"] and info["planner"] == "llm"
    assert [m["code"] for m in info["metrics"]] == ["NET"]
    plan = dict(metric="NET", groupBy="REGION", region=None, channel=None)
    base = dict(plan=plan, snapshot=info["snapshot"])
    call("queries", base, origin_header="https://wrong.invalid", expected=403)
    call("queries", dict(base, tenantId=2), expected=400)
    call("queries", dict(base, plan=dict(plan, region="华北")), expected=403)
    call("queries", dict(base, plan=dict(plan, metric="PAID")), expected=403)
    call("queries", dict(base, snapshot=dict(info["snapshot"], batch="other")), expected=409)
    call("queries", dict(base, snapshot=dict(info["snapshot"], context="stale")), expected=409)
    call("queries", base, "viewer", 403)
    call("questions", dict(base, question="问数"), "viewer", 403)
    call("dashboards/sales/render", base, "viewer", 400)
    assert call("dashboards/sales/render", {}, "viewer")["total"]["current"] == {"NET": 35000000}
    result = call("queries", base)
    assert result["metric"]["code"] == "NET" and result["metric"]["version"] == 2
    assert result["total"]["previous"] == {"NET": 60000000}
    assert result["total"]["current"] == {"NET": 35000000}
    assert result["rows"][0]["label"] == "华东"
    assert call("questions", dict(base, question="仅电商"))["total"]["current"] == {"NET": 25000000}
    for word, status in [("非法", 400), ("越界", 403), ("隐藏", 403), ("歧义", 400), ("离线", 502), ("截断", 502)]:
        call("questions", dict(base, question=word), expected=status)
    call("questions", dict(base, question="撤权"), "revoke", 401)
    call("api/analytics/demo/query", base | {"question": "退款"}, expected=400)
    call("api/analytics/demo/query", {"plan": plan}, expected=404)
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        page = browser.new_page()
        page.context.add_cookies([dict(name="STAFFOS_SID", value="analyst", url=origin)])
        page.goto(origin + "/apps/analytics/")
        expect(page.locator(".stat")).to_have_count(1)
        expect(page.locator(".stat")).to_contain_text("35 万元")
        expect(page.locator(".examples")).to_contain_text("大模型问数")
        page.get_by_label("问数", exact=True).fill("仅电商")
        page.get_by_label("问数", exact=True).press("Enter")
        expect(page.locator(".stat")).to_contain_text("25 万元")
        page.context.clear_cookies()
        page.get_by_role("button", name="重置").click()
        expect(page.get_by_role("alert")).to_contain_text("登录已过期")
        expect(page.locator(".stat")).to_have_count(0)
        browser.close()
    print("会话、权限、批次、指标、模型协议及浏览器验证通过")
    return call


def verify_center(call, slow_test):
    def manage(action, expected=200, **args):
        args.setdefault("revision", 0)
        return call("data/manage", dict(action=action, **args), "manager", expected)

    call("data", expected=403)
    info = call("data", sid="manager")
    assert "password" not in json.dumps(info) and "jdbc:" not in json.dumps(info)
    assert info["canManage"] and info["canAuthorize"]
    call("data", sid="member", expected=403)
    manage("test", source=dict(name="测试订单", binding="orders"))
    manage("source", 400, source=dict(name="订单", binding="orders", url="invalid"))
    asset = manage("source", source=dict(name="订单", binding="orders"))
    key = asset["id"]
    manage("source", 409, id=key, revision=0, source=asset["body"])
    manage("inspect", 403, id=key, view="sales_batch_v")
    fields = manage("inspect", id=key, view="orders_v")
    assert {f["key"] for f in fields} == {"posted_day", "cents", "region", "channel"}
    definition = dict(name="订单明细", source=key, view="orders_v", fields=fields)
    manage("save", 400, dataset=dict(definition, fields=[dict(fields[0], key="tenant_id")]))
    item = manage("save", dataset=definition)
    ident = item["id"]
    manage("deleteSource", 409, id=key, revision=1)
    manage("publish", id=ident, revision=1, dataset=definition)
    grant = dict(
        subject="ORG",
        member=123,
        enabled=True,
        regions=["华东"],
        channels=["线上"],
        metrics=["NET", "PAID", "REFUND"],
        dimensions=["REGION", "CHANNEL"],
        datasets=[ident + "@1"],
    )
    call("data/access", dict(revision=0, policy=dict(grant, regions=["未知"])), "manager", 403)
    call("data/access", dict(revision=0, policy=dict(grant, subject="USER", member=101)), "manager", 400)
    call("data/access", dict(revision=0, policy=grant), "manager")
    view = call("data", sid="member")
    assert len(view["datasets"]) == 1 and not view["sources"] and not view["policies"] and not view["canManage"]
    call("data/manage", dict(action="deleteDraft", id=ident, revision=2), "member", 403)
    call("data/access", dict(revision=0, policy=grant), "member", 403)
    selection = dict(id=ident, version=1)
    call("data/preview", dict(selection, sql="invalid"), "member", 400)
    call("data/profile", dict(selection, region="华北"), "member", 400)
    profile = call("data/profile", selection, "member")
    rows = call("data/preview", selection, "member")["rows"]
    assert profile["rows"] == len(rows) and profile["limit"] == 10000
    assert all(col["distinctValues"] == 1 for col in profile["columns"] if col["field"]["key"] in ["region", "channel"])
    assert 0 < len(rows) <= 20 and all(r["region"] == "华东" and r["channel"] == "线上" for r in rows)
    lib = call("metrics", sid="manager")
    assert len(lib["current"]) == 10
    call("metrics", sid="analyst", expected=403)
    call("explore", dict(metric="NET@2", groups=["region"], filters={}), "member", 403)
    spec = dict(
        name="订单平均值",
        aliases=["订单均额"],
        meaning="已授权订单金额均值",
        unit="分",
        dataset=ident,
        version=1,
        op="AVG",
        field="cents",
    )
    draft = call("metrics/edit", dict(action="submit", revision=0, spec=spec), "manager")
    review = dict(id=draft["id"], revision=1, approve=True, evidence="对账无误")
    call("metrics/review", review, "manager", 403)
    call("metrics/review", review, "reviewer")
    q = dict(
        metric=draft["id"] + "@1",
        time="posted_day",
        start="2026-12-07",
        end="2026-12-14",
        groups=["region", "channel"],
        filters={},
        compare="YEAR",
    )
    report = call("explore", q, "member")
    assert (
        report["total"]["value"] == 15000000
        and report["total"]["prior"] == 10000000
        and report["total"]["growth"] == 50
    ), report
    assert report["rows"][0]["labels"] == ["华东", "线上"]
    call("explore", dict(q, sql="invalid"), "member", 400)
    call("explore", dict(q, filters={"channel": "线下"}), "member", 403)
    from datetime import date, timedelta

    end = date.fromisoformat(lib["end"])
    weekly = dict(q, metric="NET@2", compare="PREVIOUS", end=lib["end"], start=str(end - timedelta(days=7)))
    result = call("explore", weekly, "manager")
    assert result["total"]["value"] == 80000000 and result["total"]["growth"] == -20
    slow_test(call, q)
    manage("publish", id=ident, revision=2, dataset=definition)
    call("explore", q, "member", 403)
    call("data/preview", selection, "member", 403)
    call("data/preview", selection, "manager", 409)
    call("data/profile", selection, "member", 403)
    call("data/profile", selection, "manager", 409)
    call("data/access", dict(revision=0, policy=dict(grant, subject="USER", member=104, enabled=False)), "manager")
    call("data", sid="member", expected=403)
    print("连接引用、版本并发、发布、权限继承与个人停用验证通过")


def verify_studies(call):
    from datetime import date, timedelta

    end = date.fromisoformat(call("metrics", sid="manager")["end"])
    q = dict(
        metric="NET@2",
        groups=["region"],
        filters={},
        time="posted_day",
        start=str(end - timedelta(days=7)),
        end=str(end),
        compare="PREVIOUS",
    )
    result = call("studies/run", q, "manager")
    assert result["reconciled"] == -20000000
    assert sum(f["effect"] for f in result["factors"]) == -20000000
    assert [d["contribution"] for d in result["drivers"]] == [125, -25]
    grouped = call(
        "studies/run",
        dict(q, groups=["region", "channel"], start=str(end - timedelta(days=7)), end=str(end - timedelta(days=5))),
        "manager",
    )
    assert any(d["singlePeriod"] for d in grouped["drivers"])
    rate = call("studies/run", dict(q, metric="RETURN_RATE@1"), "manager")
    assert not rate["drivers"] and rate["reason"]
    call("studies/run", dict(q, filters={"region": "华南"}), "manager", 403)
    call("studies/run", dict(q, userId=103), "manager", 400)
    call("studies", sid="viewer", expected=403)
    edit = dict(title="季度跟踪", revision=0, remove=False, steps=[dict(query=q, chart="BAR")])
    call("studies/save", dict(edit, steps=edit["steps"] * 9), "manager", 400)
    call(
        "studies/save",
        dict(edit, steps=[dict(query=dict(q, filters={"channel": "未知"}), chart="BAR")]),
        "manager",
        403,
    )
    asset = call("studies/save", edit, "manager")
    saved = dict(edit, id=asset["id"], revision=1)
    assert not call("studies", sid="reviewer")["items"]
    assert "result" not in call("studies", sid="manager")["items"][0]["body"]
    call("studies/save", saved, "reviewer", 403)
    call("studies/save", saved, "manager")
    call("studies/save", saved, "manager", 409)
    call("studies/save", dict(saved, revision=2, remove=True), "manager")
    assert not call("studies", sid="manager")["items"]
    print("归因核对、单期分组、非可加指标、分析路径隔离与版本冲突通过")


def verify_dialog(call):
    def ask(q, parent=None, sid="manager", status=200):
        return call("dialog/ask", dict(dataset="sales", version=1, question=q, parent=parent), sid, status)

    assert ask("不确定")["clarify"]
    ask("越界", status=403)
    ask("多余", status=400)
    answer = ask("上周净销售额按区域拆分")
    assert answer["result"]["total"]["value"] == 80000000 and answer["chart"] == "BAR"
    parent = answer["turn"]["id"]
    ask("只看线上", parent, "reviewer", 403)
    assert not call("dialog", sid="reviewer")["recent"]
    follow = ask("只看线上", parent)
    assert follow["result"]["total"]["value"] == 25000000
    rated = call("dialog/rate", dict(id=parent, revision=1, rating="正确"), "manager")
    assert rated["body"]["rating"] == "正确"
    log = call("dialog", sid="manager")["recent"]
    assert len(log) == 2 and "25000000" not in json.dumps(log)
    print("问数澄清、上下文继承、个人历史隔离和反馈通过")


def verify_boards(call):
    directory = call("boards", sid="manager")
    assert len(directory["boards"]) == 2
    plan = dict(id="overview", revision=1, filters={})
    results = call("boards/render", plan, "manager")
    assert len(results) == 3 and results[0]["total"]["value"] == 80000000
    assert results[2]["query"]["groups"] == ["region", "channel"]
    drill = dict(plan, filters={"region": "华东"}, drill=0, dimension="channel")
    linked = call("boards/render", drill, "manager")
    assert linked[0]["total"]["value"] == 35000000 and linked[0]["query"]["groups"] == ["channel"]
    assert linked[1]["total"]["value"] == 45000000
    q = linked[0]["query"]
    bound = dict(start=q["start"], end=q["end"], filters=q["filters"])
    tile = dict(directory["boards"][0]["body"]["tiles"][0], groups=["channel"], bounds=bound, window="FIXED")
    work = call("boards/save", dict(revision=0, board=dict(title="华东分析", tiles=[tile])), "manager")
    view = dict(plan, id=work["id"])
    assert call("boards/render", view, "manager")[0]["total"]["value"] == 35000000
    assert call("boards/render", dict(view, filters={"channel": "线上"}), "manager")[0]["total"]["value"] == 25000000
    call("boards/render", dict(view, filters={"region": "华北"}), "manager", 400)
    template = dict(title="渠道报告", metric="NET@2", time="posted_day", cycle="WEEK", group="channel", threshold=10)
    report = call("reports/run", dict(template=template, plan=q), "manager")
    assert report["result"]["total"]["value"] == 35000000 and any("华东" in line for line in report["evidence"])
    assert (
        call("reports/run", dict(template=dict(template, filters={"region": "华东"})), "manager")["result"]["total"][
            "value"
        ]
        == 35000000
    )
    call("reports/run", dict(template=template, plan=dict(q, filters={"region": "华南"})), "manager", 403)
    carry = dict(dataset="sales", version=1, question="只看线上", context=dict(query=q, batch=linked[0]["batch"]))
    assert call("dialog/ask", carry, "manager")["result"]["total"]["value"] == 25000000
    call("dialog/ask", dict(carry, context=dict(query=q, batch="old")), "manager", 409)
    call(
        "dialog/ask", dict(carry, context=dict(query=dict(q, filters={"region": "未知"}), batch="old")), "manager", 403
    )
    print("组件固定范围、联动冲突、精确报告与周期模板验证通过")
    call("boards/render", dict(plan, filters={"region": "华南"}), "manager", 403)
    call("boards/render", dict(drill, dimension="tenant_id"), "manager", 400)
    board = directory["boards"][1]["body"]
    saved = call("boards/save", dict(revision=0, board=board), "manager")
    call("boards/render", dict(plan, id=saved["id"]), "reviewer", 403)
    call("boards/save", dict(id=saved["id"], revision=0, board=board), "manager", 409)
    project = call(
        "spaces/change", dict(action="save", name="测试空间", members=[], reviewers=[105], revision=0), "manager"
    )
    submit = dict(action="submit", id=project["id"], revision=1, board=saved["id"], version=1)
    call("spaces/change", submit, "manager")
    review = dict(id=project["id"], revision=2, board=saved["id"], approve=True, note="验证通过")
    call("spaces/review", review, "manager", 403)
    viewer = call("spaces", sid="reviewer")
    assert not viewer["shared"] and viewer["pending"][0]["id"] == saved["id"]
    call("spaces/review", review, "reviewer")
    req = dict(plan, id=saved["id"])
    assert call("boards/render", req, "reviewer")[0]["total"]["value"] == 10000000
    call("boards/save", dict(id=saved["id"], revision=1, board=board), "reviewer", 403)
    call("works", dict(id=saved["id"], revision=1, action="favorite"), "reviewer")
    assert saved["id"] in call("spaces", sid="reviewer")["favorites"]
    call("works", dict(id=saved["id"], revision=1, action="trash"), "manager")
    call("boards/render", req, "reviewer", 403)
    call("works", dict(id=saved["id"], revision=2, action="recover"), "manager")
    call("boards/render", dict(req, revision=2), "reviewer", 403)
    history = call("works", dict(id=saved["id"], revision=2, action="history"), "manager")
    assert len(history) == 2
    call("works", dict(id=saved["id"], revision=2, action="restore", version=1), "manager")
    print("分享复核、收藏、回收与历史恢复验证通过")
    print("内置仪表板、联动、下钻与个人作品隔离验证通过")


def verify_reports(call):
    template = dict(title="销售周报", metric="NET@2", group="region", time="posted_day", cycle="WEEK", threshold=20)
    result = call("reports/run", dict(template=template), "manager")
    assert result["anomaly"] and result["result"]["total"]["value"] == 80000000
    call("reports/run", dict(template=template), "analyst", 403)
    call("reports/run", dict(template=dict(template, group="tenant_id")), "manager", 400)
    sub = dict(template=template, enabled=True, hour=9)
    saved = call("reports/subscribe", dict(revision=0, subscription=sub), "manager")
    assert not call("reports", sid="reviewer")["subscriptions"]
    change = dict(id=saved["id"], revision=1, subscription=dict(sub, enabled=False))
    call("reports/subscribe", change, "reviewer", 403)
    call("reports/subscribe", change, "manager")
    print("异常、报告权限与订阅隔离通过")


def verify_metrics(call):
    from datetime import date, timedelta

    end = date.fromisoformat(call("metrics", sid="manager")["end"])
    values = {
        "NET@2": (80000000, 100000000, 35000000),
        "PAID@1": (90000000, 105000000, 45000000),
        "REFUND@1": (10000000, 5000000, 10000000),
        "PAY_COUNT@1": (3, 4, 2),
        "RETURN_COUNT@1": (2, 1, 2),
        "PAY_AVG@1": (30000000, 26250000, 22500000),
        "RETURN_AVG@1": (5000000, 5000000, 5000000),
        "RETURN_RATE@1": (11.111111, 4.761905, 22.222222),
        "PAY_MAX@1": (45000000, 40000000, 35000000),
        "PAY_MIN@1": (10000000, 15000000, 10000000),
    }
    for key, expected in values.items():
        query = dict(
            metric=key,
            groups=["region"],
            filters={},
            time="posted_day",
            start=str(end - timedelta(days=7)),
            end=str(end),
            compare="PREVIOUS",
        )
        total = call("explore", query, "manager")["total"]
        filtered = call("explore", dict(query, filters={"region": "华东"}), "manager")["total"]
        assert (total["value"], total["prior"], filtered["value"]) == expected, (key, total, filtered)
    print("十项指标共三十组 PostgreSQL 对账通过")


def verify_operations(call):
    call("operations", sid="analyst", expected=403)
    ops = call("operations", sid="manager")
    assert ops["totals"]["calls"] and ops["events"] and ops["models"]["current"]["name"] == "fixture-model"
    assert "question" not in ops["events"][0] and "STAFFOS_SID" not in json.dumps(ops)
    switch = dict(revision=0, choice=dict(name="fixture-2", prompt="strict-v2"))
    call("operations/model", dict(switch, choice=dict(name="unknown", prompt="strict-v2")), "manager", 400)
    call("operations/model", switch, "manager")
    call("operations/model", switch, "manager", 409)
    assert call("dialog/ask", dict(dataset="sales", version=1, question="上周净销售额按区域拆分"), "manager")["result"]
    assert any(e["operation"] == "fixture-2/strict-v2" for e in call("operations", sid="manager")["events"])
    call("operations/model", dict(revision=1, choice=dict(name="fixture-model", prompt="standard-v1")), "manager")
    job = call("jobs", dict(metric="NET@2", groups=["region"], filters={}), "manager")
    call("jobs/status", job, "reviewer", 403)
    for _ in range(30):
        state = call("jobs/status", job, "manager")
        if state["state"] not in ["QUEUED", "RUNNING"]:
            break
        time.sleep(0.1)
    assert state["state"] == "DONE" and state["result"]["total"]["value"] == 180000000, state
    print("模型白名单、提示切换、任务归属和运行审计通过")


def integration(directory, benchmark=None, rollup=False, offline=False):
    root = Path(directory).relative_to(Path.cwd()).as_posix()
    docker = ["docker"] if shutil.which("docker") else ["wsl", "-d", "Ubuntu-24.04", "--", "docker"]
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    origin = f"http://127.0.0.1:{port}"
    password = secrets.token_hex(16)
    metadata_password = secrets.token_hex(16)
    Path(directory, "meta.env").write_text(
        f"POSTGRES_PASSWORD={secrets.token_hex(20)}\nMETADATA_PASSWORD={metadata_password}\n", encoding="utf8"
    )
    policy = json.loads(Path("deploy/policy.example.json").read_text(encoding="utf8"))
    policy.extend(dict(policy[0], userId=uid, deniedRegions=[]) for uid in [103, 105])
    Path(directory, "connections.json").write_text(
        json.dumps(
            [
                dict(
                    tenant=1,
                    key="orders",
                    engine="POSTGRESQL",
                    schema="public",
                    views=["orders_v"],
                    url="jdbc:postgresql://warehouse:5432/postgres",
                    username="reader",
                    password=password,
                )
            ]
        ),
        encoding="utf8",
    )
    if benchmark:
        policy.extend(dict(policy[0], userId=201 + i, deniedRegions=[]) for i in range(20))
    policy[0]["metrics"] = ["NET"]
    Path(directory, "policy.json").write_text(json.dumps(policy), encoding="utf8")
    Path(directory, "api.env").write_text(
        f"""DATAAGENT_GATEWAY=http://fixture:8080
DATAAGENT_ORIGIN={origin}
DATAAGENT_URL=jdbc:postgresql://warehouse:5432/postgres
DATAAGENT_USERNAME=reader
DATAAGENT_META_URL=jdbc:postgresql://analytics-meta:5432/dataagent?currentSchema=bi
DATAAGENT_META_USERNAME=bi_metadata
DATAAGENT_META_PASSWORD={metadata_password}
DATAAGENT_PASSWORD={password}
DATAAGENT_ENDPOINT=http://fixture:8080/v1/chat/completions
DATAAGENT_MODEL=fixture-model
DATAAGENT_ROLLUP={str(rollup).lower()}
DATAAGENT_THINKING_DISABLED=true
DATAAGENT_MODELS=fixture-2
""",
        encoding="utf8",
    )
    Path(directory, "test.env").write_text(
        f"""FIXTURE_PORT={port}
FIXTURE_NET={secrets.randbelow(256)}
FIXTURE_PASSWORD={secrets.token_hex(16)}
DATAAGENT_CONFIG=./{root}/api.env
CONNECTIONS_FILE=./{root}/connections.json
METADATA_CONFIG=./{root}/meta.env
DATAAGENT_POLICY_FILE=./{root}/policy.json
""",
        encoding="utf8",
    )
    args = docker + ["compose", "-p", "da-test-" + secrets.token_hex(5)]
    if Path(".env").exists():
        args.extend(["--env-file", ".env"])
    args.extend(
        [
            "--env-file",
            root + "/test.env",
            "-f",
            "compose.yaml",
            "-f",
            "deploy/staffos.yaml",
            "-f",
            "deploy/connections.yaml",
            "-f",
            "tests/isolated.yaml",
        ]
    )

    if offline:
        args.extend(["-f", "deploy/offline.yaml", "-f", "deploy/offline-meta.yaml"])

    def compose(*command, **opts):
        return subprocess.run(args + list(command), check=True, **opts)

    def sql(script):
        compose("exec", "-T", "warehouse", "psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres", input=script.encode())

    def restart_test(call):
        compose(
            "exec",
            "-T",
            "analytics-meta",
            "psql",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            "postgres",
            "-d",
            "dataagent",
            input=b"INSERT INTO bi.bi_task(task_id,tenant_id,user_id,state) VALUES('test-restart',1,103,'RUNNING');",
        )
        compose("restart", "analytics-api")
        compose("up", "-d", "--wait", "--no-recreate", "analytics-api")
        assert call("jobs/status", dict(id="test-restart"), "manager")["state"] == "INTERRUPTED"
        assert call("spaces", sid="manager")["projects"]
        assert call("operations", sid="manager")["models"]["revision"] == 2
        print("重启遗留任务已中断，元数据与模型配置保留")

    def slow_test(call, query):
        sql("""CREATE OR REPLACE VIEW orders_v AS SELECT tenant_id,region::varchar AS region,channel::varchar AS channel,cents,posted_day
            FROM sales_event CROSS JOIN (SELECT pg_sleep(12)) wait_once;""")
        job = call("jobs", query, "member")
        second = call("jobs", query, "member")
        call("jobs", query, "member", 429)

        def sleeping():
            result = compose(
                "exec",
                "-T",
                "warehouse",
                "psql",
                "-At",
                "-U",
                "postgres",
                "-c",
                "SELECT count(*) FROM pg_stat_activity WHERE usename='reader' AND wait_event='PgSleep'",
                stdout=subprocess.PIPE,
            )
            return int(result.stdout.strip()) > 0

        for _ in range(8):
            if sleeping():
                break
            time.sleep(0.1)
        else:
            raise AssertionError("未观察到慢查询")
        call("jobs/cancel", job, "manager", 403)
        assert call("jobs/cancel", job, "member")["state"] == "CANCELLED"
        assert call("jobs/cancel", job, "member")["result"] is None
        assert call("jobs/cancel", second, "member")["state"] == "CANCELLED"
        time.sleep(0.3)
        assert not sleeping()
        sql(
            """CREATE OR REPLACE VIEW orders_v AS SELECT tenant_id,region::varchar AS region,channel::varchar AS channel,cents,posted_day FROM sales_event WHERE state='SUCCESS';"""
        )
        print("数据库侧已终止慢查询，重复取消无副作用")

    compose("config", "--quiet")
    try:
        compose("up", "-d", "--wait", "warehouse")
        seed = Path("src/main/resources/db/migration/V1__demo_ledger.sql").read_text(encoding="utf8")
        sql(
            seed
            + f"""
        CREATE ROLE reader LOGIN PASSWORD '{password}';
        CREATE TABLE batches AS SELECT 1::bigint AS tenant_id, 'pg-test' AS batch_id,
            date_trunc('week', now() AT TIME ZONE 'Asia/Shanghai')::date AS monday, TRUE AS complete;
        CREATE VIEW sales_batch_v AS SELECT tenant_id,batch_id,monday-14 AS start_day,monday AS end_exclusive,complete FROM batches;
        CREATE VIEW sales_event_v AS SELECT e.tenant_id, s.batch_id,
            b.monday + (e.posted_day - DATE '2026-12-14') AS posted_day, region, channel, kind, cents AS amount_cents, state
            FROM sales_event e CROSS JOIN batches b CROSS JOIN (VALUES ('pg-test'),('other')) AS s(batch_id);
        CREATE VIEW orders_v AS SELECT tenant_id,region,channel,cents,posted_day FROM sales_event WHERE state='SUCCESS'
            UNION ALL SELECT 1,'华东','线上',10000000,DATE '2025-12-09';
        GRANT SELECT ON sales_batch_v,sales_event_v,orders_v TO reader;
        """
        )
        if rollup and not benchmark:
            sql(Path("deploy/rollup.sql").read_text(encoding="utf8") + "\nGRANT SELECT ON sales_rollup_v TO reader;")
        if offline:
            compose("up", "-d", "--no-build", "--pull", "never", "--wait")
        else:
            compose("up", "-d", "--build", "--wait")
        compose(
            "exec",
            "-T",
            "analytics-api",
            "curl",
            "-fsS",
            "http://127.0.0.1:21120/.well-known/staffos-manifest.yaml",
            stdout=subprocess.PIPE,
        ).stdout.decode().index("key: analytics")
        if benchmark:
            return benchmark(origin, sql)
        call = verify(origin)
        verify_center(call, slow_test)
        verify_dialog(call)
        verify_studies(call)
        verify_boards(call)
        verify_reports(call)
        verify_operations(call)
        verify_metrics(call)
        if rollup:
            restart_test(call)
        sql("INSERT INTO batches SELECT * FROM batches;")
        call("catalog", expected=409)
        sql("UPDATE batches SET complete=FALSE;")
        call("catalog", expected=409)
        shell = call("catalog?workspace=true", sid="manager")
        assert shell["snapshot"] is None and shell["manageData"]
        call("data", sid="manager")
        print("缺失完整批次时拒绝周报查询，工作台管理保持可用")
    except Exception:
        compose("logs", "--tail=15", "fixture", "analytics-api")
        raise
    finally:
        compose("down", "--volumes")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir=Path.cwd() / "target") as temp:
        integration(temp, rollup="--rollup" in sys.argv, offline="--offline" in sys.argv)
