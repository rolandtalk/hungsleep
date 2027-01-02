function localDateStr(dt = new Date()) {
  const y = dt.getFullYear();
  const m = String(dt.getMonth() + 1).padStart(2, "0");
  const d = String(dt.getDate()).padStart(2, "0");
  return `${y}-${m}-${d}`;
}

function currentSleepDateStr(nightHour = 1) {
  const now = new Date();
  if (nightHour >= 1 && nightHour < 12 && now.getHours() < nightHour) {
    now.setDate(now.getDate() - 1);
  }
  return localDateStr(now);
}

function shiftDateStr(dateStr, deltaDays) {
  const dt = new Date(`${dateStr}T12:00:00`);
  dt.setDate(dt.getDate() + deltaDays);
  return localDateStr(dt);
}

function diffDays(aStr, bStr) {
  const a = new Date(`${aStr}T12:00:00`).getTime();
  const b = new Date(`${bStr}T12:00:00`).getTime();
  return Math.round((a - b) / 86_400_000);
}

const STRIP_DAYS = 14;

const state = {
  date: currentSleepDateStr(1),
  stripEndDate: currentSleepDateStr(1),
  clockMode: 12, // 12 (classic analog default) or 24 (full day + naps)
  innerMode: "rest", // 'rest' (Total/Naps/Main/HR) | 'stages' (Sleep/Light/Deep/MinHR)
  sleepGoalMin: 420,
  nightHour: 1,
  minNap: 15,
  enmo: 18,
  hrDrop: 4,
  journalTags: new Set(),
  dreamMood: "",
  dayData: null,
  summaryData: null,
  stripScrolledOnce: false,
  rfCurveMode: null, // null | 'drift' | 'hrv'
  driftWindowHours: 8, // 8 | 16 | 24 moving window
  rfCurvePoints: [],
  rfSelectedIdx: null,
};

function goalColor(pct) {
  if (pct <= 0) return "#263344";
  if (pct < 0.65) return "#ff5e6c";   // Red: short rest
  if (pct < 0.88) return "#f0b429";   // Amber/Gold: below goal
  if (pct <= 1.05) return "#2cd456";  // Emerald: goal met
  return "#3898ff";                   // Blue: exceptional credit
}

function fmtSigned(mins) {
  const m = Math.round(mins || 0);
  const sign = m >= 0 ? "+" : "-";
  const a = Math.abs(m);
  const h = Math.floor(a / 60);
  const r = a % 60;
  return h > 0 ? `${sign}${h}h ${r}m` : `${sign}${r}m`;
}

function fmtHM(mins) {
  const m = Math.round(mins || 0);
  const h = Math.floor(m / 60);
  const r = m % 60;
  return `${h}h ${String(r).padStart(2, "0")}min.`;
}

function fmtColon(mins) {
  const m = Math.round(mins || 0);
  const h = Math.floor(m / 60);
  const r = m % 60;
  return `${h}:${String(r).padStart(2, "0")}`;
}

function fmtShort(mins) {
  const m = Math.round(mins || 0);
  const h = Math.floor(m / 60);
  const r = m % 60;
  return h > 0 ? `${h}h ${r}m` : `${r}m`;
}

function fmtTime12(tsMs) {
  const d = new Date(tsMs);
  let h = d.getHours();
  const m = String(d.getMinutes()).padStart(2, "0");
  const ap = h >= 12 ? "pm" : "am";
  h = h % 12 || 12;
  return `${h}:${m} ${ap}`;
}

function fmtTime24(tsMs) {
  return new Date(tsMs).toTimeString().slice(0, 5);
}

function fmtLongDate(dateStr) {
  const d = new Date(dateStr + "T12:00:00");
  return d.toLocaleDateString("en-US", {
    weekday: "long",
    day: "numeric",
    month: "long",
  }).toUpperCase();
}

function fmtWeekday(dateStr) {
  const d = new Date(dateStr + "T12:00:00");
  return d.toLocaleDateString("en-US", { weekday: "short" });
}

function fmtDayNum(dateStr) {
  return String(Number(dateStr.slice(8, 10)));
}

function selectDate(newDate) {
  const today = currentSleepDateStr(state.nightHour);
  const clamped = newDate > today ? today : newDate;
  if (clamped === state.date) {
    centerActiveDayInStrip(true);
    return;
  }
  state.date = clamped;
  const picker = document.getElementById("datePicker");
  if (picker) picker.value = clamped;

  // Keep the 14-day weekday strip window covering the selected day smoothly
  // (and always keep >= 6 prior days in the window so 7-Day Sleep Bank is exact)
  const stripStart = shiftDateStr(state.stripEndDate, -(STRIP_DAYS - 1));
  if (clamped > state.stripEndDate || (diffDays(state.stripEndDate, clamped) < 2 && state.stripEndDate < today)) {
    const targetEnd = shiftDateStr(clamped, 6);
    state.stripEndDate = targetEnd > today ? today : targetEnd;
  } else if (diffDays(clamped, stripStart) < 6) {
    const targetEnd = shiftDateStr(clamped, 6);
    state.stripEndDate = targetEnd > today ? today : targetEnd;
  }

  // Immediate visual feedback on the strip before the network fetch resolves
  document.querySelectorAll("#weekStrip .day-ring-btn").forEach((b) => {
    b.classList.toggle("active", b.dataset.date === state.date);
  });
  updateDayNavButtons();
  centerActiveDayInStrip(true);
  refreshAll();
}

function updateDayNavButtons() {
  const nextBtn = document.getElementById("btnNextDay");
  if (nextBtn) nextBtn.disabled = state.date >= currentSleepDateStr(state.nightHour);
}

function centerActiveDayInStrip(smooth = true) {
  const strip = document.getElementById("weekStrip");
  if (!strip) return;
  const active = strip.querySelector(".day-ring-btn.active");
  if (!active) return;
  const targetLeft = active.offsetLeft - (strip.clientWidth - active.offsetWidth) / 2;
  strip.scrollTo({
    left: Math.max(0, targetLeft),
    behavior: smooth ? "smooth" : "auto",
  });
}

async function fetchJson(url, opts = {}) {
  const res = await fetch(url, opts);
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res.json();
}

async function refreshAll() {
  const today = currentSleepDateStr(state.nightHour);
  if (state.stripEndDate > today) state.stripEndDate = today;
  const q = new URLSearchParams({
    date: state.date,
    min_nap_minutes: String(state.minNap),
    enmo_threshold_mg: String(state.enmo),
    hr_drop_bpm: String(state.hrDrop),
    night_hour: String(state.nightHour),
  });
  const sq = new URLSearchParams({
    end_date: state.stripEndDate,
    selected_date: state.date,
    days: String(STRIP_DAYS),
    min_nap_minutes: String(state.minNap),
    enmo_threshold_mg: String(state.enmo),
    hr_drop_bpm: String(state.hrDrop),
    night_hour: String(state.nightHour),
  });

  const [dayData, summaryData] = await Promise.all([
    fetchJson(`/api/day?${q}`),
    fetchJson(`/api/summary?${sq}`),
  ]);
  state.dayData = dayData;
  state.summaryData = summaryData;
  renderAll();
}

async function persistSettings() {
  await fetchJson("/api/settings", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      sleep_goal_min: state.sleepGoalMin,
      night_hour: state.nightHour,
      min_nap_minutes: state.minNap,
      enmo_threshold_mg: state.enmo,
      hr_drop_bpm: state.hrDrop,
    }),
  });
}

function renderAll() {
  const d = state.dayData;
  if (!d) return;

  renderWeekStrip(state.summaryData);

  // Hero header
  document.getElementById("heroDate").textContent = fmtLongDate(state.date);
  document.getElementById("heroTotal").textContent = fmtHM(d.totals.total_rest_min);

  const napChip = document.getElementById("heroNapTag");
  if (d.totals.nap_min > 0) {
    napChip.textContent = `+${fmtShort(d.totals.nap_min)} (${d.totals.nap_count} nap${d.totals.nap_count > 1 ? "s" : ""})`;
    napChip.classList.remove("hidden");
  } else {
    napChip.classList.add("hidden");
  }

  if (d.devices && d.devices.length > 0) {
    const dev = d.devices[0];
    const syncSummary = `${dev.model || dev.device_id} · ${d.totals.epoch_count} epochs · synced ${fmtTime24(dev.last_sync_ms)}`;
    document.getElementById("heroSync").textContent = syncSummary;
    const liveEl = document.getElementById("remarkDeviceLive");
    if (liveEl) {
      liveEl.textContent = `Live: ${dev.model || dev.device_id} (${dev.device_id}) · last sync ${fmtTime24(dev.last_sync_ms)} · ${d.totals.epoch_count} epochs this day`;
    }
  } else {
    document.getElementById("heroSync").textContent = "Waiting for Pixel Watch 3 sync...";
    const liveEl = document.getElementById("remarkDeviceLive");
    if (liveEl) liveEl.textContent = "Live: waiting for Pixel Watch 3 sync...";
  }

  document.getElementById("baselineBadge").textContent =
    d.awake_hr_baseline ? `Awake HR: ${d.awake_hr_baseline} bpm` : "Awake HR: --";

  // Stage breakdown totals (A3 4-stage REM / Light / Deep / Awake + A1 Coverage %)
  const st = d.stages || { rem_min: 0, light_min: 0, deep_min: 0, awake_in_bout_min: 0, coverage_pct: 0 };
  document.getElementById("stAwake").textContent = fmtShort(st.awake_in_bout_min);
  const stRemEl = document.getElementById("stRem");
  if (stRemEl) stRemEl.textContent = fmtShort(st.rem_min || 0);
  document.getElementById("stLight").textContent = fmtShort(st.light_min ?? st.core_min ?? 0);
  document.getElementById("stDeep").textContent = fmtShort(st.deep_min);

  const covEl = document.getElementById("coverageBadge");
  if (covEl) {
    const cov = st.coverage_pct ?? 0;
    const hrvTag = st.hrv_available ? " · HRV" : "";
    covEl.textContent = cov > 0 ? `Cov ${cov}%${hrvTag}` : "Cov: --";
    covEl.classList.remove("cov-ok", "cov-warn");
    if (cov >= 80) covEl.classList.add("cov-ok");
    else if (cov > 0) covEl.classList.add("cov-warn");
  }
  const modelSub = document.getElementById("stagingModelSub");
  if (modelSub) {
    modelSub.textContent = st.hrv_available
      ? "4-Stage Walch Model (HRV + HR + Motion) · Pixel Watch 3"
      : "4-Stage Walch Model (HR + Motion + Ultradian) · Pixel Watch 3";
  }

  // Sleep Bank & Lights Off Onset Latency
  const bank = state.summaryData?.sleep_bank;
  const bankEl = document.getElementById("sleepBankValue");
  if (bank && bank.tracked_days > 0) {
    bankEl.textContent = fmtSigned(bank.balance_min);
    bankEl.className = `bank-val ${bank.balance_min >= 0 ? "credit" : "debt"}`;
    document.getElementById("sleepBankSub").textContent =
      `Goal: ${fmtShort(state.sleepGoalMin)}/day (${bank.tracked_days}d)`;
    document.getElementById("napBankValue").textContent = `+${fmtShort(bank.nap_contribution_min)}`;
  } else {
    bankEl.textContent = "--";
    bankEl.className = "bank-val";
    document.getElementById("napBankValue").textContent = "--";
  }
  const nhLabel = state.nightHour === 0 ? "00:00 (Midnight)" : `${String(state.nightHour).padStart(2, "0")}:00`;
  document.getElementById("nightHourSub").textContent = `Day Cut: ${nhLabel}`;

  const onsetVal = d.totals.onset_latency_min;
  const loEvents = d.lights_off_events || [];
  if (onsetVal != null) {
    document.getElementById("onsetLatencyValue").textContent = `${Math.round(onsetVal)}m`;
    document.getElementById("onsetSub").textContent = `Lights off ${fmtTime12(loEvents[loEvents.length - 1])}`;
  } else if (loEvents.length > 0) {
    document.getElementById("onsetLatencyValue").textContent = fmtTime12(loEvents[loEvents.length - 1]);
    document.getElementById("onsetSub").textContent = "Waiting for sleep onset...";
  } else {
    document.getElementById("onsetLatencyValue").textContent = "--";
    document.getElementById("onsetSub").textContent = "Tap Lights Off at bedtime";
  }

  renderJournal(d.journal, d.recent_dreams || []);

  renderReadiness(d.readiness);
  renderClockDial(d);
  renderHypnogram(d);
  renderSessions(d.bouts, d.clear_mind_wakes || []);
  renderTimelineStrip(d);
  renderRawSessions(d.raw_sessions || []);
}

