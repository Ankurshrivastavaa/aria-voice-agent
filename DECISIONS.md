<div align="center">

# 🧭 Decisions

**Why Aria is built the way she is — choices, rejected alternatives,**
**one AI mistake I caught, and what breaks first at scale.**

</div>

---

## 👥 Who uses this

Two people. The customer, who wants a correct answer about their order
quickly, in the language they are comfortable with — English, Hindi or
Hinglish. And the support manager, who decides how Aria should sound and
checks what happened on each call. I built for both: a call screen for the
customer, with call records and a manager dashboard behind it.

## ⚖️ Three choices I made, and what I rejected

**1. A streaming voice pipeline (Vapi), but behind a Java tool layer.**
My first version used browser speech recognition and a deterministic Java
engine. Testing it on a real laptop showed the listening was the weak link:
browser recognition struggles with Indian accents and Hinglish, and the
turn-taking felt slow. I then tried Whisper + Llama via Groq, which heard
much better, but a batch transcription step still added seconds before Aria
could reply. The final design uses Vapi's streaming pipeline — speech-to-text,
LLM and neural voice in one real-time loop — which is what makes the
conversation feel instant and interruptible. What I did *not* give the
model is authority: it can only act through the same three Java tools over
a webhook, cancellation still needs an explicit customer yes handled in
code, and brand policy cannot be talked around. I rejected building my own
streaming stack because the assignment is about the agent's behaviour and
guardrails, not reinventing WebRTC audio plumbing.

**2. Rules inside the tools, not in the conversation layer.**
`OrderStore.cancelOrder` itself refuses any order that is not in Processing,
and `getOrderDetails` returns nothing at all when the phone digits do not
match. Even if the conversation logic were fooled, it physically cannot
cancel a shipped order or leak another customer's details. I rejected
checking status only in the dialogue flow, because one missed branch there
would break a brand policy.

**3. One call screen, manager tools below it.**
The page leads with Start/End Call, status and a live transcript, because
the conversation is the thing being evaluated. Below it sit the voice
control panel, manager dashboard, sample orders and saved call history —
the manager's tools, visible without competing with the call. I rejected
separate pages or logins: one link, click Start, talk; scroll for the rest.

## 🐛 One thing the AI got wrong, and how I caught it

Two bugs, both caught by thinking about real speech. First, my yes/no
detection used substring matching, so "no" also matched "now", "know" and
"nothing" — a customer saying "cancel it now" could have been heard as
refusing the cancellation. I switched to word-boundary matching. Second, I
mapped Hindi digit words to numbers, but "do" (two) and "teen" (three)
collide with ordinary words, so "cancel kar do" was being rewritten before
intent matching ever saw it. I removed those mappings and kept English digit
words, which is how Chrome usually returns spoken digits anyway. Both are covered by tests now. A third bug the tests caught immediately:
my order-ID regex matcher was advanced twice, so the ID was never captured
and every lookup failed — 11 test failures, one line to fix. That is exactly
why the rules live in testable Java instead of a prompt.

## 📈 What would break first with 50 calls at once

Not the Java engine — a turn is a few string checks, so 50 concurrent calls
are trivial for it. The first real problems would be around it: call history
is a JSON-lines file, which needs to become a database before concurrent
writes and reporting get serious; sessions live in one process's memory, so
running two instances behind a load balancer would lose call state unless
sessions move to shared storage; and the mock order book would need to be
the real order system with proper authentication. On the voice side, the
streaming provider scales the audio; my server only sees tool webhooks. The honest scaling limit of
my design is cost and quota, not throughput: 50 simultaneous streaming
calls burn voice-pipeline minutes fast, so I would add per-call budgets,
queueing for non-urgent calls, and a cheaper fallback path for simple
order-status questions — still behind the same Java tool layer, so policy
cannot be talked around.


---

<div align="center">

*Back to the [README](README.md) · Try the [live app](https://aria-voice-agent-n7qo.onrender.com)*

</div>
