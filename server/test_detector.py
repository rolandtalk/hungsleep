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

    def test_does_not_merge_across_vigorous_awake_walking_gap(self):
        start_ms = 1_800_000_000_000
        epochs = []
        # 10m quiet sitting (too short for nap) + 3m vigorous walking + 25m real nap + 20m active awake
        for i in range(116):
            ts_s = start_ms + i * 30_000
            ts_e = ts_s + 30_000
            m = i * 0.5
            if m < 10:  # quiet sitting
                enmo, std, dang, hr = 0.5, 2.0, 1.0, 72.0
            elif m < 13:  # vigorous walking/standing up!
                enmo, std, dang, hr = 120.0, 260.0, 35.0, 86.0
            elif m < 38:  # real 25-min nap
                enmo, std, dang, hr = 0.2, 0.8, 0.2, 68.0
            else:  # active awake baseline (~84 bpm)
                enmo, std, dang, hr = 45.0, 40.0, 20.0, 84.0
            epochs.append({
                "ts_start_ms": ts_s, "ts_end_ms": ts_e,
                "enmo_mg": enmo, "acc_std_mg": std,
                "angle_z_deg": 5.0, "angle_z_change_deg": dang,
                "hr_mean": hr, "on_body": True,
            })
        res = detect_sleep_bouts(epochs, DetectorConfig())
        self.assertEqual(len(res["bouts"]), 1, f"Should not merge across walking gap: {res['bouts']}")
        self.assertAlmostEqual(res["bouts"][0]["duration_min"], 25.0, delta=2.0)

    def test_overlapping_confirmed_override_supersedes_shifted_auto_bout(self):
        from app import merge_bouts_with_overrides

        auto = [{
            "bout_key": "1000_5000", "ts_start_ms": 1000, "ts_end_ms": 5000,
            "duration_min": 66.7, "kind": "nap", "status": "candidate",
            "avg_hr": 75.0, "min_hr": 70.0, "avg_enmo_mg": 1.0, "efficiency_pct": 85,
            "confidence": 0.9, "source": "auto",
        }]
        overrides = {
            "2500_4900": {
                "bout_key": "2500_4900", "ts_start_ms": 2500, "ts_end_ms": 4900,
                "kind": "nap", "status": "confirmed", "note": "",
            }
        }
        merged = merge_bouts_with_overrides(auto, overrides)
        self.assertEqual(len(merged), 1, f"Overlapping override must supersede auto bout: {merged}")
        self.assertEqual(merged[0]["status"], "confirmed")
        self.assertEqual(merged[0]["ts_start_ms"], 2500)

    def test_rejects_desk_sitting_with_frequent_wrist_rotations(self):
        start_ms = 1_800_000_000_000
        epochs = []
        # 25 min sitting at desk (low ENMO 0.5-4mg, HR 75-78, frequent wrist angle turns 15-60 deg)
        # + 20 min active walking (HR 84-90)
        for i in range(90):
            ts_s = start_ms + i * 30_000
            ts_e = ts_s + 30_000
            if i < 50:
                enmo = 0.5 if i % 2 == 0 else 3.5
                std = 4.0 if i % 2 == 0 else 22.0
                dang = 28.0 if i % 2 == 0 else 42.0
                hr = 76.0
            else:
                enmo, std, dang, hr = 45.0, 50.0, 25.0, 86.0
            epochs.append({
                "ts_start_ms": ts_s, "ts_end_ms": ts_e,
                "enmo_mg": enmo, "acc_std_mg": std,
                "angle_z_deg": 10.0, "angle_z_change_deg": dang,
                "hr_mean": hr, "on_body": True,
            })
        res = detect_sleep_bouts(epochs, DetectorConfig(min_nap_minutes=10.0))
        self.assertEqual(len(res["bouts"]), 0, f"Desk sitting with wrist turns must not be a nap: {res['bouts']}")


if __name__ == "__main__":
    unittest.main()