function renderJournal(journal, recentDreams) {
  const tags = new Set((journal && journal.tags) || []);
  state.journalTags = tags;
  state.dreamMood = (journal && journal.dream_mood) || "";

  document.querySelectorAll("#journalTags .tag-chip").forEach((btn) => {
    btn.classList.toggle("active", tags.has(btn.dataset.tag));
  });
  document.querySelectorAll("#dreamMoods .mood-chip").forEach((btn) => {
    btn.classList.toggle("active", btn.dataset.mood === state.dreamMood);
  });

  const noteInput = document.getElementById("journalNote");
  if (document.activeElement !== noteInput) {
    noteInput.value = (journal && journal.note) || "";
  }
  const dreamInput = document.getElementById("dreamText");
  if (document.activeElement !== dreamInput) {
    dreamInput.value = (journal && journal.dream) || "";
  }

  const wrap = document.getElementById("recentDreamsWrap");
  const list = document.getElementById("recentDreamsList");
  if (!recentDreams || recentDreams.length === 0) {
    wrap.classList.add("hidden");
    list.innerHTML = "";
    return;
  }
  wrap.classList.remove("hidden");
  list.innerHTML = recentDreams.map((item) => {
    const moodHtml = item.dream_mood ? `<span class="dream-mood-pill">${item.dream_mood}</span>` : "";
    const safeText = (item.dream || "").replace(/</g, "&lt;").replace(/>/g, "&gt;");
    return `
      <div class="dream-entry" data-date="${item.date}">
        <div class="dream-entry-head">
          <strong>${item.date}</strong>
          ${moodHtml}
        </div>
        <div class="dream-entry-body">${safeText}</div>
      </div>
    `;
  }).join("");

  list.querySelectorAll(".dream-entry").forEach((el) => {
    el.addEventListener("click", () => {
      state.date = el.dataset.date;
      document.getElementById("datePicker").value = state.date;
      refreshAll();
    });
  });
}

function scoreBarColor(score) {
  if (score == null) return "#334155";
  if (score >= 80) return "#2cd456";
  if (score >= 65) return "#3898ff";
  if (score >= 48) return "#f0b429";
  return "#ff5e6c";
}

function renderReadiness(r) {
  const badge = document.getElementById("readinessBadge");
  const scoreEl = document.getElementById("readinessScore");
  const summaryEl = document.getElementById("readinessSummary");
  const noteEl = document.getElementById("readinessSensorNote");
  if (!badge || !scoreEl || !summaryEl) return;

  const setTile = (prefix, valText, subText, score) => {
    const v = document.getElementById(`${prefix}Val`);
    const s = document.getElementById(`${prefix}Sub`);
    const b = document.getElementById(`${prefix}Bar`);
    if (v) v.textContent = valText;
    if (s) s.textContent = subText;
    if (b) {
      const pct = score == null ? 0 : Math.max(4, Math.min(100, score));
      b.style.width = `${pct}%`;
      b.style.backgroundColor = scoreBarColor(score);
    }
  };

  if (!r || !r.available) {
    badge.textContent = "No Data";
    badge.className = "readiness-badge";
    scoreEl.textContent = "--";
    scoreEl.style.color = "#8293a8";
    summaryEl.textContent = r?.summary || "Wear your Pixel Watch 3 to measure sleep debt, quiet HR drift, and fatigue.";
    setTile("rfSleep", "--", "No sleep logged", null);
    setTile("rfCont", "--", "--", null);
    setTile("rfDrift", "--", "Need quiet awake HR", null);
    const dt = document.getElementById("rfDriftTile");
    if (dt) dt.classList.remove("rf-green", "rf-amber", "rf-alert");
    const hc = document.getElementById("hcHrvChip");
    if (hc) hc.classList.remove("hc-green", "hc-amber", "hc-red");
    setTile("rfRec", "--", "--", null);
    return;
  }

  badge.textContent = r.label || "--";
  badge.className = `readiness-badge ${r.level || ""}`;
  scoreEl.textContent = String(r.readiness_score);
  scoreEl.style.color = scoreBarColor(r.readiness_score);
  summaryEl.textContent = r.summary || "";

  const m = r.metrics || {};

  // 1. Sleep vs Goal
  const sleepStr = fmtShort(m.total_rest_min || 0);
  const goalStr = fmtShort(m.goal_min || state.sleepGoalMin);
  const defStr = m.deficit_min != null ? fmtSigned(m.deficit_min) : "";
  setTile("rfSleep", `${sleepStr} / ${goalStr}`, defStr ? `Balance: ${defStr}` : "Daily target", m.sleep_score);

  // 2. Continuity
  const longStr = m.longest_bout_min > 0 ? fmtShort(m.longest_bout_min) : "0m";
  const bCnt = m.bout_count || 0;
  setTile("rfCont", `Max ${longStr}`, `${bCnt} bout${bCnt === 1 ? "" : "s"} in 24h`, m.continuity_score);

  // 3. Quiet HR Drift (Green <= +2, Amber +3..+6, Red >= +7 bpm)
  const driftTile = document.getElementById("rfDriftTile");
  if (driftTile) driftTile.classList.remove("rf-green", "rf-amber", "rf-alert");
  if (m.hr_drift_bpm != null && m.recent_quiet_hr != null && m.quiet_baseline_hr != null) {
    const sign = m.hr_drift_bpm > 0 ? "+" : "";
    const isRed = m.hr_drift_bpm >= 7.0;
    const isGreen = m.hr_drift_bpm <= 2.0;
    if (driftTile) {
      driftTile.classList.add(isRed ? "rf-alert" : isGreen ? "rf-green" : "rf-amber");
    }
    const peakPart = m.peak_hr_drift_bpm != null && m.peak_hr_drift_bpm > m.hr_drift_bpm + 1.0
      ? ` · Pk +${m.peak_hr_drift_bpm.toFixed(0)}`
      : "";
    const subMsg = isRed
      ? `Rest · ${m.recent_quiet_hr.toFixed(0)} vs ${m.quiet_baseline_hr.toFixed(0)}`
      : isGreen
        ? `${m.recent_quiet_hr.toFixed(0)} vs ${m.quiet_baseline_hr.toFixed(0)}${peakPart}`
        : `${m.recent_quiet_hr.toFixed(0)} vs ${m.quiet_baseline_hr.toFixed(0)}${peakPart}`;
    const barScore = isRed ? Math.min(m.hr_drift_score ?? 25, 35) : isGreen ? Math.max(m.hr_drift_score ?? 90, 85) : Math.min(62, Math.max(50, m.hr_drift_score ?? 56));
    setTile(
      "rfDrift",
      `${sign}${m.hr_drift_bpm.toFixed(1)} bpm`,
      subMsg,
      barScore
    );
  } else {
    setTile("rfDrift", "--", "Waiting for quiet awake epochs", null);
  }

  // 4. Overnight HR Dip & Wake Stretch
  const dipPart = m.hr_dip_pct != null ? `Dip ${m.hr_dip_pct.toFixed(0)}%` : "Dip --";
  const wakePart = m.hours_awake != null ? `Awake ${m.hours_awake.toFixed(1)}h` : `Load ${m.mean_awake_enmo_mg ?? 0} mg`;
  const recScore = m.dip_score != null && m.pressure_score != null
    ? Math.round((m.dip_score + m.pressure_score) / 2)
    : (m.pressure_score ?? m.dip_score);
  setTile("rfRec", dipPart, wakePart, recScore);

  // 5. Health Connect Biometrics strip (HRV RMSSD, SpO2, Breathing, Skin Temp Δ)
  const bio = r.biometrics || {};
  const setHc = (id, text, cls = "") => {
    const el = document.getElementById(id);
    if (!el) return;
    el.textContent = text;
    el.className = `hc-v ${cls}`.trim();
  };
  const hrvChip = document.getElementById("hcHrvChip");
  if (hrvChip) hrvChip.classList.remove("hc-green", "hc-amber", "hc-red");
  if (bio.hrv_rmssd_ms != null) {
    const deltaPart = bio.hrv_delta_pct != null
      ? ` (${bio.hrv_delta_pct >= 0 ? "+" : ""}${bio.hrv_delta_pct.toFixed(0)}%)`
      : "";
    let hrvCls = "ok";
    let chipCls = "hc-green";
    if (bio.hrv_delta_pct != null) {
      if (bio.hrv_delta_pct <= -15) { hrvCls = "alert"; chipCls = "hc-red"; }
      else if (bio.hrv_delta_pct <= -6) { hrvCls = "warn"; chipCls = "hc-amber"; }
    } else {
      if (bio.hrv_rmssd_ms < 25) { hrvCls = "alert"; chipCls = "hc-red"; }
      else if (bio.hrv_rmssd_ms < 35) { hrvCls = "warn"; chipCls = "hc-amber"; }
    }
    if (hrvChip) hrvChip.classList.add(chipCls);
    setHc("hcHrvVal", `${Math.round(bio.hrv_rmssd_ms)} ms${deltaPart}`, hrvCls);
  } else {
    setHc("hcHrvVal", "--");
  }
  if (bio.spo2_pct != null) {
    setHc("hcSpo2Val", `${bio.spo2_pct.toFixed(0)}%`, bio.spo2_pct < 94 ? "alert" : "ok");
  } else {
    setHc("hcSpo2Val", "--");
  }
  if (bio.respiratory_rate != null) {
    setHc("hcBrVal", `${bio.respiratory_rate.toFixed(1)}/m`, "ok");
  } else {
    setHc("hcBrVal", "--");
  }
  if (bio.skin_temp_delta_c != null) {
    const tSign = bio.skin_temp_delta_c >= 0 ? "+" : "";
    const tCls = bio.skin_temp_delta_c >= 0.5 ? "alert" : Math.abs(bio.skin_temp_delta_c) >= 0.3 ? "warn" : "ok";
    setHc("hcTempVal", `${tSign}${bio.skin_temp_delta_c.toFixed(1)}°C`, tCls);
  } else {
    setHc("hcTempVal", "--");
  }

  if (noteEl) {
    if (bio.hc_connected && bio.hc_last_sync_ms > 0) {
      const devLabel = bio.hc_device_model ? ` (${bio.hc_device_model})` : "";
      noteEl.innerHTML =
        `Health Connect active${devLabel} &middot; synced ${fmtTime24(bio.hc_last_sync_ms)} &middot; <a href="/download/hungsleep-sync.apk">Sync APK</a>`;
    } else {
      noteEl.innerHTML =
        `Active sensors: HR + ENMO motion &middot; <a href="/download/hungsleep-sync.apk">Download HungSleep Sync APK</a> on phone for auto Health Connect HRV / SpO2 / Temp.`;
    }
  }

  if (state.rfCurveMode) {
    renderReadinessCurve();
  }
}

