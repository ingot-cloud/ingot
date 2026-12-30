"""P2 分批导出、保守对账与受保护 SQL 生成器。仅处理本地脱敏快照，不打开数据库。"""
import argparse
import json
import re
import sys
import zipfile
from collections import Counter
from datetime import datetime, timedelta
from pathlib import Path


def verify_packages(auth, iam):
    """离线拒绝缺少 P2 接收、恢复或保留保护的旧 Spring Boot 包。"""
    expected = {
        'auth': {'ledger/LedgerPasswordGrace$Task': b'schemaVersion',
                 'ledger/LedgerReconciler': b'deliverGrace',
                 'ledger/LedgerRetentionGroup': b'grace-operation',
                 'ledger/LedgerDelivery': b'verified',
                 'ledger/LedgerBffTransactions': b'confirmLogin'},
        'iam': {'interfaces/inner/InnerCredentialGraceAPI': b'verifyGrace',
                'infrastructure/persistence/PasswordGraceRepository': b'resolve'}
    }
    for service, path in [('auth', auth), ('iam', iam)]:
        with zipfile.ZipFile(path) as archive:
            for name, marker in expected[service].items():
                key = f'BOOT-INF/classes/com/ingot/cloud/{service}/{name}.class'
                if key not in archive.namelist() or marker not in archive.read(key):
                    raise ValueError(f'{service} missing P2 capability: {name}')


def scan(after, size):
    if type(after) is not int or after < 0 or not 1 <= size <= 500:
        raise ValueError('invalid cursor or size')
    return f"""SET time_zone='+00:00';
SELECT JSON_OBJECT('id',a.id,'version',a.version,'changed',a.password_changed_at,
  'force',a.must_change_password,'state',a.password_grace_state,
  'old',e.last_changed_at,'oldForce',e.force_change,'remaining',e.grace_login_remaining,
  'enabled',a.enabled AND a.deleted_at IS NULL AND NOT EXISTS (
     SELECT 1 FROM fw_security_account_lock_state l WHERE l.user_id=a.id AND l.user_type='0'
     AND (l.locked OR l.pending_auto_lock_id IS NOT NULL)),
  'admin',EXISTS (SELECT 1 FROM iam_platform_member m
      JOIN iam_role_assignment x ON x.platform_member_id=m.id AND x.domain='PLATFORM'
      JOIN iam_role_revision r ON r.id=x.revision_id JOIN iam_role_definition d ON d.id=r.role_id
      WHERE m.account_id=a.id AND m.status='ACTIVE' AND x.status='ACTIVE' AND d.enabled
        AND x.valid_from<=UTC_TIMESTAMP(6) AND (x.valid_until IS NULL OR x.valid_until>UTC_TIMESTAMP(6))
        AND d.code='role_admin'))
FROM iam_account a LEFT JOIN fw_security_password_expiration e ON e.user_id=a.id
WHERE a.id>{after} ORDER BY a.id LIMIT {size};"""


def integer(value, maximum=2**64-1):
    if type(value) is not int or not 0 <= value <= maximum:
        raise ValueError('out_of_range')
    return value


def instant(value):
    return datetime.fromisoformat(value) if value is not None else None


def sql_time(value):
    return "'%s'" % value.isoformat(' ', timespec='microseconds') if value else 'NULL'


def used(state):
    if state is None:
        return 0
    if set(state) != {'v', 'priorUsed', 'uses'} or integer(state['v']) != 1 or not isinstance(state['uses'], list):
        raise ValueError('state_invalid')
    seen = set()
    for item in state['uses']:
        if item.get('state') == 'RESERVED':
            raise ValueError('pending')
        if (set(item) != {'digest', 'state'} or item['state'] != 'USED' or
                not re.fullmatch('[0-9a-f]{64}', item['digest']) or item['digest'] in seen):
            raise ValueError('state_invalid')
        seen.add(item['digest'])
    return integer(integer(state['priorUsed'], 32) + len(seen), 32)


def decision(changed, force, remaining, policy, now):
    hours, days, _warning, _limit = policy
    initial = changed + timedelta(hours=hours) if force and hours > 0 else None
    expiry = changed + timedelta(days=days) if days > 0 else None
    allowed = (not initial or now < initial) and (not expiry or now < expiry or remaining > 0)
    return (force, initial, expiry, remaining, allowed)


