# Synapse

An offline spiking-memory experiment for Android: a C++17 SNN/HDC/LSM core, a raw
profiler, and a chat screen that only ever shows numbers it actually computed.

**SNN/HDC/LSM v0.4 · LifeHD 2-tier + reservoir · No LLM.** No network
permission, no model download, no fake replies. 256 LIF neurons (160 input / 96
assembly), 15,360 `int16` synapses with STDP, 1024-dim `int8` hyperdimensional
text encoding, 8 SNN memory slots, a LifeHD-style associative store (64 Working +
256 Long-Term slots, novelty detection, consolidation, LRU forgetting, 0 heap
after init), and a Stage 2 **LSM reservoir**: 1024 LIF neurons (819 excitatory /
205 inhibitory), 16,384 sparse recurrent synapses, rho 0.900, 2.1 % firing rate,
scaled-q operator gain, zero heap, plus an order-sensitive readout that separates
`A → B` from `B → A` where a bag of words cannot.

Two destinations, and only two:

- `Chat` — Coradian-style black home, left drawer for conversation history, honest
  `No LLM` badge; every reply prints the SNN score and the HDC tier the text
  landed in.
- `Lab` — one scroll of four numbered cards:
  1. **Auto Run & background learning** — the one-touch run (teach → recall →
     gates → order separation → bench → log) with live progress, a Copy button and
     `filesDir/auto_run.log`; the background auto-learning toggle (foreground
     service with a thermal/battery guard: 100/200 ms → 20/800 ms → checkpoint &
     pause, `filesDir/bg_learn.log`).
  2. **Brain state** — live WM/LTM, memories, reservoir (rate, rho, E/I, order,
     arena, `logicalStep`, the kernel this build runs); *show raw registers* adds
     the `V_mem`/`theta` scope, spike stream, `dW` table, weight grid, HDC raw
     block, neuron tap inspector and Run / Pause / +1 dt / Reset.
  3. **Bench & gates** — device latency, heap, thermal/throttling, state hashes,
     integrity counters, overflow test, log export, and the Kaya QA gates
     (Stage 0 + Stage 1 + Stage 2).
  4. **Two-phone sync** — `SYNSYNC1` export / import with the conflict preview.

## Build

```bash
./tools/run_cpp_tests.sh            # snn_gate + hdc_gate + res_gate + autorun_gate
./gradlew testDebugUnitTest assembleDebug
```

Debug only: a release build needs the owner's signing key and is not configured
here. See `HANDOFF.md` for the exact snapshot buffer layout (Stage 2 lives in
38352..38400), JNI surface, the deterministic-seed contract, the thermal guard
table, and the list of measurements still owed on a real device.
