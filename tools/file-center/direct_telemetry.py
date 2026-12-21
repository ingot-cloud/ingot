"""直连诊断的窗间资源快照。只接收计数，不读取请求路径、连接地址或实例配置。"""

import math

from direct_slo import require

GC = ("auth", "iam", "member", "file", "gateway")
MYSQL = (
    "Innodb_row_lock_waits",
    "Innodb_row_lock_time",
    "Innodb_buffer_pool_reads",
    "Innodb_log_waits",
    "Slow_queries",
    "Table_locks_waited",
    "Innodb_data_reads",
    "Innodb_data_writes",
)
REDIS = (
    "rejected_connections",
    "total_commands_processed",
    "evicted_keys",
    "total_error_replies",
)
CGROUP = (
    "usage_usec",
    "throttled_usec",
    "cpuWaitUs",
    "rbytes",
    "wbytes",
    "ListenDrops",
    "ListenOverflows",
)
NET = ("rx", "rxDrop", "tx", "txDrop")


def difference(a, b):
    require(type(a) is int and type(b) is int and 0 <= a <= b, "资源计数无效或倒退")
    return b - a


SQL_ROLES = (
    "auth",
    "auth-file",
    "iam",
    "iam-file",
    "member",
    "security",
    "gateway",
    "bff",
)
SQL_COUNTERS = ("count", "ns", "lockNs", "selects", "selectNs", "rows")


# 仅限独占实验库。调用侧提供只读查询和同一批容器的内部地址，不收集请求内容。
MYSQL_SAMPLE = """
SELECT h.host, COALESCE(SUM(s.count_star),0),
       COALESCE(SUM(s.sum_timer_wait),0) DIV 1000,
       COALESCE(SUM(s.sum_lock_time),0) DIV 1000,
       SUM(IF(s.event_name='statement/sql/select',s.count_star,0)),
       SUM(IF(s.event_name='statement/sql/select',s.sum_timer_wait,0)) DIV 1000,
       COALESCE(SUM(s.sum_rows_examined),0), h.current_connections
FROM performance_schema.hosts h
LEFT JOIN performance_schema.events_statements_summary_by_host_by_event_name s
  ON h.host=s.host AND s.event_name LIKE 'statement/sql/%'
WHERE h.host IS NOT NULL
GROUP BY h.host,h.current_connections
"""


def mysql_snapshot(addresses, query):
    """按独立来源取样。即使没有执行过 SQL，也检查当前已建立的连接。"""
    require(set(addresses) == set(SQL_ROLES) and all(addresses.values()), "缺少主库来源映射")
    roles = {value: key for key, value in addresses.items()}
    require(len(roles) == len(addresses), "主库来源不唯一")
    fields = (*SQL_COUNTERS, "connections")
    result = {role: dict.fromkeys(fields, 0) for role in SQL_ROLES}
    seen = set()
    for source, *values in query(MYSQL_SAMPLE):
        role = roles.get(source)
        if role is None:
            continue
        require(
            role not in seen
            and len(values) == len(fields)
            and all(str(v).isascii() and str(v).isdecimal() for v in values),
            "主库样本无效",
        )
        seen.add(role)
        result[role] = dict(zip(fields, map(int, values), strict=True))
    for role, sample in result.items():
        if role in ("gateway", "bff"):
            require(not any(sample.values()), "零 JDBC 实例产生主库活动")
        else:
            require(sample["count"] > 0, "未采到完整的主库来源")
    return result


def mysql_by_role(before, after):
    """只接收按源实例汇总的 SQL 计数和耗时。当前连接数是瞬时值，不能作累积量相减。"""
    for sample in (before, after):
        require(isinstance(sample, dict) and set(sample) == set(SQL_ROLES), "主库来源不完整")
        for role, fields in sample.items():
            require(
                isinstance(fields, dict)
                and set(fields) == {*SQL_COUNTERS, "connections"}
                and all(type(v) is int and v >= 0 for v in fields.values()),
                "主库样本无效",
            )
            require(
                fields["selects"] <= fields["count"] and fields["selectNs"] <= fields["ns"],
                "SELECT 计数超出 SQL 总计",
            )
            if role in ("gateway", "bff"):
                require(not any(fields.values()), "零 JDBC 实例产生主库活动")
    result = {}
    for role in SQL_ROLES:
        a, b = before[role], after[role]
        d = {key: difference(a[key], b[key]) for key in SQL_COUNTERS}
        require(d["selects"] <= d["count"] and d["selectNs"] <= d["ns"], "主库采样增量不符")
        if role in ("auth", "iam"):
            require(d["selects"] > 0 and d["selectNs"] > 0, "未采到业务查询耗时")
        d["connections"] = [a["connections"], b["connections"]]
        result[role] = d
    return result


def resources_by_window(rows, samples, services):
    """相邻窗口共用一次快照。包含窗间监控成本，不能作为精确的窗内计数。"""
    require(len(samples) == len(rows) + 1, "缺少资源边界快照")
    metrics = {"db": MYSQL, "rd": REDIS}
    for role in services:
        # load 和 edge 共用网络命名空间，网卡流量只取一次。
        metrics[role] = CGROUP + (() if role == "load" else NET)
        if role == "edge":
            metrics[role] += tuple(k + "Loop" for k in NET)
    result = []
    for row, a, b in zip(rows, samples[:-1], samples[1:], strict=True):
        start, end = row["window"]
        require(
            all(math.isfinite(s[k]) for s in (a, b) for k in ("start", "end"))
            and a["start"] <= a["end"] <= start < end <= b["start"] <= b["end"],
            "资源快照与窗口相交或倒置",
        )
        delta = {}
        for role, keys in metrics.items():
            delta[role] = {k: difference(a[role][k], b[role][k]) for k in keys}
        if "auth-file" in services:
            delta["mysqlRoles"] = mysql_by_role(a.get("mysqlRoles"), b.get("mysqlRoles"))
        delta["gc"] = {}
        for role in (*GC, *(k for k in ("iam-file", "auth-file") if k in services)):
            left, right = a["gc"][role], b["gc"][role]
            require(len(left) == len(right) == 2, "缺少 GC 次数或停顿时间")
            delta["gc"][role] = [difference(x, y) for x, y in zip(left, right, strict=True)]
        result.append(delta)
    return result
