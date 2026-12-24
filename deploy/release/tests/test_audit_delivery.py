"""用合成的主机回执核对集中审计的启停顺序和重试边界。"""
import copy
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
sys.path[:0] = [str(ROOT / p) for p in ("deploy/release/tool", "deploy/services")]
import change_plan
import instance
import materials
import preflight


def deployment(mode):
    names = instance.ORDER if mode == "CENTRAL" else instance.SERVICES
    rows = {s: dict(image=dict(imageId=s), signature=mode, model={}, targets={}, inputs={}, historical={})
            for s in names}
    return dict(id=mode, services=rows, frontend={}, auditMode=mode, external={}, incarnation="test")


class AuditDelivery(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        path = Path(temp.name)
        self.ctx = SimpleNamespace(owner="fixture", instance="site", env="test", count=1, interval=0,
                                   timeout=0, service="", target="", plan="")
        self.enterContext(patch.object(instance, "ctx", self.ctx, create=True))
        self.enterContext(patch.multiple(instance, RELEASES=path, STATE=path, PENDING=path / "pending.json",
                                         host=self.host, observe=lambda: copy.deepcopy(self.live),
                                         record=lambda name: self.prior, current=lambda: self.prior,
                                         validate_assets=lambda *_: None, ensure_images=lambda *_: None,
                                         external=lambda *_: None))
        self.actions = []
        self.failing = None

    def host(self, verb, *args):
        if verb == "compose" and args[1] == "up":
            name = args[2].removeprefix("ingot-")
            self.actions.append(name)
            self.live[name] = self.container(name, self.target)
        if verb == "retire-audit":
            self.assertEqual(args, (self.live["audit"]["id"],))
            self.actions.append(verb)
            del self.live["audit"]

    def container(self, name, mode):
        return dict(id=name + mode, started="now", revision=mode, image=name, status="running",
                    health="starting" if self.failing == name else "healthy")

    def transition(self, source, target):
        self.prior = deployment(source)
        self.target = target
        self.live = {s: self.container(s, source) for s in self.prior["services"]}
        materials.write(instance.STATE / "live.json",
                        dict(record=source, containers=instance.container_ids(self.live)))
        desired = deployment(target)
        return instance.begin(desired, self.prior, desired["services"], self.live, "upgrade", "plan", "pkg")

    def test_wait_before_starting_sources(self):
        attempt = self.transition("LOCAL", "CENTRAL")
        self.failing = "audit"
        with self.assertRaisesRegex(materials.Invalid, "超时 audit"):
            instance.proceed(attempt)
        self.assertEqual(self.actions, ["audit"])
        self.live["audit"]["health"] = "healthy"
        with self.assertRaises(instance.Pending):
            instance.proceed(attempt)
        self.assertEqual(self.actions, instance.ORDER)

    def test_retire_after_health_and_resume(self):
        attempt = self.transition("CENTRAL", "OFF")
        self.failing = "iam"
        with self.assertRaisesRegex(materials.Invalid, "超时 iam"):
            instance.proceed(attempt)
        self.assertIn("audit", self.live)
        self.live["iam"]["health"] = "healthy"
        for _ in range(2):
            with self.assertRaises(instance.Pending):
                instance.proceed(attempt)
        self.assertEqual(self.actions, instance.ORDER[1:] + ["retire-audit"])
        self.assertNotIn("audit", attempt["verifiedLive"])

    def test_reject_replaced_container(self):
        attempt = self.transition("CENTRAL", "LOCAL")
        self.live["audit"]["id"] = "replacement"
        with self.assertRaisesRegex(materials.Invalid, "审计容器已变化"):
            instance.proceed(attempt)
        self.assertFalse(self.actions)

    def test_cross_mode_rollback_is_atomic(self):
        for source, target in (("CENTRAL", "OFF"), ("LOCAL", "CENTRAL")):
            self.transition(source, target)
            self.ctx.target = target
            with patch.object(instance, "record", return_value=deployment(target)):
                self.ctx.service = "iam"
                with self.assertRaisesRegex(materials.Invalid, "整套恢复"):
                    instance.rollback(self.prior, None)
                self.ctx.service = ""
                plan = instance.rollback(self.prior, None)
                self.assertEqual(set(plan["scope"]), set(deployment(target)["services"]))

    def test_initialization_only_for_added_audit_database(self):
        package = instance.RELEASES
        needed = ("audit", "iam")
        materials.write(package / "nacos/requirements.json", dict(group="TEST_GROUP", imports={s: [] for s in needed}))
        materials.write(package / "manifest.json", dict(files={
            f"databases/contracts/{s}.json": {"sha256": "a"*64} for s in needed}))
        rows = {s: dict(targets={s + "/mysql": ["mysql", 3306, "db_" + s]}, migrations={}) for s in needed}
        def initializable(selected, prior, upgrade):
            requests = change_plan.requests("db", selected, rows, prior, lambda _: package, False, upgrade)
            return [s for s, _, request, _ in requests if request["fresh"]]
        self.assertEqual(initializable(needed, deployment("LOCAL"), True), ["audit"])
        self.assertFalse(initializable(needed, deployment("CENTRAL"), True))
        self.assertFalse(initializable(["audit"], deployment("OFF"), True))
        self.assertFalse(initializable(needed, deployment("OFF"), False))

    def test_mode_and_credentials(self):
        self.assertEqual(instance.audit_mode({}), "LOCAL")
        with self.assertRaises(materials.Invalid):
            instance.audit_mode({"auditMode": "invalid"})
        source = dict(AUDIT_MODE="CENTRAL", AUDIT_IAM_KEY="i"*32)
        center = dict(source, AUDIT_FILE_KEY="f"*32, AUDIT_DATABASE_USER="test", AUDIT_DATABASE_PASSWORD="test")
        self.assertFalse(preflight.audit_issues({"audit": center, "iam": source}))
        self.assertTrue(preflight.audit_issues({"audit": center, "iam": dict(source, AUDIT_IAM_KEY="j"*32)}))
        self.assertTrue(preflight.audit_issues({"bff": source}))
        self.assertTrue(preflight.audit_issues({"iam": dict(source, AUDIT_MODE="OFF")}))
