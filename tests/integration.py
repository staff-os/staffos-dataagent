"""在独立 Compose 项目测试 StaffOS 模式。只使用合成数据和临时口令。"""
import json
import secrets
import shutil
import socket
import subprocess
import tempfile
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from playwright.sync_api import expect, sync_playwright


def verify(origin):
    def call(path, payload=None, sid="analyst", expected=200, origin_header=origin):
        headers = {"Content-Type": "application/json", "X-Analytics-Request": "1", "Origin": origin_header}
        if sid:
            headers["Cookie"] = "irrelevant=1; STAFFOS_SID=" + sid
        body = None if payload is None else json.dumps(payload).encode()
        req = Request(origin + "/api/analytics/" + path, data=body, headers=headers)
        try:
            with urlopen(req, timeout=30) as response:
                assert response.status == expected, (path, response.status, expected)
                return json.load(response)
        except HTTPError as exc:
            assert exc.code == expected, (path, exc.code, expected, exc.read())

    for sid in ("", "expired", "change", "mismatch"):
        call("catalog", sid=sid, expected=401)
    for sid in ("hidden", "missing", "unassigned"):
        call("catalog", sid=sid, expected=403)
    info = call("catalog")
    assert info["regions"] == ["华东"] and info["planner"] == "llm"
    assert [m["code"] for m in info["metrics"]] == ["NET"]
    plan = dict(metric="NET", groupBy="REGION", region=None, channel=None)
    base = dict(plan=plan, snapshot=info["snapshot"])
    call("queries", base, origin_header="https://wrong.invalid", expected=403)
    call("queries", dict(base, tenantId=2), expected=400)
    call("queries", dict(base, plan=dict(plan, region="华北")), expected=403)
    call("queries", dict(base, plan=dict(plan, metric="PAID")), expected=403)
    call("queries", dict(base, snapshot=dict(info["snapshot"], batch="other")), expected=409)
    call("queries", dict(base, snapshot=dict(info["snapshot"], context="stale")), expected=409)
    call("queries", base, "viewer", 403)
    call("questions", dict(base, question="问数"), "viewer", 403)
    call("dashboards/sales/render", base, "viewer", 400)
    assert call("dashboards/sales/render", {}, "viewer")["total"]["current"] == {"NET": 35000000}
    result = call("queries", base)
    assert result["metric"]["code"] == "NET" and result["metric"]["version"] == 2
    assert result["total"]["previous"] == {"NET": 60000000}
    assert result["total"]["current"] == {"NET": 35000000}
    assert result["rows"][0]["label"] == "华东"
    assert call("questions", dict(base, question="仅电商"))["total"]["current"] == {"NET": 25000000}
    for word, status in [("非法", 400), ("越界", 403), ("隐藏", 403), ("歧义", 400), ("离线", 502), ("截断", 502)]:
        call("questions", dict(base, question=word), expected=status)
    call("questions", dict(base, question="撤权"), "revoke", 401)
    call("api/analytics/demo/query", base | {"question": "退款"}, expected=400)
    call("api/analytics/demo/query", {"plan": plan}, expected=404)
    with sync_playwright() as driver:
        browser = driver.chromium.launch()
        page = browser.new_page()
        page.context.add_cookies([dict(name="STAFFOS_SID", value="analyst", url=origin)])
        page.goto(origin + "/apps/analytics/")
        expect(page.locator(".stat")).to_have_count(1)
        expect(page.locator(".stat")).to_contain_text("35 万元")
        expect(page.locator(".examples")).to_contain_text("大模型问数")
        page.get_by_label("问数", exact=True).fill("仅电商")
        page.get_by_label("问数", exact=True).press("Enter")
        expect(page.locator(".stat")).to_contain_text("25 万元")
        page.context.clear_cookies()
        page.get_by_role("button", name="重置").click()
        expect(page.get_by_role("alert")).to_contain_text("登录已过期")
        expect(page.locator(".stat")).to_have_count(0)
        browser.close()
    print("会话、权限、批次、指标、模型协议及浏览器验证通过")
    return call


