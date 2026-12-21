"""用一次调用内的连接、语句类型、顺序和共同钟差匹配 MySQL 计时，不读取 SQL 文本。"""
from bisect import bisect_left
from collections import defaultdict
from typing import NamedTuple

# 只适用于 V4 查单夹具。命令数或形状改变时保留驱动记录，拒绝推断服务端归因。
TRANSACTION_END = ("commit", "set_option", "set_option")
PATTERN = {
    "bff": ("set_option",) * 3 + ("select",) * 10 + TRANSACTION_END,
    "access": ("set_option",) * 3 + ("select",) * 6 + TRANSACTION_END,
    "iam": ("select",) * 3 + ("set_option",) * 2 + ("select",) * 6 + TRANSACTION_END,
}


class Statement(NamedTuple):
    start_us: int
    duration_us: int
    lock_us: int
    kind: str
    event: int


class StatementIndex:
    """实例仅存活于一次离线复核。每个 MySQL 事件最多匹配一次。"""

    def __init__(self, records):
        self.by_connection = defaultdict(list)
        self.used = set()
        for connection, event in records:
            self.by_connection[connection].append(event)
        for events in self.by_connection.values():
            events.sort()

    @staticmethod
    def extend(options, events, kind, start, end):
        # 对每条命令求让服务端处理落在驱动调用内的钟差区间，并与前面各条的区间取交集。
        # 两侧时钟可能不同。整组只允许一次 20 微秒的时间戳误差。
        left = bisect_left(events, (start + min(low for _, low, _ in options) - 20,))
        limit = end + max(high for _, _, high in options) + 20
        result = []
        for i in range(left, len(events)):
            item = events[i]
            if item.start_us >= limit:
                break
            if item.kind != kind:
                continue
            for group, low, high in options:
                if group and item.start_us <= group[-1].start_us:
                    continue
                a = max(low, item.start_us + item.duration_us - end)
                b = min(high, item.start_us - start)
                if a <= b + 20:
                    result.append((group + (item,), a, b))
                    if len(result) > 200:
                        return []
        return result

    def match(self, kind, at_ms, commands):
        """逐条传入 (连接号, 相对起点纳秒, 时长纳秒)，返回唯一匹配的语句序列或 None。"""
        if len(commands) != len(PATTERN[kind]):
            return None
        options = [((), -10_000, 10_000)]
        for (connection, offset, duration), code in zip(commands, PATTERN[kind]):
            if offset < 0 or duration <= 0:
                raise ValueError("驱动调用时间异常")
            start = at_ms * 1000 + offset / 1000
            options = self.extend(options, self.by_connection.get(connection, ()),
                                  code, start, start + duration / 1000)
            if not options:
                return None
        if len(options) != 1:
            return None
        group = options[0][0]
        keys = {(command[0], event.event) for command, event in zip(commands, group)}
        if len(keys) != len(group) or self.used.intersection(keys):
            raise ValueError("同一连接的同一语句被多次归因")
        self.used.update(keys)
        return group
