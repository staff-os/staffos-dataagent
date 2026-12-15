"""调度授权转换与故障恢复。使用本机临时文件和模拟 IAM 响应。"""
import json
import os
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
import iam_projection as iam


def context(**extra):
    return dict(user=dict(userId=11, tenantId=71, pwdMustChange=False, primaryOrgId=4,
                          name="测试人员", **extra),
                products=[{"productKey": "analytics"}],
                permissions=[*iam.REQUIRED, "analytics:query:run", "analytics:data:publish"])


class ProjectionTests(unittest.TestCase):
    def test_strict_staffos_context(self):
        self.assertTrue(iam.scope(context(), 71, 11)["publish"])
        for grant in [None, context(locked=True), context(enabled=False),
                      context(accountExpireAt="2020-01-01T00:00:00Z"),
                      context(accountExpireAt="2099-01-01T00:00:00"),
                      {**context(), "products": []}, {**context(), "permissions": list(iam.REQUIRED)}]:
            self.assertFalse(iam.scope(grant, 71, 11)["manage"])
        self.assertFalse(iam.scope(context(), 72, 11)["manage"])
        self.assertFalse(iam.scope(context(), 71, 12)["manage"])

    @unittest.skipUnless(os.name == "posix", "挂载权限按 Linux 环境验证")
    def test_default_tenant_is_an_exact_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            policy, state = Path(tmp)/"policy", Path(tmp)/"state"
            for tenant, user in [(-1, 11), (False, 11), (0, 0), (0, -1), (0, 2**63), ("0", 11)]:
                policy.write_text(json.dumps([dict(tenantId=tenant, userId=user)]))
                with self.assertRaises(ValueError):
                    iam.project(policy, state, "http://fixture", "fixture")
            policy.write_text('[{"tenantId":0,"userId":11}]')
            other = context()
            default = context()
            default["user"]["tenantId"] = 0
            with patch.object(iam, "get_context", side_effect=[other, default]):
                for accepted in [False, True]:
                    iam.project(policy, state, "http://fixture", "fixture")
                    self.assertEqual(json.loads(state.read_text())["subjects"][0]["manage"], accepted)

    @unittest.skipUnless(os.name == "posix", "挂载权限按 Linux 环境验证")
    def test_failure_does_not_refresh_or_restart_grants(self):
        with tempfile.TemporaryDirectory() as tmp:
            policy, state = Path(tmp)/"policy", Path(tmp)/"state"
            policy.write_text('[{"tenantId":71,"userId":11}]')

            def check(at, data):
                with patch.object(iam, "get_context", side_effect=[data]), patch.object(time, "time", return_value=at):
                    iam.project(policy, state, "http://fixture", "fixture")
                return json.loads(state.read_text())["subjects"][0]

            first = check(1000, context())
            self.assertEqual(state.stat().st_mode & 0o777, 0o640)
            self.assertNotIn("name", state.read_text())
            self.assertEqual(first, check(1010, TimeoutError()))
            repeat = check(1020, context())
            self.assertEqual(first["stamp"], repeat["stamp"])
            stale = check(1100, context())
            self.assertNotEqual(first["stamp"], stale["stamp"])
            denied = check(1110, None)
            self.assertFalse(denied["manage"])
            restored = check(1120, context())
            self.assertNotEqual(stale["stamp"], restored["stamp"])
            self.assertNotEqual(denied["stamp"], restored["stamp"])
            changed = context()
            changed["user"]["primaryOrgId"] = 5
            self.assertNotEqual(restored["stamp"], check(1130, changed)["stamp"])
            policy.write_text('[{"tenantId":71,"userId":11},{"tenantId":71,"userId":11}]')
            with self.assertRaises(ValueError):
                iam.project(policy, state, "http://fixture", "fixture")


if __name__ == "__main__":
    unittest.main()
