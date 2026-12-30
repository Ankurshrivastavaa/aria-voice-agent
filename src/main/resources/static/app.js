"use strict";
/*
 * Aria frontend.
 *
 * Voice is the browser's Web Speech API: SpeechRecognition for listening,
 * speechSynthesis for speaking. That gives English/Hindi voices, speed
 * control and interruption with no API key and no per-minute cost.
 * Everything that must be correct (policy, verification, cancellation
 * rules, call records) lives in the Java backend; this file only moves
 * audio and settings around.
 */

const $ = (id) => document.getElementById(id);
const DEFAULT_SETTINGS = {
  speed: 1.0, tone: "Friendly", voice: "", language: "Auto-detect",
  reply_length: "Short", custom_instructions: ""
};

let settings = loadSettings();
let callId = null;
let callActive = false;
let speaking = false;
let currentUtteranceText = "";
let recognition = null;
let recognitionWanted = false;
let silenceTimer = null;
let silenceCheckIns = 0;
let lastReplyLanguage = "English";
let voices = [];
let lastSpokenText = "";       // for echo suppression after Aria finishes
let lastSpokenEndedAt = 0;
let messageBusy = false;       // queue user turns while Aria is thinking
const messageQueue = [];
let recognitionRestartDelay = 250;
let aiMode = false; // true when the server has a Groq key (Whisper + Llama)
let speakChain = Promise.resolve();
let speakGeneration = 0; // bumped on barge-in to drop queued sentences

function enqueueSpeak(text) {
  const generation = speakGeneration;
  const language = /[\u0900-\u097F]/.test(text) ? "Hindi" : lastReplyLanguage;
  speakChain = speakChain.then(() =>
    generation === speakGeneration ? speak(text, language) : null);
  return speakChain;
}
function interruptSpeech() {
  speakGeneration++;
  if ("speechSynthesis" in window) speechSynthesis.cancel();
  speaking = false;
  lastSpokenEndedAt = Date.now();
}

function loadSettings() {
  try {
    return { ...DEFAULT_SETTINGS, ...JSON.parse(localStorage.getItem("aria-settings") || "{}") };
  } catch {
    return { ...DEFAULT_SETTINGS };
  }
}
function saveSettings() {
  localStorage.setItem("aria-settings", JSON.stringify(settings));
}
function showError(message) {
  const banner = $("error-banner");
  banner.textContent = message;
  banner.hidden = !message;
}
function setStatus(state, text) {
  const orb = $("orb");
  orb.className = "orb " + state;
  $("orb-label").textContent =
    state === "listening" ? "Listening" :
    state === "thinking" ? "Thinking" :
    state === "speaking" ? "Speaking" : "Idle";
  if (text) $("call-status").textContent = text;
  const wave = $("waveform");
  if (wave) wave.className = "waveform " + state;
}
function nowClock() {
  return new Date().toLocaleTimeString("en-IN", { hour12: false });
}
function addLine(speaker, text, latencyMs) {
  const box = $("transcript");
  const empty = box.querySelector(".empty");
  if (empty) empty.remove();
  const div = document.createElement("div");
  div.className = "line " + (speaker === "Aria" ? "aria" : "customer");
  div.textContent = text;
  const meta = document.createElement("span");
  meta.className = "meta";
  meta.textContent = speaker + " · " + nowClock() +
    (latencyMs != null ? " · response time " + (latencyMs / 1000).toFixed(2) + "s" : "");
  div.appendChild(meta);
  box.appendChild(div);
  box.scrollTop = box.scrollHeight;
}

async function api(path, body) {
  const response = await fetch(path, body ? {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body)
  } : undefined);
  if (!response.ok) {
    let detail = response.status;
    try { detail = (await response.json()).error || detail; } catch { /* keep status */ }
    throw new Error("Server said: " + detail);
  }
  return response.json();
}

