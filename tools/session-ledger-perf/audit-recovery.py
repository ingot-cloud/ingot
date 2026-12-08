"""Track the original P02 audit backlog through Auth completion and Security persistence."""

import argparse
from datetime import datetime, timedelta, timezone
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import stat
import subprocess


NAME = re.compile(r"[A-Za-z0-9_]{1,64}")
EVENT_ID = re.compile(r"[0-9a-f]{32}")
MAX_BATCH = 10_000


def read_snapshot(args, queries):
    if args.mysql_option_file:
        credentials = args.mysql_option_file.resolve()
        info = credentials.stat()
        if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600 or info.st_uid != os.getuid():
            raise ValueError("Use a private MySQL option file owned by the current user with mode 0600")
        login = f"--defaults-extra-file={credentials}"
    else:
        login = f"--login-path={args.login_path}"
    sql = f"""
SET TRANSACTION ISOLATION LEVEL REPEATABLE READ;
START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;
SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(6)),
       SHA2(authority_incarnation, 256), mode, (@@GLOBAL.read_only OR @@GLOBAL.super_read_only)
FROM auth_security_control WHERE id = 'current';
{queries}
COMMIT;
"""
    result = subprocess.run(
        ["mysql", login, f"--database={args.auth_database}",
         "--batch", "--raw", "--skip-column-names", "--connect-timeout=3"],
        input=sql, capture_output=True, text=True, timeout=8, check=True,
    )
    lines = result.stdout.splitlines()
    if not lines:
        raise ValueError("Missing ledger control row")
    timestamp, incarnation, mode, read_only = lines[0].split("\t")
    if mode != "REQUIRED" or read_only != "0" or not re.fullmatch(r"[0-9a-f]{64}", incarnation):
        raise ValueError("The probe requires the writable primary and a REQUIRED ledger")
    return int(timestamp), incarnation, [row.split("\t") for row in lines[1:]]


def batch_digest(ids):
    if not isinstance(ids, list) or not 0 < len(ids) <= MAX_BATCH or not all(
            isinstance(event, str) and EVENT_ID.fullmatch(event) for event in ids):
        raise ValueError("Audit backlog is empty, too large, or contains an invalid event ID")
    if ids != sorted(set(ids)):
        raise ValueError("Audit batch IDs must be unique and ordered")
    return sha256("\n".join(ids).encode("ascii")).hexdigest()


