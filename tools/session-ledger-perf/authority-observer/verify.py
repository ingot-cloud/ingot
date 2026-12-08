"""Run the authority observer against the unchanged staged B Boot JARs."""

import hashlib
import json
import subprocess
import sys
import tempfile
import zipfile
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
FIXTURES = HERE / "test/com/ingot/perf/fixture"
LAUNCHER = "org.springframework.boot.loader.launch.PropertiesLauncher"
EXPORTED_FIELDS = {"caller", "endpoint", "startedAtMs", "elapsedMs", "outcome"}
EXPECTED = {
    "gateway": {
        "access": Counter(returned=2, empty=1, error=2, cancelled=1),
        "bff": Counter(returned=1),
    },
    "iam": {"access": Counter(returned=1, empty=1, error=2), "bff": Counter()},
    "bff": {"access": Counter(), "bff": Counter(returned=1, error=1)},
}
PROBES = {"gateway": "GatewayProbe", "iam": "ResourceProbe", "bff": "BffProbe"}


def expected(condition, message):
    if not condition:
        raise RuntimeError(message)


def sha256(file):
    with file.open("rb") as stream:
        digest = hashlib.sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
        return digest.hexdigest()


def run(command, log):
    with log.open("w") as stream:
        result = subprocess.run(command, stdout=stream, stderr=subprocess.STDOUT, timeout=60)
    if result.returncode:
        raise RuntimeError(f"Command failed, see {log.name}")


def fixture_jar(boot_jar, caller, scratch, proof, sources=None):
    with zipfile.ZipFile(boot_jar) as archive:
        for name in archive.namelist():
            if name.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                archive.extract(name, scratch)
    classpath = f"{scratch}/BOOT-INF/classes:{scratch}/BOOT-INF/lib/*"
    compiled = scratch / "fixture-classes"
    compiled.mkdir()
    if sources is None:
        sources = [FIXTURES / "ProbeServer.java", FIXTURES / f"{PROBES[caller]}.java"]
    run(
        ["javac", "--release", "21", "--add-modules", "jdk.httpserver", "-cp", classpath, "-d", str(compiled),
         *map(str, sources)],
        proof / f"{caller}-compile.log",
    )
    jar = scratch / "fixture.jar"
    run(["jar", "--create", "--file", str(jar), "-C", str(compiled), "."], proof / f"{caller}-jar.log")
    return jar


def export(agent, operation, recording, output, start=0, end=8_640_000_000_000_000):
    with output.open("w") as stream:
        subprocess.run(
            ["java", "-cp", str(agent), "com.ingot.perf.ExportAuthority",
             operation, str(start), str(end), str(recording)],
            stdout=stream, check=True, timeout=30,
        )
    return json.loads(output.read_text())


def verify_caller(caller, boot_jar, probe, output):
    agent = probe / "authority-observer.jar"
    with tempfile.TemporaryDirectory() as scratch:
        fixture = fixture_jar(boot_jar, caller, Path(scratch), output)
        boot = [
            f"-Dloader.main=com.ingot.perf.fixture.{PROBES[caller]}", f"-Dloader.path={fixture}",
            "-cp", str(boot_jar), LAUNCHER,
        ]
        base = ["java", "--add-modules", "jdk.httpserver", "-Xmx384m"]
        run([*base, *boot], output / f"{caller}-unobserved.log")
        recording = output / f"{caller}.jfr"
        observed = output / f"{caller}-observed.log"
        run(
            [*base, f"-javaagent:{agent}={caller}",
             f"-XX:StartFlightRecording=settings={probe / 'authority.jfc'},filename={recording},dumponexit=true",
             *boot],
            observed,
        )
        expected("Session authority observer instrumented " in observed.read_text(), "Caller was not instrumented")
        expected("observer could not" not in observed.read_text(), "Observer reported an instrumentation failure")

    result = {}
    for operation, outcomes in EXPECTED[caller].items():
        samples = export(agent, operation, recording, output / f"{caller}-{operation}.json")
        endpoint = "/inner/session-authority/access" if operation == "access" else "/inner/session-authority/bff-command"
        actual = Counter(row["outcome"] for row in samples)
        expected(actual == outcomes, f"Incorrect event outcomes for {caller}/{operation}: {actual}")
        expected(all(set(row) == EXPORTED_FIELDS and row["caller"] == caller and row["endpoint"] == endpoint
                     and row["startedAtMs"] > 0 and row["elapsedMs"] > 0 for row in samples),
                 "Invalid or additional observation fields")
        if samples:
            start = min(row["startedAtMs"] for row in samples)
            chosen = export(agent, operation, recording, output / f"{caller}-{operation}-filtered.json", start, start + 1)
            expected(chosen and all(row["startedAtMs"] == start for row in chosen), "Time window export failed")
        if operation == "access" and caller in ("gateway", "iam"):
            expected(any(row["outcome"] == "error" and row["elapsedMs"] >= 200 for row in samples),
                     "Slow caller timeout was not recorded")
        result[operation] = dict(actual)
    return {"bootJarSha256": sha256(boot_jar), "outcomes": result}


def main():
    if len(sys.argv) != 6:
        raise SystemExit("Usage: verify.py OBSERVER_DIR GATEWAY_JAR IAM_JAR BFF_JAR NEW_EVIDENCE_DIR")
    probe, gateway, iam, bff, output = [Path(arg).resolve() for arg in sys.argv[1:]]
    output.mkdir()
    results = {
        "scope": "controlled loopback HTTP through staged B Boot JAR callers",
        "observerSha256": sha256(probe / "authority-observer.jar"),
        "byteBuddySha256": sha256(probe / "byte-buddy-1.17.8.jar"),
        "jfcSha256": sha256(probe / "authority.jfc"),
        "callers": {},
    }
    for caller, boot_jar in (("gateway", gateway), ("iam", iam), ("bff", bff)):
        results["callers"][caller] = verify_caller(caller, boot_jar, probe, output)
        print(f"{caller}: unobserved behavior, instrumented behavior and JFR export verified", flush=True)
    (output / "verification.json").write_text(json.dumps(results, indent=2) + "\n")


if __name__ == "__main__":
    main()
