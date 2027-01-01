# 24/7 Sleep & Nap Tracker (`hungsleep`)

A custom end-to-end sleep & nap tracking system built for **Pixel Watch 3 (Wear OS 6 / Android 16+)** and a local/self-hosted web dashboard — designed to accurately count **all** rest across 24 hours (main sleep + daytime naps at any hour) without rigid nocturnal windows.

- **Host Machine:** `ropitwo` (`127.0.0.1:18801`, systemd user service `hungsleep-web.service`)
- **Public Domain:** https://hungsleep.usdollar.win
- **Repository:** https://github.com/rolandtalk/hungsleep
- **Reference Chat ID:** `caa7a71e-f835-43ff-b6e5-60c20f9f6fa1`

## Project Structure

- `wear-app/` — Native Kotlin Wear OS sensor logger app (`com.sleepwatch.logger`):
  - **Always-on 30-second epoch mode** (hardware-batched 10 Hz accelerometer + 1 Hz heart rate + low-latency off-body sensor) computing GGIR-style `ENMO (mg)`, accelerometer std, wrist Z-angle & delta, HR mean/min/max, and on-body state.
  - **Toggleable Raw 25 Hz recording mode** saving gzipped `.jsonl.gz` streams (25 Hz XYZ accelerometer + HR + wear state) rotated every 5 minutes and uploaded automatically.
  - **Offline-first SQLite buffer** on the watch + automatic HTTP POST sync every 5 minutes (plus manual **Sync Now**).
- `server/` — Local FastAPI + SQLite backend & interactive dark-mode web dashboard:
  - **Window-agnostic 24/7 Sleep & Nap Detector** (`detector.py`) combining GGIR wrist-angle stillness, ENMO, personalized awake HR baseline drop, and strict off-body masking.
  - **Interactive 24-hour timeline**, 1-click Confirm / Reject / Manual Nap controls, live detector tuning sliders, 7-day stacked rest chart, and CSV / `.jsonl.gz` export.

## Quick Start

### 1. Run the Local Web Server
```bash
cd server
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
uvicorn app:app --host 0.0.0.0 --port 8765
```
Open **http://localhost:8765** in your browser.

### 2. Install the Wear OS App onto Pixel Watch 3
```bash
adb install -r wear-app/app/build/outputs/apk/debug/app-debug.apk
```
*(Optional)* Update the watch's target Mac LAN IP anytime via ADB:
```bash
adb shell am broadcast -a com.sleepwatch.logger.SET_SERVER --es url http://192.168.31.204:8765
```
