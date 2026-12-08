"""Sample an isolated Docker test run and pause it on sustained P02 resource saturation."""

import argparse
from collections import deque
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from functools import partial
import json
import math
import os
from pathlib import Path
import re
import select
import subprocess
from tempfile import NamedTemporaryFile
import time

from dependency_probes import (
    absolute_path, disk_probe, ledger_state, mysql_probe, mysql_state, recovery_identity_state, redis_probe,
)


HERE = Path(__file__).resolve().parent
STEP_SECONDS = 5
STEP_MS = 1_000 * STEP_SECONDS
MAX_SKEW_MS = 750
SATURATION = 0.90
SATURATION_MS = 30_000
REQUIRED_POOLS = {"auth", "iam", "member", "security"}
POOL_COUNTERS = ("active", "maximum", "idle", "waiting", "waitCount", "waitNanos")
JVM_COUNTERS = ("cpuNanos", "gcCount", "gcMillis")
DEPENDENCY_FAMILIES = ("disks", "mysqlState", "ledger", "redis")
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
ALIAS = re.compile(r"[A-Za-z][A-Za-z0-9_-]{0,63}")


def now_ms():
    return time.time_ns() // 1_000_000


def exec_prefix(spec):
    container, context = spec["container"], spec.get("context")
    if not NAME.fullmatch(container) or (context is not None and not NAME.fullmatch(context)):
        raise ValueError("Invalid Docker container or context")
    docker = ["docker"] if context is None else ["docker", "--context", context]
    return [*docker, "exec", "-i", container]


def cpu_sample(prefix, script):
    before = now_ms()
    result = subprocess.check_output([*prefix, "sh", "-s"], input=script, text=True, timeout=3)
    after = now_ms()
    raw = json.loads(result)
    counters = {key: raw[key] for key in ("cpuSeconds", "vcpus", "throttledSeconds")}
    if not all(math.isfinite(value) and value >= 0 for value in counters.values()) or not counters["vcpus"]:
        raise ValueError("Invalid cgroup CPU counters")
    return dict(counters, sampledAtMs=(before + after) // 2, readDurationMs=after - before)


def jvm_source(spec):
    pid = spec.get("pid", 1)
    if type(pid) is not int or pid <= 0:
        raise ValueError("Invalid JVM process ID")
    return (*exec_prefix(spec), str(pid))


class JvmProbe:
    def __init__(self, source, pool, runtime):
        *prefix, pid = source
        mode = ["pool-runtime" if pool else "runtime"] if runtime else []
        self.fields = ("sampledAtMs", *(POOL_COUNTERS if pool else ()), *(JVM_COUNTERS if runtime else ()))
        self.process = subprocess.Popen(
            [*prefix, "java", "-Xmx64m", "-XX:+UseSerialGC", "/tmp/DruidPoolSnapshot.java", pid, *mode],
            text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        )

    def sample(self, timeout=3):
        self.process.stdin.write("sample\n")
        self.process.stdin.flush()
        if not select.select([self.process.stdout], [], [], timeout)[0]:
            raise TimeoutError("Application JVM probe timed out")
        raw = json.loads(self.process.stdout.readline())
        counters = {key: raw[key] for key in self.fields}
        if not all(type(value) is int and value >= 0 for value in counters.values()) or not counters.get("maximum", 1):
            raise ValueError("Invalid application JVM sample")
        return counters

    def close(self):
        self.process.stdin.close()
        try:
            self.process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait(timeout=3)
        self.process.stdout.close()


class SaturationWatch:
    def __init__(self):
        self.previous = None
        self.hot_since = {}

    def observe(self, target_ms, snapshot):
        previous_time, previous = self.previous or (None, None)
        self.previous = (target_ms, snapshot)
        if previous_time is None or target_ms - previous_time != STEP_MS:
            self.hot_since.clear()
            previous = None
        values = {("pool", name): (row["active"] / row["maximum"], target_ms)
                  for name, row in snapshot["pools"].items()}
        if previous:
            for name, row in snapshot["mysql"].items():
                old = previous["mysql"][name]
                delta = row["cpuSeconds"] - old["cpuSeconds"]
                elapsed = (row["sampledAtMs"] - old["sampledAtMs"]) / 1_000
                if delta < 0 or row["vcpus"] != old["vcpus"] or elapsed <= 0:
                    raise ValueError("MySQL CPU counter reset or quota change")
                values["mysql", name] = (delta / (elapsed * row["vcpus"]), previous_time)
        for key, (fraction, interval_start) in values.items():
            if fraction < SATURATION - 1e-9:
                self.hot_since.pop(key, None)
                continue
            first = self.hot_since.setdefault(key, interval_start)
            if target_ms - first >= SATURATION_MS:
                family, name = key
                return dict(family=family, source=name, firstSampleAtMs=first,
                            throughSampleAtMs=target_ms, fraction=fraction)
        return None


class RunLog:
    def __init__(self, path, evidence, first_phase):
        self.path = path
        self.evidence = evidence
        self.cursor = 0
        self.run_id = None
        self.windows = deque()
        self.stopped = set()
        self.done = False
        self.first_phase = first_phase

    def poll(self):
        if not self.path.exists():
            return
        with self.path.open(encoding="utf-8") as stream:
            stream.seek(self.cursor)
            while (line := stream.readline()).endswith("\n"):
                self.cursor = stream.tell()
                record = json.loads(line)
                kind = record["type"]
                if self.run_id is None:
                    if kind != "run" or not record.get("runId"):
                        raise ValueError("Missing load run header")
                    self.run_id = record["runId"]
                if record["runId"] != self.run_id:
                    raise ValueError("Resource capture received mixed run IDs")
                if kind == "window":
                    if self.first_phase is None or record["phase"] == self.first_phase:
                        self.first_phase = None
                        self.windows.append(record)
                elif kind == "window_end" and record.get("stopReason"):
                    self.stopped.add(record["phase"])
                elif kind in ("stop", "complete"):
                    self.done = True

    def wait_for_window(self, wait_seconds):
        deadline = time.monotonic() + wait_seconds
        while True:
            self.poll()
            if self.windows:
                return self.windows.popleft()
            if self.done:
                return None
            if time.monotonic() >= deadline:
                raise TimeoutError("No new load window appeared")
            time.sleep(0.05)

    def write(self, event):
        self.evidence.write(json.dumps(dict(event, runId=self.run_id), allow_nan=False) + "\n")
        self.evidence.flush()


def signal_stop(path, directive):
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent) as tmp:
        json.dump(directive, tmp, allow_nan=False)
        tmp.flush()
        os.link(tmp.name, path)


