"""使用集成库的主表和追加表，核对计算列、审批、指标、权限和血缘。"""

from playwright.sync_api import expect


def verify_calculations(call, manage, dataset, sources):
    doubled, net, base, ratio, month, label, compound = [f"calc_{i:012x}" for i in range(1, 8)]
    when = dict(mode="ALL", groups=[dict(mode="ALL", terms=[
        dict(key=net, op="GE", values=["10"]), dict(key="code", op="IN", values=["A", "B"])
    ])])
    formulas = [
        dict(key=doubled, name="双份金额", op="MULTIPLY", left="pay", constant="2"),
        dict(key=net, name="结算金额", op="SUBTRACT", left=doubled, constant="10"),
        dict(key=base, name="扣减后基数", op="SUBTRACT", left="pay", constant="4"),
        dict(key=ratio, name="逐笔结算比", op="DIVIDE", left=net, right=base),
        dict(key=month, name="入账月份", op="MONTH", left="stamp"),
        dict(key=label, name="订单分层", op="CASE", condition=when, yes="重点", no="常规"),
        dict(key=compound, name="月度标记", op="CONCAT", left=month, right=label, constant=" / "),
    ]
    fields = [dict(key=f["key"], name=f["name"], role="MEASURE" if i<4 else "DIMENSION",
                   type="DECIMAL" if i<4 else "VARCHAR") for i, f in enumerate(formulas)]
    plan = dict(dataset["preparation"], calculations=formulas)
    model = dict(dataset, name="逐笔结算模型", preparation=plan, fields=dataset["fields"]+fields)
    for bad in [dict(formulas[0], left=net), dict(formulas[0], left="region"),
                dict(formulas[0], left="unknown"), dict(formulas[0], op="DIVIDE", constant="0")]:
        manage("previewPreparation", 400, dataset=dict(model, preparation=dict(plan, calculations=[bad]+formulas[1:])))
    manage("submit", 400, dataset=dict(model, fields=model["fields"][:-1]))
    manage("submit", 400, dataset=dict(model, fields=model["fields"][:-1]+[dict(fields[-1], type="DECIMAL")]))
    manage("submit", 400, dataset=dict(model, preparation=dict(plan, steps=plan["steps"]+[dict(key=doubled, op="ABS")])))
    preview = manage("previewPreparation", dataset=model)
    assert preview["counts"]["zeroDivisors"] == [0,0,0,1,0,0,0]
    rows = preview["preview"]["rows"]
    assert sorted(float(r[net]) for r in rows) == [-2, 0, 14, 50]
    assert next(r for r in rows if r["code"]=="C").get(ratio) is None
    assert sum(r[compound]=="2026-02 / 重点" for r in rows)==2
    # 计算列既能筛选又能作为去重键，保留每个分层中结算金额最大的一行。
    grouped = dict(plan, keys=[label], orderBy=net)
    g = manage("previewPreparation", dataset=dict(model, preparation=grouped))
    assert sorted(float(r[net]) for r in g["preview"]["rows"]) == [-2, 0, 50]
    selected = dict(mode="ALL", groups=[dict(mode="ALL", terms=[dict(key=label, op="EQ", values=["重点"])])])
    result = manage("previewPreparation", dataset=dict(model, preparation=dict(plan, filter=selected)))
    assert sorted(float(r[net]) for r in result["preview"]["rows"]) == [14, 50]
    saved = manage("submit", dataset=model)
    ref = dict(id=saved["id"], version=1)
    call("data/publish", dict(action="approve", id=ref["id"], revision=1), "reviewer")
    metric = dict(name="订单结算总额", aliases=[], meaning="双份订单金额减去十元手续费", unit="元",
                  dataset=ref["id"], version=1, op="SUM", field=net)
    draft = call("metrics/edit", dict(action="submit", revision=0, spec=metric), "manager")
    call("metrics/review", dict(id=draft["id"], revision=1, approve=True, evidence="核对逐行结算"), "reviewer")
    query = dict(metric=draft["id"]+"@1", groups=[label], filters={})
    for snapshot in (False, True):
        if snapshot:
            assert call("data/accelerate", dict(action="refresh", **ref), "manager")["rows"]==4
        totals = call("explore", query, "manager")
        assert totals["total"]["value"]==62 and len(totals["rows"])==2, totals
    for key in ["stock","retail"]:
        manage("diagnose", id=sources[key], revision=1)
    inventory = manage("inventory")
    for source, view, field in [("stock","raw_sales_v","pay"), ("retail","backfill_v","amount")]:
        table = next(v for v in inventory["views"] if v["source"]==sources[source] and v["view"]==view)
        uses = next(c for c in table["columns"] if c["name"]==field)["uses"]
        assert any("计算 · 结算金额" in u["purpose"] and "订单结算总额 v1" in u["metrics"] for u in uses), uses
    print("计算字段的前向引用、精度、分母为零、条件分类、计算键去重、指标物化及追加表血缘通过")
    return ref, net, label, query


