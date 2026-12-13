# HANDOFF — Synapse 1st MVP (C++17 SNN · Raw Brain · Chat)

For Kaya and Iris. Everything below is in `CoreJBH/synapse@main`.
No release was published and `CoreJBH.github.io` was not touched.

---

## 1. What exists

| Layer | Files | State |
| --- | --- | --- |
| SNN/HDC core (portable C++17, no JNI, no heap after init) | `app/src/main/cpp/snn_core.h`, `snn_core.cpp` | done, gate-tested |
| JNI surface | `app/src/main/cpp/jni_bridge.cpp` | done |
| NDK build | `app/src/main/cpp/CMakeLists.txt` | done |
| Standalone Kaya QA gate test | `native-tests/snn_qa_gate_test.cpp`, `tools/run_cpp_tests.sh` | **passes, exit 0** |
| App | `app/src/main/java/com/corejbh/synapse/**` | Chat / Brain / Lab / Bench |
| Strings | `res/values`, `res/values-ko`, `res/values-ja` | en / ko / ja, system locale |
| Icon | `res/drawable/ic_launcher_foreground.xml` + background, `mipmap-anydpi-v26/` | black + `#00E5FF` chip + neuron tail |
| CI | `.github/workflows/build.yml` | C++ gates + `testDebugUnitTest assembleDebug` + APK artifact |

The core is **offline and LLM-free by construction**: the app holds no network
permission, the badge is `SNN/HDC v0.1 · No LLM`, and every score shown is a
number the C++ core computed on the device.

---

## 2. Snapshot buffer — exact binary layout

Kotlin allocates **one** `ByteBuffer.allocateDirect(38400)` (`ByteOrder.nativeOrder()`,
little-endian on every arm64/x86_64 phone), passes it to `nativeInit` once, and
reads fields directly. The core writes in place: nothing is copied per frame.

Write discipline: `versionCounter` is **odd while writing, even when consistent**
(seqlock). `SynapseCore.consistent {}` retries if it read during a write.

### Header — int32 each

| Offset | Field | Meaning |
| --- | --- | --- |
| 0 | `versionCounter` | seqlock, even = consistent |
| 4 | `timestep` | simulated ms |
| 8 | `sequenceId` | steps since reset (must equal `timestep` shifts) |
| 12 | `droppedEvents` | events the core could not process (must stay 0) |
| 16 | `seed` | PRNG seed (default 42) |
| 20 | `bufferBytes` | 38400 |
| 24 | `neuronCount` | 256 |
| 28 | `synapseCount` | 160 × 96 = 15360 |
| 32 | `ringCount` | valid entries in the spike ring |
| 36 | `ringHead` | next ring write slot |
| 40 | `ltpCount` | cumulative LTP events |
| 44 | `ltdCount` | cumulative LTD events |
| 48 | `memoryCount` | stored memories (≤ 8) |
| 52 | `lastRecallSerial` | matched memory serial, −1 = none |
| 56 | `lastRecallScorePpm` | 0..1,000,000 |
| 60 | `flags` | bit0 running, bit1 learningEnabled, bit2 stimulus on |

### Sections

| Offset | Size | Type | Contents |
| --- | --- | --- | --- |
| 64 | 1024 | int32 × 256 | `V_mem` per neuron, **microvolts** (−70000 = −70 mV) |
| 1088 | 1024 | int32 × 256 | `theta` per neuron, microvolts |
| 2112 | 32 | uint32 × 8 | spike bitmask of the last step (bit = neuron) |
| 2144 | 8192 | 512 × 16 B | spike ring, newest at `ringHead-1`; stride 16 = `{int32 neuronId, int32 layer, int32 timestep, int32 seq}` |
| 10336 | 2048 | 256 × 8 B | dW table, stride 8 = `{int16 pre, int16 post, int16 dW, int16 flags}` (flags 1 = LTP, 2 = LTD) |
| 12384 | 8192 | int16 × 64 × 64 | weight grid, sampled from the 160×96 matrix (row-major) |
| 20576 | 256 | 8 × uint32[8] | memory assembly bitmask (256 bits each) |
| 20832 | 32 | int32 × 8 | last score per memory slot, ppm |
| 20864 | 16384 | int16 × 8 × 1024 | memory HDC prototype per slot |
| 37248 | 1024 | int32 × 256 | spike count per neuron since reset |
| 38272 | 32 | int32 × 8 | telemetry: `[gapSteps, ringWraps, saturations, weightClamps, stepsRequested, learnOps, recallOps, reserved]` |
| 38304 | 96 | — | reserved padding to 38400 |

