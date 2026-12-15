"""在平台信任域内将 IAM 上下文收敛为服务调度授权，不提供网络监听。"""
import concurrent.futures
import datetime
import http.client
import json
import os
from pathlib import Path
import secrets
import sys
import tempfile
import time
from urllib.parse import urlsplit

REQUIRED = {"analytics:"+code for code in (
    "entry","catalog:read","data:manage","data:read","data:accelerate","data:profile","data:preview")}
MAX_SIZE = 2 * 1024 * 1024


def get_context(base, token, uid):
    url = urlsplit(base)
    if url.scheme not in ("https","http") or not url.hostname or url.username or url.password or url.path not in ("","/") or url.query or url.fragment:
        raise ValueError("IAM 地址不符合要求")
    client = http.client.HTTPSConnection if url.scheme=="https" else http.client.HTTPConnection
    conn = client(url.hostname, url.port, timeout=4)
    try:
        # 不跟随重定向，不读取平台通用账号列表，也不接收调用方指定的用户。
        conn.request("GET", f"/internal/auth/users/{uid}/context", headers={"X-Platform-Internal-Token":token})
        response = conn.getresponse()
        if response.status==404:
            return None
        if response.status!=200:
            raise ValueError("IAM 服务暂不可用")
        raw=response.read(MAX_SIZE+1)
        if len(raw)>MAX_SIZE:
            raise ValueError("IAM 响应过大")
        body=json.loads(raw)
        if body.get("code")==404:
            return None
        if body.get("code")!=200 or not isinstance(body.get("data"),dict):
            raise ValueError("IAM 服务未返回有效上下文")
        return body["data"]
    finally:
        conn.close()


def scope(context, tenant, user):
    none = dict(manage=False, publish=False, organization=None, expires=None)
    if not context:
        return none
    info=context["user"]
    if info.get("userId")!=user or info.get("tenantId")!=tenant or info.get("pwdMustChange") is not False:
        return none
    if info.get("locked",False) is not False or info.get("enabled",True) is not True:
        return none
    if not any(p.get("productKey")=="analytics" for p in context["products"]):
        return none
    codes=set(context["permissions"])
    if not codes.issuperset(REQUIRED) or codes.isdisjoint({"analytics:query:run","analytics:dashboard:render"}):
        return none
    expires=info.get("accountExpireAt")
    if expires is not None:
        parsed=datetime.datetime.fromisoformat(expires.replace("Z","+00:00"))
        if not parsed.tzinfo or parsed.timestamp()<=time.time():
            return none
        expires=int(parsed.timestamp())
    return dict(manage=True,publish="analytics:data:publish" in codes,organization=info.get("primaryOrgId"),expires=expires)


def project(policy, state, base, token):
    if not token:
        raise ValueError("缺少平台凭据")
    subjects=[(row["tenantId"],row["userId"]) for row in json.loads(policy.read_bytes())]
    # StaffOS 的默认租户编号为 0。它仍需和 IAM 返回的租户精确匹配。
    if not subjects or len(subjects)>512 or len(set(subjects))!=len(subjects) or any(
        type(t) is not int or not 0<=t<2**63 or type(u) is not int or not 0<u<2**63 for t,u in subjects
    ):
        raise ValueError("调度人员清单无效")
    old={}
    if state.exists():
        for row in json.loads(state.read_bytes())["subjects"]:
            old[row["tenant"],row["user"]]=row

    def check(pair):
        tenant,uid=pair
        previous=old.get(pair)
        at=int(time.time())
        try:
            current=scope(get_context(base,token,uid),tenant,uid)
        except Exception:
            # 不刷新旧时间戳，告警由消费端按时效产生。
            return previous
        keep=previous and all(previous[k]==v for k,v in current.items()) and 0<=at-previous["checked"]<=75
        return dict(tenant=tenant,user=uid,checked=at,stamp=previous["stamp"] if keep else secrets.token_hex(16),**current)

    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        records=[r for r in pool.map(check,subjects) if r]
    tmp=None
    try:
        with tempfile.NamedTemporaryFile("w",dir=state.parent,delete=False) as f:
            tmp=Path(f.name)
            os.fchmod(f.fileno(),0o640)
            json.dump({"subjects":records},f)
            f.flush()
            os.fsync(f.fileno())
        tmp.replace(state)
    finally:
        if tmp:
            tmp.unlink(missing_ok=True)
    return len(records)==len(subjects)


def main():
    state=Path(os.environ.get("STAFFOS_VIEW","/out/entitlements.json"))
    if "--health" in sys.argv:
        records=json.loads(state.read_bytes())["subjects"]
        return 0 if records and all(0<=time.time()-r["checked"]<75 for r in records) else 1
    while True:
        try:
            ok=project(Path("/policy.json"),state,os.environ["IAM_ORIGIN"],os.environ["PLATFORM_INTERNAL_TOKEN"])
            if not ok:
                print("有调度人员尚未完成 IAM 校验",file=sys.stderr,flush=True)
        except Exception as error:
            print("调度授权同步失败", type(error).__name__,file=sys.stderr,flush=True)
        time.sleep(20)


if __name__=="__main__":
    sys.exit(main())
