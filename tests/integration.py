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

from access_checks import approve_policy
from playwright.sync_api import expect, sync_playwright


# 可选规模档位仅调整隔离 PostgreSQL 合成订单数量。
ORDER_ROWS = 300000 if "--large" in sys.argv else 100000


def verify(origin):
    def call(path, payload=None, sid="analyst", expected=200, origin_header=origin, submission=None):
        headers = {"Content-Type": "application/json", "X-Analytics-Request": "1", "Origin": origin_header}
        if submission:
            headers["Idempotency-Key"] = submission
        if sid:
            headers["Cookie"] = "irrelevant=1; STAFFOS_SID=" + sid
        if isinstance(payload, bytes):
            headers["Content-Type"] = "multipart/form-data; boundary=dataagent-source-fixture"
            body = payload
        else:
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
    call("questions", dict(base, question="只看华北上周的净销售额"), expected=403)
    call("questions", dict(base, question="上周华东线上净销售额"), expected=400)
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


def verify_center(call, slow_test, sql):
    def manage(action, expected=200, **args):
        args.setdefault("revision", 0)
        return call("data/manage", dict(action=action, **args), "manager", expected)

    def publish(action, revision, expected=200, sid="reviewer", **args):
        return call("data/publish", dict(action=action, id=ident, revision=revision, **args), sid, expected)

    call("data", expected=403)
    info = call("data", sid="manager")
    assert "password" not in json.dumps(info) and "jdbc:" not in json.dumps(info)
    assert info["canManage"] and info["canAuthorize"]
    call("data", sid="member", expected=403)
    assert manage("test", source=dict(name="测试订单", binding="orders"))["state"] == "READY"
    manage("source", 400, source=dict(name="订单", binding="orders", url="invalid"))
    asset = manage("source", source=dict(name="订单", binding="orders"))
    key = asset["id"]
    assert manage("connection", id=key)["checks"][0]["body"]["state"] == "READY"
    manage("diagnose", 409, id=key, revision=0)
    manage("diagnose", 400, id=key, revision=1, view="unregistered")
    call("data/manage", dict(action="diagnose",id=key,revision=1), "analyst", 403)
    diagnosis=manage("diagnose", id=key, revision=1)
    assert diagnosis["state"] == "READY" and diagnosis["sourceRevision"] == 1
    assert any(r["view"]=="orders_v" and r["fieldCount"]==4 for r in diagnosis["views"])
    details = manage("connection",id=key)
    assert details["checks"][0]["body"] == diagnosis
    monitor = details["monitor"]
    assert monitor["pool"]["idle"] >= 1 and monitor["pool"]["capacity"] == 4
    assert "orders_v.cents" in monitor["watch"]["body"]["latest"]
    plan = dict(id=key, revision=1, version=monitor["watch"]["revision"])
    manage("watch", 400, minutes=1, **plan)
    manage("watch", 409, minutes=60, **dict(plan,version=0))
    call("data/manage", dict(action="watch",minutes=60,**plan), "analyst",403)
    scheduled=manage("watch",minutes=60,**plan)
    assert scheduled["body"]["next"]
    manage("watch",minutes=0,**dict(plan,version=scheduled["revision"]))
    assert "password" not in json.dumps(details) and "jdbc:" not in json.dumps(details)
    sql("ALTER VIEW orders_v RENAME COLUMN cents TO amount_in_cents;")
    try:
        manage("diagnose", id=key, revision=1)
        drift = manage("connection",id=key)["monitor"]["watch"]["body"]
        call("data/manage",dict(action="inventory",revision=0),"analyst",403)
        snapshot = manage("inventory")
        table = next(v for v in snapshot["views"] if v["source"]==key and v["view"]=="orders_v")
        assert {c["name"]:c["change"] for c in table["columns"] if c["change"]}=={"amount_in_cents":"新增","cents":"移除"}
        assert "jdbc:" not in json.dumps(snapshot)
        assert {c["column"] for c in drift["changes"]} == {"orders_v.cents","orders_v.amount_in_cents"}
        sql("REVOKE SELECT ON orders_v FROM reader;")
        try:
            assert manage("diagnose",id=key,revision=1)["state"] == "VIEW_UNAVAILABLE"
            broken = manage("connection",id=key)["monitor"]["watch"]["body"]
            assert broken["failures"] == 1 and broken["latest"] == drift["latest"]
            assert key in call("data",sid="manager")["alerts"]
        finally:
            sql("GRANT SELECT ON orders_v TO reader;")
    finally:
        sql("ALTER VIEW orders_v RENAME COLUMN amount_in_cents TO cents;")
    manage("diagnose", id=key, revision=1)
    assert key not in call("data",sid="manager")["alerts"]
    print("连接池复用、列改名、权限丢失保留基准、恢复与调度版本通过")
    manage("source", 409, id=key, revision=0, source=asset["body"])
    manage("inspect", 403, id=key, view="sales_batch_v")
    fields = manage("inspect", id=key, view="orders_v")
    assert {f["key"] for f in fields} == {"posted_day", "cents", "region", "channel"}
    definition = dict(name="订单明细", source=key, view="orders_v", fields=fields, grain="一行是一笔销售事件")
    manage("save", 400, dataset=dict(definition, fields=[dict(fields[0], key="tenant_id")]))
    item = manage("save", dataset=definition)
    ident = item["id"]
    manage("deleteSource", 409, id=key, revision=1)
    manage("publish", 400, id=ident, revision=1, dataset=definition)
    publish("approve", 1, 409)
    submitted = call("data/manage", dict(action="submit", revision=1, id=ident, dataset=definition), "reviewer")
    publish("approve", submitted["revision"], 403)
    manage("submit", id=ident, revision=2, dataset=definition)
    publish("approve", 2, 409)
    publish("preflight", 2, 409)
    publish("preflight", 3, 403, sid="member")
    observed = publish("preflight", 3)
    assert observed["version"] == 1 and observed["rows"] > 0 and len(observed["columns"]) == len(fields)
    publish("approve", 3, 403, sid="manager")
    assert publish("approve", 3)["body"]["version"] == 1
    grant = dict(
        subject="ORG",
        member=123,
        enabled=True,
        regions=["华东"],
        channels=["线上"],
        metrics=["NET", "PAID", "REFUND"],
        dimensions=["REGION", "CHANNEL"],
        datasets=[],
        modelFields={ident + "@1": ["region", "channel", "posted_day", "cents"]},
    )
    call("data/access", dict(revision=0, policy=dict(grant, regions=["未知"])), "manager", 403)
    call("data/access", dict(revision=0, policy=dict(grant, subject="USER", member=101)), "manager", 400)
    approve_policy(call, dict(revision=0, policy=grant))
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
    board = dict(title="旧版模型看板", tiles=[dict(title="订单均额", metric=q["metric"], chart="TABLE", groups=["region"],
        window="FIXED", time="posted_day", compare="NONE", wide=False,
        bounds=dict(start=q["start"], end=q["end"], filters={}))])
    board = call("boards/save", dict(board=board, revision=0), "member")
    render = dict(id=board["id"], revision=board["revision"], filters={})
    assert call("boards/render", render, "member")[0]["total"]["value"] == 15000000
    restricted = dict(grant, modelFields={ident + "@1": ["cents", "region"]})
    approve_policy(call, dict(revision=1, policy=restricted))
    assert [f["key"] for f in call("data/preview", selection, "member")["fields"]] == ["region", "cents"]
    assert set(c["field"]["key"] for c in call("data/profile", selection, "member")["columns"]) == {"cents", "region"}
    call("explore", dict(metric=q["metric"], groups=["channel"], filters={}), "member", 400)
    call("explore", dict(metric=q["metric"], groups=[], filters={"channel": "线上"}), "member", 400)
    approve_policy(call, dict(revision=2, policy=dict(grant, modelFields={ident + "@1": ["region"]})))
    assert call("metrics", sid="member")["current"] == []
    call("explore", q, "member", 403)
    approve_policy(call, dict(revision=3, policy=grant))
    slow_test(call, q)
    manage("submit", id=ident, revision=4, dataset=dict(definition, name="新版订单明细"))
    assert publish("approve", 5)["body"]["version"] == 2
    assert call("explore", q, "member")["total"]["value"] == 15000000
    assert call("boards/render", render, "member")[0]["total"]["value"] == 15000000
    call("data/preview", dict(selection, version=2), "member", 403)
    assert call("data/preview", dict(selection, version=2), "manager")["rows"]
    approve_policy(call, dict(revision=4, policy=dict(grant, modelFields=grant["modelFields"] | {ident + "@2": ["cents"]})))
    assert call("data/preview", dict(selection, version=2), "member")["rows"][0].keys() == {"cents"}
    paused = manage("disableSource", id=key, revision=1)
    manage("diagnose", 409, id=key, revision=paused["revision"])
    call("explore", q, "member", 403)
    manage("enableSource", id=key, revision=paused["revision"])
    assert call("explore", q, "member")["total"]["value"] == 15000000
    impact = publish("impact", 6, version=1)
    assert impact["metrics"] >= 1 and impact["boards"] >= 1 and impact["policies"] >= 1, impact
    manage("restoreVersion", 409, id=ident, revision=5, version=1)
    manage("restoreVersion", 400, id=ident, revision=6, version=1, dataset=definition)
    call("data/manage", dict(action="restoreVersion", id=ident, revision=6, version=1), "member", 403)
    restored = manage("restoreVersion", id=ident, revision=6, version=1)
    assert restored["body"]["version"] == 2 and restored["body"]["published"]["name"] == "新版订单明细"
    assert restored["body"]["draft"]["name"] == definition["name"] and restored["body"].get("submittedBy") is None
    manage("restoreVersion", 409, id=ident, revision=7, version=1)
    manage("submit", id=ident, revision=7, dataset=restored["body"]["draft"])
    manage("restoreVersion", 409, id=ident, revision=8, version=1)
    assert publish("preflight", 8)["version"] == 3
    publish("approve", 8, 403, sid="manager")
    assert publish("approve", 8)["body"]["version"] == 3
    assert call("boards/render", render, "member")[0]["total"]["value"] == 15000000
    publish("retire", 9, version=1)
    manage("restoreVersion", 403, id=ident, revision=10, version=1)
    print("数据集草稿预检、版本恢复、冲突保护、原看板与停用隔离通过")
    call("explore", q, "member", 403)
    call("boards/render", render, "member", 403)
    call("data/preview", selection, "member", 403)
    call("data/preview", selection, "manager", 403)
    call("data/profile", selection, "member", 403)
    call("data/profile", selection, "manager", 403)
    assert call("data/profile", dict(selection, version=2), "member")["columns"][0]["field"]["key"] == "cents"
    sample = manage("submit", dataset=dict(name="单表对账样本", source=key, view="model_fixture_v",
        fields=manage("inspect", id=key, view="model_fixture_v"), grain="一行是一笔入账事件"))
    ident = sample["id"]
    publish("approve", 1)
    approve_policy(call, dict(revision=5, policy=dict(grant, modelFields={ident + "@1": ["cents"]})))
    spec = dict(name="对账金额", aliases=[], meaning="合成样本金额", unit="分", dataset=ident, version=1, op="SUM", field="cents")
    metric = call("metrics/edit", dict(action="submit", revision=0, spec=spec), "manager")
    call("metrics/review", dict(id=metric["id"], revision=1, approve=True, evidence="按三条入账对账"), "reviewer")
    metric_key = metric["id"] + "@1"
    total_query = dict(metric=metric_key, groups=[], filters={})
    total_board = dict(title="单表对账", tiles=[dict(title="合计金额", metric=metric_key, chart="NUMBER", groups=[],
        window="ALL", compare="NONE", wide=False)])
    for sid, expected in [("manager", 33000), ("member", 10000)]:
        assert call("explore", total_query, sid)["total"]["value"] == expected
        card = call("boards/save", dict(board=total_board, revision=0), sid)
        assert call("boards/render", dict(id=card["id"], revision=card["revision"], filters={}), sid)[0]["total"]["value"] == expected
    sample_selection = dict(id=ident, version=1)
    assert call("data/preview", sample_selection, "member")["rows"] == [{"cents": "10000"}]
    assert call("data/profile", sample_selection, "member")["rows"] == 1
    approve_policy(call, dict(revision=0, policy=dict(grant, subject="USER", member=104, enabled=False)))
    call("data", sid="member", expected=403)
    print("连接引用、版本并发、发布、权限继承与个人停用验证通过")


