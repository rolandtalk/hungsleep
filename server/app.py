"""FastAPI backend for 24/7 Sleep & Nap Tracker (Pixel Watch 3 Wear OS Logger)."""

from __future__ import annotations

import csv
import io
import math
import random
import time
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Dict, List, Optional

from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.responses import FileResponse, HTMLResponse, PlainTextResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

import db
from detector import DetectorConfig, compute_fatigue_readiness, detect_sleep_bouts, score_epoch

app = FastAPI(title="24/7 Sleep & Nap Tracker", version="1.0.0")
STATIC_DIR = Path(__file__).parent / "static"


@app.on_event("startup")
def on_startup() -> None:
    db.init_db()


class EpochItem(BaseModel):
    ts_start_ms: int
    ts_end_ms: int
    enmo_mg: float
    acc_std_mg: float
    angle_z_deg: float
    angle_z_change_deg: float
    hr_mean: Optional[float] = None
    hr_min: Optional[float] = None
    hr_max: Optional[float] = None
    hr_samples: int = 0
    on_body: bool = True
    acc_samples: int = 0
    hrv_rmssd_ms: Optional[float] = None
    hrv_sdnn_ms: Optional[float] = None
    ibi_samples: int = 0


class EpochBatchPayload(BaseModel):
    device_id: str
    model: str = "Pixel Watch 3"
    epochs: List[EpochItem]


class BoutReviewPayload(BaseModel):
    bout_key: str
    ts_start_ms: int
    ts_end_ms: int
    kind: str  # 'main_sleep' | 'nap'
    status: str  # 'confirmed' | 'rejected' | 'manual'
    note: str = ""


class SettingsPayload(BaseModel):
    sleep_goal_min: Optional[float] = None
    night_hour: Optional[int] = None
    min_nap_minutes: Optional[float] = None
    enmo_threshold_mg: Optional[float] = None
    hr_drop_bpm: Optional[float] = None


class JournalPayload(BaseModel):
    date: str
    tags: List[str] = []
    note: str = ""
    dream: str = ""
    dream_mood: str = ""


class LightsOffPayload(BaseModel):
    ts_ms: Optional[int] = None


class HealthConnectRecordItem(BaseModel):
    ts_ms: int
    metric: str  # 'hrv_rmssd_ms' | 'spo2_pct' | 'respiratory_rate' | 'skin_temp_delta_c' | 'resting_hr'
    value: float
    source: str = ""


class HealthConnectSyncPayload(BaseModel):
    device_model: str = "Android Phone"
    records: List[HealthConnectRecordItem] = []


def current_sleep_date(night_hour: int = 1, now_dt: Optional[datetime] = None) -> str:
    """
    Return the active sleep-day string for `now_dt` given `night_hour`:
      - If 1 <= night_hour < 12 (e.g. 01:00 AM day cut): hours before `night_hour`
        still belong to yesterday's sleep day.
      - Otherwise (00:00 or evening night_hour): calendar date of `now_dt`.
    """
    dt = now_dt if now_dt is not None else datetime.now()
    if 1 <= night_hour < 12 and dt.hour < night_hour:
        dt = dt - timedelta(days=1)
    return dt.strftime("%Y-%m-%d")


def day_bounds_ms(date_str: str, night_hour: int = 1) -> tuple[int, int]:
    """
    Day attribution boundary:
      - If night_hour == 0: 00:00 -> 24:00 of date_str.
      - If 1 <= night_hour < 12 (e.g. 1 = 01:00 AM): 01:00 of date_str -> 01:00 next day,
        so late-night awake/sleep between 00:00 and 01:00 stays with the previous day.
      - If 12 <= night_hour <= 23 (e.g. 21 = 9:00 PM): 21:00 previous day -> 21:00 date_str.
    """
    dt = datetime.strptime(date_str, "%Y-%m-%d")
    if 12 <= night_hour <= 23:
        start_dt = dt - timedelta(days=1) + timedelta(hours=night_hour)
    elif 1 <= night_hour < 12:
        start_dt = dt + timedelta(hours=night_hour)
    else:
        start_dt = dt
    start_ms = int(start_dt.timestamp() * 1000)
    end_ms = int((start_dt + timedelta(days=1)).timestamp() * 1000)
    return start_ms, end_ms


def _overlap_ratio(a_start: int, a_end: int, b_start: int, b_end: int) -> float:
    inter = max(0, min(a_end, b_end) - max(a_start, b_start))
    if inter <= 0:
        return 0.0
    shorter = max(1, min(a_end - a_start, b_end - b_start))
    return inter / shorter


