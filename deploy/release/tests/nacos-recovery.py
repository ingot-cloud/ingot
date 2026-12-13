"""在已组装的工具镜像中故障注入，复验令牌过期和发布结果不确定时的续办。"""
from io import BytesIO
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError

import nacos_client
from materials import Invalid, Unavailable, digest


def reply(result):
    return BytesIO(json.dumps(result).encode())


class NacosRecoveryTest(unittest.TestCase):
    def setUp(self):
        self.client = object.__new__(nacos_client.Configs)
        self.client.base = "http://nacos.test/nacos/v3/"
        self.client.group = "TEST_GROUP"
        self.client.namespace = "fixture"
        self.client.token = "expired-test-token"
        self.client.user = "fixture"
        self.client.password = "test-only"
        self.client.opener = Mock()

    def denied(self):
        return HTTPError(self.client.base, 403, "Forbidden", {}, reply({"code": 403}))

    def test_refresh_expired_read_and_do_not_retry_refused_write(self):
        self.client.opener.open.side_effect = [
            self.denied(), reply({"accessToken": "renewed"}), reply({"code": 0, "data": []})
        ]
        self.assertEqual(self.client.api("GET", "admin/core/namespace/list", {}), [])
        self.assertEqual(self.client.token, "renewed")
        self.client.opener.reset_mock()
        self.client.opener.open.side_effect = self.denied()
        with self.assertRaises(Unavailable):
            self.client.api("POST", "admin/cs/config", {"dataId": "one.yml"})
        self.client.opener.open.assert_called_once()

    def test_namespace_created_only_for_bootstrap_during_apply(self):
        self.client.req = dict(items={"config.yml": dict(hash="a" * 64, previous=None, unselected=False)})
        with patch.object(self.client, "api", return_value=[]) as api:
            with self.assertRaises(Invalid):
                self.client.plan()
            self.client.req["bootstrap"] = True
            plan = self.client.plan()
            self.assertTrue(plan["createNamespace"])
            self.assertTrue(all(call.args[0] == "GET" for call in api.call_args_list))
            with self.assertRaises(Invalid):
                self.client.apply(plan)
            self.client.req["authorization"] = "bootstrap"
            api.side_effect = [[], True, [{"namespace": "fixture"}], [{"namespace": "fixture"}],
                               dict(dataId="config.yml", groupName=self.client.group,
                                    namespaceId="fixture", content="concurrent change", type="yaml")]
            with self.assertRaisesRegex(Invalid, "计划已变化"):
                self.client.apply(plan)
            self.assertEqual([call.args[1] for call in api.call_args_list if call.args[0] == "POST"],
                             ["admin/core/namespace"])

    def test_admin_setup_never_targets_external_nacos(self):
        env = dict(NACOS_SERVER_ADDR="external:8848", NACOS_USERNAME="nacos", NACOS_PASSWORD="dummy")
        req = dict(group="TEST_GROUP", bootstrap=True, newBundledNacos=True)
        with patch.dict("os.environ", NACOS_USERNAME="nacos"), patch.object(
            nacos_client, "credential", return_value=("nacos", "dummy")
        ), patch.object(nacos_client, "build_opener") as factory:
            api = factory.return_value.open
            api.side_effect = self.denied()
            with self.assertRaises(HTTPError):
                nacos_client.Configs(req, env)
            self.assertEqual(api.call_count, 1)
            env["NACOS_SERVER_ADDR"] = "nacos:8848"
            for flag in ("bootstrap", "newBundledNacos"):
                api.reset_mock()
                with self.assertRaises(HTTPError):
                    nacos_client.Configs({**req, flag: False}, env)
                api.assert_called_once()
            api.side_effect = [self.denied(), reply({"code": 0}), reply({"accessToken": "new"})]
            self.assertEqual(nacos_client.Configs(req, env).token, "new")
            self.assertTrue(api.call_args_list[-2].args[0].full_url.endswith("/auth/user/admin"))

    def test_resume_after_response_loss_preserves_backup_and_skips_completed_item(self):
        config = "one.yml"
        content = "enabled: true\n"
        self.client.req = dict(plan="test-plan", items={
            config: dict(hash=digest(content.encode()), previous=None, unselected=False)
        })
        remote = {"content": "enabled: false\n", "type": "yaml"}
        previous = dict(remote)
        writes = []

        def api(method, path, params):
            if path == "admin/core/namespace/list":
                return [{"namespace": self.client.namespace}]
            if method == "GET":
                return dict(remote, dataId=config, groupName=self.client.group, namespaceId=self.client.namespace)
            writes.append(params["dataId"])
            remote.update(content=params["content"], type=params["type"])
            raise TimeoutError("response lost after server committed")

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            group = root / "cfg/nacos" / self.client.group
            group.mkdir(parents=True)
            (group / config).write_text(content)
            with patch.object(self.client, "api", api), patch.object(
                nacos_client, "Path", side_effect=lambda path: root / path.lstrip("/")
            ):
                approved = self.client.plan()
                with self.assertRaises(TimeoutError):
                    self.client.apply(approved)
                self.assertEqual(self.client.apply(approved)["steps"], {})
            self.assertEqual(writes, [config])
            backup, = (root / "backup").glob("*.json")
            self.assertEqual(json.loads(backup.read_text())["before"], previous)


if __name__ == "__main__":
    unittest.main()