function toggleReadinessCurve(mode) {
  const drawer = document.getElementById("rfCurveDrawer");
  if (!drawer) return;
  state.rfSelectedIdx = null;
  if (state.rfCurveMode === mode) {
    state.rfCurveMode = null;
    drawer.classList.add("hidden");
  } else {
    state.rfCurveMode = mode;
    drawer.classList.remove("hidden");
    renderReadinessCurve();
  }
  updateCurveHighlight();
}

function updateCurveHighlight() {
  const driftTile = document.getElementById("rfDriftTile");
  const hrvChip = document.getElementById("hcHrvChip");
  const bDrift = document.getElementById("btnCurveDrift");
  const bHrv = document.getElementById("btnCurveHrv");
  const rangeGroup = document.getElementById("driftRangeGroup");
  if (driftTile) driftTile.classList.toggle("curve-open", state.rfCurveMode === "drift");
  if (hrvChip) hrvChip.classList.toggle("curve-open", state.rfCurveMode === "hrv");
  if (bDrift) bDrift.classList.toggle("active", state.rfCurveMode === "drift");
  if (bHrv) bHrv.classList.toggle("active", state.rfCurveMode === "hrv");
  if (rangeGroup) {
    rangeGroup.classList.toggle("hidden", state.rfCurveMode !== "drift");
    rangeGroup.querySelectorAll(".range-btn").forEach((btn) => {
      btn.classList.toggle("active", Number(btn.dataset.hours) === state.driftWindowHours);
    });
  }
}