def merge_bouts_with_overrides(
    auto_bouts: List[Dict[str, Any]],
    overrides: Dict[str, Dict[str, Any]],
    scored_epochs: Optional[List[Dict[str, Any]]] = None,
) -> List[Dict[str, Any]]:
    """
    Reconcile auto-detected bouts with saved user overrides (confirmed/rejected/manual).
    Matches both exact bout_key AND overlapping intervals (>= 25% overlap) so that
    when baseline HR shifts as new daytime epochs arrive, an already-confirmed/rejected
    bout supersedes the shifted auto-bout instead of creating duplicate overlapping cards.
    """
    merged: List[Dict[str, Any]] = []
    used_override_keys: set[str] = set()
    override_list = list(overrides.values())

    def stats_for_range(ts_s: int, ts_e: int, fallback_b: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        if scored_epochs:
            sl = [e for e in scored_epochs if ts_s <= int(e["ts_start_ms"]) < ts_e]
            if sl:
                hrs = [float(x["hr_mean"]) for x in sl if x.get("hr_mean") is not None]
                enmos = [float(x.get("enmo_mg", 0.0)) for x in sl]
                slp_ratio = sum(1 for x in sl if x.get("is_sleep_like")) / len(sl)
                rmssds = [float(x["hrv_rmssd_ms"]) for x in sl if x.get("hrv_rmssd_ms") is not None]
                exp_ep = max(1, int(round((ts_e - ts_s) / 30000.0)))
                cov_pct = min(100, int(round((len(sl) / exp_ep) * 100.0)))
                return {
                    "avg_hr": round(sum(hrs) / len(hrs), 1) if hrs else None,
                    "min_hr": round(min(hrs), 1) if hrs else None,
                    "avg_hrv_rmssd_ms": round(sum(rmssds) / len(rmssds), 1) if rmssds else None,
                    "avg_enmo_mg": round(sum(enmos) / len(enmos), 2),
                    "efficiency_pct": round(slp_ratio * 100.0),
                    "coverage_pct": cov_pct,
                    "recorded_epochs": len(sl),
                    "expected_epochs": exp_ep,
                }
        if fallback_b:
            return {
                "avg_hr": fallback_b.get("avg_hr"),
                "min_hr": fallback_b.get("min_hr"),
                "avg_enmo_mg": fallback_b.get("avg_enmo_mg", 0.0),
                "efficiency_pct": fallback_b.get("efficiency_pct"),
            }
        return {"avg_hr": None, "min_hr": None, "avg_enmo_mg": 0.0, "efficiency_pct": None}

    for b in auto_bouts:
        key = b["bout_key"]
        matched_ov = overrides.get(key)
        if matched_ov is None:
            # Find strongest overlapping saved override
            best_ratio = 0.0
            for ov in override_list:
                r = _overlap_ratio(
                    int(b["ts_start_ms"]),
                    int(b["ts_end_ms"]),
                    int(ov["ts_start_ms"]),
                    int(ov["ts_end_ms"]),
                )
                if r >= 0.25 and r > best_ratio:
                    best_ratio = r
                    matched_ov = ov

        if matched_ov is not None:
            ov_key = matched_ov["bout_key"]
            if ov_key in used_override_keys:
                continue  # Already emitted via another overlapping auto bout
            used_override_keys.add(ov_key)
            ov_s = int(matched_ov["ts_start_ms"])
            ov_e = int(matched_ov["ts_end_ms"])
            dur_min = round((ov_e - ov_s) / 60000.0, 1)
            st = stats_for_range(ov_s, ov_e, b)
            merged.append(
                {
                    **b,
                    "bout_key": ov_key,
                    "ts_start_ms": ov_s,
                    "ts_end_ms": ov_e,
                    "duration_min": dur_min,
                    "kind": matched_ov["kind"],
                    "status": matched_ov["status"],
                    "note": matched_ov.get("note", ""),
                    **st,
                }
            )
        else:
            merged.append(b)

    # Add user manual/confirmed overrides that didn't match any auto bout
    for key, ov in overrides.items():
        if key in used_override_keys or ov["status"] == "rejected":
            continue
        ov_s = int(ov["ts_start_ms"])
        ov_e = int(ov["ts_end_ms"])
        dur_min = round((ov_e - ov_s) / 60000.0, 1)
        st = stats_for_range(ov_s, ov_e)
        merged.append(
            {
                "bout_key": key,
                "ts_start_ms": ov_s,
                "ts_end_ms": ov_e,
                "duration_min": dur_min,
                "kind": ov["kind"],
                "status": ov["status"],
                "confidence": 1.0,
                "source": "manual",
                "note": ov.get("note", ""),
                **st,
            }
        )

    merged.sort(key=lambda x: x["ts_start_ms"])
    return merged


@app.get("/api/health")
def health() -> Dict[str, Any]:
    return {
        "ok": True,
        "server_time_ms": int(time.time() * 1000),
        "devices": db.get_devices(),
    }


@app.get("/api/watch-summary")
def watch_summary(
    date: Optional[str] = Query(default=None),
) -> Dict[str, Any]:
    """Compact payload for the Pixel Watch 3 'HungSleep' Tile (Page 1 hero + Page 2 rest sessions)."""
    saved = db.get_settings()
    nh = int(saved["night_hour"])
    eff_date = date or current_sleep_date(nh)
    start_ms, end_ms = day_bounds_ms(eff_date, nh)
    # If the watch passed a calendar date after midnight but before the post-midnight day cut (e.g. 00:10 with 01:00 cut),
    # automatically use the active sleep day so the watch tile doesn't jump to an empty future window.
    if start_ms > int(time.time() * 1000):
        eff_date = current_sleep_date(nh)
        start_ms, end_ms = day_bounds_ms(eff_date, nh)
    date = eff_date
    epochs = db.get_epochs_range(start_ms, end_ms)
    hc_bio = _enrich_and_summarize_hc_biometrics(epochs, start_ms, end_ms)
    cfg = DetectorConfig(
        min_nap_minutes=saved["min_nap_minutes"],
        enmo_threshold_mg=saved["enmo_threshold_mg"],
        hr_drop_bpm=saved["hr_drop_bpm"],
    )
    res = detect_sleep_bouts(epochs, cfg)
    bouts = merge_bouts_with_overrides(res["bouts"], db.get_overrides_range(start_ms, end_ms), res["scored_epochs"])
    active = [b for b in bouts if b["status"] != "rejected"]
    main_m = round(sum(b["duration_min"] for b in active if b["kind"] == "main_sleep"), 1)
    naps = [b for b in active if b["kind"] == "nap"]
    nap_m = round(sum(b["duration_min"] for b in naps), 1)
    hrs_min = [b["min_hr"] for b in active if b.get("min_hr") is not None]
    readiness = compute_fatigue_readiness(
        scored_epochs=res["scored_epochs"],
        active_bouts=active,
        awake_hr_baseline=res["awake_hr_baseline"],
        goal_min=float(saved.get("sleep_goal_min", 420.0)),
        hrv_available=bool(res.get("stages", {}).get("hrv_available", False)),
        biometrics=hc_bio,
    )
    compact_bouts = [
        {
            "start": datetime.fromtimestamp(b["ts_start_ms"] / 1000.0).strftime("%H:%M"),
            "end": datetime.fromtimestamp(b["ts_end_ms"] / 1000.0).strftime("%H:%M"),
            "dur_min": round(float(b["duration_min"]), 1),
            "kind": b["kind"],
            "avg_hr": round(float(b["avg_hr"]), 1) if b.get("avg_hr") is not None else None,
        }
        for b in active
    ]
    return {
        "ok": True,
        "date": date,
        "total_rest_min": round(main_m + nap_m, 1),
        "main_sleep_min": main_m,
        "nap_min": nap_m,
        "nap_count": len(naps),
        "min_sleep_hr": min(hrs_min) if hrs_min else None,
        "awake_hr_baseline": res["awake_hr_baseline"],
        "readiness_score": readiness.get("readiness_score"),
        "readiness_label": readiness.get("label", "--"),
        "readiness_level": readiness.get("level", "no_data"),
        "hrv_rmssd_ms": readiness.get("biometrics", {}).get("hrv_rmssd_ms"),
        "bouts": compact_bouts,
    }


@app.post("/api/ingest/epochs")
def ingest_epochs(payload: EpochBatchPayload) -> Dict[str, Any]:
    count = db.upsert_epochs(
        device_id=payload.device_id,
        model=payload.model,
        epochs=[e.model_dump() for e in payload.epochs],
        is_demo=0,
    )
    return {"ok": True, "ingested": count}


@app.post("/api/ingest/raw")
async def ingest_raw(
    request: Request,
    device_id: str = Query("Pixel_Watch_3"),
    filename: str = Query("raw.jsonl.gz"),
) -> Dict[str, Any]:
    safe_name = Path(filename).name
    if not safe_name.endswith(".gz"):
        safe_name += ".gz"
    db.RAW_DIR.mkdir(parents=True, exist_ok=True)
    dest = db.RAW_DIR / f"{int(time.time() * 1000)}_{safe_name}"
    body = await request.body()
    dest.write_bytes(body)
    session_id = db.record_raw_upload(device_id, safe_name, str(dest), len(body))
    return {"ok": True, "session_id": session_id, "bytes": len(body), "filename": safe_name}


@app.get("/api/settings")
def get_settings_api() -> Dict[str, Any]:
    return {"settings": db.get_settings()}


@app.post("/api/settings")
def update_settings_api(payload: SettingsPayload) -> Dict[str, Any]:
    updates = {k: float(v) for k, v in payload.model_dump().items() if v is not None}
    return {"ok": True, "settings": db.update_settings(updates)}


@app.post("/api/journal")
def save_journal_api(payload: JournalPayload) -> Dict[str, Any]:
    return {
        "ok": True,
        "journal": db.save_journal(
            payload.date, payload.tags, payload.note, payload.dream, payload.dream_mood
        ),
        "recent_dreams": db.list_recent_dreams(15),
    }


@app.get("/api/dreams")
def list_dreams_api(limit: int = Query(20, ge=1, le=100)) -> Dict[str, Any]:
    return {"dreams": db.list_recent_dreams(limit)}


@app.post("/api/lights-off")
def record_lights_off_api(payload: LightsOffPayload) -> Dict[str, Any]:
    ts = payload.ts_ms if payload.ts_ms is not None else int(time.time() * 1000)
    event_id = db.record_lights_off(ts)
    return {"ok": True, "id": event_id, "ts_ms": ts}


VALID_HC_METRICS = {
    "hrv_rmssd_ms",
    "spo2_pct",
    "respiratory_rate",
    "skin_temp_delta_c",
    "resting_hr",
}


@app.post("/api/health-connect/sync")
def sync_health_connect(payload: HealthConnectSyncPayload) -> Dict[str, Any]:
    cleaned = [
        r.model_dump()
        for r in payload.records
        if r.metric in VALID_HC_METRICS and math.isfinite(r.value)
    ]
    res = db.upsert_hc_biometrics(cleaned, device_model=payload.device_model)
    return {"ok": True, **res}


@app.get("/api/health-connect/status")
def health_connect_status() -> Dict[str, Any]:
    return db.get_hc_sync_status()


def _enrich_and_summarize_hc_biometrics(
    epochs: List[Dict[str, Any]],
    start_ms: int,
    end_ms: int,
) -> Dict[str, Any]:
    """
    Pull Health Connect biometrics for [start_ms, end_ms] + 14-day HRV baseline,
    and attach matching HRV RMSSD points onto epochs (±5 min) so the 4-stage HRV stager activates.
    """
    day_rows = db.get_hc_biometrics_range(start_ms, end_ms)
    base_rows = db.get_hc_biometrics_range(start_ms - 14 * 86_400_000, start_ms)
    hc_status = db.get_hc_sync_status()

    hrv_pts = [(int(r["ts_ms"]), float(r["value"])) for r in day_rows if r["metric"] == "hrv_rmssd_ms"]
    if hrv_pts and epochs:
        # Two-pointer match within ±5 minutes (300_000 ms)
        j = 0
        for ep in epochs:
            if ep.get("hrv_rmssd_ms") is not None:
                continue
            ep_ts = int(ep["ts_start_ms"])
            while j + 1 < len(hrv_pts) and abs(hrv_pts[j + 1][0] - ep_ts) <= abs(hrv_pts[j][0] - ep_ts):
                j += 1
            if abs(hrv_pts[j][0] - ep_ts) <= 300_000:
                ep["hrv_rmssd_ms"] = hrv_pts[j][1]

    def _mean(metric: str) -> Optional[float]:
        vals = [float(r["value"]) for r in day_rows if r["metric"] == metric]
        return round(sum(vals) / len(vals), 2) if vals else None

    base_hrvs = [float(r["value"]) for r in base_rows if r["metric"] == "hrv_rmssd_ms"]
    hrv_baseline: Optional[float] = None
    if len(base_hrvs) >= 3:
        s_vals = sorted(base_hrvs)
        hrv_baseline = round(s_vals[len(s_vals) // 2], 1)

    hrv_series_day = [
        {
            "ts_ms": int(r["ts_ms"]),
            "time": datetime.fromtimestamp(int(r["ts_ms"]) / 1000.0).strftime("%H:%M"),
            "rmssd_ms": round(float(r["value"]), 1),
            "source": str(r.get("source") or ""),
        }
        for r in day_rows
        if r["metric"] == "hrv_rmssd_ms"
    ]

    # Build 14-day daily HRV trend ending at end_ms
    trend_rows = db.get_hc_biometrics_range(end_ms - 14 * 86_400_000, end_ms)
    by_day: Dict[str, List[float]] = {}
    for r in trend_rows:
        if r["metric"] != "hrv_rmssd_ms":
            continue
        d_key = datetime.fromtimestamp(int(r["ts_ms"]) / 1000.0).strftime("%Y-%m-%d")
        by_day.setdefault(d_key, []).append(float(r["value"]))
    hrv_series_14d = [
        {
            "date": d_key,
            "rmssd_ms": round(sum(vals) / len(vals), 1),
            "samples": len(vals),
        }
        for d_key, vals in sorted(by_day.items())
    ]

    return {
        "hrv_rmssd_ms": _mean("hrv_rmssd_ms"),
        "hrv_baseline_ms": hrv_baseline,
        "hrv_samples": len(hrv_pts),
        "hrv_series_day": hrv_series_day,
        "hrv_series_14d": hrv_series_14d,
        "spo2_pct": _mean("spo2_pct"),
        "respiratory_rate": _mean("respiratory_rate"),
        "skin_temp_delta_c": _mean("skin_temp_delta_c"),
        "resting_hr": _mean("resting_hr"),
        "hc_connected": bool(hc_status.get("connected", False)),
        "hc_last_sync_ms": int(hc_status.get("last_sync_ms", 0)),
        "hc_device_model": str(hc_status.get("device_model", "")),
    }


def compute_onset_latency_min(lights_off_list: List[int], bouts: List[Dict[str, Any]]) -> Optional[float]:
    """Match the most recent Lights Off timestamp preceding a sleep/nap bout within 2 hours."""
    active = [b for b in bouts if b["status"] != "rejected"]
    for lo_ts in reversed(lights_off_list):
        for b in active:
            diff_min = (b["ts_start_ms"] - lo_ts) / 60000.0
            if 0.0 <= diff_min <= 120.0:
                return round(diff_min, 1)
    return None


@app.get("/api/day")
def get_day(
    date: Optional[str] = Query(default=None),
    min_nap_minutes: Optional[float] = Query(None, ge=5.0, le=120.0),
    enmo_threshold_mg: Optional[float] = Query(None, ge=5.0, le=60.0),
    hr_drop_bpm: Optional[float] = Query(None, ge=0.0, le=20.0),
    night_hour: Optional[int] = Query(None, ge=0, le=23),
) -> Dict[str, Any]:
    saved = db.get_settings()
    nh = int(saved["night_hour"]) if night_hour is None else night_hour
    if not date:
        date = current_sleep_date(nh)
    eff_min_nap = saved["min_nap_minutes"] if min_nap_minutes is None else min_nap_minutes
    eff_enmo = saved["enmo_threshold_mg"] if enmo_threshold_mg is None else enmo_threshold_mg
    eff_hr_drop = saved["hr_drop_bpm"] if hr_drop_bpm is None else hr_drop_bpm

    start_ms, end_ms = day_bounds_ms(date, nh)
    epochs = db.get_epochs_range(start_ms, end_ms)
    hc_bio = _enrich_and_summarize_hc_biometrics(epochs, start_ms, end_ms)
    cfg = DetectorConfig(
        min_nap_minutes=eff_min_nap,
        enmo_threshold_mg=eff_enmo,
        hr_drop_bpm=eff_hr_drop,
    )
    result = detect_sleep_bouts(epochs, cfg)
    overrides = db.get_overrides_range(start_ms, end_ms)
    bouts = merge_bouts_with_overrides(result["bouts"], overrides, result["scored_epochs"])

    active_bouts = [b for b in bouts if b["status"] != "rejected"]
    main_sleep_min = round(sum(b["duration_min"] for b in active_bouts if b["kind"] == "main_sleep"), 1)
    naps = [b for b in active_bouts if b["kind"] == "nap"]
    nap_min = round(sum(b["duration_min"] for b in naps), 1)
    total_rest_min = round(main_sleep_min + nap_min, 1)

    lights_off_events = db.get_lights_off_range(start_ms, end_ms)
    onset_latency = compute_onset_latency_min(lights_off_events, bouts)

    # Build a continuous moving-24h awake epoch list ending at the latest epoch of this day
    # so 8H / 16H / 24H Quiet HR Drift curves stay full even right after the 01:00 AM day cut.
    scored_today = result["scored_epochs"]
    anchor_end_ms = int(scored_today[-1]["ts_start_ms"]) + 30_000 if scored_today else end_ms
    rolling_start_ms = anchor_end_ms - 24 * 3600 * 1000
    rolling_awake_eps: List[Dict[str, Any]] = []
    if rolling_start_ms < start_ms:
        prev_raw = db.get_epochs_range(rolling_start_ms, start_ms)
        for ep in prev_raw:
            if not ep.get("on_body", True) or ep.get("hr_mean") is None:
                continue
            sc = score_epoch(ep, result["awake_hr_baseline"], cfg)
            if not sc["is_sleep_like"]:
                rolling_awake_eps.append(ep)
    for ep in scored_today:
        if ep.get("on_body", True) and ep.get("stage", "awake") == "awake" and ep.get("hr_mean") is not None:
            rolling_awake_eps.append(ep)

    readiness = compute_fatigue_readiness(
        scored_epochs=scored_today,
        active_bouts=active_bouts,
        awake_hr_baseline=result["awake_hr_baseline"],
        goal_min=float(saved.get("sleep_goal_min", 420.0)),
        hrv_available=bool(result.get("stages", {}).get("hrv_available", False)),
        biometrics=hc_bio,
        rolling_awake_epochs=rolling_awake_eps,
    )

    return {
        "date": date,
        "night_hour": nh,
        "day_start_ms": start_ms,
        "day_end_ms": end_ms,
        "settings": saved,
        "awake_hr_baseline": result["awake_hr_baseline"],
        "clear_mind_wakes": result.get("clear_mind_wakes", []),
        "readiness": readiness,
        "stages": result.get(
            "stages",
            {
                "rem_min": 0.0,
                "light_min": 0.0,
                "core_min": 0.0,
                "deep_min": 0.0,
                "awake_in_bout_min": 0.0,
                "coverage_pct": 0,
                "recorded_min": 0.0,
                "hrv_available": False,
                "staging_model": "walch_4stage_hr_motion",
            },
        ),
        "totals": {
            "total_rest_min": total_rest_min,
            "main_sleep_min": main_sleep_min,
            "nap_min": nap_min,
            "nap_count": len(naps),
            "epoch_count": len(epochs),
            "onset_latency_min": onset_latency,
            "min_sleep_hr": min(
                (b["min_hr"] for b in active_bouts if b.get("min_hr") is not None),
                default=None,
            ),
            "avg_sleep_hr": (
                round(
                    sum(b["avg_hr"] * b["duration_min"] for b in active_bouts if b.get("avg_hr") is not None)
                    / max(1.0, sum(b["duration_min"] for b in active_bouts if b.get("avg_hr") is not None)),
                    1,
                )
                if any(b.get("avg_hr") is not None for b in active_bouts)
                else None
            ),
        },
        "lights_off_events": lights_off_events,
        "journal": db.get_journal(date),
        "recent_dreams": db.list_recent_dreams(15),
        "bouts": bouts,
        "epochs": result["scored_epochs"],
        "devices": db.get_devices(),
        "raw_sessions": db.list_raw_sessions(20),
    }


@app.get("/api/summary")
def get_summary(
    end_date: Optional[str] = Query(default=None),
    days: int = Query(7, ge=1, le=30),
    selected_date: Optional[str] = Query(None),
    min_nap_minutes: Optional[float] = Query(None),
    enmo_threshold_mg: Optional[float] = Query(None),
    hr_drop_bpm: Optional[float] = Query(None),
    night_hour: Optional[int] = Query(None),
) -> Dict[str, Any]:
    saved = db.get_settings()
    nh = int(saved["night_hour"]) if night_hour is None else night_hour
    if not end_date:
        end_date = current_sleep_date(nh)
    goal_min = float(saved["sleep_goal_min"])
    cfg = DetectorConfig(
        min_nap_minutes=saved["min_nap_minutes"] if min_nap_minutes is None else min_nap_minutes,
        enmo_threshold_mg=saved["enmo_threshold_mg"] if enmo_threshold_mg is None else enmo_threshold_mg,
        hr_drop_bpm=saved["hr_drop_bpm"] if hr_drop_bpm is None else hr_drop_bpm,
    )
    end_dt = datetime.strptime(end_date, "%Y-%m-%d")
    sel_dt = datetime.strptime(selected_date, "%Y-%m-%d") if selected_date else end_dt
    bank_start_dt = sel_dt - timedelta(days=6)
    daily = []
    bank_min = 0.0
    nap_repaid_min = 0.0
    tracked_days = 0

    for offset in range(days - 1, -1, -1):
        day_dt = end_dt - timedelta(days=offset)
        d = day_dt.strftime("%Y-%m-%d")
        s_ms, e_ms = day_bounds_ms(d, nh)
        epochs = db.get_epochs_range(s_ms, e_ms)
        res = detect_sleep_bouts(epochs, cfg)
        bouts = merge_bouts_with_overrides(res["bouts"], db.get_overrides_range(s_ms, e_ms), res["scored_epochs"])
        active = [b for b in bouts if b["status"] != "rejected"]
        main_m = round(sum(b["duration_min"] for b in active if b["kind"] == "main_sleep"), 1)
        nap_m = round(sum(b["duration_min"] for b in active if b["kind"] == "nap"), 1)
        tot_m = round(main_m + nap_m, 1)
        if bank_start_dt <= day_dt <= sel_dt and tot_m > 0:
            tracked_days += 1
            bank_min += (tot_m - goal_min)
            nap_repaid_min += nap_m
        daily.append(
            {
                "date": d,
                "main_sleep_min": main_m,
                "nap_min": nap_m,
                "total_rest_min": tot_m,
                "nap_count": sum(1 for b in active if b["kind"] == "nap"),
                "goal_pct": round((tot_m / goal_min) * 100.0, 1) if goal_min > 0 else 0.0,
            }
        )
    return {
        "days": daily,
        "sleep_goal_min": goal_min,
        "sleep_bank": {
            "balance_min": round(bank_min, 1),
            "nap_contribution_min": round(nap_repaid_min, 1),
            "tracked_days": tracked_days,
        },
    }


@app.post("/api/bouts/review")
def review_bout(payload: BoutReviewPayload) -> Dict[str, Any]:
    if payload.kind not in ("main_sleep", "nap"):
        raise HTTPException(400, "kind must be 'main_sleep' or 'nap'")
    if payload.status not in ("confirmed", "rejected", "manual"):
        raise HTTPException(400, "status must be 'confirmed', 'rejected', or 'manual'")
    if payload.ts_end_ms <= payload.ts_start_ms:
        raise HTTPException(400, "ts_end_ms must be after ts_start_ms")
    saved = db.save_override(
        bout_key=payload.bout_key,
        ts_start_ms=payload.ts_start_ms,
        ts_end_ms=payload.ts_end_ms,
        kind=payload.kind,
        status=payload.status,
        note=payload.note,
    )
    return {"ok": True, "override": saved}


@app.get("/api/export/epochs.csv")
def export_epochs_csv(
    date: str = Query(default_factory=lambda: datetime.now().strftime("%Y-%m-%d")),
) -> PlainTextResponse:
    s_ms, e_ms = day_bounds_ms(date)
    epochs = db.get_epochs_range(s_ms, e_ms)
    buf = io.StringIO()
    writer = csv.writer(buf)
    writer.writerow(
        [
            "ts_start_ms",
            "ts_end_ms",
            "iso_start",
            "enmo_mg",
            "acc_std_mg",
            "angle_z_deg",
            "angle_z_change_deg",
            "hr_mean",
            "hr_min",
            "hr_max",
            "hr_samples",
            "on_body",
            "acc_samples",
        ]
    )
    for e in epochs:
        iso = datetime.fromtimestamp(e["ts_start_ms"] / 1000.0).isoformat()
        writer.writerow(
            [
                e["ts_start_ms"],
                e["ts_end_ms"],
                iso,
                round(e["enmo_mg"], 3),
                round(e["acc_std_mg"], 3),
                round(e["angle_z_deg"], 2),
                round(e["angle_z_change_deg"], 2),
                "" if e["hr_mean"] is None else round(e["hr_mean"], 2),
                "" if e["hr_min"] is None else round(e["hr_min"], 2),
                "" if e["hr_max"] is None else round(e["hr_max"], 2),
                e["hr_samples"],
                int(e["on_body"]),
                e["acc_samples"],
            ]
        )
    return PlainTextResponse(
        content=buf.getvalue(),
        media_type="text/csv",
        headers={"Content-Disposition": f'attachment; filename="epochs_{date}.csv"'},
    )


@app.get("/api/export/raw/{session_id}")
def download_raw_session(session_id: int) -> FileResponse:
    sess = db.get_raw_session(session_id)
    if not sess or not Path(sess["file_path"]).exists():
        raise HTTPException(404, "Raw session file not found")
    return FileResponse(sess["file_path"], filename=sess["filename"], media_type="application/gzip")


@app.post("/api/demo/seed")
def seed_demo(
    date: str = Query(default_factory=lambda: datetime.now().strftime("%Y-%m-%d")),
    days: int = Query(7, ge=1, le=7),
) -> Dict[str, Any]:
    """
    Generate a realistic multi-day Pixel Watch 3 dataset demonstrating:
      - Nighttime main sleep + daytime naps (outside preset windows!)
      - Off-wrist charging (rejected) & motionless awake sitting (rejected)
    """
    end_dt = datetime.strptime(date, "%Y-%m-%d")
    day_profiles = [
        # (main_start, main_end, naps_list) in minutes from 21:00 previous evening (Night Hour=21)
        # e.g. 90 = 22:30, 480 = 05:00, 555 = 06:15, 1030 = 14:10, 1340 = 19:20
        (135, 555, [(1030, 1085), (1340, 1370)]), # today: 23:15-06:15 (7h00m? -> 23:15-06:15=7h, let's do 23:30-05:15=5h45m + 55m + 30m)
        (105, 540, [(1000, 1045)]),               # -1d: 22:45-06:00 (7h15m) + 45m nap = 8h00m
        (180, 510, [(1060, 1100)]),               # -2d: 00:00-05:30 (5h30m) + 40m nap = 6h10m
        (120, 560, [(1080, 1110)]),               # -3d: 23:00-06:20 (7h20m) + 30m nap = 7h50m
        (165, 510, [(970, 1010), (1290, 1315)]),  # -4d: 23:45-05:30 (5h45m) + 40m + 25m = 6h50m
        (90, 540, [(1020, 1065)]),                # -5d: 22:30-06:00 (7h30m) + 45m nap = 8h15m
        (110, 550, [(1040, 1080)]),               # -6d: 22:50-06:10 (7h20m) + 40m nap = 8h00m
    ]
    day_profiles[0] = (150, 495, [(1030, 1085), (1340, 1370)])  # 23:30-05:15 (5h45m) + 14:10-15:05 (55m) + 19:20-19:50 (30m) = 7h10m

    total_inserted = 0
    for offset in range(days):
        d_str = (end_dt - timedelta(days=offset)).strftime("%Y-%m-%d")
        main_s, main_e, naps = day_profiles[offset % len(day_profiles)]
        rng = random.Random(42 + offset)
        start_ms, _ = day_bounds_ms(d_str, night_hour=21)
        epochs: List[Dict[str, Any]] = []
        prev_angle = 12.0

        for i in range(2880):
            ts_start = start_ms + i * 30_000
            ts_end = ts_start + 30_000
            minute_of_day = i * 0.5  # minutes since 21:00 previous evening

            in_main_sleep = main_s <= minute_of_day < main_e
            in_charging = 660 <= minute_of_day < 705    # 08:00 - 08:45 (off-wrist)
            in_tv_still = 840 <= minute_of_day < 875    # 11:00 - 11:35 (awake still)
            in_nap = any(ns <= minute_of_day < ne for ns, ne in naps)

            if in_charging:
                on_body = False
                enmo = rng.uniform(0.2, 1.5)
                acc_std = rng.uniform(0.1, 0.8)
                angle = 88.0
                hr = None
            elif in_main_sleep:
                on_body = True
                if (main_s + 180) <= minute_of_day < (main_s + 182):
                    enmo = rng.uniform(28, 45)
                    acc_std = rng.uniform(20, 35)
                    angle = prev_angle + rng.uniform(-18, 18)
                    hr = rng.uniform(62, 66)
                else:
                    cycle = math.sin((minute_of_day - main_s) / 28.0)
                    enmo = rng.uniform(2.5, 5.5) if cycle < -0.2 else rng.uniform(5.0, 10.5)
                    acc_std = rng.uniform(1.8, 7.0)
                    angle = prev_angle + (rng.uniform(-0.8, 0.8) if cycle < -0.2 else rng.uniform(-2.0, 2.0))
                    hr = 54.0 + 4.0 * cycle + rng.uniform(-1.2, 1.2)
            elif in_nap:
                on_body = True
                enmo = rng.uniform(3.2, 9.8)
                acc_std = rng.uniform(2.2, 7.5)
                angle = prev_angle + rng.uniform(-1.5, 1.5)
                hr = rng.uniform(56.0, 61.5)
            elif in_tv_still:
                on_body = True
                enmo = rng.uniform(6.0, 14.0)
                acc_std = rng.uniform(4.0, 10.0)
                angle = prev_angle + rng.uniform(-2.0, 2.0)
                hr = rng.uniform(73.0, 79.0)
            else:
                on_body = True
                enmo = rng.uniform(22.0, 110.0)
                acc_std = rng.uniform(16.0, 65.0)
                angle = rng.uniform(-45.0, 45.0)
                hr = rng.uniform(69.0, 92.0)

            angle_delta = abs(angle - prev_angle)
            prev_angle = angle

            epochs.append(
                {
                    "ts_start_ms": ts_start,
                    "ts_end_ms": ts_end,
                    "enmo_mg": round(enmo, 2),
                    "acc_std_mg": round(acc_std, 2),
                    "angle_z_deg": round(angle, 2),
                    "angle_z_change_deg": round(angle_delta, 2),
                    "hr_mean": None if hr is None else round(hr, 1),
                    "hr_min": None if hr is None else round(hr - 1.5, 1),
                    "hr_max": None if hr is None else round(hr + 1.5, 1),
                    "hr_samples": 0 if hr is None else 25,
                    "on_body": on_body,
                    "acc_samples": 300,
                }
            )

        total_inserted += db.upsert_epochs("Pixel_Watch_3_demo", "Pixel Watch 3 (Demo)", epochs, is_demo=1)
    return {"ok": True, "date": date, "days": days, "inserted": total_inserted}


@app.delete("/api/demo/clear")
def clear_demo() -> Dict[str, Any]:
    deleted = db.clear_demo_data()
    return {"ok": True, "deleted": deleted}


app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")


@app.get("/favicon.ico", include_in_schema=False)
def favicon_ico() -> FileResponse:
    return FileResponse(STATIC_DIR / "favicon.ico", media_type="image/x-icon")


@app.get("/apple-touch-icon.png", include_in_schema=False)
def apple_touch_icon() -> FileResponse:
    return FileResponse(STATIC_DIR / "apple-touch-icon.png", media_type="image/png")


@app.get("/download/hungsleep-sync.apk", include_in_schema=False)
def download_phone_sync_apk() -> FileResponse:
    apk_path = STATIC_DIR / "downloads" / "HungSleepSync.apk"
    if not apk_path.exists():
        raise HTTPException(404, "HungSleepSync.apk not built yet")
    return FileResponse(
        apk_path,
        filename="HungSleepSync.apk",
        media_type="application/vnd.android.package-archive",
    )


@app.get("/", response_class=HTMLResponse)
def index() -> FileResponse:
    return FileResponse(STATIC_DIR / "index.html")
