/* Aria — Vapi voice assistant + manager control panel, dashboard, history. */
"use strict";

const $ = (id) => document.getElementById(id);
const DEFAULT_SETTINGS = {
  speed: 1.0, tone: "Friendly", voice: "Elliot", language: "Auto-detect",
  reply_length: "Short", custom_instructions: ""
};
let settings = loadSettings();

function loadSettings() {
  try { return { ...DEFAULT_SETTINGS, ...JSON.parse(localStorage.getItem("aria-settings") || "{}") }; }
  catch { return { ...DEFAULT_SETTINGS }; }
}
function saveSettings() { localStorage.setItem("aria-settings", JSON.stringify(settings)); }

function showError(message) {
  const banner = $("error-banner");
  banner.textContent = message;
  banner.hidden = !message;
  if (message) {
    clearTimeout(showError.timer);
    showError.timer = setTimeout(() => { banner.hidden = true; }, 9000);
  }
}

function setStatus(state, text) {
  if (text) $("call-status").textContent = text;
  $("orb").className = "orb " + state;
  $("orb-label").textContent =
    state === "listening" ? "Listening" :
    state === "speaking" ? "Speaking" :
    state === "thinking" ? "Thinking" : "Idle";
  const wave = $("waveform");
  if (wave) wave.className = "waveform " + state;
}

function nowClock() { return new Date().toLocaleTimeString([], { hour12: false }); }

let lastCustomerAt = null;
function addLine(speaker, text) {
  if (speaker === "You") lastCustomerAt = Date.now();
  if (speaker === "Aria" && lastCustomerAt) {
    const secs = ((Date.now() - lastCustomerAt) / 1000).toFixed(1);
    const badge = $("latency-badge");
    badge.hidden = false;
    badge.textContent = "response " + secs + "s";
    lastCustomerAt = null;
  }
  const box = $("transcript");
  const empty = box.querySelector(".empty");
  if (empty) empty.remove();
  const line = document.createElement("div");
  line.className = "line " + (speaker === "Aria" ? "aria" : "customer");
  line.innerHTML = "<div class=\"line-head\"><strong></strong><span></span></div><p></p>";
  line.querySelector("strong").textContent = speaker;
  line.querySelector("span").textContent = nowClock();
  line.querySelector("p").textContent = text;
  box.appendChild(line);
  box.scrollTop = box.scrollHeight;
}

async function api(path, body) {
  const res = await fetch(path, body ? {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body)
  } : undefined);
  if (!res.ok) throw new Error("Server said: " + res.status);
  return res.json();
}

const VOICES = ["Elliot", "Aria", "Priya", "Rohan"];
function renderVoices() {
  const list = $("voice-list");
  list.innerHTML = "";
  for (const voice of VOICES) {
    const row = document.createElement("div");
    row.className = "voice-option" + (voice === settings.voice ? " active" : "");
    const label = document.createElement("span");
    label.textContent = voice;
    const preview = document.createElement("button");
    preview.type = "button";
    preview.textContent = "▶ Preview";
    preview.addEventListener("click", () => {
      settings.voice = voice; saveSettings(); renderVoices();
      if ("speechSynthesis" in window) {
        speechSynthesis.cancel();
        const u = new SpeechSynthesisUtterance(
          "Hi, I'm Aria from Aura Skincare. How can I help you today?");
        u.rate = settings.speed;
        const match = speechSynthesis.getVoices().find((v) =>
          v.name.toLowerCase().includes(voice.toLowerCase()));
        if (match) u.voice = match;
        speechSynthesis.speak(u);
      }
    });
    const pick = document.createElement("button");
    pick.type = "button";
    pick.textContent = voice === settings.voice ? "Selected" : "Use";
    pick.addEventListener("click", () => { settings.voice = voice; saveSettings(); renderVoices(); });
    row.append(label, preview, pick);
    list.appendChild(row);
  }
}

function syncSettingsUi() {
  $("speed").value = settings.speed;
  $("speed-value").textContent = Number(settings.speed).toFixed(2).replace(/0$/, "") + "x";
  $("language").value = settings.language;
  $("custom").value = settings.custom_instructions;
  document.querySelectorAll("#tone-group button").forEach((b) =>
    b.classList.toggle("active", b.dataset.tone === settings.tone));
  document.querySelectorAll("#length-group button").forEach((b) =>
    b.classList.toggle("active", b.dataset.length === settings.reply_length));
  renderVoices();
}