function renderReadinessCurve() {
  const d = state.dayData;
  const r = d?.readiness;
  const canvas = document.getElementById("rfCurveCanvas");
  const titleEl = document.getElementById("rfCurveTitle");
  const subEl = document.getElementById("rfCurveSub");
  const metaEl = document.getElementById("rfCurveMeta");
  const selEl = document.getElementById("rfCurveSelected");
  if (!canvas || !r) return;
  if (selEl && state.rfSelectedIdx == null) selEl.classList.add("hidden");

  const ctx = canvas.getContext("2d");
  const W = canvas.width;
  const H = canvas.height;
  ctx.clearRect(0, 0, W, H);

  const padL = 42, padR = 16, padT = 18, padB = 28;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;
  state.rfCurvePoints = [];

  if (state.rfCurveMode === "drift") {
    const allSeries = r.drift_series || [];
    const m = r.metrics || {};
    const winHrs = state.driftWindowHours || 8;
    const winMs = winHrs * 3600_000;
    const endAnchorMs = allSeries.length
      ? allSeries[allSeries.length - 1].ts_ms
      : (d.day_end_ms || Date.now());
    const startWinMs = endAnchorMs - winMs;
    const series = allSeries.filter((p) => p.ts_ms >= startWinMs && p.ts_ms <= endAnchorMs);

    titleEl.textContent = `Quiet HR Drift · Moving ${winHrs}H Curve`;
    subEl.textContent = m.quiet_baseline_hr != null
      ? `${fmtTime24(startWinMs)} → ${fmtTime24(endAnchorMs)} · vs ${m.quiet_baseline_hr.toFixed(1)} bpm base`
      : `Moving ${winHrs}-hour quiet-awake HR drift`;

    if (!series.length) {
      ctx.fillStyle = "#7a8da6";
      ctx.font = "13px -apple-system, sans-serif";
      ctx.textAlign = "center";
      ctx.fillText(`No quiet-awake HR buckets in the last ${winHrs} hours.`, W / 2, H / 2);
      metaEl.innerHTML = `<span class="rf-curve-pill">Try 16H / 24H or wear Pixel Watch 3 while awake</span>`;
      return;
    }

    const vals = series.map((p) => p.drift_bpm);
    const minY = Math.min(-4, Math.floor(Math.min(...vals) - 2));
    const maxY = Math.max(10, Math.ceil(Math.max(...vals) + 2));
    const yOf = (v) => padT + plotH - ((v - minY) / Math.max(1, maxY - minY)) * plotH;
    const xOf = (ts) => padL + Math.max(0, Math.min(1, (ts - startWinMs) / Math.max(1, winMs))) * plotW;

    // Shaded traffic-light bands: Red (>=7), Amber (2..7), Green (<=2)
    const yTop = padT;
    const y7 = Math.max(padT, Math.min(padT + plotH, yOf(7)));
    const y2 = Math.max(padT, Math.min(padT + plotH, yOf(2)));
    const yBot = padT + plotH;

    ctx.fillStyle = "rgba(255, 94, 108, 0.13)";
    ctx.fillRect(padL, yTop, plotW, Math.max(0, y7 - yTop));
    ctx.fillStyle = "rgba(240, 180, 41, 0.09)";
    ctx.fillRect(padL, y7, plotW, Math.max(0, y2 - y7));
    ctx.fillStyle = "rgba(44, 212, 86, 0.09)";
    ctx.fillRect(padL, y2, plotW, Math.max(0, yBot - y2));

    // Threshold dashed lines (+7 red, +2 green)
    const drawThresh = (val, color, lbl) => {
      const y = yOf(val);
      if (y < padT || y > padT + plotH) return;
      ctx.save();
      ctx.setLineDash([4, 4]);
      ctx.strokeStyle = color;
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(padL, y);
      ctx.lineTo(W - padR, y);
      ctx.stroke();
      ctx.restore();
      ctx.fillStyle = color;
      ctx.font = "600 10px -apple-system, sans-serif";
      ctx.textAlign = "right";
      ctx.fillText(lbl, padL - 6, y + 3);
    };
    drawThresh(7, "#ff5e6c", "+7");
    drawThresh(2, "#2cd456", "+2");
    if (minY < 0) drawThresh(0, "#64748b", "0");

    // X-axis moving time ticks (every 2h for 8H, every 4h for 16H/24H)
    ctx.fillStyle = "#7c91ab";
    ctx.font = "10.5px -apple-system, sans-serif";
    ctx.textAlign = "center";
    const tickStepH = winHrs <= 8 ? 2 : 4;
    for (let h = 0; h <= winHrs; h += tickStepH) {
      const tMs = startWinMs + h * 3600_000;
      const x = padL + (h / winHrs) * plotW;
      ctx.fillText(fmtTime24(tMs), Math.min(W - 22, Math.max(padL + 14, x)), H - 8);
    }

    // Smooth curve connecting buckets
    const pts = series.map((p) => ({
      x: xOf(p.ts_ms),
      y: yOf(p.drift_bpm),
      color: p.drift_bpm >= 7 ? "#ff5e6c" : p.drift_bpm <= 2 ? "#2cd456" : "#f0b429",
      title: fmtTime24(p.ts_ms),
      detail: `${p.drift_bpm >= 0 ? "+" : ""}${p.drift_bpm.toFixed(1)} bpm (${p.quiet_hr.toFixed(0)} vs ${m.quiet_baseline_hr?.toFixed(0) ?? "--"} base · ${p.samples}ep)`,
      raw: p,
    }));
    state.rfCurvePoints = pts;

    if (pts.length >= 2) {
      ctx.strokeStyle = "#38bdf8";
      ctx.lineWidth = 2.2;
      ctx.beginPath();
      pts.forEach((p, idx) => {
        if (idx === 0) ctx.moveTo(p.x, p.y);
        else {
          const prev = pts[idx - 1];
          const gapMs = p.raw.ts_ms - prev.raw.ts_ms;
          if (gapMs > 3 * 3600_000) ctx.moveTo(p.x, p.y);
          else {
            const mx = (prev.x + p.x) / 2;
            ctx.quadraticCurveTo(prev.x, prev.y, mx, (prev.y + p.y) / 2);
            if (idx === pts.length - 1) ctx.lineTo(p.x, p.y);
          }
        }
      });
      ctx.lineTo(pts[pts.length - 1].x, pts[pts.length - 1].y);
      ctx.stroke();
    }

    // Vertical indicator line + highlight halo on selected data point
    if (state.rfSelectedIdx != null && pts[state.rfSelectedIdx]) {
      const sp = pts[state.rfSelectedIdx];
      ctx.save();
      ctx.setLineDash([3, 3]);
      ctx.strokeStyle = "rgba(234, 243, 255, 0.7)";
      ctx.lineWidth = 1.4;
      ctx.beginPath();
      ctx.moveTo(sp.x, padT);
      ctx.lineTo(sp.x, padT + plotH);
      ctx.stroke();
      ctx.restore();
    }

    // Dots
    pts.forEach((p, idx) => {
      const isSel = idx === state.rfSelectedIdx;
      if (isSel) {
        ctx.beginPath();
        ctx.arc(p.x, p.y, 8.5, 0, Math.PI * 2);
        ctx.fillStyle = "rgba(255, 255, 255, 0.22)";
        ctx.fill();
      }
      ctx.beginPath();
      ctx.arc(p.x, p.y, isSel ? 5.5 : 4, 0, Math.PI * 2);
      ctx.fillStyle = p.color;
      ctx.fill();
      ctx.strokeStyle = isSel ? "#ffffff" : "#04070c";
      ctx.lineWidth = isSel ? 2 : 1.4;
      ctx.stroke();
    });

    let winPeak = series[0];
    for (const p of series) {
      if (p.drift_bpm > winPeak.drift_bpm) winPeak = p;
    }
    const latestPt = series[series.length - 1];
    const peakStr = `${winPeak.drift_bpm >= 0 ? "+" : ""}${winPeak.drift_bpm.toFixed(1)} bpm @ ${fmtTime24(winPeak.ts_ms)}`;
    const latestStr = `${latestPt.drift_bpm >= 0 ? "+" : ""}${latestPt.drift_bpm.toFixed(1)} bpm @ ${fmtTime24(latestPt.ts_ms)}`;
    metaEl.innerHTML = `
      <span class="rf-curve-pill"><strong>Peak (${winHrs}H):</strong> ${peakStr}</span>
      <span class="rf-curve-pill"><strong>Latest:</strong> ${latestStr}</span>
      <span class="rf-curve-pill"><strong>Pts:</strong> ${series.length}</span>
    `;
  } else {
    // HRV (RMSSD) curve: show 24h intraday curve if >= 2 samples today, otherwise 14-day HRV trend
    const bio = r.biometrics || {};
    const dayPts = bio.hrv_series_day || [];
    const trendPts = bio.hrv_series_14d || [];
    const useIntraday = dayPts.length >= 2;
    const baseMs = bio.hrv_baseline_ms;

    titleEl.textContent = useIntraday
      ? "HRV (RMSSD) · 24h Curve"
      : "HRV (RMSSD) · 14-Day Trend & Records";
    subEl.textContent = useIntraday
      ? `${dayPts.length} timestamped HRV records on ${state.date}`
      : "Pixel Watch 3 logs overnight HRV via Health Connect (multi-point daytime HRV plots automatically if synced)";

    const srcList = useIntraday
      ? dayPts.map((p) => ({ label: p.time, val: p.rmssd_ms, detail: `${p.rmssd_ms.toFixed(1)} ms (${p.source || "Health Connect"})` }))
      : trendPts.map((p) => ({ label: p.date.slice(5), val: p.rmssd_ms, detail: `${p.rmssd_ms.toFixed(1)} ms · ${p.samples} sample${p.samples === 1 ? "" : "s"}` }));

    if (!srcList.length) {
      ctx.fillStyle = "#7a8da6";
      ctx.font = "13px -apple-system, sans-serif";
      ctx.textAlign = "center";
      ctx.fillText("No HRV (RMSSD) records synced yet.", W / 2, H / 2);
      metaEl.innerHTML = `<span class="rf-curve-pill">Run HungSleep Sync on your phone to pull Health Connect HRV</span>`;
      return;
    }

    const vals = srcList.map((p) => p.val);
    const refBase = baseMs ?? 35;
    const minY = Math.max(0, Math.floor(Math.min(...vals, 20) - 5));
    const maxY = Math.ceil(Math.max(...vals, refBase + 10, 45) + 5);
    const yOf = (v) => padT + plotH - ((v - minY) / Math.max(1, maxY - minY)) * plotH;

    // Traffic-light bands (relative to baseline if available, else 25 / 35 ms heuristic)
    const greenCut = baseMs ? baseMs * 0.95 : 35;
    const redCut = baseMs ? baseMs * 0.85 : 25;
    const yGreen = Math.max(padT, Math.min(padT + plotH, yOf(greenCut)));
    const yRed = Math.max(padT, Math.min(padT + plotH, yOf(redCut)));

    ctx.fillStyle = "rgba(44, 212, 86, 0.09)";
    ctx.fillRect(padL, padT, plotW, Math.max(0, yGreen - padT));
    ctx.fillStyle = "rgba(240, 180, 41, 0.09)";
    ctx.fillRect(padL, yGreen, plotW, Math.max(0, yRed - yGreen));
    ctx.fillStyle = "rgba(255, 94, 108, 0.13)";
    ctx.fillRect(padL, yRed, plotW, Math.max(0, padT + plotH - yRed));

    const drawHrvLine = (val, color, lbl) => {
      const y = yOf(val);
      if (y < padT || y > padT + plotH) return;
      ctx.save();
      ctx.setLineDash([4, 4]);
      ctx.strokeStyle = color;
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(padL, y);
      ctx.lineTo(W - padR, y);
      ctx.stroke();
      ctx.restore();
      ctx.fillStyle = color;
      ctx.font = "600 10px -apple-system, sans-serif";
      ctx.textAlign = "right";
      ctx.fillText(lbl, padL - 6, y + 3);
    };
    drawHrvLine(greenCut, "#2cd456", `${Math.round(greenCut)}ms`);
    drawHrvLine(redCut, "#ff5e6c", `${Math.round(redCut)}ms`);

    const n = srcList.length;
    const pts = srcList.map((p, idx) => {
      const x = n === 1 ? padL + plotW / 2 : padL + (idx / (n - 1)) * plotW;
      const y = yOf(p.val);
      const col = p.val >= greenCut ? "#2cd456" : p.val <= redCut ? "#ff5e6c" : "#f0b429";
      return { x, y, color: col, title: p.label, detail: p.detail, val: p.val };
    });
    state.rfCurvePoints = pts;

    if (pts.length >= 2) {
      ctx.strokeStyle = "#2dd4bf";
      ctx.lineWidth = 2.4;
      ctx.beginPath();
      pts.forEach((p, i) => (i === 0 ? ctx.moveTo(p.x, p.y) : ctx.lineTo(p.x, p.y)));
      ctx.stroke();
    }

    if (state.rfSelectedIdx != null && pts[state.rfSelectedIdx]) {
      const sp = pts[state.rfSelectedIdx];
      ctx.save();
      ctx.setLineDash([3, 3]);
      ctx.strokeStyle = "rgba(234, 243, 255, 0.7)";
      ctx.lineWidth = 1.4;
      ctx.beginPath();
      ctx.moveTo(sp.x, padT);
      ctx.lineTo(sp.x, padT + plotH);
      ctx.stroke();
      ctx.restore();
    }

    ctx.font = "10.5px -apple-system, sans-serif";
    ctx.textAlign = "center";
    pts.forEach((p, i) => {
      const isSel = i === state.rfSelectedIdx;
      if (isSel) {
        ctx.beginPath();
        ctx.arc(p.x, p.y, 9, 0, Math.PI * 2);
        ctx.fillStyle = "rgba(255, 255, 255, 0.22)";
        ctx.fill();
      }
      ctx.beginPath();
      ctx.arc(p.x, p.y, isSel ? 6 : 5, 0, Math.PI * 2);
      ctx.fillStyle = p.color;
      ctx.fill();
      ctx.strokeStyle = isSel ? "#ffffff" : "#04070c";
      ctx.lineWidth = isSel ? 2 : 1.6;
      ctx.stroke();

      ctx.fillStyle = "#e2edf8";
      ctx.fillText(`${Math.round(p.val)}ms`, p.x, Math.max(padT + 10, p.y - 9));
      if (n <= 7 || i % Math.ceil(n / 6) === 0 || i === n - 1) {
        ctx.fillStyle = "#7c91ab";
        ctx.fillText(p.title, p.x, H - 8);
      }
    });

    const recListHtml = dayPts.length
      ? dayPts.map((p) => `<span class="rf-curve-pill"><strong>${p.time}:</strong> ${p.rmssd_ms.toFixed(0)} ms</span>`).join("")
      : `<span class="rf-curve-pill">No HRV record yet on ${state.date}</span>`;
    const baseHtml = baseMs != null
      ? `<span class="rf-curve-pill"><strong>14d Base:</strong> ${baseMs.toFixed(0)} ms</span>`
      : `<span class="rf-curve-pill"><strong>Baseline:</strong> building (needs 3+ nights)</span>`;
    metaEl.innerHTML = `${recListHtml}${baseHtml}`;
  }
}

/* ---------- 1. AutoSleep Swipeable Weekday Concentric Mini-Rings ---------- */
let suppressStripClickUntil = 0;

function renderWeekStrip(summary) {
  const el = document.getElementById("weekStrip");
  if (!summary || !summary.days) return;
  const today = currentSleepDateStr(state.nightHour);

  const itemsHtml = summary.days.map((day) => {
    const rawPct = day.total_rest_min / state.sleepGoalMin;
    const totalPct = Math.min(1, rawPct);
    const napPct = Math.min(1, day.nap_min / 120);
    const outerColor = goalColor(rawPct);
    const rOut = 15;
    const rIn = 9.5;
    const cOut = 2 * Math.PI * rOut;
    const cIn = 2 * Math.PI * rIn;
    const isActive = day.date === state.date;
    const isToday = day.date === today;

    return `
      <button class="day-ring-btn ${isActive ? "active" : ""}" data-date="${day.date}" type="button">
        <span class="day-ring-label">
          ${fmtWeekday(day.date)}
          <span class="day-ring-num">${fmtDayNum(day.date)}</span>
          ${isToday ? '<i class="day-ring-today-dot" title="Today"></i>' : ""}
        </span>
        <svg width="40" height="40" viewBox="0 0 40 40">
          <circle cx="20" cy="20" r="${rOut}" fill="none" stroke="#1b2634" stroke-width="4.2" />
          <circle cx="20" cy="20" r="${rOut}" fill="none" stroke="${outerColor}" stroke-width="4.2"
            stroke-linecap="round"
            stroke-dasharray="${cOut}"
            stroke-dashoffset="${cOut * (1 - totalPct)}"
            transform="rotate(-90 20 20)" />
          <circle cx="20" cy="20" r="${rIn}" fill="none" stroke="#182230" stroke-width="3.6" />
          <circle cx="20" cy="20" r="${rIn}" fill="none" stroke="${day.nap_min > 0 ? "#2dd4bf" : outerColor}" stroke-width="3.6"
            stroke-linecap="round"
            stroke-dasharray="${cIn}"
            stroke-dashoffset="${cIn * (1 - (day.nap_min > 0 ? Math.max(0.2, napPct) : totalPct * 0.7))}"
            transform="rotate(-90 20 20)" />
        </svg>
        <span class="day-ring-hours">${day.total_rest_min > 0 ? (day.total_rest_min / 60).toFixed(1) + "h" : "--"}</span>
      </button>
    `;
  }).join("");

  el.innerHTML = `<div class="week-strip-track">${itemsHtml}</div>`;

  el.querySelectorAll(".day-ring-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      if (Date.now() < suppressStripClickUntil) return;
      selectDate(btn.dataset.date);
    });
  });

  updateDayNavButtons();
  requestAnimationFrame(() => {
    centerActiveDayInStrip(state.stripScrolledOnce);
    state.stripScrolledOnce = true;
  });
}

