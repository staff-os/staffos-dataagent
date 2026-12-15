"""在临时账本模拟批次库变慢、视图权限收回与恢复。"""
import threading
from concurrent.futures import ThreadPoolExecutor
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import json


def verify_ledger_capacity(call, origin, sql):
    def counters():
        return call("operations", sid="manager")["ledger"]

    before = counters()
    query = "CREATE OR REPLACE VIEW sales_batch_v AS SELECT tenant_id,batch_id,monday-14 AS start_day,monday AS end_exclusive,complete FROM batches"
    sql(query + " CROSS JOIN (SELECT pg_sleep(0.18)) pause;")
    barrier = threading.Barrier(16)

    def access(index):
        sid = ["manager","reviewer","analyst","secondreview"][index % 4]
        barrier.wait(timeout=20)
        return sid, call("catalog",sid=sid)["snapshot"]

    try:
        with ThreadPoolExecutor(max_workers=16) as pool:
            samples = list(pool.map(access, range(16)))
        after = counters()
        assert all(row["batch"] == "pg-test" for _,row in samples)
        assert len({row["context"] for _,row in samples}) == 4
        for sid,row in samples:
            assert all(other["context"] == row["context"] for user,other in samples if user == sid)
        checks = after["batch"]["requested"] - before["batch"]["requested"]
        reads = after["batch"]["reads"] - before["batch"]["reads"]
        assert checks >= 16 and 1 < reads < checks, (checks,reads)
        assert after["batch"]["joined"] > before["batch"]["joined"]
        print("批次号复核请求 / 实际读取",checks,reads,"四个账号的授权标记彼此隔离")
    finally:
        sql(query + ";")

    board = dict(id="overview",revision=1,filters={})
    assert call("boards/render",board,"manager")[0]["total"]["value"] == 80000000
    sql("REVOKE SELECT ON sales_event_v FROM reader;")
    try:
        req = Request(origin+"/api/analytics/boards/render",data=json.dumps(board).encode(),
                      headers={"X-Analytics-Request":"1","Origin":origin,"Content-Type":"application/json",
                               "Cookie":"STAFFOS_SID=manager"})
        try:
            urlopen(req,timeout=15)
            raise AssertionError("失去视图权限后仍可读取缓存")
        except HTTPError as error:
            assert error.code == 503 and not error.read(), (error.code,error.headers.get("Retry-After"))
            assert error.headers.get("Retry-After") == "2" and "no-store" in error.headers.get("Cache-Control","")
    finally:
        sql("GRANT SELECT ON sales_event_v TO reader;")
    assert call("boards/render",board,"manager")[0]["total"]["value"] == 80000000
    end = counters()
    assert end["unavailable"] > before["unavailable"] and end["schema"]["failures"] > before["schema"]["failures"]
    assert end["active"] == 0 and 0 < end["peak"] <= end["limit"] == 4
    print("账本权限收回无缓存穿透，繁忙统一返回 503、禁止缓存及重试提示，恢复后金额正确")
