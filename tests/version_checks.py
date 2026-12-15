"""验证自定义指标改版、停用传播和再发布。两个身份用于申请与复核，模型使用独立测试服务。"""

from datetime import date, timedelta
from access_checks import approve_policy
from playwright.sync_api import expect, sync_playwright
from sidebar import navigate



def open_upgrades(driver, origin):
    browser=driver.chromium.launch()
    page=browser.new_page(viewport={"width":1460,"height":980})
    page.context.add_cookies([dict(name="STAFFOS_SID",value="manager",url=origin)])
    page.goto(origin+"/apps/analytics/")
    navigate(page,"指标中心")
    page.get_by_role("button",name="我的作品升级").click()
    dialog=page.get_by_role("dialog",name="我的作品升级")
    dialog.get_by_label("作品类型").select_option("BOARD")
    expect(dialog.get_by_role("heading",name="经营口径冻结复查")).to_be_visible()
    dialog.get_by_role("button",name="试算新版").click()
    expect(dialog.locator("dd")).to_have_count(6,timeout=15000)
    assert dialog.get_by_role("searchbox").bounding_box()["height"] <= 44
    expect(dialog).to_contain_text("涉及 1 个共享或待审项目")
    return browser,page,dialog


def check_upgrade_ui(origin, confirm):
    with sync_playwright() as driver:
        browser,page,dialog=open_upgrades(driver,origin)
        save=dialog.get_by_role("button",name="确认升级")
        expect(save).to_be_disabled()
        if not confirm:
            expect(dialog.locator("dd").nth(2)).to_have_text("-45,000,000")
            page.screenshot(path="target/upgrade-delta.png",animations="disabled")
            page.set_viewport_size({"width":390,"height":844})
            assert dialog.evaluate("d=>d.scrollWidth<=d.clientWidth+1")
            dialog.get_by_label("作品类型").select_option("SUBSCRIPTION")
            expect(save).to_have_count(0)
            expect(dialog.get_by_text("历史口径报告").first).to_be_visible()
            page.keyboard.press("Escape")
            expect(dialog).to_have_count(0)
        else:
            expect(dialog.locator("dd")).to_have_text(["—","100,000,000","—","—","90,000,000","—"])
            dialog.get_by_role("checkbox",name="已核对全部组件",exact=False).check()
            expect(save).to_be_disabled()
            dialog.get_by_role("checkbox",name="我会为新版重新提交",exact=False).check()
            expect(save).to_be_enabled()
            page.screenshot(path="target/upgrade-confirm.png",animations="disabled")
            save.click()
            expect(dialog.get_by_role("status")).to_contain_text("已保存为修订 4",timeout=15000)
            expect(dialog).to_contain_text("暂无需要升级的作品")
        browser.close()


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
    # 旧版本仍可用时，同一条读取同时核对新旧两种口径。
    path="metrics?upgrades=true"
    submit_board="boards/save?upgrade=true"
    submit_study="studies/save?upgrade=true"
    submit_report="reports/subscribe?upgrade=true"
    assert {w["kind"] for w in query(path)["items"]}=={"BOARD","SUBSCRIPTION"}
    assert call(path,sid="reviewer")["items"]==[]
    query(path+"&page=-1",None,400)
    trial=dict(id=saved["id"],revision=2,action="trial")
    query(submit_board,dict(trial,metric="PAID@1"),400)
    call(submit_board,trial,"reviewer",403)
    query(submit_board,dict(trial,revision=1),409)
    comparison=query(submit_board,trial)
    amounts=comparison["readings"][0]
    assert [amounts[k] for k in ("original","value","delta")]==["100000000","55000000","-45000000"],amounts
    query("works",dict(id=saved["id"],revision=2,action="trash"))
    assert not any(w["kind"]=="BOARD" for w in query(path)["items"])
    trial["revision"]=view["revision"]=3
    query(submit_board,trial,403)
    query("works",dict(id=saved["id"],revision=3,action="recover"))
    comparison=query(submit_board,trial)
    project=query("spaces/change",dict(action="save",name="锁定共享测试",members=[],reviewers=[105],revision=0))
    share=dict(id=project["id"],board=saved["id"])
    query("spaces/change",dict(share,action="submit",revision=1,version=3))
    call("spaces/review",dict(share,revision=2,approve=True,note="验证共享修订"),"reviewer")
    assert any(x["id"]==saved["id"] for x in call("spaces",sid="reviewer")["shared"])
    query(submit_board,dict(trial,action="apply",proof=comparison["proof"],acknowledgeSharing=True),409)
    assert query(submit_board,trial)["work"]["projects"]==1
    report_trial=dict(id=subscription["id"],revision=1,action="trial")
    old_receipt=query(submit_report,report_trial)["proof"]
    check_upgrade_ui(origin,False)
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
    approve_policy(call, dict(revision=revision,policy=member_grant))
    try:
        limited=call("metrics",sid="member")
        assert not limited["isolated"] and not limited["history"] and not limited["unavailable"]
        assert call("explore",dict(original,metric=ident+"@2"),"member")["total"]["value"]==10000000
        call("explore",original,"member",403)
        call("metrics/review",target,"member",403)
    finally:
        approve_policy(call, dict(revision=revision+1,policy=dict(member_grant,enabled=False)))
    call("explore",dict(original,metric=ident+"@2"),"member",403)
    assert query("explore",dict(original,metric=ident+"@2"))["total"]["value"]==55000000
    query("metrics/edit",dict(action="restore",id=ident,revision=4,restore=1))
    call("metrics/review",dict(id=ident,revision=5,approve=True,evidence="沿用原计算作为新版"),"reviewer")
    assert query("explore",dict(original,metric=ident+"@3"))["total"]["value"]==100000000
    query("explore",original,403)
    query("explore",combined,403)
    print("同名 v1 一亿、v2 五千五百万，旧看板与追问锁版。等量依赖变更拦截，前端隔离级联生效，重发 v3 不解除 v1 隔离")
    # 隔离的子口径和上层公式都不能用于试算旧值。发布替代公式后，才允许整件升级。
    assert len(query(path)["items"])==3
    blocked=next(w for w in query(path)["items"] if w["kind"]=="BOARD")
    assert not blocked["ready"] and blocked["stopped"]
    query(submit_board,trial,409)
    use=dict(report_trial,action="apply",proof=old_receipt)
    query(submit_report,use,409)
    republished=publish(dict(name="用流水扣除退款",aliases=[],meaning="新口径扣除退款",unit="分",dataset="sales",
                         version=1,op="SUBTRACT",left=ident+"@3",right="REFUND@1"),id=parent.split("@")[0],revision=2)
    assert all(w["ready"] and w["stopped"] for w in query(path)["items"])
    board_check=query(submit_board,trial)
    assert all(r.get("original") is None and r.get("delta") is None for r in board_check["readings"])
    assert [r["value"] for r in board_check["readings"]]==["100000000","90000000"]
    query(submit_board,dict(trial,action="apply",proof=board_check["proof"]),400)
    study_trial=dict(id=book["id"],revision=1,action="trial")
    study_proof=query(submit_study,study_trial)["proof"]
    query(submit_report,dict(use,proof=study_proof),409)
    receipt=dict(study_trial,action="apply",proof=study_proof)
    assert query(submit_study,receipt)["savedRevision"]==2
    query(submit_study,receipt,409)
    updated=next(x for x in query("studies")["items"] if x["id"]==book["id"])
    assert updated["body"]["steps"][0]["query"]==dict(combined,metric=republished+"@2")
    assert updated["body"]["steps"][0]["batch"]==total["batch"]
    fresh=query(submit_report,report_trial)
    query(submit_report,dict(use,proof=fresh["proof"]))
    updated=next(x for x in query("reports")["subscriptions"] if x["id"]==subscription["id"])
    assert updated["body"]==dict(subscription["body"],template=dict(template,metric=ident+"@3",filters={}))
    assert query("reports/run",dict(template=updated["body"]["template"]))["result"]["total"]["value"]==100000000
    assert len(query(path)["items"])==1
    check_upgrade_ui(origin,True)
    assert query(path)["items"]==[]
    view["revision"]=4
    assert [r["total"]["value"] for r in query("boards/render",view)]==[100000000,90000000]
    assert not any(x["id"]==saved["id"] for x in call("spaces",sid="reviewer")["shared"])
    query(submit_board,dict(trial,action="apply",proof=board_check["proof"],acknowledgeSharing=True),409)
    query("spaces/change",dict(share,action="submit",revision=3,version=4))
    call("spaces/review",dict(share,revision=4,approve=True,note="重审新版"),"reviewer")
    assert [r["total"]["value"] for r in call("boards/render",view,"reviewer")]==[100000000,90000000]
    query("explore",original,403)
    print("本人 3 类作品升级完成，旧版未解封。试算差额、回收站、修订、项目审批变更、他人访问及凭证重放均通过")
