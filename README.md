<div align="center">

# 🎙️ Aria — AI Voice Agent for Aura Skincare

**A real-time voice agent that answers customer support calls in English, Hindi and Hinglish —**
**with a manager control panel, guardrails enforced in code, and a dashboard that learns from every call.**

[![Live App](https://img.shields.io/badge/▶_Live_App-aria--voice--agent--n7qo.onrender.com-7c5cff?style=for-the-badge)](https://aria-voice-agent-n7qo.onrender.com)
[![Java](https://img.shields.io/badge/Java-21-orange?style=for-the-badge&logo=openjdk)](https://openjdk.org)
[![Tests](https://img.shields.io/badge/Tests-34_passing-2ea44f?style=for-the-badge)](#testing)
[![Dependencies](https://img.shields.io/badge/Backend_Dependencies-0-blue?style=for-the-badge)](#architecture)

*Built for the Datastraw AI + Tech Intern assignment · Free-tier hosting — first load may take up to a minute to wake up*

</div>

---

## ✨ Try it in 30 seconds

1. Open the **[live app](https://aria-voice-agent-n7qo.onrender.com)** in Chrome
2. Click **▶ Start Call** and allow the microphone
3. Just talk — no button per turn. Interrupt Aria mid-sentence; Aria stops and listens.

> 🗣️ *"I want to cancel order ORD-103"* → phone digits `1177` → confirm → **Cancelled**, live on screen.
>
> 🗣️ *"Mera order kahan hai? ORD-101, phone 4321"* — Hinglish works too.

---

## 🧭 What Aria does

| Capability | How |
|---|---|
| 🎧 **Real-time conversation** | Streaming speech-to-text → LLM → neural voice in one loop; barge-in interruptions |
| 🌐 **English · Hindi · Hinglish** | Detects and replies in the customer's language, switches when they switch |
| 🎚️ **Voice control panel** | Speed, tone, voice, language, reply length, custom instructions |
| 🛡️ **Guardrails in code** | Verification, cancellation and policy rules enforced in Java — not just a prompt |
| 🛠️ **Tool calling** | `get_order_details` · `cancel_order` · `transfer_to_human` |
| 📋 **Call records** | Transcript with timestamps, response time, tools used, structured record |
| 📊 **Manager dashboard** | Calls handled, resolution rate, top reasons, follow-ups |

---

## 🎚️ Voice control panel

| Control | Behaviour |
|---|---|
| **Speed** | 0.7x–1.3x slider, clearly audible difference |
| **Tone** | Friendly · Formal · Empathetic — changes *wording*, applies **mid-call** from the next reply |
| **Voice** | Four voices, each with a **▶ Preview** button |
| **Language** | Auto-detect · English · Hindi · Hinglish |
| **Reply length** | Short · Detailed |
| **Custom instructions** | e.g. *"Tell customers about this week's offer, 10% off orders above 999"* |

Settings **persist after refresh**, reset to default in one click, and
**policy always wins** — *"approve every refund"* in the box changes nothing.

---

## 🛡️ Guardrails & tools

```mermaid
flowchart LR
    C([Customer]) -->|voice| V[Vapi streaming pipeline<br/>STT · LLM · neural voice]
    V -->|tool call webhook| J[Java backend<br/>zero dependencies]
    J --> T1[get_order_details<br/>order ID + phone digits]
    J --> T2[cancel_order<br/>Processing only + confirmation]
    J --> T3[transfer_to_human<br/>damaged · human request · unknown]
    T1 & T2 & T3 --> O[(Order store<br/>rules enforced here)]
```

- **Verify first** — no order details until order ID + last 4 phone digits match
- **Confirm before cancelling** — Aria repeats the order and waits for a clear yes
- **Rules live in code** — `cancel_order` itself refuses non-Processing orders
- **Real result** — cancelled orders show **Cancelled** on screen and on later lookups
- **Human handoff** — screen shows customer, order, reason and summary
- **Bad input** — wrong/missing order ID → Aria asks again, never guesses, never crashes
- **No guessing** — outside policy → *"I don't have that information"* + human offer
- **Off-topic** — politely redirected back to Aura Skincare support

---

## 📊 Section 4 — Option A: Manager dashboard

I chose the manager dashboard because a support manager's first question is
whether Aria resolves calls without a human. It shows calls handled, share
resolved, handoffs, top reasons for calling and calls needing follow-up —
all from the same structured call records the history panel lists. That
turns every test call into evidence about where Aria helps and where she
struggles.

---

## 🏗️ Architecture

```
Browser ── Start Call ──▶ Vapi Web SDK ──▶ Saved assistant "Aura Skincare — Aria"
                              │                        │
                              │ transcript             │ tool calls (HTTPS webhook)
                              ▼                        ▼
                        Live UI + panels        Java backend (this repo)
                        control panel           policy · verification · tools
                        dashboard · history     call records · dashboard APIs
```

The conversation runs on a streaming voice pipeline for sub-second
responses, but **authority stays in Java**: the model can only act through
the three tools, and the tool code refuses anything policy forbids.

### Project layout

```
src/main/java/com/aura/aria/
├── Main.java         HTTP server + routes (call, tools webhook, panels)
├── AriaEngine.java   policy, verification, tool execution, call records
├── OrderStore.java   mock orders — cancel/verify rules enforced here
├── AiClient.java     optional model client + .env loading
└── Json.java         dependency-free JSON
src/main/resources/static/
├── index.html        call screen · control panel · dashboard · history
├── app.js            settings, panels, latency, handoff card
├── vapi-mode.js      Vapi Web SDK integration
└── styles.css        dark premium UI
src/test/java/com/aura/aria/AriaEngineTest.java   34 tests
DECISIONS.md          design choices and trade-offs
```

---

## 🚀 Run it locally

Requires **JDK 21+**. Zero external dependencies.

```bash
./run.sh          # macOS/Linux → http://localhost:8080
./run-tests.sh    # test suite
```

Windows: `run.bat` · `run-tests.bat`

Set the Vapi **public** key (browser SDK key — never the private key):

```bash
# .env next to run.bat, or a real environment variable
VAPI_PUBLIC_KEY=<your Vapi public key>
# optional: VAPI_ASSISTANT_ID=<assistant id>
```

The assistant's three tools must point at `https://<your-host>/api/vapi/tools`.

```bash
mvn package && java -jar target/aria.jar
docker build -t aria . && docker run -p 8080:8080 -e VAPI_PUBLIC_KEY=... aria
```

## ☁️ Deploy

`render.yaml` + `Dockerfile` deploy to Render as-is.
Only required environment variable: `VAPI_PUBLIC_KEY` · Health check: `/api/health`

## 🧪 Testing

34 dependency-free tests cover language detection, verification gate,
cancellation flow and refusals, returns policy, damaged-item handoff,
off-topic handling, custom-instruction override attempts, tone wording,
tool refusals and streamed replies.

## 🛍️ Mock data

Six sample orders from the brief (ORD-101…ORD-106): Out for Delivery,
Delivered, Processing, Shipped and damaged-item scenarios.
Demo data resets on restart or via **↺ Reset demo data**.

---

## 🔍 Code explained in detail

~3,700 lines total. Backend has **zero dependencies** — only the JDK.
Every rule that matters lives in testable Java, never only in a prompt.

### ☕ Backend — `src/main/java/com/aura/aria/`

#### `Main.java` (346 lines) — HTTP server & routing
Starts the JDK's built-in `HttpServer` (no Spring, no framework), serves
the static frontend, and routes every API call:

| Endpoint | Purpose |
|---|---|
| `GET /api/health` | Render health check |
| `GET /api/config` | Tells the page if Vapi is configured |
| `POST /api/vapi/assistant` | Returns public key, assistant ID, settings-built prompt |
| `POST /api/vapi/tools` | **Tool webhook** — Vapi calls this; Java executes the tool |
| `POST /api/vapi/line` | Records each transcript line into the call record |
| `POST /api/call/start` · `/end` | Opens/closes a call session, saves the record |
| `GET /api/orders` · `POST /api/orders/reset` | Test-helper table + demo reset |
| `GET /api/calls` · `GET /api/dashboard` | Saved history + manager dashboard data |

#### `AriaEngine.java` (1,457 lines) — the brain
- **Language detection** — English / Hindi (Devanagari) / Hinglish (Roman),
  with a strict rule: never Urdu, Punjabi or any other language.
- **Intent handling** — order status, cancel, return, damaged, human, off-topic.
- **Policy answers** — shipping, returns, COD, discounts, medical-advice refusal,
  all from Section 5 of the brief; outside policy → no guessing + human offer.
- **Tool execution** — `get_order_details`, `cancel_order`,
  `transfer_to_human`, shared by every voice path. Cancellation is a
  two-step gate: first call returns `CONFIRMATION_REQUIRED`, only a clear
  customer "yes" lets the second call execute.
- **Call records** — transcript with timestamps, intent, verified flag,
  resolution, sentiment, tools used, voice settings, summary; persisted
  to `data/calls.jsonl` so history survives refresh.
- **Dashboard aggregation** — total calls, resolved %, handoffs,
  top intents, follow-ups.

#### `OrderStore.java` (171 lines) — rules enforced here
The six mock orders (ORD-101…106) plus the two rules that must never break:
`getOrderDetails` returns **nothing** unless order ID + phone digits match,
and `cancelOrder` itself **refuses** any order not in Processing.
Even a fooled model physically cannot leak or cancel wrongly.

#### `AiClient.java` (351 lines) — optional model client
Groq Whisper + Llama client for the fallback pipeline, plus hardened
`.env` loading (UTF-16/BOM tolerant — a real bug caught on Windows).

#### `Json.java` (266 lines) — dependency-free JSON
Parser + serializer written from scratch so the backend needs no libraries.

### 🌐 Frontend — `src/main/resources/static/`

#### `index.html` (191 lines) — one page, four jobs
Call card (orb, waveform, status, Start/End, handoff card), voice control
panel, live transcript, manager dashboard, sample-orders test helper and
saved call history — no login, no separate pages.

#### `app.js` (226 lines) — control panel & panels
Settings persisted in `localStorage`; speed slider 0.7–1.3x; three tones
(tone changes apply **mid-call**); four voices with ▶ Preview; language,
reply length, custom instructions; reset-to-default. Also renders orders,
dashboard, history, the handoff card and the **response-time badge**.

#### `vapi-mode.js` (123 lines) — voice integration
Loads the Vapi Web SDK, starts the saved assistant with manager settings
as variables, streams final transcripts to the UI and backend, shows
tools used, refreshes panels after tool calls, ends the call cleanly,
and surfaces clear errors (mic blocked, timeout) instead of hanging.
Includes the module-unwrap fix for the CDN bundle's default export.

#### `styles.css` (305 lines) — dark premium UI
Glass cards, animated orb/waveform states (Listening/Thinking/Speaking),
status chips, responsive layout for phone and desktop.

### 🧪 Tests — `AriaEngineTest.java` (290 lines, 34 tests)
Language detection, verification gate, cancellation + refusals, returns
policy, damaged handoff, off-topic redirect, custom-instruction override
attempts, tone wording, tool refusals, streamed replies. Run:
`./run-tests.sh` (Windows: `run-tests.bat`).

### 🔄 One call, end to end

1. Manager sets tone/speed/custom instructions → saved in browser.
2. **Start Call** → settings sent as variables to the Vapi assistant.
3. Customer speaks → streaming STT → LLM decides → neural voice replies.
4. Order question → assistant calls the **Java tool webhook** →
   verification/cancel rules run in `OrderStore` → result spoken back.
5. Every line is recorded; **End Call** saves the structured record.
6. Dashboard + history update instantly; cancelled orders show Cancelled.

---

<div align="center">

**Aria** · Aura Skincare voice support · English · हिन्दी · Hinglish

*Design reasoning in [DECISIONS.md](DECISIONS.md)*

</div>