/* ------------------------------------------------------------- settings UI */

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
  saveSettings(); // applies from Aria's next reply, even mid-call
});
$("tone-group").addEventListener("click", (e) => {
  if (!e.target.dataset.tone) return;
  settings.tone = e.target.dataset.tone;
  saveSettings(); syncSettingsUi();
});
$("length-group").addEventListener("click", (e) => {
  if (!e.target.dataset.length) return;
  settings.reply_length = e.target.dataset.length;
  saveSettings(); syncSettingsUi();
});
$("language").addEventListener("change", (e) => {
  settings.language = e.target.value;
  saveSettings(); restartRecognition();
});
$("custom").addEventListener("input", (e) => {
  settings.custom_instructions = e.target.value;
  saveSettings();
});
$("reset-settings").addEventListener("click", () => {
  settings = { ...DEFAULT_SETTINGS };
  saveSettings(); syncSettingsUi();
});

/* ------------------------------------------------------------------ voices */

function voiceScore(voice) {
  const name = voice.name.toLowerCase();
  const lang = (voice.lang || "").toLowerCase();
  let score = 0;
  // Natural / neural voices sound dramatically less robotic.
  if (name.includes("natural") || name.includes("neural")) score += 50;
  if (name.includes("online")) score += 25;
  // Known good female voices, Indian first.
  const favourites = ["neerja", "aria", "jenny", "veena", "heera", "priya",
    "zira", "samantha", "google uk english female", "microsoft aria"];
  favourites.forEach((fav, i) => { if (name.includes(fav)) score += 40 - i * 3; });
  if (lang === "en-in") score += 30;
  if (lang.startsWith("hi")) score += 28;
  if (lang.startsWith("en")) score += 10;
  if (name.includes("male") || name.includes("david") || name.includes("ravi")) score -= 15;
  return score;
}

function pickVoiceOptions() {
  const all = speechSynthesis.getVoices();
  if (!all.length) return [];
  const ranked = [...all].sort((a, b) => voiceScore(b) - voiceScore(a));
  const wanted = [];
  const add = (voice) => {
    if (voice && !wanted.some((v) => v.name === voice.name)) wanted.push(voice);
  };
  add(ranked.find((v) => (v.lang || "").toLowerCase().startsWith("hi")));
  add(ranked.find((v) => v.lang === "en-IN"));
  ranked.forEach(add);
  return wanted.slice(0, 4);
}

function renderVoices() {
  voices = pickVoiceOptions();
  const list = $("voice-list");
  if (!voices.length) {
    list.textContent = "No voices reported by this browser yet.";
    return;
  }
  if (!voices.some((v) => v.name === settings.voice)) {
    settings.voice = voices[0].name;
    saveSettings();
  }
  list.innerHTML = "";
  for (const voice of voices) {
    const row = document.createElement("div");
    row.className = "voice-option" + (voice.name === settings.voice ? " active" : "");
    const label = document.createElement("span");
    label.textContent = voice.name + " (" + voice.lang + ")";
    const preview = document.createElement("button");
    preview.type = "button";
    preview.textContent = "▶ Preview";
    preview.addEventListener("click", () => {
      settings.voice = voice.name;
      saveSettings(); renderVoices();
      speak("Hi, I'm Aria from Aura Skincare. How can I help you today?", "English", voice);
    });
    row.append(label, preview);
    list.appendChild(row);
  }
}
if ("speechSynthesis" in window) {
  speechSynthesis.onvoiceschanged = renderVoices;
}

function voiceFor(language, explicitVoice) {
  if (explicitVoice) return explicitVoice;
  const all = speechSynthesis.getVoices();
  if (language === "Hindi") {
    const hindi = all.find((v) => v.lang && v.lang.toLowerCase().startsWith("hi"));
    if (hindi) return hindi;
  }
  return all.find((v) => v.name === settings.voice) || voices[0] || null;
}