def freeze(args):
    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?Z", args.since_utc):
        raise ValueError("The isolation start must be an ISO-8601 UTC timestamp ending with Z")
    since = datetime.fromisoformat(args.since_utc[:-1] + "+00:00")
    since_db = since.strftime("%Y-%m-%d %H:%M:%S.%f")
    timestamp, incarnation, rows = read_snapshot(args, f"""
SELECT task.id, COUNT(receipt.event_id)
FROM auth_security_outbox AS task
JOIN auth_security_control AS ledger ON ledger.id = 'current'
    AND ledger.authority_incarnation = task.authority_incarnation
LEFT JOIN `{args.security_database}`.fw_security_event AS receipt ON receipt.event_id = task.id
WHERE task.status IN ('PENDING', 'RUNNING') AND task.root_id IS NULL AND task.operation_id IS NULL
    AND task.id NOT LIKE 'projection:%' AND task.created_at >= '{since_db}'
GROUP BY task.id
ORDER BY task.id
LIMIT {MAX_BATCH + 1};
""")
    if timestamp < (since - datetime(1970, 1, 1, tzinfo=timezone.utc)) // timedelta(microseconds=1):
        raise ValueError("The isolation start is after the database sample")
    ids = [event for event, _ in rows]
    if not ids:
        return dict(batchSha256=None, frozenAtUs=timestamp, sinceUtc=args.since_utc,
                    originalTasks=0, alreadyPersisted=0)
    digest = batch_digest(ids)
    with os.fdopen(os.open(args.batch, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as output:
        json.dump(dict(ids=ids, batchSha256=digest, frozenAtUs=timestamp, incarnationSha256=incarnation,
                       authDatabase=args.auth_database, securityDatabase=args.security_database), output)
        output.write("\n")
    return dict(batchSha256=digest, frozenAtUs=timestamp, sinceUtc=args.since_utc, originalTasks=len(ids),
                alreadyPersisted=sum(int(count) > 0 for _, count in rows))


def sample(args):
    with args.batch.open(encoding="utf-8") as source:
        info = os.fstat(source.fileno())
        if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600 or info.st_uid != os.getuid():
            raise ValueError("Use a private audit batch file owned by the current user with mode 0600")
        batch = json.load(source)
    ids = batch["ids"]
    digest = batch_digest(ids)
    if (batch["batchSha256"], batch["authDatabase"], batch["securityDatabase"]) != (
            digest, args.auth_database, args.security_database):
        raise ValueError("Audit batch digest or databases do not match")
    event_list = ",".join(f"'{event}'" for event in ids)
    timestamp, incarnation, rows = read_snapshot(args, f"""
SELECT 'auth', task.status, COUNT(*)
FROM auth_security_outbox AS task
JOIN auth_security_control AS ledger ON ledger.id = 'current'
    AND ledger.authority_incarnation = task.authority_incarnation
WHERE task.id IN ({event_list})
GROUP BY task.status;

SELECT 'security', COUNT(DISTINCT event_id), COUNT(*)
FROM `{args.security_database}`.fw_security_event WHERE event_id IN ({event_list});
""")
    frozen = batch["frozenAtUs"]
    if incarnation != batch["incarnationSha256"] or type(frozen) is not int or timestamp < frozen:
        raise ValueError("The ledger incarnation or database clock does not match the frozen batch")
    statuses = dict.fromkeys(("PENDING", "RUNNING", "DONE"), 0)
    for origin, status, count in rows[:-1]:
        if origin != "auth" or status not in statuses or statuses[status]:
            raise ValueError("Invalid audit task status")
        statuses[status] = int(count)
    origin, distinct, total = rows[-1]
    persisted, all_receipts = int(distinct), int(total)
    missing = len(ids) - sum(statuses.values())
    if origin != "security" or missing < 0 or not 0 <= persisted <= len(ids) or all_receipts < persisted:
        raise ValueError("Invalid audit batch counts")
    return dict(batchSha256=digest, frozenAtUs=frozen, sampledAtUs=timestamp, originalTasks=len(ids),
                pending=statuses["PENDING"], running=statuses["RUNNING"], done=statuses["DONE"],
                missingLedgerTasks=missing, persisted=persisted, missingReceipts=len(ids) - persisted,
                duplicateReceipts=all_receipts - persisted,
                complete=statuses["DONE"] == persisted == all_receipts == len(ids))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    authentication = parser.add_mutually_exclusive_group(required=True)
    authentication.add_argument("--login-path")
    authentication.add_argument("--mysql-option-file", type=Path)
    parser.add_argument("--auth-database", default="ingot_auth")
    parser.add_argument("--security-database", default="ingot_security")
    commands = parser.add_subparsers(dest="command", required=True)
    start = commands.add_parser("freeze")
    start.add_argument("batch", type=Path)
    start.add_argument("--since-utc", required=True)
    update = commands.add_parser("sample")
    update.add_argument("batch", type=Path)
    args = parser.parse_args()
    if not all(NAME.fullmatch(value) for value in (args.auth_database, args.security_database)):
        parser.error("Use letters, digits or underscores in database names")
    try:
        result = freeze(args) if args.command == "freeze" else sample(args)
    except (subprocess.SubprocessError, OSError):
        parser.exit(1, "Could not read the MySQL snapshot or audit batch file.\n")
    except (IndexError, KeyError, TypeError, ValueError):
        parser.exit(1, "Invalid audit snapshot or batch. Check REQUIRED mode, scope, time and file permissions.\n")
    print(json.dumps(result, allow_nan=False))


if __name__ == "__main__":
    main()
