"""SQLite storage layer for Sleep & Nap Tracker."""

from __future__ import annotations

import sqlite3
from pathlib import Path
from typing import Any, Dict, List, Optional

DB_PATH = Path(__file__).parent / "data" / "sleep_tracker.db"
RAW_DIR = Path(__file__).parent / "data" / "raw_uploads"


def get_conn() -> sqlite3.Connection:
    DB_PATH.parent.mkdir(parents=True, exist_ok=True)
    RAW_DIR.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(DB_PATH, timeout=10.0)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL;")
    conn.execute("PRAGMA synchronous=FULL;")
    conn.execute("PRAGMA busy_timeout=5000;")
    return conn


def init_db() -> None:
    with get_conn() as conn:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS epochs (
                device_id TEXT NOT NULL,
                ts_start_ms INTEGER NOT NULL,
                ts_end_ms INTEGER NOT NULL,
                enmo_mg REAL NOT NULL,
                acc_std_mg REAL NOT NULL,
                angle_z_deg REAL NOT NULL,
                angle_z_change_deg REAL NOT NULL,
                hr_mean REAL,
                hr_min REAL,
                hr_max REAL,
                hr_samples INTEGER NOT NULL DEFAULT 0,
                on_body INTEGER NOT NULL DEFAULT 1,
                acc_samples INTEGER NOT NULL DEFAULT 0,
                is_demo INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (device_id, ts_start_ms)
            );
            CREATE INDEX IF NOT EXISTS idx_epochs_ts ON epochs(ts_start_ms);

            CREATE TABLE IF NOT EXISTS bout_overrides (
                bout_key TEXT PRIMARY KEY,
                ts_start_ms INTEGER NOT NULL,
                ts_end_ms INTEGER NOT NULL,
                kind TEXT NOT NULL,          -- 'main_sleep' | 'nap'
                status TEXT NOT NULL,        -- 'confirmed' | 'rejected' | 'manual'
                note TEXT DEFAULT '',
                updated_at_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS raw_sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                device_id TEXT NOT NULL,
                filename TEXT NOT NULL,
                file_path TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                uploaded_at_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                model TEXT,
                last_sync_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS journal (
                date TEXT PRIMARY KEY,
                tags TEXT NOT NULL DEFAULT '',
                note TEXT NOT NULL DEFAULT '',
                dream TEXT NOT NULL DEFAULT '',
                dream_mood TEXT NOT NULL DEFAULT '',
                updated_at_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS lights_off_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS hc_biometrics (
                ts_ms INTEGER NOT NULL,
                metric TEXT NOT NULL,   -- 'hrv_rmssd_ms' | 'spo2_pct' | 'respiratory_rate' | 'skin_temp_delta_c' | 'resting_hr'
                value REAL NOT NULL,
                source TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (ts_ms, metric)
            );
            CREATE INDEX IF NOT EXISTS idx_hc_bio_metric_ts ON hc_biometrics(metric, ts_ms);

            CREATE TABLE IF NOT EXISTS hc_sync_status (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                device_model TEXT NOT NULL DEFAULT '',
                last_sync_ms INTEGER NOT NULL DEFAULT 0,
                hrv_count INTEGER NOT NULL DEFAULT 0,
                total_records INTEGER NOT NULL DEFAULT 0
            );
            """
        )
        # Safe additive migration for existing journal tables
        cols = {r["name"] for r in conn.execute("PRAGMA table_info(journal)").fetchall()}
        if "dream" not in cols:
            conn.execute("ALTER TABLE journal ADD COLUMN dream TEXT NOT NULL DEFAULT ''")
        if "dream_mood" not in cols:
            conn.execute("ALTER TABLE journal ADD COLUMN dream_mood TEXT NOT NULL DEFAULT ''")
        ep_cols = {r["name"] for r in conn.execute("PRAGMA table_info(epochs)").fetchall()}
        if "hrv_rmssd_ms" not in ep_cols:
            conn.execute("ALTER TABLE epochs ADD COLUMN hrv_rmssd_ms REAL")
        if "hrv_sdnn_ms" not in ep_cols:
            conn.execute("ALTER TABLE epochs ADD COLUMN hrv_sdnn_ms REAL")
        if "ibi_samples" not in ep_cols:
            conn.execute("ALTER TABLE epochs ADD COLUMN ibi_samples INTEGER NOT NULL DEFAULT 0")


DEFAULT_SETTINGS = {
    "sleep_goal_min": "420",
    "night_hour": "1",
    "min_nap_minutes": "15",
    "enmo_threshold_mg": "18",
    "hr_drop_bpm": "4",
}


def get_settings() -> Dict[str, float]:
    out = {k: float(v) for k, v in DEFAULT_SETTINGS.items()}
    with get_conn() as conn:
        rows = conn.execute("SELECT key, value FROM settings").fetchall()
    for r in rows:
        try:
            out[r["key"]] = float(r["value"])
        except ValueError:
            pass
    return out


def update_settings(updates: Dict[str, float]) -> Dict[str, float]:
    with get_conn() as conn:
        for k, v in updates.items():
            if k in DEFAULT_SETTINGS:
                conn.execute(
                    "INSERT INTO settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (k, str(v)),
                )
    return get_settings()


def get_journal(date_str: str) -> Dict[str, Any]:
    with get_conn() as conn:
        row = conn.execute(
            "SELECT date, tags, note, dream, dream_mood, updated_at_ms FROM journal WHERE date = ?",
            (date_str,),
        ).fetchone()
    if not row:
        return {"date": date_str, "tags": [], "note": "", "dream": "", "dream_mood": "", "updated_at_ms": None}
    tags = [t for t in (row["tags"] or "").split(",") if t]
    return {
        "date": row["date"],
        "tags": tags,
        "note": row["note"] or "",
        "dream": row["dream"] or "",
        "dream_mood": row["dream_mood"] or "",
        "updated_at_ms": row["updated_at_ms"],
    }


def save_journal(
    date_str: str,
    tags: List[str],
    note: str,
    dream: str = "",
    dream_mood: str = "",
) -> Dict[str, Any]:
    import time

    now_ms = int(time.time() * 1000)
    clean_tags = ",".join(t.strip() for t in tags if t.strip())
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO journal (date, tags, note, dream, dream_mood, updated_at_ms)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(date) DO UPDATE SET
                tags=excluded.tags,
                note=excluded.note,
                dream=excluded.dream,
                dream_mood=excluded.dream_mood,
                updated_at_ms=excluded.updated_at_ms
            """,
            (date_str, clean_tags, note.strip(), dream.strip(), dream_mood.strip(), now_ms),
        )
    return get_journal(date_str)


def list_recent_dreams(limit: int = 15) -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT date, dream, dream_mood, note, updated_at_ms
            FROM journal
            WHERE TRIM(dream) != ''
            ORDER BY date DESC
            LIMIT ?
            """,
            (limit,),
        ).fetchall()
    return [dict(r) for r in rows]


def record_lights_off(ts_ms: int) -> int:
    with get_conn() as conn:
        cur = conn.execute("INSERT INTO lights_off_events (ts_ms) VALUES (?)", (ts_ms,))
        return int(cur.lastrowid)


def get_lights_off_range(start_ms: int, end_ms: int) -> List[int]:
    with get_conn() as conn:
        rows = conn.execute(
            "SELECT ts_ms FROM lights_off_events WHERE ts_ms >= ? AND ts_ms < ? ORDER BY ts_ms ASC",
            (start_ms, end_ms),
        ).fetchall()
    return [int(r["ts_ms"]) for r in rows]


def upsert_epochs(device_id: str, model: str, epochs: List[Dict[str, Any]], is_demo: int = 0) -> int:
    import time

    now_ms = int(time.time() * 1000)
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO devices (device_id, model, last_sync_ms)
            VALUES (?, ?, ?)
            ON CONFLICT(device_id) DO UPDATE SET model=excluded.model, last_sync_ms=excluded.last_sync_ms
            """,
            (device_id, model, now_ms),
        )
        rows = [
            (
                device_id,
                int(e["ts_start_ms"]),
                int(e["ts_end_ms"]),
                float(e["enmo_mg"]),
                float(e["acc_std_mg"]),
                float(e["angle_z_deg"]),
                float(e["angle_z_change_deg"]),
                None if e.get("hr_mean") is None else float(e["hr_mean"]),
                None if e.get("hr_min") is None else float(e["hr_min"]),
                None if e.get("hr_max") is None else float(e["hr_max"]),
                int(e.get("hr_samples", 0)),
                1 if e.get("on_body", True) else 0,
                int(e.get("acc_samples", 0)),
                None if e.get("hrv_rmssd_ms") is None else float(e["hrv_rmssd_ms"]),
                None if e.get("hrv_sdnn_ms") is None else float(e["hrv_sdnn_ms"]),
                int(e.get("ibi_samples", 0)),
                is_demo,
            )
            for e in epochs
        ]
        conn.executemany(
            """
            INSERT INTO epochs (
                device_id, ts_start_ms, ts_end_ms, enmo_mg, acc_std_mg,
                angle_z_deg, angle_z_change_deg, hr_mean, hr_min, hr_max,
                hr_samples, on_body, acc_samples,
                hrv_rmssd_ms, hrv_sdnn_ms, ibi_samples, is_demo
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(device_id, ts_start_ms) DO UPDATE SET
                ts_end_ms=excluded.ts_end_ms,
                enmo_mg=excluded.enmo_mg,
                acc_std_mg=excluded.acc_std_mg,
                angle_z_deg=excluded.angle_z_deg,
                angle_z_change_deg=excluded.angle_z_change_deg,
                hr_mean=excluded.hr_mean,
                hr_min=excluded.hr_min,
                hr_max=excluded.hr_max,
                hr_samples=excluded.hr_samples,
                on_body=excluded.on_body,
                acc_samples=excluded.acc_samples,
                hrv_rmssd_ms=excluded.hrv_rmssd_ms,
                hrv_sdnn_ms=excluded.hrv_sdnn_ms,
                ibi_samples=excluded.ibi_samples,
                is_demo=excluded.is_demo
            """,
            rows,
        )
    return len(rows)