def dependency_sources(plan, prefixes):
    sql = (HERE / "mysql-observe.sql").read_text()
    member_sql, marker, ledger_sql = sql.partition("-- Ledger sections (Auth database only).")
    if not marker:
        raise ValueError("MySQL probe sections are missing")
    sources = {}
    floors = {}
    for name, spec in plan["mysql"].items():
        path = spec.get("dataPath")
        if path is not None:
            sources.setdefault("disks", {})[name] = partial(disk_probe, prefixes[name], absolute_path(path))
        if "minFreeBytes" in spec:
            floor = spec["minFreeBytes"]
            if path is None or type(floor) is not int or floor <= 0:
                raise ValueError("A disk floor requires a data path and positive byte count")
            floors[name] = floor
        if "mysqlOptionFile" in spec:
            sources.setdefault("mysqlState", {})[name] = partial(
                mysql_probe, prefixes[name], absolute_path(spec["mysqlOptionFile"]), member_sql, mysql_state)
    if "ledger" in plan:
        spec = plan["ledger"]
        if not NAME.fullmatch(spec["database"]):
            raise ValueError("Invalid Auth database name")
        sources["ledger"] = {"auth": partial(mysql_probe, exec_prefix(spec), absolute_path(spec["mysqlOptionFile"]),
                                            ledger_sql, ledger_state, spec["database"])}
    if "redis" in plan:
        spec = plan["redis"]
        user, port = spec["user"], spec.get("port", 6379)
        if not NAME.fullmatch(user) or type(port) is not int or not 0 < port <= 65535:
            raise ValueError("Invalid Redis ACL user or port")
        sources["redis"] = {"cache": partial(redis_probe, exec_prefix(spec),
                                             absolute_path(spec["passwordFile"]), user, port)}
    return sources, floors


def disk_stop(snapshot, floors, target_ms):
    for name, floor in floors.items():
        row = snapshot["disks"][name]
        if row["status"] == "ok" and row["availableBytes"] <= floor:
            return dict(family="disk", source=name, throughSampleAtMs=target_ms,
                        availableBytes=row["availableBytes"], minFreeBytes=floor)
    return None


