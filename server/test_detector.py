"""Unit tests for the 24/7 Window-Agnostic Sleep & Nap Detector."""

import math
import random
import unittest

from detector import DetectorConfig, detect_sleep_bouts


class TestSleepNapDetector(unittest.TestCase):
    def _make_day(self):
        rng = random.Random(7)
        start_ms = 1_800_000_000_000
        epochs = []
        prev_angle = 10.0
        for i in range(2880):
            ts_start = start_ms + i * 30_000
            ts_end = ts_start + 30_000
            m = i * 0.5

            in_main = 30 <= m < 375        # 00:30 - 06:15 (345 min)
            in_desk = 480 <= m < 525       # 08:00 - 08:45 (off-body!)
            in_tv = 660 <= m < 695         # 11:00 - 11:35 (motionless awake)
            in_nap1 = 850 <= m < 905       # 14:10 - 15:05 (55 min)
            in_nap2 = 1160 <= m < 1190     # 19:20 - 19:50 (30 min)

            if in_desk:
                on_body, enmo, std, ang, hr = False, 0.5, 0.2, 89.0, None
            elif in_main:
                on_body = True
                if 200 <= m < 203:  # 3-minute brief rollover
                    enmo, std, ang, hr = 35.0, 22.0, prev_angle + 12.0, 64.0
                else:
                    enmo = rng.uniform(3.0, 9.0)
                    std = rng.uniform(2.0, 6.0)
                    ang = prev_angle + rng.uniform(-1.0, 1.0)
                    hr = 55.0 + 2.0 * math.sin(m / 20.0)
            elif in_nap1 or in_nap2:
                on_body = True
                enmo = rng.uniform(3.0, 10.0)
                std = rng.uniform(2.0, 7.0)
                ang = prev_angle + rng.uniform(-1.2, 1.2)
                hr = rng.uniform(57.0, 61.0)
            elif in_tv:
                on_body = True
                enmo = rng.uniform(7.0, 13.0)
                std = rng.uniform(4.0, 9.0)
                ang = prev_angle + rng.uniform(-1.5, 1.5)
                hr = rng.uniform(74.0, 79.0)  # awake HR!
            else:
                on_body = True
                enmo = rng.uniform(25.0, 95.0)
                std = rng.uniform(18.0, 55.0)
                ang = rng.uniform(-40.0, 40.0)
                hr = rng.uniform(72.0, 90.0)

            delta = abs(ang - prev_angle)
            prev_angle = ang
            epochs.append(
                {
                    "ts_start_ms": ts_start,
                    "ts_end_ms": ts_end,
                    "enmo_mg": enmo,
                    "acc_std_mg": std,
                    "angle_z_deg": ang,
                    "angle_z_change_deg": delta,
                    "hr_mean": hr,
                    "on_body": on_body,
                }
            )
        return start_ms, epochs

    def test_detects_main_sleep_and_both_daytime_naps_only(self):
        _, epochs = self._make_day()
        res = detect_sleep_bouts(epochs, DetectorConfig())
        bouts = res["bouts"]

        self.assertIsNotNone(res["awake_hr_baseline"])
        self.assertGreater(res["awake_hr_baseline"], 70.0)

        # Must find exactly 3 bouts: 1 main sleep + 2 daytime naps
        # (Off-wrist charging at 08:00 and motionless TV at 11:00 must be rejected!)
        self.assertEqual(len(bouts), 3, f"Unexpected bouts: {bouts}")
        self.assertEqual(bouts[0]["kind"], "main_sleep")
        self.assertAlmostEqual(bouts[0]["duration_min"], 345.0, delta=3.0)

        self.assertEqual(bouts[1]["kind"], "nap")
        self.assertAlmostEqual(bouts[1]["duration_min"], 55.0, delta=2.0)

        self.assertEqual(bouts[2]["kind"], "nap")
        self.assertAlmostEqual(bouts[2]["duration_min"], 30.0, delta=2.0)


if __name__ == "__main__":
    unittest.main()
