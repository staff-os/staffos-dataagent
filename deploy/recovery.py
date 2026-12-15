#!/usr/bin/env python3
"""只处理当前 DataAgent Compose 项目。备份、隔离核验和提取到新目录均不覆盖原库。"""

import argparse
import contextlib
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import select
import subprocess
import sys
import tempfile
import time
import uuid

UPLOAD = re.compile(r"upload_[a-f0-9]{32}")
DUMP = "metadata.dump"
INVENTORY = "inventory.json"
VERSION = 1
VERIFY = Path(__file__).resolve().with_name("verify-restore.sh")


class Incomplete(Exception):
    pass


def require(ok, reason):
    if not ok:
        raise Incomplete(reason)


def digest(path, dest=None):
    """拒绝软链接。可在复制时同步核对实际写出的字节。"""
    require(path.is_file() and not path.is_symlink(), "文件缺失或不是常规文件")
    sha = hashlib.sha256()
    size = 0
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), "rb") as stream:
        while True:
            chunk = stream.read(1024 * 1024)
            if not chunk:
                break
            size += len(chunk)
            sha.update(chunk)
            if dest is not None:
                dest.write(chunk)
    require(size > 0, "存在空备份文件")
    return {"size": size, "sha256": sha.hexdigest()}


def run(args, **kwargs):
    kwargs.setdefault("timeout", 900)
    if "input" not in kwargs:
        kwargs.setdefault("stdin", subprocess.DEVNULL)
    kwargs.setdefault("stdout", subprocess.PIPE)
    return subprocess.run(args, check=True, **kwargs).stdout


def service(name):
    value = run(["docker", "compose", "ps", "-q", name], timeout=30).decode().strip()
    require(re.fullmatch("[a-f0-9]{12,64}", value), "需要当前项目的单个运行中服务 " + name)
    return value


def snapshot_rows(proc):
    end = time.monotonic() + 60
    data = bytearray()
    while not data.endswith(b"\nSNAPSHOT_READY\n"):
        ready, _, _ = select.select([proc.stdout], [], [], max(0, end - time.monotonic()))
        require(ready, "获取元数据快照超时")
        chunk = os.read(proc.stdout.fileno(), 65536)
        require(chunk, "获取元数据快照中断")
        data.extend(chunk)
        require(len(data) < 16 * 1024 * 1024, "文件清单超出备份工具上限")
    rows = data.decode("ascii").splitlines()
    snapshot, references = rows[0], rows[1:-1]
    require(re.fullmatch(r"[0-9a-fA-F]+-[0-9a-fA-F]+-[0-9]+", snapshot), "无效的数据库快照")
    expected = {}
    for line in references:
        key, checksum = line.split(":", 1)
        require(UPLOAD.fullmatch(key) and key not in expected, "上传库标识重复或格式异常")
        require(checksum == "-" or re.fullmatch(r"[a-f0-9]{64}", checksum), "上传库摘要格式错误")
        expected[key] = checksum
    return snapshot, expected


@contextlib.contextmanager
def exported(meta):
    # 导出事务必须存活至 pg_dump 完成。文件清单和目录从同一数据库快照读取。
    sql = rb"""BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL idle_in_transaction_session_timeout = '16min';
SELECT pg_export_snapshot();
SELECT asset_id || ':' || coalesce(body::jsonb->>'checksum', '-') FROM bi.bi_asset WHERE kind = 'file-source' ORDER BY asset_id;
\echo SNAPSHOT_READY
"""
    cmd = ["docker", "exec", "-i", meta, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "dataagent"]
    with subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        try:
            proc.stdin.write(sql)
            proc.stdin.flush()
            yield snapshot_rows(proc)
            proc.stdin.write(b"ROLLBACK;\n\\q\n")
            proc.stdin.flush()
            require(proc.wait(timeout=30) == 0, "数据库快照提前关闭")
        finally:
            if proc.poll() is None:
                proc.kill()


