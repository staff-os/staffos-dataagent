"""使用已授权的验收会话测试 StaffOS 门户，最后注销本次会话。"""

import os
import re
from pathlib import Path

from sidebar import navigate
from playwright.sync_api import expect, sync_playwright


def verify(page, origin):
    failures = []
    page.on("pageerror", lambda error: failures.append(str(error)))
    page.goto(origin + "/")
    card = page.locator('.products a[href="/workspace/analytics"]')
    expect(card).to_contain_text("DataAgent", timeout=15000)
    card.click()
    frame = page.frame_locator('iframe[src="/apps/analytics/"]')
    expect(frame.locator(".score strong")).to_contain_text("96 万元", timeout=18000)
    expect(frame.locator(".verified")).to_be_visible()
    Path("target").mkdir(exist_ok=True)
    page.screenshot(path="target/portal-analysis.png", animations="disabled")
    frame.get_by_role("button", name="下钻 华东", exact=True).click()
    expect(frame.locator(".score strong")).to_contain_text("44 万元")
    frame.get_by_role("button", name="组合成仪表板", exact=True).click()
    expect(frame.get_by_role("dialog").locator(".tile")).to_have_count(2)
    frame.get_by_role("button", name="关闭", exact=True).click()
    frame.get_by_role("button", name="生成分析报告", exact=True).click()
    expect(frame.locator(".paper h3").first).to_contain_text("44000000")
    expect(frame.locator(".paper ol").first).to_contain_text("region = 华东")
    frame.get_by_role("button", name="带条件返回深度分析", exact=True).click()
    frame.get_by_role("button", name="带条件追问", exact=True).click()
    frame.get_by_role("button", name="只看线上", exact=True).click()
    expect(frame.locator(".answer h2")).to_contain_text("32,000,000", timeout=20000)
    navigate(frame, "销售周报")
    expect(frame.locator(".sample")).to_have_text("验收样本", timeout=15000)
    expect(frame.locator(".stat").first).to_contain_text("96 万元")
    expect(frame.locator(".examples")).to_contain_text("大模型问数")
    expect(frame.locator("header")).to_have_count(0)
    expect(page).to_have_title(re.compile("销售周报"))
    expect(frame.locator(".chart svg")).to_be_visible()
    Path("target").mkdir(exist_ok=True)
    page.screenshot(path="target/staffos-portal.png", animations="disabled")
    frame.get_by_role("button", name="华东 ↗").click()
    expect(frame.locator(".stat").first).to_contain_text("44 万元")
    box = frame.get_by_label("问数", exact=True)
    box.fill("保持地区不变，把范围缩到网上成交的那部分")
    with page.expect_response("**/api/analytics/questions") as reply:
        box.press("Enter")
    assert reply.value.status == 200, reply.value.status
    expect(frame.locator(".stat").first).to_contain_text("32 万元")
    expect(frame.get_by_label("区域", exact=True)).to_have_value("华东")
    expect(frame.get_by_label("渠道", exact=True)).to_have_value("线上")

    def click(name):
        frame.get_by_role("button", name=name, exact=True).first.click()

    navigate(frame, "数据连接")
    click("检查")
    click("测试连接")
    expect(frame.get_by_role("status").first).to_contain_text("连接成功")
    click("关闭")
    navigate(frame, "数据模型")
    click("运行质量检查")
    expect(frame.locator(".quality-state")).to_contain_text("可见记录")
    click("预览")
    expect(frame.get_by_role("dialog").locator("tbody tr").first).to_be_visible()
    click("关闭")
    navigate(frame, "数据权限")
    click("新增数据权限")
    expect(frame.get_by_label("StaffOS 编号")).to_be_visible()
    click("关闭")
    navigate(frame, "销售周报")
    navigate(frame, "指标中心")
    frame.get_by_placeholder("搜索指标或术语").fill("净额")
    click("分析")
    expect(frame.locator(".sheet.table tbody tr").first).to_contain_text("96,000,000", timeout=10000)
    click("返回指标列表")
    click("新建指标")
    expect(frame.get_by_role("dialog")).to_contain_text("业务口径")
    click("关闭")
    navigate(frame, "销售周报")
    navigate(frame, "智能问数")
    click("上周净销售额按区域拆分")
    expect(frame.locator(".answer h2")).to_contain_text("96,000,000", timeout=20000)
    expect(frame.locator(".visual svg")).to_be_visible()
    click("只看线上")
    expect(frame.locator(".answer h2")).to_contain_text("净销售额", timeout=20000)
    expect(frame.locator(".answer p").first).to_contain_text("线上")
    navigate(frame, "销售周报")
    navigate(frame, "仪表板")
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
    click("取消")
    navigate(frame, "销售周报")
    navigate(frame, "项目空间")
    click("新建项目")
    expect(frame.get_by_label("项目名称")).to_be_visible()
    click("关闭")
    navigate(frame, "销售周报")
    navigate(frame, "智能报告")
    click("生成报告")
    expect(frame.locator(".paper h3").first).to_contain_text("96000000", timeout=15000)
    expect(frame.locator(".paper .table").first).to_be_visible()
    navigate(frame, "销售周报")
    navigate(frame, "运行管理")
    expect(frame.locator(".options")).to_contain_text("qwen3")
    navigate(frame, "指标中心")
    frame.get_by_placeholder("搜索指标或术语").fill("净额")
    click("分析")
    click("后台查询")
    expect(frame.get_by_role("status")).to_contain_text("已完成", timeout=15000)
    navigate(frame, "销售周报")
    other = page.locator('a[href="/workspace/dataclassify"]')
    if other.count():
        other.first.click()
        expect(page.locator('iframe[src="/apps/dataclassify/"]')).to_be_visible()
        expect(page).not_to_have_title(re.compile("销售周报"))
        page.locator('a[href="/workspace/analytics"]').first.click()
        navigate(frame, "销售周报")
        expect(frame.locator(".stat").first).to_contain_text("96 万元", timeout=15000)
        expect(page).to_have_title(re.compile("销售周报"))
        print("跨产品切换通过")
    page.reload()
    expect(frame.locator(".score strong")).to_contain_text("96 万元", timeout=18000)
    expect(page).to_have_title(re.compile("深度分析"))
    assert not failures, failures
    print("门户入口、标题同步、指标、下钻、Qwen3 追问与刷新通过")


def run(origin, session, args=None):
    with sync_playwright() as driver:
        browser = driver.chromium.launch(args=args or [])
        page = browser.new_page(viewport={"width": 1440, "height": 1080})
        page.context.add_cookies([dict(name="STAFFOS_SID", value=session, url=origin, httpOnly=True)])
        try:
            verify(page, origin)
        finally:
            page.goto(origin + "/")
            status = page.evaluate("""async () => {
                await fetch('/auth/logout', {method:'POST'})
                return (await fetch('/api/analytics/catalog')).status
            }""")
            browser.close()
        assert status == 401, status
        print("退出后重新请求目录被拒绝")


if __name__ == "__main__":
    run(os.environ["STAFFOS_ORIGIN"].rstrip("/"), os.environ["STAFFOS_TEST_SESSION"])
