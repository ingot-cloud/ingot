"""查单 SQL 匹配要求同一调用内具有共同钟差，并避免重复归因。"""
import unittest

from match_receipt_sql import PATTERN, Statement, StatementIndex


def sample():
    records, commands = [], []
    for i, kind in enumerate(PATTERN["iam"]):
        sid = 1 if i == 0 else 2
        commands.append((sid, i * 500_000, 300_000))
        records.append((sid, Statement(1_000_000 + 500*i - 700, 100, 3, kind, i)))
    return records, commands


class MatchTest(unittest.TestCase):
    def test_cross_connection_and_no_reuse(self):
        events, commands = sample()
        index = StatementIndex(reversed(events))
        self.assertEqual(index.match("iam", 1000, commands), tuple(row for _, row in events))
        with self.assertRaises(ValueError):
            index.match("iam", 1000, commands)

    def test_ambiguous_missing_wrong_connection_or_drift(self):
        events, commands = sample()
        first = events[0][1]
        for records in (events + [(1, first._replace(event=91))], events[1:],
                        [(3, first)] + events[1:], [(1, first._replace(kind="commit"))] + events[1:],
                        [(1, first._replace(start_us=998000))] + events[1:]):
            self.assertIsNone(StatementIndex(records).match("iam", 1000, commands))

    def test_wrong_command_count_and_invalid_duration(self):
        events, commands = sample()
        self.assertIsNone(StatementIndex(events).match("iam", 1000, commands[:-1]))
        with self.assertRaises(ValueError):
            StatementIndex(events).match("iam", 1000, [(1, 0, -1)] + commands[1:])


if __name__ == "__main__":
    unittest.main()
