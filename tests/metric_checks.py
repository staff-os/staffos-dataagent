"""通过隔离租户的真实编辑、审批和读数检查指标规则。"""
from playwright.sync_api import expect, sync_playwright
from sidebar import navigate


def verify_metric_rules(call, origin):
    from datetime import date, timedelta

    library = call("metrics", sid="manager")
    end = date.fromisoformat(library["end"])
    scope = dict(filters={}, groups=["region"], time="posted_day", start=str(end-timedelta(days=7)),
                 end=str(end), compare="PREVIOUS")

    def submit(spec):
        return call("metrics/edit", dict(action="submit", revision=0, spec=spec), "manager")["id"]

    def approve(ident, expected=200, **options):
        return call("metrics/review", dict(id=ident, revision=1, approve=True, evidence="双期对账", **options),
                    "reviewer", expected)

    def inspect(spec, expected=200, sid="manager"):
        return call("metrics/edit", dict(action="diagnose", revision=0, spec=spec), sid, expected)

    gross = dict(name="收退款流水总额", aliases=[], meaning="收退款均按正向合计", unit="分",
                 dataset="sales", version=1, op="ADD", left="PAID@1", right="REFUND@1")
    inspect(gross,403,"member")
    inspect(dict(gross,right="unknown@5"),403)
    check = inspect(gross)
    assert not check["equivalent"] and check["policy"]["additive"] and check["nodes"] == 3
    assert inspect(dict(gross,aliases=["收款金额"]))["conflicts"]
    assert call("metrics",sid="manager") == library
    left = submit(gross)
    reversed_spec = dict(gross, name="流水总额别名",left="REFUND@1",right="PAID@1")
    right = submit(reversed_spec)
    approve(left)
    inspect(dict(reversed_spec,unit="元"),400)
    collision = inspect(reversed_spec)
    assert collision["equivalent"][0]["key"] == left+"@1"
    changed = dict(name="实收元",aliases=[],meaning="错误的单位标注",unit="元",dataset="sales",
                   version=1,op="SUM",field="amount_cents",filter="kind",equalsValue="PAY")
    check = inspect(changed)
    assert check["equivalent"][0]["key"] == "PAID@1" and "不会换算" in str(check["issues"])
    approve(right,409,acknowledgeRatio=True)
    call("metrics/review",dict(id=right,revision=1,action="diagnose",approve=True),"reviewer",400)
    call("metrics/review",dict(id=right,revision=1,action="diagnose"),"member",403)
    call("metrics/review",dict(id=right,revision=2,action="diagnose"),"reviewer",409)
    key = left+"@1"
    plan = dict(scope,metric=key)
    result = call("explore", plan, "manager")
    assert result["policy"]["additive"] and result["total"]["value"]==100000000
    assert {(r["labels"][0],r["share"]) for r in result["rows"]}=={("华东",55),("华北",45)}
    study = call("studies/run",plan,"manager")
    assert study["reconciled"] == -10000000 and len(study["drivers"])==2
    template = dict(title="收退对账",metric=key,time="posted_day",cycle="WEEK",group="region",threshold=10)
    report = call("reports/run",dict(template=template,plan=plan),"manager")
    assert any(line.startswith("分组差额") for line in report["evidence"])
    assert report["result"] == result
    negative = submit(dict(reversed_spec,name="逆向流水",op="SUBTRACT"))
    approve(negative)
    result = call("explore",dict(plan,metric=negative+"@1"),"manager")
    assert result["total"]["value"]==-80000000 and all(r["share"] is None for r in result["rows"])

    directory=call("data",sid="manager")
    model=next(m for m,d in directory["modelDefinitions"].items() if d["name"]=="逐笔结算模型")
    field=next(f for f in directory["modelDefinitions"][model]["fields"] if f["name"]=="逐笔结算比")
    spec=dict(name="逐笔结算均比", aliases=[], meaning="对每笔有效结算比等权平均", unit="倍",
              dataset=model.split("@")[0],version=1, op="AVG",field=field["key"])
    assert inspect(spec)["policy"]["rowRatio"]
    risky=submit(spec)
    approve(risky,409)
    approve(risky,409,acknowledgeRatio=False)
    with sync_playwright() as driver:
        browser=driver.chromium.launch()
        page=browser.new_page(viewport={"width":1450,"height":990})
        page.context.add_cookies([dict(name="STAFFOS_SID",value="reviewer",url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page,"指标中心")
        editor=page.get_by_role("dialog",name="指标定义")
        check=editor.get_by_label("指标口径诊断")
        passed=editor.get_by_role("button",name="批准发布")
        page.get_by_role("row").filter(has_text="流水总额别名").get_by_role("button",name="复核").click()
        expect(check).to_contain_text("已有相同计算口径")
        expect(check).to_contain_text("收退款流水总额")
        editor.get_by_label("复核依据").fill("同口径复用")
        expect(passed).to_be_disabled()
        check.scroll_into_view_if_needed()
        page.screenshot(path="target/metric-duplicate.png", animations="disabled")
        editor.get_by_role("button",name="退回",exact=True).click()
        expect(editor).to_have_count(0)
        page.get_by_role("row").filter(has_text="逐笔结算均比").get_by_role("button",name="复核").click()
        expect(check).to_contain_text("逐行比值")
        editor.get_by_label("复核依据").fill("业务采用逐笔等权，不作为整体比率")
        expect(passed).to_be_disabled()
        editor.get_by_role("checkbox",name="已核实逐行比值",exact=False).check()
        expect(passed).to_be_enabled()
        passed.scroll_into_view_if_needed()
        page.screenshot(path="target/metric-ratio.png", animations="disabled")
        passed.click()
        expect(editor).to_have_count(0)
        browser.close()
    release=next(r for r in call("metrics",sid="manager")["current"] if r["code"]==risky)
    assert "已核实逐行比值" in release["evidence"]
    print("同公式并发审批拦截、逐笔比值复核、分组占比与负合计、查询归因及报告对平通过")
