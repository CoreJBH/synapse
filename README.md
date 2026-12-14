# Synapse

An offline spiking-memory experiment for Android: a C++17 SNN/HDC core, a raw
profiler, and a chat screen that only ever shows numbers it actually computed.

**SNN/HDC v0.2 · LifeHD 2-tier · No LLM.** No network permission, no model
download, no fake replies. 256 LIF neurons (160 input / 96 assembly), 15,360
`int16` synapses with STDP, 1024-dim `int8` hyperdimensional text encoding, 8 SNN
memory slots, and a LifeHD-style associative store (64 Working + 256 Long-Term
slots, novelty detection, consolidation, LRU forgetting, 0 heap after init).

- `Chat` — Coradian-style black home, left drawer, honest `No LLM` badge; every
  reply prints the SNN score and the HDC tier the text landed in.
- `Brain` — live `V_mem`/`theta` scope, raw spike stream, `dW` table, weight
  grid, telemetry bar, **HDC WM/LTM telemetry**, Run / Pause / +1 dt / Reset(seed),
  neuron tap inspector.
- `Lab` — the Kaya QA gates (reproducibility, zero-gap/zero-drop, 1-memory
  learn & recall, restart persistence, learning-OFF ablation) **and the Stage 1
  HDC gates** (novelty, consolidation, LRU eviction, persistence, read-only
  query, zero heap, integration).
- `Bench` — device latency, heap, **thermal status / battery temperature /
  throttling start-to-end**, state hashes, integrity counters, HDC tier counters,
  log export.

## Build

```bash
./tools/run_cpp_tests.sh            # snn_gate + hdc_gate (g++ -std=c++17)
./gradlew testDebugUnitTest assembleDebug
```

Debug only: a release build needs the owner's signing key and is not configured
here. See `HANDOFF.md` for the exact snapshot buffer layout, JNI surface, the
deterministic-seed contract, and the list of measurements still owed on a real
device.