/** Speaks text sentence by sentence; resolves when finished or interrupted. */
function speak(text, language, explicitVoice) {
  return new Promise((resolve) => {
    if (!("speechSynthesis" in window)) { resolve(); return; }
    speechSynthesis.cancel();
    // Splitting into sentences lets the first words start almost
    // immediately instead of waiting for one long utterance to synthesise.
    const sentences = text.match(/[^.!?।]+[.!?।]*/g) || [text];
    currentUtteranceText = text;
    lastSpokenText = text;
    speaking = true;
    if (callActive) setStatus("speaking", "Aria is speaking — talk over her to interrupt.");
    let remaining = sentences.length;
    let settled = false;
    const done = () => {
      if (settled) return;
      settled = true;
      speaking = false;
      currentUtteranceText = "";
      lastSpokenEndedAt = Date.now();
      flushRecorderAfterSpeech(); // drop Aria's own echo from the buffer
      if (callActive) {
        setStatus("listening", "Listening… just speak.");
        armSilenceTimer();
      }
      resolve();
    };
    sentences.forEach((sentence) => {
      const utterance = new SpeechSynthesisUtterance(sentence.trim());
      utterance.voice = voiceFor(language, explicitVoice);
      utterance.lang = language === "Hindi" ? "hi-IN" : "en-IN";
      utterance.rate = settings.speed;
      utterance.pitch = settings.tone === "Formal" ? 0.95
        : settings.tone === "Empathetic" ? 1.05 : 1.08;
      utterance.onend = () => { if (--remaining <= 0) done(); };
      utterance.onerror = () => { remaining = 0; done(); };
      speechSynthesis.speak(utterance);
    });
    // Safety net: some browsers drop onend after cancel().
    setTimeout(() => { if (!speechSynthesis.speaking && !speechSynthesis.pending) done(); },
      Math.max(4000, text.length * 130 / settings.speed));
  });
}

/* -------------------------------------------------------------- recognition */

function recognitionLanguage() {
  if (settings.language === "Hindi") return "hi-IN";
  if (settings.language === "English" || settings.language === "Hinglish") return "en-IN";
  return lastReplyLanguage === "Hindi" ? "hi-IN" : "en-IN"; // Auto-detect
}

function startRecognition() {
  const Recognition = window.SpeechRecognition || window.webkitSpeechRecognition;
  if (!Recognition) {
    showError("This browser has no speech recognition (Chrome works best). " +
      "You can still type below — Aria will reply by voice and text.");
    return;
  }
  recognitionWanted = true;
  recognition = new Recognition();
  recognition.continuous = true;
  recognition.interimResults = true;
  recognition.maxAlternatives = 1;
  recognition.lang = recognitionLanguage();

  recognition.onresult = (event) => {
    recognitionRestartDelay = 250; // healthy again
    for (let i = event.resultIndex; i < event.results.length; i++) {
      const result = event.results[i];
      const transcript = result[0].transcript.trim();
      if (!transcript) continue;
      resetSilence();
      // Echo suppression: for a moment after Aria finishes, the mic often
      // delivers her own last sentence as a "final" result. Never answer it.
      const justSpoke = Date.now() - lastSpokenEndedAt < 2500;
      if ((speaking || justSpoke) && isEchoOf(transcript, speaking ? currentUtteranceText : lastSpokenText)) {
        continue;
      }
      if (speaking) {
        // Barge-in: real speech stops Aria; light background noise
        // (short, low confidence) does not.
        const words = transcript.split(/\s+/).length;
        if (words >= 3) {
          interruptSpeech();
        } else {
          continue;
        }
      }
      if (!result.isFinal) {
        // Live caption so the user sees they are being heard, instantly.
        $("live-caption").textContent = "“" + transcript + "”";
        continue;
      }
      $("live-caption").textContent = "";
      const confidence = result[0].confidence || 1;
      if (confidence < 0.4 && transcript.split(/\s+/).length < 3) continue; // noise
      sendMessage(transcript);
    }
  };
  recognition.onerror = (event) => {
    if (event.error === "not-allowed" || event.error === "service-not-allowed") {
      recognitionWanted = false;
      showError("Microphone is blocked. Allow mic access in the address bar, " +
        "or type below instead — the call still works.");
      setStatus("idle", "Microphone blocked — typing mode.");
    } else if (event.error === "network") {
      showError("Speech recognition network error. Check your connection, or type below.");
    }
    // "no-speech" / "aborted" are normal; onend restarts us.
  };
  recognition.onend = () => {
    if (recognitionWanted && callActive) {
      // Small backoff avoids Chrome's rapid-restart errors and dead gaps.
      setTimeout(() => {
        if (recognitionWanted && callActive) {
          try { recognition.start(); } catch { /* already running */ }
        }
      }, recognitionRestartDelay);
      recognitionRestartDelay = Math.min(1500, recognitionRestartDelay * 1.6);
    }
  };
  try { recognition.start(); } catch { /* already running */ }
}

