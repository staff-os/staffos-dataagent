"""使用临时进程验证本地演示包，结束后释放端口。"""
import os
import time
import socket
import sys
import subprocess
from pathlib import Path
from urllib.request import urlopen

from playwright.sync_api import expect, sync_playwright


def verify(url):
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        page = browser.new_page(viewport={"width": 1340, "height": 980})
        errors = []
        page.on("pageerror", lambda err: errors.append(str(err)))
        page.goto(url)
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
        page.set_viewport_size({"width": 390, "height": 840})
        page.wait_for_timeout(550)
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        page.screenshot(path="target/mobile.png", full_page=True)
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
