"""在 Linux 构建机打包已验证的运行镜像、授权清单和空配置模板。"""

import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
from zipfile import ZipFile

VERSION = "1.30.0"
LABEL = "StaffOS-DataAgent-" + VERSION + "-linux-amd64"
FILES = [
    "compose.yaml",
    "deploy/offline.yaml",
    "deploy/model.yaml",
    "deploy/offline-meta.yaml",
    "deploy/staffos.yaml",
    "deploy/iam-projector.yaml",
    "deploy/iam_projection.py",
    "deploy/scheduling-access.yaml",
    "deploy/connections.yaml",
    "deploy/connections.example.json",
    "deploy/policy.example.json",
    "deploy/staffos.env.example",
    "deploy/metadata.sql",
    "deploy/rollup.sql",
    "deploy/backup.sh",
    "deploy/recovery.py",
    "deploy/verify-restore.sh",
    "deploy/portal-pilot.yaml",
    "deploy/file-sources.yaml",
    "deploy/direct-connections.yaml",
    "deploy/acceptance.sql",
    "docs/analytics/operations.md",
    "docs/analytics/workflow.md",
    "docs/analytics/integration.md",
    "docs/analytics/data-center.md",
    "docs/analytics/metrics.md",
    "docs/analytics/dialog.md",
    "docs/analytics/reports.md",
    "docs/analytics/spaces.md",
    "docs/analytics/boards.md",
    "src/main/resources/META-INF/platform-manifest.yaml",
]


def digest(path):
    with path.open("rb") as f:
        h = hashlib.sha256()
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
        return h.hexdigest()


def metadata(root):
    inventory = []
    with ZipFile("target/staffos-dataagent.jar") as api:
        manifest = api.read("META-INF/platform-manifest.yaml")
        assert manifest == Path(FILES[-1]).read_bytes() and ("version: " + VERSION).encode() in manifest
        for entry in api.namelist():
            if entry.startswith("BOOT-INF/classes/metadata/") and entry.endswith(".sql"):
                (root / "deploy" / Path(entry).name).write_bytes(api.read(entry))
            if not entry.startswith("BOOT-INF/lib/") or not entry.endswith(".jar"):
                continue
            name = Path(entry).name
            content = api.read(entry)
            inventory.append(dict(name=name, sha256=hashlib.sha256(content).hexdigest()))
            with ZipFile(io.BytesIO(content)) as jar:
                for item in jar.namelist():
                    if item.upper() in (
                        "META-INF/LICENSE",
                        "META-INF/LICENSE.TXT",
                        "META-INF/NOTICE",
                        "META-INF/NOTICE.TXT",
                        "LICENSE",
                        "NOTICE",
                    ):
                        dest = root / "notices" / name / Path(item).name
                        dest.parent.mkdir(parents=True, exist_ok=True)
                        dest.write_bytes(jar.read(item))
    (root / "libraries.json").write_text(json.dumps(inventory, indent=2))
    (root / "drivers.txt").write_text(
        "PostgreSQL JDBC: BSD-2-Clause\nMySQL Connector/J: GPL v2 with Universal FOSS Exception v1.0\n"
        "Hive JDBC: Apache-2.0\nClickHouse JDBC: Apache-2.0\nH2: MPL 2.0 or EPL 1.0\n"
    )


def release():
    output = Path("dist")
    output.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp) / LABEL
        for file in FILES:
            dest = root / file
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(file, dest)
        metadata(root)
        tags = {}
        for service, source in [
            ("api", "staffos-dataagent-api:local"),
            ("web", "staffos-dataagent-web:local"),
            ("postgres", "postgres:16-alpine"),
        ]:
            image = json.loads(subprocess.check_output(["docker", "image", "inspect", source]))[0]
            if (image["Os"], image["Architecture"]) != ("linux", "amd64"):
                raise RuntimeError("镜像平台不匹配")
            check = {
                "api": ("target/staffos-dataagent.jar", "/app/app.jar"),
                "web": ("web/dist/index.html", "/usr/share/nginx/html/index.html"),
            }
            if service in check:
                local, inside = check[service]
                checksum = subprocess.check_output(
                    ["docker", "run", "--rm", "--network", "none", "--entrypoint", "sha256sum", source, inside]
                )
                if digest(Path(local)) != checksum.decode().split()[0]:
                    raise RuntimeError("运行镜像与构建产物不一致")
            tag = f"staffos-dataagent-{service}:{VERSION}"
            subprocess.run(["docker", "tag", source, tag], check=True)
            tags[tag] = image["Id"]
        (root / "images.json").write_text(json.dumps(tags, indent=2))
        subprocess.run(["docker", "save", "-o", str(root / "images.tar"), *tags], check=True)
        paths = sorted(p for p in root.rglob("*") if p.is_file())
        (root / "SHA256SUMS").write_text("".join(f"{digest(p)}  {p.relative_to(root)}\n" for p in paths))
        archive = output / (LABEL + ".tar.gz")
        temp_archive = output / (LABEL + ".tar.gz.part")
        with tarfile.open(temp_archive, "w:gz", compresslevel=3) as out:
            out.add(root, arcname=LABEL)
        os.replace(temp_archive, archive)
        receipt = f"{digest(archive)}  {archive.name}\n"
        (output / (archive.name + ".sha256")).write_text(receipt)
        print(receipt)


if __name__ == "__main__":
    release()