def verify_projection(call, ref, net, label, query):
    records = call("data/preview", ref, "member")["rows"]
    assert len(records)==3 and all(list(r)==[net] for r in records)
    assert sorted(float(r[net]) for r in records)==[-2,14,50]
    assert call("explore", dict(query, groups=[]), "member")["total"]["value"]==62
    call("explore", query, "member", 400)
    call("explore", dict(query, groups=[], filters={label:"重点"}), "member", 400)
    assert "双份金额" not in str(call("data", sid="member"))


def verify_formula_editor(page, editor):
    editor.get_by_role("button", name="添加计算字段").click()
    editor.get_by_label("计算名称 1").fill("逐笔扣减")
    editor.get_by_label("计算方式 1").select_option("DIVIDE")
    editor.get_by_label("计算来源 1").select_option("pay")
    editor.get_by_label("计算常量 1").fill("0")
    preview = editor.get_by_role("button", name="预览处理结果")
    expect(preview).to_be_disabled()
    expect(editor).to_contain_text("用于除法的常量不能为零")
    editor.get_by_label("计算方式 1").select_option("SUBTRACT")
    editor.get_by_label("计算常量 1").fill("4")
    editor.get_by_role("button", name="添加计算字段").click()
    editor.get_by_label("计算名称 2").fill("逐笔比率")
    editor.get_by_label("计算方式 2").select_option("DIVIDE")
    editor.get_by_label("第二项类型 2").select_option("field")
    editor.get_by_label("另一字段 2").select_option(label="逐笔扣减")
    preview.click()
    stats = editor.get_by_label("处理结果")
    expect(stats).to_contain_text("逐笔比率 1 行", timeout=15000)
    editor.locator(".formula .summary").first.click()
    expect(editor.get_by_role("button", name="移除计算字段")).to_be_disabled()
    editor.get_by_label("计算常量 1").fill("3")
    expect(stats).to_have_count(0)
    editor.get_by_role("button", name="添加计算字段").click()
    editor.get_by_label("计算名称 3").fill("销售级别")
    editor.get_by_label("计算方式 3").select_option("CASE")
    editor.get_by_role("button", name="添加分组条件").click()
    editor.get_by_label("筛选字段 1-1").select_option("pay")
    editor.get_by_label("筛选操作 1-1").select_option("GE")
    editor.get_by_label("筛选值 1-1-1").fill("10")
    editor.get_by_label("符合条件", exact=True).fill("重点")
    editor.get_by_label("否则", exact=True).fill("常规")
    preview.click()
    expect(stats).to_contain_text("重点", timeout=15000)
    expect(stats).to_contain_text("常规")
    expect(stats).not_to_contain_text("除数为零")
    editor.locator(".calculations").scroll_into_view_if_needed()
    page.screenshot(path="target/calculated.png", animations="disabled")
    editor.get_by_role("button", name="移除计算字段").click()
    expect(stats).to_have_count(0)
    page.get_by_role("dialog").get_by_role("button", name="关闭", exact=True).click()
    row = page.get_by_role("row").filter(has_text="逐笔结算模型").first
    row.get_by_role("button", name="编辑", exact=True).click()
    expect(editor.locator(".formula")).to_have_count(7, timeout=15000)
    expect(editor.locator(".formula").nth(1)).to_contain_text("双份金额 − 10")
    preview.click()
    expect(stats).to_contain_text("2026-02 / 重点", timeout=15000)
    drawer = page.get_by_role("dialog")
    nav = drawer.get_by_role("navigation", name="模型编辑步骤")
    for title in ["来源与关联", "业务字段", "数据准备", "核对与提交"]:
        nav.get_by_role("button", name=title).click()
    expect(drawer.get_by_role("button", name="提交复核")).to_be_enabled()
    for size in [dict(width=1450,height=1000), dict(width=390,height=844)]:
        page.set_viewport_size(size)
        nav.get_by_role("button", name="数据准备").click()
        assert drawer.evaluate("node=>node.scrollWidth<=node.clientWidth+1"), drawer.evaluate(
            "node=>[node.scrollWidth,node.clientWidth,...[...node.querySelectorAll('*')].filter(e=>e.offsetWidth>node.clientWidth).slice(0,10).map(e=>[e.tagName, e.className, e.clientWidth])]")
    page.set_viewport_size(dict(width=1450,height=1000))
    drawer.get_by_role("button", name="关闭", exact=True).click()
    row.get_by_role("button", name="逐笔结算模型", exact=True).click()
    graph=page.locator(".model-map")
    graph.get_by_label("追踪输出字段").select_option("calc_000000000002")
    expect(graph).to_contain_text("raw_sales_v.pay")
    expect(graph).to_contain_text("backfill_v.amount")
    expect(graph).to_contain_text("双份金额 − 10")
    graph.get_by_label("追踪输出字段").select_option("pay")
    expect(graph).to_contain_text("双份金额 → 结算金额 → 订单结算总额 v1")
    graph.scroll_into_view_if_needed()
    page.screenshot(path="target/calculated-origin.png", animations="disabled")
    print("浏览器新增、二次引用、条件分组、删除保护、预览、已有公式回显、窄屏和计算血缘通过")
