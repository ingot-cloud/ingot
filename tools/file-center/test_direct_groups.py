import unittest

from direct_groups import EXPECTED, SQL_ROLES, capture, replacements, verify


class PhysicalGroupsTest(unittest.TestCase):
    def setUp(self):
        self.rows = []
        self.cpu = {}
        for index, tag in enumerate(sorted(EXPECTED)):
            name, group, cpu = tag.split("/")
            self.cpu[str(index)] = cpu
            self.rows.append(
                [
                    name,
                    str(index),
                    str(index),
                    group,
                    *(["1000", "1"] if cpu == "1" else ["0", "50"]),
                ]
            )

    def read(self):
        return capture({k: k for k in SQL_ROLES}, lambda sql: self.rows, self.cpu)[0]

    def test_rebuild_all(self):
        a = self.read()
        for row in self.rows:
            row[1] += "9"
        result = replacements(a, self.read())
        self.assertEqual(sum(result["replaced"].values()), 7)
        next(iter(result.values()))["auth/FC3_B/0"] += 1
        with self.assertRaises(ValueError):
            verify(result)
        with self.assertRaises(ValueError):
            replacements(a, a)

    def test_drift_rejected(self):
        index = next(
            i
            for i, row in enumerate(self.rows)
            if row[0] == "member" and row[3] == "FC3_F"
        )
        row = self.rows[index]
        row[3] = "USR_default"
        with self.assertRaises(ValueError):
            self.read()
        row[3] = "FC3_F"
        self.cpu[str(index)] = "0-1"
        with self.assertRaises(ValueError):
            self.read()
        self.cpu[str(index)] = "1"
        row[4:] = ["0", "50"]
        with self.assertRaises(ValueError):
            self.read()