function setupDaySwipeNavigation() {
  const strip = document.getElementById("weekStrip");
  const clockPanel = document.querySelector(".clock-panel");
  const prevBtn = document.getElementById("btnPrevDay");
  const nextBtn = document.getElementById("btnNextDay");

  if (prevBtn) {
    prevBtn.addEventListener("click", () => selectDate(shiftDateStr(state.date, -1)));
  }
  if (nextBtn) {
    nextBtn.addEventListener("click", () => selectDate(shiftDateStr(state.date, 1)));
  }

  // Interactive horizontal swipe / drag on the weekday strip (touch + mouse)
  if (strip) {
    let startX = 0;
    let startY = 0;
    let lastDx = 0;
    let dragging = false;
    let horizontalLocked = false;
    let activePointerId = null;

    const getTrack = () => strip.querySelector(".week-strip-track");

    const onStart = (clientX, clientY) => {
      startX = clientX;
      startY = clientY;
      lastDx = 0;
      dragging = true;
      horizontalLocked = false;
    };

    const onMove = (clientX, clientY, preventDefaultFn) => {
      if (!dragging) return;
      const dx = clientX - startX;
      const dy = clientY - startY;
      if (!horizontalLocked) {
        if (Math.abs(dy) > 10 && Math.abs(dy) > Math.abs(dx)) {
          dragging = false;
          return;
        }
        if (Math.abs(dx) > 8) {
          horizontalLocked = true;
          strip.classList.add("dragging");
        }
      }
      if (horizontalLocked) {
        if (preventDefaultFn) preventDefaultFn();
        lastDx = dx;
        const track = getTrack();
        if (track) {
          // Gentle resistance when swiping left past today
          const atToday = state.date >= currentSleepDateStr(state.nightHour);
          const visualDx = atToday && dx < 0 ? dx * 0.25 : dx;
          track.style.transform = `translateX(${visualDx}px)`;
        }
      }
    };

    const onEnd = () => {
      if (!dragging) return;
      dragging = false;
      strip.classList.remove("dragging");
      const track = getTrack();
      if (track) track.style.transform = "";

      if (horizontalLocked && Math.abs(lastDx) >= 24) {
        suppressStripClickUntil = Date.now() + 300;
        const firstBtn = strip.querySelector(".day-ring-btn");
        const slotW = firstBtn ? firstBtn.offsetWidth + 8 : 66;
        const steps = Math.max(1, Math.min(7, Math.round(Math.abs(lastDx) / slotW)));
        // Swipe right (dx > 0) -> earlier days; Swipe left (dx < 0) -> later days
        const delta = lastDx > 0 ? -steps : steps;
        selectDate(shiftDateStr(state.date, delta));
      }
      horizontalLocked = false;
      lastDx = 0;
    };

    strip.addEventListener("touchstart", (ev) => {
      if (ev.touches.length !== 1) return;
      onStart(ev.touches[0].clientX, ev.touches[0].clientY);
    }, { passive: true });
    strip.addEventListener("touchmove", (ev) => {
      if (!dragging || ev.touches.length !== 1) return;
      onMove(ev.touches[0].clientX, ev.touches[0].clientY, () => ev.preventDefault());
    }, { passive: false });
    strip.addEventListener("touchend", onEnd, { passive: true });
    strip.addEventListener("touchcancel", onEnd, { passive: true });

    // Desktop mouse drag on the weekday strip
    strip.addEventListener("pointerdown", (ev) => {
      if (ev.pointerType !== "mouse" || ev.button !== 0) return;
      activePointerId = ev.pointerId;
      onStart(ev.clientX, ev.clientY);
    });
    window.addEventListener("pointermove", (ev) => {
      if (activePointerId !== ev.pointerId) return;
      onMove(ev.clientX, ev.clientY);
    });
    window.addEventListener("pointerup", (ev) => {
      if (activePointerId !== ev.pointerId) return;
      activePointerId = null;
      onEnd();
    });
  }

  // Also allow swiping left/right directly on the main Sleep Clock card
  if (clockPanel) {
    let sx = 0, sy = 0, tracking = false;
    clockPanel.addEventListener("touchstart", (ev) => {
      if (ev.touches.length !== 1) return;
      sx = ev.touches[0].clientX;
      sy = ev.touches[0].clientY;
      tracking = true;
    }, { passive: true });
    clockPanel.addEventListener("touchend", (ev) => {
      if (!tracking || !ev.changedTouches.length) return;
      tracking = false;
      const dx = ev.changedTouches[0].clientX - sx;
      const dy = ev.changedTouches[0].clientY - sy;
      if (Math.abs(dx) >= 52 && Math.abs(dx) > Math.abs(dy) * 1.4) {
        selectDate(shiftDateStr(state.date, dx > 0 ? -1 : 1));
      }
    }, { passive: true });
  }

  // Desktop keyboard left/right arrows when not typing in an input
  window.addEventListener("keydown", (ev) => {
    const tag = (ev.target && ev.target.tagName) || "";
    if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") return;
    if (ev.key === "ArrowLeft") {
      ev.preventDefault();
      selectDate(shiftDateStr(state.date, -1));
    } else if (ev.key === "ArrowRight") {
      ev.preventDefault();
      selectDate(shiftDateStr(state.date, 1));
    }
  });
}

/* ---------- 2. AutoSleep Circular 12h / 24h Sleep Clock Dial ---------- */
function renderClockDial(d) {
  const canvas = document.getElementById("clockCanvas");
  const ctx = canvas.getContext("2d");
  const W = canvas.width;
  const H = canvas.height;
  const cx = W / 2;
  const cy = H / 2;
  ctx.clearRect(0, 0, W, H);

  const outerR = W * 0.43;
  const trackWidth = 47;
  const hoursInDial = state.clockMode; // 24 or 12

  const angleForMs = (tsMs) => {
    const dt = new Date(tsMs);
    const hrs = dt.getHours() + dt.getMinutes() / 60 + dt.getSeconds() / 3600;
    const frac = (hrs % hoursInDial) / hoursInDial;
    return -Math.PI / 2 + frac * Math.PI * 2;
  };

  // Pure OLED clock face background
  ctx.beginPath();
  ctx.arc(cx, cy, outerR + trackWidth / 2 + 6, 0, Math.PI * 2);
  ctx.fillStyle = "#030508";
  ctx.fill();

  // Outer dial track ring
  ctx.beginPath();
  ctx.arc(cx, cy, outerR, 0, Math.PI * 2);
  ctx.strokeStyle = "#171f2a";
  ctx.lineWidth = trackWidth;
  ctx.stroke();

  // Off-wrist markers on track
  const epochs = d.epochs || [];
  for (const e of epochs) {
    if (!e.on_body) {
      const a1 = angleForMs(e.ts_start_ms);
      const a2 = angleForMs(e.ts_end_ms);
      ctx.beginPath();
      ctx.arc(cx, cy, outerR, a1, a2);
      ctx.strokeStyle = "rgba(255, 94, 108, 0.35)";
      ctx.lineWidth = 11;
      ctx.stroke();
    }
  }

  // Draw sleep & nap arcs around the clock dial
  for (const b of d.bouts) {
    if (b.status === "rejected") continue;
    let a1 = angleForMs(b.ts_start_ms);
    let a2 = angleForMs(b.ts_end_ms);
    if (a2 <= a1) a2 += Math.PI * 2;

    // Subtle outer glow
    ctx.beginPath();
    ctx.arc(cx, cy, outerR, a1, a2);
    if (b.kind === "main_sleep") {
      ctx.strokeStyle = "#2cd456";
    } else if (b.status === "candidate") {
      ctx.strokeStyle = "#f0b429";
    } else {
      ctx.strokeStyle = "#2dd4bf";
    }
    ctx.lineWidth = trackWidth - 7;
    ctx.lineCap = "round";
    ctx.stroke();
    ctx.lineCap = "butt";

    // Overlay in-bout awake notches in muted gray (AutoSleep detail!)
    for (const e of epochs) {
      if (e.ts_start_ms >= b.ts_start_ms && e.ts_end_ms <= b.ts_end_ms && e.stage === "awake") {
        const ea1 = angleForMs(e.ts_start_ms);
        const ea2 = angleForMs(e.ts_end_ms);
        ctx.beginPath();
        ctx.arc(cx, cy, outerR, ea1, ea2);
        ctx.strokeStyle = "#6c7682";
        ctx.lineWidth = trackWidth - 11;
        ctx.stroke();
      }
    }
  }

  // Crisp inner white rim + tick marks + hour numbers
  const rimR = outerR - trackWidth / 2 - 4;
  ctx.beginPath();
  ctx.arc(cx, cy, rimR, 0, Math.PI * 2);
  ctx.strokeStyle = "rgba(255, 255, 255, 0.2)";
  ctx.lineWidth = 1.5;
  ctx.stroke();

  const totalTicks = hoursInDial === 24 ? 48 : 60;
  for (let i = 0; i < totalTicks; i++) {
    const a = -Math.PI / 2 + (i / totalTicks) * Math.PI * 2;
    const isMajor = hoursInDial === 24 ? i % 2 === 0 : i % 5 === 0;
    const r1 = rimR - 2;
    const r2 = rimR - (isMajor ? 12 : 6);
    ctx.beginPath();
    ctx.moveTo(cx + Math.cos(a) * r1, cy + Math.sin(a) * r1);
    ctx.lineTo(cx + Math.cos(a) * r2, cy + Math.sin(a) * r2);
    ctx.strokeStyle = isMajor ? "rgba(255, 255, 255, 0.55)" : "rgba(255, 255, 255, 0.22)";
    ctx.lineWidth = isMajor ? 2 : 1;
    ctx.stroke();
  }

  // Hour labels around inside of rim
  ctx.fillStyle = "#b9c7da";
  ctx.textAlign = "center";
  ctx.textBaseline = "middle";
  const labelR = rimR - 28;
  const step = hoursInDial === 24 ? 2 : 1;
  for (let h = 0; h < hoursInDial; h += step) {
    const a = -Math.PI / 2 + (h / hoursInDial) * Math.PI * 2;
    const isCardinal = h % (hoursInDial / 4) === 0;
    ctx.font = isCardinal ? "700 20px -apple-system, sans-serif" : "600 15px -apple-system, sans-serif";
    ctx.fillStyle = isCardinal ? "#ffffff" : "#8e9fb4";
    const text = hoursInDial === 12 ? (h === 0 ? "12" : String(h)) : String(h).padStart(2, "0");
    ctx.fillText(text, cx + Math.cos(a) * labelR, cy + Math.sin(a) * labelR);
  }

  // 4 AutoSleep Diamond Inner Ring Gauges (+15% expanded)
  const gaugeDist = W * 0.182;
  const gaugeR = W * 0.10925;
  const st = d.stages || { deep_min: 0, core_min: 0, light_min: 0 };

  let gauges;
  if (state.innerMode === "rest") {
    document.getElementById("innerModeHint").textContent = "Center ↻: Rest & Naps";
    gauges = [
      {
        x: cx, y: cy - gaugeDist,
        val: fmtColon(d.totals.total_rest_min),
        label: "Total",
        pct: Math.min(1, d.totals.total_rest_min / state.sleepGoalMin),
        color: goalColor(d.totals.total_rest_min / state.sleepGoalMin),
        badge: "☾",
      },
      {
        x: cx - gaugeDist, y: cy,
        val: fmtColon(d.totals.nap_min),
        label: `${d.totals.nap_count} Nap${d.totals.nap_count === 1 ? "" : "s"}`,
        pct: Math.min(1, d.totals.nap_min / 90),
        color: d.totals.nap_min > 0 ? "#2dd4bf" : "#445468",
        badge: "☀",
      },
      {
        x: cx + gaugeDist, y: cy,
        val: fmtColon(d.totals.main_sleep_min),
        label: "Main",
        pct: Math.min(1, d.totals.main_sleep_min / state.sleepGoalMin),
        color: "#2cd456",
        badge: "Z",
      },
      {
        x: cx, y: cy + gaugeDist,
        val: d.totals.avg_sleep_hr != null ? String(Math.round(d.totals.avg_sleep_hr)) : "--",
        label: "bpm",
        pct: d.totals.avg_sleep_hr != null ? Math.min(1, Math.max(0.25, 1 - (d.totals.avg_sleep_hr - 40) / 60)) : 0,
        color: "#3898ff",
        badge: "♥",
      },
    ];
  } else {
    document.getElementById("innerModeHint").textContent = "Center ↻: Estimated Stages";
    gauges = [
      {
        x: cx, y: cy - gaugeDist,
        val: fmtColon(d.totals.total_rest_min),
        label: "Sleep",
        pct: Math.min(1, d.totals.total_rest_min / state.sleepGoalMin),
        color: goalColor(d.totals.total_rest_min / state.sleepGoalMin),
        badge: "☾",
      },
      {
        x: cx - gaugeDist, y: cy,
        val: fmtColon(st.rem_min || 0),
        label: "REM",
        pct: Math.min(1, (st.rem_min || 0) / 100),
        color: "#38bdf8",
        badge: "R",
      },
      {
        x: cx + gaugeDist, y: cy,
        val: fmtColon(st.deep_min),
        label: "Deep",
        pct: Math.min(1, st.deep_min / 120),
        color: "#2cd456",
        badge: "D",
      },
      {
        x: cx, y: cy + gaugeDist,
        val: d.totals.min_sleep_hr != null ? String(Math.round(d.totals.min_sleep_hr)) : "--",
        label: "min bpm",
        pct: d.totals.min_sleep_hr != null ? 0.78 : 0,
        color: "#3898ff",
        badge: "♥",
      },
    ];
  }

  for (const g of gauges) {
    drawInnerGauge(ctx, g.x, g.y, gaugeR, g.val, g.label, g.pct, g.color, g.badge);
  }
}

