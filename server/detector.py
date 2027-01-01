"""
24/7 Window-Agnostic Sleep & Nap Detection Engine.

Inspired by GGIR / van Hees wrist-angle stillness + ENMO actigraphy combined with
personalized optical Heart Rate drop and strict off-body masking.

Unlike Samsung Health's preset nocturnal window (e.g. 22:00-09:00), this detector
treats all 24 hours identically so naps at 13:30, 18:45, or split sleep blocks are
all detected and summed into True Total Rest.
"""

from __future__ import annotations

from dataclasses import dataclass
from statistics import median
from typing import Any, Dict, List, Optional


@dataclass
class DetectorConfig:
    min_nap_minutes: float = 15.0
    main_sleep_minutes: float = 180.0
    max_gap_merge_minutes: float = 6.0
    enmo_threshold_mg: float = 18.0
    acc_std_threshold_mg: float = 15.0
    angle_change_threshold_deg: float = 5.0
    # HR must be <= (awake_baseline_hr - hr_drop_bpm) when HR is available
    hr_drop_bpm: float = 4.0
    # Epochs required for a rolling window check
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
        # Awake light-to-moderate movement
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
    """
    Compute a 0..1 sleep probability score and boolean `is_sleep_like` for a single 30s epoch.
    """
    on_body = bool(e.get("on_body", True))
    hr = e.get("hr_mean")
    enmo = float(e.get("enmo_mg", 0.0))
    acc_std = float(e.get("acc_std_mg", 0.0))
    angle_delta = float(e.get("angle_z_change_deg", 0.0))

    # Strict off-wrist rejection: watch on desk NEVER counts as sleep/nap
    if not on_body:
        return {"sleep_score": 0.0, "is_sleep_like": False, "reason": "off_body"}

    # Motion stillness score (0..1)
    still_enmo = enmo <= cfg.enmo_threshold_mg
    still_std = acc_std <= cfg.acc_std_threshold_mg
    still_angle = angle_delta <= cfg.angle_change_threshold_deg

    motion_score = (
        (0.45 if still_enmo else max(0.0, 0.45 * (1.0 - (enmo - cfg.enmo_threshold_mg) / 40.0)))
        + (0.25 if still_std else 0.0)
        + (0.30 if still_angle else max(0.0, 0.30 * (1.0 - (angle_delta - cfg.angle_change_threshold_deg) / 15.0)))
    )

    # Heart rate quiescence check (distinguishes motionless TV watching from real naps!)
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
        # Require low motion, NO large wrist rotation (looking at watch / typing), AND HR dip
        is_sleep_like = (
            (motion_score >= 0.72)
            and (angle_delta <= 12.0)
            and (hr_score >= 0.55)
            and (combined >= 0.72)
        )
    else:
        # Fallback if HR sensor missed an epoch: rely strictly on deep actigraphic stillness
        combined = motion_score
        is_sleep_like = (motion_score >= 0.85) and (angle_delta <= 8.0)

    return {
        "sleep_score": round(combined, 3),
        "is_sleep_like": is_sleep_like,
        "reason": "sleep_like" if is_sleep_like else "awake",
    }