function stopRecognition() {
  recognitionWanted = false;
  if (recognition) {
    try { recognition.stop(); } catch { /* not running */ }
    recognition = null;
  }
}
function restartRecognition() {
  if (!callActive) return;
  stopRecognition();
  startRecognition();
}

/** True when the mic is mostly hearing Aria's own voice from the speaker. */
function isEchoOf(heard, reference) {
  const norm = (t) => (t || "").toLowerCase().replace(/[^a-z0-9\s]/g, "").split(/\s+/).filter(Boolean);
  const heardWords = norm(heard);
  const spoken = new Set(norm(reference));
  if (!heardWords.length || !spoken.size) return false;
  const overlap = heardWords.filter((w) => spoken.has(w)).length;
  return overlap / heardWords.length > 0.6;
}

/* ------------------------------------------------------------------ silence */

function armSilenceTimer() {
  clearTimeout(silenceTimer);
  if (!callActive) return;
  silenceTimer = setTimeout(async () => {
    if (!callActive || speaking) return;
    if (silenceCheckIns === 0) {
      silenceCheckIns++;
      const line = lastReplyLanguage === "Hindi"
        ? "क्या आप अभी भी वहाँ हैं? मैं सुन रही हूँ।"
        : lastReplyLanguage === "Hinglish"
          ? "Kya aap abhi bhi wahan hain? Main sun rahi hoon."
          : "Are you still there? I'm listening.";
      addLine("Aria", line);
      await speak(line, lastReplyLanguage);
    } else {
      const bye = lastReplyLanguage === "Hindi"
        ? "लगता है आप व्यस्त हैं। ऑरा स्किनकेयर को कॉल करने के लिए धन्यवाद, अलविदा!"
        : "It sounds like you're busy. Thank you for calling Aura Skincare, goodbye!";
      addLine("Aria", bye);
      await speak(bye, lastReplyLanguage);
      endCall();
    }
  }, 12000);
}
function resetSilence() {
  silenceCheckIns = 0;
  clearTimeout(silenceTimer);
}


/* ------------------------------------------------- AI listening (Whisper) */
/*
 * When the server has a Groq key, listening switches from browser speech
 * recognition to: microphone -> voice-activity detection -> Whisper.
 *
 * Speed/accuracy details, borrowed from streaming voice platforms:
 * - The recorder runs continuously with a pre-roll buffer, so the first
 *   syllable is never clipped while detection catches up.
 * - Endpointing after ~600ms of silence (not a full second).
 * - 32kbps Opus: small uploads, Whisper loses nothing that matters.
 * - Echo cancellation + a higher barge-in threshold stop Aria hearing
 *   herself through the speaker.
 */
let micStream = null;
let audioCtx = null;
let analyser = null;
let vadInterval = null;
let mediaRecorder = null;
let audioChunks = [];        // chunks since recorder start (header is chunk 0)
let recorderStartedAt = 0;
let restartingRecorder = false;
let recording = false;       // an utterance is in progress
let discardRecording = false;
let noiseFloor = 0.012;
let loudTicks = 0;
let lastVoiceAt = 0;
let recordingStartedAt = 0;

async function startVad() {
  try {
    micStream = await navigator.mediaDevices.getUserMedia({
      audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true }
    });
  } catch {
    showError("Microphone is blocked. Allow mic access in the address bar, " +
      "or type below instead — the call still works.");
    setStatus("idle", "Microphone blocked — typing mode.");
    return;
  }
  audioCtx = new (window.AudioContext || window.webkitAudioContext)();
  const source = audioCtx.createMediaStreamSource(micStream);
  analyser = audioCtx.createAnalyser();
  analyser.fftSize = 2048;
  source.connect(analyser);
  startRecorder();
  const samples = new Float32Array(analyser.fftSize);
  vadInterval = setInterval(() => {
    if (!callActive || !analyser) return;
    analyser.getFloatTimeDomainData(samples);
    let sum = 0;
    for (const v of samples) sum += v * v;
    const rms = Math.sqrt(sum / samples.length);
    const threshold = Math.max(0.02, noiseFloor * 3.2);
    if (!recording && !speaking) {
      noiseFloor = Math.min(0.05, noiseFloor * 0.96 + rms * 0.04);
      // Restart the recorder every ~1.8s while idle: the utterance then
      // carries at most 1.8s of pre-roll, and the file always starts with
      // a valid WebM header (slicing chunks would corrupt it).
      if (!restartingRecorder && Date.now() - recorderStartedAt > 1800) {
        restartingRecorder = true;
        stopRecorderAndCollect().then(() => {
          restartingRecorder = false;
          if (callActive && !discardRecording) startRecorder();
        });
      }
    }
    if (rms > threshold) {
      loudTicks++;
      lastVoiceAt = Date.now();
      if (!recording && loudTicks >= 2) {
        if (speaking) {
          // Barge-in must be much louder than Aria and sustained ~180ms;
          // anything less is her own voice coming back through the mic.
          if (rms < threshold * 3.5 || loudTicks < 6) return;
          interruptSpeech();
        } else if (Date.now() - lastSpokenEndedAt < 450) {
          loudTicks = 0; // echo tail right after she finishes
          return;
        }
        beginUtterance();
      }
    } else {
      loudTicks = 0;
    }
    if (recording) {
      const quietFor = Date.now() - lastVoiceAt;
      const length = Date.now() - recordingStartedAt;
      if ((quietFor > 600 && length > 350) || length > 20000) {
        finishUtterance();
      }
    }
  }, 30);
}

