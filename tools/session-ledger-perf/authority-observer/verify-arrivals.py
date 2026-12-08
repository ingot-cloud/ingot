"""Verify HTTP arrival recording using the stock server libraries in the staged A or B Boot jars."""

import json
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import subprocess
import sys
import tempfile
import time

from verify import FIXTURES, LAUNCHER, expected, fixture_jar, sha256

PROBES = {"gateway": "GatewayIngressProbe", "auth": "AuthIngressProbe"}


def ready(process):
    for line in process.stdout:
        if line.strip() == "ready":
            return
    raise RuntimeError("Ingress fixture exited before it was ready")


def exercise(probe, jars, fixtures, scratch, output, observe):
    processes = {}
    try:
        for service, main in PROBES.items():
            command = ["java", "-Xmx256m", f"-Djava.io.tmpdir={scratch / service}"]
            if observe:
                command += [f"-javaagent:{probe / 'authority-observer.jar'}={service}+arrivals",
                            f"-XX:StartFlightRecording=settings={probe / 'authority.jfc'},"
                            f"filename={output / (service + '.jfr')},dumponexit=true"]
            command += [f"-Dloader.main=com.ingot.perf.fixture.{main}", f"-Dloader.path={fixtures[service]}",
                        "-cp", str(jars[service]), LAUNCHER]
            processes[service] = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                                   stderr=subprocess.STDOUT, text=True)
        with ThreadPoolExecutor(max_workers=2) as waiters:
            ready_tasks = [waiters.submit(ready, process) for process in processes.values()]
            try:
                for task in ready_tasks:
                    task.result(timeout=25)
            except BaseException:
                for process in processes.values():
                    if process.poll() is None:
                        process.kill()
                raise
        start = time.time_ns() // 1_000_000 + 1_800
        for process in processes.values():
            process.stdin.write(f"{start}\n")
            process.stdin.flush()
        for service, process in processes.items():
            log, _ = process.communicate(timeout=20)
            (output / f"{service}-{'observed' if observe else 'unobserved'}.log").write_text(log)
            expected(process.returncode == 0, f"{service} ingress fixture responses changed or execution failed")
        return start
    finally:
        for process in processes.values():
            if process.poll() is None:
                process.kill()
                process.wait(timeout=5)


def main():
    if len(sys.argv) != 5:
        raise SystemExit("Usage: verify-arrivals.py OBSERVER_DIR GATEWAY_JAR AUTH_JAR NEW_EVIDENCE_DIR")
    probe, gateway, auth, output = [Path(arg).resolve() for arg in sys.argv[1:]]
    output.mkdir()
    jars = {"gateway": gateway, "auth": auth}
    with tempfile.TemporaryDirectory() as temp:
        scratch = Path(temp)
        fixtures = {}
        for service, main in PROBES.items():
            work = scratch / service
            work.mkdir()
            sources = [FIXTURES / f"{name}.java" for name in ("IngressClient", main)]
            fixtures[service] = fixture_jar(jars[service], service, work, output, sources=sources)
        exercise(probe, jars, fixtures, scratch, output, observe=False)
        start = exercise(probe, jars, fixtures, scratch, output, observe=True)

    def extract(window_start, gateway_path, auth_path):
        return subprocess.run(["java", "-cp", str(probe / "authority-observer.jar"), "com.ingot.perf.ExportArrivals",
                               str(window_start), "2", str(gateway_path), str(auth_path)],
                              capture_output=True, text=True, timeout=15)

    gateway_jfr = output / "gateway.jfr"
    auth_jfr = output / "auth.jfr"
    export = extract(start, gateway_jfr, auth_jfr)
    expected(export.returncode == 0, export.stderr)
    arrivals = json.loads(export.stdout)
    expected(arrivals == [{"offsetSeconds": 0, "gateway": 3, "refresh": 3},
                          {"offsetSeconds": 1, "gateway": 0, "refresh": 0}], "Unexpected arrival buckets")
    expected(extract(start - 10_000, gateway_jfr, auth_jfr).returncode != 0, "Incomplete window was accepted")
    expected(extract(start, gateway_jfr, gateway_jfr).returncode != 0, "Duplicate recording was accepted")
    expected(json.loads(extract(start, gateway_jfr, "--no-refresh").stdout)[0]["refresh"] == 0,
             "Zero-RT baseline export failed")
    for recording in (gateway_jfr, auth_jfr):
        events = subprocess.check_output(["jfr", "print", "--json", "--events", "com.ingot.perf.ArrivalEvent",
                                          str(recording)], text=True, timeout=15)
        expected("private-probe" not in events and "private-query" not in events, "Ingress fields were exposed")
    proof = {"startsAtMs": start, "arrivals": arrivals, "bootJarSha256": {name: sha256(jar) for name, jar in jars.items()},
             "observerSha256": sha256(probe / "authority-observer.jar"), "jfcSha256": sha256(probe / "authority.jfc")}
    (output / "verification.json").write_text(json.dumps(proof, indent=2) + "\n")
    print("Both HTTP pipelines, outcomes without/with the observer, per-second export and coverage checks passed.")


if __name__ == "__main__":
    main()