def create(out):
    out.mkdir(parents=True, exist_ok=True, mode=0o700)
    root = out.resolve(strict=True)
    meta = service("analytics-meta")
    service_image = None
    with tempfile.TemporaryDirectory(dir=root, prefix=".incomplete-") as tmp:
        bundle = Path(tmp) / "bundle"
        bundle.mkdir()
        uploads = bundle / "files"
        uploads.mkdir()
        with exported(meta) as (snapshot, expected):
            with (bundle / DUMP).open("xb") as db:
                run(["docker", "exec", meta, "pg_dump", "-U", "postgres", "-d", "dataagent", "-Fc",
                     "--snapshot=" + snapshot], stdout=db)
        with (bundle / DUMP).open("rb") as db:
            listing = run(["docker", "exec", "-i", meta, "pg_restore", "--list"], stdin=db)
            require(b"TABLE DATA bi bi_asset " in listing, "归档中没有资产表")
        database = digest(bundle / DUMP)
        (bundle / (DUMP + ".sha256")).write_text(database["sha256"] + "  " + DUMP + "\n", encoding="ascii")
        files = {}
        if expected:
            api = service("analytics-api")
            service_image = run(["docker", "inspect", "-f", "{{.Image}}", api]).decode().strip()
            require(re.fullmatch("sha256:[0-9a-f]{64}", service_image), "无法确定 API 镜像")
            # 文件连接只写一次。若并发删除导致文件不可读，丢弃整批并要求重试。
            for key, checksum in expected.items():
                name = key + ".mv.db"
                with (uploads / name).open("xb") as target:
                    run(["docker", "exec", api, "sh", "-ec",
                         'test -f "$1" && test ! -L "$1" && exec cat -- "$1"', "copy", "/app/files/" + name],
                        stdout=target, timeout=120)
                files[name] = digest(uploads / name)
                require(checksum == "-" or checksum == files[name]["sha256"], "源文件与导入时的内容不一致，拒绝归档")
        info = {"version": VERSION, "created": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                "api": service_image, "database": database, "files": files}
        manifest = bundle / INVENTORY
        manifest.write_text(json.dumps(info, sort_keys=True, indent=2) + "\n", encoding="ascii")
        checksum = digest(manifest)["sha256"]
        (bundle / (INVENTORY + ".sha256")).write_text(checksum + "  " + INVENTORY + "\n", encoding="ascii")
        name = datetime.datetime.now(datetime.timezone.utc).strftime("dataagent-%Y%m%dT%H%M%SZ-") + uuid.uuid4().hex[:12]
        target = root / name
        bundle.rename(target)
        legacy = sum(1 for value in expected.values() if value == "-")
        print("快照数量", len(expected), "其中无历史摘要", legacy, "清单 SHA-256", checksum, file=sys.stderr)
        print(target)


def check_inventory(bundle):
    require(bundle.is_dir() and not bundle.is_symlink(), "请选择可信的备份目录")
    expected = {INVENTORY, INVENTORY + ".sha256", "files", DUMP, DUMP + ".sha256"}
    require({path.name for path in bundle.iterdir()} == expected, "备份结构不完整或存在额外文件")
    require(not any(path.is_symlink() for path in bundle.iterdir()), "备份目录禁止符号链接")
    manifest = bundle / INVENTORY
    require(manifest.is_file() and manifest.stat().st_size <= 64 * 1024 * 1024, "备份清单大小异常")
    checksum = digest(manifest)["sha256"]
    marker = bundle / (INVENTORY + ".sha256")
    require(marker.is_file() and marker.stat().st_size < 256 and marker.read_text(encoding="ascii").strip()
            == checksum + "  " + INVENTORY, "备份清单校验失败")
    anchor = os.environ.get("RESTORE_INVENTORY_SHA256")
    require(not anchor or checksum == anchor, "清单与单独保存的校验值不匹配")
    info = json.loads(manifest.read_text(encoding="ascii"))
    require(info["version"] == VERSION and isinstance(info["files"], dict), "无法识别备份清单版本")
    require(digest(bundle / DUMP) == info["database"], "元数据归档校验失败")
    uploads = bundle / "files"
    require(uploads.is_dir() and set(info["files"]) == {p.name for p in uploads.iterdir()}, "实际上传文件与清单不符")
    for name, spec in info["files"].items():
        require(re.fullmatch(r"upload_[a-f0-9]{32}\.mv\.db", name) and digest(uploads / name) == spec,
                "上传文件校验失败")
    return info


