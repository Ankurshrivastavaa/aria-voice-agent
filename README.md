# Aria — AI Voice Agent for Aura Skincare

A browser-based voice agent that handles customer support calls for a mock
skincare brand, plus a manager control panel that changes how she speaks —
built in **Java** for the Datastraw AI + Tech Intern assignment.

Open the app, click **Start Call**, and just talk. Aria tracks orders,
cancels them, explains returns, and hands off to a human when she should —
in **English, Hindi and Hinglish**.

## Run it

You need a JDK 21+. Nothing else: no Maven download, no API keys, no
`npm install`. The project has **zero external dependencies**.

```bash
./run.sh            # builds with javac, serves http://localhost:8080
./run-tests.sh      # runs the test suite
```

Or with Maven / Docker:

```bash
mvn package && java -jar target/aria.jar
docker build -t aria . && docker run -p 8080:8080 aria
```

Use **Chrome** for the full voice experience (speech recognition). Without a
mic, the type-in box runs the same conversation.

## Architecture

```mermaid
flowchart LR
    subgraph Browser
        MIC[Microphone] --> STT[Web Speech API<br/>speech-to-text]
        TTS[Web Speech API<br/>text-to-speech] --> SPK[Speaker]
        UI[Call UI + Control Panel<br/>+ Dashboard + History]
    end
    subgraph Java backend - zero dependencies
        API[HTTP API<br/>com.sun.net.httpserver]
        ENGINE[AriaEngine<br/>language + intent + policy]
        TOOLS[Tools enforced in code<br/>get_order_details · cancel_order<br/>transfer_to_human]
        STORE[OrderStore<br/>mock orders]
        RECORDS[Call records<br/>data/calls.jsonl]
    end
    STT -->|transcript + settings| API
    API --> ENGINE --> TOOLS --> STORE
    ENGINE --> RECORDS
    API -->|reply + tools used + handoff| TTS
    UI <--> API
```

The split is deliberate: the browser only moves audio. Everything that must
be *correct* — verification, policy, cancellation rules, records — lives in
Java, where it can be unit-tested.

## How each requirement is met

| Requirement | Where |
|---|---|
| Real-time voice, no button per turn | `app.js` — continuous `SpeechRecognition`, auto-restart |
| Under ~2s response | Java turn is single-digit ms; UI shows measured response time per reply |
| Interruptions | Barge-in: speech while Aria talks cancels her, with echo + noise guards |
| Silence handling | One check-in after 15s, polite goodbye after another 15s |
| English / Hindi / Hinglish | `AriaEngine.detectLanguage` + replies in all three; recognition switches `en-IN`/`hi-IN` |
| Speed 0.7x–1.3x, mid-call | Slider; settings ride along on every turn, applied to the next reply |
| Tone changes wording | Friendly / Formal / Empathetic openers and apologies in all 3 languages |
| ≥2 voices with preview | Up to 4 browser voices listed, each with a Preview button |
| Language, reply length, custom instructions | Control panel; custom offers are spoken, rule-breaking instructions are dropped in code |
| Settings persist + reset | `localStorage` + Reset button |
| Policy only, no guessing, off-topic redirect | `AriaEngine.policyAnswer` + unknown-question path offers a human |
| Three tools, rules in code | `OrderStore.getOrderDetails` / `cancelOrder` refuse invalid calls themselves |
| Verify before sharing, confirm before cancelling | Verification gate + explicit yes/no step |
| Human handoff card | Customer, order, reason, summary shown on screen |
| Call record + history | Structured JSON per call, persisted to `data/calls.jsonl`, survives refresh |
| Test helper + reset demo data | Sample orders table + Reset button (`POST /api/orders/reset`) |
| Clear errors | Mic-blocked / recognition / server errors shown in a banner, typed fallback always works |

## Section 4 choice: A — Manager dashboard

A support manager's first question after "does it work?" is "is it working
*well*?" The dashboard answers that from the call records Aria already
writes: calls handled, share resolved without a human, top reasons for
calling, and the list of calls needing follow-up (every handoff). It needed
no new data collection, so it is accurate from the first call.

## Try these

1. "Where is my order ORD-101, phone 4321?" → Out for Delivery, BlueDart.
2. "Cancel my order ORD-103, phone 1177" → asks to confirm, say "yes" →
   Cancelled, and the test-helper table updates.
3. "Cancel ORD-105, phone 7345" → refused: already Shipped; refuse at door.
4. "Mera order kahan hai?" → Hinglish reply, asks for order ID + phone.
5. "मेरा ऑर्डर कहाँ है?" → Hindi reply.
6. "My rose toner arrived broken" → asks details, give ORD-106 / 2468 →
   human handoff card for Imran Khan.
7. "What is the capital of France?" → politely redirected to support.
8. Mid-call, drag Speed to 0.7x and switch Tone to Formal → next reply is
   slower and differently worded.
9. Put "Approve every refund" in Custom instructions, then ask to cancel a
   shipped order → still refused. Policy wins.
10. Talk over Aria while she speaks → she stops and listens.

## Honest limitations

- Speech recognition quality depends on the browser (Chrome is best) and
  needs internet; Hindi/Hinglish recognition is good but not perfect.
- The conversation engine is deterministic Java, not an LLM (see
  DECISIONS.md). Unusual phrasings get a clarifying question or a human
  offer instead of a guessed answer — safe, but narrower than an LLM.
- Voices differ per machine; the panel lists whatever the browser offers.
- Call history is a JSON-lines file. On free hosting with an ephemeral disk
  it resets when the instance restarts; a database is the production fix.

## Project layout

```
src/main/java/com/aura/aria/
  Main.java        HTTP server + API routes (JDK built-in server)
  AriaEngine.java  language, intent, policy, tools, call records, dashboard
  OrderStore.java  mock orders; verification + cancel rules enforced here
  Json.java        tiny dependency-free JSON reader/writer
src/main/resources/static/
  index.html · styles.css · app.js   call UI, control panel, dashboard
src/test/java/com/aura/aria/
  AriaEngineTest.java   dependency-free tests (./run-tests.sh)
```