def identity_recovery_probe(plan):
    spec = plan.get("ledger", {})
    phases = spec.get("recoveryPhases")
    if phases is None:
        return None, set()
    iam = spec.get("iamDatabase")
    if not isinstance(phases, list) or not phases or not all(ALIAS.fullmatch(name) for name in phases):
        raise ValueError("Identity readout needs the registered recovery phases")
    if not isinstance(iam, str) or not NAME.fullmatch(iam):
        raise ValueError("Identity readout needs the verified IAM database name")
    sql = (HERE / "mysql-recovery-identities.sql").read_text().replace("__IAM_DATABASE__", f"`{iam}`")
    probe = partial(mysql_probe, exec_prefix(spec), absolute_path(spec["mysqlOptionFile"]),
                    sql, recovery_identity_state, spec["database"])
    return probe, set(phases)


def capture(plan, client_path, output_path):
    mysql = plan["mysql"]
    pools = plan["pools"]
    applications = plan.get("applications", {})
    generator = plan.get("generatorContainer")
    if not mysql or not REQUIRED_POOLS.issubset(pools) or not all(
            ALIAS.fullmatch(name) for name in [*mysql, *pools, *applications]):
        raise ValueError("Missing or invalid resource source labels")
    prefixes = {name: exec_prefix(spec) for name, spec in mysql.items()}
    if len({tuple(prefix) for prefix in prefixes.values()}) != len(mysql):
        raise ValueError("Duplicate MySQL sources")
    pool_sources = {name: jvm_source(spec) for name, spec in pools.items()}
    app_sources = {name: jvm_source(spec) for name, spec in applications.items()}
    sources = pool_sources | app_sources
    if any(pool_sources[name] != app_sources[name] for name in pools.keys() & applications.keys()):
        raise ValueError("An application's pool and JVM must use the same source")
    if len(set(sources.values())) != len(sources):
        raise ValueError("Duplicate application JVM sources")
    generator_prefix = exec_prefix(generator) if generator else None
    dependencies, disk_floors = dependency_sources(plan, prefixes)
    identity_probe, identity_phases = identity_recovery_probe(plan)
    wait_seconds = plan.get("waitSeconds", 900)
    if type(wait_seconds) is not int or wait_seconds <= 0:
        raise ValueError("Invalid window wait time")
    ready_path = Path(plan["readyFile"]).resolve()
    stop_path = Path(plan["stopFile"]).resolve()
    if len({client_path.resolve(), output_path.resolve(), ready_path, stop_path}) != 4 or ready_path.exists() or stop_path.exists():
        raise ValueError("The capture requires distinct paths and new ready and stop files")
    watched = SaturationWatch()
    script = (HERE / "mysql-cpu.sh").read_text()
    with ExitStack() as lifetime:
        output = lifetime.enter_context(output_path.open("x", encoding="utf-8"))
        log = RunLog(client_path, output, plan.get("firstPhase"))
        probes = {}
        for name, source in sources.items():
            probes[name] = JvmProbe(source, pool=name in pools, runtime=name in applications)
            lifetime.callback(probes[name].close)
        dependency_count = sum(len(sources) for sources in dependencies.values())
        workers = len(probes) + len(mysql) + bool(generator_prefix) + dependency_count
        executor = lifetime.enter_context(ThreadPoolExecutor(max_workers=workers))

        def collect(warming=False):
            db = {name: executor.submit(cpu_sample, prefix, script) for name, prefix in prefixes.items()}
            jvm = {name: executor.submit(probe.sample, 20 if warming else 3) for name, probe in probes.items()}
            generator_cpu = executor.submit(cpu_sample, generator_prefix, script) if generator_prefix else None
            observed = {family: {name: executor.submit(read) for name, read in sources.items()}
                        for family, sources in dependencies.items()}
            readings = {name: future.result() for name, future in jvm.items()}
            snapshot = dict(mysql={name: future.result() for name, future in db.items()},
                            pools={name: {key: readings[name][key] for key in ("sampledAtMs", *POOL_COUNTERS)}
                                   for name in pools})
            if applications:
                snapshot["applications"] = {
                    name: {key: readings[name][key] for key in ("sampledAtMs", *JVM_COUNTERS)}
                    for name in applications}
            if generator_cpu:
                snapshot["generatorContainer"] = {"load": generator_cpu.result()}
            snapshot.update({family: {name: future.result() for name, future in sources.items()}
                             for family, sources in observed.items()})
            return snapshot

        initial = collect(warming=True)
        for family in dependencies:
            for name, sample in initial[family].items():
                if sample["status"] != "ok":
                    raise ValueError(f"Dependency preflight unavailable for {family}/{name}")
        if identity_probe and identity_probe()["status"] != "ok":
            raise ValueError("Identity recovery preflight unavailable")
        if disk_stop(initial, disk_floors, now_ms()):
            raise ValueError("A MySQL data filesystem is already at its registered low water mark")
        with ready_path.open("x", encoding="utf-8") as ready:
            json.dump({"ready": True, "atMs": now_ms()}, ready)
        cached_time, cached = None, None
        while window := log.wait_for_window(wait_seconds):
            phase, start, seconds = window["phase"], window["startsAtMs"], window["seconds"]
            if phase in log.stopped:
                continue
            header = dict(type="resource_window", phase=phase, startsAtMs=start, windowSeconds=seconds,
                          mysqlNodes=list(mysql), pools=list(pools))
            if applications:
                header["applications"] = list(applications)
            log.write(header)
            for offset in range(0, seconds + 1, STEP_SECONDS):
                target = start + offset * 1_000
                log.poll()
                while target > now_ms():
                    log.poll()
                    if phase in log.stopped:
                        break
                    time.sleep(min(0.05, max(0, (target - now_ms()) / 1_000)))
                if phase in log.stopped:
                    break
                if target == cached_time:
                    snapshot, saturated = cached, None
                else:
                    snapshot = collect()
                    for family, samples in snapshot.items():
                        for sample in samples.values():
                            if abs(sample["sampledAtMs"] - target) <= MAX_SKEW_MS:
                                continue
                            if family not in dependencies:
                                raise ValueError("Resource sample exceeded the UTC alignment tolerance")
                            if sample["status"] == "ok":
                                sample["status"] = "unaligned"
                    saturated = disk_stop(snapshot, disk_floors, target) or watched.observe(target, snapshot)
                    cached_time, cached = target, snapshot
                event = dict(type="resource_sample", phase=phase, offsetSeconds=offset, **snapshot)
                if phase in identity_phases and offset == seconds:
                    sample = identity_probe()
                    if sample["status"] == "ok" and abs(sample["sampledAtMs"] - target) > MAX_SKEW_MS:
                        sample["status"] = "unaligned"
                    event["recoveryIdentities"] = sample
                log.write(event)
                log.poll()
                if saturated and not log.done and phase not in log.stopped:
                    directive = dict(runId=log.run_id, reason="resource_limit", phase=phase, **saturated)
                    log.write(dict(directive, type="resource_stop"))
                    signal_stop(stop_path, directive)
                    return 2
        return 0


