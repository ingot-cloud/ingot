import tempfile
import unittest
from pathlib import Path

from direct_chain import anonymize, join, report


class ChainTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.rows = [
            {
                "seq": 0,
                "scenario": "base",
                "rate": 1,
                "seconds": 1,
                "linked": False,
                "errors": {},
                "observations": [
                    [i, i, 200, 1, 10, 0, 100, 200, 220] for i in range(2)
                ],
                "counters": {
                    "members": 1,
                    "bootstrap": 1,
                    "businessGateway": 2,
                    "businessBff": 2,
                    "businessAccess": 2,
                },
            }
        ]
        for i, route in enumerate(("members", "bootstrap")):
            token = str(i + 1) * 32
            self.add("chain-0.ids", token)
            self.add("edge", token + " 200 0.001 0.001")
            self.add("gateway", token + " 100")
            for kind, at, size in [
                ("bff", 110, 20),
                (route, 150, 90),
                ("access", 170, 25),
            ]:
                self.add(
                    "iam" if kind == route else "auth",
                    f"{token} {kind} {at} 200 1 {size} 10 1 2 1 3 0 0 {int(kind == 'access')} 7:{size - 3}:3,",
                )
                self.add("db", f"{token}:{kind[:2]}:0 7 2 0 0")

    def add(self, name, value):
        with (self.folder / name).open("a") as output:
            print(value, file=output)

    def test_one_to_one_even_with_interleaved_receipts(self):
        for name in ("auth", "db"):
            p = self.folder / name
            p.write_text("\n".join(reversed(p.read_text().splitlines())))
        events = join(self.folder, self.rows)
        self.assertEqual(events[0]["iamOther"], 65)
        self.assertEqual(events[1]["outside"], 60)
        self.assertEqual(report(self.rows, events)[0]["commands"], 3)
        archive = anonymize(self.folder, self.rows)
        self.assertNotIn("1" * 32, str(archive))
        self.assertEqual(join(archive, self.rows), events)
        events[0]["toIam"] += 1
        with self.assertRaises(ValueError):
            report(self.rows, events)

    def test_missing_extra_duplicate_and_inconsistent_events_fail_closed(self):
        for name in ("edge", "gateway", "auth", "iam", "db", "chain-0.ids"):
            path = self.folder / name
            data = path.read_text()
            for altered in (data + data, data.split("\n", 1)[1]):
                path.write_text(altered)
                with self.subTest(source=name), self.assertRaises(ValueError):
                    join(self.folder, self.rows)
            path.write_text(data)
        for name, old, new in (
            ("db", " 7 ", " 8 "),
            ("db", ":me:", ":bo:"),
            ("auth", " 170 ", " 120 "),
            ("iam", " 200 ", " 503 "),
            ("edge", " 200 ", " 302 "),
            ("chain-0.ids", "1" * 32, "0" * 32),
        ):
            p = self.folder / name
            text = p.read_text()
            p.write_text(text.replace(old, new, 1))
            with self.subTest(change=new), self.assertRaises(ValueError):
                join(self.folder, self.rows)
            p.write_text(text)
