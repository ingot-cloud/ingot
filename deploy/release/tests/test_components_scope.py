"""只含中间件或前端的包：沿用已验证基线的服务，只合并包内组件。"""
import copy
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tool"))
import instance
from materials import Invalid

IMAGE = "sha256:" + "a" * 64
PLATFORM = "linux/amd64"


class ComponentsScopeTest(unittest.TestCase):
    def test_components_preserve_audit_mode(self):
        self.baseline["auditMode"] = "CENTRAL"
        self.manifest["auditMode"] = "OFF"
        self.assertEqual(instance.candidate(self.manifest, self.baseline, False)["auditMode"], "CENTRAL")

    def setUp(self):
        instance.ctx = SimpleNamespace(
            env="test", platform=PLATFORM, tool=IMAGE, bundle="b" * 64, input=False
        )
        self.addCleanup(delattr, instance, "ctx")
        mysql = dict(
            state="included",
            version="8.0.44",
            dependencies=[],
            images=[dict(platform=PLATFORM, imageId=IMAGE, reference="registry.example/mysql:8.0.44")],
        )
        self.manifest = dict(
            schema=1,
            environment="test",
            profile="test",
            transport="offline",
            scope="components",
            phase="P5",
            services=[],
            tools=[dict(platform=PLATFORM, imageId=IMAGE)],
            components=dict(mysql=mysql, redis=dict(state="external")),
        )
        self.baseline = dict(
            id="deploy-1",
            incarnation="instance-1",
            services=dict(iam=dict(bundle="c" * 64, signature="s1"), auth=dict(bundle="c" * 64, signature="s2")),
            frontend=dict(platform=dict(bundle="c" * 64, definition=dict(version="1.0.0"))),
            middleware=dict(redis=dict(bundle="c" * 64, transport="offline", definition=dict(version="8.2.0"))),
        )

    def test_services_and_identity_are_carried_over(self):
        before = copy.deepcopy(self.baseline)
        result = instance.candidate(self.manifest, self.baseline, False)
        self.assertEqual(result["services"], before["services"])
        self.assertEqual(result["incarnation"], "instance-1")
        self.assertEqual(result["frontend"], before["frontend"])
        self.assertEqual(result["tool"], "b" * 64)
        self.assertEqual(result["middleware"]["mysql"]["bundle"], "b" * 64)
        self.assertEqual(result["middleware"]["mysql"]["definition"]["version"], "8.0.44")
        self.assertEqual(result["middleware"]["redis"], before["middleware"]["redis"])
        self.assertEqual(self.baseline, before)

    def test_frontend_only_package(self):
        self.manifest["components"] = dict(tenant=dict(state="included", version="2.0.0"))
        result = instance.candidate(self.manifest, self.baseline, False)
        self.assertEqual(result["frontend"]["tenant"], dict(bundle="b" * 64, definition=dict(state="included", version="2.0.0")))
        self.assertEqual(result["frontend"]["platform"]["bundle"], "c" * 64)
        self.assertEqual(result["middleware"], self.baseline["middleware"])

    def test_requires_verified_baseline(self):
        with self.assertRaisesRegex(Invalid, "已验证的实例基线"):
            instance.candidate(self.manifest, None, False)

    def test_refuses_instance_configuration(self):
        instance.ctx.input = True
        with self.assertRaisesRegex(Invalid, "不接收实例配置"):
            instance.candidate(self.manifest, self.baseline, False)

    def test_refuses_empty_package(self):
        self.manifest["components"]["mysql"]["state"] = "external"
        with self.assertRaisesRegex(Invalid, "没有服务，也没有中间件或前端"):
            instance.validate_manifest(self.manifest)

    def test_scope_must_match_content(self):
        for scope in ("full", "update-iam"):
            self.manifest["scope"] = scope
            with self.assertRaisesRegex(Invalid, "包范围不一致"):
                instance.validate_manifest(self.manifest)
        self.manifest["scope"] = "components"
        self.manifest["services"] = [
            dict(service="iam", platform=PLATFORM, imageId=IMAGE)
        ]
        with self.assertRaisesRegex(Invalid, "包范围不一致"):
            instance.validate_manifest(self.manifest)

    def test_foreign_platform_component_is_refused(self):
        self.manifest["components"]["mysql"]["images"][0]["platform"] = "linux/arm64"
        with self.assertRaisesRegex(Invalid, "主机不能原生运行全部目标镜像"):
            instance.validate_manifest(self.manifest)


if __name__ == "__main__":
    unittest.main()
