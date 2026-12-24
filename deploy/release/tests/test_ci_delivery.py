"""核验 CI 任务选择、可信交接、原件补传及失败隔离。仅使用 Python 标准库。"""
import io
import json
from pathlib import Path
import shutil
import sys
import tarfile
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ci"))
from build import choices, files_digest, frontend_inputs, profile_properties, push_results, service_scope
from handoff import Invalid, publish, read, sha, stage, write


class Delivery(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.transfer = self.base / "transfer"
        self.proofs = self.base / "independent"
        self.store = self.base / "store"
        self.pipeline = "ci-3-10"
        self.job = self.pipeline + "-22"

    def test_file_release_scope(self):
        env = dict(CI_PROJECT_ID="3", CI_PIPELINE_ID="10", CI_JOB_ID="22", INGOT_ENV="test")

        def scope(names):
            services = choices(dict(env, INGOT_SERVICES=names))[3]
            return service_scope(services)

        previous = "gateway,auth,iam,security,member,bff"
        self.assertEqual(scope("file"), "update-file")
        self.assertEqual(scope("audit"), "update-audit")
        self.assertEqual(scope(previous + ",file,audit"), "full")
        self.assertEqual(service_scope(sorted((previous + ",file").split(",")), "CENTRAL"),
                         "update-auth-bff-file-gateway-iam-member-security")
        self.assertEqual(scope(previous), "update-auth-bff-gateway-iam-member-security")
        self.assertEqual(scope(previous + ",file"), "full")
        self.assertEqual(scope(""), "full")
        for invalid in ("file,file", "files"):
            with self.assertRaises(Invalid):
                scope(invalid)

    def build(self, env="test"):
        m = dict(
            buildId=self.job,
            kind="standard",
            environment="test",
            version="2.0.0",
            platformId="arm64",
            scope="update-gateway",
            transport="offline",
            commit="a" * 40,
            createdAt="2026-12-06T00:00:00Z",
            services=[dict(service="gateway", version="2.0.0")],
        )
        archive = self.base / "ingot-fixture.tar.gz"
        with tarfile.open(archive, "w:gz") as tar:
            data = json.dumps(m).encode()
            member = tarfile.TarInfo("ingot-fixture/manifest.json")
            member.size = len(data)
            tar.addfile(member, io.BytesIO(data))
        write(
            self.base / "result.json",
            dict(
                archive="/previous/worker/" + archive.name,
                size=archive.stat().st_size,
                sha256=sha(archive),
                kind=m["kind"],
                environment="test",
                buildId=self.job,
                batch=None,
            ),
        )
        return stage(
            self.base / "result.json",
            self.transfer,
            self.proofs,
            self.job,
            env,
            "standard",
            self.job,
            m["scope"],
            "builder",
            {},
        )

    def archive(self):
        return publish(self.transfer, self.proofs, self.store, "test", self.pipeline)

    def test_runner_profile_uses_environment_root_and_records_selected_age(self):
        audit = {}
        tool = self.base / "ingot-age"
        tool.write_text("#!/bin/sh\nexit 0\n")
        tool.chmod(0o700)
        profile = dict(includeEnvironment=True, ageTool=str(tool), envRoot=str(self.base),
                       frontendTrust=str(self.base / "policy.json"), frontend={})
        props = profile_properties(profile, "deliver", "REUSE", audit)
        self.assertEqual(props["envRoot"], str(self.base))
        self.assertEqual(profile_properties({"envRoot": str(self.base)}, "package", "", {})["envRoot"],
                         str(self.base))
        self.assertEqual(props["frontendTrust"], profile["frontendTrust"])
        self.assertNotIn("frontend", props)
        self.assertEqual(props["ageTool"], str(tool.resolve()))
        self.assertEqual(audit, {"ageToolSha256": sha(tool)})
        tool.chmod(0o600)
        with self.assertRaisesRegex(Invalid, "可执行"):
            profile_properties(profile, "deliver", "REUSE", {})

    def test_runner_rejects_retired_and_inapplicable_inputs(self):
        for profile in ({"envDir": "/tmp/test"}, {"envRoot": "relative"}, {"envRoot": True},
                        {"registry": "unused"}, {"platform": "linux/amd64"}):
            with self.subTest(profile=profile), self.assertRaises(Invalid):
                profile_properties(profile, "deliver", "REUSE", {})
        with self.assertRaises(Invalid):
            profile_properties({"includeEnvironment": True}, "package", "", {})
        audit = {}
        self.assertEqual(profile_properties({}, "deliver", "OFFLINE", audit), {"includeEnvironment": False})
        self.assertEqual(audit, {})

    def test_upload_retry_and_tamper(self):
        proof = self.build()
        self.assertEqual(self.archive(), self.archive())
        recorded = self.store / proof["key"] / proof["archive"]
        self.assertEqual(sha(recorded), proof["sha256"])
        recorded.write_bytes(b"incomplete")
        with self.assertRaises(Invalid):
            self.archive()
        self.assertEqual(recorded.read_bytes(), b"incomplete")
        self.assertEqual(sha(self.transfer / proof["archive"]), proof["sha256"])

    def test_independent_proof_and_cross_job_scope(self):
        self.build()
        with self.assertRaises(Invalid):
            publish(self.transfer, self.proofs, self.store, "test", "ci-3-11")
        with self.assertRaises(Invalid):
            publish(self.transfer, self.proofs, self.store, "prod", self.pipeline)
        path = self.transfer / "release.json"
        forged = read(path)
        forged["scope"] = "full"
        write(path, forged)
        with self.assertRaises(Invalid):
            self.archive()
        self.assertFalse(self.store.exists())

    def test_wrong_environment_or_missing_input(self):
        with self.assertRaises(Invalid):
            self.build("prod")
        self.build()
        (self.transfer / "result.json").unlink()
        with self.assertRaises(Invalid):
            self.archive()

    def test_frontend_pinned_source_and_dist_snapshot(self):
        directory = self.base / "dist"
        directory.mkdir()
        (directory / "index.html").write_text("fixture")
        pin = dict(
            directory=str(directory), source="front-123", version="1.0", sha256=files_digest(directory)
        )
        data = {"platform": pin, "proxy": pin}
        props = {}
        r = frontend_inputs(data, self.base / "stage", props)
        self.assertEqual(r["platform"]["source"], "front-123")
        (directory / "index.html").write_text("changed")
        with self.assertRaises(Invalid):
            frontend_inputs(data, self.base / "again", {})
        self.assertEqual((Path(props["platformDist"]) / "index.html").read_text(), "fixture")
        shutil.rmtree(directory)
        with self.assertRaises(Invalid):
            frontend_inputs(data, self.base / "missing", {})

    def test_partially_pushed_batch(self):
        for path, row in {
            "2.0/gateway/arm64/image.json": dict(pushStatus="started", inputs="private-build-path"),
            "tools/arm64/tool.json": dict(
                pushStatus="verified", repoDigest="registry/tool@sha256:" + "a" * 64
            ),
            "2.0/iam/arm64/image.json": dict(imageId="local-only"),
        }.items():
            target = self.base / path
            target.parent.mkdir(parents=True)
            write(target, row)
        self.assertEqual(
            push_results(self.base),
            [
                dict(service="gateway", arch="arm64", status="started"),
                dict(service="deploy-tools", arch="arm64", status="verified", digest="sha256:" + "a" * 64),
            ],
        )

    def test_explicit_prod_and_service_selection(self):
        e = dict(
            CI_PROJECT_ID="3",
            CI_PIPELINE_ID="10",
            CI_JOB_ID="22",
            INGOT_ENV="test",
            INGOT_SERVICES="gateway",
        )
        self.assertEqual(choices(e), ("test", "package", "", ["gateway"], self.job))
        with self.assertRaises(Invalid):
            choices(dict(e, INGOT_ENV="prod"))
        with self.assertRaises(Invalid):
            choices(dict(e, INGOT_ACTION="package", INGOT_MODE="ONLINE"))
        with self.assertRaises(Invalid):
            choices(dict(e, INGOT_SERVICES="gateway,gateway"))
        self.assertEqual(
            choices(
                dict(
                    e,
                    INGOT_ENV="prod",
                    CI_COMMIT_REF_PROTECTED="true",
                    INGOT_ACTION="deliver",
                    INGOT_MODE="REUSE",
                )
            )[2],
            "REUSE",
        )


if __name__ == "__main__":
    unittest.main()
