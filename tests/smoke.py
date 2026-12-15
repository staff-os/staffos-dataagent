"""使用临时进程验证本地演示包，结束后释放端口。"""

import os
import re
import time
import socket
import sys
import subprocess
from pathlib import Path
from urllib.request import urlopen

from sidebar import navigate
from playwright.sync_api import expect, sync_playwright


def verify_routes():
    # 本机代理与平台清单分开生效，新增接口时同时校验这两个入口。
    config = Path("deploy/nginx.conf").read_text(encoding="utf8")
    manifest = Path("src/main/resources/META-INF/platform-manifest.yaml").read_text(encoding="utf8")
    route = re.search(r"location ~ (\S+) \{", config).group(1)
    paths = re.findall(r"^\s+url: (\S+)$", manifest, re.M)
    exact = set(re.findall(r"location = (\S+) \{", config))
    assert paths
    for path in paths:
        assert "/api/analytics" + path in exact or re.fullmatch(route, "/api/analytics" + path), path


def verify(url):
    verify_routes()
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        page = browser.new_page(viewport={"width": 1340, "height": 980})
        errors = []
        page.on("pageerror", lambda err: errors.append(str(err)))
        page.goto(url)
        expect(page.locator(".score strong")).to_contain_text("80 万元", timeout=15000)
        expect(page.locator(".verified")).to_have_text("✓ 差额已对平")
        expect(page.locator(".drivers")).to_contain_text("125.0%")
        page.screenshot(path="target/analysis.png", animations="disabled")

        def study_click(name):
            page.get_by_role("button", name=name, exact=True).first.click()

        def ask_inline(text):
            page.get_by_label("分析问题", exact=True).fill(text)
            study_click("提问")

        def verify_source():
            panel = page.get_by_role("dialog", name="核对源数据")
            page.get_by_role("button", name="核对源数据", exact=True).first.click()
            expect(panel.get_by_role("status")).to_contain_text("合计与分组一致", timeout=15000)
            expect(panel.locator(".rule").first).to_be_visible()
            panel.get_by_role("button", name="关闭核对").click()
            expect(panel).not_to_be_visible()

        verify_source()
        study_click("展开指标树")
        tree = page.locator(".metric-tree")
        expect(tree).to_contain_text("-20 万元")
        tree.get_by_label("第二层业务维度").select_option("channel")
        tree.get_by_role("button", name="计算贡献").click()
        expect(tree).to_contain_text("区域 → 渠道")
        tree.get_by_role("button", name="展开全部").click()
        expect(tree).to_contain_text("线上")
        page.screenshot(path="target/metric-tree.png", full_page=True, animations="disabled")
        study_click("收起指标树")
        study_click("拆解业务影响")
        impact = page.locator(".impact")
        expect(impact.locator(".summary")).to_contain_text("-20 万元")
        expect(impact.locator(".evidence")).to_contain_text("华东 / 线上")
        expect(impact.locator(".evidence")).to_contain_text("100 万元")
        impact.get_by_label("归因路径").select_option("channel")
        expect(impact.locator(".evidence")).to_contain_text("线上 / 华东")
        nav = page.get_by_role("navigation", name="分析工作台")
        expect(nav.locator(".group")).to_have_count(6)
        expect(nav.locator(".destination:visible")).to_have_count(3)
        expect(nav.locator(".destination[aria-current]")).to_have_text("深度分析")
        nav.get_by_label("查找功能").fill("数据集管理")
        expect(nav.locator(".destination")).to_have_text("数据模型")
        nav.get_by_label("查找功能").fill("不存在的菜单项")
        expect(nav.get_by_role("status")).to_have_text("没有匹配的功能")
        nav.get_by_label("查找功能").press("Escape")
        study_click("数据接入与建模")
        study_click("置顶数据连接")
        expect(nav.locator(".shortcuts .destination")).to_have_text("数据连接")
        expect(nav.locator(".destination").filter(has_text="数据连接")).to_have_count(1)
        study_click("取消置顶数据连接")
        study_click("@ 选数据")
        page.locator(".choices button").filter(has_text="净销售额").first.click()
        expect(page.locator(".score strong")).to_contain_text("80 万元")
        ask_inline("上周销售额是多少")
        expect(page.locator(".choices")).to_contain_text("需要扣除退款吗")
        navigate(page, "待办")
        page.locator(".entry").filter(has_text="待澄清").first.click()
        page.locator(".choices button").filter(has_text="净销售额").click()
        expect(page.locator(".score strong")).to_contain_text("80 万元")
        study_click("下钻 华东")
        expect(page.locator(".score strong")).to_contain_text("35 万元")
        study_click("只看线上")
        expect(page.locator(".score strong")).to_contain_text("25 万元")
        study_click("是否与促销有关？")
        expect(page.locator(".prompts")).to_contain_text("活动日期")
        ask_inline("每周提醒我")
        preview = page.get_by_role("dialog", name="核对订阅")
        expect(preview).to_contain_text("华东")
        expect(preview).to_contain_text("线上")
        study_click("取消")
        expect(page.locator(".subs")).to_have_count(0)
        study_click("订阅报告")
        study_click("确认订阅")
        expect(page.locator(".subs")).to_contain_text("暂停订阅")
        study_click("暂停订阅")
        expect(page.locator(".subs")).to_contain_text("恢复订阅")
        page.once("dialog", lambda dialog: dialog.accept())
        study_click("取消订阅")
        expect(page.locator(".subs")).to_have_count(0)
        navigate(page, "继续分析")
        page.locator(".entry").filter(has_text="线上").first.click()
        expect(page.locator(".score strong")).to_contain_text("25 万元")
        page.locator(".trace button").first.click()
        expect(page.locator(".score strong")).to_contain_text("80 万元")
        # 先挂起旧问句，切到新分支后才允许返回。
        held = []
        page.route("**/api/analytics/dialog/ask", lambda route: held.append(route), times=1)
        with page.expect_request("**/api/analytics/dialog/ask"):
            ask_inline("只看线上")
        study_click("下钻 华北")
        expect(page.locator(".score strong")).to_contain_text("45 万元")
        held[0].continue_()
        expect(page.get_by_role("button", name="提问", exact=True)).to_be_visible()
        expect(page.locator(".score strong")).to_contain_text("45 万元")
        page.locator(".trace button").filter(has_text="线上").first.click()
        expect(page.locator(".score strong")).to_contain_text("25 万元")
        page.screenshot(path="target/task-branch.png")
        page.get_by_label("步骤反馈").select_option("正确")
        expect(page.locator(".studio")).to_contain_text("已记录本次分析的反馈")
        navigate(page, "数据目录")
        study_click("提交指引")
        page.get_by_label("适用指标").select_option("NET@2")
        page.locator(".guides input[type=file]").set_input_files(
            {"name": "财务口径.md", "mimeType": "text/markdown", "buffer": "净销售额扣除退款".encode()}
        )
        page.get_by_label("候选说明").select_option(index=0)
        study_click("提交指引复核")
        expect(page.locator(".guides article")).to_contain_text("待复核")
        page.locator(".entry").filter(has_text="净销售额").first.click()
        expect(page.locator(".score strong")).to_contain_text("80 万元")
        study_click("交叉查看 渠道")
        expect(page.get_by_role("button", name="带条件追问", exact=True)).to_be_disabled()
        ask_inline("只看线上")
        expect(page.locator(".prompts")).to_contain_text("已保留全部条件")
        navigate(page, "作品")
        expect(page.locator(".hub")).to_contain_text("仪表板")
        navigate(page, "深度分析")
        study_click("下钻 华东")
        expect(page.locator(".score strong")).to_contain_text("35 万元")
        study_click("计算依据")
        expect(page.locator(".lineage")).to_contain_text("REFUND@1")
        page.get_by_label("分析名称").fill("分区拆解")
        study_click("保存路径")
        expect(page.get_by_role("status")).to_contain_text("已保存路径")
        study_click("返回上一步")
        expect(page.locator(".score strong")).to_contain_text("80 万元")
        page.get_by_role("button", name=re.compile("^我的分析（")).click()
        page.locator(".records button").first.click()
        expect(page.locator(".score strong")).to_contain_text("35 万元")
        study_click("组合成仪表板")
        expect(page.get_by_role("dialog").locator(".tile")).to_have_count(2)
        page.get_by_label("仪表板名称").fill("区域与渠道")
        study_click("创建并打开")
        expect(page.locator(".widget")).to_have_count(2, timeout=16000)
        verify_source()
        expect(page.locator(".widget").last).to_contain_text("生效筛选 · 华东")
        page.locator(".widget").last.get_by_role("button", name="生成报告").click()
        expect(page.locator(".paper h3").first).to_contain_text("35000000")
        expect(page.locator(".paper ol").first).to_contain_text("region = 华东")
        verify_source()
        study_click("转为周期模板")
        study_click("生成报告")
        expect(page.locator(".paper h3").first).to_contain_text("35000000")
        study_click("带条件返回深度分析")
        expect(page.locator(".score strong")).to_contain_text("35 万元")
        study_click("带条件追问")
        study_click("只看线上")
        expect(page.locator(".answer h2")).to_contain_text("25,000,000", timeout=15000)
        study_click("进入深度分析")
        expect(page.locator(".score strong")).to_contain_text("25 万元")
        study_click("返回上一步")
        expect(page.locator(".score strong")).to_contain_text("35 万元")
        navigate(page, "销售周报")
        expect(page.locator(".stat").first).to_contain_text("80 万元")
        expect(page.locator(".chart svg")).to_be_visible()
        page.screenshot(path="target/desktop.png", full_page=True, animations="disabled")
        page.locator(".dictionary summary").click()
        expect(page.locator(".dictionary")).to_contain_text("净收款")
        expect(page.locator(".foot")).to_contain_text("demo-20261213")
        page.locator(".dictionary summary").click()
        page.get_by_role("button", name="退款金额按渠道拆分").click()
        expect(page.locator(".detail h2")).to_have_text("渠道明细")
        expect(page.locator(".explanation strong")).to_have_text("增加 5 万元")
        page.get_by_role("button", name="重置").click()
        page.get_by_role("button", name="华东 ↗").click()
        expect(page.locator(".stat").first).to_contain_text("35 万元")
        expect(page.locator(".detail h2")).to_have_text("渠道明细")
        page.get_by_role("button", name="只看线上").click()
        expect(page.locator(".stat").first).to_contain_text("25 万元")
        page.get_by_role("button", name="撤销").click()
        expect(page.locator(".stat").first).to_contain_text("35 万元")
        page.get_by_label("问数", exact=True).fill("上周华北线上净额")
        page.get_by_label("问数", exact=True).press("Enter")
        expect(page.locator(".empty")).to_be_visible()
        page.get_by_role("button", name="清空筛选").click()
        expect(page.locator(".stat").first).to_contain_text("80 万元")
        page.get_by_label("区域", exact=True).select_option(label="华北")
        expect(page.locator(".stat").first).to_contain_text("45 万元")
        page.get_by_label("问数", exact=True).fill("本月订单数")
        page.get_by_label("问数", exact=True).press("Enter")
        expect(page.get_by_role("alert")).to_be_visible()
        page.get_by_role("button", name="重置").click()
        expect(page.get_by_role("alert")).to_have_count(0)
        frame = page

        def click(name):
            frame.get_by_role("button", name=name, exact=True).first.click()

        navigate(page, "数据连接")
        frame.get_by_role("button",name="检查筛选结果（1）").click()
        expect(frame.locator(".health")).to_contain_text("检查完成")
        frame.locator(".health summary").first.click()
        expect(frame.locator(".health details p").first).to_contain_text("个字段")
        click("收起结果")
        click("检查")
        click("测试连接")
        expect(frame.get_by_role("status").first).to_contain_text("连接成功")
        click("关闭")
        navigate(page, "数据模型")
        click("运行质量检查")
        expect(page.locator(".quality-state")).to_contain_text("可见记录")
        expect(page.get_by_role("meter").first).to_be_visible()
        page.locator(".linkage").click()
        page.get_by_placeholder("搜索指标或术语").fill("净额")
        click("依赖关系")
        expect(page.locator(".lineage")).to_contain_text("PAID@1")
        expect(page.locator(".lineage")).to_contain_text("REFUND@1")
        navigate(page, "数据模型")
        click("预览")
        expect(frame.get_by_role("dialog").locator("tbody tr").first).to_be_visible()
        click("关闭")
        navigate(page, "数据权限")
        click("新增数据权限")
        expect(frame.get_by_label("StaffOS 编号")).to_be_visible()
        click("关闭")
        navigate(page, "销售周报")
        navigate(page, "数据连接")
        click("销售分析库")
        page.get_by_label("授权视图").select_option("sales_event_v")
        expect(page.get_by_role("dialog")).to_contain_text("amount_cents")
        click("从此视图建模")
        page.get_by_label("名称", exact=True).fill("订单流水验证")
        page.get_by_label("每行代表什么").fill("一行是一笔入账事件")
        expect(page.get_by_label("region 的名称")).to_have_value("区域")
        click("保存草稿")
        line = page.get_by_role("row").filter(has_text="订单流水验证").first
        line.get_by_role("button", name="编辑").click()
        click("提交复核")
        expect(line).to_contain_text("待复核")
        line.get_by_role("button", name="检查与发布").click()
        click("预检草稿质量")
        expect(page.locator(".preflight")).to_contain_text("拟发布 v1")
        expect(page.locator(".preflight tbody tr").first).to_be_visible()
        click("批准发布")
        line.get_by_role("button", name="订单流水验证").click()
        page.locator(".versions summary").click()
        expect(page.locator(".versions")).to_contain_text("当前只有一个可用版本")
        click("预览所选版本")
        expect(page.get_by_role("dialog")).to_contain_text("已发布 v1")
        click("关闭")
        expect(line.get_by_role("button", name="预览")).to_be_visible()
        navigate(page, "数据连接")
        click("新增数据连接")
        frame.get_by_label("来源类型", exact=True).select_option("CSV")
        frame.get_by_label("名称", exact=True).fill("文件连接验证")
        frame.get_by_label("选择文件").set_input_files(
            {"name": "orders.csv", "mimeType": "text/csv", "buffer": "金额,业务日期\n42,2026-12-09\n".encode()}
        )
        frame.get_by_label("数据区域").select_option("华东")
        frame.get_by_label("数据渠道").select_option("线上")
        click("导入并保存")
        click("文件连接验证")
        frame.get_by_label("授权视图").select_option("imported")
        expect(frame.get_by_role("dialog")).to_contain_text("金额")
        expect(frame.get_by_role("dialog")).to_contain_text("1 行")
        click("从此视图建模")
        page.get_by_label("名称",exact=True).fill("文件物化验收")
        page.get_by_label("每行代表什么").fill("每行一笔")
        click("提交复核")
        row = frame.get_by_role("row").filter(has_text="文件物化验收").first
        row.get_by_role("button",name="检查与发布").click()
        click("批准发布")
        click("文件物化验收")
        click("构建快照")
        expect(frame.locator(".acceleration")).to_contain_text("指标查询使用本人快照")
        click("清除快照")
        expect(frame.locator(".acceleration")).to_contain_text("直接读取源表")
        navigate(page, "销售周报")
        navigate(page, "指标中心")
        frame.get_by_placeholder("搜索指标或术语").fill("净额")
        click("分析")
        expect(frame.locator(".sheet.table tbody tr").first).to_contain_text("80,000,000", timeout=10000)
        click("返回指标列表")
        click("新建指标")
        editor = frame.get_by_role("dialog")
        expect(editor).to_contain_text("业务口径")
        editor.get_by_label("数据模型").select_option("sales@1")
        editor.get_by_label("运算").select_option("MULTIPLY")
        editor.get_by_label("左指标").select_option("PAY_AVG@1")
        editor.get_by_label("右指标").select_option("PAY_COUNT@1")
        expect(editor.get_by_label("指标树预览")).to_contain_text("实收金额")
        expect(editor.get_by_label("指标树预览")).to_contain_text("收款笔数")
        editor.get_by_label("名称", exact=True).fill("量价核对")
        editor.get_by_label("业务口径").fill("笔均乘笔数")
        click("保存草稿")
        frame.get_by_role("row").filter(has_text="量价核对").get_by_role("button",name="版本与编辑").click()
        editor.get_by_label("试算维度").select_option("region")
        click("试算已保存口径")
        expect(editor.locator(".trial")).to_contain_text("90,000,000")
        expect(editor.locator(".trial")).to_contain_text("首次发布")
        click("关闭")
        navigate(page, "销售周报")
        navigate(page, "智能问数")
        click("上周净销售额按区域拆分")
        expect(frame.locator(".answer h2")).to_contain_text("80,000,000", timeout=20000)
        verify_source()
        expect(frame.locator(".visual svg")).to_be_visible()
        click("只看线上")
        expect(frame.locator(".answer h2")).to_contain_text("净销售额", timeout=20000)
        expect(frame.locator(".answer p").first).to_contain_text("线上")
        click("正确")
        expect(frame.get_by_role("button", name="正确", exact=True)).to_have_attribute("aria-pressed", "true")
        frame.locator(".lesson summary").click()
        frame.get_by_label("业务说法").fill("结算贡献额")
        frame.get_by_label("业务解释").fill("已扣除退款的收款金额")
        click("提交学习建议")
        expect(frame.locator(".lesson")).to_contain_text("已提交复核")
        click("进入深度分析")
        expect(frame.locator(".filters")).to_contain_text("线上")
        expect(frame.locator(".score strong")).to_be_visible()
        navigate(page, "销售周报")
        navigate(page, "仪表板")
        expect(frame.locator(".widget")).to_have_count(3, timeout=15000)
        expect(frame.locator(".widget .table").first).to_contain_text("华东")
        frame.locator(".link select").first.select_option(label="华东")
        expect(frame.locator(".widget .table").first).not_to_contain_text("华北")
        click("清除联动")
        expect(frame.locator(".widget .table").first).to_contain_text("华北")
        click("大屏")
        click("退出大屏")
        click("复制设计")
        expect(frame.get_by_label("仪表板名称")).to_be_visible()
        frame.get_by_label("仪表板名称").fill("拖拽验收")
        frame.locator(".chips span").filter(has_text="渠道").drag_to(frame.locator(".drop").last)
        expect(frame.locator(".drop select").last).to_have_value("channel")
        click("自由画布")
        canvas = frame.locator(".composer")
        expect(canvas.locator(".handle")).to_have_count(3)
        width = canvas.get_by_label("宽度",exact=True)
        expect(width).to_have_value("12")
        handle = canvas.locator(".handle").first
        handle.press("Shift+ArrowLeft")
        expect(width).to_have_value("11")
        click("撤销布局")
        expect(width).to_have_value("12")
        click("重做布局")
        expect(width).to_have_value("11")
        handle.scroll_into_view_if_needed()
        pos = handle.bounding_box()
        cell = canvas.locator(".surface").bounding_box()["width"]/24
        page.mouse.move(pos["x"]+50,pos["y"]+15)
        page.mouse.down()
        page.mouse.move(pos["x"]+50+cell,pos["y"]+15,steps=5)
        page.mouse.up()
        expect(canvas.get_by_label("横坐标")).to_have_value("1")
        handle.press("ArrowRight")
        expect(canvas.get_by_role("alert")).to_contain_text("占用")
        click("锁定位置")
        expect(width).to_be_disabled()
        click("解锁位置")
        canvas.get_by_placeholder("指标口径或阅读提示").fill("按入账日期核对")
        click("预览数据")
        expect(canvas.locator(".visual svg").first).to_be_visible(timeout=16000)
        click("保存仪表板")
        expect(frame.locator(".positioned .caption").first).to_have_text("按入账日期核对")
        expect(frame.locator("h1")).to_have_text("拖拽验收")
        expect(frame.locator(".widget")).to_have_count(3)
        navigate(page, "项目空间")
        click("新建项目")
        expect(frame.get_by_label("项目名称")).to_be_visible()
        frame.get_by_label("项目名称").fill("自助验收")
        click("保存项目")
        expect(frame.get_by_label("当前项目")).to_contain_text("自助验收")
        click("收藏")
        click("我的收藏")
        expect(frame.locator(".projects").last).to_contain_text("拖拽验收")
        navigate(page, "销售周报")
        navigate(page, "智能报告")
        click("生成报告")
        expect(frame.locator(".paper h3").first).to_contain_text("80000000", timeout=15000)
        expect(frame.locator(".paper .table").first).to_be_visible()
        import zipfile

        for label, ext, part in [("Word", "docx", "word/document.xml"), ("Excel", "xlsx", "xl/workbook.xml")]:
            with page.expect_download() as item:
                click(label)
            filename = "target/report." + ext
            item.value.save_as(filename)
            with zipfile.ZipFile(filename) as z:
                assert part in z.namelist()
        page.pdf(path="target/report.pdf", format="A4")
        click("订阅报告")
        click("确认订阅")
        click("暂停订阅")
        expect(frame.get_by_role("button", name="恢复订阅").first).to_be_visible()
        navigate(page, "销售周报")
        navigate(page, "运行管理")
        expect(frame.locator(".options")).to_contain_text("本地规则")
        navigate(page, "指标中心")
        frame.get_by_placeholder("搜索指标或术语").fill("净额")
        click("分析")
        click("后台查询")
        expect(frame.get_by_role("status")).to_contain_text("已完成", timeout=15000)
        page.set_viewport_size({"width": 390, "height": 840})
        nav.get_by_label("切换功能菜单").click()
        expect(nav.locator(".group")).to_have_count(6)
        page.screenshot(path="target/mobile-nav.png",animations="disabled")
        nav.get_by_label("切换功能菜单").click()
        for section in [
            "深度分析",
            "继续分析",
            "作品",
            "数据目录",
            "待办",
            "智能问数",
            "仪表板",
            "项目空间",
            "智能报告",
            "指标中心",
            "数据模型",
            "数据连接",
            "数据权限",
            "运行管理",
            "销售周报",
        ]:
            navigate(page, section)
            if section == "仪表板":
                expect(page.locator(".widget .visual svg").first).to_be_visible()
                expect(page.locator(".widget .table").first).to_contain_text("华东")
            elif section == "销售周报":
                expect(page.locator(".stat").first).to_contain_text("80 万元")
            else:
                expect(page.locator("h1")).to_have_text(section)
            expect(page.locator('main[aria-busy="true"]')).to_have_count(0)
            page.evaluate("new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(()=>done(true))))")
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth"), section
            if section == "深度分析":
                expect(page.locator(".score strong")).to_be_in_viewport()
                page.screenshot(path="target/mobile-analysis.png",animations="disabled")
                page.get_by_role("button",name=re.compile("调整条件")).click()
                expect(page.locator(".querybar")).to_be_visible()
                click("分析操作")
                expect(page.get_by_role("button",name="组合成仪表板")).to_be_visible()
            if section in ("仪表板", "销售周报"):
                name = "mobile-board" if section == "仪表板" else "mobile"
                page.screenshot(path="target/" + name + ".png", full_page=True, animations="disabled")
        # 模拟可见范围收窄，历史置顶和功能搜索都不能恢复管理入口。
        limited = browser.new_page()
        limited.add_init_script("localStorage.setItem('analytics.shortcuts','sources,operations')")
        def scoped_catalog(route):
            response = route.fetch()
            data = response.json()
            for flag in ("manageData","manageAccess","dataCenter","operations","metricsCenter","dialog","studies","spaces","reports"):
                data[flag] = False
            data["actions"] = [a for a in data["actions"] if a.startswith("board:")]
            route.fulfill(response=response,json=data)
        limited.route("**/catalog?workspace=true", scoped_catalog)
        limited.goto(url)
        allowed = limited.get_by_role("navigation",name="分析工作台")
        expect(allowed.locator(".group")).to_have_count(2)
        expect(allowed.locator(".shortcuts")).to_have_count(0)
        allowed.get_by_label("查找功能").fill("数据源")
        expect(allowed.get_by_role("status")).to_have_text("没有匹配的功能")
        expect(allowed.locator(".destination")).to_have_count(0)
        limited.close()
        assert not errors, errors
        browser.close()


def main():
    if len(sys.argv) == 2:
        verify(sys.argv[1])
        print("Compose 页面验证通过")
        return
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    java = str(Path(os.environ["JAVA_HOME"]) / "bin" / "java") if "JAVA_HOME" in os.environ else "java"
    jar = Path("target/standalone/staffos-dataagent.jar")
    url = f"http://127.0.0.1:{port}/"
    with open("target/smoke.log", "w", encoding="utf8") as log:
        proc = subprocess.Popen([java, "-jar", str(jar), f"--server.port={port}"], stdout=log, stderr=log)
        try:
            for _ in range(60):
                if proc.poll() is not None:
                    raise RuntimeError("服务启动失败，详见 target/smoke.log")
                try:
                    with urlopen(url, timeout=1) as response:
                        if response.status == 200:
                            break
                except OSError:
                    time.sleep(0.25)
            else:
                raise TimeoutError("未能加载演示页")
            verify(url)
            print("页面验证通过")
        finally:
            proc.terminate()
            proc.wait(timeout=10)


if __name__ == "__main__":
    main()