function drawInnerGauge(ctx, x, y, r, valueText, labelText, pct, color, badge) {
  // Light center circle (signature AutoSleep high-contrast pill!)
  ctx.beginPath();
  ctx.arc(x, y, r - 13, 0, Math.PI * 2);
  ctx.fillStyle = "#e8eef5";
  ctx.fill();

  // Outer gauge background ring
  ctx.beginPath();
  ctx.arc(x, y, r, 0, Math.PI * 2);
  ctx.strokeStyle = "#1d2735";
  ctx.lineWidth = 20;
  ctx.stroke();

  // Colored progress arc
  if (pct > 0) {
    ctx.beginPath();
    ctx.arc(x, y, r, -Math.PI / 2, -Math.PI / 2 + pct * Math.PI * 2);
    ctx.strokeStyle = color;
    ctx.lineWidth = 20;
    ctx.lineCap = "round";
    ctx.stroke();
    ctx.lineCap = "butt";
  }

  // Value + label inside light circle
  ctx.fillStyle = "#0a0f16";
  ctx.textAlign = "center";
  ctx.textBaseline = "middle";
  ctx.font = "800 36px -apple-system, sans-serif";
  ctx.fillText(valueText, x, y - 10);
  ctx.font = "700 17px -apple-system, sans-serif";
  ctx.fillStyle = "#334155";
  ctx.fillText(labelText, x, y + 22);

  // Small icon badge on ring top
  ctx.fillStyle = "#05090e";
  ctx.font = "800 15px -apple-system, sans-serif";
  ctx.fillText(badge, x, y - r);
}

/* ---------- 3. Watch-style Stepped Sleep Stages Hypnogram ---------- */
function renderHypnogram(d) {
  const canvas = document.getElementById("hypnoCanvas");
  const ctx = canvas.getContext("2d");
  const W = canvas.width;
  const H = canvas.height;
  ctx.clearRect(0, 0, W, H);

  const epochs = d.epochs || [];
  const padL = 16;
  const padR = 16;
  const padT = 16;
  const padB = 26;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;

  const rowH = plotH / 4;
  const rowY = {
    awake: padT + rowH * 0.15,
    rem: padT + rowH * 1.15,
    light: padT + rowH * 2.15,
    core: padT + rowH * 2.15,
    deep: padT + rowH * 3.15,
  };
  const colors = {
    awake: "#ff5e6c",
    rem: "#38bdf8",
    light: "#60a5fa",
    core: "#60a5fa",
    deep: "#6366f1",
  };

  // Horizontal subtle guide bands
  ctx.strokeStyle = "rgba(130, 147, 168, 0.12)";
  ctx.lineWidth = 1;
  for (let r = 0; r <= 4; r++) {
    const y = padT + r * rowH;
    ctx.beginPath();
    ctx.moveTo(padL, y);
    ctx.lineTo(W - padR, y);
    ctx.stroke();
  }

  // Time labels across the 24h attribution window (starts at night_hour)
  ctx.fillStyle = "#7a8da6";
  ctx.font = "11px -apple-system, sans-serif";
  const startH = d.night_hour ?? 0;
  for (let h = 0; h <= 24; h += 4) {
    const x = padL + (h / 24) * plotW;
    const dispH = (startH + h) % 24;
    ctx.fillText(`${String(dispH).padStart(2, "0")}:00`, Math.min(W - 36, x), H - 7);
  }

  if (!epochs.length) {
    ctx.fillStyle = "#7a8da6";
    ctx.font = "12.5px -apple-system, sans-serif";
    ctx.fillText("Load demo or sync watch to render 24h sleep & nap stages", padL + 12, H / 2);
    return;
  }

  const daySpan = d.day_end_ms - d.day_start_ms;
  const activeBouts = (d.bouts || []).filter((b) => b.status !== "rejected");

  // Highlight nap intervals softly so daytime naps pop out
  for (const b of activeBouts) {
    if (b.kind === "nap") {
      const x1 = padL + ((b.ts_start_ms - d.day_start_ms) / daySpan) * plotW;
      const x2 = padL + ((b.ts_end_ms - d.day_start_ms) / daySpan) * plotW;
      ctx.fillStyle = "rgba(45, 212, 191, 0.12)";
      ctx.fillRect(x1, padT, Math.max(3, x2 - x1), plotH);
    }
  }

  // Draw stepped bars only inside active sleep/nap bouts (keeps hypnogram crisp like WatchOS)
  let prevX = null;
  let prevY = null;
  for (const e of epochs) {
    const inBout = activeBouts.some((b) => e.ts_start_ms >= b.ts_start_ms && e.ts_end_ms <= b.ts_end_ms);
    if (!inBout) {
      prevX = null;
      prevY = null;
      continue;
    }
    const stage = e.stage || "core";
    const x1 = padL + ((e.ts_start_ms - d.day_start_ms) / daySpan) * plotW;
    const x2 = padL + ((e.ts_end_ms - d.day_start_ms) / daySpan) * plotW;
    const y = rowY[stage] ?? rowY.core;
    const h = rowH * 0.7;

    if (prevX != null && prevY != null && Math.abs(x1 - prevX) < 6 && prevY !== y) {
      ctx.strokeStyle = "rgba(120, 175, 255, 0.32)";
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(x1, prevY + h / 2);
      ctx.lineTo(x1, y + h / 2);
      ctx.stroke();
    }

    ctx.fillStyle = colors[stage] || colors.core;
    ctx.fillRect(x1, y, Math.max(1.5, x2 - x1 + 0.5), h);
    prevX = x2;
    prevY = y;
  }
}

/* ---------- 4. AutoSleep Session Cards ---------- */
function renderSessions(bouts, clearMindWakes = []) {
  const el = document.getElementById("boutsList");
  if (!bouts || bouts.length === 0) {
    el.innerHTML = `<div class="empty-box">No sleep or nap bouts detected for ${state.date}.</div>`;
    return;
  }

  const timelineItems = [
    ...bouts.map((b) => ({ type: "bout", ts: b.ts_start_ms, data: b })),
    ...(clearMindWakes || []).map((w) => ({ type: "wake", ts: w.ts_start_ms, data: w })),
  ].sort((a, b) => a.ts - b.ts);

  el.innerHTML = timelineItems.map((item) => {
    if (item.type === "wake") {
      const w = item.data;
      const hrStr = w.avg_hr != null ? ` · ${w.avg_hr} bpm` : "";
      return `
        <div class="wake-card">
          <div><strong>&#129504; Clear-Mind Wake</strong> · ${fmtTime12(w.ts_start_ms)} &ndash; ${fmtTime12(w.ts_end_ms)}</div>
          <div>${fmtShort(w.duration_min)}${hrStr}</div>
        </div>
      `;
    }
    const b = item.data;
    const barClass =
      b.status === "rejected" ? "rejected" :
      b.kind === "main_sleep" ? "" :
      b.status === "candidate" ? "candidate" : "nap";
    const kindText = b.kind === "main_sleep" ? "Asleep" : (b.status === "candidate" ? "Candidate Nap" : "Nap");
    const effText = b.efficiency_pct != null ? ` · ${b.efficiency_pct}% eff` : "";
    const hrText = b.avg_hr != null ? ` · ${b.avg_hr} bpm` : "";
    const hrvText = b.avg_hrv_rmssd_ms != null ? ` · HRV ${Math.round(b.avg_hrv_rmssd_ms)}ms` : "";
    const covText = b.coverage_pct != null
      ? ` · <span class="cov-chip ${b.coverage_pct >= 80 ? "ok" : "warn"}">${b.coverage_pct}% cov</span>`
      : "";
    const noteText = b.note ? ` · "${b.note}"` : "";

    return `
      <div class="session-card ${b.status === "rejected" ? "rejected" : ""}">
        <div class="session-left">
          <div class="session-bar ${barClass}"></div>
          <div>
            <div class="session-time">${fmtTime12(b.ts_start_ms)} &ndash; ${fmtTime12(b.ts_end_ms)}</div>
            <div class="session-meta">${kindText} ${fmtHM(b.duration_min)}${effText}${hrText}${hrvText}${covText}${noteText}</div>
          </div>
        </div>
        <div class="session-actions">
          ${b.status !== "confirmed" ? `<button class="act-btn act-ok" data-act="confirm" data-key="${b.bout_key}">Confirm</button>` : ""}
          <button class="act-btn" data-act="flip" data-key="${b.bout_key}">${b.kind === "nap" ? "Main" : "Nap"}</button>
          ${b.status !== "rejected" ? `<button class="act-btn act-no" data-act="reject" data-key="${b.bout_key}">Reject</button>` : ""}
        </div>
      </div>
    `;
  }).join("");

  el.querySelectorAll("button[data-act]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      const key = btn.dataset.key;
      const act = btn.dataset.act;
      const bout = state.dayData.bouts.find((x) => x.bout_key === key);
      if (!bout) return;
      const nextKind = act === "flip" ? (bout.kind === "nap" ? "main_sleep" : "nap") : bout.kind;
      const nextStatus = act === "reject" ? "rejected" : "confirmed";
      await fetchJson("/api/bouts/review", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          bout_key: bout.bout_key,
          ts_start_ms: bout.ts_start_ms,
          ts_end_ms: bout.ts_end_ms,
          kind: nextKind,
          status: nextStatus,
          note: bout.note || "",
        }),
      });
      await refreshAll();
    });
  });
}

