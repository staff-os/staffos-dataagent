"""在 Linux Docker 主机执行。参数为运行包和用 JDK 17 编译的 MySqlProbe.class。"""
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


def test(jar, probe):
    name = "da-mysql-" + secrets.token_hex(5)
    password = secrets.token_hex(24)
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        with zipfile.ZipFile(jar) as z:
            z.extractall(work, [x for x in z.namelist() if x.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/"))])
        (work / "BOOT-INF/classes/io/staffos/dataagent/MySqlProbe.class").write_bytes(Path(probe).read_bytes())
        config = dict(tenant=1, key="orders", engine="MYSQL", schema="reporting", views=["orders_v"],
                      url=f"jdbc:mysql://{name}/reporting", username="reader", password=password)
        (work / "registry.json").write_text(json.dumps([config]))
        docker("network", "create", "--internal", name)
        try:
            docker("run", "-d", "--name", name, "--network", name, "--tmpfs", "/var/lib/mysql",
                   "-e", "MYSQL_RANDOM_ROOT_PASSWORD=yes", "-e", "MYSQL_DATABASE=reporting", "mysql:8.4.5")
            for _ in range(60):
                status = subprocess.run(["docker", "exec", name, "mysqladmin", "--protocol=tcp", "ping"],
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                if not status.returncode:
                    break
                time.sleep(1)
            logs = subprocess.check_output(["docker", "logs", name], stderr=subprocess.STDOUT).decode()
            secret = next(line.split("GENERATED ROOT PASSWORD: ")[1] for line in logs.splitlines() if "GENERATED ROOT PASSWORD: " in line)
            sql = f"""
                CREATE VIEW reporting.orders_v AS SELECT 1 AS tenant_id,'east' AS region,'online' AS channel,42 AS total
                   UNION ALL SELECT 2,'east','online',100;
                CREATE USER 'reader'@'%' IDENTIFIED BY '{password}';
                GRANT SELECT ON reporting.orders_v TO 'reader'@'%';
            """
            docker("exec", "-i", name, "sh", "-c", 'IFS= read -r MYSQL_PWD && export MYSQL_PWD && mysql -uroot',
                   input=(secret+"\n"+sql).encode())
            docker("run", "--rm", "--network", name, "-v", f"{work}:/probe:ro", "-w", "/probe",
                   "-e", "DATAAGENT_CONNECTIONS=/probe/registry.json", "eclipse-temurin:21-jre",
                   "java", "-cp", "BOOT-INF/classes:BOOT-INF/lib/*", "io.staffos.dataagent.MySqlProbe")
        finally:
            subprocess.run(["docker", "rm", "-fv", name])
            docker("network", "rm", name)


if __name__ == "__main__":
    test(*sys.argv[1:])