def verify(bundle):
    info = check_inventory(bundle)
    result = run(["bash", str(VERIFY), str(bundle / DUMP), "--catalog"]).decode()
    lines = result.splitlines()
    inventory = [line[len("FILE_CATALOG "):] for line in lines if line.startswith("FILE_CATALOG ")]
    names = [json.loads(line)["id"] + ".mv.db" for line in inventory]
    require("CATALOG_TOTAL " + str(len(inventory)) in lines and sorted(names) == sorted(info["files"]),
            "恢复后的元数据与上传文件不匹配")
    if inventory:
        # 只读挂载本批次的 files 子目录，网络和容器权限均关闭。不得继承运行服务的密钥挂载。
        image = os.getenv("RESTORE_API_IMAGE") or info["api"]
        require(re.fullmatch(r"sha256:[a-f0-9]{64}", info["api"]), "清单中没有有效的应用镜像标识")
        actual = run(["docker", "image", "inspect", "-f", "{{.Id}}", image]).decode().strip()
        require(actual == info["api"], "本机 API 镜像与备份时不一致，请先加载对应原始镜像")
        source = str((bundle / "files").resolve(strict=True))
        require("," not in source and "\n" not in source, "挂载路径不应包含逗号和换行")
        cmd = ["docker", "run", "--rm", "-i", "--pull", "never", "--network", "none", "--read-only",
               "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--memory", "512m",
               "--pids-limit", "128", "--tmpfs", "/tmp:rw,size=64m", "--user", f"{os.getuid()}:{os.getgid()}",
               "--mount", f"type=bind,source={source},target=/app/files,readonly", "--entrypoint", "java", actual,
               "-Dfile.encoding=UTF-8", "-Xmx256m", "-jar", "/app/app.jar", "--verify-upload-recovery"]
        output = run(cmd, input=("\n".join(inventory) + "\n").encode()).decode()
        require("上传文件验证通过" in output, "API 镜像缺少恢复验证功能")
        print(output.strip())
    print("隔离恢复通过，资产、版本、直连密文、数据库迁移与", len(names), "个上传库一致")
    return info


def extract(bundle, dest):
    require(not dest.exists() and not dest.is_symlink() and dest.parent.is_dir(), "需要已存在的父目录和未使用的新目录名")
    info = verify(bundle)
    # 创建新目录失败时直接退出，不覆盖任何现存目录。
    dest.mkdir(mode=0o700)
    created = []
    try:
        for name, spec in info["files"].items():
            with (dest / name).open("xb") as target:
                created.append(dest / name)
                require(digest(bundle / "files" / name, target) == spec, "提取时快照已变化")
        print("提取完成，请在新目录设置服务用户权限。尚未切换线上服务。")
    except BaseException:
        for path in created:
            path.unlink(missing_ok=True)
        dest.rmdir()
        raise


def main():
    os.umask(0o077)
    cli = argparse.ArgumentParser(description=__doc__)
    commands = cli.add_subparsers(dest="mode", required=True)
    commands.add_parser("create").add_argument("out", type=Path)
    commands.add_parser("verify").add_argument("bundle", type=Path)
    stage = commands.add_parser("extract")
    stage.add_argument("bundle", type=Path)
    stage.add_argument("dest", type=Path)
    args = cli.parse_args()
    if args.mode == "create":
        create(args.out)
    elif args.mode == "verify":
        verify(args.bundle)
    else:
        extract(args.bundle, args.dest)


if __name__ == "__main__":
    try:
        main()
    except Incomplete as exc:
        sys.exit(str(exc))
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as exc:
        sys.exit("操作失败，未完成本次备份或恢复。请检查权限、存储空间、镜像和清单。类别 " + type(exc).__name__)
