"""独立于发压端，只读取隔离实验主库的全局累计等待和运行线程数。"""
import json
import os
import re
import socket
import sys
import time
from pathlib import Path

FIELDS = ("Innodb_row_lock_time", "Innodb_row_lock_waits", "Threads_running", "Uptime")


def redis_totals():
    """只读取隔离回环实验实例的计数，不采集命令参数或键名。"""
    with socket.create_connection(("127.0.0.1", 19634), timeout=2) as sock, sock.makefile("rb") as stream:
        sock.sendall(b"INFO commandstats\r\n")
        header = stream.readline()
        if not header.startswith(b"$") or not 0 < int(header[1:]) <= 1048576:
            raise ValueError("缺少 Redis 统计")
        stats = re.findall(rb"^cmdstat_[^:]+:calls=(\d+),usec=(\d+),", stream.read(int(header[1:])), re.M)
        if not stats:
            raise ValueError("没有 Redis 命令计数")
        return {"redisCalls": sum(int(n) for n, _ in stats), "redisUs": sum(int(t) for _, t in stats)}


def monitor(stop):
    import pymysql
    with pymysql.connect(host="127.0.0.1", port=19640, user=os.environ["FC3_MONITOR_USER"],
                         password=os.environ["FC3_MONITOR_PASSWORD"], autocommit=True,
                         connect_timeout=3, read_timeout=3) as conn, conn.cursor() as cur:
        while not stop.exists():
            cur.execute("SHOW GLOBAL STATUS WHERE Variable_name IN (%s,%s,%s,%s)", FIELDS)
            sample = {name: int(value) for name, value in cur}
            if set(sample) != set(FIELDS):
                raise ValueError("缺少主库指标")
            if os.environ.get("FC3_SHARED_STATS") == "1":
                cur.execute("SELECT COUNT_STAR,SUM_TIMER_WAIT FROM performance_schema."
                            "events_statements_summary_global_by_event_name WHERE EVENT_NAME='statement/sql/select'")
                count, ps = cur.fetchone()
                sample.update(mysqlSelects=int(count), mysqlSelectPs=int(ps), **redis_totals())
            print(json.dumps({"time": time.time(), **sample}), flush=True)
            time.sleep(2)


def summarize(rows, start, end):
    data = [p for p in rows if start <= p["time"] <= end]
    if not data or data[0]["time"] - start > 4 or end - data[-1]["time"] > 4:
        raise ValueError("主库采样未覆盖时间窗")
    for a, b in zip(data, data[1:]):
        if (not 0 < b["time"] - a["time"] <= 4
                or any(b[k] < a[k] for k in FIELDS if k != "Threads_running")):
            raise ValueError("主库等待指标重置或采样中断")
    result = {
        "sampleSeconds": round(data[-1]["time"] - data[0]["time"], 3),
        "peakRunning": max(p["Threads_running"] for p in data),
        "lockWaitMs": data[-1][FIELDS[0]] - data[0][FIELDS[0]],
        "lockWaits": data[-1][FIELDS[1]] - data[0][FIELDS[1]],
    }

    shared = ("mysqlSelects", "mysqlSelectPs", "redisCalls", "redisUs")
    if any(k in row for row in data for k in shared):
        for name, count, elapsed, scale in (("mysqlSelect", "mysqlSelects", "mysqlSelectPs", 1000000),
                                             ("redis", "redisCalls", "redisUs", 1)):
            for a, b in zip(data, data[1:]):
                if any(a.get(k, -1) < 0 or b.get(k, -1) < a[k] for k in (count, elapsed)):
                    raise ValueError("共享资源计数缺失或重置")
            calls = data[-1][count] - data[0][count]
            if calls <= 0:
                raise ValueError("共享资源无调用")
            result[count] = calls
            result[name + "MeanUs"] = round((data[-1][elapsed] - data[0][elapsed]) / scale / calls, 3)
    return result


if __name__ == "__main__":
    monitor(Path(sys.argv[1]))
