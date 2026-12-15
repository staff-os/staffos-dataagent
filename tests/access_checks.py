"""只在临时 PostgreSQL、模拟网关和合成身份下核对授权的完整生命周期。"""

from playwright.sync_api import sync_playwright, expect
from sidebar import navigate


def approve_policy(call, payload, sid="manager"):
    review = call("data/access?preview=true", payload, sid)
    assert review["proof"] and review["revision"] == payload["revision"]
    return call("data/access", dict(payload, proof=review["proof"]), sid)


def check_review(call, origin, sql, ui=True):
    preview = "data/access?preview=true"
    index = "data?policies=list"
    owner = "manager"
    def select(path):
        return call(path, sid=owner)

    assert not select(index)["policies"]
    call(index, sid="member", expected=403)
    manager = dict(subject="USER", member=104, enabled=True, regions=["华东"], channels=["线上", "线下"],
                   metrics=["NET","PAID","REFUND"], dimensions=["REGION","CHANNEL"], datasets=["sales@1"])
    initial = dict(revision=0,policy=manager)
    call("data/access", initial, owner, 409)
    for extra in [dict(tenant=2),dict(requestRevision=1),dict(requestId="x")]:
        call(preview,dict(initial,**extra),owner,400)
    call(preview,dict(initial,policy=dict(manager,member=103)),owner,400)
    call(preview,dict(initial,policy=dict(manager,member=101)),owner,400)
    ticket = call(preview,initial,owner)
    assert ticket["difference"]["wasEnabled"] is None
    assert len(ticket["impact"]["added"]) == 10
    assert any(c["ref"]=="sales@1" for c in ticket["difference"]["changes"])
    assert not select(index)["policies"]
    call("catalog",sid="member",expected=403)
    ready = dict(initial,proof=ticket["proof"])
    call("data/access",ready,"reviewer",409)
    for output in [dict(manager,regions=["华北"]),dict(manager,member=106),dict(manager,subject="ORG")]:
        call("data/access",dict(ready,policy=output),owner,409)
    other = call(preview,initial,"reviewer")
    saved = call("data/access",ready,owner)
    assert saved["revision"]==1
    call("data/access",ready,owner,409)
    call("data/access",dict(ready,proof=other["proof"]),"reviewer",409)
    assert call("catalog",sid="member")["regions"] == ["华东"]
    assert len(call("metrics",sid="member")["current"]) == 10
    call("data?policies=USER-104",sid="member",expected=403)
    call("data?policies=USER-not-an-id",sid=owner,expected=400)
    narrower = dict(revision=1, policy=dict(manager,datasets=[],channels=["线上"]))
    report = call(preview,narrower,owner)
    assert len(report["impact"]["removed"])==10
    assert [c["removed"] for c in report["difference"]["changes"] if c["category"]=="channels"]==[["线下"]]
    assert len(select("data?policies=USER-104"))==1
    assert len(call("metrics",sid="member")["current"])==10
    if ui:
        save_review(origin)
    else:
        approve_policy(call,narrower)
    assert call("metrics",sid="member")["current"] == []
    assert call("catalog",sid="member")["channels"] == ["线上"]
    history = select("data?policies=USER-104")
    assert [h["revision"] for h in history]==[2,1]
    assert history[0]["actor"]==103 and "proof" not in str(history)
    assert "sales@1" in str(history[0]["difference"])
    # 一份主组织策略与用户策略同时存在，个人停用不能回退。
    approve_policy(call,dict(revision=0,policy=dict(manager,subject="ORG",member=123,regions=["华北"])))
    assert call("catalog",sid="member")["regions"]==["华东"]
    sql("REVOKE SELECT ON sales_event_v FROM reader;")
    try:
        call("data?policies=versions",sid=owner,expected=503)
        assert len(select(index)["policies"])==2
        assert select("data?policies=USER-104")[0]["revision"]==2
        if ui:
            disable_while_offline(origin)
        else:
            approve_policy(call,dict(revision=2,policy=dict(manager,enabled=False)))
    finally:
        sql("GRANT SELECT ON sales_event_v TO reader;")
    call("catalog",sid="member",expected=403)
    assert call("catalog",sid="candidate")["regions"]==["华北"]
    assert not select("data?policies=USER-104")[0]["difference"]["enabled"]
    print("授权预览未写入，新增和撤销 10 个指标对平。凭证跨人、改范围、重放、竞争更新被拒绝。")
    print("业务库不可用时仍能停用，个人禁用不回退至主组织，授权历史保留 3 个修订。")


