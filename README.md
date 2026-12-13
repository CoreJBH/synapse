# Synapse

An offline spiking-memory experiment for Android: a C++17 SNN/HDC core, a raw
profiler, and a chat screen that only ever shows numbers it actually computed.

**SNN/HDC v0.1 · No LLM.** No network permission, no model download, no fake
replies. 256 LIF neurons (160 input / 96 assembly), 15,360 `int16` synapses with
STDP, 1024-dim hyperdimensional text encoding, 8 memory slots.

- `Chat` — Coradian-style black home, left drawer, honest `No LLM` badge.
- `Brain` — live `V_mem`/`theta` scope, raw spike stream, `dW` table, weight
  grid, telemetry bar, Run / Pause / +1 dt / Reset(seed), neuron tap inspector.
- `Lab` — the Kaya QA gates (reproducibility, zero-gap/zero-drop, 1-memory
  learn & recall, restart persistence, learning-OFF ablation).
- `Bench` — device latency, heap, state hashes, integrity counters, log export.

## Build

```bash
./tools/run_cpp_tests.sh            # C++17 core gates (g++ -std=c++17)
./gradlew testDebugUnitTest assembleDebug
```

Debug only: a release build needs the owner's signing key and is not configured
here. See `HANDOFF.md` for the exact snapshot buffer layout, JNI surface, the
deterministic-seed contract, and the list of measurements still owed on a real
device.
