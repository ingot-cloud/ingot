"""Read-only database, filesystem and Redis observations for an isolated P03 run."""

from hashlib import sha256
import json
import math
from pathlib import PurePosixPath
import re
import subprocess
import time
from uuid import UUID


REDIS_COUNTERS = ("connected_clients", "blocked_clients", "instantaneous_ops_per_sec", "used_memory",
                  "maxmemory", "evicted_keys", "keyspace_hits", "keyspace_misses", "rejected_connections",
                  "total_error_replies", "total_commands_processed", "connected_slaves", "loading")
REDIS_INFO = """
set -eu
REDISCLI_AUTH=$(cat "$1")
test -n "$REDISCLI_AUTH"
export REDISCLI_AUTH
exec redis-cli --raw --user "$2" -p "$3" INFO clients memory stats replication persistence
"""
GR_ROLES = {"PRIMARY", "SECONDARY", ""}
GR_STATES = {"ONLINE", "OFFLINE", "RECOVERING", "ERROR", "UNREACHABLE"}


def instant_ms():
    return time.time_ns() // 1_000_000


def absolute_path(value):
    if not isinstance(value, str) or "\x00" in value or not PurePosixPath(value).is_absolute():
        raise ValueError("Dependency probe paths must be absolute container paths")
    return value


def probe(command, decode, query=None):
    before = instant_ms()
    try:
        result = subprocess.run(command, input=query, capture_output=True, text=True, timeout=3, check=True)
        counters = decode(result.stdout)
    except (OSError, subprocess.SubprocessError, ValueError, KeyError, IndexError, TypeError):
        return dict(status="unavailable", sampledAtMs=before, readDurationMs=instant_ms() - before)
    after = instant_ms()
    return dict(counters, status="ok", sampledAtMs=(before + after) // 2, readDurationMs=after - before)


def disk_probe(prefix, path):
    return probe([*prefix, "df", "-Pk", path], disk_counters)


def disk_counters(stdout):
    fields = stdout.splitlines()[-1].split()
    size, used, available = map(int, fields[1:4])
    if not (size > 0 and 0 <= used <= size and 0 <= available <= size):
        raise ValueError("Invalid filesystem blocks")
    return dict(capacityBytes=size * 1024, usedBytes=used * 1024, availableBytes=available * 1024)


def mysql_probe(prefix, option_file, query, decode, database=None):
    command = [*prefix, "mysql", f"--defaults-extra-file={option_file}", "--batch", "--raw",
               "--skip-column-names", "--connect-timeout=2"]
    if database:
        command.append(f"--database={database}")
    return probe(command, decode, query)


def object_rows(stdout):
    return [json.loads(line) for line in stdout.splitlines() if line.strip()]


def member_ref(value):
    return sha256(UUID(value).bytes).hexdigest()


def mysql_state(stdout):
    result = {"members": []}
    for row in object_rows(stdout):
        kind = row["type"]
        if kind == "mysql_settings":
            if "memberRef" in result or row["readOnly"] not in (0, 1) or row["superReadOnly"] not in (0, 1):
                raise ValueError("Invalid MySQL settings")
            result.update(memberRef=member_ref(row["serverUuid"]), readOnly=bool(row["readOnly"]),
                          superReadOnly=bool(row["superReadOnly"]))
        elif kind == "gr_member":
            if row["role"] not in GR_ROLES or row["state"] not in GR_STATES:
                raise ValueError("Invalid GR member")
            result["members"].append(dict(memberRef=member_ref(row["memberId"]), role=row["role"], state=row["state"]))
        elif kind in ("gr_queue", "mysql_io"):
            name, fields = ("replication", ("certificationQueue", "applierQueue")) if kind == "gr_queue" else (
                "innodbIo", ("readBytes", "writtenBytes", "fsyncs"))
            counters = {key: row[key] for key in fields}
            if name in result or not all(type(value) is int and value >= 0 for value in counters.values()):
                raise ValueError("Invalid MySQL counters")
            result[name] = counters
        else:
            raise ValueError("Unexpected MySQL probe row")
    if "memberRef" not in result or "innodbIo" not in result:
        raise ValueError("Incomplete MySQL snapshot")
    if len({row["memberRef"] for row in result["members"]}) != len(result["members"]):
        raise ValueError("Duplicate entries in the GR view")
    return result


def ledger_state(stdout):
    mode = None
    queues = {}
    for row in object_rows(stdout):
        if row["type"] == "ledger_control" and mode is None:
            mode = row["mode"]
            continue
        queue, status = row["queue"], row["status"]
        items, due, age = row["items"], row["due"], row["oldestAgeMs"]
        overdue = row["oldestOverdueMs"]
        if (row["type"] != "outbox" or queue not in ("audit", "projection", "security")
                or status not in ("PENDING", "RUNNING") or status in queues.get(queue, {})
                or type(items) is not int or type(due) is not int or not 0 <= due <= items
                or not math.isfinite(age) or age < 0
                or (due == 0 and overdue is not None)
                or (due > 0 and (type(overdue) not in (int, float) or not math.isfinite(overdue) or overdue < 0))):
            raise ValueError("Invalid outbox counters")
        queues.setdefault(queue, {})[status] = dict(items=items, due=due, oldestAgeMs=age, oldestOverdueMs=overdue)
    if mode not in ("PREPARE", "REQUIRED"):
        raise ValueError("Missing or invalid ledger mode")
    return dict(mode=mode, queues=queues)


def recovery_identity_state(stdout):
    rows = object_rows(stdout)
    if len(rows) != 1 or rows[0]["type"] != "identity_recovery" or rows[0]["mode"] not in ("PREPARE", "REQUIRED"):
        raise ValueError("Missing or invalid identity recovery readout")
    row = rows[0]
    counts = {name: row[name] for name in ("blockedScopes", "preparedAuthMutations", "pendingIamMutations")}
    if not all(type(value) is int and value >= 0 for value in counts.values()):
        raise ValueError("Invalid identity recovery counts")
    return dict(counts, mode=row["mode"], memberRef=member_ref(row["serverUuid"]))


def redis_probe(prefix, password_file, username, port):
    return probe([*prefix, "sh", "-c", REDIS_INFO, "redis-probe", password_file, username, str(port)], redis_info)


def redis_info(stdout):
    known = {*REDIS_COUNTERS, "role", "master_link_status"}
    fields = {}
    for line in stdout.splitlines():
        key, separator, value = line.partition(":")
        if separator and key in known:
            if key in fields:
                raise ValueError("Duplicate Redis INFO metric")
            fields[key] = value
    counters = {key: int(fields[key]) for key in REDIS_COUNTERS}
    if not all(value >= 0 for value in counters.values()) or fields["role"] not in ("master", "slave"):
        raise ValueError("Invalid Redis INFO metrics")
    counters["role"] = fields["role"]
    if "master_link_status" in fields:
        if fields["master_link_status"] not in ("up", "down"):
            raise ValueError("Invalid Redis replication state")
        counters["master_link_status"] = fields["master_link_status"]
    return counters
