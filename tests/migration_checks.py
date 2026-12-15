"""独立环境验证换表试算、审批与旧版本保留。"""

from playwright.sync_api import expect, sync_playwright
from sidebar import navigate


def verify_migrations(call, form, sql, origin):
    def manage(action, expected=200, sid="manager", **kwargs):
        return call("data/manage", dict(action=action, revision=0) | kwargs, sid, expected)

    def upload(title, content):
        return call("data/import", form(content=content, title=title), "manager")["id"]

    def approve(ident, revision):
        return call("data/publish", dict(id=ident, revision=revision, action="approve"), "reviewer")

    old = upload("原销售明细", "商户,销售额,入账日\n甲,100,2026-02-01\n乙,200,2026-02-01\n甲,30,2026-02-03")
    new = upload("变更销售明细", "入账日,商户,备注,销售额,手续费\n2026-02-02,甲,补款,140,3\n2026-02-03,乙,正常,160,8")
    wrong = upload("销售列异常", "商户,销售额,入账日\n甲,未录入,2026-02-01")
    cols = manage("inspect", id=old, view="imported")
    calc = dict(key="calc_010203040506", name="扣减后金额", op="SUBTRACT", left="col_2", constant="10")
    base = [dict(f, name="商家名称") if f["key"]=="col_1" else f for f in cols]
    data = dict(name="账期替换演练", source=old, view="imported", grain="每商家最新明细",
                fields=base+[dict(key=calc["key"], name=calc["name"], type="DECIMAL", role="MEASURE")],
                preparation=dict(append=[], steps=[dict(key="col_1", op="TRIM")], keys=["col_1"], orderBy="col_3",
                                 calculations=[calc], filter=dict(mode="ALL", groups=[dict(mode="ALL", terms=[
                                     dict(key="col_2", op="GT", values=["0"])])])))
    ident = manage("submit", dataset=data)["id"]
    approve(ident, 1)
    target = dict(kind="MAIN", position=0, source=new, view="imported")
    ref = dict(id=ident, version=1, revision=2)
    inspect = dict(target=target)
    manage("inspectMigration", 403, "member", **ref, migration=inspect)
    manage("inspectMigration", 400, **ref, migration=inspect, dataset=data)
    manage("inspectMigration", 403, **ref, migration=dict(target=dict(target, source="ledger", view="sales_event_v")))
    manage("inspectMigration", 400, **ref, migration=dict(target=dict(target, position=1)))
    check = manage("inspectMigration", **ref, migration=dict(target=dict(target, source=wrong)))
    amount = next(c for c in check["outline"]["required"] if c["field"]["key"]=="col_2")
    assert not amount["options"] and not amount.get("suggestion")
    plan = manage("inspectMigration", **ref, migration=inspect)
    mapping = {c["field"]["key"]: c["suggestion"] for c in plan["outline"]["required"]}
    assert mapping == {"col_1":"col_2","col_2":"col_4","col_3":"col_1"}, mapping
    request = dict(target=target, schema=plan["schema"], mapping=mapping)
    for m in [dict(mapping, col_2="region"), dict(mapping,col_2="col_2"), dict(mapping, col_3="tenant_id"), {}]:
        manage("trialMigration", 400, **ref, migration=dict(request, mapping=m))
    trial = manage("trialMigration", **ref, migration=request)
    assert [float(trial[k]["sums"][calc["key"]]) for k in ["before","after"]]==[210,280], trial
    apply = dict(request, proof=trial["proof"])
    manage("applyMigration", 409, **ref, migration=dict(apply,mapping=dict(mapping,col_2="col_5")))
    manage("disableSource", id=new, revision=1)
    manage("applyMigration", 403, **ref, migration=apply)
    manage("enableSource", id=new, revision=2)
    manage("applyMigration", 409, **ref, migration=apply)
    # 试算与确认都从浏览器发起，不复用已失效的接口凭证。
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        page = browser.new_page(viewport={"width":1480,"height":990})
        page.context.add_cookies([dict(name="STAFFOS_SID", value="manager", url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page, "数据模型")
        page.get_by_placeholder("搜索数据模型").fill("账期替换演练")
        table = page.locator(".migration")
        table.locator("summary").click()
        table.get_by_label("迁移目标连接").select_option(wrong)
        table.get_by_label("迁移目标视图").select_option("imported")
        table.get_by_role("button",name="匹配字段").click()
        expect(table).to_contain_text("没有兼容列")
        run = table.get_by_role("button",name="试算新旧来源")
        expect(run).to_be_disabled()
        table.get_by_label("迁移目标连接").select_option(new)
        table.get_by_label("迁移目标视图").select_option("imported")
        table.get_by_role("button",name="匹配字段").click()
        expect(table.get_by_label("迁移映射 col_2")).to_have_value("col_4")
        run.click()
        result=table.get_by_label("迁移试算结果")
        expect(result).to_contain_text("280",timeout=15000)
        table.get_by_label("迁移映射 col_1").select_option("col_3")
        expect(result).to_have_count(0)
        table.get_by_label("迁移映射 col_1").select_option("col_2")
        run.click()
        expect(result).to_contain_text("210")
        commit=table.get_by_role("button",name="生成迁移草稿")
        expect(commit).to_be_disabled()
        table.get_by_role("checkbox",name="已核对映射",exact=False).check()
        table.scroll_into_view_if_needed()
        table.screenshot(path="target/source-migration.png",animations="disabled")
        commit.click()
        expect(page.get_by_role("status").filter(has_text="来源迁移草稿已保存")).to_be_visible(timeout=15000)
        expect(table).to_contain_text("请先处理已有草稿")
        browser.close()
    manage("applyMigration", 409, **ref, migration=apply)
    manage("inspectMigration", 409, **dict(ref,revision=3), migration=inspect)
    body=next(it for it in call("data",sid="manager")["datasets"] if it["id"]==ident)["body"]
    draft=body["draft"]
    assert body["published"]["source"]==old and draft["source"]==new
    assert draft["preparation"]["calculations"][0]["left"]=="col_4"
    assert draft["preparation"]["steps"][0]["key"]=="col_2"
    assert draft["preparation"]["orderBy"]=="col_1"
    assert next(f for f in draft["fields"] if f["name"]=="商家名称")["key"]=="col_2"
    manage("submit", id=ident, revision=3, dataset=draft)
    compare=dict(id=ident, revision=4, action="reviewInputs")
    call("data/publish", compare, "member", 403)
    review=call("data/publish", compare, "reviewer")
    diffs=call("data/publish", dict(compare,action="compareVersions"), "reviewer")
    amount=next(c for c in diffs["columns"] if c["before"]["name"]=="销售额")
    assert amount["after"]["key"]=="col_4" and amount["change"]=="来源列变化",amount
    assert review["before"][0]["sourceId"]==old and review["after"][0]["sourceId"]==new
    assert review["after"][0]["sourceName"]=="变更销售明细"
    assert "手续费" not in str(review) and "备注" not in str(review)
    with sync_playwright() as driver:
        browser=driver.chromium.launch()
        page=browser.new_page(viewport={"width":1450,"height":980})
        page.context.add_cookies([dict(name="STAFFOS_SID",value="reviewer",url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page,"数据模型")
        row=page.get_by_role("row").filter(has_text="账期替换演练").first
        row.get_by_role("button",name="检查与发布").click()
        check=page.get_by_label("来源对照")
        expect(check).to_contain_text("原销售明细")
        expect(check).to_contain_text("变更销售明细")
        expect(check).to_contain_text("销售额 · col_4 → 销售额")
        expect(check).not_to_contain_text("手续费")
        expect(page.get_by_text("销售额 · 来源列 col_2 → col_4",exact=True)).to_be_visible()
        expect(page.get_by_text("商家名称 → 入账日",exact=True)).to_have_count(0)
        check.scroll_into_view_if_needed()
        page.screenshot(path="target/review-migration.png",animations="disabled")
        gate=page.get_by_label("版本变更预演")
        gate.get_by_role("button", name="变更影响预演").click()
        gate.get_by_role("button", name="两版数据试算").click()
        row=gate.get_by_role("row").filter(has_text="col_2 → col_4")
        expect(row.locator("td").nth(1)).to_contain_text("合计 230")
        expect(row.locator("td").nth(2)).to_contain_text("合计 300")
        gate.get_by_label("只看字段定义变化").check()
        expect(gate.get_by_role("row").filter(has_text="region · 相同")).to_have_count(0)
        gate.screenshot(path="target/migration-diff.png",animations="disabled")
        browser.close()
    call("data/publish", dict(id=ident, revision=4, action="approve"), "manager", 403)
    assert approve(ident,4)["body"]["version"]==2
    for version, expected in [(1,210), (2,280)]:
        rows=call("data/preview",dict(id=ident, version=version),"manager")["rows"]
        assert len(rows)==2 and sum(float(r[calc["key"]]) for r in rows)==expected,rows
        call("data/preview",dict(id=ident,version=version),"member",403)
    manage("deleteSource", 409, id=old, revision=1)
    print("来源迁移按文件表头匹配、权限与重放阻断、草稿复核和旧版 210 / 新版 280 对账通过")

    sources={s["body"]["binding"]:s["id"] for s in call("data", sid="manager")["sources"]}
    raw=manage("inspect", id=sources["stock"], view="raw_sales_v")
    change=dict(name="来源漂移复验", source=sources["stock"],view="raw_sales_v",grain="流水",
                fields=[dict(f,type="DECIMAL",role="MEASURE") if f["key"]=="pay" else f for f in raw],
                preparation=dict(append=[],keys=[],steps=[dict(key="pay",op="TO_NUMBER",inputType="text")]))
    key=manage("submit",dataset=change)["id"]
    approve(key,1)
    meta=dict(id=key,revision=2,version=1)
    target=dict(kind="MAIN", position=0, source=sources["retail"], view="backfill_v")
    plan=manage("inspectMigration", **meta, migration=dict(target=target))
    spec=dict(target=target,schema=plan["schema"],mapping=dict(code="business_key",pay="amount",stamp="d"))
    trial=manage("trialMigration", **meta, migration=spec)
    assert [float(trial["before"]["sums"]["pay"]),float(trial["after"]["sums"]["amount"])]==[56,34]
    sql("UPDATE raw_sales SET pay='11' WHERE tenant_id=1 AND pay='10'")
    try:
        manage("applyMigration",409,**meta,migration=dict(spec,proof=trial["proof"]))
    finally:
        sql("UPDATE raw_sales SET pay='10' WHERE tenant_id=1 AND pay='11'")
    trial=manage("trialMigration", **meta, migration=spec)
    saved=manage("applyMigration",**meta,migration=dict(spec,proof=trial["proof"]))
    manage("applyMigration",409,**meta,migration=dict(spec,proof=trial["proof"]))
    assert saved["revision"]==3 and saved["body"]["published"]["source"]!=saved["body"]["draft"]["source"]
    print("PostgreSQL 同行数金额变化使迁移试算失效，重新核对后仅创建草稿，重复确认被拒绝")
