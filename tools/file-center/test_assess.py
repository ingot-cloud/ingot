"""P3 双口径、正反序、零计数与两种时长均不可省略。"""
from contextlib import redirect_stdout
from io import StringIO
import unittest

from assess import assess, campaign, complete, validate
from campaign import repeat, series


def sample(mode="base", sec=35, rate=10):
    photos = mode in ("photos", "pair", "mix", "warm")
    large = mode in ("large", "pair", "mix", "warm")
    n = sec * rate
    p = 10 * sec if photos else 0
    d = 25 if large else 0
    g = sec * 2 if mode in ("directory", "mix", "warm") else 0
    u = sec * 5 if mode in ("public", "mix", "warm") else 0
    business = {"members": n, "bootstrap": n}
    calls = dict(**business, photos=p, download=d, directory=g, public=u)
    return dict(scenario=mode, duration=sec, elapsed=sec, rps=rate, sampling="actuator-heap-liveThreads-cpu",
                window=[0, sec], connections={"opened": 2, "reused": 2*n-2},
                profile={"cache": "hot", "driver": "MINIO", "fingerprint": "a"*64},
                errors={}, stoppedEarly=False, avatarPages=4 if p else 0,
                verifiedBySlot=[d // 5]*5, bytesPerFile=64*1024**2, speedMiBps=8,
                downloadMiBps=40, staggered=True, streamSamples={"5": sec},
                latency={k: [10, 100, 200, 300] for k in business}, actualCount=business,
                actualMs={k: [10, 100, 200, 300] for k in business},
                serviceTimes={svc: {k: {"count": n, "ms": [1, 2, 3, 4]} for k in business}
                              for svc in ["gateway", "iam"]},
                server={k: {"count": n, "totalMs": 200} for k in business} | {"authority": {"count": 2*n, "totalMs": 10}},
                results={k: {"200": v} for k, v in calls.items() if v},
                metrics={"check": 0, "bffCommand": 2*n, "auth": 2*n, "in-service-iam": 2*n,
                         "fileGateway": p+d+g, "fileBff": p+d+g, "fileAuth": 3*p+8*g+13*d,
                         "iam": p, "transfer": p+d+u, "hits": 50*p, "gets": 0,
                         "fc1-file": 0, "mainIamBatch": 0, "failures": 0,
                         "generation.failures": 0, "generated": 0, "original.gets": 0})


class GateTest(unittest.TestCase):
    def test_both_baselines_and_both_clocks(self):
        with redirect_stdout(StringIO()):
            for key in ("actualMs", "latency"):
                for api in ("members", "bootstrap"):
                    mix = sample("mix")
                    mix[key][api][1] = 110
                    self.assertTrue(assess([sample(), mix, sample()]))
                    self.assertFalse(assess([sample(), mix]))
                    mix[key][api][1] += .01
                    self.assertFalse(assess([sample(), mix, sample()]))

    def test_complete_campaign(self):
        rows, extra = ([sample(*args) for args in plan()] for plan in (series, repeat))
        for i, row in enumerate(rows + extra):
            row["window"] = [100*i, 100*i + row["duration"]]
        with redirect_stdout(StringIO()):
            self.assertTrue(campaign(rows, extra))
            self.assertFalse(campaign(rows, []))
            self.assertFalse(complete(rows[:2] + rows[3:]))
            self.assertFalse(complete(rows[1:]))
            self.assertFalse(complete([r for r in rows if r["scenario"] != "pair"]))
            extra[1]["profile"]["driver"] = "RUSTFS"
            self.assertFalse(campaign(rows, extra))

    def test_incomplete_or_misrouted(self):
        for change in ({"errors": {"429": 1}}, {"avatarPages": 1}, {"downloadMiBps": 32},
                       {"elapsed": 34}, {"verifiedBySlot": [0, 10, 5, 5, 5]}, {"results": {}}):
            self.assertTrue(validate(sample("mix") | change))
        for metric in ("fileGateway", "fileBff", "fileAuth", "transfer", "iam", "auth",
                       "mainIamBatch", "fc1-file", "failures", "check", "gets", "hits"):
            row = sample("mix")
            del row["metrics"][metric]
            self.assertTrue(validate(row))

    def test_missing_source_and_inconsistent_traffic(self):
        for change in ({"connections": {}}, {"window": [0, 0]}, {"sampling": ""}):
            self.assertTrue(validate(sample() | change))
        for mode in ("mix", "base"):
            row = sample(mode)
            row["metrics"]["gets"] = -2
            row["metrics"]["hits"] += 2
            self.assertTrue(validate(row))
        row = sample("mix")
        row["profile"]["cache"] = "low"
        self.assertIn("low-miss-load", validate(row))
