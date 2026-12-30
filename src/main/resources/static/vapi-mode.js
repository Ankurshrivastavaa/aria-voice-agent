/*
 * Vapi mode — the streaming pipeline from the reference video:
 * Deepgram streaming transcription + LLM + neural voice over WebRTC,
 * sub-second responses and natural interruptions.
 *
 * Voice runs on Vapi, but every tool call (order lookup, cancellation,
 * human handoff) is posted back to this app's Java server
 * (/api/vapi/tools), so verification and the Processing-only
 * cancellation rule stay enforced in code, not in a prompt.
 *
 * Needs VAPI_PUBLIC_KEY in .env / environment (public key, safe in the
 * browser) with "Transient Assistant" enabled, and the app reachable at
 * a public URL so Vapi's cloud can call the tool webhook — on localhost
 * the conversation works but tools cannot reach your machine.
 */
import Vapi from "https://cdn.jsdelivr.net/npm/@vapi-ai/web@3.1.1/+esm";

let vapi = null;
let vapiCallId = null;
let vapiActive = false;
const seenFinals = new Set();

const TOOLS = [
  {
    type: "function",
    function: {
      name: "get_order_details",
      description: "Look up an order. Requires the order ID and the last 4 "
        + "digits of the customer's phone. Never reveal details without both.",
      parameters: {
        type: "object",
        properties: {
          order_id: { type: "string", description: "e.g. ORD-103" },
          phone_last4: { type: "string", description: "Last 4 phone digits" }
        },
        required: ["order_id", "phone_last4"]
      }
    }
  },
  {
    type: "function",
    function: {
      name: "cancel_order",
      description: "Cancel an order. Only Processing orders can be cancelled; "
        + "the server enforces this and will first ask you to get a clear "
        + "yes from the customer, then call this again with the same arguments.",
      parameters: {
        type: "object",
        properties: {
          order_id: { type: "string" },
          phone_last4: { type: "string" }
        },
        required: ["order_id", "phone_last4"]
      }
    }
  },
  {
    type: "function",
    function: {
      name: "transfer_to_human",
      description: "Hand off to a human colleague: damaged product, customer "
        + "asks for a human, or policy does not cover the question.",
      parameters: {
        type: "object",
        properties: {
          reason: { type: "string" }
        },
        required: ["reason"]
      }
    }
  }
];

async function startVapiCall() {
  if (vapiActive) return;
  const config = await fetch("/api/vapi/assistant", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ settings: window.settings || {} })
  }).then((r) => r.json());
  if (!config.public_key) {
    window.showError("Vapi mode needs VAPI_PUBLIC_KEY in your .env file "
      + "(Vapi dashboard → API Keys → Public key, with Transient Assistant "
      + "enabled), then restart the app.");
    return;
  }
  if (location.hostname === "localhost" || location.hostname === "127.0.0.1") {
    window.showError("Heads up: on localhost the Vapi conversation works, "
      + "but order tools can't reach your machine. Deploy the app (Render) "
      + "for full Vapi mode with tools.");
  }
  // Our own call record, so Vapi calls land in history/dashboard too.
  const started = await fetch("/api/call/start", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ settings: window.settings || {} })
  }).then((r) => r.json());
  vapiCallId = started.call_id;

  vapi = new Vapi(config.public_key);
  vapi.on("call-start", () => {
    vapiActive = true;
    window.setStatus("listening", "Vapi mode — just speak, interrupt anytime.");
    document.getElementById("end-btn").disabled = false;
  });
  vapi.on("call-end", async () => {
    vapiActive = false;
    window.setStatus("idle", "Call ended.");
    document.getElementById("end-btn").disabled = true;
    if (vapiCallId) {
      await fetch("/api/call/end", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ call_id: vapiCallId })
      });
      if (window.refreshPanels) window.refreshPanels();
    }
  });
  vapi.on("speech-start", () => window.setStatus("speaking", "Aria is speaking — talk over her to interrupt."));
  vapi.on("speech-end", () => window.setStatus("listening", "Listening… just speak."));
  vapi.on("error", (e) => {
    window.showError("Vapi error: " + (e?.error?.message || e?.message || JSON.stringify(e)));
  });
  vapi.on("message", (message) => {
    if (message.type === "transcript" && message.transcriptType === "final") {
      const speaker = message.role === "assistant" ? "Aria" : "Customer";
      const key = speaker + "|" + message.transcript;
      if (seenFinals.has(key)) return;
      seenFinals.add(key);
      window.addLine(speaker, message.transcript);
      fetch("/api/vapi/line", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ call_id: vapiCallId, speaker, text: message.transcript })
      });
    }
    if (message.type === "tool-calls") {
      const names = (message.toolCallList || [])
        .map((t) => t.function?.name).filter(Boolean);
      if (names.length) {
        document.getElementById("tools-line").textContent =
          "Tools used this turn: " + names.join(", ") + " (via Java server)";
      }
    }
  });

  const language = (window.settings || {}).language;
  if (config.assistant_id) {
    // Use the pre-created Vapi assistant (test call card) when configured.
    // Its tools must point at this app's /api/vapi/tools webhook.
    await vapi.start(config.assistant_id, {
      variableValues: {
        tone: (window.settings || {}).tone || "Friendly",
        reply_length: (window.settings || {}).reply_length || "Short",
        language_mode: language || "Auto-detect",
        custom_instructions:
          (window.settings || {}).custom_instructions || "No current promotion."
      }
    });
    return;
  }
  await vapi.start({
    name: "Aria — Aura Skincare",
    firstMessage: config.first_message,
    model: {
      provider: "openai",
      model: "gpt-4.1",
      messages: [{ role: "system", content: config.system_prompt }],
      tools: TOOLS
    },
    voice: { provider: "vapi", version: 2, voiceId: "Elliot" },
    transcriber: {
      provider: "deepgram",
      model: "nova-2",
      language: language === "Hindi" ? "hi" : "en"
    },
    server: {
      url: location.origin + "/api/vapi/tools?call_id=" + encodeURIComponent(vapiCallId)
    },
    clientMessages: ["transcript", "tool-calls", "speech-update", "status-update"],
    silenceTimeoutSeconds: 20,
    maxDurationSeconds: 600
  });
}

function stopVapiCall() {
  if (vapi && vapiActive) vapi.stop();
}

window.startVapiCall = startVapiCall;
window.stopVapiCall = stopVapiCall;
window.vapiIsActive = () => vapiActive;