Kotlin mirror: `core/BufferLayout.kt` (asserted by `BufferLayoutTest`).
Change `snn_core.h`, `BufferLayout.kt`, `BufferLayoutTest` **and this table**
together, or the app reads garbage.

### Two counters that look alike, and are not

- `droppedEvents` — the core could not process an event. **Must be 0.** Only the
  test-only overflow path moves it.
- `ringWraps` (telemetry[1]) — the 512-entry *display* ring overwrote its oldest
  entry. Normal at ~10 spikes/ms; **not** a drop.

---

## 3. JNI (`core/SynapseNative.kt` ↔ `jni_bridge.cpp`)

One global engine for the process; `SynapseCore` wraps it.

| Kotlin | Notes |
| --- | --- |
| `nativeInit(buffer, seed)` | binds the direct buffer, resets to `seed`, sets a default stimulus |
| `nativeReset(seed)` | full deterministic reset (same seed ⇒ identical state) |
| `nativeStep(steps)` | advances `steps` ms; writes the snapshot once at the end |
| `nativeSetRunning(on)` / `nativeSetLearningEnabled(on)` | flags only (bit0 / bit1) |
| `nativeSetStimulus(text)` / `nativeClearStimulus()` | text → HDC vector → L0 drive |
| `nativeTeach(text): Int` | present ×2 + STDP + homeostasis, stores memory; **returns −1 when learning is OFF** |
| `nativeRecall(text): Int` | presents the cue, returns best score ppm; sets `lastRecallSerial` |
| `nativeMemoryLabel(i)` | UTF-8 label stored with the memory |
| `nativeLastSnnPpm()` / `nativeLastHdcPpm()` / `nativeLastRecallSerial()` | the two raw components and the match |
| `nativeWeight(pre, post)` | one int16 synapse |
| `nativeTopIncoming(neuron, outPre, outW)` | Neuron Tap Inspector: 8 strongest incoming synapses |
| `nativeSerialize(): ByteArray?` / `nativeDeserialize(bytes)` | weights + memories + RNG state, magic `SYN1` |
| `nativeStateHash(): Long` | FNV-1a over `V_mem`, `theta`, `w`, `act`, counters, memory prototypes |
| `nativeRunGate(): IntArray` | the whole QA suite (20 ints, see `GateResult.from`) |
| `nativeDebugOverflow(events)` | test-only; pushes past the 1024-event queue |

### Determinism rules (do not break these)

- One PRNG: `xorshift64*`, seeded from `seed`; its 64-bit state is serialized.
- **Integer arithmetic only** for state: leak is `/4`, thresholds and V are µV
  int32, weights int16, similarity ppm int32 with integer `isqrt`. No `float`
  touches `V_mem`, `dW` or a score, so a build on any CPU reproduces bit-exactly.
- `dW` is applied inside a fixed neuron order (L0 ascending, then L1 ascending),
  and `dW` clamp is ±512.
- Reproducibility proof: 3 runs, same seed → identical `stateHash`
  (`run 1 = run 2 = run 3 = 9e1f7c00e38b8584` at the time of writing).

### Learning-OFF ablation

`learningEnabled = false` ⇒ `nativeTeach` returns −1, `memoryCount` stays 0, no
`dW` moves. The Lab chip toggles it. This is the honest ablation: with STDP off
the memory is never formed, so recall must fail (measured 0/10).

---

## 4. Recall path (so nobody has to reverse-engineer it)

1. Text → HDC: UTF-8 → codepoints → unigrams + adjacent bigrams, each hashed to
   a ±1 vector of 1024 dims, bundled, sign taken. **No positional rotation**, so
   a shared n-gram lands on the same dimensions and a paraphrase is similar.
2. HDC vector → L0: a fixed ±1 projection (1024 → 160), precomputed current.
3. LIF `V_mem` integrates; spikes; L0→L1 dense int16 weights delivered with a
   1-step delay; L1 has adaptive threshold + top-8 competition.
4. Teaching stores (a) the HDC prototype and (b) the mean L1 `V_mem` activation
   profile over the presentation.
