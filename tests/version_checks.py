"""验证自定义指标改版、停用传播和再发布。两个身份用于申请与复核，模型使用独立测试服务。"""

from datetime import date, timedelta
from playwright.sync_api import expect, sync_playwright
from sidebar import navigate


def verify_versions(call, origin):
    def query(path, body=None, status=200):
        return call(path, body, "manager", status)

    def publish(spec, **args):
        edit = query("metrics/edit", dict(action="submit",revision=0,spec=spec) | args)
        call("metrics/review", dict(id=edit["id"], revision=edit["revision"], approve=True, evidence="两人分别复算"),"reviewer")
        return edit["id"]

    end = date.fromisoformat(query("metrics")["end"])
    base = dict(name="收退发生总额",aliases=[],meaning="成功流水求和",unit="分",dataset="sales",
                version=1,op="SUM",field="amount_cents")
    ident = publish(base)
    key = ident+"@1"
    parent = publish(dict(name="用流水扣除退款",aliases=[],meaning="流水扣除退款",unit="分",dataset="sales",
                          version=1,op="SUBTRACT",left=key,right="REFUND@1"))+"@1"
    original = dict(metric=key, groups=["region"], filters={}, time="posted_day",
                    start=str(end-timedelta(days=7)),end=str(end),compare="PREVIOUS")
    combined = dict(original,metric=parent)
    total = query("explore", original)
    assert total["total"]["value"] == 100000000
    assert query("explore",combined)["total"]["value"]==90000000
    tile = dict(title="收退流水",metric=key,chart="BAR",groups=["region"],wide=False,
                window="WEEK",time="posted_day",compare="PREVIOUS")
    board = dict(title="经营口径冻结",tiles=[tile,dict(tile,metric=parent,title="净扣减")])
    saved=query("boards/save",dict(revision=0,board=board))
    study = dict(title="冻结日观察", revision=0,remove=False,steps=[dict(query=combined,chart="BAR")])
    book = query("studies/save",study)
    template = dict(title="历史口径报告",metric=key,group="region",time="posted_day",cycle="WEEK",threshold=10)
    subscription = query("reports/subscribe",dict(revision=0,subscription=dict(template=template,enabled=True,hour=9)))
    guide = query("guides/submit",dict(kind="KNOWLEDGE",title="历史流水口径",source="业务验证",metric=parent))
    ask=dict(dataset="sales", version=1, question="只看线上", context=dict(query=original, batch=total["batch"]))
    first=query("dialog/ask",ask)
    assert first["result"]["total"]["value"]==45000000
    assert first["result"]["query"]["metric"]==key
    follow=dict(dataset="sales",version=1,question="只看线上",parent=first["turn"]["id"])
    publish(dict(base,filter="channel",equalsValue="线下",meaning="仅统计线下成功流水"),id=ident,revision=2)
    info=query("metrics")
    assert key in [r["code"]+"@"+str(r["version"]) for r in info["retained"]]
    assert [r["version"] for r in info["current"] if r["code"]==ident]==[2]
    assert query("explore",dict(original,metric=ident+"@2"))["total"]["value"]==55000000
    assert query("explore",original)==total
    assert query("dialog/ask",follow)["result"]["total"]["value"]==45000000
    assert query("dialog/ask",ask)["result"]["query"]["metric"]==key
    assert query("reports/run",dict(template=template))["result"]["total"]["value"]==100000000
    assert any(x["id"]==subscription["id"] for x in query("reports")["subscriptions"])
    assert any(x["id"]==book["id"] for x in query("studies")["items"])
    assert any(x["id"]==guide["id"] for x in query("guides")["items"])

    target=dict(id=ident,revision=4,action="versionImpact",target=dict(version=1))
    call("metrics/review",target,"member",403)
    query("metrics/edit",dict(target,spec=base),400)
    assert not query("metrics/edit",target).get("proof")
    call("metrics/review",dict(target,revision=2),"reviewer",409)
    proof=call("metrics/review",target,"reviewer")
    impact=proof["impact"]
    assert all(impact[k]==1 for k in ["studies","boards","subscriptions","guides","dependentVersions"]), impact
    assert "经营口径冻结" not in str(impact) and "历史流水口径" not in str(impact)
    isolate=dict(target,action="isolateVersion",target=dict(version=1,proof=proof["proof"]),evidence="旧口径需撤回")
    call("metrics/review",dict(isolate,approve=True),"reviewer",400)
    call("metrics/review",dict(isolate,target=dict(version=2,proof=proof["proof"])),"reviewer",409)
    saved=query("boards/save",dict(id=saved["id"],revision=1,board=dict(board,title="经营口径冻结复查")))
    view=dict(id=saved["id"],revision=2,filters={})
    assert [r["total"]["value"] for r in query("boards/render", view)]==[100000000,90000000]
    call("metrics/review",isolate,"reviewer",409)
    assert query("explore",original)==total
    with sync_playwright() as driver:
        browser=driver.chromium.launch()
        page=browser.new_page(viewport={"width":1460,"height":965})
        page.context.add_cookies([dict(name="STAFFOS_SID",value="reviewer",url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page,"指标中心")
        row=page.locator(".drafts").get_by_role("row").filter(has_text="收退发生总额")
        row.get_by_role("button",name="版本与编辑").click()
        editor=page.get_by_role("dialog",name="指标定义")
        editor.get_by_role("button",name="版本与影响").click()
        history=editor.get_by_label("发布版本与影响")
        expect(history).to_contain_text("保留供旧作品使用")
        history.get_by_role("button",name="查看影响 · v1", exact=True).click()
        expect(history.locator("dd")).to_have_text(["1"]*5)
        history.get_by_text("隔离故障版本 v1").click()
        confirm=history.get_by_role("button",name="确认隔离 v1")
        expect(confirm).to_be_disabled()
        history.get_by_label("隔离原因").fill("复核中发现本期口径需暂停使用")
        history.get_by_role("checkbox",name="已核实影响",exact=False).check()
        expect(confirm).to_be_enabled()
        confirm.scroll_into_view_if_needed()
        page.screenshot(path="target/metric-versions.png",animations="disabled")
        confirm.click()
        expect(editor).to_have_count(0)
        expect(page.get_by_text("版本已隔离，依赖它的作品将停止取数。")).to_be_visible()
        browser.close()
    call("metrics/review",isolate,"reviewer",409)
    for q in (original,combined):
        query("explore",q,403)
        query("explore/verify",q,403)
    query("reports/run",dict(template=template),403)
    query("dialog/ask",follow,403)
    query("boards/render",view,403)
    assert all(x["id"]!=saved["id"] for x in query("boards")["boards"])
    assert all(x["id"]!=book["id"] for x in query("studies")["items"])
    assert all(x["id"]!=subscription["id"] for x in query("reports")["subscriptions"])
    assert all(x["id"]!=guide["id"] for x in query("guides")["items"])
    assert key in query("metrics")["isolated"]
    member_grant = dict(subject="USER",member=104,enabled=True,regions=["华东"],channels=["线上","线下"],
                        metrics=["NET","PAID","REFUND"],dimensions=["REGION","CHANNEL"],datasets=["sales@1"])
    revision=next((p["revision"] for p in query("data")["policies"] if p["id"]=="USER-104"),0)
    query("data/access",dict(revision=revision,policy=member_grant))
    try:
        limited=call("metrics",sid="member")
        assert not limited["isolated"] and not limited["history"] and not limited["unavailable"]
        assert call("explore",dict(original,metric=ident+"@2"),"member")["total"]["value"]==10000000
        call("explore",original,"member",403)
        call("metrics/review",target,"member",403)
    finally:
        query("data/access",dict(revision=revision+1,policy=dict(member_grant,enabled=False)))
    call("explore",dict(original,metric=ident+"@2"),"member",403)
    assert query("explore",dict(original,metric=ident+"@2"))["total"]["value"]==55000000
    query("metrics/edit",dict(action="restore",id=ident,revision=4,restore=1))
    call("metrics/review",dict(id=ident,revision=5,approve=True,evidence="沿用原计算作为新版"),"reviewer")
    assert query("explore",dict(original,metric=ident+"@3"))["total"]["value"]==100000000
    query("explore",original,403)
    query("explore",combined,403)
    print("同名 v1 一亿、v2 五千五百万，旧看板与追问锁版。等量依赖变更拦截，前端隔离级联生效，重发 v3 不解除 v1 隔离")