/* ---------- 5. Bottom 24h HR & Motion Strip ---------- */
function renderTimelineStrip(d) {
  const canvas = document.getElementById("timelineCanvas");
  const ctx = canvas.getContext("2d");
  const W = canvas.width;
  const H = canvas.height;
  ctx.clearRect(0, 0, W, H);

  const padL = 42, padR = 14, padT = 14, padB = 26;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;
  const dayStart = d.day_start_ms;
  const daySpan = d.day_end_ms - dayStart;
  const xOf = (ts) => padL + ((ts - dayStart) / daySpan) * plotW;
  const yOfHr = (bpm) => padT + plotH - ((Math.max(40, Math.min(125, bpm)) - 40) / 85) * plotH;

  ctx.strokeStyle = "rgba(130, 147, 168, 0.12)";
  ctx.fillStyle = "#7a8da6";
  ctx.font = "10.5px -apple-system, sans-serif";
  const startH = d.night_hour ?? 0;
  for (let hr = 0; hr <= 24; hr += 2) {
    const x = padL + (hr / 24) * plotW;
    ctx.beginPath();
    ctx.moveTo(x, padT);
    ctx.lineTo(x, padT + plotH);
    ctx.stroke();
    const dispH = (startH + hr) % 24;
    ctx.fillText(`${String(dispH).padStart(2, "0")}:00`, x - 12, H - 8);
  }
  for (const tick of [50, 75, 100]) {
    ctx.fillText(String(tick), 8, yOfHr(tick) + 3);
  }

  for (const b of d.bouts || []) {
    if (b.status === "rejected") continue;
    const x1 = xOf(b.ts_start_ms);
    const x2 = xOf(b.ts_end_ms);
    ctx.fillStyle =
      b.kind === "main_sleep" ? "rgba(44, 212, 86, 0.18)" :
      b.status === "candidate" ? "rgba(240, 180, 41, 0.2)" : "rgba(45, 212, 191, 0.2)";
    ctx.fillRect(x1, padT, Math.max(2, x2 - x1), plotH);
  }

  const epochs = d.epochs || [];
  for (const e of epochs) {
    const x = xOf(e.ts_start_ms);
    if (!e.on_body) {
      ctx.fillStyle = "rgba(255, 94, 108, 0.5)";
      ctx.fillRect(x, 4, 2, 6);
      continue;
    }
    const bh = Math.min(plotH * 0.35, (e.enmo_mg / 120) * (plotH * 0.35));
    ctx.fillStyle = "rgba(130, 147, 168, 0.32)";
    ctx.fillRect(x, padT + plotH - bh, 1.4, bh);
  }

  ctx.strokeStyle = "#3898ff";
  ctx.lineWidth = 1.6;
  ctx.beginPath();
  let down = false, lastTs = 0;
  for (const e of epochs) {
    if (!e.on_body || e.hr_mean == null) { down = false; continue; }
    const x = xOf(e.ts_start_ms);
    const y = yOfHr(e.hr_mean);
    if (!down || e.ts_start_ms - lastTs > 180_000) { ctx.moveTo(x, y); down = true; }
    else ctx.lineTo(x, y);
    lastTs = e.ts_start_ms;
  }
  ctx.stroke();
}

function renderRawSessions(sessions) {
  const el = document.getElementById("rawSessionsList");
  if (!sessions.length) {
    el.innerHTML = `<div class="empty-box small">No raw 25 Hz files uploaded yet.</div>`;
    return;
  }
  el.innerHTML = sessions.map((s) => `
    <div class="raw-row">
      <div>
        <strong>${s.filename}</strong>
        <div class="panel-sub">${(s.size_bytes / 1024).toFixed(1)} KB · ${fmtTime24(s.uploaded_at_ms)}</div>
      </div>
      <a class="act-btn" href="/api/export/raw/${s.id}">.gz</a>
    </div>
  `).join("");
}

/* ---------- Tooltips for Clock Dial & 24h Strip ---------- */
function findNearestEpoch(targetTs) {
  const arr = state.dayData?.epochs || [];
  if (!arr.length) return null;
  let lo = 0, hi = arr.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (arr[mid].ts_start_ms < targetTs) lo = mid + 1;
    else hi = mid;
  }
  const e = arr[lo];
  return e && Math.abs(e.ts_start_ms - targetTs) <= 180_000 ? e : null;
}

function setupInteractions() {
  const clockCanvas = document.getElementById("clockCanvas");
  const clockTip = document.getElementById("clockTooltip");
  clockCanvas.addEventListener("mousemove", (ev) => {
    const d = state.dayData;
    if (!d || !d.epochs?.length) {
      clockTip.classList.add("hidden");
      return;
    }
    const rect = clockCanvas.getBoundingClientRect();
    const dx = ev.clientX - rect.left - rect.width / 2;
    const dy = ev.clientY - rect.top - rect.height / 2;
    const dist = Math.hypot(dx, dy);
    const outerPx = rect.width * 0.43;
    if (Math.abs(dist - outerPx) > 42) {
      clockTip.classList.add("hidden");
      return;
    }
    let angle = Math.atan2(dy, dx) + Math.PI / 2;
    if (angle < 0) angle += Math.PI * 2;
    const nh = d.night_hour ?? 0;
    let e = null;
    if (state.clockMode === 24) {
      const hoverHour = (angle / (Math.PI * 2)) * 24;
      const offsetHours = nh === 0 ? hoverHour : ((hoverHour - nh + 24) % 24);
      e = findNearestEpoch(d.day_start_ms + offsetHours * 3600_000);
    } else {
      // In 12h mode, check both AM and PM candidates and pick the one with data (preferring sleep/most recent)
      const hover12 = (angle / (Math.PI * 2)) * 12;
      const cands = [hover12, hover12 + 12]
        .map((h) => {
          const offsetHours = nh === 0 ? h : ((h - nh + 24) % 24);
          return findNearestEpoch(d.day_start_ms + offsetHours * 3600_000);
        })
        .filter(Boolean);
      e = cands.find((x) => x.is_sleep_like) || cands[cands.length - 1] || null;
    }
    if (!e) { clockTip.classList.add("hidden"); return; }

    clockTip.innerHTML = `
      <div><strong>${fmtTime12(e.ts_start_ms)}</strong> · ${e.on_body ? (e.stage || "awake").toUpperCase() : "<span style='color:#ff5e6c'>OFF WRIST</span>"}</div>
      <div>HR: <strong>${e.hr_mean != null ? e.hr_mean + " bpm" : "--"}</strong></div>
      <div>ENMO: ${e.enmo_mg.toFixed(1)} mg · Angle: ${e.angle_z_deg.toFixed(0)}&deg;</div>
    `;
    clockTip.classList.remove("hidden");
    clockTip.style.left = `${Math.min(rect.width - 175, Math.max(8, ev.clientX - rect.left + 12))}px`;
    clockTip.style.top = `${Math.max(8, ev.clientY - rect.top - 52)}px`;
  });
  clockCanvas.addEventListener("mouseleave", () => clockTip.classList.add("hidden"));

  const tlCanvas = document.getElementById("timelineCanvas");
  const tlTip = document.getElementById("timelineTooltip");
  tlCanvas.addEventListener("mousemove", (ev) => {
    const d = state.dayData;
    if (!d || !d.epochs?.length) { tlTip.classList.add("hidden"); return; }
    const rect = tlCanvas.getBoundingClientRect();
    const mx = (ev.clientX - rect.left) * (tlCanvas.width / rect.width);
    const padL = 42, padR = 14;
    if (mx < padL || mx > tlCanvas.width - padR) { tlTip.classList.add("hidden"); return; }
    const frac = (mx - padL) / (tlCanvas.width - padL - padR);
    const e = findNearestEpoch(d.day_start_ms + frac * (d.day_end_ms - d.day_start_ms));
    if (!e) { tlTip.classList.add("hidden"); return; }

    tlTip.innerHTML = `
      <div><strong>${fmtTime24(e.ts_start_ms)}</strong> · ${e.on_body ? (e.stage || "awake") : "<span style='color:#ff5e6c'>Off Wrist</span>"}</div>
      <div>HR: <strong>${e.hr_mean != null ? e.hr_mean + " bpm" : "--"}</strong></div>
      <div>ENMO: ${e.enmo_mg.toFixed(1)} mg · Angle: ${e.angle_z_deg.toFixed(0)}&deg;</div>
    `;
    tlTip.classList.remove("hidden");
    tlTip.style.left = `${Math.min(rect.width - 180, Math.max(8, ev.clientX - rect.left + 10))}px`;
    tlTip.style.top = `10px`;
  });
  tlCanvas.addEventListener("mouseleave", () => tlTip.classList.add("hidden"));

  // Interactive tap/hover on Readiness Curve Sub-Panel
  const driftTile = document.getElementById("rfDriftTile");
  const hrvChip = document.getElementById("hcHrvChip");
  const btnCurveDrift = document.getElementById("btnCurveDrift");
  const btnCurveHrv = document.getElementById("btnCurveHrv");
  const btnCloseCurve = document.getElementById("btnCloseCurve");
  if (driftTile) driftTile.addEventListener("click", () => toggleReadinessCurve("drift"));
  if (hrvChip) hrvChip.addEventListener("click", () => toggleReadinessCurve("hrv"));
  if (btnCurveDrift) btnCurveDrift.addEventListener("click", () => { state.rfCurveMode = "drift"; state.rfSelectedIdx = null; updateCurveHighlight(); renderReadinessCurve(); });
  if (btnCurveHrv) btnCurveHrv.addEventListener("click", () => { state.rfCurveMode = "hrv"; state.rfSelectedIdx = null; updateCurveHighlight(); renderReadinessCurve(); });
  document.querySelectorAll("#driftRangeGroup .range-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      state.driftWindowHours = Number(btn.dataset.hours) || 8;
      state.rfSelectedIdx = null;
      updateCurveHighlight();
      if (state.rfCurveMode === "drift") renderReadinessCurve();
    });
  });
  if (btnCloseCurve) btnCloseCurve.addEventListener("click", () => {
    state.rfCurveMode = null;
    state.rfSelectedIdx = null;
    document.getElementById("rfCurveDrawer")?.classList.add("hidden");
    updateCurveHighlight();
  });

  const rfCanvas = document.getElementById("rfCurveCanvas");
  const rfSel = document.getElementById("rfCurveSelected");
  if (rfCanvas && rfSel) {
    const showPointAt = (clientX) => {
      const pts = state.rfCurvePoints || [];
      if (!pts.length) { state.rfSelectedIdx = null; rfSel.classList.add("hidden"); return; }
      const rect = rfCanvas.getBoundingClientRect();
      const mx = (clientX - rect.left) * (rfCanvas.width / rect.width);
      let bestIdx = 0, bestDist = Infinity;
      pts.forEach((p, idx) => {
        const dist = Math.abs(p.x - mx);
        if (dist < bestDist) { bestDist = dist; bestIdx = idx; }
      });
      if (bestDist > 52) {
        if (state.rfSelectedIdx != null) {
          state.rfSelectedIdx = null;
          rfSel.classList.add("hidden");
          renderReadinessCurve();
        }
        return;
      }
      const best = pts[bestIdx];
      rfSel.innerHTML = `<strong style="color:${best.color}">${best.title}</strong><span>${best.detail}</span>`;
      rfSel.classList.remove("hidden");
      if (state.rfSelectedIdx !== bestIdx) {
        state.rfSelectedIdx = bestIdx;
        renderReadinessCurve();
      }
    };
    rfCanvas.addEventListener("mousemove", (ev) => showPointAt(ev.clientX));
    rfCanvas.addEventListener("click", (ev) => showPointAt(ev.clientX));
    rfCanvas.addEventListener("touchstart", (ev) => {
      if (ev.touches.length === 1) showPointAt(ev.touches[0].clientX);
    }, { passive: true });
    rfCanvas.addEventListener("touchmove", (ev) => {
      if (ev.touches.length === 1) showPointAt(ev.touches[0].clientX);
    }, { passive: true });
    rfCanvas.addEventListener("mouseleave", () => {
      if (state.rfSelectedIdx != null) {
        state.rfSelectedIdx = null;
        rfSel.classList.add("hidden");
        renderReadinessCurve();
      }
    });
  }
}

