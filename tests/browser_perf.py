"""压测项目运行期间，按本机模拟网关端口测量两个看板从点击到可见的耗时。"""

import json
import math
from pathlib import Path
import sys
import time
from playwright.sync_api import expect, sync_playwright


def measure(port):
    origin = f"http://127.0.0.1:{port}"
    samples = {"overview": [], "returns": []}
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        for i in range(20):
            page = browser.new_page(viewport={"width": 1440, "height": 900})
            page.set_default_timeout(20000)
            try:
                page.context.add_cookies([dict(name="STAFFOS_SID", value="load" + str(i), url=origin)])
                page.goto(origin + "/apps/analytics/")
                expect(page.locator(".score strong").first).to_be_visible(timeout=25000)
                for name in samples:
                    start = time.perf_counter()
                    if name == "overview":
                        page.get_by_role("button", name="仪表板", exact=True).click()
                        expect(page.locator(".widget .visual svg")).to_have_count(2, timeout=15000)
                        expect(page.locator(".widget .table").first).to_contain_text("华东")
                    else:
                        page.get_by_label("切换仪表板").select_option(value="returns")
                        expect(page.locator(".widget .number")).to_be_visible(timeout=15000)
                        expect(page.locator(".widget .visual svg")).to_have_count(1)
                    page.evaluate("new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(()=>done(true))))")
                    samples[name].append(round(time.perf_counter() - start, 4))
            finally:
                page.context.close()
        browser.close()
    summary = {k: dict(n=len(v), p95=sorted(v)[math.ceil(0.95 * len(v)) - 1], worst=max(v)) for k, v in samples.items()}
    print(summary)
    Path("target/browser-perf.json").write_text(json.dumps(dict(summary=summary, samples=samples), indent=2))


if __name__ == "__main__":
    measure(int(sys.argv[1]))