function startRecorder() {
  const mime = ["audio/webm;codecs=opus", "audio/webm", "audio/mp4", "audio/ogg"]
    .find((m) => window.MediaRecorder && MediaRecorder.isTypeSupported(m));
  mediaRecorder = new MediaRecorder(micStream, {
    ...(mime ? { mimeType: mime } : {}),
    audioBitsPerSecond: 32000
  });
  audioChunks = [];
  recorderStartedAt = Date.now();
  mediaRecorder.ondataavailable = (e) => {
    if (e.data.size) audioChunks.push(e.data);
  };
  mediaRecorder.start(200);
}

function beginUtterance() {
  recording = true;
  recordingStartedAt = Date.now();
  lastVoiceAt = Date.now();
  // Pre-roll is automatic: the recorder was already running before
  // detection fired, so the first syllable is in the buffer.
  resetSilence();
  setStatus("listening", "Listening… just speak.");
  $("live-caption").textContent = "🎙 Listening…";
}

function stopRecorderAndCollect() {
  return new Promise((resolve) => {
    if (!mediaRecorder || mediaRecorder.state === "inactive") {
      resolve(new Blob(audioChunks, { type: "audio/webm" }));
      return;
    }
    const mimeType = mediaRecorder.mimeType || "audio/webm";
    mediaRecorder.onstop = () => resolve(new Blob(audioChunks, { type: mimeType }));
    try { mediaRecorder.stop(); } catch { resolve(new Blob(audioChunks, { type: mimeType })); }
  });
}

async function finishUtterance() {
  recording = false;
  const blob = await stopRecorderAndCollect();
  if (callActive && !discardRecording) startRecorder(); // ready for next turn
  if (discardRecording || !callActive) return;
  if (blob.size < 2200) { $("live-caption").textContent = ""; return; }
  $("live-caption").textContent = "Transcribing with Whisper…";
  setStatus("thinking", "Aria is listening back…");
  try {
    const response = await fetch("/api/transcribe", {
      method: "POST",
      headers: { "Content-Type": blob.type },
      body: blob
    });
    const data = await response.json();
    $("live-caption").textContent = "";
    if (!response.ok) throw new Error(data.error || response.status);
    if (data.text && data.text.trim()) {
      resetSilence();
      sendMessage(data.text.trim());
    } else if (callActive) {
      setStatus("listening", "Listening… just speak.");
    }
  } catch (error) {
    $("live-caption").textContent = "";
    showError("Transcription failed: " + error.message);
    if (callActive) setStatus("listening", "Listening… just speak.");
  }
}

/* After Aria speaks, her voice is sitting in the recorder buffer. Throw
 * that audio away and start a clean recording so Whisper never hears her. */
function flushRecorderAfterSpeech() {
  if (!aiMode || !callActive || recording || restartingRecorder) return;
  restartingRecorder = true;
  stopRecorderAndCollect().then(() => {
    restartingRecorder = false;
    if (callActive && !discardRecording) startRecorder();
  });
}

