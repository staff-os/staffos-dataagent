"""独立检查四次引用同一个维度库时的连接占用。仅使用隔离网关和临时 PostgreSQL。"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import json
import tempfile
import time
import threading
from playwright.sync_api import sync_playwright, expect
from sidebar import navigate
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from integration import integration


def verify_connections(origin, sql):
    def post(path, data, user="manager"):
        req=Request(origin+"/api/analytics/"+path,data=json.dumps(data).encode(),headers={
            "Cookie":"STAFFOS_SID="+user,"Origin":origin,"X-Analytics-Request":"1","Content-Type":"application/json"})
        with urlopen(req,timeout=30) as response:
            return json.load(response)

    def call(action, **kwargs):
        return post("data/manage",dict(action=action,revision=0,**kwargs))

    def publish(model):
        saved=call("submit",dataset=model)
        post("data/publish",dict(action="approve",id=saved["id"],revision=1),"reviewer")
        return dict(id=saved["id"],version=1)

    orders=call("source",source=dict(name="订单测试",binding="orders"))["id"]
    stock=call("source",source=dict(name="商品测试",binding="stock"))["id"]
    main=call("inspect",id=orders,view="join_sample_v")
    side=call("inspect",id=stock,view="join_products_v")
    category=next(f for f in side if f["key"]=="category")
    arm=dict(source=stock,view="join_products_v",leftKey="product_id",rightKey="product_id",kind="LEFT")
    extra=[dict(arm,outputs={"dim_cat"+str(i):"category"}) for i in range(3)]
    fields=[next(f for f in main if f["key"]=="cents"),dict(category,key="related_cat",name="分类")]
    fields.extend(dict(category,key="dim_cat"+str(i),name="分类"+str(i)) for i in range(3))
    star=dict(name="多角色关联",source=orders,view="join_sample_v",fields=fields,grain="每行一条订单",
              join=dict(arm,extra=extra),relatedFields={"related_cat":"category"})

    def pool():
        return call("connection",id=stock)["monitor"]["pool"]

    def preview():
        try:
            r=call("previewJoin",dataset=star)
            assert r["summary"]["resultRows"]==3 and r["summary"]["unmatchedRows"]==1
            assert all(all(row["dim_cat"+str(i)]==row["related_cat"] for i in range(3)) for row in r["preview"]["rows"])
            return 200
        except HTTPError as error:
            return error.code

    assert preview()==200
    sql("CREATE OR REPLACE VIEW join_products_v AS SELECT p.* FROM join_products p CROSS JOIN (SELECT pg_sleep(0.35)) hold;")
    with ThreadPoolExecutor(max_workers=2) as workers:
        first=workers.submit(preview)
        observations=[]
        while not first.done() and len(observations)<60:
            observations.append(pool())
            time.sleep(.06)
        assert first.result()==200
        peak=max(o["active"] for o in observations)
        print("单次四维表关联借用连接峰值",peak,flush=True)
        before=time.monotonic()
        futures=[workers.submit(preview) for _ in range(2)]
        results=[f.result() for f in futures]
        elapsed=time.monotonic()-before
        print("同库四维表双请求结果",results,"总秒数",round(elapsed,2),"空闲",pool()["idle"],flush=True)
    assert peak==1 and results==[200,200]
    assert pool()["active"]==pool()["waiting"]==0
    sql("CREATE OR REPLACE VIEW join_products_v AS SELECT * FROM join_products;")
    selection=publish(star)
    report=post("data/profile",dict(selection,plan={}))
    assert report["rows"]==3 and len(report["stages"])==2
    assert report["stages"][0]["roles"]==4 and report["stages"][0]["rows"]==2
    # 复用不能跳过任何视图白名单，也不能把不同匹配键的唯一性验证合并。
    try:
        call("previewJoin",dataset=dict(star,join=dict(arm,extra=[dict(extra[0],view="orders_v"),*extra[1:]])))
        raise AssertionError("同源未授权视图应拒绝")
    except HTTPError as e:
        assert e.code==403
    sql("INSERT INTO join_products VALUES(1,'华东','线上',10,'同键');")
    try:
        assert preview()==422
    finally:
        sql("DELETE FROM join_products WHERE category='同键';")
    single=publish(dict(name="维度压力测试",source=stock,view="join_products_v",fields=side,grain="每行一个商品"))
    sql("CREATE OR REPLACE VIEW join_products_v AS SELECT p.* FROM join_products p CROSS JOIN (SELECT pg_sleep(1.6)) hold;")
    gate=threading.Barrier(12)
    def measure():
        gate.wait(timeout=12)
        try:
            assert post("data/profile",dict(single,plan={}))["rows"]==2
            return 200
        except HTTPError as error:
            return error.code
    with ThreadPoolExecutor(max_workers=12) as workers:
        replies=[f.result() for f in [workers.submit(measure) for _ in range(12)]]
    metrics=pool()
    window=metrics["activity"]
    print("12 个并发慢读取",replies,"等待 / 持有 P95",window["waitP95"],window["heldP95"],flush=True)
    assert set(replies)=={200,429} and replies.count(200)>=4
    assert metrics["admissionLimit"]==8 and metrics["active"]==metrics["waiting"]==0
    assert window["saturated"]==replies.count(429) and window["heldP95"]>=1400
    assert len(window["recent"])==8 and all(k not in json.dumps(metrics) for k in ("jdbc:","SELECT","password","tenant_id"))
    sql("CREATE OR REPLACE VIEW join_products_v AS SELECT * FROM join_products;")
    assert post("data/profile",dict(single,plan={}))["rows"]==2
    with sync_playwright() as driver:
        browser=driver.chromium.launch()
        page=browser.new_page(viewport={"width":1440,"height":960})
        page.context.add_cookies([dict(name="STAFFOS_SID",value="manager",url=origin)])
        page.goto(origin+"/apps/analytics/")
        navigate(page,"数据连接")
        page.get_by_role("button",name="商品测试",exact=True).click()
        activity=page.locator(".pool-records")
        activity.locator("summary").click()
        expect(activity).to_contain_text("排队已满 "+str(replies.count(429)))
        activity.get_by_role("button",name="刷新运行情况").click()
        expect(activity.locator("tbody tr")).to_have_count(8)
        activity.scroll_into_view_if_needed()
        page.screenshot(path="target/pool-activity.png",animations="disabled")
        browser.close()
    print("同源复用、授权、唯一性、过载保护、恢复及浏览器运行情况验证通过",flush=True)


if __name__=="__main__":
    with tempfile.TemporaryDirectory(dir=Path("target").resolve()) as directory:
        integration(directory,verify_connections)
