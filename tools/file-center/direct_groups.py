"""P3 隔离主库只读抽样。源地址和连接号仅在内存使用，按池汇总后才可归档。"""

from collections import Counter, defaultdict

from direct_slo import require
from direct_telemetry import SQL_ROLES

SAMPLE = """
SELECT processlist_host, processlist_id, thread_os_id, resource_group,
       MAX(IF(variable_name='max_execution_time',variable_value,NULL)),
       MAX(IF(variable_name='innodb_lock_wait_timeout',variable_value,NULL))
FROM performance_schema.threads
LEFT JOIN performance_schema.variables_by_thread USING (thread_id)
WHERE type='FOREGROUND' AND processlist_id IS NOT NULL
GROUP BY processlist_host, processlist_id, thread_os_id, resource_group
"""
EXPECTED = {
    "auth/FC3_B/0",
    "iam/FC3_B/0",
    "member/FC3_B/0",
    "security/FC3_B/0",
    "auth-file/FC3_F/1",
    "iam-file/FC3_F/1",
    "member/FC3_F/1",
}


def capture(sources, query, allowed):
    require(
        len(sources) == len(SQL_ROLES) and set(sources.values()) == set(SQL_ROLES),
        "来源不足",
    )
    connections = {}
    limits = defaultdict(Counter)
    for host, cid, tid, group, ms, seconds in query(SAMPLE):
        if host not in sources:
            continue
        role = sources[host]
        require(cid.isdecimal() and cid not in connections, "连接号无效或重复")
        require((ms, seconds) in (("0", "50"), ("1000", "1")), "实验会话限额漂移")
        dedicated = role in ("iam-file", "auth-file")
        if ms == "1000":
            require(dedicated or role == "member", "其他进程使用文件额度")
        cpu = allowed.get(tid)
        key = f"{role}/{group}/{cpu}"
        require(
            key in EXPECTED and (group == "FC3_F") == (dedicated or ms == "1000"),
            "主库连接未分组或实际 CPU 不符",
        )
        connections[cid] = key
        limits[key][f"{ms}ms/{seconds}s"] += 1
    require(set(connections.values()) == EXPECTED, "七类活跃连接采样不完整")
    return connections, dict(limits)


def replacements(before, after):
    require(
        all(before[k] == after[k] for k in before.keys() & after.keys()), "存量连接漂移"
    )
    r = {
        "original": Counter(before.values()),
        "after": Counter(after.values()),
        "retired": Counter(before[k] for k in before.keys() - after.keys()),
        "replaced": Counter(after[k] for k in after.keys() - before.keys()),
    }
    verify(r)
    return r


def verify(r):
    for field in ("original", "after", "retired", "replaced"):
        require(
            set(r[field]) == EXPECTED
            and all(type(v) is int and v > 0 for v in r[field].values()),
            "缺少分组或重建记录",
        )
    for key in EXPECTED:
        require(
            0
            <= r["original"][key] - r["retired"][key]
            == r["after"][key] - r["replaced"][key],
            "重建计数不符",
        )