def verify_file_connection(call, sql, origin):
    def form(region="华东", content="金额,日期\n42,2026-12-09", title="CSV 验收", **options):
        boundary = "--dataagent-source-fixture"
        parts = [
            f'{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'
            for key, value in dict(name=title, engine="CSV", region=region, channel="线上", **options).items()
        ]
        parts.append(f'{boundary}\r\nContent-Disposition: form-data; name="file"; filename="orders.csv"\r\n'
                     f"Content-Type: text/csv\r\n\r\n{content}\n\r\n")
        parts.append(boundary + "--\r\n")
        return "".join(parts).encode()

    assert call("data", sid="manager")["canImport"]
    assert not call("data", sid="reviewer")["canImport"]
    call("data/import", form(), "reviewer", 403)
    call("data/import", form("未知区域"), "manager", 403)
    before = {item["id"] for item in call("data", sid="manager")["sources"]}
    csv = "销售详情\n商品号,地区标注,金额\n001,华北,12.50\n\n002,华东,44"
    def submit(content=csv, status=200, action="preview", **options):
        return call("data/import", form(content=content, action=action, header=2, **options), "manager", status)

    pre = submit()
    assert pre["rows"] == 2 and pre["proof"] and [r["row"] for r in pre["samples"]] == [3, 5]
    assert pre["columns"][2]["counts"]["numbers"] == 2
    assert pre["samples"][0]["cells"][0] == "001"
    bad = submit("说明\n品名,品名\n1,2")
    assert not bad.get("proof") and bad["issues"][0]["row"] == 2 and bad["issues"][0]["column"] == 2
    call("data/import", form(tenant=1, action="preview"), "manager", 400)
    call("data/import", form(header=1), "manager", 400)
    call("data/import", form(action="confirm"), "manager", 400)
    submit(layout='[{"key":"col_1","kind":"TEXT","include":true,"name":"任意","sql":"x"}]', status=400)
    layout = [field["choice"] for field in pre["columns"]]
    layout[0]["kind"] = "NUMBER"
    invalid = submit(layout=json.dumps(layout))
    assert invalid["errors"] == 2 and invalid["issues"][1]["row"] == 5 and not invalid.get("proof")
    layout[0]["kind"] = "TEXT"
    layout[1]["include"] = False
    layout[2]["name"] = "交易金额"
    choices = json.dumps(layout, ensure_ascii=False)
    submit(action="confirm", layout=choices, proof=pre["proof"], status=409)
    checked = submit(layout=choices)
    assert {item["id"] for item in call("data", sid="manager")["sources"]} == before
    accept = dict(action="confirm", layout=choices, proof=checked["proof"])
    submit(csv.replace("44", "55"), status=409, **accept)
    saved = submit(**accept)
    submit(status=409, **accept)
    columns = call("data/manage", dict(action="inspect", id=saved["id"], revision=0, view="imported"), "manager")
    assert {f["key"]: f["name"] for f in columns if f["key"].startswith("col_")} == {"col_1":"商品号", "col_3":"交易金额"}, columns
    call("data/manage", dict(action="deleteSource", id=saved["id"], revision=1), "manager")
    print("文件预检通过，未写入预览、行号、隐藏列、列名与文件篡改拦截、重复确认及旧接口均已检查")
    source = call("data/import", form(), "manager")
    fields = call("data/manage", dict(action="inspect", id=source["id"], revision=0, view="imported"), "manager")
    assert any(field["name"] == "金额" and field["role"] == "MEASURE" for field in fields)
    call("data/manage", dict(action="deleteSource", id=source["id"], revision=1), "manager")
    assert source["id"] not in {item["id"] for item in call("data", sid="manager")["sources"]}
    orders = next(s for s in call("data", sid="manager")["sources"] if s["body"]["binding"] == "orders")
    def manage(action, expected=200, revision=0, **values):
        return call("data/manage", dict(action=action, revision=revision, **values), "manager", expected)

    def model(csv):
        right = call("data/import", form(content=csv), "manager")
        main = manage("inspect", id=orders["id"], view="join_sample_v")
        fields = manage("inspect", id=right["id"], view="imported")
        category = next(f for f in fields if f["key"] == "col_2")
        return dict(name="跨源商品分类", source=orders["id"], view="join_sample_v", grain="每行一笔订单",
                    fields=[next(f for f in main if f["key"] == "cents"), dict(category, key="related_label")],
                    join=dict(source=right["id"], view="imported", leftKey="product_id", rightKey="col_1", kind="LEFT"),
                    relatedFields={"related_label":"col_2"})

    duplicate = model("编号,分类\n10,设备\n10,重复")
    manage("previewJoin", 422, dataset=duplicate)
    manage("deleteSource", revision=1, id=duplicate["join"]["source"])
    d = model("编号,分类\n10,设备\n20,配件")
    peer = d["join"]["source"]
    manage("previewJoin", 403, dataset=dict(d, join=dict(d["join"], source="missing")))
    manage("previewJoin", 400, dataset=dict(d, join=dict(d["join"], rightKey="col_2")))
    preview = manage("previewJoin", dataset=d)
    assert preview["summary"]["unmatchedRows"] == 1 and preview["summary"]["resultRows"] == 3, preview
    assert manage("previewJoin", dataset=dict(d, join=dict(d["join"], kind="INNER")))["summary"]["resultRows"] == 2
    saved = manage("submit", dataset=d)
    call("data/publish", dict(action="approve", id=saved["id"], revision=1), "reviewer")
    manage("deleteSource", 409, revision=1, id=peer)
    spec = dict(name="跨源销售金额", aliases=[], meaning="订单口径", unit="分", dataset=saved["id"], version=1, op="SUM", field="cents")
    metric = call("metrics/edit", dict(action="submit", revision=0, spec=spec), "manager")
    call("metrics/review", dict(id=metric["id"], revision=1, approve=True, evidence="按分类核对"), "reviewer")
    query = dict(metric=metric["id"]+"@1", groups=["related_label"], filters={})
    result = call("explore", query, "manager")
    assert {r["labels"][0]:r["value"] for r in result["rows"]} == {"设备":10000,"配件":20000,None:3000}
    manage("disableSource", revision=1, id=peer)
    call("explore", query, "manager", 403)
    manage("enableSource", revision=2, id=peer)
    assert call("explore", query, "manager")["total"]["value"] == 33000
    parent_id=saved["id"]
    candidate = manage("discover",dataset=d)
    assert any(c["leftKey"]=="product_id" and c["rightKey"]=="col_1" and c["hits"]==2 for c in candidate)
    extra = model("编号,厂商\n10,甲\n20,乙")
    link = dict(extra["join"],outputs={"dim_brand":"col_2"})
    date_col = next(f for f in manage("inspect", id=orders["id"], view="many_orders_v") if f["key"]=="sold_on")
    star = dict(d,view="many_orders_v",name="大批订单",join=dict(d["join"],extra=[link]),
                fields=d["fields"]+[date_col,dict(extra["fields"][1],key="dim_brand",name="厂商")])
    brands = model("分类,厂商名称\n设备,甲厂\n配件,乙厂")
    child = dict(brands["join"],parent=1,leftKey="col_2",rightKey="col_1",outputs={"dim_maker":"col_2"})
    chain = dict(d,name="多级分类",join=dict(d["join"],extra=[child]),
                 fields=[d["fields"][0],dict(brands["fields"][1],key="dim_maker",name="厂商名称")],relatedFields={})
    chained = manage("previewJoin",dataset=chain)
    assert {r["dim_maker"] for r in chained["preview"]["rows"]}=={"甲厂","乙厂",None}
    assert manage("previewJoin",dataset=dict(chain,join=dict(chain["join"],extra=[dict(child,kind="INNER")])))["summary"]["resultRows"]==2
    manage("previewJoin",400,dataset=dict(chain,join=dict(chain["join"],extra=[dict(child,parent=2)])))
    manage("previewJoin",400,dataset=dict(chain,join=dict(chain["join"],extra=[dict(child,leftKey="tenant_id")])))
    published = manage("submit",dataset=chain)
    call("data/publish",dict(action="approve",id=published["id"],revision=1),"reviewer")
    assert call("data/accelerate",dict(action="refresh",id=published["id"],version=1),"manager")["rows"]==3
    combo = model("编号,分类,业务渠道\n10,设备,线上\n10,另一渠道,线下\n20,配件,线下")
    manage("previewJoin",422,dataset=combo)
    combo["join"]["more"]=[dict(leftKey="channel",rightKey="col_3")]
    assert {r["related_label"] for r in manage("previewJoin",dataset=combo)["preview"]["rows"]}=={"设备","配件",None}
    print("跨源组合条件、维表级联、隐藏中间列、环路阻断与物化通过")
    before = time.monotonic()
    sample = manage("previewJoin",dataset=star)
    assert sample["summary"]["resultRows"] == ORDER_ROWS and len(sample["preview"]["rows"])==20
    assert {r["dim_brand"] for r in sample["preview"]["rows"]}=={"甲","乙"}
    print(f"{ORDER_ROWS} 行事实表和两张独立维表预览秒数",round(time.monotonic()-before,2))
    saved = manage("submit", dataset=star)
    call("data/publish",dict(action="approve",id=saved["id"],revision=1),"reviewer")
    manage("deleteSource",409,id=link["source"],revision=1)
    large = dict(spec,name="大批汇总",dataset=saved["id"])
    draft = call("metrics/edit",dict(action="submit",revision=0,spec=large),"manager")
    call("metrics/review",dict(id=draft["id"],revision=1,approve=True,evidence="关联金额"),"reviewer")
    combined = dict(metric=draft["id"]+"@1",groups=["related_label","dim_brand"],filters={})
    # 真实下推、对比范围合并和输出裁剪，最终查询仍按两个周期独立计算。
    dates = dict(time="sold_on",start="2026-09-02",end="2026-09-03")
    def trace(plan,sid="manager",expected=200):
        return call("data/profile",dict(id=saved["id"],version=1,plan=plan),sid,expected)
    trace(dates,"member",403)
    for invalid in [dict(dates,time="cents"),dict(dates,columns=["tenant_id"]),
                    dict(dates,filters={"product_id":"1"}),dict(dates,columns=["cents","cents"]),
                    dict(dates,sql="invalid"),dict(dates,start="2021-01-01"),dict(dates,columns=[])]:
        trace(invalid,expected=400)
    baseline=trace({})
    sample=trace(dict(dates,columns=["cents"]))
    assert baseline["strategy"]==sample["strategy"]=="CROSS"
    def fact(report):
        return next(s for s in report["stages"] if s["input"]=="model_main")
    assert fact(baseline)["rows"]==ORDER_ROWS and baseline["rows"]==ORDER_ROWS
    assert fact(sample)["rows"]==sample["rows"]==ORDER_ROWS//2 and sample["pushed"]==["sold_on"]
    assert sample["selected"]==2 and sample["available"]>2 and sample["residual"]==[]
    assert sum(s["columns"] for s in baseline["stages"])>sum(s["columns"] for s in sample["stages"])
    assert fact(sample)["bytes"]*2==fact(baseline)["bytes"]
    assert not any(key in str(sample) for key in ["tenant_id","product_id","SELECT ","password"])
    scoped=trace(dict(dates,compare="PREVIOUS",filters={"related_label":"设备"}))
    assert scoped["rows"]==ORDER_ROWS//2 and fact(scoped)["rows"]==ORDER_ROWS
    assert scoped["residual"]==["related_label"] and len(scoped["ranges"])==1
    yearly=trace(dict(dates,compare="YEAR"))
    assert len(yearly["ranges"])==2 and yearly["rows"]==ORDER_ROWS//2
    periods=call("explore",dict(combined,**dates,compare="PREVIOUS"),"manager")
    half=ORDER_ROWS//2
    assert periods["total"]["value"]==half**2 and periods["total"]["prior"]==half*(half+1),periods
    monthly=call("explore",dict(combined,**dates,groups=[],filters={"dim_brand":"乙"}),"manager")
    assert monthly["total"]["value"]==half**2
    print("执行诊断，主表行数及估算字节",fact(baseline)["rows"],fact(baseline)["bytes"],"→",fact(sample)["rows"],fact(sample)["bytes"],"环比、同比、维表后筛选通过",flush=True)
    started = time.monotonic()
    value = call("explore",combined,"manager")
    live = time.monotonic()-started
    def accelerate(action,sid="manager",expected=200,**opts):
        return call("data/accelerate",dict(action=action,id=saved["id"],version=1,**opts),sid,expected)
    accelerate("refresh","analyst",403)
    assert not accelerate("status")["batch"]
    generation = accelerate("refresh")
    assert generation["summaryRows"] == 2 and generation["rows"] == ORDER_ROWS and generation["indexes"] and generation["bytes"] > 0, generation
    assert accelerate("status")["batch"] == generation["batch"]
    started = time.monotonic()
    hot = call("explore",combined,"manager")
    elapsed = time.monotonic()-started
    assert hot["batch"] == generation["batch"] and hot["rows"] == value["rows"] and hot["total"]==value["total"]
    started = time.monotonic()
    assert call("explore",combined,"manager")==hot
    print(f"物化 {ORDER_ROWS} 行，对账一致。实时/构建/汇总/重复毫秒",round(live*1000),generation["buildMillis"],round(elapsed*1000),round((time.monotonic()-started)*1000))
    # 只在隔离库改动合成订单。核对时绕开快照并保留原查询的缓存与批次。
    def change_orders(delta):
        sql(f"""CREATE OR REPLACE VIEW many_orders_v AS SELECT 1::bigint tenant_id,
            '华东'::text region,'线上'::text channel,(n+{delta})::integer cents,
            (10+10*(n%2))::integer product_id, DATE '2026-09-01' + (n%2)::integer AS sold_on FROM generate_series(1,{ORDER_ROWS}) n;""")
    if "--large" in sys.argv:
        # 实际 PostgreSQL 分区。两侧日期之间另有超出跨源单表上限的历史数据。
        try:
            sql("""CREATE TABLE orders_archive(sold_on date NOT NULL, cents integer) PARTITION BY RANGE(sold_on);
                CREATE TABLE archive_prior PARTITION OF orders_archive FOR VALUES FROM ('2025-09-02') TO ('2025-09-03');
                CREATE TABLE archive_old PARTITION OF orders_archive FOR VALUES FROM ('2025-09-03') TO ('2026-09-02');
                CREATE TABLE archive_new PARTITION OF orders_archive FOR VALUES FROM ('2026-09-02') TO ('2026-09-03');
                INSERT INTO orders_archive VALUES('2025-09-02',31),('2026-09-02',76);
                INSERT INTO orders_archive SELECT '2026-03-01',n FROM generate_series(1,1000100)n;
                CREATE OR REPLACE VIEW many_orders_v AS SELECT 1::bigint tenant_id, '华东'::text region,
                    '线上'::text channel,cents,10::integer product_id,sold_on FROM orders_archive;""")
            pruned=trace(dict(dates,compare="YEAR"))
            assert fact(pruned)["rows"]==pruned["rows"]==2
            audit=call("explore/verify",dict(combined,**dates,compare="YEAR"),"manager")["result"]
            assert audit["total"]["value"]==76 and audit["total"]["prior"]==31
            print("PostgreSQL 3 个日期分区 1000102 行，同期直查传输 2 行，金额 76 / 31",flush=True)
        finally:
            change_orders(0)
            sql("DROP TABLE IF EXISTS orders_archive;")
    change_orders(1)
    try:
        fresh = call("explore/verify", combined, "manager")
        assert fresh["result"]["total"]["value"] == value["total"]["value"] + ORDER_ROWS
        assert not fresh["result"]["batch"]
        assert call("explore",combined,"manager")==hot
        print("源数据核对绕开物化快照，检出逐行一分的变化，原快照不变")
    finally:
        change_orders(0)
    config = dict(minutes=15,dateField="sold_on",days=1,minRows=ORDER_ROWS,required=["cents","sold_on"],uniqueField="cents")
    accelerate("savePolicy",expected=400,policy=dict(config,dateField="cents"),revision=0)
    accelerate("savePolicy",expected=400,policy=dict(config,required=["tenant_id"]),revision=0)
    schedule = accelerate("savePolicy",policy=config,revision=0)
    assert schedule["next"] and schedule["revision"]==1
    accelerate("savePolicy",expected=409,policy=config,revision=0)
    accelerate("clear",expected=409)
    config.update(minutes=0)
    assert not accelerate("savePolicy",revision=1,policy=config)["next"]
    # 最新日期恰有一半订单。修改全部金额，窗口外的数据应保留，窗口内重新取数。
    change_orders(2)
    try:
        window = accelerate("incremental",revision=2)
        assert window["rows"] == ORDER_ROWS and window["loaded"] == ORDER_ROWS//2 and window["fromDate"]=="2026-09-02",window
        changed = call("explore", combined, "manager")
        assert changed["total"]["value"] == value["total"]["value"] + ORDER_ROWS
        # 把奇数改成偶数后与窗口外旧行冲突，不能替换已验证快照。
        change_orders(1)
        accelerate("incremental",expected=422,revision=2)
        assert accelerate("status")["batch"] == window["batch"]
        assert "重复" in accelerate("settings")["runs"][0]["message"]
        print("跨源日期增量重读",window["loaded"],"行，窗口外金额保持不变，唯一键失败保留批次")
    finally:
        change_orders(0)
    assert not accelerate("clear")["batch"]
    # 服务任务不持有申请人的会话。上游先失败一次，子任务必须等待新批次。
    base = dict(minutes=15,dateField=None,days=1,minRows=1,required=["cents"],uniqueField=None)
    def parent(action,rev,sid="manager",expected=200,**opts):
        return call("data/accelerate",dict(action=action,id=parent_id,version=1,revision=rev,**opts),sid,expected)
    def status():
        return call("data/accelerate",dict(action="serviceStatus",version=0),"manager")
    def latest():
        return next(r for r in call("data/accelerate",dict(action="serviceList",version=0),"manager") if r["ref"]==parent_id+"@1")
    guard = dict(coverage=[dict(field="related_label",maxMissing=33.34)],
                 maxRowChange=0,drift=dict(field="cents",maxChange=10))
    baseline = dict(base,minutes=0,quality=guard)
    for bad in [dict(key=["cents"]),dict(key=["cents","cents"]),dict(key=["tenant_id","cents"]),
                dict(coverage=[dict(field="cents",maxMissing=5)]),dict(coverage=[dict(field="related_label",maxMissing=101)]),
                dict(drift=dict(field="related_label",maxChange=1)),dict(freshness=dict(field="cents",maxDays=1)),
                dict(maxRowChange=-1),dict(maxRowChange=0.001),dict(sql="invalid")]:
        parent("checkQuality",0,expected=400,policy=dict(baseline,quality=bad))
    parent("checkQuality",0,"member",403,policy=baseline)
    parent("checkQuality",1,expected=409,policy=baseline)
    trial=parent("checkQuality",0,policy=dict(baseline,quality=dict(guard,key=["related_label","cents"],
        coverage=[dict(field="related_label",maxMissing=33.33)])))
    assert not trial["passed"] and {c["rule"] for c in trial["checks"] if not c["passed"]}=={"组合唯一键","缺失率"}
    assert not parent("status",0)["batch"] and parent("settings",0)["runs"]==[]
    parent("savePolicy",0,policy=baseline)
    good=parent("refresh",1)
    assert good["quality"]["passed"] and good["quality"]["candidate"]["total"]==33000
    assert len([c for c in good["quality"]["checks"] if c["initial"]])==2
    def alter_sum(n):
        sql(f"""CREATE OR REPLACE VIEW join_sample_v AS SELECT * FROM (VALUES (1,'华东','线上',{10000*n},10),
            (1,'华东','线下',{20000*n},20),(1,'华北','线上',{3000*n},99),
            (2,'华东','线上',99999,10)) AS rows(tenant_id,region,channel,cents,product_id);""")
    try:
        alter_sum(2)
        parent("refresh",1,expected=422)
        rejected=parent("settings",1)["runs"][0]
        assert not rejected["success"] and "合计波动" in rejected["message"]
        assert rejected["quality"]["candidate"]["total"]==66000 and rejected["accepted"]["total"]==33000
        assert parent("status",1)["batch"]==good["batch"] and call("explore",query,"manager")["total"]["value"]==33000
        parent("clear",1)
        assert not parent("checkQuality",1,policy=baseline)["passed"]
    finally:
        alter_sum(1)
    assert parent("checkQuality",1,policy=baseline)["passed"]
    print("全量质量试跑未写入，1/3 缺失率边界、组合空键、金额翻倍、无效规则与清除后基线保留通过",flush=True)
    base = dict(base,quality=guard)
    assert status()["access"]["permitted"] and status()["access"]["otherReviewer"]
    parent("serviceSubmit",0,expected=400,policy=base,upstream=parent_id+"@1")
    parent("serviceSubmit",0,"member",403,policy=base)
    assert parent("serviceSubmit",0,policy=base)["plan"]["phase"]=="REVIEW"
    parent("serviceApprove",1,"manager",403)
    parent("serviceApprove",1,"reviewer")
    parent("serviceRun",1,expected=409)
    sql("REVOKE SELECT ON join_sample_v FROM reader;")
    try:
        failure=parent("serviceRun",2)
        assert failure["plan"]["phase"]=="RETRY",failure
    finally:
        sql("GRANT SELECT ON join_sample_v TO reader;")
    accelerate("serviceSubmit",revision=0,policy=dict(base,quality=None),upstream=parent_id+"@1")
    accelerate("serviceApprove","reviewer",revision=1)
    waiting=accelerate("serviceRun",revision=2)
    assert waiting["plan"]["phase"]=="WAITING"
    assert status()["alerts"]==1
    ack=parent("serviceAcknowledge",failure["revision"])
    assert ack["plan"]["acknowledgedBy"]==103 and ack["plan"]["next"]==failure["plan"]["next"]
    assert status()["alerts"]==0
    parent("serviceAcknowledge",ack["revision"],expected=409)
    complete = parent("serviceRun",ack["revision"])
    assert complete["plan"]["phase"]=="READY" and complete["plan"]["success"],complete
    accepted=call("explore",query,"manager")["batch"]
    assert accepted==parent("settings",1)["service"]["batch"]
    try:
        alter_sum(2)
        held=parent("serviceRun",complete["revision"])
        assert held["plan"]["phase"]=="QUALITY" and not held["plan"]["next"]
        assert held["plan"]["quality"]["candidate"]["total"]==66000
        assert status()["alerts"]==1
        assert call("explore",query,"manager")["batch"]==accepted
        assert call("explore/verify",query,"manager")["result"]["total"]["value"]==66000
        handled=parent("serviceAcknowledge",held["revision"])
        assert status()["alerts"]==0 and handled["plan"]["phase"]=="QUALITY"
    finally:
        alter_sum(1)
    complete=parent("serviceRun",handled["revision"])
    assert complete["plan"]["phase"]=="READY" and complete["plan"]["quality"]["passed"]
    assert complete["plan"]["quality"]["previous"]["total"]==33000
    assert parent("settings",1)["service"]["batch"]!=accepted
    print("服务任务拦截异常合计、保留合格批次、确认告警、修复重跑与来源直查对账通过",flush=True)
    child=accelerate("serviceRun",revision=waiting["revision"])
    assert child["plan"]["success"] and call("explore",combined,"manager")["batch"]
    assert accelerate("serviceHistory",revision=child["revision"])[0]["phase"]=="READY"
    accelerate("servicePause", revision=child["revision"])
    assert not call("explore",combined,"manager")["batch"]
    print("服务任务双人复核、失败重试、上游依赖、快照使用与撤销通过")
    if "--timer" in sys.argv:
        sql("REVOKE SELECT ON join_sample_v FROM reader;")
        try:
            failed=parent("serviceRun",complete["revision"])
            assert failed["plan"]["phase"]=="RETRY"
        finally:
            sql("GRANT SELECT ON join_sample_v TO reader;")
        start=time.monotonic()
        while time.monotonic()-start<95 and latest()["plan"]["phase"]!="READY":
            time.sleep(1)
        assert latest()["plan"]["phase"]=="READY" and latest()["plan"]["success"]!=complete["plan"]["success"]
        print("自动重试实测等待秒数",round(time.monotonic()-start,1))
    def change(action):
        with urlopen(Request(origin+"/fixture/"+action+"-reviewer",data=b"")) as response:
            assert json.load(response)["ok"]
    change("pause")
    assert not call("explore",query,"manager")["batch"]
    for _ in range(20):
        if latest()["plan"]["phase"]=="BLOCKED":
            break
        time.sleep(0.5)
    blocked=latest()
    assert blocked["plan"]["phase"]=="BLOCKED" and status()["alerts"]==1
    change("restore")
    assert not call("explore",query,"manager")["batch"]
    assert latest()["plan"]["phase"]=="BLOCKED"
    from sidebar import navigate
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        page = browser.new_page(viewport={"width":1440,"height":930})
        page.context.add_cookies([dict(name="STAFFOS_SID",value="manager",url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page,"数据模型")
        desk=page.locator(".service-desk")
        desk.get_by_role("button",name="1 项告警待确认").click()
        expect(desk.locator(".incident")).to_contain_text("需修复并重新复核")
        expect(desk.locator(".authority")).to_contain_text("已核验")
        page.screenshot(path="target/authorization-event.png", animations="disabled")
        desk.get_by_role("button",name="确认告警",exact=True).click()
        expect(desk.locator(".incident")).to_contain_text("由 103")
        browser.close()
    reapply=parent("serviceSubmit",latest()["revision"],policy=base)
    active=parent("serviceApprove",reapply["revision"],"reviewer")
    assert parent("serviceRun",active["revision"])["plan"]["success"]
    print("平台许可收回、授权自动阻断、恢复不复用、告警确认与重新审批通过")
    refreshed = accelerate("refresh")
    assert refreshed["batch"] != generation["batch"]
    after = call("explore", combined, "manager")
    assert after["batch"] == refreshed["batch"] and after["rows"] == hot["rows"]
    assert value["total"]["value"] == ORDER_ROWS * (ORDER_ROWS + 1) // 2 and len(value["rows"])==2
    manage("disableSource",revision=1,id=link["source"])
    call("explore",combined,"manager",403)
    manage("enableSource",revision=2,id=link["source"])
    assert not accelerate("status")["batch"]
    print("PostgreSQL × CSV 关联、预览、复核、分类汇总与双侧依赖校验通过")
    print("StaffOS 文件导入权限、区域限制、类型解析和清理验证通过")
    from migration_checks import verify_migrations
    verify_migrations(call, form, sql, origin)


def verify_join_models(call, sql):
    source = next(item for item in call("data", sid="manager")["sources"] if item["body"]["binding"] == "orders")

    def manage(action, expected=200, **values):
        return call("data/manage", dict(action=action, revision=0, **values), "manager", expected)

    def fields(view):
        return {f["key"]: f for f in manage("inspect", id=source["id"], view=view)}

    main, related = fields("join_sample_v"), fields("join_products_v")
    relation = dict(view="join_products_v", kind="LEFT", leftKey="product_id", rightKey="product_id")
    definition = dict(name="合成关联验收", source=source["id"], view="join_sample_v", grain="一行一笔合成订单",
                      fields=[main["cents"], dict(related["category"], key="related_category")],
                      join=relation, relatedFields={"related_category": "category"})
    manage("previewJoin", 400, dataset=dict(definition, join=dict(relation, rightKey="category")))
    manage("previewJoin", 403, dataset=dict(definition, join=dict(relation, view="sales_batch_v")))
    manage("save", 400, dataset=dict(definition, relatedFields={"related_category": "tenant_id"}))

    left_draft = manage("previewJoin", dataset=definition)
    assert left_draft["summary"] == dict(mainRows=3, emptyKeys=0, unmatchedRows=1, resultRows=3), left_draft
    assert {row["related_category"]: row["cents"] for row in left_draft["preview"]["rows"]} == {
        "设备": "10000", "配件": "20000", None: "3000"}
    checked = []
    for kind, rows, cents in [("LEFT", 3, 33000), ("INNER", 2, 30000)]:
        body = dict(definition, name="合成关联验收 " + kind, join=dict(relation, kind=kind))
        assert manage("previewJoin", dataset=body)["summary"]["resultRows"] == rows
        saved = manage("submit", dataset=body)
        review = dict(action="approve", id=saved["id"], revision=saved["revision"])
        call("data/publish", review, "manager", 403)
        call("data/publish", review, "reviewer")
        selected = dict(id=saved["id"], version=1)
        assert call("data/profile", selected, "manager")["rows"] == rows
        spec = dict(name="关联金额 " + kind, aliases=[], meaning="关联订单金额", unit="分", dataset=saved["id"],
                    version=1, op="SUM", field="cents")
        metric = call("metrics/edit", dict(action="submit", revision=0, spec=spec), "manager")
        call("metrics/review", dict(id=metric["id"], revision=1, approve=True, evidence="与主表金额对账"), "reviewer")
        query = dict(metric=metric["id"] + "@1", groups=["related_category"], filters={})
        result = call("explore", query, "manager")
        assert result["total"]["value"] == cents
        assert {r["labels"][0]: r["value"] for r in result["rows"]} == (
            {"设备": 10000, "配件": 20000, None: 3000} if kind == "LEFT" else {"设备": 10000, "配件": 20000})
        checked.append((selected, query))
    multi = dict(definition, name="分渠道商品编号", join=dict(relation,more=[dict(leftKey="channel",rightKey="channel")]))
    sql("INSERT INTO join_products VALUES (1,'华东','线下',10,'异渠道');")
    try:
        manage("previewJoin",422,dataset=definition)
        result = manage("previewJoin",dataset=multi)
        assert {r["related_category"] for r in result["preview"]["rows"]} == {"设备","配件",None}
        assert result["summary"]["resultRows"]==3
        pair = manage("submit",dataset=multi)
        call("data/publish",dict(action="approve",id=pair["id"],revision=1),"reviewer")
        assert len(call("data/preview",dict(id=pair["id"],version=1),"manager")["rows"])==3
        manage("previewJoin",400,dataset=dict(multi,join=dict(relation,more=[dict(leftKey="channel",rightKey="tenant_id")])))
        manage("previewJoin",400,dataset=dict(multi,join=dict(relation,more=[dict(leftKey="product_id",rightKey="product_id")])))
        sql("INSERT INTO join_products VALUES (1,'华东','线下',10,'同渠道重复');")
        manage("previewJoin",422,dataset=multi)
    finally:
        sql("DELETE FROM join_products WHERE product_id=10 AND channel='线下';")
    print("同库按编号与渠道复合关联、版本发布和同组合重复阻断通过")
    awaiting = manage("submit", dataset=dict(definition, name="重复键复核拒绝"))
    sql("INSERT INTO join_products VALUES (1,'华东','线上',10,'重复');")
    manage("previewJoin", 422, dataset=definition)
    manage("submit", 422, dataset=definition)
    call("data/publish", dict(action="approve", id=awaiting["id"], revision=awaiting["revision"]), "reviewer", 422)
    for selection, query in checked:
        call("data/preview", selection, "manager", 422)
        call("explore", query, "manager", 422)
    sql("DELETE FROM join_products WHERE category='重复';")
    assert call("data/profile", checked[0][0], "manager")["rows"] == 3
    print("同连接关联预览、双人发布、分类取数与重复键阻断验证通过")


def verify_intake(call, sql, origin):
    from sidebar import navigate

    def request(batch, expected=200, action="previewIntake", sid="manager"):
        return call("data/manage", dict(action=action, revision=0, batch=batch), sid, expected)

    a = dict(binding="stock", name="库存清单", drafts=["join_products_v"], revision=0)
    b = dict(binding="retail", name="门店清单", drafts=["branch_v"], revision=0)
    batch = dict(entries=[a, b])
    request(batch, 403, sid="member")
    request(dict(entries=[a, a]), 400)
    request(dict(entries=[dict(a, drafts=["private_v"])]), 403)
    request(dict(entries=[dict(a, tenant=2)]), 400)
    before = call("data", sid="manager")
    preview = request(batch)
    assert preview["proof"] and len(preview["results"]) == 2
    assert "password" not in json.dumps(preview)
    ready = dict(batch, proof=preview["proof"])
    request(dict(ready, proof="obsolete"), 409, "applyIntake")
    sql("REVOKE SELECT ON storefront.branch_v FROM reader;")
    assert not request(batch).get("proof")
    request(ready, 409, "applyIntake")
    sql("GRANT SELECT ON storefront.branch_v TO reader;")
    assert call("data", sid="manager")["sources"] == before["sources"]
    sql("CREATE OR REPLACE VIEW storefront.branch_v AS SELECT *, 1 AS extra FROM join_sample_v;")
    request(ready, 409, "applyIntake")
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        page = browser.new_page(viewport={"width":1440, "height":960})
        page.context.add_cookies([dict(name="STAFFOS_SID", value="manager", url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page, "数据连接")
        page.get_by_role("button", name="授权范围与批量接入").click()
        dlg = page.get_by_role("dialog", name="授权范围与批量接入")
        for entry in [a, b]:
            dlg.get_by_label("选择连接 "+entry["binding"]).check()
            dlg.get_by_label("连接名称").fill(entry["name"])
            dlg.get_by_label("创建草稿 "+entry["drafts"][0]).check()
        dlg.get_by_role("button", name="预检所选连接").click()
        expect(dlg.get_by_role("button", name="确认接入")).to_be_enabled(timeout=15000)
        dlg.locator("summary").filter(has_text="branch_v").click()
        expect(dlg).to_contain_text("extra")
        page.screenshot(path="target/intake.png",animations="disabled")
        dlg.get_by_role("button", name="确认接入").click()
        expect(page.get_by_role("status").filter(has_text="创建 2 个模型草稿")).to_be_visible(timeout=15000)
        browser.close()
    request(ready, 409, "applyIntake")
    after = call("data", sid="manager")
    assert len(after["datasets"]) == len(before["datasets"]) + 2
    assert len(after["sources"]) == len(before["sources"]) + 2
    stock = next(s for s in after["sources"] if s["body"]["binding"] == "stock")
    request(dict(entries=[dict(a, existing=stock["id"], revision=1)]), 409)
    print("多库表批量预检、授权撤销、结构漂移、页面接入、重复提交及草稿隔离通过")


def verify_preparation(call, sql, origin):
    from preparation_checks import verify_calculations, verify_projection, verify_formula_editor
    from sidebar import navigate
    def manage(action, expected=200, **args):
        return call("data/manage", dict(action=action, revision=0) | args, "manager", expected)
    src = {a["body"]["binding"]:a["id"] for a in call("data",sid="manager")["sources"]}
    physical = manage("inspect",id=src["stock"],view="raw_sales_v")
    steps = [dict(key="code",op="TRIM"),dict(key="code",op="UPPER"),dict(key="code",op="REQUIRE"),
             dict(key="pay",op="TO_NUMBER",inputType="text"),dict(key="stamp",op="TO_DATE",inputType="text")]
    fields = [dict(f,role="MEASURE",type="DECIMAL") if f["key"]=="pay" else
              dict(f,role="TIME",type="DATE") if f["key"]=="stamp" else f for f in physical]
    extra = dict(source=src["retail"],view="backfill_v",mapping=dict(code="business_key",pay="amount",stamp="d"))
    prep = dict(append=[extra], steps=steps, keys=["code"], orderBy="stamp")
    d = dict(name="销售补录去重",source=src["stock"],view="raw_sales_v",fields=fields,grain="一行一渠道内最新订单",preparation=prep)
    def check(plan, status):
        manage("previewPreparation",status,dataset=dict(d,preparation=plan))
    check(dict(prep,keys=["region"]),400)
    check(dict(prep,steps=steps+[dict(key="channel",op="TRIM")]),400)
    check(dict(prep,append=[dict(extra,mapping=dict(extra["mapping"],pay="tenant_id"))]),400)
    check(dict(prep,append=[dict(extra,source="missing")]),403)
    check(dict(prep,steps=steps+[dict(key="pay",op="TRIM")]),400)
    sql("INSERT INTO raw_sales VALUES(1,'华东','线上','X','bad','2026-01-01')")
    try:
        check(prep,422)
        manage("submit",422,dataset=d)
    finally:
        sql("DELETE FROM raw_sales WHERE code='X'")
    preview = manage("previewPreparation",dataset=d)
    counts = preview["counts"]
    assert (counts["input"],counts["appended"],counts["filtered"],counts["duplicates"],counts["output"]) == (7,2,1,2,4), counts
    assert counts["affected"] == [3,2,1,6,6], counts
    def condition(key, op, *values):
        return dict(key=key, op=op, values=values)
    def group(*conditions):
        return dict(mode="ALL",terms=conditions)
    fixed = dict(mode="ANY",groups=[group(condition("code","IN","A","B"),condition("pay","BETWEEN","10","20")),
                                    group(condition("stamp","GE","2026-02-03"),condition("code","STARTS","A"))])
    filtered = dict(d, name="渠道内结算条件", preparation=dict(prep,filter=fixed))
    report = manage("previewPreparation",dataset=filtered)
    assert report["counts"]["groupHits"]==[3,1] and report["counts"]["excluded"]==2
    assert report["counts"]["output"]==2 and report["counts"]["duplicates"]==2
    assert sum(float(r["pay"]) for r in report["preview"]["rows"])==42
    # 筛选必须先于去重，去掉 30 后订单 A 仍需留下 20。
    bound = dict(mode="ALL",groups=[group(condition("pay","LE","20"))])
    limited = manage("previewPreparation",dataset=dict(d,preparation=dict(prep,filter=bound)))
    assert sum(float(r["pay"]) for r in limited["preview"]["rows"])==41
    for wrong in [condition("pay","CONTAINS","1"), condition("pay","BETWEEN","20","1"), condition("code","EQ"),
                  condition("channel","EQ","线上"), condition("stamp","GE","2026-02-29"),condition("hidden","NOT_NULL")]:
        check(dict(prep,filter=dict(mode="ALL",groups=[group(wrong)])),400)
    check(dict(prep,filter=dict(mode="ANY", groups=[])),400)
    sub = manage("submit",dataset=filtered)
    filtered_ref = dict(id=sub["id"],version=1)
    call("data/publish",dict(action="approve",id=sub["id"],revision=1),"reviewer")
    assert call("data/profile",filtered_ref,"manager")["rows"]==2
    assert call("data/accelerate",dict(action="refresh",**filtered_ref),"manager")["rows"]==2
    assert all("E" not in r["pay"] for r in preview["preview"]["rows"])
    assert sum(float(r["pay"]) for r in preview["preview"]["rows"]) == 51
    saved = manage("submit", dataset=d)
    ident = saved["id"]
    ref = dict(id=ident,version=1)
    call("data/publish",dict(action="approve",id=ident,revision=1),"reviewer")
    assert call("data/profile",ref,"manager")["rows"]==4
    spec = dict(name="清洗后的销售额", aliases=[], meaning="补录后按业务键去重", unit="分", dataset=ident,version=1,op="SUM",field="pay")
    metric = call("metrics/edit", dict(action="submit",revision=0,spec=spec),"manager")
    call("metrics/review",dict(id=metric["id"],revision=1,approve=True,evidence="核对去重后销售额"),"reviewer")
    query=dict(metric=metric["id"]+"@1",groups=[],filters={})
    assert call("explore",query,"manager")["total"]["value"]==51
    assert call("data/accelerate",dict(action="refresh",**ref),"manager")["rows"]==4
    assert call("explore",query,"manager")["total"]["value"]==51
    call("data/accelerate",dict(action="savePolicy",revision=0,policy=dict(minutes=0,dateField="stamp",days=1,
         minRows=0,required=[]),**ref),"manager",400)
    calculated = verify_calculations(call, manage, d, src)
    grant = dict(subject="USER",member=104,enabled=True,regions=["华东"],channels=["线上"],
                 metrics=["NET","PAID","REFUND"],dimensions=["REGION","CHANNEL"],datasets=[],
                 modelFields={ident+"@1":["pay"],sub["id"]+"@1":["pay"],calculated[0]["id"]+"@1":[calculated[1]]})
    approve_policy(call, dict(revision=1,policy=grant))
    try:
        verify_projection(call, *calculated)
        rows=call("data/preview",ref,"member")["rows"]
        assert all(list(r)==["pay"] for r in rows) and len(rows)==3
        hidden = call("data/preview",filtered_ref,"member")["rows"]
        assert len(hidden)==2 and all(list(r)==["pay"] for r in hidden) and sum(float(r["pay"]) for r in hidden)==42
        assert "2026-02-03" not in json.dumps(call("data",sid="member"))
        assert call("explore",query,"member")["total"]["value"]==46
        assert "business_key" not in json.dumps(call("data",sid="member"))
    finally:
        approve_policy(call, dict(revision=2,policy=dict(grant,enabled=False)))
    with sync_playwright() as driver:
        browser=driver.chromium.launch()
        page=browser.new_page(viewport={"width":1450,"height":1000})
        page.context.add_cookies([dict(name="STAFFOS_SID",value="manager",url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page,"数据模型")
        row=page.get_by_role("row").filter(has_text="销售补录去重")
        row.get_by_role("button",name="编辑",exact=True).click()
        editor=page.get_by_role("dialog").locator(".prepare")
        expect(editor).to_contain_text("去首尾空白",timeout=12000)
        editor.get_by_role("button",name="预览处理结果").click()
        expect(editor.get_by_label("处理结果")).to_contain_text("输出 4 行",timeout=15000)
        editor.get_by_label("处理结果").scroll_into_view_if_needed()
        page.screenshot(path="target/preparation.png",animations="disabled")
        editor.get_by_label("清洗字段").select_option("pay")
        editor.get_by_label("清洗操作").select_option("ROUND")
        editor.get_by_role("button",name="添加步骤").click()
        expect(editor.get_by_label("处理结果")).to_have_count(0)
        editor.get_by_role("button",name="预览处理结果").click()
        expect(editor.get_by_label("处理结果")).to_contain_text("去重移除 2 行")
        editor.get_by_role("button",name="添加固定筛选").click()
        editor.get_by_label("筛选字段 1-1").select_option("pay")
        editor.get_by_label("筛选操作 1-1").select_option("BETWEEN")
        editor.get_by_label("筛选值 1-1-1").fill("10")
        editor.get_by_label("筛选值 1-1-2").fill("20")
        editor.get_by_role("button",name="添加筛选组").click()
        editor.get_by_label("筛选组之间").select_option("ANY")
        editor.get_by_label("筛选字段 2-1").select_option("stamp")
        editor.get_by_label("筛选操作 2-1").select_option("GE")
        editor.get_by_label("筛选值 2-1-1").fill("2026-02-03")
        editor.get_by_role("button",name="预览处理结果").click()
        expect(editor.get_by_label("处理结果")).to_contain_text("输出 2 行",timeout=15000)
        expect(editor.get_by_label("处理结果")).to_contain_text("固定筛选剔除 2 行")
        editor.get_by_label("处理结果").scroll_into_view_if_needed()
        page.screenshot(path="target/row-filter.png",animations="disabled")
        editor.get_by_role("button",name="清空固定筛选").click()
        expect(editor.get_by_label("处理结果")).to_have_count(0)
        print("固定筛选双组、日期和数值边界、追加去重顺序、隐藏筛选列、物化、清空及撤权通过")
        verify_formula_editor(page, editor)
        browser.close()
    manage("disableSource",id=src["retail"],revision=1)
    call("data/preview",ref,"manager",403)
    manage("enableSource",id=src["retail"],revision=2)
    print("追加、类型转换、同渠道最新去重、隐藏业务键投影、指标/快照及页面复验通过")
    verify_rollback(call, src, ident, d, origin)


def verify_rollback(call, sources, ident, original, origin):
    from sidebar import navigate
    def model(action, revision, status=200, sid="manager", **kwargs):
        route="data/publish" if action in ("approve","retire","reject") else "data/manage"
        return call(route,dict(action=action,revision=revision,id=ident,**kwargs),sid,status)
    # 第二版只保留主表并撤去空值过滤和去重，用于两版直读对账。
    bad = dict(original, name="销售补录待恢复", fields=[f for f in original["fields"] if f["key"]!="stamp"],
               preparation=dict(append=[],steps=[original["preparation"]["steps"][3]],keys=[]))
    model("submit", 2, dataset=bad)
    compare=model("compareVersions",3)
    assert compare["impact"]["metrics"]==1
    assert next(c for c in compare["columns"] if c["key"]=="pay")["metrics"]
    assert next(c for c in compare["columns"] if c["key"]=="stamp")["change"]=="移除"
    assert model("approve",3,sid="reviewer")["body"]["version"]==2
    model("trialVersions",3,409,version=1)
    model("compareVersions",4,403,sid="member",version=1)
    trial = model("trialVersions",4,version=1)
    assert (trial["before"]["rows"],trial["after"]["rows"]) == (5,4)
    assert [float(trial[x]["sums"]["pay"]) for x in ["before","after"]] == [56,51]
    request = dict(version=1,rollback=dict(reason="回退误删的补录与去重规则",isolate=True))
    model("requestRollback",4,400,**request,dataset=bad)
    model("requestRollback",4,400,version=1,rollback=dict(reason="",isolate=True))
    model("requestRollback",4,sid="reviewer",**request)
    model("approve",5,403,sid="reviewer")
    model("save",5,409,dataset=bad)
    model("retire",5,409,sid="reviewer",version=1)
    # 拒绝后清除回滚意图，保证不会悄悄留下覆盖当前版本的草稿。
    with sync_playwright() as driver:
        browser=driver.chromium.launch()
        page=browser.new_page(viewport={"width":1450,"height":1000})
        page.context.add_cookies([dict(name="STAFFOS_SID",value="manager",url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page,"数据模型")
        page.get_by_placeholder("搜索数据模型").fill("销售补录待恢复")
        versions=page.locator(".versions")
        versions.locator("summary").first.click()
        gate=versions.locator(".gate")
        gate.get_by_role("button",name="变更影响预演").click()
        gate.get_by_role("button",name="两版数据试算").click()
        expect(gate).to_contain_text("当前 5 行 → 候选 4 行",timeout=15000)
        gate.scroll_into_view_if_needed()
        page.screenshot(path="target/version-trial.png",animations="disabled")
        browser.close()
    # 由另一人重新申请，来源变化后旧复核不得生效。
    # 当前复核身份是唯一发布人，隔离网关另设第二名复核者，仅用于演练。
    rejected=model("reject",5,sid="secondreview")
    assert rejected["body"]["draft"]==rejected["body"]["published"]
    model("requestRollback",6,**request)
    for action,rev in [("disableSource",3),("enableSource",4)]:
        call("data/manage",dict(action=action,id=sources["retail"],revision=rev),"manager")
    model("approve",7,409,sid="reviewer")
    model("reject",7,sid="reviewer")
    grant = dict(subject="USER",member=104,enabled=True,regions=["华东"],channels=["线上"],
                 metrics=["NET","PAID","REFUND"],dimensions=["REGION","CHANNEL"],datasets=[],modelFields={ident+"@2":["pay"]})
    approve_policy(call, dict(revision=3,policy=grant))
    model("requestRollback",8,**request)
    approve_policy(call, dict(revision=4,policy=dict(grant,modelFields={ident+"@2":["code"]})))
    model("approve",9,409,sid="reviewer")
    model("reject",9,sid="reviewer")
    model("requestRollback",10,**request)
    recovered=model("approve",11,sid="reviewer")
    assert recovered["body"]["version"]==3 and recovered["body"]["published"]["name"]==original["name"]
    model("approve",11,409,sid="reviewer")
    audit=model("compareVersions",12,version=1)["history"][0]
    assert audit["request"]["isolate"] and audit["version"]==3 and audit["reviewer"]==105
    call("data/preview",dict(id=ident,version=2),"manager",403)
    assert len(call("data/preview",dict(id=ident,version=3),"manager")["rows"])==4
    approve_policy(call, dict(revision=5,policy=dict(grant,enabled=False)))
    print("变更影响、两版直读对账、回滚双人复核、来源及同量授权漂移、故障版隔离与审计通过")



def verify_direct_connection(call, password, sql, origin):
    def manage(action, expected=200, **values):
        command = dict(action=action, revision=0) | values
        return call("data/manage", command, "manager", expected)

    settings = dict(engine="POSTGRESQL", host="warehouse", port=5432, database="postgres",
                    schema="public", username="reader", tls=False, views=["join_sample_v"])
    direct = dict(settings=settings, password=password)
    assert call("data", sid="manager")["canDirectConnect"]
    manage("testDirect", 403, direct=dict(direct, settings=dict(settings, host="unregistered.invalid")))
    assert manage("testDirect", direct=dict(direct, settings=dict(settings, views=[])))["state"] == "CONNECTED"
    assert manage("testDirect", direct=dict(direct, password="wrong-fixture-password"))["state"] == "DATABASE_UNAVAILABLE"
    assert manage("testDirect", direct=direct)["state"] == "READY"
    source = manage("saveDirect", source=dict(name="表单直连验收"), direct=direct)
    detail = manage("connection", id=source["id"])
    assert detail["direct"] == settings and password not in json.dumps(detail)
    assert manage("testDirect", id=source["id"], direct=dict(settings=settings))["state"] == "READY"
    assert any(f["key"] == "product_id" for f in manage("inspect", id=source["id"], view="join_sample_v"))
    manage("inspect", 403, id=source["id"], view="join_products_v")
    updated = manage("saveDirect", id=source["id"], revision=1, source=dict(name="表单重开保存"), direct=dict(settings=settings))
    manage("deleteSource", id=updated["id"], revision=updated["revision"])
    from sidebar import navigate
    old, new = secrets.token_hex(18), secrets.token_hex(18)
    sql(f"CREATE ROLE secondary_reader LOGIN PASSWORD '{old}'; GRANT SELECT ON join_sample_v TO secondary_reader;")
    link = manage("saveDirect", source=dict(name="配置轮换验收"), direct=dict(settings=dict(settings,username="secondary_reader"),password=old))
    opts = dict(id=link["id"],revision=1)
    manage("watch", **opts, version=0, minutes=60)
    manage("diagnose", **opts)
    manage("rotateCredential", 503, **opts, direct=dict(password=new))
    manage("rotateCredential", 400, **opts, direct=direct)
    assert len(manage("connection", **opts)["credentials"]) == 1
    assert manage("inspect", id=link["id"], view="join_sample_v")
    sql(f"ALTER ROLE secondary_reader PASSWORD '{new}';")
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        page = browser.new_page(viewport={"width":1440,"height":940})
        page.context.add_cookies([dict(name="STAFFOS_SID",value="manager",url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page, "数据连接")
        page.get_by_role("button", name="配置轮换验收",exact=True).click()
        dialog = page.get_by_role("dialog")
        dialog.locator(".rotate summary").click()
        dialog.get_by_label("新口令",exact=True).fill(new)
        dialog.get_by_role("button",name="验证新口令").click()
        expect(dialog.get_by_role("button",name="确认轮换")).to_be_enabled(timeout=15000)
        dialog.get_by_role("button",name="确认轮换").click()
        expect(page.get_by_role("status").filter(has_text="已轮换凭据")).to_be_visible(timeout=15000)
        browser.close()
    manage("rotateCredential", 409, **opts, direct=dict(password=new))
    detail = manage("connection", id=link["id"])
    assert detail["monitor"]["watch"]["body"]["minutes"] == 60 and detail["credentials"][0]["body"]["operation"] == "ROTATE"
    assert all(k not in json.dumps(detail) for k in [old,new,"encrypted"])
    assert manage("testDirect", id=link["id"],direct=dict(settings=dict(settings,username="secondary_reader")))["state"] == "READY"
    manage("deleteSource", id=link["id"],revision=2)
    print("页面实测密码轮换、异常不写入、审计脱敏、旧修订拒绝和巡检保留通过")
    print("页面配置数据库、目标限制、连接测试、密码保密和复用通过")


def verify_metric_tree(call):
    from datetime import date, timedelta

    end = date.fromisoformat(call("metrics", sid="manager")["end"])
    q = dict(metric="NET@2", groups=["region", "channel"], filters={}, time="posted_day",
             start=str(end-timedelta(days=7)), end=str(end), compare="PREVIOUS")
    batch = call("studies/run", q, "manager")["result"]["batch"]

    def tree(metric, **options):
        return call("studies/tree", dict(query=dict(q, metric=metric, **options), batch=batch), "manager")["root"]

    def reconcile(node):
        if node["children"]:
            total = sum(c["effect"] for c in node["children"])
            assert abs(total + node["residual"] - node["effect"]) < 1e-5, node
            for child in node["children"]:
                reconcile(child)

    call("studies/tree", dict(query=q, batch="expired"), "manager", 409)
    call("studies/tree", dict(query=dict(q, compare="NONE"), batch=batch), "manager", 400)
    call("studies/tree", dict(query=dict(q, filters={"region":"华南"}), batch=batch), "manager", 403)
    call("studies/tree", dict(query=q, batch=batch, children=[]), "manager", 400)
    for key in ("NET@2", "PAY_AVG@1", "RETURN_RATE@1", "RETURN_AVG@1"):
        reconcile(tree(key))
    assert tree("PAY_MAX@1")["note"].startswith("非可加")
    assert tree("RETURN_AVG@1")["children"][0]["share"] is None
    assert tree("NET@2", filters={"region":"华东"})["effect"] == -25000000

    def publish(name, op, left, right):
        spec = dict(name=name, aliases=[], meaning="按封账期复核", unit="分", dataset="sales",
                    version=1, op=op, left=left, right=right)
        draft = call("metrics/edit", dict(action="submit", revision=0, spec=spec), "manager")
        review = dict(id=draft["id"], revision=1, approve=True, evidence="与账本对账")
        call("metrics/review", review, "manager", 403)
        call("metrics/review", review, "reviewer")
        return draft["id"] + "@1"

    product = publish("量价实收", "MULTIPLY", "PAY_AVG@1", "PAY_COUNT@1")
    key = publish("量价净额", "SUBTRACT", product, "REFUND@1")
    root = tree(key)
    reconcile(root)
    paid, refund = root["children"]
    price, quantity = paid["children"]
    assert root["effect"] == -20000000 and paid["effect"] == -15000000 and refund["effect"] == -5000000
    assert price["effect"] == 13125000 and quantity["effect"] == -28125000
    assert len(price["children"][0]["children"][0]["children"][0]["labels"]) == 2
    print("自定义量价净额、重复依赖、公式与两层业务维度逐级对平，越权和旧批次拒绝通过")
    code = product.split("@")[0]
    spec = dict(name="量价实收", aliases=[], meaning="试算扣退款口径", unit="分", dataset="sales",
                version=1, op="SUBTRACT", left="PAID@1", right="REFUND@1")
    saved = call("metrics/edit", dict(action="submit", id=code, revision=2, spec=spec), "manager")
    trial = dict(id=code, revision=saved["revision"], group="region", filters={}, time=q["time"], start=q["start"], end=q["end"])
    before = call("metrics", sid="manager")
    compared = call("metrics/trial", trial, "reviewer")
    assert compared["draft"]["total"]["value"] == 80000000
    assert compared["published"]["total"]["value"] == 90000000
    assert compared["draft"]["batch"] == compared["published"]["batch"] == batch
    assert len(compared["draft"]["rows"]) == 2
    assert call("metrics/trial", dict(trial, filters={"region":"华东"}), "manager")["draft"]["total"]["value"] == 35000000
    call("metrics/trial", dict(trial, revision=2), "manager", 409)
    call("metrics/trial", dict(trial, filters={"region":"华南"}), "manager", 403)
    call("metrics/trial", dict(trial, sql="invalid"), "manager", 400)
    call("metrics/trial", trial, "member", 403)
    call("explore", dict(q, metric=code+"@0"), "manager", 403)
    assert before == call("metrics", sid="manager")
    assert tree(product)["value"] == 90000000
    print("同批次试算、新旧口径差额、范围校验和草稿隔离通过")


def verify_ledger_window(call, rollup):
    from datetime import date, timedelta

    def stats():
        return call("operations", sid="manager")["cache"]

    end = date.fromisoformat(call("metrics", sid="manager")["end"])
    query = dict(metric="NET@2", groups=["region", "channel"], filters={"channel": "线上", "region": "华东"},
                 time="posted_day", start=str(end - timedelta(days=7)), end=str(end), compare="PREVIOUS")
    before = stats()
    metrics = ["PAID@1", "REFUND@1", "PAY_COUNT@1", "RETURN_COUNT@1", "NET@2", "PAY_AVG@1",
               "RETURN_AVG@1", "PAY_MAX@1", "PAY_MIN@1", "RETURN_RATE@1"]
    for i, metric in enumerate(metrics):
        groups = [["region"], ["posted_day"], ["kind"], [], ["region", "channel"]][i % 5]
        item = dict(query, metric=metric, groups=groups)
        result = call("explore", item, "manager")
        proof = call("explore/verify", item, "manager")
        assert proof["result"] == result, (metric, groups)
    after = stats()
    assert after["scans"] - before["scans"] == (0 if rollup else 1), (before, after)
    assert after["reused"] - before["reused"] == (0 if rollup else 9)
    call("explore", query, "reviewer")
    assert stats()["scans"] - after["scans"] == (0 if rollup else 1)
    check = stats()
    narrow = dict(query, start=str(end - timedelta(days=3)))
    single = call("explore", narrow, "manager")
    assert single == call("explore/verify", narrow, "manager")["result"]
    assert stats()["scans"] == check["scans"] and stats()["reused"] == check["reused"]
    call("explore", dict(query, filters={"region":"华南"}), "manager", 403)
    assert stats()["scans"] == check["scans"]
    print("封账本期和上期十项指标、日期及退款分组、独立账号、短窗口回退和越界请求验证通过")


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
    proof = call("explore/verify", q, "manager")
    assert proof["result"]["total"] == result["result"]["total"]
    assert {n["key"] for n in proof["lineage"]} == {"NET@2","PAID@1","REFUND@1"}
    call("explore/verify", dict(q, filters={"region":"华南"}), "manager", 403)
    call("explore/verify", dict(q, sql="invalid"), "manager", 400)
    call("explore/verify", q, "analyst", 403)
    assert result["reconciled"] == -20000000
    assert sum(f["effect"] for f in result["factors"]) == -20000000
    assert [d["contribution"] for d in result["drivers"]] == [125, -25]
    context = dict(query=q,first="region",batch=result["result"]["batch"])
    call("studies/attribute", dict(context,batch="old"), "manager",409)
    call("studies/attribute", dict(context,first="tenant_id"), "manager",400)
    call("studies/attribute", dict(context,query=dict(q,filters={"region":"华南"})), "manager",403)
    for metric,change in [("NET@2",-20000000),("PAID@1",-15000000),("REFUND@1",5000000),
                          ("PAY_AVG@1",3750000),("RETURN_AVG@1",0),("RETURN_RATE@1",6.349206)]:
        for first in ("region","channel"):
            detail = call("studies/attribute", dict(context,query=dict(q,metric=metric),first=first), "manager")
            assert detail["reconciled"] == change, detail
            assert abs(sum(b["change"] for b in detail["branches"]) + detail["rounding"] - change)<1e-6
            assert abs(sum(e["amount"] for e in detail["effects"]) + detail["rounding"] - change)<1e-6
            if change == 0:
                assert all(b["contribution"] is None for b in detail["branches"])
            if metric=="NET@2" and first=="region":
                assert sum(b["change"] for b in detail["branches"] if b["labels"][0]=="华东")==-25000000
                assert all(b["frozen"]==80000000-b["change"] for b in detail["branches"])
    print("六种业务口径、双向归因树、批次过期、零差额和替换模拟验证通过")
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

    calls = call("operations", sid="manager")["totals"]["calls"]
    for text in ("只看南方试点二区","华东一部","上周华东和华南净额","上周加盟门店净额","只看西 北"):
        ask(text, status=403)
    for text in ("上周华东与华北净销售额","排除线下","全部区域只看华东"):
        assert ask(text)["clarify"]
    assert call("operations", sid="manager")["totals"]["calls"] == calls
    assert not call("dialog", sid="manager")["recent"]
    assert "不一致" in ask("华东净额")["clarify"]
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
    entry=dict(kind="KNOWLEDGE",title="收退款口径",source="财务规则",metric="NET@2",
               turnId=parent,revision=2,article=dict(terms=["结算贡献额"],explanation="收款扣除入账退款",example="上周结算贡献额按区域拆分"))
    call("guides/submit",entry,"reviewer",403)
    call("guides/submit",dict(entry,metric="PAID@1"),"manager",409)
    lesson=call("guides/submit",entry,"manager")
    assert not ask("上周结算贡献额按区域拆分")["citation"]
    approval=dict(id=lesson["id"],revision=1,status="PUBLISHED")
    call("guides/review",approval,"manager",403)
    call("guides/review",approval,"reviewer")
    used=ask("上周结算贡献额按区域拆分")
    assert used["citation"]["metric"]=="NET@2" and used["citation"]["source"]=="财务规则"
    assert used["result"]["total"]["value"]==80000000
    taken=dict(name="测试知识重名",aliases=["结算贡献额"],meaning="禁止覆盖知识词条",unit="分",
               dataset="sales",version=1,op="SUM",field="amount_cents")
    call("metrics/edit",dict(action="save",revision=0,spec=taken),"manager",409)
    dup=call("guides/submit",entry,"manager")
    call("guides/review",dict(approval,id=dup["id"]),"reviewer",409)
    call("guides/review",dict(approval,revision=2,status="DISABLED"),"reviewer")
    assert not ask("上周结算贡献额按区域拆分")["citation"]
    print("从用户反馈学习、双人复核、名称冲突、问数知识依据与撤回通过")
    prior = ask("华东本期")["turn"]["id"]
    history = call("dialog", sid="manager")["recent"]
    assert "不一致" in ask("只看线下",prior)["clarify"]
    ask("华南",prior,status=403)
    assert call("dialog",sid="manager")["recent"] == history
    assert ask("只看线上",prior)["result"]["total"]["value"] == 25000000
    assert ask("全部区域",prior)["result"]["total"]["value"] == 80000000
    print("范围外拒绝和多选澄清不调用模型，不记历史。丢失华东筛选要求澄清，明确全部区域恢复合计")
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
    box = dict(x=3,y=4,width=14,height=24,accent="JADE",note="重点观察",locked=False)
    designed = dict(tile,box=box)
    for tiles in ([designed,designed],[tile,designed],[dict(tile,box=dict(box,x=16))],[dict(tile,box=dict(box,note="a"*141))]):
        call("boards/save", dict(revision=0, board=dict(title="无效布局",tiles=tiles)), "manager", 400)
    board = dict(title="华东分析",tiles=[designed])
    assert call("boards/preview",board,"manager")[0]["total"]["value"] == 35000000
    assert len(call("boards",sid="manager")["boards"]) == 2
    work = call("boards/save", dict(revision=0,board=board), "manager")
    assert work["body"]["tiles"][0]["box"] == box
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


def verify_request_ui(origin, ticket_id):
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        requester = browser.new_page()
        requester.context.add_cookies([dict(name="STAFFOS_SID", value="candidate", url=origin)])
        requester.goto(origin + "/apps/analytics/")
        expect(requester.get_by_label("申请用途")).to_be_visible()
        expect(requester.locator(".hub")).to_contain_text("周会复核")
        expect(requester.locator("body")).not_to_contain_text("华北")
        expect(requester.locator(".score")).to_have_count(0)
        reviewer = browser.new_page()
        reviewer.context.add_cookies([dict(name="STAFFOS_SID", value="manager", url=origin)])
        reviewer.goto(origin + "/apps/analytics/#review=" + ticket_id)
        expect(reviewer.get_by_role("button", name="预览授权变更")).to_be_visible()
        expect(reviewer.get_by_label("StaffOS 编号")).to_have_value("106")
        expect(reviewer.get_by_label("StaffOS 编号")).to_be_disabled()
        browser.close()


def verify_tasks(call, sql, origin):
    from datetime import date, timedelta

    def execute(query, **kw):
        return dict(id=secrets.token_hex(18), query=query, chart="BAR", **kw)

    assert not call("catalog", sid="nodata")["dialog"]
    call("dialog", sid="nodata", expected=403)
    call("tasks", sid="viewer", expected=403)
    call("requests", sid="viewer", expected=403)
    call("catalog", sid="candidate", expected=403)
    assert call("requests", sid="candidate") == dict(items=[], submit=True)
    for action in ("cancel", "reject", "approve"):
        ticket = call("requests", dict(purpose="周会复核", revision=0), "candidate")
        item = dict(id=ticket["id"], revision=1)
        assert call("requests", dict(purpose="周会复核", revision=0), "candidate") == ticket
        assert call("requests/inbox", sid="manager")[0]["owner"] == 106
        call("requests/inbox", sid="candidate", expected=403)
        call("requests", item, "reviewer", 403)
        call("requests", dict(item, tenantId=2), "candidate", 400)
        call("metrics", sid="candidate", expected=403)
        if action == "cancel":
            assert call("requests", item, "candidate")["body"]["state"] == "CANCELLED"
        elif action == "reject":
            assert call("requests/reject", item, "reviewer")["body"]["state"] == "REJECTED"
        else:
            policy = dict(
                subject="USER",
                member=106,
                enabled=True,
                regions=["华东"],
                channels=["线上", "线下"],
                metrics=["NET", "PAID", "REFUND"],
                dimensions=["REGION", "CHANNEL"],
                datasets=["sales@1"],
            )
            verify_request_ui(origin, item["id"])
            grant = dict(revision=0, requestId=item["id"], requestRevision=1)
            call("data/access", dict(grant, policy=dict(policy, member=104)), "manager", 403)
            approve_policy(call, dict(grant, policy=policy))
            call("data/access", dict(grant, policy=policy), "manager", 409)
            assert call("requests", sid="candidate")["items"][0]["body"]["state"] == "APPROVED"
    assert not call("requests/inbox", sid="manager")
    info = call("catalog", sid="candidate")
    assert info["regions"] == ["华东"] and info["dialog"]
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
    data = execute(q)
    out = call("tasks/run", data, "manager")
    assert out["node"]["state"] == "READY"
    total = out["analysis"]["result"]["total"]
    assert (total["value"], total["prior"]) == (80000000, 100000000)
    assert not call("tasks/run", data, "manager").get("analysis")
    call("tasks/run", dict(data, query=dict(q, groups=[])), "manager", 409)
    call("tasks/run", dict(data, sql="invalid"), "manager", 400)
    follow = execute(dict(q, filters={"region": "华东"}), parent=data["id"])
    call("tasks/run", follow, "reviewer", 403)
    assert call("tasks/run", follow, "manager")["analysis"]["result"]["total"]["value"] == 35000000
    assert call("tasks/run", execute(q, batch="stale"), "manager")["node"]["state"] == "CHANGED"
    assert call("tasks/run", execute(q, clarify=True), "manager")["node"]["state"] == "CLARIFY"
    call("tasks/run", execute(dict(q, filters={"region": "华北"})), "candidate", 403)
    assert call("tasks/run", execute(q), "candidate")["analysis"]["result"]["total"]["value"] == 35000000
    assert "80000000" not in json.dumps(call("tasks", sid="manager"))
    assert call("tasks/feedback", dict(id=data["id"], category="口径"), "manager")
    call("tasks/feedback", dict(id=data["id"], category="正确"), "reviewer", 403)
    assert any(n.get("rating") == "口径" for n in call("tasks", sid="manager"))
    assert call("calendar", sid="manager") == dict(available=True, enabled=False)
    call("calendar/call", q, "manager", 403)
    call("calendar/enable", dict(enabled=True), "manager")
    assert call("calendar/call", q, "manager")["source"] == "活动登记表"
    call("calendar/call", dict(q, start="2000-01-01", end="2000-01-08"), "manager", 502)
    call("calendar/call", q, "reviewer", 403)
    call("calendar/enable", dict(enabled=False), "manager")
    call("calendar/call", q, "manager", 403)
    book = call(
        "studies/save",
        dict(
            revision=0,
            remove=False,
            title="可复用流程",
            steps=[dict(query=q, chart="BAR"), dict(query=follow["query"], chart="TABLE", parent=0)],
        ),
        "manager",
    )
    for kind in ("KNOWLEDGE", "SKILL", "RECOMMEND"):
        guide = call(
            "guides/submit",
            dict(
                kind=kind,
                title="净销售额复核",
                source="财务口径",
                metric="NET@2",
                study=book["id"],
                revision=1,
            ),
            "manager",
        )
        assert not any(g["id"] == guide["id"] for g in call("guides", sid="candidate")["items"])
        audit = dict(id=guide["id"], revision=1, status="PUBLISHED")
        assert guide["id"] not in call("guides", sid="manager")["reviewable"]
        assert guide["id"] in call("guides", sid="reviewer")["reviewable"]
        call("guides/review", audit, "manager", 403)
        call("guides/review", audit, "reviewer")
        assert any(g["id"] == guide["id"] for g in call("guides", sid="candidate")["items"])
        start = dict(id=guide["id"], revision=2)
        if kind == "SKILL":
            result = call("guides/run", start, "candidate")
            assert [r["result"]["total"]["value"] for r in result] == [35000000, 35000000]
        call("guides/review", dict(start, status="DISABLED"), "reviewer")
        call("guides/run", start, "candidate", 403)
    print("反馈、业务知识、部门推荐、技能复核、只读 MCP 调用、故障与停用通过")
    assert not call("tasks", sid="reviewer")
    sql("UPDATE batches SET complete=FALSE;")
    pending = call("tasks/run", execute(q), "manager")["node"]
    assert pending["state"] == "WAITING"
    assert call("tasks", sid="manager")[0]["state"] == "WAITING"
    sql("UPDATE batches SET complete=TRUE;")
    assert call("tasks", sid="manager")[0]["state"] == "AVAILABLE"
    assert call("tasks/run", execute(q, parent=pending["id"]), "manager")["node"]["state"] == "READY"
    ask = dict(dataset="sales", version=1, question="上周净销售额按区域拆分")
    call("dialog/ask", dict(ask, question="用完月度额度"), "candidate")
    assert call("usage", sid="candidate")["spent"] == 1000000
    call("dialog/ask", ask, "candidate", 429)
    assert call("explore", q, "candidate")["total"]["value"] == 35000000
    request_id = secrets.token_hex(18)
    reply = call("dialog/ask", ask, "manager", submission=request_id)
    assert reply["result"]["total"] == total
    used = call("usage", sid="manager")
    call("dialog/ask", ask, "manager", 409, submission=request_id)
    assert used == call("usage", sid="manager") and used["pending"] > 0
    assert call("explore", q, "manager")["total"] == total
    overview = call("boards", sid="manager")["boards"][0]["body"]
    work = call("boards/save", dict(revision=0, board=overview), "manager")
    project = call(
        "spaces/change",
        dict(action="save", name="分区复核", members=[106], reviewers=[105], revision=0),
        "manager",
    )
    share = dict(id=project["id"], board=work["id"])
    call("spaces/change", dict(share, action="submit", revision=1, version=1), "manager")
    call("spaces/review", dict(share, revision=2, approve=True, note="通过"), "reviewer")
    render = dict(id=work["id"], revision=1, filters={})
    assert call("boards/render", render, "manager")[0]["total"] == total
    assert call("boards/render", render, "candidate")[0]["total"]["value"] == 35000000
    template = dict(
        title="华东线上周报",
        metric="NET@2",
        group="region",
        time="posted_day",
        cycle="WEEK",
        threshold=20,
        filters={"region": "华东", "channel": "线上"},
    )
    call("reports/run", dict(template=template, plan=q, batch="stale"), "candidate", 409)
    subscription = dict(
        submission=secrets.token_hex(18),
        revision=0,
        subscription=dict(template=template, enabled=True, hour=0),
    )
    sub = call("reports/subscribe", subscription, "candidate")
    assert call("reports/subscribe", subscription, "candidate") == sub
    assert len(call("reports", sid="candidate")["subscriptions"]) == 1
    assert call("reports/run", dict(template=template), "candidate")["result"]["total"]["value"] == 25000000
    approve_policy(call, dict(revision=1, policy=dict(policy, enabled=False)))
    call("boards/render", render, "candidate", 403)
    call("reports/export", dict(input=dict(template=template), format="xlsx"), "candidate", 403)
    call("tasks", sid="candidate", expected=403)
    print("任务三入口对账、分支隔离、缺批次恢复、用量、申请审批、跨范围分享与撤权通过")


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


def start_warehouse(compose, env_file):
    # 并行验收可能抽到同一测试网段。仅重试 Docker 明确返回的地址冲突，其余故障直接上报。
    attempted = set()
    for attempt in range(6):
        try:
            run = compose("up", "-d", "--wait", "warehouse", stderr=subprocess.PIPE)
            sys.stderr.write(run.stderr.decode("utf8", errors="replace"))
            return
        except subprocess.CalledProcessError as error:
            message = (error.stderr or b"").decode("utf8", errors="replace")
            sys.stderr.write(message)
            if attempt == 5 or "pool overlaps" not in message.lower():
                raise
            settings = env_file.read_text(encoding="utf8").splitlines()
            current = next(s for s in settings if s.startswith("FIXTURE_NET="))
            attempted.add(int(current.partition("=")[2]))
            new_subnet = secrets.choice(sorted(set(range(256)) - attempted))
            settings[settings.index(current)] = f"FIXTURE_NET={new_subnet}"
            env_file.write_text("\n".join(settings)+"\n", encoding="utf8")


def integration(directory, benchmark=None, rollup=False, offline=False):
    root = Path(directory).relative_to(Path.cwd()).as_posix()
    Path(directory, "files").mkdir()
    docker = ["docker"] if shutil.which("docker") else ["wsl", "-d", "Ubuntu-24.04", "--", "docker"]
    # 避开宿主机与 WSL 的临时出站端口，并在两侧确认本地端口可绑定。
    for _ in range(24):
        port = 22000 + secrets.randbelow(8000)
        with socket.socket() as sock:
            try:
                sock.bind(("127.0.0.1", port))
            except OSError:
                continue
        # 镜像网络的两个系统共用端口，Windows 探测套接字必须先释放。
        if docker[0]=="wsl" and subprocess.run(docker[:-1]+["python3","-c",
                f"import socket; socket.socket().bind(('127.0.0.1',{port}))"],capture_output=True).returncode:
            continue
        break
    else:
        raise RuntimeError("隔离测试找不到可用的本地端口")
    origin = f"http://127.0.0.1:{port}"
    password = secrets.token_hex(16)
    metadata_password = secrets.token_hex(16)
    Path(directory, "direct-key").write_text(secrets.token_hex(32) + "\n", encoding="ascii")
    Path(directory, "meta.env").write_text(
        f"POSTGRES_PASSWORD={secrets.token_hex(20)}\nMETADATA_PASSWORD={metadata_password}\n", encoding="utf8"
    )
    policy = json.loads(Path("deploy/policy.example.json").read_text(encoding="utf8"))
    policy.extend(dict(policy[0], userId=uid, deniedRegions=[]) for uid in [103, 105, 107])
    Path(directory, "connections.json").write_text(
        json.dumps(
            [
                dict(
                    tenant=1,
                    key="orders",
                    engine="POSTGRESQL",
                    schema="public",
                    views=["orders_v", "model_fixture_v", "join_sample_v", "join_products_v", "many_orders_v"],
                    url="jdbc:postgresql://warehouse:5432/postgres",
                    username="reader",
                    password=password,
                ),
                *[dict(tenant=1,key=k,engine="POSTGRESQL",schema=s,views=[v,"raw_sales_v" if k=="stock" else "backfill_v"],url="jdbc:postgresql://warehouse:5432/postgres",username="reader",password=password)
                  for k,s,v in [("stock","public","join_products_v"),("retail","storefront","branch_v")]],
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
DATAAGENT_SERVICE_INTERVAL_MS=2000
DATAAGENT_ASK_REGIONS=南方试点二区,华东一部
DATAAGENT_ASK_CHANNELS=加盟门店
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
DATAAGENT_CALENDAR_ENDPOINT=http://fixture:8080/calendar
DATAAGENT_CALENDAR_TENANT=1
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
DATAAGENT_FILES_DIRECTORY=./{root}/files
DATAAGENT_DIRECT_KEY_PATH=./{root}/direct-key
DATAAGENT_DIRECT_TARGETS=POSTGRESQL@warehouse:5432/postgres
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
            "deploy/file-sources.yaml",
            "-f",
            "deploy/direct-connections.yaml",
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
        schedule=call("data/accelerate",dict(action="serviceList",version=0),"manager")
        parent=next(s for s in schedule if s["plan"]["phase"]=="READY")
        assert parent["plan"]["next"] and parent["plan"]["success"]
        print("重启后服务任务审批和下次执行时间保留")
        from sidebar import navigate
        with sync_playwright() as driver:
            browser = driver.chromium.launch()
            page = browser.new_page(viewport={"width":1440,"height":980})
            page.context.add_cookies([dict(name="STAFFOS_SID",value="manager",url=origin)])
            page.goto(origin+"/apps/analytics/")
            navigate(page,"数据模型")
            desk=page.locator(".service-desk")
            desk.get_by_role("button",name="后台调度",exact=True).click()
            row=desk.locator("article").filter(has_text="跨源商品分类").filter(has_text="已启用")
            expect(row).to_have_count(1, timeout=15000)
            row.get_by_role("button",name="执行与审批记录").click()
            expect(row.locator(".events")).to_contain_text("等待重试")
            expect(row.locator(".events")).to_contain_text("已启用")
            page.screenshot(path="target/scheduler.png",animations="disabled")
            desk.get_by_role("button",name="新建服务任务").click()
            expect(desk.get_by_label("依赖任务")).to_contain_text("跨源商品分类")
            desk.get_by_role("button",name="收起后台调度",exact=True).click()
            page.get_by_placeholder("搜索数据模型").fill("大批订单")
            scanner=page.locator(".scan-plan")
            scanner.locator("summary").first.click()
            scanner.get_by_label("日期字段").select_option("sold_on")
            scanner.get_by_label("开始日期").fill("2026-09-02")
            scanner.get_by_label("截止日期").fill("2026-09-03")
            scanner.get_by_role("button",name="实测执行计划").click()
            expect(scanner.locator(".measured")).to_contain_text(f"{ORDER_ROWS//2:,} 行",timeout=35000)
            expect(scanner.locator(".measured")).to_contain_text("主表")
            scanner.scroll_into_view_if_needed()
            page.screenshot(path="target/execution-plan.png",animations="disabled")
            scanner.get_by_label("对比范围").select_option("PREVIOUS")
            expect(scanner.locator(".measured")).to_have_count(0)
            print("模型实测计划展示主表与两张维表的读入量，变更条件后清除旧结果")
            browser.close()
        print("服务任务列表、审批记录、重试历史与可选依赖界面通过")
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
        start_warehouse(compose, Path(directory, "test.env"))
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
        CREATE VIEW model_fixture_v AS SELECT * FROM (VALUES (1,'华东','线上',10000), (1,'华东','线下',20000),
            (1,'华北','线上',3000), (2,'华东','线上',99999)) AS rows(tenant_id,region,channel,cents);
        CREATE VIEW join_sample_v AS SELECT * FROM (VALUES (1,'华东','线上',10000,10), (1,'华东','线下',20000,20),
            (1,'华北','线上',3000,99), (2,'华东','线上',99999,10)) AS rows(tenant_id,region,channel,cents,product_id);
        CREATE SCHEMA storefront;
        CREATE VIEW storefront.branch_v AS SELECT * FROM join_sample_v;
        CREATE TABLE raw_sales(tenant_id bigint,region text,channel text,code text,pay text,stamp text);
        INSERT INTO raw_sales VALUES(1,'华东','线上',' a ','10','2026-02-01'),(1,'华东','线上','A','20','2026-02-02'),
             (1,'华东','线下','A','5','2026-02-01'),(1,'华东','线上','  ','9','2026-02-01'),
             (1,'华东','线上','B','12','2026-02-01'),(2,'华东','线上','B','300','2026-02-01');
        CREATE VIEW raw_sales_v AS SELECT * FROM raw_sales;
        CREATE VIEW storefront.backfill_v AS SELECT * FROM (VALUES (1,'华东','线上','A','30','2026-02-03'),
             (1,'华东','线上',' c','4','2026-02-01'),(2,'华东','线上','C','900','2026-02-02'))
             AS data(tenant_id,region,channel,business_key,amount,d);
        GRANT SELECT ON raw_sales_v,storefront.backfill_v TO reader;
        GRANT USAGE ON SCHEMA storefront TO reader;
        GRANT SELECT ON storefront.branch_v TO reader;
        CREATE TABLE join_products(tenant_id bigint,region text,channel text,product_id int,category text);
        INSERT INTO join_products VALUES (1,'华东','线上',10,'设备'),(1,'华东','线下',20,'配件'),
            (2,'华东','线上',10,'其他租户'),(2,'华北','线上',99,'跨租户误匹配');
        CREATE VIEW join_products_v AS SELECT * FROM join_products;
        CREATE VIEW many_orders_v AS SELECT 1::bigint tenant_id, '华东'::text region,'线上'::text channel,
          n::integer cents,(10+10*(n%2))::integer product_id, DATE '2026-09-01' + (n%2)::integer AS sold_on FROM generate_series(1,{ORDER_ROWS}) n;
        GRANT SELECT ON sales_batch_v,sales_event_v,orders_v,model_fixture_v,join_sample_v,join_products_v,many_orders_v TO reader;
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
        from version_checks import verify_versions
        if "--policy-review" in sys.argv:
            from access_checks import check_review
            return check_review(call, origin, sql, "--api-only" not in sys.argv)
        if "--dialog-scope" in sys.argv:
            return verify_dialog(call)
        if "--metric-filters" in sys.argv:
            from filter_checks import check_conditions
            return check_conditions(call, origin, sql)
        if "--ledger-capacity" in sys.argv:
            from ledger_checks import verify_ledger_capacity
            return verify_ledger_capacity(call, origin, sql)
        if "--metric-versions" in sys.argv:
            return verify_versions(call, origin)
        if "--recovery" in sys.argv:
            from recovery_check import run_check
            return run_check(call, args)
        verify_ledger_window(call, rollup)
        verify_dialog(call)
        verify_studies(call)
        verify_boards(call)
        verify_reports(call)
        verify_operations(call)
        verify_tasks(call, sql, origin)
        verify_metrics(call)
        req = dict(dataset="sales",version=1,fields=["amount_cents"])
        call("metrics/suggest", req, "analyst", 403)
        call("metrics/suggest", dict(req,fields=["tenant_id"]), "manager", 400)
        call("metrics/suggest", dict(req,fields=["region"]), "manager", 502)
        before = call("metrics", sid="manager")
        items = call("metrics/suggest", req, "manager")
        assert items[0]["spec"]["field"] == "amount_cents" and items[0]["spec"]["op"] == "SUM"
        assert before == call("metrics", sid="manager")
        print("智能语义生成、越权、错误聚合和无副作用验证通过")
        verify_center(call, slow_test, sql)
        verify_join_models(call, sql)
        verify_direct_connection(call, password, sql, origin)
        verify_intake(call, sql, origin)
        verify_preparation(call, sql, origin)
        verify_file_connection(call, sql, origin)
        verify_metric_tree(call)
        from metric_checks import verify_metric_rules
        verify_metric_rules(call, origin)
        verify_versions(call, origin)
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