function stopVad() {
  discardRecording = true;
  recording = false;
  clearInterval(vadInterval);
  vadInterval = null;
  if (mediaRecorder && mediaRecorder.state !== "inactive") {
    try { mediaRecorder.stop(); } catch { /* already stopped */ }
  }
  mediaRecorder = null;
  if (micStream) micStream.getTracks().forEach((t) => t.stop());
  micStream = null;
  if (audioCtx) audioCtx.close().catch(() => {});
  audioCtx = null;
  analyser = null;
}

/* -------------------------------------------------------------------- calls */

async function startCall() {
  showError("");
  try {
    const data = await api("/api/call/start", { settings });
    callId = data.call_id;
    callActive = true;
    silenceCheckIns = 0;
    lastReplyLanguage = data.language;
    $("start-btn").disabled = true;
    $("end-btn").disabled = false;
    $("handoff-card").hidden = true;
    $("tools-line").textContent = "";
    $("transcript").innerHTML = "";
    $("live-caption").textContent = "";
    $("intent-badge").hidden = true;
    $("latency-badge").hidden = true;
    addLine("Aria", data.reply);
    if (aiMode) startVad(); else startRecognition();
    await speak(data.reply, data.language);
  } catch (error) {
    showError("Could not start the call. " + error.message);
    setStatus("idle", "Server unreachable — is the Java app running?");
  }
}

async function sendMessage(text) {
  if (!text.trim()) return;
  if (messageBusy) { messageQueue.push(text); return; }
  messageBusy = true;
  try {
    await sendMessageNow(text);
  } finally {
    messageBusy = false;
    const next = messageQueue.shift();
    if (next) sendMessage(next);
  }
}

async function sendMessageNow(text) {
  const sentAt = performance.now();
  addLine("Customer", text);
  resetSilence();
  try {
    if (!callActive) await startCall();
    setStatus("thinking", "Aria is thinking…");
    if (aiMode) {
      await sendMessageStreaming(text, sentAt);
      return;
    }
    const data = await api("/api/call/message", {
      call_id: callId, text, settings // settings ride along: mid-call changes apply now
    });
    applyReply(data, Math.round(performance.now() - sentAt));
    await speak(data.reply, data.language);
    await afterReply(data);
  } catch (error) {
    showError("Something went wrong mid-call. " + error.message);
    setStatus("idle", "Call interrupted — press Start Call to retry.");
  }
}

/*
 * Streaming turn: sentences arrive as the model generates them and are
 * spoken immediately, so Aria's voice starts ~1s after you stop talking
 * instead of after the whole reply is ready.
 */
async function sendMessageStreaming(text, sentAt) {
  const response = await fetch("/api/call/message-stream", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ call_id: callId, text, settings })
  });
  if (!response.ok || !response.body) throw new Error("stream failed: " + response.status);
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let firstSentenceAt = null;
  let finalData = null;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let split;
    while ((split = buffer.indexOf("\n\n")) >= 0) {
      const block = buffer.slice(0, split);
      buffer = buffer.slice(split + 2);
      const event = (block.match(/^event: (.+)$/m) || [])[1];
      const dataLine = (block.match(/^data: (.+)$/m) || [])[1];
      if (!dataLine) continue;
      const data = JSON.parse(dataLine);
      if (event === "sentence") {
        if (firstSentenceAt === null) firstSentenceAt = performance.now();
        enqueueSpeak(data.text);
      } else if (event === "final") {
        finalData = data;
      } else if (event === "error") {
        throw new Error(data.error || "stream error");
      }
    }
  }
  if (!finalData) throw new Error("stream ended without a reply");
  const latencyMs = Math.round((firstSentenceAt || performance.now()) - sentAt);
  applyReply(finalData, latencyMs);
  await speakChain; // wait until the last queued sentence finishes
  await afterReply(finalData);
}

function applyReply(data, latencyMs) {
  lastReplyLanguage = data.language;
  addLine("Aria", data.reply, latencyMs);
  const intentBadge = $("intent-badge");
  intentBadge.textContent = data.intent.replaceAll("_", " ") + " · " + data.language;
  intentBadge.hidden = false;
  const latencyBadge = $("latency-badge");
  latencyBadge.textContent = "⚡ " + (latencyMs / 1000).toFixed(2) + "s to first words";
  latencyBadge.hidden = false;
  if (data.tools_used && data.tools_used.length) {
    $("tools-line").textContent = "Tools used this turn: " + data.tools_used.join(", ");
  }
  if (data.handoff) {
    $("handoff-customer").textContent = data.handoff.customer;
    $("handoff-order").textContent = data.handoff.order_id;
    $("handoff-reason").textContent = data.handoff.reason;
    $("handoff-summary").textContent = data.handoff.summary;
    $("handoff-card").hidden = false;
  }
}

