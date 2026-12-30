/* Aria — Vapi voice assistant only. No other modes. */
"use strict";

const $ = (id) => document.getElementById(id);

// Presentation settings passed to the assistant as variable values.
const settings = {
  speed: 1.0, tone: "Friendly", voice: "", language: "Auto-detect",
  reply_length: "Short", custom_instructions: ""
};

function showError(message) {
  const banner = $("error-banner");
  banner.textContent = message;
  banner.hidden = false;
  clearTimeout(showError.timer);
  showError.timer = setTimeout(() => { banner.hidden = true; }, 9000);
}

function setStatus(state, text) {
  $("call-status").textContent = text;
  const orb = $("orb");
  orb.className = "orb " + state;
  $("orb-label").textContent =
    state === "listening" ? "Listening"
    : state === "speaking" ? "Speaking"
    : state === "thinking" ? "Thinking" : "Idle";
  $("waveform").className = "waveform " + state;
}

function nowClock() {
  return new Date().toLocaleTimeString([], { hour12: false });
}

function addLine(speaker, text) {
  const line = document.createElement("div");
  line.className = "line " + (speaker === "Aria" ? "aria" : "customer");
  line.innerHTML = "<div class=\"line-head\"><strong></strong><span></span></div><p></p>";
  line.querySelector("strong").textContent = speaker;
  line.querySelector("span").textContent = nowClock();
  line.querySelector("p").textContent = text;
  const transcript = $("transcript");
  transcript.appendChild(line);
  transcript.scrollTop = transcript.scrollHeight;
}

function refreshPanels() { /* voice-only page: nothing else to refresh */ }

$("start-btn").addEventListener("click", () => {
  if (window.startVapiCall) window.startVapiCall();
  else showError("Voice module still loading — try again in a second.");
});
$("end-btn").addEventListener("click", () => {
  if (window.stopVapiCall) window.stopVapiCall();
});

// Helpers shared with vapi-mode.js
window.showError = showError;
window.setStatus = setStatus;
window.addLine = addLine;
window.refreshPanels = refreshPanels;
Object.defineProperty(window, "settings", { get: () => settings });