"""临时 PostgreSQL 的三层口径筛选验证。数据使用授权租户外哨兵行，按明细独立核算。"""

from access_checks import approve_policy
from playwright.sync_api import expect, sync_playwright
from sidebar import navigate


def term(key, op, *values):
    return dict(key=key,op=op,values=list(values))


def group(*terms,mode="ALL"):
    return dict(mode=mode,terms=list(terms))


def block(*groups,mode="ALL"):
    return dict(mode=mode,groups=list(groups))


def conditions(*blocks,mode="ALL"):
    return dict(mode=mode,blocks=list(blocks))


def check_conditions(call, origin, sql):
    def manage(action, **args):
        return call("data/manage",dict(action=action,revision=0,**args),"manager")

    # 条件试算的独立临时项目，在已授权的视图名上提供专用样本。
    sql("""CREATE OR REPLACE VIEW model_fixture_v AS SELECT * FROM (VALUES
      (1,'华东','线上',80,'A%_', DATE '2026-10-01'),(1,'华东','线上',70,'A%_',DATE '2026-10-01'),
      (1,'华东','线上',140,'A%_',DATE '2026-10-01'),(1,'华东','线上',210,'Axy',DATE '2026-10-01'),
      (1,'华北','线下',115,'A%_',DATE '2026-10-02'),(1,'华北','线下',NULL,'C',DATE '2026-10-02'),
      (1,'华东','线下',20,NULL,DATE '2026-10-01'),(2,'华东','线上',140,'A%_',DATE '2026-10-01')
      ) AS rows(tenant_id,region,channel,cents,code,posted_day);""")
    source=manage("source",source=dict(name="测试分单",binding="orders"))["id"]
    fields=manage("inspect",id=source,view="model_fixture_v")
    definition=dict(name="订单验证模型",source=source,view="model_fixture_v",fields=fields,grain="一行一笔")
    model=manage("submit",dataset=definition)["id"]
    call("data/publish",dict(action="approve",id=model,revision=1),"reviewer")
    first=block(group(term("cents","BETWEEN","100","200"),term("code","CONTAINS","%_")),
                group(term("posted_day","BETWEEN","2026-10-01","2026-10-02")))
    second=block(group(term("code","IS_NULL"),term("cents","EQ","140"),mode="ANY"))
    rule=conditions(first,second,mode="ANY")
    preview=dict(dataset=model,version=1,field="cents",op="SUM",conditions=rule,group="region")
    path="metrics/trial?filters=true"
    original=call("metrics",sid="manager")
    call(path,preview,"member",403)
    call(path,dict(preview,sql="unsupported"),"manager",400)
    call(path,dict(preview,op="ADD"),"manager",400)
    call(path,dict(preview,conditions=conditions(first,first,first,first,first)),"manager",400)
    for invalid in [
        term("tenant_id","EQ","2"),term("batch_id","NOT_NULL"),term("missing","IS_NULL"),
        term("cents","GT","1e3"),term("cents","BETWEEN","6","4"),term("cents","GT","20","10"),
        term("posted_day","EQ","2026-02-29"),term("channel","STARTS","线"),term("code","IN",*(["x"]*21)),
        term("code","IS_NULL","x"),term("code","GT","A"),term("code","EQ",None),
    ]:
        call(path,dict(preview,conditions=conditions(block(group(invalid)))),"manager",400)
    call(path,dict(preview,conditions=conditions(block(group(term("channel","EQ","不在授权内"))))),"manager",403)
    trial=call(path,preview,"manager")
    assert trial["total"]==dict(labels=[],before="635",after="275",delta="-360",valid="6",hits="3"), trial
    assert trial["blockHits"]==["2","2"]
    assert {r["labels"][0]:r["after"] for r in trial["groups"]}=={"华东":"160","华北":"115"}
    assert call("metrics",sid="manager")==original
    spec=dict(name="符合重点条件的订单金额",meaning="百元以上指定编码及补充订单",unit="元",aliases=[],
              **{k:v for k,v in preview.items() if k!="group"})

    def release(metric,status=200):
        saved=call("metrics/edit",dict(action="submit",revision=0,spec=metric),"manager")
        call("metrics/review",dict(id=saved["id"],revision=1,approve=True,evidence="逐行对账"),"reviewer",status)
        return saved["id"]+"@1"

    call("metrics/edit",dict(action="submit",revision=0,spec=dict(spec,filter="code",equalsValue="A")),"manager",400)
    metric=release(spec)
    reordered=conditions(block(group(term("cents","IN","140.0","140"),term("code","IS_NULL"),mode="ANY")),
        block(group(term("code","CONTAINS","%_"),term("cents","LE","200.00"),term("cents","GE","100.0")),
              group(term("posted_day","BETWEEN","2026-10-01","2026-10-02"))),mode="ANY")
    release(dict(spec,name="重复的重点金额",conditions=reordered),409)
    simple=conditions(block(group(term("kind","IN","PAY","PAY"))))
    release(dict(spec,name="重复的收款金额",dataset="sales",unit="分",field="amount_cents",conditions=simple),409)
    prior=call("metrics",sid="manager")
    assert any(r["spec"].get("conditions")==rule for r in prior["current"] if r["code"]+"@1"==metric)
    plan=dict(metric=metric,groups=["region"],filters={})
    assert call("explore",plan,"manager")["total"]["value"]==275
    assert call("explore",dict(plan,filters={"channel":"线上"}),"manager")["total"]["value"]==140
    state=call("data/accelerate",dict(action="refresh",id=model,version=1),"manager")
    assert state["rows"]==7 and state["summaryRows"] < state["rows"]
    materialized=call("explore",plan,"manager")
    assert materialized["total"]["value"]==275 and materialized["batch"]==state["batch"]
    assert call(path,preview,"manager")["total"]==trial["total"]
    assert call("explore/verify",plan,"manager")["result"]["total"]["value"]==275
    grant=dict(subject="USER",member=104,enabled=True,regions=["华东"],channels=["线上"],metrics=["NET","PAID","REFUND"],
               dimensions=["REGION","CHANNEL"],datasets=[],modelFields={model+"@1":["region","cents","posted_day","code"]})
    approve_policy(call, dict(revision=0,policy=grant))
    assert call("explore",plan,"member")["total"]["value"]==140
    limited=dict(grant,modelFields={model+"@1":["region","cents","posted_day"]})
    approve_policy(call, dict(revision=1,policy=limited))
    call("explore",plan,"member",403)
    assert spec["name"] not in str(call("metrics",sid="member"))
    approve_policy(call, dict(revision=2,policy=dict(grant,enabled=False)))
    print("条件块各 2 命中，去重 3 / 6。实时 / 物化 / 直查均 275，撤回仅用于筛选的列后拒绝，等价规则发布被拦截")

    with sync_playwright() as driver:
        browser=driver.chromium.launch()
        page=browser.new_page(viewport={"width":1490,"height":1000})
        page.context.add_cookies([dict(name="STAFFOS_SID",value="manager",url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page,"指标中心")
        page.get_by_role("button",name="新建指标").click()
        dialog=page.get_by_role("dialog",name="指标定义")
        dialog.get_by_label("数据模型").select_option(model+"@1")
        dialog.get_by_label("计算字段").select_option("cents")
        dialog.get_by_label("单位",exact=True).fill("元")
        dialog.get_by_label("名称",exact=True).fill("重点订单金额核对")
        editor=dialog.get_by_label("指标组合筛选")
        editor.get_by_role("button",name="添加组合筛选").click()
        one=editor.get_by_label("条件块 1",exact=True)
        one.get_by_label("筛选操作 1-1").select_option("BETWEEN")
        one.get_by_label("筛选值 1-1-1").fill("100")
        one.get_by_label("筛选值 1-1-2").fill("200")
        one.get_by_role("button",name="添加条件",exact=True).click()
        one.get_by_label("筛选字段 1-2").select_option("code")
        one.get_by_label("筛选操作 1-2").select_option("CONTAINS")
        one.get_by_label("筛选值 1-2-1").fill("%_")
        one.get_by_role("button",name="添加筛选组").click()
        one.get_by_label("筛选字段 2-1").select_option("posted_day")
        one.get_by_label("筛选操作 2-1").select_option("BETWEEN")
        one.get_by_label("筛选值 2-1-1").fill("2026-10-01")
        one.get_by_label("筛选值 2-1-2").fill("2026-10-02")
        editor.get_by_role("button",name="添加条件块",exact=True).click()
        editor.get_by_label("条件块之间",exact=True).select_option("ANY")
        two=editor.get_by_label("条件块 2",exact=True)
        two.get_by_label("第1组条件关系").select_option("ANY")
        two.get_by_label("筛选字段 1-1").select_option("code")
        two.get_by_label("筛选操作 1-1").select_option("IS_NULL")
        two.get_by_role("button",name="添加条件",exact=True).click()
        two.get_by_label("筛选字段 1-2").select_option("cents")
        two.get_by_label("筛选值 1-2-1").fill("140")
        editor.get_by_label("筛选试算维度").select_option("region")
        editor.get_by_role("button",name="试算筛选效果").click()
        result=editor.locator(".compared")
        expect(result.locator("tbody tr").first.locator("td")).to_have_text(["合计","3 / 6","635","275","-360"],timeout=15000)
        expect(result).to_contain_text("块 1 · 2，块 2 · 2")
        result.scroll_into_view_if_needed()
        page.screenshot(path="target/filter-comparison.png",animations="disabled")
        page.set_viewport_size({"width":390,"height":844})
        assert dialog.evaluate("e=>e.scrollWidth<=e.clientWidth+1")
        two.get_by_label("筛选值 1-2-1").fill("1e5")
        expect(result).to_have_count(0)
        expect(dialog.get_by_role("button",name="保存草稿")).to_be_disabled()
        expect(editor).to_contain_text("请填写十进制数")
        two.get_by_label("筛选值 1-2-1").fill("140")
        page.set_viewport_size({"width":1490,"height":1000})
        dialog.get_by_role("button",name="关闭",exact=True).click()
        entry=page.locator(".drafts tbody tr").filter(has_text="符合重点条件的订单金额")
        entry.get_by_role("button",name="版本与编辑").click()
        expect(dialog.get_by_label("指标组合筛选")).to_contain_text("「%_」")
        expect(dialog.get_by_label("条件块之间",exact=True)).to_have_value("ANY")
        editor.locator(".rule").scroll_into_view_if_needed()
        page.screenshot(path="target/filter-definition.png",animations="disabled")
        browser.close()
    print("指标编辑器三层筛选与回显、按区域试算、无效常量阻止保存、修改即失效、390 宽度检查通过")
