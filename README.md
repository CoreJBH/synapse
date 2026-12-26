# Synapse

An offline spiking-memory experiment for Android: a C++17 SNN/HDC/LSM core, a raw
profiler, and a chat screen that only ever shows numbers it actually computed.

**An event-driven memory network, on the phone.** Every score, reply and learning
step is computed on the phone, with no fake replies. The network connection is used for
one thing, the model download you start yourself: see [What goes online](#what-goes-online).

- **It computes only when something arrives.** A sentence becomes 20-60 spikes, and only
  the synapses of those inputs are touched. Between sentences nothing runs.
- **It learns in one pass**, by growing synapses for the new memory (up to 1,024), and
  forgets what is used least.
- **It says when it does not know**, and the bar for that rises as it learns more.

On reworded Korean questions (ParaKQC, half never used for tuning), against 0.7.7:

| facts taught | right answers | answers to things never taught | one recall (PC) |
| --- | --- | --- | --- |
| 32 | 64.5 % → 93.6 % | 12.3 % → 4.1 % | about 0.5 ms → under 0.02 ms |
| 128 | 17.5 % → 75.8 % | 62.2 % → 4.7 % | same |
| 250 | 11.8 % → 66.0 % | 47.7 % → 5.3 % | same |

**It learns by itself.** Leave the app running and, while the phone rests, Synapse asks
its own memories questions and strengthens only the ones it missed or barely found. On
the same corpus, 128 facts went from 74.3 % right to 90.1 % after three such questions
each, asked again in wordings it had not seen; made-up answers rose from 4.4 % to 6.8 %.
Those questions were written by people. Shipped facts bring their own; for what you told
it, the on-device model writes them, and how good those are has not been measured yet.

- It starts when you open the app. The switch in `Lab` and Pause on the card turn it off,
  and it then stays off until you turn it on.
- It runs only while the phone charges or its screen is off, and only while it is cool.
  On battery that is at most six questions an hour.
- New general knowledge comes only from 109 shipped facts (`assets/facts_ko.tsv`, checked
  against the sources named in the file). The model writes questions and checks them; it
  is never asked for a fact.

Battery drain and heat have not been measured on a phone yet. It matches characters,
not meaning, and with few, similar memories it can still answer something it was never
told; `HANDOFF.md` §5v has those numbers too.

The earlier parts are still there to look at in `Lab`: 256 LIF neurons with STDP, a
1024-dim `int8` hyperdimensional store (the yardstick the network has to beat) and a
1,024-neuron LSM reservoir that tells `A → B` from `B → A`. They run only when stepped.
Every int8 inner product goes through one exact dot kernel, gated to agree with the
scalar reference bit for bit.

In the background the app looks at the phone every 30 s (every 5 s while it charges or
its screen is off, cool only), saves only what changed, and lets it sleep in between.

**Stage B** adds an on-device teacher bridge. A local model (Ternary Bonsai 2 2B, 547 MB,
Apache 2.0, downloaded once from `Lab` and run through the bundled `llama.cpp`, or the
deterministic rule-based teacher when there is no model)
may judge a novel or uncertain turn, but only through a fixed five-field verdict
(`PASS`/`CORRECT`/`UNCERTAIN`/`REJECT`, correction, reward, confidence,
`originTag`) and a strict parser plus GBNF grammar. Synapse's prediction is frozen
*before* the teacher is asked, `confidence < 0.65` goes to a quarantine buffer
with zero promotions, a `USER_EXPLICIT` fact can never be overwritten, and teacher
text is always stored as a `TEACHER_HINT` — never as a fact. One batch can be
rolled back, store and engine state together.

Two destinations, and only two:

- `Chat` — Coradian-style black home, left drawer for conversation history, honest
  `on-device teacher (no cloud)` badge; every reply prints the score of the
  memory it came from.
- `Lab` — one scroll of five numbered cards:
  1. **Learning by itself** — memories, questions asked, how many were right at the first
     try, how many were relearned and what it is doing now; the state of the model and its download; and the
     Stage B teacher bridge line (teacher ON/OFF, queue / quarantine / applied /
     protected counters, Judge queue, Rollback last batch).
  2. **Auto Run & background learning** — the one-touch run (teach → recall →
     gates → order separation → bench → log) with live progress, a Copy button and
     `filesDir/auto_run.log`; the background auto-learning toggle (foreground
     service with a thermal/battery guard that pauses it at 41 °C or below 20 %
     battery, `filesDir/bg_learn.log`).
  3. **Brain state** — live WM/LTM, memories, reservoir (rate, rho, E/I, order,
     arena, `logicalStep`, the kernel this build runs); *show raw registers* adds
     the `V_mem`/`theta` scope, spike stream, `dW` table, weight grid, HDC raw
     block, neuron tap inspector and Run / Pause / +1 dt / Reset.
  4. **Bench & gates** — device latency, heap, thermal/throttling, state hashes,
     integrity counters, overflow test, log export, and the Kaya QA gates
     (Stage 0 + Stage 1 + Stage 2).
  5. **Two-phone sync** — `SYNSYNC1` export / import with the conflict preview.

## What goes online

Chat turns, memories and the engine's state are never sent. The app holds the `INTERNET`
permission for one thing: the **model download**, only when you press the button in `Lab`.
It asks first, fetches one pinned file from Hugging Face and checks it against its SHA-256.
It uses Wi-Fi only, unless you choose mobile data for it, and goes on when you leave the
screen. A file that is already on the phone is checked and used, not fetched again.

The study room (`Synapse 학습방`) of 0.7 and 0.8 is gone. The first start of 0.9 deletes its
server key, room id and list from the phone and cancels its job. What Synapse learned there
stays.

## Build

```bash
./tools/run_cpp_tests.sh            # full gate: snn_gate + assoc_gate + hdc_gate + res_gate + autorun_gate + accel_gate + golden replay
./tools/fast_check.sh               # 1,000-step / 2-run fast-check + golden replay (~2-3 s)
./gradlew testDebugUnitTest assembleDebug
```

Debug only: a release build needs the owner's signing key and is not configured
here. See `HANDOFF.md` for the exact snapshot buffer layout (Stage 2 lives in
38352..38400), JNI surface, the deterministic-seed contract, the thermal guard
table, and the list of measurements still owed on a real device.
