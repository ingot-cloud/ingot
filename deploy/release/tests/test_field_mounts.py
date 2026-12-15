"""离线构造真实单机交付模型，只向对应服务挂载一个字段密钥文件。"""
from pathlib import Path
import sys
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "release/tool"))
from materials import Invalid, service_model


class FieldMountTest(unittest.TestCase):
    def model(self, service, **values):
        templates = yaml.safe_load((ROOT / "services/docker-compose.standalone.yml").read_text())["services"]
        compose = dict(IAM_DATABASE="fixture", GATEWAY_PORT="7980", **values)
        return service_model(templates["ingot-" + service], dict(service=service, imageId="fixture"),
                             compose, "/srv/fixture", "revision", "test")

    def test_isolated_service_mounts(self):
        for service in ("iam", "member"):
            for directory in ("/etc/ingot/field-keys", "/srv/tenant/fields"):
                args = {} if directory.startswith("/etc") else dict(INGOT_FIELD_KEY_DIR=directory)
                model = self.model(service, **args)
                self.assertIn(f"INGOT_{service.upper()}_FIELD_KEYS=/run/ingot/field-keys.json", model["environment"])
                self.assertEqual(["/srv/fixture/data:/ingot-data",
                                  dict(type="bind", source=f"{directory}/{service}.json",
                                       target="/run/ingot/field-keys.json", read_only=True,
                                       bind=dict(create_host_path=False))], model["volumes"])
        for service in ("auth", "security", "gateway", "bff"):
            self.assertEqual(["/srv/fixture/data:/ingot-data"], self.model(service)["volumes"])

    def test_legacy_and_mismatched_service(self):
        args = (dict(service="iam", imageId="fixture"), {}, "/srv/fixture", "revision", "test")
        self.assertEqual(["/srv/fixture/data:/ingot-data"], service_model({}, *args)["volumes"])
        with self.assertRaises(Invalid):
            service_model(dict(environment=["INGOT_MEMBER_FIELD_KEYS=/run/ingot/field-keys.json"]), *args)

    def test_invalid_host_directories(self):
        for directory in ("", "relative", "/", "/unsafe/../config", "/etc:rw", "/tmp/$HOME"):
            with self.assertRaises(Invalid):
                self.model("iam", INGOT_FIELD_KEY_DIR=directory)
