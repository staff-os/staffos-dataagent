"""仅用于无外部网络的合成测试，模拟网关会话和模型协议。"""

import http.client
import os
import threading
import time
from pathlib import Path
from iam_projection import project
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


USERS = {"candidate": 106, "unassigned": 102, "manager": 103, "member": 104, "reviewer": 105, "secondreview":107}


USERS.update({"load" + str(i): 201 + i for i in range(20)})


class Fixture(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    revoked = False
    staff_active = True

    def send_body(self, code, body, mime="application/json", response=None):
        self.send_response(code)
        self.send_header("Content-Type", mime)
        if response is not None:
            for key in ("Cache-Control", "Retry-After", "X-Analytics-Reason"):
                value = response.getheader(key)
                if value is not None:
                    self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)

    def reply(self, body):
        self.send_body(200, json.dumps(body).encode())

    def session(self, sid, internal=False):
        if not internal and (self.headers.get("Cookie") != f"STAFFOS_SID={sid}" or self.headers.get("Authorization")):
            return self.send_error(400)
        if sid == "expired" or (sid == "revoke" and Fixture.revoked):
            return self.send_error(401)
        perms = ["entry", "catalog:read", "dashboard:render"]
        if sid != "viewer":
            perms += ["query:run", "chat:ask"]
        if sid in ("candidate", "manager", "member", "reviewer", "secondreview", "nodata") or sid.startswith("load"):
            perms += [
                "data:read",
                "data:preview",
                "data:profile", "data:accelerate",
                "access:manage",
                "data:manage",
                "metric:read",
                "metric:edit", "metric:trial",
                "metric:suggest",
                "metric:publish",
                "explore:run", "explore:verify",
                "chat:plan",
                "chat:history",
                "run:rate",
                "board:read",
                "board:render",
                "board:edit",
                "board:preview",
                "space:read",
                "space:manage",
                "space:approve",
                "work:organize",
                "report:read",
                "report:run",
                "report:export",
                "report:subscribe",
                "ops:read",
                "model:manage",
                "run:submit",
                "run:read",
                "run:cancel",
                "study:read", "study:run", "study:attribute", "study:tree", "study:edit",
                "guide:read", "guide:submit", "guide:review", "guide:run", "calendar:read", "calendar:enable", "calendar:call", "task:feedback",
                "task:read", "task:run", "task:cancel", "request:read", "request:submit", "request:review", "request:reject", "usage:read",
            ]
        if sid == "nodata":
            perms.remove("data:read")
        if sid == "manager":
            perms.append("data:import")
        if sid == "missing":
            perms.remove("entry")
        if sid in ("reviewer", "secondreview") and (not internal or self.staff_active or sid!="reviewer"):
            perms.append("data:publish")
        data = {
            "user": {
                "userId": USERS.get(sid, 101),
                "primaryOrgId": 123,
                "tenantId": 1,
                "pwdMustChange": sid == "change",
                "accountExpireAt": None,
            },
            "permissions": ["analytics:" + p for p in perms],
            "products": [] if sid == "hidden" else [{"productKey": "analytics"}],
            "superAdmin": True,
        }
        self.reply({"code": 200, "data": data})

    def model(self, body):
        assert not self.headers.get("Cookie")
        assert not self.headers.get("X-Platform-User-Id")
        request = json.loads(body)
        assert request["model"] in ("fixture-model", "fixture-2")
        if request["model"] == "fixture-2" and "指标设计师" not in request["messages"][0]["content"]:
            assert "严禁扩大地域范围" in request["messages"][0]["content"]
        assert request["chat_template_kwargs"] == {"enable_thinking": False}
        prompt = request["messages"][1]["content"]
        context = json.loads(prompt)
        if "columns" in context:
            assert not any(w in prompt for w in ("tenantId", "userId", "amount_cents", "35000000"))
            items = [dict(index=c["index"], name="示例合计", aliases=["示例总额"], meaning="汇总所有可见流水",
                          unit="分", op="SUM") for c in context["columns"]]
            return self.reply({"usage":{"total_tokens":210},"choices":[{"message":{"content":json.dumps({"items":items})}}]})
        if "options" in context:
            assert not any(w in prompt for w in ("tenantId", "userId", "batch", "amount_cents", "35000000"))
            question = context["question"]
            plan = context["current"] or dict(
                metric="净销售额", group="区域", period="WEEK", region=None, channel=None, compare="PREVIOUS"
            )
            if question == "只看线上":
                plan.update(channel="线上", period="KEEP")
            elif question == "华东本期":
                plan["region"] = "华东"
            elif question == "全部区域" or question == "只看线下":
                plan.update(region=None,channel="线下" if question == "只看线下" else plan["channel"])
            elif question == "不确定":
                plan = {"clarify": True}
            elif question == "越界":
                plan["region"] = "华南"
            elif question == "多余":
                plan["sql"] = "invalid"
            reply = {"choices": [{"message": {"content": json.dumps(plan)}}]}
            if question == "用完月度额度":
                reply["usage"] = {"total_tokens": 1000000}
            return self.reply(reply)
        assert all(word not in prompt for word in ("tenantId", "userId", "华北", "PAID", "REFUND", "35000000"))
        context = json.loads(prompt)
        question = context["question"]
        plan = context["current"]
        if question == "离线":
            return self.send_error(503)
        if question == "截断":
            return self.reply({"choices": [{"finish_reason": "length", "message": {"content": "{}"}}]})
        if question == "撤权":
            Fixture.revoked = True
        patch = {"非法": {"sql": "invalid"}, "越界": {"region": "华北"}, "隐藏": {"metric": "PAID"}}
        plan.update(patch.get(question, {"channel": "线上"}))
        if question == "歧义":
            plan = {"clarify": True}
        self.reply({"choices": [{"message": {"content": json.dumps(plan)}}]})

    def handle_api(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        cookie = self.headers.get("Cookie", "")
        sid = next((c.strip()[12:] for c in cookie.split(";") if c.strip().startswith("STAFFOS_SID=")), "")
        if self.path == "/calendar":
            assert not cookie and not self.headers.get("X-Platform-User-Id")
            message=json.loads(body)
            method=message["method"]
            if method=="initialize":
                result={"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}
            else:
                assert self.headers["MCP-Protocol-Version"]=="2025-06-18"
                if method=="notifications/initialized":
                    return self.send_body(202,b"")
                if method=="tools/list":
                    result={"tools":[{"name":"activity_calendar","annotations":{"readOnlyHint":True}}]}
                else:
                    assert method=="tools/call" and message["params"]["name"]=="activity_calendar"
                    args=message["params"]["arguments"]
                    assert set(args)=={"start","endExclusive"}
                    if args["start"].startswith("2000-"):
                        return self.send_error(503)
                    result={"structuredContent":{"source":"活动登记表","description":"本期有渠道活动，仍需核实覆盖范围。"}}
            return self.reply({"jsonrpc":"2.0","id":message["id"],"result":result})
        if self.path.startswith("/internal/auth/users/"):
            if self.headers.get("X-Platform-Internal-Token")!="fixture-only" or cookie:
                return self.send_error(403)
            uid=int(self.path.split("/")[4])
            return self.session(next((s for s,u in USERS.items() if u==uid),"analyst"), True)
        if self.path in ("/fixture/pause-reviewer", "/fixture/restore-reviewer") and self.command=="POST":
            Fixture.staff_active=self.path.endswith("/restore-reviewer")
            refresh()
            return self.reply({"ok":True})
        if self.path == "/auth/me":
            return self.session(sid)
        if self.path == "/v1/chat/completions":
            return self.model(body)
        web = self.path.startswith("/apps/analytics/")
        api = self.path.startswith("/api/analytics/")
        if not web and not api:
            return self.send_error(404)
        upstream = http.client.HTTPConnection("analytics-web" if web else "analytics-api:21120", timeout=25)
        headers = {
            k: v
            for k, v in self.headers.items()
            if k.lower() in ("content-type", "cookie", "origin", "x-analytics-request", "idempotency-key")
        }
        headers.update(
            {
                "X-Platform-User-Id": str(USERS.get(sid, 101)),
                "X-Platform-Tenant-Id": "2" if sid == "mismatch" else "1",
                "X-Platform-Session-Id": sid,
            }
        )
        upstream.request(self.command, "/" + self.path.split("/", 3)[3], body, headers)
        response = upstream.getresponse()
        self.send_body(response.status, response.read(), response.getheader("Content-Type", "application/json"), response)
        upstream.close()

    do_GET = do_POST = handle_api


lock=threading.Lock()
def refresh():
    with lock:
        project(Path("/policy.json"),Path("/out/entitlements.json"),"http://127.0.0.1:8080","fixture-only")


def poll():
    while True:
        time.sleep(3)
        refresh()


os.chown("/out",0,10001)
os.chmod("/out",0o2750)
threading.Thread(target=poll,daemon=True).start()
ThreadingHTTPServer.request_queue_size = 128
ThreadingHTTPServer(("0.0.0.0", 8080), Fixture).serve_forever()
