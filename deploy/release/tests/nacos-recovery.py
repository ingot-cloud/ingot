"""在已组装的工具镜像中故障注入，复验令牌过期和发布结果不确定时的续办。"""
from io import BytesIO
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError

import nacos_client
from materials import Unavailable, digest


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