function init() {
  const picker = document.getElementById("datePicker");
  picker.value = state.date;
  picker.max = currentSleepDateStr(state.nightHour);
  picker.addEventListener("change", () => {
    if (picker.value) selectDate(picker.value);
  });
  setupDaySwipeNavigation();

  const b12 = document.getElementById("btnMode12");
  const b24 = document.getElementById("btnMode24");
  b12.addEventListener("click", () => {
    state.clockMode = 12;
    b12.classList.add("active");
    b24.classList.remove("active");
    if (state.dayData) renderClockDial(state.dayData);
  });
  b24.addEventListener("click", () => {
    state.clockMode = 24;
    b24.classList.add("active");
    b12.classList.remove("active");
    if (state.dayData) renderClockDial(state.dayData);
  });

  document.getElementById("btnInnerMode").addEventListener("click", () => {
    state.innerMode = state.innerMode === "rest" ? "stages" : "rest";
    if (state.dayData) renderClockDial(state.dayData);
  });

  document.getElementById("btnToggleAdjust").addEventListener("click", (ev) => {
    const dr = document.getElementById("adjustDrawer");
    dr.classList.toggle("hidden");
    ev.currentTarget.classList.toggle("open", !dr.classList.contains("hidden"));
  });

  document.getElementById("btnToggleManual").addEventListener("click", (ev) => {
    const fm = document.getElementById("manualForm");
    fm.classList.toggle("hidden");
    ev.currentTarget.classList.toggle("open", !fm.classList.contains("hidden"));
  });

  document.getElementById("btnDemoSeed").addEventListener("click", async () => {
    await fetchJson(`/api/demo/seed?date=${state.date}&days=7`, { method: "POST" });
    await refreshAll();
  });
  document.getElementById("btnDemoClear").addEventListener("click", async () => {
    await fetchJson("/api/demo/clear", { method: "DELETE" });
    await refreshAll();
  });
  document.getElementById("btnExportCsv").addEventListener("click", () => {
    window.location.href = `/api/export/epochs.csv?date=${state.date}`;
  });

  // Remark panel modal
  const remarkModal = document.getElementById("remarkModal");
  const btnRemark = document.getElementById("btnRemark");
  const btnCloseRemark = document.getElementById("btnCloseRemark");
  const btnCopyChatId = document.getElementById("btnCopyChatId");
  const closeRemark = () => remarkModal && remarkModal.classList.add("hidden");
  if (btnRemark && remarkModal) {
    btnRemark.addEventListener("click", () => remarkModal.classList.remove("hidden"));
    if (btnCloseRemark) btnCloseRemark.addEventListener("click", closeRemark);
    remarkModal.addEventListener("click", (ev) => {
      if (ev.target === remarkModal) closeRemark();
    });
    window.addEventListener("keydown", (ev) => {
      if (ev.key === "Escape" && !remarkModal.classList.contains("hidden")) closeRemark();
    });
  }
  if (btnCopyChatId) {
    btnCopyChatId.addEventListener("click", async () => {
      const text = document.getElementById("remarkChatId")?.textContent?.trim() || "";
      if (!text) return;
      try {
        await navigator.clipboard.writeText(text);
        btnCopyChatId.textContent = "Copied ✓";
        setTimeout(() => { btnCopyChatId.textContent = "Copy"; }, 1800);
      } catch {
        btnCopyChatId.textContent = "Select & Copy";
        setTimeout(() => { btnCopyChatId.textContent = "Copy"; }, 1800);
      }
    });
  }

  const bindSlider = (id, labelId, key) => {
    const inp = document.getElementById(id);
    const lbl = document.getElementById(labelId);
    inp.addEventListener("input", () => { lbl.textContent = inp.value; state[key] = Number(inp.value); });
    inp.addEventListener("change", async () => { await persistSettings(); await refreshAll(); });
  };
  bindSlider("sliderMinNap", "valMinNap", "minNap");
  bindSlider("sliderEnmo", "valEnmo", "enmo");
  bindSlider("sliderHrDrop", "valHrDrop", "hrDrop");

  document.getElementById("selectGoal").addEventListener("change", async (ev) => {
    state.sleepGoalMin = Number(ev.target.value);
    await persistSettings();
    await refreshAll();
  });
  document.getElementById("selectNightHour").addEventListener("change", async (ev) => {
    state.nightHour = Number(ev.target.value);
    await persistSettings();
    await refreshAll();
  });

  document.getElementById("btnLightsOff").addEventListener("click", async () => {
    await fetchJson("/api/lights-off", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({}),
    });
    await refreshAll();
  });

  const saveJournalNow = async () => {
    const note = document.getElementById("journalNote").value;
    const dream = document.getElementById("dreamText").value;
    await fetchJson("/api/journal", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        date: state.date,
        tags: Array.from(state.journalTags),
        note,
        dream,
        dream_mood: state.dreamMood,
      }),
    });
    const hint = document.getElementById("journalSavedHint");
    hint.classList.remove("hidden");
    setTimeout(() => hint.classList.add("hidden"), 2000);
    await refreshAll();
  };
  document.querySelectorAll("#journalTags .tag-chip").forEach((btn) => {
    btn.addEventListener("click", async () => {
      const tag = btn.dataset.tag;
      if (state.journalTags.has(tag)) state.journalTags.delete(tag);
      else state.journalTags.add(tag);
      btn.classList.toggle("active", state.journalTags.has(tag));
      await saveJournalNow();
    });
  });
  document.querySelectorAll("#dreamMoods .mood-chip").forEach((btn) => {
    btn.addEventListener("click", async () => {
      const mood = btn.dataset.mood;
      state.dreamMood = state.dreamMood === mood ? "" : mood;
      document.querySelectorAll("#dreamMoods .mood-chip").forEach((b) => {
        b.classList.toggle("active", b.dataset.mood === state.dreamMood);
      });
      await saveJournalNow();
    });
  });
  document.getElementById("btnSaveJournal").addEventListener("click", saveJournalNow);

  document.getElementById("manualForm").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const sTime = document.getElementById("manualStart").value;
    const eTime = document.getElementById("manualEnd").value;
    const kind = document.getElementById("manualKind").value;
    const note = document.getElementById("manualNote").value.trim();
    const tsStart = new Date(`${state.date}T${sTime}:00`).getTime();
    const tsEnd = new Date(`${state.date}T${eTime}:00`).getTime();
    if (tsEnd <= tsStart) { alert("End time must be after start time."); return; }
    await fetchJson("/api/bouts/review", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        bout_key: `manual_${tsStart}_${tsEnd}`,
        ts_start_ms: tsStart,
        ts_end_ms: tsEnd,
        kind,
        status: "manual",
        note,
      }),
    });
    document.getElementById("manualForm").classList.add("hidden");
    document.getElementById("btnToggleManual").classList.remove("open");
    document.getElementById("manualNote").value = "";
    await refreshAll();
  });

  fetchJson("/api/settings").then(({ settings }) => {
    if (settings) {
      state.sleepGoalMin = Number(settings.sleep_goal_min ?? 420);
      state.nightHour = Number(settings.night_hour ?? 1);
      state.minNap = Number(settings.min_nap_minutes ?? 15);
      state.enmo = Number(settings.enmo_threshold_mg ?? 18);
      state.hrDrop = Number(settings.hr_drop_bpm ?? 4);

      const activeToday = currentSleepDateStr(state.nightHour);
      state.date = activeToday;
      state.stripEndDate = activeToday;
      const pk = document.getElementById("datePicker");
      if (pk) { pk.value = activeToday; pk.max = activeToday; }

      document.getElementById("selectGoal").value = String(Math.round(state.sleepGoalMin));
      document.getElementById("selectNightHour").value = String(Math.round(state.nightHour));
      document.getElementById("sliderMinNap").value = String(state.minNap);
      document.getElementById("valMinNap").textContent = String(state.minNap);
      document.getElementById("sliderEnmo").value = String(state.enmo);
      document.getElementById("valEnmo").textContent = String(state.enmo);
      document.getElementById("sliderHrDrop").value = String(state.hrDrop);
      document.getElementById("valHrDrop").textContent = String(state.hrDrop);
    }
    setupInteractions();
    refreshAll();
    setInterval(refreshAll, 30_000);
  });
}

init();