def get_epochs_range(start_ms: int, end_ms: int) -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT device_id, ts_start_ms, ts_end_ms, enmo_mg, acc_std_mg,
                   angle_z_deg, angle_z_change_deg, hr_mean, hr_min, hr_max,
                   hr_samples, on_body, acc_samples, is_demo
            FROM epochs
            WHERE ts_start_ms >= ? AND ts_start_ms < ?
            ORDER BY ts_start_ms ASC
            """,
            (start_ms, end_ms),
        ).fetchall()
    return [{**dict(r), "on_body": bool(r["on_body"])} for r in rows]


def get_overrides_range(start_ms: int, end_ms: int) -> Dict[str, Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT * FROM bout_overrides
            WHERE ts_end_ms >= ? AND ts_start_ms < ?
            ORDER BY ts_start_ms ASC
            """,
            (start_ms, end_ms),
        ).fetchall()
    return {r["bout_key"]: dict(r) for r in rows}


def save_override(
    bout_key: str,
    ts_start_ms: int,
    ts_end_ms: int,
    kind: str,
    status: str,
    note: str = "",
) -> Dict[str, Any]:
    import time

    now_ms = int(time.time() * 1000)
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO bout_overrides (bout_key, ts_start_ms, ts_end_ms, kind, status, note, updated_at_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(bout_key) DO UPDATE SET
                ts_start_ms=excluded.ts_start_ms,
                ts_end_ms=excluded.ts_end_ms,
                kind=excluded.kind,
                status=excluded.status,
                note=excluded.note,
                updated_at_ms=excluded.updated_at_ms
            """,
            (bout_key, ts_start_ms, ts_end_ms, kind, status, note, now_ms),
        )
    return {
        "bout_key": bout_key,
        "ts_start_ms": ts_start_ms,
        "ts_end_ms": ts_end_ms,
        "kind": kind,
        "status": status,
        "note": note,
        "updated_at_ms": now_ms,
    }


def record_raw_upload(device_id: str, filename: str, file_path: str, size_bytes: int) -> int:
    import time

    now_ms = int(time.time() * 1000)
    with get_conn() as conn:
        cur = conn.execute(
            """
            INSERT INTO raw_sessions (device_id, filename, file_path, size_bytes, uploaded_at_ms)
            VALUES (?, ?, ?, ?, ?)
            """,
            (device_id, filename, file_path, size_bytes, now_ms),
        )
        return int(cur.lastrowid)


def list_raw_sessions(limit: int = 30) -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            "SELECT * FROM raw_sessions ORDER BY uploaded_at_ms DESC LIMIT ?",
            (limit,),
        ).fetchall()
    return [dict(r) for r in rows]


def get_raw_session(session_id: int) -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM raw_sessions WHERE id = ?", (session_id,)).fetchone()
    return dict(row) if row else None


def get_devices() -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute("SELECT * FROM devices ORDER BY last_sync_ms DESC").fetchall()
    return [dict(r) for r in rows]


def clear_demo_data() -> int:
    with get_conn() as conn:
        cur = conn.execute("DELETE FROM epochs WHERE is_demo = 1")
        conn.execute("DELETE FROM devices WHERE device_id = 'Pixel_Watch_3_demo'")
        return cur.rowcount


def upsert_hc_biometrics(
    records: List[Dict[str, Any]],
    device_model: str = "Android Phone",
) -> Dict[str, Any]:
    import time

    now_ms = int(time.time() * 1000)
    saved_counts: Dict[str, int] = {}
    with get_conn() as conn:
        for rec in records:
            metric = str(rec["metric"])
            ts_ms = int(rec["ts_ms"])
            val = float(rec["value"])
            src = str(rec.get("source") or "")
            conn.execute(
                """
                INSERT INTO hc_biometrics (ts_ms, metric, value, source)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(ts_ms, metric) DO UPDATE SET
                    value=excluded.value,
                    source=excluded.source
                """,
                (ts_ms, metric, val, src),
            )
            saved_counts[metric] = saved_counts.get(metric, 0) + 1

        total_hrv = int(
            conn.execute("SELECT COUNT(*) FROM hc_biometrics WHERE metric = 'hrv_rmssd_ms'").fetchone()[0]
        )
        total_all = int(conn.execute("SELECT COUNT(*) FROM hc_biometrics").fetchone()[0])
        conn.execute(
            """
            INSERT INTO hc_sync_status (id, device_model, last_sync_ms, hrv_count, total_records)
            VALUES (1, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                device_model=excluded.device_model,
                last_sync_ms=excluded.last_sync_ms,
                hrv_count=excluded.hrv_count,
                total_records=excluded.total_records
            """,
            (device_model, now_ms, total_hrv, total_all),
        )
    return {
        "saved_counts": saved_counts,
        "total_hrv": total_hrv,
        "total_records": total_all,
        "last_sync_ms": now_ms,
    }


def get_hc_biometrics_range(start_ms: int, end_ms: int) -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT ts_ms, metric, value, source
            FROM hc_biometrics
            WHERE ts_ms >= ? AND ts_ms < ?
            ORDER BY ts_ms ASC
            """,
            (start_ms, end_ms),
        ).fetchall()
    return [dict(r) for r in rows]


def get_hc_sync_status() -> Dict[str, Any]:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM hc_sync_status WHERE id = 1").fetchone()
    if not row:
        return {"connected": False, "device_model": "", "last_sync_ms": 0, "hrv_count": 0, "total_records": 0}
    d = dict(row)
    d["connected"] = bool(d.get("last_sync_ms", 0) > 0)
    return d
