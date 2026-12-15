"""仅在 integration.py 创建的合成数据项目里进行备份和故障演练。"""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile


def run_check(call, args):
    def upload(text):
        data = dict(name="备份演练", engine="CSV", region="华东", channel="线上")
        raw = "".join('--dataagent-source-fixture\r\nContent-Disposition: form-data; name="' + key
                      + '"\r\n\r\n' + value + "\r\n" for key, value in data.items())
        raw += '--dataagent-source-fixture\r\nContent-Disposition: form-data; name="file"; filename="sample.csv"\r\n'
        raw += "Content-Type: text/csv\r\n\r\n" + text + "\n\r\n--dataagent-source-fixture--\r\n"
        return call("data/import", raw.encode(), "manager")

    first = upload("编号,发生日期,销售额\n001,2026-12-01,36.75\n002,2026-12-02,40")
    second = upload("厂商,单价\n茶厂,25")
    project = args[args.index("-p") + 1]
    assert project.startswith("da-test-")
    env = ",".join(args[i+1] for i, x in enumerate(args) if x == "--env-file")
    files = ":".join(args[i+1] for i, x in enumerate(args) if x == "-f")
    prefix = args[:args.index("docker")]
    subprocess.run(prefix + ["env", "COMPOSE_PROJECT_NAME=" + project, "COMPOSE_ENV_FILES=" + env,
                             "COMPOSE_FILE=" + files, "python3", "tests/recovery_check.py"], check=True)
    for saved in [first, second]:
        fields = call("data/manage", dict(action="inspect", id=saved["id"], revision=0, view="imported"), "manager")
        assert any(f["key"].startswith("col_") for f in fields)
    print("隔离恢复后两个源连接均能继续读取，原服务未变动")


def run(command, ok=True, env=None):
    p = subprocess.run(command, capture_output=True, text=True, env=env)
    if (p.returncode == 0) != ok:
        raise AssertionError((p.returncode, p.stderr[-1000:]))
    return p.stdout.strip()


def check(root):
    assert os.environ["COMPOSE_PROJECT_NAME"].startswith("da-test-")
    bundle = Path(run(["bash", "deploy/backup.sh", str(root), "--with-files"]))
    inventory = bundle / "inventory.json"
    table = json.loads(inventory.read_text())
    assert len(table["files"]) == 2 and len(list(bundle.glob("files/*"))) == 2
    dest = root / "restored"
    extract = ["python3", "deploy/recovery.py", "extract", str(bundle), str(dest)]
    proof = hashlib.sha256(inventory.read_bytes()).hexdigest()
    result = run(extract, env=dict(os.environ, RESTORE_INVENTORY_SHA256=proof))
    print(result)
    assert "2 个快照，3 行" in result
    assert sorted(p.name for p in dest.iterdir()) == sorted(table["files"])
    run(extract, ok=False)
    verify = ["bash", "deploy/verify-restore.sh", str(bundle)]
    run(verify, ok=False, env=dict(os.environ, RESTORE_INVENTORY_SHA256="1"*64))
    original = sorted((bundle / "files").iterdir())[0]
    raw = original.read_bytes()
    original.unlink()
    run(verify, ok=False)
    original.symlink_to(dest / original.name)
    run(verify, ok=False)
    original.unlink()
    original.write_bytes(raw + b"x")
    run(verify, ok=False)
    # 两份表交换并重算清单，仍必须被只读核对拦截。
    first, second = sorted((bundle / "files").iterdir())
    first.write_bytes(second.read_bytes())
    second.write_bytes(raw)
    table["files"][first.name], table["files"][second.name] = table["files"][second.name], table["files"][first.name]
    inventory.write_text(json.dumps(table))
    checksum = hashlib.sha256(inventory.read_bytes()).hexdigest()
    (bundle / "inventory.json.sha256").write_text(checksum + "  inventory.json\n")
    failure = subprocess.run(verify, capture_output=True, text=True)
    assert failure.returncode and "只读文件核验失败" in failure.stderr, failure.stderr[-500:]
    old = run(["bash", "deploy/backup.sh", str(root)])
    assert "assets" in run(["bash", "deploy/verify-restore.sh", old])
    print("备份旧格式可恢复，缺失、外链、损坏、外部校验值错误、异表替换和原目录覆盖均已阻止")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="da-recovery-") as tmp:
        check(Path(tmp))