def integration(directory):
    root = Path(directory).relative_to(Path.cwd()).as_posix()
    docker = ["docker"] if shutil.which("docker") else ["wsl", "-d", "Ubuntu-24.04", "--", "docker"]
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    origin = f"http://127.0.0.1:{port}"
    password = secrets.token_hex(16)
    policy = json.loads(Path("deploy/policy.example.json").read_text(encoding="utf8"))
    policy[0]["metrics"] = ["NET"]
    Path(directory, "policy.json").write_text(json.dumps(policy), encoding="utf8")
    Path(directory, "api.env").write_text(f"""DATAAGENT_GATEWAY=http://fixture:8080
DATAAGENT_ORIGIN={origin}
DATAAGENT_URL=jdbc:postgresql://warehouse:5432/postgres
DATAAGENT_USERNAME=reader
DATAAGENT_PASSWORD={password}
DATAAGENT_ENDPOINT=http://fixture:8080/v1/chat/completions
DATAAGENT_MODEL=fixture-model
DATAAGENT_THINKING_DISABLED=true
""", encoding="utf8")
    Path(directory, "test.env").write_text(f"""FIXTURE_PORT={port}
FIXTURE_PASSWORD={secrets.token_hex(16)}
DATAAGENT_CONFIG=./{root}/api.env
DATAAGENT_POLICY_FILE=./{root}/policy.json
""", encoding="utf8")
    args = docker + ["compose", "-p", "da-test-" + secrets.token_hex(5)]
    if Path(".env").exists():
        args.extend(["--env-file", ".env"])
    args.extend(["--env-file", root + "/test.env", "-f", "compose.yaml", "-f", "deploy/staffos.yaml", "-f", "tests/isolated.yaml"])

    def compose(*command, **opts):
        return subprocess.run(args + list(command), check=True, **opts)

    def sql(script):
        compose("exec", "-T", "warehouse", "psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres", input=script.encode())

    compose("config", "--quiet")
    try:
        compose("up", "-d", "--wait", "warehouse")
        seed = Path("src/main/resources/db/migration/V1__demo_ledger.sql").read_text(encoding="utf8")
        sql(seed + f"""
        CREATE ROLE reader LOGIN PASSWORD '{password}';
        CREATE TABLE batches AS SELECT 1::bigint AS tenant_id, 'pg-test' AS batch_id,
            date_trunc('week', now() AT TIME ZONE 'Asia/Shanghai')::date AS monday, TRUE AS complete;
        CREATE VIEW sales_batch_v AS SELECT tenant_id,batch_id,monday-14 AS start_day,monday AS end_exclusive,complete FROM batches;
        CREATE VIEW sales_event_v AS SELECT e.tenant_id, s.batch_id,
            b.monday + (e.posted_day - DATE '2026-12-14') AS posted_day, region, channel, kind, cents AS amount_cents, state
            FROM sales_event e CROSS JOIN batches b CROSS JOIN (VALUES ('pg-test'),('other')) AS s(batch_id);
        GRANT SELECT ON sales_batch_v,sales_event_v TO reader;
        """)
        compose("up", "-d", "--build", "--wait")
        compose("exec", "-T", "analytics-api", "curl", "-fsS", "http://127.0.0.1:21120/.well-known/staffos-manifest.yaml",
                stdout=subprocess.PIPE).stdout.decode().index("key: analytics")
        call = verify(origin)
        sql("INSERT INTO batches SELECT * FROM batches;")
        call("catalog", expected=409)
        sql("UPDATE batches SET complete=FALSE;")
        call("catalog", expected=409)
        print("缺失完整批次时正确拒绝查询")
    except Exception:
        compose("logs", "--tail=15", "fixture", "analytics-api")
        raise
    finally:
        compose("down", "--volumes")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir=Path.cwd() / "target") as temp:
        integration(temp)
