"""在临时隔离项目中从看板链接同时进入。计时包含应用加载与绘制，不包含输入登录凭据。"""

import argparse
import asyncio
import json
import math
from pathlib import Path
import tempfile
import time
from urllib.request import Request, urlopen

from playwright.async_api import async_playwright, expect

from benchmark import seed
from integration import integration


async def show(page, url, board):
    start = time.perf_counter()
    await page.goto(url + "/apps/analytics/#board=" + board, wait_until="domcontentloaded", timeout=45000)
    if board == "overview":
        await expect(page.locator(".widget .visual svg")).to_have_count(2, timeout=45000)
        await expect(page.locator(".widget .table").first).to_contain_text("华东", timeout=20000)
    else:
        await expect(page.locator(".widget .number")).to_be_visible(timeout=45000)
        await expect(page.locator(".widget .visual svg")).to_have_count(1, timeout=20000)
    await page.evaluate("new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(()=>done(true))))")
    return round(time.perf_counter() - start, 4)


async def wave(url, board):
    async with async_playwright() as pw:
        browser = await pw.chromium.launch()
        try:
            async def prepare(i):
                context = await browser.new_context(viewport={"width": 1440, "height": 900})
                await context.add_cookies([dict(name="STAFFOS_SID", value="load" + str(i), url=url)])
                return await context.new_page()

            pages = await asyncio.gather(*(prepare(i) for i in range(20)))
            times = await asyncio.gather(*(show(page, url, board) for page in pages))
            await pages[0].screenshot(path="target/board-" + board + ".png", animations="disabled")
            return times
        finally:
            await browser.close()


def measure(url, sql, board, rollup):
    seed(sql, rollup)
    samples = asyncio.run(wave(url, board))
    request = Request(url + "/api/analytics/operations", headers={
        "Origin": url, "Cookie": "STAFFOS_SID=manager", "X-Analytics-Request": "1",
    })
    with urlopen(request, timeout=20) as response:
        cache = json.load(response)["cache"]
    report = {"users": len(samples), "board": board, "rollup": rollup, "events": 1000000,
              "p95": sorted(samples)[math.ceil(len(samples) * 0.95) - 1], "worst": max(samples),
              "cache": cache, "samples": samples}
    print(report)
    suffix = "-rollup" if rollup else "-detail"
    Path("target/board-" + board + suffix + ".json").write_text(json.dumps(report, indent=2))
    assert len(samples) == 20 and cache["entries"] >= 60
    if not rollup:
        assert cache["windows"] == 20 and cache["scans"] == 20 and cache["reused"] == 40


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("board", choices=["overview", "returns"])
    parser.add_argument("--rollup", action="store_true")
    opts = parser.parse_args()
    with tempfile.TemporaryDirectory(dir=Path("target").resolve()) as tmp:
        integration(tmp, lambda origin, sql: measure(origin, sql, opts.board, opts.rollup), opts.rollup)
