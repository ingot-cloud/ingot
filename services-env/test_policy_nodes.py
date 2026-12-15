"""使用真实 Auth bootJar 中的验证器，在独立 JVM 逐秒验证签名策略和租约。"""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time
import unittest
import zipfile

import lifecycle as control
from test_lifecycle import CALLERS, NODES, site_fixture

JAR = os.environ.get("LEDGER_TEST_AUTH_JAR")
SOURCE = Path(__file__).parent / "PolicyProbe.java"


@unittest.skipUnless(JAR, "requires locally built Auth bootJar")
class NodeTest(unittest.TestCase):
    def test_partition(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            site, _, home, pin = site_fixture(folder)
            with zipfile.ZipFile(JAR) as archive:
                for item in archive.namelist():
                    if item.startswith("BOOT-INF/lib/") and item.endswith(".jar"):
                        (folder / Path(item).name).write_bytes(archive.read(item))
            cp = str(folder) + os.pathsep + str(folder / "*")
            subprocess.run(["javac", "-proc:none", "-cp", cp, "-d", directory, str(SOURCE)], check=True, timeout=60)
            signer = control.Ed25519PrivateKey.from_private_bytes((home/"policy.key").read_bytes())
            rules = control.initial(site, control.SUITES)["rules"]
            processes = {}
            env = dict(os.environ, INGOT_TRUST_SCOPE=site["scope"], INGOT_TRUST_ANCHOR=site["anchor"],
                       TEST_LEGACY=control.b64(secrets.token_bytes(32)))
            for name in CALLERS:
                env["INGOT_MAC_" + name.encode().hex() + "_" + b"next".hex()] = control.b64(secrets.token_bytes(32))

            def send(node, revision, now):
                target = folder / node
                body = dict(issued=now, expires=now+60, scope=site["scope"], rules=rules, revision=revision,
                            state=control.digest(rules))
                if revision > 0:
                    approval = dict(instance=site["instance"], requestId="ticket", action="revoke",
                                    kid="first", targetKid=None, expires=now + 60)
                    body["jwtApprovals"] = [approval, dict(approval, requestId="expired", expires=now)]
                seal = dict(scope=site["scope"], revision=revision, state=body["state"], policy=control.digest(body))
                control.atomic(target/"latest.json", control.signed(signer, seal))
                control.atomic(target/"policy.json", control.signed(signer, body))

            def check(node, command):
                process = processes[node]
                process.stdin.write(command + "\n")
                process.stdin.flush()
                self.assertEqual("PASS", process.stdout.readline().strip(), (node, command))

            def launch(node):
                target = folder/node
                target.mkdir()
                process = subprocess.Popen(["java", "-Xmx96m", "-XX:ActiveProcessorCount=1", "-cp", cp, "PolicyProbe"],
                    cwd=directory, env=dict(env, INGOT_TRUST_FILE=str(target/"policy.json"),
                    INGOT_TRUST_CHECKPOINT=str(target/"latest.json")), text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
                processes[node] = process
                self.assertEqual("READY", process.stdout.readline().strip())

            try:
                with ThreadPoolExecutor(len(NODES)) as pool:
                    list(pool.map(launch, NODES))
                for node in NODES:
                    send(node, 0, int(time.time()))
                    check(node, "legacy")
                for name in CALLERS:
                    rules["hmac-"+name].update(active="next", history={"v1": int(time.time())+180}, suite="HS256-v2")
                rules["field-iam"].update(active="d2", history={"d1": 0}, suite="SM4GCM",
                                          used={"d1": "AES256GCM", "d2": "SM4GCM"})
                start = int(time.time())
                for node in NODES:
                    send(node, 1, start)
                time.sleep(1.3)
                for node in NODES:
                    check(node, "overlap")
                for name, item in rules.items():
                    if name.startswith("hmac-") or name in {"jwt", "ledger", "h2", "field-iam"}:
                        item["blocked"] = [site["rules"][name]["active"]]
                revoked = int(time.time())
                for node in NODES[:-1]:
                    send(node, 2, revoked)
                time.sleep(1.3)
                for node in NODES[:-1]:
                    check(node, "blocked")
                print("online latency bound", round(time.time()-revoked, 2), flush=True)
                check("worker", "overlap")
                for group, issued, before in [(["worker"], start, "overlap"), (NODES[:-1], revoked, "blocked")]:
                    time.sleep(max(0, issued+59.1-time.time()))
                    for node in group:
                        check(node, before)
                    time.sleep(max(0, issued+60.01-time.time()))
                    for node in group:
                        check(node, "expired")
                        print(node, "expired", round(time.time()-issued, 2), flush=True)
                for node in NODES:
                    send(node, 2, int(time.time()))
                time.sleep(1.3)
                for node in NODES:
                    check(node, "blocked")
            finally:
                for process in processes.values():
                    process.stdin.close()
                    try:
                        process.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()
                    process.stdout.close()


if __name__ == "__main__":
    unittest.main()
