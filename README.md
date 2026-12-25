# Synapse

An offline spiking-memory experiment for Android: a C++17 SNN/HDC/LSM core, a raw
profiler, and a chat screen that only ever shows numbers it actually computed.

**SNN/HDC/LSM v0.4 · LifeHD 2-tier + reservoir · on-device teacher.** Every score,
reply and learning step is computed on the phone, with no fake replies. The network is
used for two things, both off until you start them: see
[What goes online](#what-goes-online). 256 LIF neurons (160 input / 96
assembly), 15,360 `int16` synapses with STDP, 1024-dim `int8` hyperdimensional
text encoding, 8 SNN memory slots, a LifeHD-style associative store (64 Working +
256 Long-Term slots, novelty detection, consolidation, LRU forgetting, 0 heap
after init), and a Stage 2 **LSM reservoir**: 1024 LIF neurons (819 excitatory /
205 inhibitory), 16,384 sparse recurrent synapses, rho 0.900, 2.1 % firing rate,
scaled-q operator gain, zero heap, plus an order-sensitive readout that separates
`A → B` from `B → A` where a bag of words cannot.

**Stage A** makes it learn faster without changing the answer: every int8 inner
product (HDC similarity, the 160-row stimulus projection) goes through one exact
int32 dot kernel — `vdotq_s32` when the toolchain enables ARMv8.2 dot-product,
`vmull_s8`/`vpadalq_s16` on plain NEON, the compiler-vectorised loop elsewhere —
and all of them are gated to agree with the scalar reference bit for bit. While
the phone is charging or dark and cool, background learning runs a 400/100 ms
burst instead of 100/1000 ms; the thermal guard still decides first — and an
*unknown* thermal reading is not a cool one, so it never unlocks burst.

**Stage B** adds an on-device teacher bridge. A local teacher (a quantised Qwen
0.5B the user puts on the phone, judged through the same `llama.cpp` build
Coradian uses — or the deterministic rule-based teacher when there is no model)
may judge a novel or uncertain turn, but only through a fixed five-field verdict
(`PASS`/`CORRECT`/`UNCERTAIN`/`REJECT`, correction, reward, confidence,
`originTag`) and a strict parser plus GBNF grammar. Synapse's prediction is frozen
*before* the teacher is asked, `confidence < 0.65` goes to a quarantine buffer
with zero promotions, a `USER_EXPLICIT` fact can never be overwritten, and teacher
text is always stored as a `TEACHER_HINT` — never as a fact. One batch can be
rolled back, store and engine state together.

Two destinations, and only two:

- `Chat` — Coradian-style black home, left drawer for conversation history, honest
  `on-device teacher (no cloud)` badge; every reply prints the SNN score and the
  HDC tier the text landed in.
- `Lab` — one scroll of five numbered cards:
  1. **Auto Run & background learning** — the one-touch run (teach → recall →
     gates → order separation → bench → log) with live progress, a Copy button and
     `filesDir/auto_run.log`; the background auto-learning toggle (foreground
     service with a thermal/battery guard: 100/1000 ms → burst 400/100 ms while
     charging or dark → 20/800 ms → checkpoint & pause, `filesDir/bg_learn.log`);
     and the Stage B teacher bridge line (teacher ON/OFF, queue / quarantine /
     applied / protected counters, Judge queue, Rollback last batch).
  2. **Brain state** — live WM/LTM, memories, reservoir (rate, rho, E/I, order,
     arena, `logicalStep`, the kernel this build runs); *show raw registers* adds
     the `V_mem`/`theta` scope, spike stream, `dW` table, weight grid, HDC raw
     block, neuron tap inspector and Run / Pause / +1 dt / Reset.
  3. **Bench & gates** — device latency, heap, thermal/throttling, state hashes,
     integrity counters, overflow test, log export, and the Kaya QA gates
     (Stage 0 + Stage 1 + Stage 2).
  4. **Two-phone sync** — `SYNSYNC1` export / import with the conflict preview.
  5. **Study room** — the optional `Synapse 학습방` connection, off without a server key.

## What goes online

Chat turns, memories and the engine's state are never sent. The app holds the `INTERNET`
permission for two things:

- **Teacher model download.** Only when you press the button in `Lab`: one pinned file from
  Hugging Face, checked against its SHA-256.
- **Study room (`Synapse 학습방`).** Only after you enter a server key in `Lab`. From then on
  the app reads the room at most every 5 minutes, also in the background and after a
  restart, and learns the tagged items in it. After it has handled new items it posts a
  report: a short device id, the app version, and the ids and scores of what it kept or
  skipped. Clearing the key stops all of it.

Things to know about the study room:

- The key is sent in the address of the read request (over HTTPS), and it is stored
  unencrypted in the app's private preferences.
- Everyone who has the key can post under any name, the owner's included, and the app
  learns an owner's item at once. Share the key only with people you trust.
- The report is posted under the name `Stein`, because the server accepts only the names
  it knows. It is recognised by its `[SYNAPSE-REPORT]` mark.

## Build

```bash
./tools/run_cpp_tests.sh            # full gate: snn_gate + hdc_gate + res_gate + autorun_gate + accel_gate + golden replay
./tools/fast_check.sh               # 1,000-step / 2-run fast-check + golden replay (~2-3 s)
./gradlew testDebugUnitTest assembleDebug
```

Debug only: a release build needs the owner's signing key and is not configured
here. See `HANDOFF.md` for the exact snapshot buffer layout (Stage 2 lives in
38352..38400), JNI surface, the deterministic-seed contract, the thermal guard
table, and the list of measurements still owed on a real device.
