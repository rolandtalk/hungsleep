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



    def test_4stage_rem_deep_light_with_hrv_and_clear_mind_wake(self):
        """Verify A1 coverage %, A2 Clear-Mind Wake logging, and A3 4-stage REM/Deep/Light."""
        rng = random.Random(11)
        start_ms = 1_800_000_000_000
        epochs = []
        # 40m awake baseline (HR ~76) + 90m Bout 1 (early Deep) + 9m Clear-Mind Wake + 160m Bout 2 (late REM cycles)
        total_epochs = (40 + 90 + 9 + 160) * 2
        for i in range(total_epochs):
            ts_s = start_ms + i * 30_000
            ts_e = ts_s + 30_000
            m = i * 0.5
            if m < 40:  # active awake baseline
                enmo, std, dang, hr, rmssd, sdnn = 45.0, 35.0, 18.0, 76.0 + rng.uniform(-2, 2), 25.0, 35.0
            elif m < 130:  # Bout 1: 90m, strong Deep in min 15-60
                bm = m - 40
                if 15 <= bm <= 60:
                    enmo, std, dang, hr, rmssd, sdnn = 0.8, 1.5, 0.3, 57.0 + rng.uniform(-0.4, 0.4), 68.0, 58.0
                else:
                    enmo, std, dang, hr, rmssd, sdnn = 3.5, 3.0, 1.2, 62.0 + rng.uniform(-0.8, 0.8), 44.0, 48.0
            elif m < 139:  # 9-minute Clear-Mind Wake (on-body, gentle wrist turn)
                enmo, std, dang, hr, rmssd, sdnn = 12.0, 18.0, 35.0, 71.0, 30.0, 42.0
            else:  # Bout 2: 160m, late-night REM waves around cluster elapsed 160-195 & 245-280
                cm = m - 40
                in_rem_wave = (155 <= cm <= 195) or (240 <= cm <= 285)
                if in_rem_wave:
                    enmo, std, dang = 1.8, 2.0, 0.8
                    hr = 63.5 + (3.2 if (i % 2 == 0) else -1.8)  # phasic HR variability
                    rmssd, sdnn = 32.0, 62.0  # elevated SDNN/RMSSD sympathetic burst
                else:
                    enmo, std, dang, hr, rmssd, sdnn = 4.2, 4.0, 1.4, 61.5 + rng.uniform(-0.7, 0.7), 45.0, 48.0
            epochs.append({
                "ts_start_ms": ts_s, "ts_end_ms": ts_e,
                "enmo_mg": enmo, "acc_std_mg": std,
                "angle_z_deg": 5.0, "angle_z_change_deg": dang,
                "hr_mean": hr, "on_body": True,
                "hrv_rmssd_ms": rmssd, "hrv_sdnn_ms": sdnn, "ibi_samples": 28,
            })

        res = detect_sleep_bouts(epochs, DetectorConfig())
        # A2 preserved: 9m clear-mind wake splits into 2 bouts and logs 1 clear_mind_wake
        self.assertEqual(len(res["bouts"]), 2, f"Expected 2 bouts around 9m wake: {res['bouts']}")
        self.assertEqual(len(res["clear_mind_wakes"]), 1)
        self.assertAlmostEqual(res["clear_mind_wakes"][0]["duration_min"], 9.0, delta=1.5)
        # A1 full coverage
        self.assertGreaterEqual(res["stages"]["coverage_pct"], 98)
        # A3 4-stage HRV model detects REM, Deep, and Light
        self.assertTrue(res["stages"]["hrv_available"])
        self.assertEqual(res["stages"]["staging_model"], "walch_4stage_hrv")
        self.assertGreater(res["stages"]["rem_min"], 25.0)
        self.assertGreater(res["stages"]["deep_min"], 25.0)
        self.assertGreater(res["stages"]["light_min"], 30.0)

    def test_fatigue_readiness_detects_sleep_debt_and_quiet_hr_drift(self):
        """Short fragmented sleep + elevated evening quiet HR should lower Readiness and flag fatigue."""
        from detector import compute_fatigue_readiness

        start_ms = 1_800_000_000_000
        # 1) Fatigued scenario: 240m fragmented across 4 bouts (max 90m), quiet baseline ~70 bpm, recent quiet HR ~80 bpm, 8h awake
        fatigued_epochs = []
        for i in range(60):  # early quiet awake baseline (~70 bpm)
            fatigued_epochs.append({
                "ts_start_ms": start_ms + i * 60_000,
                "on_body": True, "stage": "awake", "enmo_mg": 5.0, "hr_mean": 70.0,
            })
        # recent 2h quiet awake with +10 bpm HR drift (80 bpm, 8h after last bout)
        bout_end = start_ms + 300 * 60_000
        recent_start = bout_end + 6 * 3600_000
        for i in range(120):
            fatigued_epochs.append({
                "ts_start_ms": recent_start + i * 60_000,
                "on_body": True, "stage": "awake", "enmo_mg": 6.0, "hr_mean": 80.0,
            })
        fatigued_bouts = [
            {"ts_start_ms": start_ms + 60 * 60_000, "ts_end_ms": start_ms + 120 * 60_000, "duration_min": 60.0, "avg_hr": 66.0},
            {"ts_start_ms": start_ms + 130 * 60_000, "ts_end_ms": start_ms + 220 * 60_000, "duration_min": 90.0, "avg_hr": 65.0},
            {"ts_start_ms": start_ms + 230 * 60_000, "ts_end_ms": start_ms + 275 * 60_000, "duration_min": 45.0, "avg_hr": 67.0},
            {"ts_start_ms": start_ms + 280 * 60_000, "ts_end_ms": bout_end, "duration_min": 45.0, "avg_hr": 66.0},
        ]
        res_tired = compute_fatigue_readiness(fatigued_epochs, fatigued_bouts, awake_hr_baseline=76.0, goal_min=420.0)
        self.assertTrue(res_tired["available"])
        self.assertLess(res_tired["readiness_score"], 50)
        self.assertEqual(res_tired["level"], "high_fatigue")
        self.assertGreaterEqual(res_tired["metrics"]["hr_drift_bpm"], 8.0)

        # 2) Rested scenario: 440m unbroken sleep, steady quiet HR ~70 bpm, 3h awake, strong 18% dip
        rested_epochs = []
        for i in range(180):
            rested_epochs.append({
                "ts_start_ms": start_ms + 500 * 60_000 + i * 60_000,
                "on_body": True, "stage": "awake", "enmo_mg": 6.0, "hr_mean": 70.0,
            })
        rested_bouts = [
            {"ts_start_ms": start_ms, "ts_end_ms": start_ms + 440 * 60_000, "duration_min": 440.0, "avg_hr": 60.0},
        ]
        res_fresh = compute_fatigue_readiness(rested_epochs, rested_bouts, awake_hr_baseline=75.0, goal_min=420.0)
        self.assertTrue(res_fresh["available"])
        self.assertGreaterEqual(res_fresh["readiness_score"], 85)
        self.assertEqual(res_fresh["level"], "fresh")

        # 3) Health Connect HRV drop (-25% vs baseline) + Skin Temp +0.7°C lowers readiness & shows biometrics
        res_hc = compute_fatigue_readiness(
            rested_epochs,
            rested_bouts,
            awake_hr_baseline=75.0,
            goal_min=420.0,
            biometrics={
                "hrv_rmssd_ms": 30.0,
                "hrv_baseline_ms": 42.0,
                "hrv_samples": 12,
                "spo2_pct": 97.0,
                "respiratory_rate": 15.2,
                "skin_temp_delta_c": 0.7,
                "hc_connected": True,
                "hc_last_sync_ms": 1_800_000_000_000,
                "hc_device_model": "Samsung Galaxy",
            },
        )
        self.assertTrue(res_hc["hrv_available"])
        self.assertLess(res_hc["readiness_score"], res_fresh["readiness_score"])
        self.assertEqual(res_hc["biometrics"]["hrv_rmssd_ms"], 30.0)
        self.assertTrue(any("HRV dropped" in d for d in res_hc["drivers"]))
        self.assertTrue(any("skin temp" in d for d in res_hc["drivers"]))

    def test_day_bounds_01am_separation(self):
        """01:00 AM day cut groups date 01:00 -> next day 01:00, and 00:07 AM belongs to previous day."""
        from datetime import datetime
        from app import current_sleep_date, day_bounds_ms

        s_ms, e_ms = day_bounds_ms("2027-01-02", night_hour=1)
        self.assertEqual(datetime.fromtimestamp(s_ms / 1000.0).strftime("%Y-%m-%d %H:%M"), "2027-01-02 01:00")
        self.assertEqual(datetime.fromtimestamp(e_ms / 1000.0).strftime("%Y-%m-%d %H:%M"), "2027-01-03 01:00")

        # 00:07 AM on Jan 3 still belongs to Jan 2; 01:05 AM on Jan 3 switches to Jan 3
        self.assertEqual(current_sleep_date(1, datetime(2027, 1, 3, 0, 7)), "2027-01-02")
        self.assertEqual(current_sleep_date(1, datetime(2027, 1, 3, 1, 5)), "2027-01-03")

        # Evening night_hour=21 still maps prev day 21:00 -> date 21:00
        s21, e21 = day_bounds_ms("2027-01-02", night_hour=21)
        self.assertEqual(datetime.fromtimestamp(s21 / 1000.0).strftime("%Y-%m-%d %H:%M"), "2027-01-01 21:00")
        self.assertEqual(datetime.fromtimestamp(e21 / 1000.0).strftime("%Y-%m-%d %H:%M"), "2027-01-02 21:00")

if __name__ == "__main__":
    unittest.main()