def plan(row, proof, policy, now, mode):
    """回填依赖可追溯证据。回退仅以当前事实为准，禁止覆盖未决或无法解释的数据。"""
    account, version = integer(row['id']), integer(row['version'])
    changed, old = instant(row['changed']), instant(row['old'])
    force, state = integer(row['force'], 1), row['state']
    days, warning, limit = policy[1:]
    total = used(state)
    guard = (f"a.id={account} AND a.version={version} AND a.must_change_password={force} "
             f"AND a.password_changed_at <=> {sql_time(changed)} AND a.password_grace_state <=> ")
    if state is None:
        guard += "NULL"
    else:
        # 严格校验形状后只以十六进制字面量传入 JSON。
        guard += f"CAST(CONVERT(0x{json.dumps(state).encode().hex()} USING utf8mb4) AS JSON)"
    if mode == 'rebuild':
        if not changed:
            raise ValueError('missing_time')
        if total > limit:
            raise ValueError('legacy_cannot_represent_prior_usage')
        remaining = limit - total
        expiry = changed + timedelta(days=days) if days > 0 else None
        warn = expiry - timedelta(days=warning) if expiry else None
        values = [sql_time(t.replace(microsecond=0) if t else None) for t in
                  (changed, expiry, warn)]
        sql = f"""INSERT INTO fw_security_password_expiration
(user_id,last_changed_at,expires_at,force_change,grace_login_remaining,next_warning_at)
SELECT id,{values[0]},{values[1]},{force},{remaining},{values[2]} FROM iam_account a WHERE {guard} FOR UPDATE
ON DUPLICATE KEY UPDATE last_changed_at=VALUES(last_changed_at), expires_at=VALUES(expires_at),
force_change=VALUES(force_change), grace_login_remaining=VALUES(grace_login_remaining),next_warning_at=VALUES(next_warning_at);"""
        return 'rebuild', sql, decision(changed, force, remaining, policy, now)
    if not proof or proof.get('version') != version:
        raise ValueError('no_proof')
    if old:
        if row['oldForce'] != force:
            raise ValueError('force_conflict')
        if (changed and changed.replace(microsecond=0) != old) or instant(proof.get('sameChange')) != old:
            raise ValueError('time_conflict')
        old_limit = integer(proof.get('limit'), 32)
        prior = old_limit - integer(row['remaining'], old_limit)
        guard += (f" AND e.last_changed_at={sql_time(old)} AND e.force_change={force}"
                  f" AND e.grace_login_remaining={row['remaining']}")
    else:
        if not changed or proof.get('neverEnabled') is not True:
            raise ValueError('missing_time_or_history')
        guard += " AND e.user_id IS NULL"
        prior = 0
    actual = changed or old
    after = decision(actual, force, max(0, limit - prior), policy, now)
    if mode == 'compare':
        if not changed or total != prior:
            raise ValueError('unreconciled')
        if not old or old_limit != limit:
            return ('newly_enabled' if not old else 'policy_change'), '', after
        return 'equal', '', after
    if state is not None:
        if state['uses'] or total > prior:
            raise ValueError('target_in_use')
        if total == prior and changed:
            return 'unchanged', '', after
    if changed and total == prior:
        return 'unchanged', '', after
    target = f"JSON_OBJECT('v',1,'priorUsed',{prior},'uses',JSON_ARRAY())" if prior else 'NULL'
    return 'backfill', f"""UPDATE iam_account a LEFT JOIN fw_security_password_expiration e ON e.user_id=a.id
SET a.password_changed_at={sql_time(actual)}, a.password_grace_state={target} WHERE {guard};
SELECT {account} AS account_id,ROW_COUNT() AS applied;""", after


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['scan', 'backfill', 'compare', 'rebuild', 'packages', 'orphans'])
    parser.add_argument('--jars', nargs=2, type=Path, metavar=('AUTH', 'IAM'))
    parser.add_argument('--after', type=int, default=0)
    parser.add_argument('--size', type=int, default=100)
    parser.add_argument('--evidence', type=Path)
    parser.add_argument('--policy', nargs=4, type=int, metavar=('HOURS','DAYS','WARNING','LIMIT'))
    parser.add_argument('--at', help='UTC 评估时间，不附时区')
    args = parser.parse_args()
    if args.mode == 'packages':
        if not args.jars:
            parser.error('需要 Auth 和 IAM 的可执行包')
        try:
            verify_packages(*args.jars)
        except (OSError, ValueError, zipfile.BadZipFile) as invalid:
            parser.error(str(invalid))
        print('Auth and IAM P2 handlers present')
        return
    if args.mode == 'orphans':
        print("SELECT COUNT(*) AS orphan_count FROM fw_security_password_expiration e "
              "LEFT JOIN iam_account a ON a.id=e.user_id WHERE a.id IS NULL;")
        return
    if args.mode == 'scan':
        print(scan(args.after, args.size))
        return
    if not args.policy or not args.at or (args.mode != 'rebuild' and not args.evidence):
        parser.error('需提供策略与 UTC 时刻，回填和比对需提供证据')
    integer(args.policy[3], 32)
    integer(args.policy[2])
    now = instant(args.at)
    if now.tzinfo is not None:
        parser.error('需传入不附时区的 UTC 时间')
    proof = json.loads(args.evidence.read_text()) if args.evidence else {}
    counts, ids, sql = Counter(), [], []
    for line in sys.stdin:
        row = json.loads(line)
        key = integer(row['id'])
        if len(ids) >= 500 or key <= (ids[-1] if ids else args.after):
            parser.error('游标乱序或单批超过 500 行')
        ids.append(key)
        try:
            reason, statement, result = plan(row, proof.get(str(key)), args.policy, now, args.mode)
        except (KeyError, ValueError, TypeError, AttributeError, OverflowError) as exc:
            print('quarantine', key, str(exc) if type(exc) is ValueError else 'invalid', file=sys.stderr)
            counts['quarantine'] += 1
            continue
        counts[reason] += 1
        counts['expired'] += int(bool(result[2] and result[2] <= now))
        counts['initial_expired'] += int(bool(result[1] and result[1] <= now))
        counts['denied'] += int(bool(row['enabled'] and not result[-1]))
        counts['available_admins'] += int(bool(row['enabled'] and row['admin'] and result[-1]))
        if statement:
            sql.append(statement)
    print(dict(counts), 'last_id', ids[-1] if ids else None, file=sys.stderr)
    if counts['quarantine']:
        sys.exit(2)
    if sql:
        print("SET time_zone='+00:00';\nSTART TRANSACTION;")
        print(*sql, sep='\n')
        print('COMMIT;')


if __name__ == '__main__':
    main()