def report(path, phase):
    header = None
    rows = []
    stopped = None
    with path.open(encoding="utf-8") as stream:
        for line in stream:
            event = json.loads(line)
            if event["phase"] != phase:
                continue
            if event["type"] == "resource_window" and header is None:
                header = {key: value for key, value in event.items() if key != "type"}
            elif header is None or event["runId"] != header["runId"]:
                raise ValueError("Missing or inconsistent resource header")
            elif event["type"] == "resource_sample" and event["offsetSeconds"] == len(rows) * STEP_SECONDS:
                row = {key: event[key] for key in ("offsetSeconds", "mysql", "pools")}
                row.update({key: event[key] for key in ("applications", "generatorContainer", "recoveryIdentities", *DEPENDENCY_FAMILIES)
                            if key in event})
                rows.append(row)
            elif event["type"] == "resource_stop" and stopped is None:
                stopped = {key: value for key, value in event.items() if key != "type"}
            else:
                raise ValueError("Duplicate or invalid resource record")
    if header is None or not rows:
        raise ValueError("No resource samples for this phase")
    return dict(header, resources=rows, resourceStop=stopped)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    collect = commands.add_parser("capture")
    for argument in ("plan", "client", "output"):
        collect.add_argument(argument, type=Path)
    extract = commands.add_parser("report")
    extract.add_argument("input", type=Path)
    extract.add_argument("phase")
    args = parser.parse_args()
    os.umask(0o077)
    if args.command == "capture":
        return capture(json.loads(args.plan.read_text()), args.client, args.output)
    print(json.dumps(report(args.input, args.phase), allow_nan=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