def detect_sleep_bouts(
    epochs: List[Dict[str, Any]],
    cfg: Optional[DetectorConfig] = None,
) -> Dict[str, Any]:
    """
    Detect all sleep & nap bouts across the provided chronologically sorted epochs,
    regardless of time of day.
    """
    cfg = cfg or DetectorConfig()
    if not epochs:
        return {
            "awake_hr_baseline": None,
            "bouts": [],
            "stages": {"deep_min": 0.0, "core_min": 0.0, "light_min": 0.0, "awake_in_bout_min": 0.0},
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

    # 1. Median-like 3-epoch smoothing (fills isolated 1-epoch motion twitch during sleep,
    #    drops isolated 1-epoch false stillness during wake)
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
    raw_runs: List[tuple[int, int]] = []
    start_idx: Optional[int] = None
    for i, is_slp in enumerate(smoothed):
        if is_slp and start_idx is None:
            start_idx = i
        elif (not is_slp) and start_idx is not None:
            raw_runs.append((start_idx, i - 1))
            start_idx = None
    if start_idx is not None:
        raw_runs.append((start_idx, len(smoothed) - 1))

    # 3. Merge runs separated by brief awakenings (<= max_gap_merge_minutes)
    #    ONLY if the watch stayed on-body AND the gap did not contain vigorous
    #    awake activity (e.g. standing up / walking around, ENMO >= 60 mg or std >= 150 mg).
    max_gap_ms = int(cfg.max_gap_merge_minutes * 60 * 1000)
    merged_runs: List[tuple[int, int]] = []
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

    # 4. Filter by minimum nap duration and summarize each bout
    min_nap_ms = int(cfg.min_nap_minutes * 60 * 1000)
    main_sleep_ms = int(cfg.main_sleep_minutes * 60 * 1000)

    bouts: List[Dict[str, Any]] = []
    bout_epoch_indices: set[int] = set()
    deep_epochs = 0
    core_epochs = 0
    light_epochs = 0
    awake_in_bout_epochs = 0

    for run_start, run_end in merged_runs:
        ts_start = int(ordered[run_start]["ts_start_ms"])
        ts_end = int(ordered[run_end]["ts_end_ms"])
        dur_ms = ts_end - ts_start
        if dur_ms < min_nap_ms:
            continue

        slice_epochs = scored[run_start : run_end + 1]
        hrs = [float(x["hr_mean"]) for x in slice_epochs if x.get("hr_mean") is not None]
        enmos = [float(x.get("enmo_mg", 0.0)) for x in slice_epochs]
        sleep_ratio = sum(1 for x in slice_epochs if x["is_sleep_like"]) / max(1, len(slice_epochs))
        mean_score = sum(float(x["sleep_score"]) for x in slice_epochs) / max(1, len(slice_epochs))

        # Reject fragmented desk-sitting / restless periods masquerading as naps
        if sleep_ratio < 0.72:
            continue

        bout_hr_med = float(median(hrs)) if hrs else None
        for idx in range(run_start, run_end + 1):
            bout_epoch_indices.add(idx)
            ep = scored[idx]
            if not ep["is_sleep_like"]:
                ep["stage"] = "awake"
                awake_in_bout_epochs += 1
            else:
                enmo_v = float(ep.get("enmo_mg", 0.0))
                ang_v = float(ep.get("angle_z_change_deg", 0.0))
                hr_v = ep.get("hr_mean")
                hr_low = (hr_v is not None and bout_hr_med is not None and float(hr_v) <= bout_hr_med - 1.2)
                if enmo_v <= 6.2 and ang_v <= 1.3 and (hr_low or bout_hr_med is None):
                    ep["stage"] = "deep"
                    deep_epochs += 1
                elif enmo_v <= 9.2 and ang_v <= 2.2:
                    ep["stage"] = "core"
                    core_epochs += 1
                else:
                    ep["stage"] = "light"
                    light_epochs += 1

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
                "avg_enmo_mg": round(sum(enmos) / len(enmos), 2) if enmos else 0.0,
                "efficiency_pct": round(sleep_ratio * 100.0),
                "confidence": round(min(0.99, 0.5 * sleep_ratio + 0.5 * mean_score), 2),
                "source": "auto",
            }
        )

    for idx, ep in enumerate(scored):
        if idx not in bout_epoch_indices:
            ep["stage"] = "off_body" if not ep.get("on_body", True) else "awake"

    epoch_min = cfg.epoch_seconds / 60.0
    return {
        "awake_hr_baseline": baseline_hr,
        "bouts": bouts,
        "stages": {
            "deep_min": round(deep_epochs * epoch_min, 1),
            "core_min": round(core_epochs * epoch_min, 1),
            "light_min": round(light_epochs * epoch_min, 1),
            "awake_in_bout_min": round(awake_in_bout_epochs * epoch_min, 1),
        },
        "scored_epochs": scored,
    }
