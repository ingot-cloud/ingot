import unittest
from unittest.mock import AsyncMock, patch

from direct_campaign import matrix, stability
from direct_measure import early_wake
from direct_wakeup import PLAN, evaluate


class WakeupTest(unittest.IsolatedAsyncioTestCase):
    async def test_early_wake_yields_until_original_deadline(self):
        with (
            patch("direct_measure.wait_until", new_callable=AsyncMock) as timer,
            patch(
                "direct_measure.time.monotonic_ns",
                side_effect=[995000000, 999999999, 1000000000],
            ),
            patch("direct_measure.asyncio.sleep", new_callable=AsyncMock) as step,
        ):
            await early_wake(1000000000)
            timer.assert_awaited_once_with(0.992)
            self.assertEqual(step.await_count, 2)
            step.assert_awaited_with(0)

    async def test_late_wake_never_moves_the_deadline(self):
        with (
            patch("direct_measure.wait_until", new_callable=AsyncMock),
            patch("direct_measure.time.monotonic_ns", return_value=1000005000),
            patch("direct_measure.asyncio.sleep", new_callable=AsyncMock) as step,
        ):
            await early_wake(1000000000)
            step.assert_not_awaited()

    def test_diagnostic_plan_cannot_replace_an_acceptance_window(self):
        self.assertEqual(
            [w.mode for w in PLAN],
            ["wake-normal", "wake-early", "wake-early", "wake-normal"],
        )
        self.assertFalse(
            {w.mode for w in PLAN} & {w.mode for w in matrix() + stability()}
        )
        for spec in PLAN:
            self.assertEqual(spec.counts(0), stability()[4].counts(0))
        with self.assertRaises(ValueError):
            evaluate([])
        for cpu in (None, False, -1, 0, 61000000000):
            with self.assertRaisesRegex(ValueError, "CPU"):
                evaluate([{"authFile": True, "iamFile": True, "emitterCpuNs": cpu}] * 4)