def open_permissions(driver, origin, width):
    browser=driver.chromium.launch()
    page=browser.new_page(viewport={"width":width,"height":950})
    page.context.add_cookies([dict(name="STAFFOS_SID",value="manager",url=origin)])
    page.goto(origin+"/apps/analytics/")
    navigate(page,"数据权限")
    expect(page.get_by_role("heading",name="数据权限",exact=True)).to_be_visible()
    return browser,page


def save_review(origin):
    with sync_playwright() as driver:
        browser,page=open_permissions(driver,origin,1390)
        row=page.get_by_role("row").filter(has_text="用户 · 104")
        row.get_by_role("button",name="编辑").click()
        dialog=page.get_by_role("dialog")
        expect(dialog.get_by_label("StaffOS 编号")).to_be_disabled()
        expect(dialog.get_by_label("搜索授权字段")).to_be_visible()
        dialog.get_by_label("开放全部明细字段",exact=True).uncheck()
        dialog.get_by_label("线下",exact=True).uncheck()
        dialog.get_by_role("button",name="预览授权变更").click()
        expect(dialog.locator(".loss")).to_contain_text("移除 10 项")
        expect(dialog.locator(".removed").filter(has_text="线下")).to_be_visible()
        confirm=dialog.get_by_role("button",name="确认保存授权")
        expect(confirm).to_be_disabled()
        dialog.get_by_label("已核对对象和范围").check()
        expect(confirm).to_be_enabled()
        dialog.get_by_role("button",name="返回修改").click()
        dialog.get_by_label("线下",exact=True).check()
        dialog.get_by_role("button",name="预览授权变更").click()
        expect(dialog.locator(".removed").filter(has_text="线下")).to_have_count(0)
        expect(confirm).to_be_disabled()
        dialog.get_by_role("button",name="返回修改").click()
        dialog.get_by_label("线下",exact=True).uncheck()
        dialog.get_by_role("button",name="预览授权变更").click()
        expect(dialog.locator(".loss")).to_contain_text("移除 10 项")
        page.screenshot(path="target/policy-review.png",animations="disabled")
        dialog.get_by_label("已核对对象和范围").check()
        confirm.click()
        expect(dialog).not_to_be_visible()
        expect(row).to_contain_text("修订 2")
        row.get_by_role("button",name="历史").click()
        expect(dialog.locator("details")).to_have_count(2)
        expect(dialog.locator("details").first).to_contain_text("sales@1")
        page.screenshot(path="target/policy-history.png",animations="disabled")
        page.set_viewport_size({"width":390,"height":844})
        assert dialog.evaluate("d=>d.scrollWidth<=d.clientWidth && d.querySelector('.body').scrollWidth<=d.querySelector('.body').clientWidth")
        dialog.get_by_role("button",name="关闭").click()
        browser.close()


def disable_while_offline(origin):
    with sync_playwright() as driver:
        browser,page=open_permissions(driver,origin,1260)
        page.get_by_label("查找策略").fill("104")
        row=page.get_by_role("row").filter(has_text="用户 · 104")
        row.get_by_role("button",name="编辑").click()
        dialog=page.get_by_role("dialog")
        expect(dialog).to_contain_text("暂时无法加载模型版本",timeout=18000)
        expect(dialog.get_by_role("button",name="预览授权变更")).to_be_disabled()
        dialog.get_by_label("启用访问").uncheck()
        dialog.get_by_role("button",name="预览授权变更").click()
        expect(dialog).to_contain_text("停用操作不依赖业务库")
        page.screenshot(path="target/policy-offline.png",animations="disabled")
        dialog.get_by_label("已核对对象和范围").check()
        dialog.get_by_role("button",name="确认停用").click()
        expect(row).to_contain_text("已停用")
        browser.close()
