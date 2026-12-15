"""按实际的折叠菜单打开页面，兼容门户 iframe 和窄屏。"""
import re
from playwright.sync_api import expect


def navigate(scope, name):
    nav = scope.get_by_role("navigation", name="分析工作台")
    expect(nav).to_be_visible(timeout=15000)
    menu = nav.get_by_role("button", name="切换功能菜单")
    if menu.is_visible() and menu.get_attribute("aria-expanded") == "false":
        menu.click()
    dest = nav.locator(".destination").filter(has_text=re.compile("^" + re.escape(name) + "$"))
    expect(dest).to_have_count(1)
    if not dest.is_visible():
        dest.locator("xpath=ancestor::div[@data-module]").locator(".group").click()
    dest.click()
    expect(dest).to_have_attribute("aria-current", "page")
    if menu.is_visible():
        expect(menu).to_have_attribute("aria-expanded", "false")
