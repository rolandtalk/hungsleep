"""
24/7 Window-Agnostic Sleep & Nap Detection Engine (v2 — A1 Coverage + A3 4-Stage Staging).

Combines GGIR / van Hees wrist-angle stillness + ENMO actigraphy, personalized optical
Heart Rate drop, optional beat-to-beat HRV (RMSSD/SDNN from TYPE_HEART_BEAT), strict
off-body masking, and a Walch-inspired 4-stage Viterbi sleep stager (Awake / REM / Light / Deep).

Preserves strict inter-bout separation (max_gap_merge_minutes = 6.0) so conscious
"Clear-Mind Wake" moments during the night remain explicitly logged rather than erased.
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from statistics import median
from typing import Any, Dict, List, Optional, Tuple


@dataclass
class DetectorConfig:
    min_nap_minutes: float = 15.0
    main_sleep_minutes: float = 180.0
    max_gap_merge_minutes: float = 6.0
    clear_mind_wake_max_minutes: float = 45.0
    enmo_threshold_mg: float = 18.0
    acc_std_threshold_mg: float = 15.0
    angle_change_threshold_deg: float = 5.0
    # HR must be <= (awake_baseline_hr - hr_drop_bpm) when HR is available
    hr_drop_bpm: float = 4.0
    epoch_seconds: int = 30


def estimate_awake_hr_baseline(epochs: List[Dict[str, Any]]) -> Optional[float]:
    """
    Estimate the user's quiet awake heart rate baseline (25th percentile of active/awake
    on-body epochs so sitting/TV-watching HR isn't misclassified as a sleep HR dip).
    """
    awake_hrs: List[float] = []
    all_hrs: List[float] = []
    for e in epochs:
        hr = e.get("hr_mean")
        if not e.get("on_body") or hr is None or hr < 30 or hr > 220:
            continue
        all_hrs.append(float(hr))
        if 18.0 <= float(e.get("enmo_mg", 0.0)) <= 120.0:
            awake_hrs.append(float(hr))

    if len(awake_hrs) >= 10:
        sorted_awake = sorted(awake_hrs)
        idx = int(0.25 * (len(sorted_awake) - 1))
        return round(float(sorted_awake[idx]), 1)
    if len(all_hrs) >= 10:
        sorted_hrs = sorted(all_hrs)
        idx = int(0.55 * (len(sorted_hrs) - 1))
        return round(float(sorted_hrs[idx]), 1)
    return None


def score_epoch(
    e: Dict[str, Any],
    awake_hr_baseline: Optional[float],
    cfg: DetectorConfig,
) -> Dict[str, Any]:
    """Compute a 0..1 sleep probability score and boolean `is_sleep_like` for a single 30s epoch."""
    on_body = bool(e.get("on_body", True))
    hr = e.get("hr_mean")
    enmo = float(e.get("enmo_mg", 0.0))
    acc_std = float(e.get("acc_std_mg", 0.0))
    angle_delta = float(e.get("angle_z_change_deg", 0.0))

    if not on_body:
        return {"sleep_score": 0.0, "is_sleep_like": False, "reason": "off_body"}

    still_enmo = enmo <= cfg.enmo_threshold_mg
    still_std = acc_std <= cfg.acc_std_threshold_mg
    still_angle = angle_delta <= cfg.angle_change_threshold_deg

    motion_score = (
        (0.45 if still_enmo else max(0.0, 0.45 * (1.0 - (enmo - cfg.enmo_threshold_mg) / 40.0)))
        + (0.25 if still_std else 0.0)
        + (0.30 if still_angle else max(0.0, 0.30 * (1.0 - (angle_delta - cfg.angle_change_threshold_deg) / 15.0)))
    )

    if hr is not None and awake_hr_baseline is not None:
        hr_f = float(hr)
        hr_threshold = awake_hr_baseline - cfg.hr_drop_bpm
        if hr_f <= hr_threshold:
            hr_score = 1.0
        elif hr_f <= hr_threshold + 1.5:
            hr_score = 0.55
        elif hr_f <= awake_hr_baseline:
            hr_score = 0.20
        else:
            hr_score = 0.0
        combined = 0.55 * motion_score + 0.45 * hr_score
        is_sleep_like = (
            (motion_score >= 0.72)
            and (angle_delta <= 12.0)
            and (hr_score >= 0.55)
            and (combined >= 0.72)
        )
    else:
        combined = motion_score
        is_sleep_like = (motion_score >= 0.85) and (angle_delta <= 8.0)

    return {
        "sleep_score": round(combined, 3),
        "is_sleep_like": is_sleep_like,
        "reason": "sleep_like" if is_sleep_like else "awake",
    }


def _std(vals: List[float]) -> float:
    if len(vals) < 2:
        return 0.0
    m = sum(vals) / len(vals)
    return math.sqrt(sum((v - m) ** 2 for v in vals) / len(vals))


def _stage_bout_epochs_4stage(
    slice_epochs: List[Dict[str, Any]],
    cluster_start_ms: int,
    cluster_hr_med: Optional[float],
    cluster_rmssd_med: Optional[float],
    cluster_sdnn_med: Optional[float],
    cluster_total_span_min: float,
) -> List[str]:
    """
    Walch-inspired 4-stage sleep classifier ('awake' | 'rem' | 'light' | 'deep') with
    Viterbi temporal smoothing across sleep epochs.

    Uses:
      - Local actigraphy stillness (ENMO, wrist Z-angle change)
      - Relative HR drop + local HR variability (low/steady -> Deep; elevated/variable -> REM)
      - Beat-to-beat HRV RMSSD & SDNN when available from Pixel Watch 3 TYPE_HEART_BEAT
      - Nocturnal ultradian (~90 min) sleep-cycle prior across the overnight cluster
    """
    n = len(slice_epochs)
    if n == 0:
        return []

    states = ("light", "deep", "rem")
    # Log-transition matrix: smooth realistic 10-25m stage dwells while allowing natural Light <-> Deep / REM cycles
    trans = {
        "light": {"light": -0.08, "deep": -0.58, "rem": -0.62},
        "deep": {"light": -0.55, "deep": -0.10, "rem": -1.80},
        "rem": {"light": -0.58, "deep": -1.80, "rem": -0.10},
    }

    sleep_indices = [i for i, e in enumerate(slice_epochs) if e.get("is_sleep_like")]
    result = ["awake"] * n
    if not sleep_indices:
        return result

    # Precompute per-sleep-epoch emission log-scores
    emissions: List[Dict[str, float]] = []
    for pos, idx in enumerate(sleep_indices):
        ep = slice_epochs[idx]
        ts_c = int(ep["ts_start_ms"])
        elapsed_min = max(0.0, (ts_c - cluster_start_ms) / 60000.0)

        # Gather local ±4 min neighborhood inside bout for smooth features
        win_hrs: List[float] = []
        win_enmo: List[float] = []
        win_ang: List[float] = []
        win_rmssd: List[float] = []
        win_sdnn: List[float] = []
        for j in range(max(0, idx - 8), min(n, idx + 9)):
            nb = slice_epochs[j]
            if abs(int(nb["ts_start_ms"]) - ts_c) > 270_000:
                continue
            win_enmo.append(float(nb.get("enmo_mg", 0.0)))
            win_ang.append(float(nb.get("angle_z_change_deg", 0.0)))
            if nb.get("hr_mean") is not None:
                win_hrs.append(float(nb["hr_mean"]))
            if nb.get("hrv_rmssd_ms") is not None:
                win_rmssd.append(float(nb["hrv_rmssd_ms"]))
            if nb.get("hrv_sdnn_ms") is not None:
                win_sdnn.append(float(nb["hrv_sdnn_ms"]))

        enmo_med = float(median(win_enmo)) if win_enmo else float(ep.get("enmo_mg", 0.0))
        ang_mean = sum(win_ang) / len(win_ang) if win_ang else float(ep.get("angle_z_change_deg", 0.0))
        hr_v = float(ep["hr_mean"]) if ep.get("hr_mean") is not None else (sum(win_hrs) / len(win_hrs) if win_hrs else None)
        hr_rel = (hr_v - cluster_hr_med) if (hr_v is not None and cluster_hr_med is not None) else 0.0
        hr_std = _std(win_hrs)

        rmssd_v = sum(win_rmssd) / len(win_rmssd) if win_rmssd else None
        sdnn_v = sum(win_sdnn) / len(win_sdnn) if win_sdnn else None

        # --- Base Light (N1/N2) score: dominant baseline restorative stage (~55-65%) ---
        s_light = 0.65
        if enmo_med > 6.0 or ang_mean > 2.5:
            s_light += 0.45

        # --- Deep (N3) score: ultra-still, lowest & steadiest HR, early-night peak ---
        s_deep = -0.10
        if enmo_med <= 2.5 and ang_mean <= 1.2:
            s_deep += 0.50
        elif enmo_med <= 5.5 and ang_mean <= 1.8:
            s_deep += 0.25
        else:
            s_deep -= 0.75

        if hr_v is not None and cluster_hr_med is not None:
            if hr_rel <= -2.0:
                s_deep += 0.85
            elif hr_rel <= -0.9:
                s_deep += 0.48
            elif hr_rel >= 1.0:
                s_deep -= 0.65

        if len(win_hrs) >= 3:
            if hr_std <= 1.4:
                s_deep += 0.30
            elif hr_std >= 2.5:
                s_deep -= 0.45

        # HRV boost for Deep: elevated parasympathetic RMSSD relative to night median
        if rmssd_v is not None and cluster_rmssd_med is not None and cluster_rmssd_med > 0:
            rmssd_ratio = rmssd_v / cluster_rmssd_med
            if rmssd_ratio >= 1.15:
                s_deep += 0.60
            elif rmssd_ratio <= 0.82:
                s_deep -= 0.35

        # Physiological early-to-mid night Deep prior (strong in cycles 1-2, tapers late night)
        if elapsed_min <= 170.0:
            s_deep += 0.38 * math.exp(-((elapsed_min - 65.0) ** 2) / (2.0 * 75.0 ** 2))
        elif elapsed_min > 240.0:
            s_deep -= 0.35

        # --- REM score: muscle atonia stillness + HR instability/elevation + 90m ultradian wave ---
        s_rem = -0.15
        # Physiological REM latency: suppressed in first 45 min of sleep or short daytime naps
        if cluster_total_span_min < 60.0 or elapsed_min < 45.0:
            s_rem -= 2.4
        else:
            night_ramp = min(1.0, max(0.0, (elapsed_min - 45.0) / 140.0))
            # ~90-minute ultradian REM wave peaking around ~85m, ~175m, ~265m
            ultradian = 0.5 * (1.0 + math.sin(2.0 * math.pi * (elapsed_min - 62.0) / 90.0))
            s_rem += 0.38 * night_ramp + 0.65 * ultradian

            # REM muscle atonia (low gross motion; slight phasic twitches allowed)
            if enmo_med <= 5.5 and ang_mean <= 3.0:
                s_rem += 0.32
            elif enmo_med > 9.0:
                s_rem -= 0.70

            # Autonomic signature: HR at/above sleep median + higher local HR variability
            if hr_v is not None and cluster_hr_med is not None:
                if hr_rel >= 0.4:
                    s_rem += 0.52
                elif hr_rel >= -0.6:
                    s_rem += 0.25
                elif hr_rel <= -2.2:
                    s_rem -= 0.65

            if len(win_hrs) >= 3:
                if hr_std >= 1.8:
                    s_rem += 0.55
                elif hr_std >= 1.1:
                    s_rem += 0.26
                elif hr_std <= 0.65:
                    s_rem -= 0.25

            # Beat-to-beat HRV signature for REM: higher SDNN/RMSSD ratio (sympathetic bursts)
            if (
                rmssd_v is not None
                and sdnn_v is not None
                and cluster_rmssd_med is not None
                and cluster_sdnn_med is not None
                and rmssd_v > 0
                and cluster_rmssd_med > 0
            ):
                cur_bal = sdnn_v / rmssd_v
                med_bal = cluster_sdnn_med / cluster_rmssd_med
                if cur_bal >= med_bal * 1.15:
                    s_rem += 0.60
                elif cur_bal <= med_bal * 0.85:
                    s_rem -= 0.30

        emissions.append({"light": s_light, "deep": s_deep, "rem": s_rem})

    # Viterbi decoding across sleep_indices
    dp: List[Dict[str, float]] = []
    back: List[Dict[str, str]] = []
    init_prior = {"light": 0.0, "deep": -0.3, "rem": -1.2}
    dp.append({st: init_prior[st] + emissions[0][st] for st in states})
    back.append({st: st for st in states})

    for t in range(1, len(sleep_indices)):
        cur_dp: Dict[str, float] = {}
        cur_bk: Dict[str, str] = {}
        for st in states:
            best_prev = max(states, key=lambda prev: dp[t - 1][prev] + trans[prev][st])
            cur_dp[st] = dp[t - 1][best_prev] + trans[best_prev][st] + emissions[t][st]
            cur_bk[st] = best_prev
        dp.append(cur_dp)
        back.append(cur_bk)

    best_last = max(states, key=lambda st: dp[-1][st])
    decoded = [""] * len(sleep_indices)
    cur_st = best_last
    for t in range(len(sleep_indices) - 1, -1, -1):
        decoded[t] = cur_st
        cur_st = back[t][cur_st]

    for pos, idx in enumerate(sleep_indices):
        result[idx] = decoded[pos]
    return result


def _epoch_time_weights_min(
    slice_epochs: List[Dict[str, Any]],
    bout_start_ms: int,
    bout_end_ms: int,
    epoch_sec: int = 30,
) -> List[float]:
    """
    Compute proportional time weight (in minutes) represented by each recorded epoch inside
    a bout so stage minutes reconcile cleanly with bout duration even when minor Doze gaps occur.
    When coverage is ~100%, every epoch naturally receives 0.5 min.
    """
    n = len(slice_epochs)
    if n == 0:
        return []
    if n == 1:
        return [max(epoch_sec / 60.0, (bout_end_ms - bout_start_ms) / 60000.0)]

    mids = [0.5 * (int(e["ts_start_ms"]) + int(e["ts_end_ms"])) for e in slice_epochs]
    weights: List[float] = []
    for i in range(n):
        left = float(bout_start_ms) if i == 0 else 0.5 * (mids[i - 1] + mids[i])
        right = float(bout_end_ms) if i == n - 1 else 0.5 * (mids[i] + mids[i + 1])
        w_min = max(0.0, (right - left) / 60000.0)
        weights.append(w_min)
    return weights


def detect_sleep_bouts(
    epochs: List[Dict[str, Any]],
    cfg: Optional[DetectorConfig] = None,
) -> Dict[str, Any]:
    """
    Detect all sleep & nap bouts across chronologically sorted epochs, regardless of time of day.
    Preserves strict 6-min gap merging (A2) so conscious Clear-Mind Wake gaps remain visible.
    """
    cfg = cfg or DetectorConfig()
    empty_stages = {
        "rem_min": 0.0,
        "light_min": 0.0,
        "core_min": 0.0,
        "deep_min": 0.0,
        "awake_in_bout_min": 0.0,
        "coverage_pct": 0,
        "recorded_min": 0.0,
        "hrv_available": False,
        "staging_model": "walch_4stage_hr_motion",
    }
    if not epochs:
        return {
            "awake_hr_baseline": None,
            "bouts": [],
            "clear_mind_wakes": [],
            "stages": empty_stages,
            "scored_epochs": [],
        }

    ordered = sorted(epochs, key=lambda x: int(x["ts_start_ms"]))
    baseline_hr = estimate_awake_hr_baseline(ordered)

    scored: List[Dict[str, Any]] = []
    flags: List[bool] = []
    for e in ordered:
        s = score_epoch(e, baseline_hr, cfg)
        scored.append({**e, **s})
        flags.append(bool(s["is_sleep_like"]))

    # 1. Median-like 3-epoch smoothing
    smoothed = flags[:]
    for i in range(1, len(flags) - 1):
        if not ordered[i].get("on_body", True):
            smoothed[i] = False
            continue
        if flags[i - 1] and flags[i + 1]:
            smoothed[i] = True
        elif (not flags[i - 1]) and (not flags[i + 1]):
            smoothed[i] = False

    # 2. Extract raw contiguous sleep runs
    raw_runs: List[Tuple[int, int]] = []
    start_idx: Optional[int] = None
    for i, is_slp in enumerate(smoothed):
        if is_slp and start_idx is None:
            start_idx = i
        elif (not is_slp) and start_idx is not None:
            raw_runs.append((start_idx, i - 1))
            start_idx = None
    if start_idx is not None:
        raw_runs.append((start_idx, len(smoothed) - 1))

    # 3. Merge runs separated ONLY by brief <= 6 min non-vigorous gaps (A2 preserved!)
    max_gap_ms = int(cfg.max_gap_merge_minutes * 60 * 1000)
    merged_runs: List[Tuple[int, int]] = []
    for run_start, run_end in raw_runs:
        if not merged_runs:
            merged_runs.append((run_start, run_end))
            continue
        prev_start, prev_end = merged_runs[-1]
        gap_ms = int(ordered[run_start]["ts_start_ms"]) - int(ordered[prev_end]["ts_end_ms"])
        gap_slice = ordered[prev_end + 1 : run_start]
        gap_has_off_body = any(not ep.get("on_body", True) for ep in gap_slice)
        gap_has_vigorous_wake = any(
            float(ep.get("enmo_mg", 0.0)) >= 60.0 or float(ep.get("acc_std_mg", 0.0)) >= 150.0
            for ep in gap_slice
        )
        if gap_ms <= max_gap_ms and not gap_has_off_body and not gap_has_vigorous_wake:
            merged_runs[-1] = (prev_start, run_end)
        else:
            merged_runs.append((run_start, run_end))

    # 4. Filter valid bouts (min duration + sleep ratio >= 0.72)
    min_nap_ms = int(cfg.min_nap_minutes * 60 * 1000)
    main_sleep_ms = int(cfg.main_sleep_minutes * 60 * 1000)
    clear_wake_max_ms = int(cfg.clear_mind_wake_max_minutes * 60 * 1000)

    valid_runs: List[Tuple[int, int]] = []
    for run_start, run_end in merged_runs:
        ts_start = int(ordered[run_start]["ts_start_ms"])
        ts_end = int(ordered[run_end]["ts_end_ms"])
        if (ts_end - ts_start) < min_nap_ms:
            continue
        slice_epochs = scored[run_start : run_end + 1]
        sleep_ratio = sum(1 for x in slice_epochs if x["is_sleep_like"]) / max(1, len(slice_epochs))
        if sleep_ratio < 0.72:
            continue
        valid_runs.append((run_start, run_end))

    # 5. Group consecutive valid bouts separated by <= 45 min on-body gaps into nocturnal
    #    sleep clusters for physiological circadian/REM elapsed-time context AND explicitly
    #    record those inter-bout gaps as Clear-Mind Wake moments!
    clusters: List[List[Tuple[int, int]]] = []
    clear_mind_wakes: List[Dict[str, Any]] = []
    for run_start, run_end in valid_runs:
        if not clusters:
            clusters.append([(run_start, run_end)])
            continue
        prev_start, prev_end = clusters[-1][-1]
        gap_s_ms = int(ordered[prev_end]["ts_end_ms"])
        gap_e_ms = int(ordered[run_start]["ts_start_ms"])
        gap_ms = gap_e_ms - gap_s_ms
        gap_slice = ordered[prev_end + 1 : run_start]
        gap_has_off_body = any(not ep.get("on_body", True) for ep in gap_slice)
        if 0 < gap_ms <= clear_wake_max_ms and not gap_has_off_body:
            clusters[-1].append((run_start, run_end))
            g_hrs = [float(ep["hr_mean"]) for ep in gap_slice if ep.get("hr_mean") is not None]
            g_angs = [float(ep.get("angle_z_change_deg", 0.0)) for ep in gap_slice]
            clear_mind_wakes.append(
                {
                    "ts_start_ms": gap_s_ms,
                    "ts_end_ms": gap_e_ms,
                    "duration_min": round(gap_ms / 60000.0, 1),
                    "avg_hr": round(sum(g_hrs) / len(g_hrs), 1) if g_hrs else None,
                    "max_angle_deg": round(max(g_angs), 1) if g_angs else 0.0,
                    "label": "Clear-Mind Wake",
                }
            )
        else:
            clusters.append([(run_start, run_end)])

    # 6. Run 4-stage classification per cluster + compute time-weighted stage totals & coverage %
    bouts: List[Dict[str, Any]] = []
    bout_epoch_indices: set[int] = set()
    stage_min = {"rem": 0.0, "light": 0.0, "deep": 0.0, "awake": 0.0}
    total_recorded_ep = 0
    total_expected_ep = 0
    hrv_epoch_count = 0

    for cluster in clusters:
        c_start_ms = int(ordered[cluster[0][0]]["ts_start_ms"])
        c_end_ms = int(ordered[cluster[-1][1]]["ts_end_ms"])
        c_span_min = max(1.0, (c_end_ms - c_start_ms) / 60000.0)

        c_hrs: List[float] = []
        c_rmssds: List[float] = []
        c_sdnns: List[float] = []
        for rs, re in cluster:
            for idx in range(rs, re + 1):
                ep = scored[idx]
                if ep["is_sleep_like"]:
                    if ep.get("hr_mean") is not None:
                        c_hrs.append(float(ep["hr_mean"]))
                    if ep.get("hrv_rmssd_ms") is not None:
                        c_rmssds.append(float(ep["hrv_rmssd_ms"]))
                    if ep.get("hrv_sdnn_ms") is not None:
                        c_sdnns.append(float(ep["hrv_sdnn_ms"]))

        c_hr_med = float(median(c_hrs)) if c_hrs else None
        c_rmssd_med = float(median(c_rmssds)) if c_rmssds else None
        c_sdnn_med = float(median(c_sdnns)) if c_sdnns else None
        hrv_epoch_count += len(c_rmssds)

        for run_start, run_end in cluster:
            ts_start = int(ordered[run_start]["ts_start_ms"])
            ts_end = int(ordered[run_end]["ts_end_ms"])
            dur_ms = ts_end - ts_start
            slice_epochs = scored[run_start : run_end + 1]

            hrs = [float(x["hr_mean"]) for x in slice_epochs if x.get("hr_mean") is not None]
            rmssds = [float(x["hrv_rmssd_ms"]) for x in slice_epochs if x.get("hrv_rmssd_ms") is not None]
            enmos = [float(x.get("enmo_mg", 0.0)) for x in slice_epochs]
            sleep_ratio = sum(1 for x in slice_epochs if x["is_sleep_like"]) / max(1, len(slice_epochs))
            mean_score = sum(float(x["sleep_score"]) for x in slice_epochs) / max(1, len(slice_epochs))

            staged = _stage_bout_epochs_4stage(
                slice_epochs=slice_epochs,
                cluster_start_ms=c_start_ms,
                cluster_hr_med=c_hr_med,
                cluster_rmssd_med=c_rmssd_med,
                cluster_sdnn_med=c_sdnn_med,
                cluster_total_span_min=c_span_min,
            )
            weights_min = _epoch_time_weights_min(slice_epochs, ts_start, ts_end, cfg.epoch_seconds)

            for offset, idx in enumerate(range(run_start, run_end + 1)):
                bout_epoch_indices.add(idx)
                st_label = staged[offset]
                scored[idx]["stage"] = st_label
                stage_min[st_label] += weights_min[offset]

            rec_ep = len(slice_epochs)
            exp_ep = max(1, int(round(dur_ms / (cfg.epoch_seconds * 1000.0))))
            cov_pct = min(100, int(round((rec_ep / exp_ep) * 100.0)))
            total_recorded_ep += rec_ep
            total_expected_ep += exp_ep

            kind = "main_sleep" if dur_ms >= main_sleep_ms else "nap"
            bouts.append(
                {
                    "bout_key": f"{ts_start}_{ts_end}",
                    "ts_start_ms": ts_start,
                    "ts_end_ms": ts_end,
                    "duration_min": round(dur_ms / 60000.0, 1),
                    "kind": kind,
                    "status": "candidate" if kind == "nap" else "auto",
                    "avg_hr": round(sum(hrs) / len(hrs), 1) if hrs else None,
                    "min_hr": round(min(hrs), 1) if hrs else None,
                    "avg_hrv_rmssd_ms": round(sum(rmssds) / len(rmssds), 1) if rmssds else None,
                    "avg_enmo_mg": round(sum(enmos) / len(enmos), 2) if enmos else 0.0,
                    "efficiency_pct": round(sleep_ratio * 100.0),
                    "coverage_pct": cov_pct,
                    "recorded_epochs": rec_ep,
                    "expected_epochs": exp_ep,
                    "confidence": round(min(0.99, 0.5 * sleep_ratio + 0.5 * mean_score), 2),
                    "source": "auto",
                }
            )

    for idx, ep in enumerate(scored):
        if idx not in bout_epoch_indices:
            ep["stage"] = "off_body" if not ep.get("on_body", True) else "awake"

    epoch_min = cfg.epoch_seconds / 60.0
    overall_cov = min(100, int(round((total_recorded_ep / max(1, total_expected_ep)) * 100.0))) if total_expected_ep > 0 else 0
    hrv_available = hrv_epoch_count >= 5

    return {
        "awake_hr_baseline": baseline_hr,
        "bouts": bouts,
        "clear_mind_wakes": clear_mind_wakes,
        "stages": {
            "rem_min": round(stage_min["rem"], 1),
            "light_min": round(stage_min["light"], 1),
            "core_min": round(stage_min["light"], 1),  # backward-compatible alias
            "deep_min": round(stage_min["deep"], 1),
            "awake_in_bout_min": round(stage_min["awake"], 1),
            "coverage_pct": overall_cov,
            "recorded_min": round(total_recorded_ep * epoch_min, 1),
            "hrv_available": hrv_available,
            "staging_model": "walch_4stage_hrv" if hrv_available else "walch_4stage_hr_motion",
        },
        "scored_epochs": scored,
    }


def _clamp(val: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, val))


def compute_fatigue_readiness(
    scored_epochs: List[Dict[str, Any]],
    active_bouts: List[Dict[str, Any]],
    awake_hr_baseline: Optional[float],
    goal_min: float = 420.0,
    hrv_available: bool = False,
    biometrics: Optional[Dict[str, Any]] = None,
    rolling_awake_epochs: Optional[List[Dict[str, Any]]] = None,
) -> Dict[str, Any]:
    """
    Estimate physiological Readiness (0..100) and Fatigue level from continuous Pixel Watch 3
    sensor data (HR + 3-axis ENMO actigraphy + sleep architecture) plus Health Connect biometrics
    (overnight HRV RMSSD vs personal baseline, SpO2, Respiratory Rate, Skin Temp Δ):

      1. Sleep Sufficiency vs daily goal
      2. Sleep Continuity / fragmentation
      3. Quiet-Awake HR Drift above personal baseline
      4. Overnight HR Dip % / autonomic recovery
      5. Continuous Wake Stretch & Daytime Motion Load
      6. Health Connect HRV RMSSD vs 14d baseline (+ Skin Temp Δ / SpO2 flags) when synced
    """
    bio = biometrics or {}
    on_body = [e for e in scored_epochs if e.get("on_body", True)]
    has_hc_data = any(
        bio.get(k) is not None
        for k in ("hrv_rmssd_ms", "spo2_pct", "respiratory_rate", "skin_temp_delta_c", "resting_hr")
    )
    if not on_body and not active_bouts and not has_hc_data:
        return {
            "available": False,
            "readiness_score": None,
            "fatigue_score": None,
            "level": "no_data",
            "label": "No Data",
            "summary": "Wear your Pixel Watch 3 to measure sleep debt, quiet HR drift, and fatigue.",
            "hrv_available": hrv_available,
            "biometrics": bio,
            "drivers": [],
            "metrics": {},
        }

    # --- 1. Sleep Sufficiency (0..100) ---
    total_rest_min = sum(float(b.get("duration_min", 0.0)) for b in active_bouts)
    deficit_min = round(total_rest_min - goal_min, 1)
    goal_ratio = total_rest_min / max(60.0, goal_min)
    if goal_ratio >= 1.0:
        sleep_score = 100.0
    elif goal_ratio >= 0.85:
        sleep_score = 78.0 + (goal_ratio - 0.85) / 0.15 * 22.0
    elif goal_ratio >= 0.50:
        sleep_score = 25.0 + (goal_ratio - 0.50) / 0.35 * 53.0
    else:
        sleep_score = _clamp(goal_ratio / 0.50 * 25.0, 0.0, 25.0)

    # --- 2. Sleep Continuity / Fragmentation (0..100) ---
    longest_bout_min = max((float(b.get("duration_min", 0.0)) for b in active_bouts), default=0.0)
    bout_count = len(active_bouts)
    if total_rest_min <= 0:
        continuity_score = 20.0
    else:
        # Unbroken >= 270m (4.5h) scores near 100; fragmented <= 90m max block scores low
        block_pts = _clamp((longest_bout_min / 270.0) * 100.0, 15.0, 100.0)
        frag_penalty = max(0, bout_count - 3) * 7.0
        continuity_score = _clamp(block_pts - frag_penalty, 15.0, 100.0)

    # --- 3. Quiet-Awake HR Drift (0..100) ---
    awake_eps = [
        e for e in on_body
        if e.get("stage", "awake") == "awake" and e.get("hr_mean") is not None
    ]
    quiet_awake_hrs = sorted(
        float(e["hr_mean"]) for e in awake_eps if float(e.get("enmo_mg", 999.0)) <= 15.0
    )
    if len(quiet_awake_hrs) >= 8:
        quiet_baseline_hr: Optional[float] = round(
            quiet_awake_hrs[int(0.20 * (len(quiet_awake_hrs) - 1))], 1
        )
    else:
        quiet_baseline_hr = awake_hr_baseline

    recent_quiet_hr: Optional[float] = None
    hr_drift_bpm: Optional[float] = None
    hr_drift_score: Optional[float] = None
    drift_series: List[Dict[str, Any]] = []
    peak_hr_drift_bpm: Optional[float] = None
    peak_hr_drift_ts_ms: Optional[int] = None

    drift_source_eps = rolling_awake_epochs if rolling_awake_epochs else awake_eps
    if drift_source_eps and quiet_baseline_hr is not None:
        # Build 30-minute quiet-awake HR drift buckets across the moving 24h window
        # so the UI can slice moving 8H / 16H / 24H smoothly even across the 01:00 AM day cut.
        bucket_ms = 30 * 60 * 1000
        buckets: Dict[int, List[float]] = {}
        for e in drift_source_eps:
            if e.get("hr_mean") is None or not e.get("on_body", True):
                continue
            if float(e.get("enmo_mg", 999.0)) <= 22.0:
                ts = int(e["ts_start_ms"])
                b_key = (ts // bucket_ms) * bucket_ms
                buckets.setdefault(b_key, []).append(float(e["hr_mean"]))
        for b_ts in sorted(buckets.keys()):
            vals = buckets[b_ts]
            if len(vals) < 2:
                continue
            q_hr = round(sum(vals) / len(vals), 1)
            d_bpm = round(q_hr - quiet_baseline_hr, 1)
            drift_series.append(
                {
                    "ts_ms": b_ts + bucket_ms // 2,
                    "quiet_hr": q_hr,
                    "drift_bpm": d_bpm,
                    "samples": len(vals),
                }
            )
            if peak_hr_drift_bpm is None or d_bpm > peak_hr_drift_bpm:
                peak_hr_drift_bpm = d_bpm
                peak_hr_drift_ts_ms = b_ts + bucket_ms // 2

    if awake_eps:
        last_ts = int(on_body[-1]["ts_start_ms"])
        win_start = last_ts - int(2.5 * 3600 * 1000)
        recent_quiet = [
            float(e["hr_mean"])
            for e in awake_eps
            if int(e["ts_start_ms"]) >= win_start and float(e.get("enmo_mg", 999.0)) <= 15.0
        ]
        if len(recent_quiet) < 4:
            recent_quiet = [
                float(e["hr_mean"])
                for e in awake_eps
                if int(e["ts_start_ms"]) >= win_start and float(e.get("enmo_mg", 999.0)) <= 22.0
            ]
        if recent_quiet:
            recent_quiet_hr = round(sum(recent_quiet) / len(recent_quiet), 1)
            if quiet_baseline_hr is not None:
                hr_drift_bpm = round(recent_quiet_hr - quiet_baseline_hr, 1)
                if hr_drift_bpm <= 1.0:
                    hr_drift_score = 100.0
                else:
                    hr_drift_score = _clamp(100.0 - (hr_drift_bpm - 1.0) * 7.8, 12.0, 100.0)

    # --- 4. Overnight / Sleep HR Dip % (0..100) ---
    sleep_hr_weighted = [
        (float(b["avg_hr"]), float(b["duration_min"]))
        for b in active_bouts
        if b.get("avg_hr") is not None and float(b.get("duration_min", 0.0)) > 0
    ]
    avg_sleep_hr: Optional[float] = None
    if sleep_hr_weighted:
        w_sum = sum(w for _, w in sleep_hr_weighted)
        avg_sleep_hr = round(sum(h * w for h, w in sleep_hr_weighted) / max(1.0, w_sum), 1)

    hr_dip_pct: Optional[float] = None
    dip_score: Optional[float] = None
    if avg_sleep_hr is not None and awake_hr_baseline is not None and awake_hr_baseline > 0:
        hr_dip_pct = round(((awake_hr_baseline - avg_sleep_hr) / awake_hr_baseline) * 100.0, 1)
        dip_score = _clamp(15.0 + (hr_dip_pct / 15.0) * 85.0, 15.0, 100.0)

    # --- 5. Continuous Wake Stretch & Daytime Motion Load (0..100) ---
    hours_awake: Optional[float] = None
    if on_body and active_bouts:
        last_ep_ms = int(on_body[-1]["ts_start_ms"])
        last_bout_end_ms = max(int(b["ts_end_ms"]) for b in active_bouts)
        if last_ep_ms >= last_bout_end_ms:
            hours_awake = round((last_ep_ms - last_bout_end_ms) / 3_600_000.0, 1)
        else:
            hours_awake = 0.0

    awake_enmos = [float(e.get("enmo_mg", 0.0)) for e in awake_eps]
    mean_awake_enmo = round(sum(awake_enmos) / len(awake_enmos), 1) if awake_enmos else 0.0
    if hours_awake is None:
        pressure_score = 70.0
    elif hours_awake <= 4.0:
        pressure_score = 96.0
    elif hours_awake <= 10.0:
        pressure_score = 96.0 - (hours_awake - 4.0) * 5.0
    else:
        pressure_score = _clamp(66.0 - (hours_awake - 10.0) * 7.5, 15.0, 66.0)
    if mean_awake_enmo > 28.0:
        pressure_score = _clamp(pressure_score - min(15.0, (mean_awake_enmo - 28.0) * 0.6), 12.0, 100.0)

    # --- 6. Health Connect HRV RMSSD + Biometrics (when available) ---
    hrv_rmssd = bio.get("hrv_rmssd_ms")
    hrv_base = bio.get("hrv_baseline_ms")
    hrv_delta_pct: Optional[float] = None
    hrv_score: Optional[float] = None
    if hrv_rmssd is not None:
        hrv_f = float(hrv_rmssd)
        if hrv_base is not None and float(hrv_base) > 0:
            hrv_delta_pct = round(((hrv_f - float(hrv_base)) / float(hrv_base)) * 100.0, 1)
            # At baseline (0%): 82 pts; +15%: 100 pts; -15%: 52 pts; -30%: 22 pts
            hrv_score = _clamp(82.0 + hrv_delta_pct * 2.0, 15.0, 100.0)
        else:
            # First day without multi-day baseline: gentle population heuristic (20ms -> 40, 45ms -> 82, 65ms -> 96)
            hrv_score = _clamp(20.0 + hrv_f * 1.3, 20.0, 96.0)

    skin_temp_delta = bio.get("skin_temp_delta_c")
    spo2_pct = bio.get("spo2_pct")
    resp_rate = bio.get("respiratory_rate")

    # --- Weighted Combine ---
    components: List[Tuple[float, float]] = [
        (0.30 if hrv_score is not None else 0.35, sleep_score),
        (0.15 if hrv_score is not None else 0.20, continuity_score),
        (0.10, pressure_score),
    ]
    if hr_drift_score is not None:
        components.append((0.20 if hrv_score is not None else 0.25, hr_drift_score))
    if dip_score is not None:
        components.append((0.05 if hrv_score is not None else 0.10, dip_score))
    if hrv_score is not None:
        components.append((0.20, hrv_score))

    total_w = sum(w for w, _ in components)
    readiness_f = sum(w * s for w, s in components) / max(0.01, total_w)

    # Extra physiological stress penalties for elevated skin temp or low SpO2
    if skin_temp_delta is not None and float(skin_temp_delta) >= 0.5:
        readiness_f -= min(14.0, (float(skin_temp_delta) - 0.3) * 12.0)
    if spo2_pct is not None and float(spo2_pct) < 94.0:
        readiness_f -= min(12.0, (94.0 - float(spo2_pct)) * 4.0)

    readiness = int(_clamp(round(readiness_f), 5, 100))
    fatigue = 100 - readiness

    if readiness >= 80:
        level, label = "fresh", "Fresh & Recovered"
    elif readiness >= 65:
        level, label = "good", "Steady"
    elif readiness >= 48:
        level, label = "mild_fatigue", "Mild Fatigue"
    else:
        level, label = "high_fatigue", "Tired · Recovery Needed"

    # --- Human-readable top drivers ---
    drivers: List[str] = []
    if hrv_delta_pct is not None and hrv_delta_pct <= -12.0:
        drivers.append(f"HRV dropped {hrv_delta_pct:.0f}% below baseline ({hrv_rmssd:.0f} ms)")
    if deficit_min <= -30:
        drivers.append(f"{int(round(abs(deficit_min)))}m below {int(round(goal_min // 60))}h sleep goal")
    if total_rest_min > 0 and longest_bout_min < 180:
        h, m = divmod(int(round(longest_bout_min)), 60)
        drivers.append(f"fragmented sleep (longest block {h}h {m:02d}m)")
    if hr_drift_bpm is not None and hr_drift_bpm >= 4.0:
        drivers.append(f"quiet HR elevated +{hr_drift_bpm:.1f} bpm above baseline")
    if skin_temp_delta is not None and float(skin_temp_delta) >= 0.5:
        drivers.append(f"skin temp elevated +{float(skin_temp_delta):.1f}°C")
    if spo2_pct is not None and float(spo2_pct) < 94.0:
        drivers.append(f"low SpO2 ({float(spo2_pct):.1f}%)")
    if hr_dip_pct is not None and hr_dip_pct < 8.0:
        drivers.append(f"shallow sleep HR dip ({hr_dip_pct:.1f}%)")
    if hours_awake is not None and hours_awake >= 7.0:
        drivers.append(f"awake {hours_awake:.1f}h since last rest")

    if drivers:
        summary = " · ".join(d[0].upper() + d[1:] if i == 0 else d for i, d in enumerate(drivers[:3])) + "."
    elif readiness >= 80:
        summary = "Sleep goal met with steady resting HR and strong autonomic recovery."
    else:
        summary = "Moderate physiological load; keep an eye on tonight's bedtime."

    return {
        "available": True,
        "readiness_score": readiness,
        "fatigue_score": fatigue,
        "level": level,
        "label": label,
        "summary": summary,
        "hrv_available": hrv_available or (hrv_rmssd is not None),
        "biometrics": {
            "hrv_rmssd_ms": round(float(hrv_rmssd), 1) if hrv_rmssd is not None else None,
            "hrv_baseline_ms": round(float(hrv_base), 1) if hrv_base is not None else None,
            "hrv_delta_pct": hrv_delta_pct,
            "hrv_samples": int(bio.get("hrv_samples", 0)),
            "hrv_series_day": bio.get("hrv_series_day", []),
            "hrv_series_14d": bio.get("hrv_series_14d", []),
            "spo2_pct": round(float(spo2_pct), 1) if spo2_pct is not None else None,
            "respiratory_rate": round(float(resp_rate), 1) if resp_rate is not None else None,
            "skin_temp_delta_c": round(float(skin_temp_delta), 2) if skin_temp_delta is not None else None,
            "resting_hr": round(float(bio["resting_hr"]), 1) if bio.get("resting_hr") is not None else None,
            "hc_connected": bool(bio.get("hc_connected", False)),
            "hc_last_sync_ms": int(bio.get("hc_last_sync_ms", 0)),
            "hc_device_model": str(bio.get("hc_device_model", "")),
        },
        "drivers": drivers,
        "drift_series": drift_series,
        "metrics": {
            "sleep_score": round(sleep_score),
            "total_rest_min": round(total_rest_min, 1),
            "goal_min": round(goal_min, 1),
            "deficit_min": deficit_min,
            "continuity_score": round(continuity_score),
            "longest_bout_min": round(longest_bout_min, 1),
            "bout_count": bout_count,
            "hr_drift_score": round(hr_drift_score) if hr_drift_score is not None else None,
            "recent_quiet_hr": recent_quiet_hr,
            "quiet_baseline_hr": quiet_baseline_hr,
            "hr_drift_bpm": hr_drift_bpm,
            "peak_hr_drift_bpm": peak_hr_drift_bpm,
            "peak_hr_drift_ts_ms": peak_hr_drift_ts_ms,
            "dip_score": round(dip_score) if dip_score is not None else None,
            "hr_dip_pct": hr_dip_pct,
            "avg_sleep_hr": avg_sleep_hr,
            "pressure_score": round(pressure_score),
            "hours_awake": hours_awake,
            "mean_awake_enmo_mg": mean_awake_enmo,
            "hrv_score": round(hrv_score) if hrv_score is not None else None,
        },
    }