async function afterReply(data) {
  if (data.end_call && callActive) await endCall();
  else if (!aiMode && settings.language === "Auto-detect") restartRecognition();
}

async function endCall() {
  if (!callId) return;
  callActive = false;
  clearTimeout(silenceTimer);
  stopRecognition();
  stopVad();
  if ("speechSynthesis" in window) speechSynthesis.cancel();
  speaking = false;
  $("start-btn").disabled = false;
  $("end-btn").disabled = true;
  setStatus("idle", "Call ended. Record saved below.");
  try {
    const record = await api("/api/call/end", { call_id: callId });
    $("record-json").textContent = JSON.stringify(record, null, 2);
  } catch (error) {
    showError("Could not save the call record. " + error.message);
  }
  callId = null;
  refreshPanels();
}

$("chips").addEventListener("click", (e) => {
  const text = e.target.dataset && e.target.dataset.text;
  if (text) sendMessage(text);
});
$("start-btn").addEventListener("click", startCall);
$("end-btn").addEventListener("click", () => {
  if (window.vapiIsActive && window.vapiIsActive()) window.stopVapiCall();
  else endCall();
});
$("vapi-btn").addEventListener("click", () => {
  if (window.startVapiCall) window.startVapiCall();
  else showError("Vapi module still loading — try again in a second.");
});
// Helpers shared with vapi-mode.js
window.showError = showError;
window.setStatus = setStatus;
window.addLine = addLine;
window.refreshPanels = refreshPanels;
Object.defineProperty(window, "settings", { get: () => settings });
$("type-form").addEventListener("submit", (e) => {
  e.preventDefault();
  const input = $("type-input");
  const text = input.value;
  input.value = "";
  sendMessage(text);
});

/* ------------------------------------------------------- dashboard / history */

async function refreshPanels() {
  try {
    const [orders, dashboard, history, config] = await Promise.all([
      api("/api/orders"), api("/api/dashboard"), api("/api/calls"), api("/api/config")
    ]);
    aiMode = !!config.ai_enabled;
    const tbody = document.querySelector("#orders-table tbody");
    tbody.innerHTML = "";
    for (const order of orders) {
      const row = document.createElement("tr");
      row.innerHTML = "";
      [order.order_id, order.customer, "…" + order.phone_last4,
       order.item].forEach((value) => {
        const cell = document.createElement("td");
        cell.textContent = value;
        row.appendChild(cell);
      });
      const statusCell = document.createElement("td");
      const chip = document.createElement("span");
      chip.className = "status-chip";
      chip.textContent = order.status;
      statusCell.appendChild(chip);
      row.appendChild(statusCell);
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

    const list = $("history-list");
    list.innerHTML = history.length ? "" : "<li>No past calls yet.</li>";
    [...history].reverse().forEach((record) => {
      const item = document.createElement("li");
      item.textContent = record.call_id + " · " + record.customer_intent.replaceAll("_", " ") +
        " · " + record.resolution_status + " · " + record.language;
      item.title = "Open this call record";
      item.addEventListener("click", () => {
        $("record-json").textContent = JSON.stringify(record, null, 2);
      });
      list.appendChild(item);
    });
    const health = $("health");
    health.textContent = aiMode
      ? "● AI mode · Whisper + Llama"
      : "● browser voice · add GROQ_API_KEY for AI";
    health.className = "health ok";
    health.title = aiMode
      ? "Listening: " + config.stt_model + " · Brain: " + config.chat_model
      : "Set GROQ_API_KEY in a .env file next to run.bat, then restart";
  } catch {
    const health = $("health");
    health.textContent = "● server offline";
    health.className = "health bad";
  }
}
$("reset-data").addEventListener("click", async () => {
  await api("/api/orders/reset", {});
  refreshPanels();
});

syncSettingsUi();
refreshPanels();
