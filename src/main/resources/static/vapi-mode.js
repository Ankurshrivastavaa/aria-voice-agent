/* Aria — Vapi voice assistant. Tools run in the Java backend. */
import * as VapiModule from "https://cdn.jsdelivr.net/npm/@vapi-ai/web@3.1.1/+esm";
const Vapi = (VapiModule.default && VapiModule.default.default) || VapiModule.default || VapiModule.Vapi || VapiModule;

const $ = (id) => document.getElementById(id);

let vapi = null;
let vapiCallId = null;
let vapiActive = false;

async function postJson(path, body) {
  const res = await fetch(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body || {})
  });
  if (!res.ok) throw new Error("Server said: " + res.status);
  return res.json();
}

window.startVapiCall = async function startVapiCall() {
  if (vapiActive) return;
  try {
    window.setStatus("thinking", "Connecting to Aria…");
    const config = await postJson("/api/vapi/assistant", window.settings || {});
    if (!config.public_key) {
      throw new Error("VAPI_PUBLIC_KEY is not set on the server.");
    }
    const start = await postJson("/api/call/start", {});
    vapiCallId = start.call_id;

    vapi = new Vapi(config.public_key);

    vapi.on("call-start", () => {
      vapiActive = true;
      $("start-btn").disabled = true;
      $("end-btn").disabled = false;
      window.setStatus("listening", "Connected — just speak.");
    });
    vapi.on("speech-start", () =>
      window.setStatus("speaking", "Aria is speaking — talk over her to interrupt."));
    vapi.on("speech-end", () =>
      window.setStatus("listening", "Listening… just speak."));
    vapi.on("message", (message) => {
      if (message.type === "transcript" && message.transcriptType === "final") {
        const speaker = message.role === "assistant" ? "Aria" : "You";
        window.addLine(speaker, message.transcript);
        postJson("/api/vapi/line", {
          call_id: vapiCallId, speaker, text: message.transcript
        }).catch(() => {});
      }
      if (message.type === "tool-calls") {
        const names = (message.toolCallList || [])
          .map((t) => t.function && t.function.name).filter(Boolean);
        if (names.length) $("tools-line").textContent = "Tools used: " + names.join(", ");
      }
    });
    vapi.on("call-end", async () => {
      vapiActive = false;
      $("start-btn").disabled = false;
      $("end-btn").disabled = true;
      window.setStatus("idle", "Call ended. Press Start Call to talk again.");
      if (vapiCallId) {
        await postJson("/api/call/end", { call_id: vapiCallId }).catch(() => {});
        vapiCallId = null;
      }
      window.refreshPanels();
    });
    vapi.on("error", (error) => {
      console.error("Vapi error", error);
      window.showError("Vapi call error: " +
        (error && error.message ? error.message : JSON.stringify(error)));
      vapiActive = false;
      $("start-btn").disabled = false;
      $("end-btn").disabled = true;
      window.setStatus("idle", "Call failed — press Start Call to retry.");
    });

    if (config.assistant_id) {
      await vapi.start(config.assistant_id, {
        variableValues: {
          tone: (window.settings || {}).tone || "Friendly",
          reply_length: (window.settings || {}).reply_length || "Short",
          language_mode: (window.settings || {}).language || "Auto-detect",
          custom_instructions:
            (window.settings || {}).custom_instructions || "No current promotion."
        }
      });
    } else {
      throw new Error("No assistant configured.");
    }
  } catch (error) {
    console.error(error);
    window.showError("Could not start the call: " + error.message);
    window.setStatus("idle", "Press Start Call and just speak — no button per turn.");
  }
};

window.stopVapiCall = function stopVapiCall() {
  if (vapi && vapiActive) vapi.stop();
};
window.vapiIsActive = () => vapiActive;