$("speed").addEventListener("input", (e) => {
  settings.speed = Number(e.target.value);
  $("speed-value").textContent = settings.speed.toFixed(2).replace(/0$/, "") + "x";
  saveSettings();
});
$("tone-group").addEventListener("click", (e) => {
  if (!e.target.dataset.tone) return;
  settings.tone = e.target.dataset.tone; saveSettings(); syncSettingsUi();
  if (window.applyToneMidCall) window.applyToneMidCall(settings.tone);
});
$("length-group").addEventListener("click", (e) => {
  if (!e.target.dataset.length) return;
  settings.reply_length = e.target.dataset.length; saveSettings(); syncSettingsUi();
});
$("language").addEventListener("change", (e) => { settings.language = e.target.value; saveSettings(); });
$("custom").addEventListener("input", (e) => { settings.custom_instructions = e.target.value; saveSettings(); });
$("reset-settings").addEventListener("click", () => {
  settings = { ...DEFAULT_SETTINGS }; saveSettings(); syncSettingsUi();
});

async function refreshPanels() {
  try {
    const [orders, dashboard, history, config] = await Promise.all([
      api("/api/orders"), api("/api/dashboard"), api("/api/calls"), api("/api/config")
    ]);
    const health = $("health");
    health.textContent = config.vapi_enabled ? "● Vapi assistant" : "● Vapi key missing";
    health.className = "pill health " + (config.vapi_enabled ? "ok" : "bad");
    const tbody = document.querySelector("#orders-table tbody");
    tbody.innerHTML = "";
    for (const order of orders) {
      const row = document.createElement("tr");
      [order.order_id, order.customer, "…" + order.phone_last4, order.item]
        .forEach((value) => {
          const cell = document.createElement("td");
          cell.textContent = value; row.appendChild(cell);
        });
      const statusCell = document.createElement("td");
      const chip = document.createElement("span");
      chip.className = "status-chip"; chip.textContent = order.status;
      statusCell.appendChild(chip); row.appendChild(statusCell);
      tbody.appendChild(row);
    }
    $("stat-total").textContent = dashboard.total_calls;
    $("stat-resolved").textContent =
      dashboard.total_calls ? dashboard.resolved_percent + "%" : "–";
    $("stat-handoff").textContent = dashboard.handed_off;
    $("stat-intents").innerHTML = dashboard.top_intents.length
      ? dashboard.top_intents.map((i) =>
          "<li>" + i.intent.replaceAll("_", " ") + " — " + i.count + "</li>").join("")
      : "<li>No calls yet.</li>";
    $("stat-followups").innerHTML = dashboard.follow_ups.length
      ? dashboard.follow_ups.map((f) => "<li>" + f + "</li>").join("")
      : "<li>None.</li>";
    const handed = [...history].reverse().find((r) => r.handed_off_to_human);
    if (handed) {
      $("handoff-card").hidden = false;
      $("handoff-customer").textContent = (handed.handoff && handed.handoff.customer) || handed.customer || "—";
      $("handoff-order").textContent = handed.order_id || "—";
      $("handoff-reason").textContent = (handed.handoff && handed.handoff.reason) || "Human requested";
      $("handoff-summary").textContent = (handed.handoff && handed.handoff.summary) || handed.call_summary || "";
    }
    const list = $("history-list");
    list.innerHTML = history.length ? "" : "<li>No past calls yet.</li>";
    [...history].reverse().forEach((record) => {
      const item = document.createElement("li");
      item.textContent = record.call_id + " · " +
        String(record.customer_intent || "").replaceAll("_", " ") + " · " +
        record.resolution_status + " · " + record.language;
      item.title = "Open this call record";
      item.addEventListener("click", () => {
        $("record-json").textContent = JSON.stringify(record, null, 2);
      });
      list.appendChild(item);
    });
  } catch {
    const health = $("health");
    health.textContent = "● server offline";
    health.className = "pill health bad";
  }
}

$("reset-data").addEventListener("click", async () => {
  await api("/api/orders/reset", {});
  refreshPanels();
});

$("start-btn").addEventListener("click", () => {
  if (window.startVapiCall) window.startVapiCall();
  else showError("Voice module still loading — try again in a second.");
});
$("end-btn").addEventListener("click", () => {
  if (window.stopVapiCall) window.stopVapiCall();
});

window.showError = showError;
window.setStatus = setStatus;
window.addLine = addLine;
window.refreshPanels = refreshPanels;
Object.defineProperty(window, "settings", { get: () => settings });

syncSettingsUi();
refreshPanels();
