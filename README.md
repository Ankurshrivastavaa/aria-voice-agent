# Aria — AI Voice Agent for Aura Skincare

A browser voice agent that handles customer support calls for a mock
skincare brand, built for the Datastraw AI + Tech Intern assignment.

**Live app:** https://aria-voice-agent-n7qo.onrender.com
(free tier — first load may take up to a minute to wake up)

Open the app in Chrome, click **Start Call**, allow the microphone, and
just talk. Aria tracks orders, cancels them, explains returns, and hands
off to a human when she should — in **English, Hindi and Hinglish**, with
interruptions (barge-in) supported.

Try: *"I want to cancel order ORD-103"* → phone digits `1177` → confirm.

## How it works

```
Browser (Start Call)
   │  Vapi Web SDK — streaming speech-to-text, LLM, neural voice
   ▼
Vapi assistant "Aura Skincare — Aria"
   │  tool calls over HTTPS webhook
   ▼
Java backend (this repo, zero external dependencies)
   ├── get_order_details   — requires order ID + last 4 phone digits
   ├── cancel_order        — only while Processing, confirmation required
   └── transfer_to_human   — damaged items, human requests, unknown policy
```

The conversation runs on a streaming voice pipeline for sub-second
responses, but **authority stays in Java**: verification, cancellation
rules and brand policy are enforced inside the tool code itself, so the
model cannot reveal an unverified order or cancel a shipped order even if
prompted to. Every call is recorded with a transcript and a structured
record (intent, resolution, tools used, language, sentiment).

## Run it locally

You need JDK 21+. Zero external dependencies — no Maven download needed
for the run scripts.

```bash
./run.sh          # macOS/Linux — serves http://localhost:8080
./run-tests.sh    # 34 tests: policy, verification, cancellation, tools
```

On Windows: `run.bat` and `run-tests.bat`.

Set the Vapi public key (browser SDK key — never the private key):

```bash
# .env next to run.bat, or a real environment variable
VAPI_PUBLIC_KEY=<your Vapi public key>
```

Optionally `VAPI_ASSISTANT_ID=<assistant id>` to use a different saved
assistant. The assistant's three tools must point at
`https://<your-host>/api/vapi/tools`.

With Maven / Docker:

```bash
mvn package && java -jar target/aria.jar
docker build -t aria . && docker run -p 8080:8080 -e VAPI_PUBLIC_KEY=... aria
```

## Deploy

`render.yaml` + `Dockerfile` deploy to Render as-is. The only required
environment variable is `VAPI_PUBLIC_KEY`. Health check: `/api/health`.

## Project layout

```
src/main/java/com/aura/aria/
  Main.java        HTTP server + routes (call, tools webhook, dashboard APIs)
  AriaEngine.java  policy, verification, tool execution, call records
  OrderStore.java  mock orders; cancel/verify rules enforced here
  AiClient.java    optional model client + .env loading
  Json.java        dependency-free JSON
src/main/resources/static/
  index.html       call screen + live transcript
  app.js           UI state helpers
  vapi-mode.js     Vapi Web SDK integration
src/test/java/com/aura/aria/AriaEngineTest.java
DECISIONS.md       design choices and trade-offs
```

## Mock data

Six sample orders from the brief (ORD-101…ORD-106) covering Out for
Delivery, Delivered, Processing, Shipped and damaged-item scenarios.
Demo data resets on restart.
