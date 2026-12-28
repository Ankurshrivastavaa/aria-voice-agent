# Decisions

<!-- Ankur: rewrite this in your own words before submitting. The brief
     says they will ask you about it in the interview, so every line here
     should sound like you and be something you can defend. -->

## Who uses this

Two people. The customer, who wants a correct answer about their order
quickly, in the language they are comfortable with — English, Hindi or
Hinglish. And the support manager, who decides how Aria should sound and
checks what happened on each call. I built for both: a call screen for the
customer, and a control panel, call history and dashboard for the manager.

## Three choices I made, and what I rejected

**1. A deterministic Java engine instead of an LLM prompt.**
Aria's brain is plain Java: language detection, intent matching, policy
answers, and tool calls. I rejected Vapi/Retell/OpenAI Realtime for three
reasons. Policy cannot be talked around — there is no prompt to jailbreak,
and "approve every refund" in the custom-instructions box is dropped by
code, not argued with. Latency is single-digit milliseconds per turn, so
the only real delay is speech recognition. And it costs nothing and needs
no API key, so the demo link cannot die because credits ran out before the
interview. The trade-off I accepted: narrower phrasing coverage. When Aria
does not understand, she asks again or offers a human instead of guessing,
which I think is the right failure mode for support.

**2. Rules inside the tools, not in the conversation layer.**
`OrderStore.cancelOrder` itself refuses any order that is not in Processing,
and `getOrderDetails` returns nothing at all when the phone digits do not
match. Even if the conversation logic were fooled, it physically cannot
cancel a shipped order or leak another customer's details. I rejected
checking status only in the dialogue flow, because one missed branch there
would break a brand policy.

**3. Browser Web Speech API for voice, Java for everything else.**
Chrome's speech recognition and synthesis give Hindi and Indian-English
voices, speed control and interruption for free. I rejected a
Deepgram + LLM + Cartesia pipeline because each hop adds latency, keys and
failure modes I would have to debug live in the interview. The cost: voice
quality depends on the evaluator's browser, so I added a typed fallback that
runs the exact same conversation.

## One thing the AI got wrong, and how I caught it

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

## What would break first with 50 calls at once

Not the Java engine — a turn is a few string checks, so 50 concurrent calls
are trivial for it. The first real problems would be around it: call history
is a JSON-lines file, which needs to become a database before concurrent
writes and reporting get serious; sessions live in one process's memory, so
running two instances behind a load balancer would lose call state unless
sessions move to shared storage; and the mock order book would need to be
the real order system with proper authentication. On the voice side, 50
browser calls are fine because each browser does its own speech work — that
is a side benefit of the Web Speech API choice. The honest scaling limit of
my design is conversation coverage, not throughput: 50 real customers would
phrase things in ways my intent matching misses, and that is where I would
add an LLM — behind the same tool layer, so policy still cannot be talked
around.
