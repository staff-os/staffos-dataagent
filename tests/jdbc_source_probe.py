"""用私有 Docker 网络验证 Hive 或 ClickHouse，参数为引擎、JAR 及 JdbcSourceProbe.class。"""

import json
import secrets
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], check=True, **kwargs)


def ready(args):
    for _ in range(30):
        try:
            subprocess.run(
                ["docker", *args], check=True, timeout=8, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
            )
            return
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            time.sleep(2)
    raise RuntimeError("数据库启动后未通过连通检查")


def seed(engine, name, password):
    rows = [
        (1, "east", "online", 42, "2026-12-09"),
        (1, "east", "online", 20, "2026-12-02"),
        (1, "east", "offline", 50, "2026-12-09"),
        (2, "east", "online", 100, "2026-12-09"),
    ]
    if engine == "HIVE":
        beeline = ["exec", name, "beeline", "-u", "jdbc:hive2://127.0.0.1:10000/default", "-n", "hive"]
        docker("run", "-d", "--name", name, "--network", name, "-e", "SERVICE_NAME=hiveserver2", "apache/hive:4.1.0")
        ready([*beeline, "-e", "SELECT 1"])
        selects = [
            f"SELECT {tenant} AS tenant_id, '{region}' AS region, '{channel}' AS channel, "
            f"{amount} AS total, CAST('{day}' AS DATE) AS posted_day"
            for tenant, region, channel, amount, day in rows
        ]
        docker(*beeline, "-e", "CREATE VIEW default.orders_v AS " + " UNION ALL ".join(selects))
        return "default", f"jdbc:hive2://{name}:10000/default", "hive", ""

    client = ["exec", name, "clickhouse-client"]
    docker(
        "run", "-d", "--name", name, "--network", name, "--tmpfs", "/var/lib/clickhouse",
        "-e", "CLICKHOUSE_SKIP_USER_SETUP=1", "clickhouse/clickhouse-server:25.8",
    )
    ready([*client, "--query", "SELECT 1"])
    sql = (
        "CREATE DATABASE reporting;"
        "CREATE TABLE reporting.orders(tenant_id Int64, region String, channel String, total Int64, posted_day Date) ENGINE = Memory;"
        f"INSERT INTO reporting.orders VALUES {','.join(repr(row) for row in rows)};"
        "CREATE VIEW reporting.orders_v DEFINER = CURRENT_USER SQL SECURITY DEFINER AS SELECT * FROM reporting.orders;"
        f"CREATE USER reader IDENTIFIED BY '{password}' SETTINGS readonly=1;"
        "GRANT SELECT ON reporting.orders_v TO reader;"
    )
    docker("exec", "-i", name, "clickhouse-client", "--multiquery", input=sql.encode())
    return "reporting", f"jdbc:clickhouse://{name}:8123/reporting", "reader", password


def verify(engine, jar, probe):
    assert engine in ("HIVE", "CLICKHOUSE")
    name = "da-source-" + secrets.token_hex(5)
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        with zipfile.ZipFile(jar) as z:
            z.extractall(work, [item for item in z.namelist() if item.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/"))])
        (work / "BOOT-INF/classes/io/staffos/dataagent/JdbcSourceProbe.class").write_bytes(Path(probe).read_bytes())
        docker("network", "create", "--internal", name)
        try:
            schema, url, user, password = seed(engine, name, secrets.token_hex(24))
            spec = dict(tenant=1, key="orders", engine=engine, schema=schema, views=["orders_v"], url=url, username=user, password=password)
            (work / "registry.json").write_text(json.dumps([spec]), encoding="utf-8")
            docker(
                "run", "--rm", "--network", name, "-v", f"{work}:/probe:ro", "-w", "/probe",
                "-e", "DATAAGENT_CONNECTIONS=/probe/registry.json", "eclipse-temurin:21-jre",
                "java", "-cp", "BOOT-INF/classes:BOOT-INF/lib/*", "io.staffos.dataagent.JdbcSourceProbe", engine,
            )
        finally:
            subprocess.run(["docker", "rm", "-fv", name], check=False)
            docker("network", "rm", name)


if __name__ == "__main__":
    verify(*sys.argv[1:])