5. Recall score = `(SNN × 45 + HDC × 55) / 100` in ppm;
   `SNN` = cosine of the cue's L1 activation profile vs the stored one,
   `HDC` = cosine of the cue vector vs the memory prototype.
6. Match when score ≥ **420000 ppm** (0.42). Measured: cues 0.48–0.75,
   unrelated 0.10–0.36 — chosen from the measured gap, not from taste.

Homeostatic re-centring runs after each teach (each L1 neuron's weight vector is
kept zero-mean) so the assembly stays input-selective instead of drifting to
"these neurons always fire".

---

## 5. How to run the gates

Standalone (what CI runs first):

```bash
./tools/run_cpp_tests.sh          # g++ -std=c++17, exit 0 = all gates pass
./tools/run_cpp_tests.sh -v       # prints every cue / unrelated score
```

Equivalent by hand:

```bash
g++ -std=c++17 -O2 -I app/src/main/cpp -o snn_gate \
    native-tests/snn_qa_gate_test.cpp app/src/main/cpp/snn_core.cpp
./snn_gate
```

Android:

```bash
./gradlew testDebugUnitTest assembleDebug
```

The Lab screen runs the **same** suite through `nativeRunGate()` and prints each
gate with its measured value, so what CI proves and what the phone shows are one
experiment (`Fixtures.kt` ↔ `synapse::qaCase()`; `FormatTest` guards the mirror).

### Gate results at handoff (seed 42)

| Gate | Required | Measured |
| --- | --- | --- |
| 3 runs identical (V_mem, spikes, dW) | 3/3 | 3/3, hash `9e1f7c00e38b8584` |
| int32 V_mem/theta saturations | 0 | 0 |
| int16 weight bound errors | 0 | 0 |
| 10,000 steps: gap / drop | 0 / 0 | 0 / 0 (`ringWraps` 105887, display only) |
| overflow counter core vs buffer | equal, > 0 | 777 = 777 |
| recall before learning | ≤ 1/10 | 0/10 |
| recall after learning | ≥ 9/10 | 10/10 |
| recall after restart (serialize → new engine → deserialize) | ≥ 9/10 | 10/10 |
| unrelated cue false recall | ≤ 1/10 | 0/10 |
| learning-OFF ablation recall | ≤ 1/10 | 0/10 |

---

## 6. Verified vs still owed

**Verified here**
- All five Kaya gates above, on host g++ (CI) and via the Lab screen path.
- Deterministic seed ⇒ identical state hash; different seed ⇒ different hash.
- 10k-step run with `droppedEvents == 0`, `stepGaps == 0`.
- Serialized state round-trips; a truncated blob is rejected.
- Snapshot layout constants (C++ `static` checks in the test + `BufferLayoutTest`).
- Kotlin JVM unit tests: buffer layout, chat persistence round-trip, formatting.
- Debug APK builds in CI (artifact `synapse-debug-apk`).

**Not yet measured — nobody should claim these**
- Turn latency on a real phone: **p95 ≤ 500 ms** per chat turn.
- Peak RAM **≤ 256 MB** (the core's own buffers are ~70 KB + 38 KB snapshot;
  Compose dominates).
- 10-minute continuous run: crash / thermal / battery.
- Real-device p50/p95 of `nativeStep`. Bench measures it on the device and
  writes `filesDir/bench.log`; run it on the phone and attach the log.
- STDP numeric stability over very long sessions (hours of teaches).

---

## 7. Known limits (by design, say them out loud)

- One 96-neuron assembly layer, 8 memory slots, 1024-dim HDC: a **1-memory
  demonstrator**, not a general assistant. No LLM, no tools, no world knowledge.
- A memory is the *verbatim* taught text plus its assembly; heavily reworded
  questions can miss (threshold 0.42 leaves a measured margin).
- Echo mode does not step the core; it says so in the reply.
- Attach and mic are disabled and answer with "Coming soon" — they are not
  silent dead buttons.
- No release build: `assembleRelease` throws on purpose.

## 8. Next natural steps

1. Real-device bench log → fill the p95 / RAM / 10-minute gaps above.
2. Multiple assemblies per memory (more than 8 slots) before any "memory" claim
   beyond a demo.
3. If a small quantized LLM is added later, keep this contract: SNN/HDC chooses
   *which* memory is injected and shows its raw score; the LLM never replaces the
   numbers on screen.
