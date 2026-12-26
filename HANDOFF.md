# HANDOFF — Synapse MVP + Stage 1 + Stage 2 + Stage A + Stage B (+ fix pass) + two-phone sync + the Qwen 0.5B teacher + the in-app model download + the v0.6.2 stop/exit pass + the v0.6.3 wake lock / teacher-ANR pass + the v0.6.4 confidence-gate / wake-lock-generation pass + the v0.6.5 NaN-signal / duplicate-return pass + the v0.6.6 progress / thermal-drain-hold / teacher-latency pass + the v0.6.7 async teacher-drain pass + the v0.6.8 int64-counter / v3-migration / natural-language Chat pass + the v0.6.9 Chat-send coordinator pass (C++17 SNN · LifeHD 2-tier HDC · LSM reservoir · NEON int8 dot · burst learning · fast-check · on-device teacher bridge · **llama.cpp teacher engine with GBNF and telemetry** · **one-button, checksum-verified Qwen download** · Chat + Lab (2 destinations, 4 cards) · Auto Run · Background learning · SYNSYNC1 · approved splash · **live teacher rows · background cycle counter · Stop / Exit from the running state** · **PARTIAL_WAKE_LOCK `Synapse:BgLearning` · lock-free teacher status / drain** · **content-only, post-mask teacher log-probability · PASS anchored to the fact it reinforces · wake-lock generation tokens** · **guard decision shown before the cycle ends · THROTTLE holds the teacher drain · 4 threads / 512 ctx / early JSON stop**) 

For Kaya and Iris. Everything below is in `CoreJBH/synapse@main`.
No release was published and `CoreJBH.github.io` was not touched.

---

## 1. What exists

| Layer | Files | State |
| --- | --- | --- |
| SNN/HDC core (portable C++17, no JNI, no heap after init) | `app/src/main/cpp/snn_core.h`, `snn_core.cpp` | done, gate-tested |
| **Event-driven memory network** (1,024 memories, one-shot; what Chat remembers with since 0.8.0) | `app/src/main/cpp/assoc_net.h`, `assoc_net.cpp` | done, gate-tested, §5v |
| **Stage 1 LifeHD 2-tier HDC memory** (WM 64 + LTM 256, int8, fixed arena) | `app/src/main/cpp/hdc_memory.h`, `hdc_memory.cpp` | done, gate-tested |
| **Stage 2 LSM reservoir** (1024 LIF, 819 E / 205 I, CSR k = 16, order readout) | `app/src/main/cpp/reservoir.h`, `reservoir.cpp` | done, gate-tested |
| **Stage A int8 dot** (one exact int32 dot; `vdotq_s32` / `vmull` / scalar) | `app/src/main/cpp/accel.h`, `accel.cpp` | done, parity-gated on host **and** aarch64 |
| **Stage A burst + fast-check** (400/100 ms while calm; 1-3 s regression run) | `core/ThermalGuard.kt`, `bg/BgLearningService.kt`, `tools/fast_check.sh`, `native-tests/golden_replay_test.cpp` | done, 17 JVM tests + golden replay |
| JNI surface | `app/src/main/cpp/jni_bridge.cpp` | done |
| NDK build | `app/src/main/cpp/CMakeLists.txt` | done (arm64-v8a, armeabi-v7a, x86, x86_64) |
| Standalone Kaya QA gate tests | `native-tests/snn_qa_gate_test.cpp`, `native-tests/hdc_memory_gate_test.cpp`, `native-tests/reservoir_gate_test.cpp`, `native-tests/autorun_gate_test.cpp`, `native-tests/accel_gate_test.cpp`, `native-tests/golden_replay_test.cpp`, `native-tests/teacher_prompt_test.cpp`, `native-tests/teacher_logprob_gate_test.cpp`, `tools/run_cpp_tests.sh`, `tools/fast_check.sh` | **all eight pass, exit 0** (71 checks in the full gate) |
| One-touch Auto Run (teach → recall → gates → bench → log) | `core/AutoRun.kt`, `ui/AutoRunPanel.kt`, **Lab card ①** | done, recall accounting gate-tested |
| **Two-phone state sync** (`SYNSYNC1` envelope, preview, atomic apply + rollback, SAF export/import) | `core/StateSync.kt`, `core/AndroidSync.kt`, `ui/SyncSection.kt` | done, 18 JVM tests (§2d) |
| **Approved splash** (12+ system splash + Compose wordmark frame) | `res/drawable-nodpi/synapse_splash.png`, `drawable/splash_window.xml`, `values-v31/themes.xml`, `ui/Splash.kt` | done (§2e) |
| Background auto-learning + thermal/battery guard | `bg/BgLearningService.kt`, `bg/BgLearningSwitch.kt`, `core/BgLearningController.kt`, `core/ThermalGuard.kt`, `SynapseApplication.kt` | done, guard + pause contract unit-tested |
| Single core worker (all native calls serialized) |  `core/AutoRun.kt` (`CoreWorker`) | done |
| **In-app model download** (one pinned artifact: `.part` → `GGUF` magic + SHA-256 → atomic rename; retry, cancel, progress, `MODEL_READY` on completion) | `teacher/TeacherModelDownload.kt`, Lab ① `TeacherBlock`, `teacher/LlamaTeacher.preload()`, `SynapseApplication.reloadTeacherModel(warmUp)` | done, 21 JVM tests (§2j, v0.6.1) |
| **v0.6.2 stop / exit + live rows** (Stop a run in flight, Exit from the shade card **and** Lab, live teacher rows, a background cycle counter on the card) | `core/ExitPlan.kt`, `core/BgProgress.kt`, `core/BgCycleGuard.kt`, `core/TeacherLiveStatus.kt`, `ExitApp.kt`, `ui/AutoRunPanel.kt`, `ui/LabScreen.kt`, `bg/BgLearningService.kt`, `MainActivity.kt` | done, 26 JVM tests (§5f) |
| **v0.6.3 wake lock + teacher ANR fix** (`PARTIAL_WAKE_LOCK` `Synapse:BgLearning` held only while learning and released at once on Cooldown / pause / stop / timeout / destroy / loop `finally`; `TeacherBridge.status()` lock-free via atomic snapshot and `drain()` no longer holds the bridge monitor during `engine.judge(...)`; Lab pulse reads off the main thread) | `core/WakeLockPolicy.kt`, `bg/AndroidWakeLock.kt`, `bg/BgLearningService.kt`, `core/ThermalGuard.kt`, `core/TeacherBridge.kt`, `ui/LabScreen.kt`, `AndroidManifest.xml` | done, 17 JVM tests (§5g; the lease API changed in v0.6.4 — §5h) |
| **v0.6.4 confidence gate + wake-lock generation** (teacher `meanLogprob` over the `correction`'s tokens only and after the grammar's mask; a `PASS` anchored to the fact it would reinforce and capped by that anchor, so a claim of 0.95 with nothing behind it cannot clear `0.65`; `BgWakeLockLease` with `synchronized` state, monotonic `generation`, `WakeToken`, `releaseAll()` and a counted `staleReleases`; a wake-lock failure is recorded in Lab (`bg_wake_error` row) / `bg_learn.log` / logcat instead of swallowed) | `core/TeacherCalibration.kt`, `core/TeacherBridge.kt`, `teacher/LlamaTeacher.kt`, `teacher/NativeLlama.kt`, `app/src/main/cpp/llama_jni.cpp`, **new** `app/src/main/cpp/teacher_logprob.{h,cpp}`, **new** `native-tests/teacher_logprob_gate_test.cpp`, `core/WakeLockPolicy.kt`, `core/BgProgress.kt`, `bg/BgLearningService.kt`, `ui/AutoRunPanel.kt`, `res/values*/strings.xml`, `tools/run_cpp_tests.sh`, `app/src/main/cpp/CMakeLists.txt` | done, 315 JVM tests + 8 C++ gates (§5h) |
| **v0.6.5 NaN token signal + duplicate return** (`BgWakeLockLease.apply()` duplicate unreachable `return acquire()` removed; a `CORRECT` with a NaN / ±inf / missing token mean inside a reported signal calibrates to 0 and is quarantined as `invalid-token-signal` instead of passing on claim + anchor) | `core/WakeLockPolicy.kt`, `core/TeacherCalibration.kt`, `core/TeacherBridge.kt`; tests `TeacherCalibrationTest`, `TeacherBridgeTest`, `LlamaTeacherTest`; `app/build.gradle.kts` | done, 320 JVM tests + 8 C++ gates (§5i) |
| **v0.6.7 device report `[device-20261219-0727]`** (the Wake-Sleep teacher drain is taken **off the learning cycle** and off `CoreWorker`: `BgTeacherDrain` runs one single-flight drain on `Dispatchers.IO` after `runCycle()` and `WakeSleep.shouldDrain` is true; a 52 s Qwen judge no longer freezes the counter at `#12`; `SynapseTeacherCore` serializes the short drain-time engine touches through `CoreWorker` (with an `onCoreThread` re-entrancy path for rollback), `settleCase` is split into monitor phases so the bridge monitor is never held across `CoreWorker`, and a drain of the queue is abortable/requeued on Pause/Stop/Auto Run; `draining` is shown on `BgProgressBoard` / `TeacherStatus` / Lab / Auto Run panel (en/ko/ja)) | `core/BgTeacherDrain.kt` (new), `core/AndroidTeacher.kt`, `core/AutoRun.kt` (`CoreWorker`), `core/TeacherBridge.kt`, `core/BgProgress.kt`, `bg/BgLearningService.kt`, `SynapseApplication.kt`, `ui/LabScreen.kt`, `ui/AutoRunPanel.kt`, `res/values*/strings.xml`; tests `TeacherDrainTest` (new), `BgProgressTest`; `app/build.gradle.kts` | done, 337 JVM tests + 8 C++ gates / 74 checks (§5k) |
| **v0.6.8 device report `[chat-20261219-0934]` / `[chat2-20261219]`** (the 32-bit counter wrap fixed: `timestep`/`sequenceId`/`ltp`/`ltd` are `int64_t`/`Long`, saturating at `INT64_MAX`; `SYN1` v4 writes the four int64 counters after the int32 mirrors, and a legacy v3 blob is migrated on load with `static_cast<uint32_t>(raw_i32)` without touching memories/WM/LTM/weights; snapshot buffer 38400 → 38432 with the int64 block; `SyncEnvelope.logicalStep` Long. Chat replies are natural language: `ChatResponder` quotes a recalled memory, acknowledges a taught declaration, or says honestly that it does not know (no-match never invents); the debug ledger is message `meta` only, collapsed behind `Details`, never the bubble body. Optional Qwen auxiliary via `LlamaTeacher.tryReply` — `ReentrantLock.tryLock` + a 1.2 s native timeout + `session->busy` CAS, so a teacher drain judge means an instant recall fallback; `llama_jni.cpp nativeReply` free-form sampling. Strings en/ko/ja) | `core/ChatReply.kt` (new), `core/ChatTurnFlow.kt` (new), `core/EngineCounters.kt` (new), `core/AndroidChat.kt` (new), `core/ChatStore.kt` (`meta`), `ui/ChatScreen.kt`, `ui/Format.kt` (`groupDigits(Long)`), `core/BufferLayout.kt`, `core/SynapseCore.kt`, `core/StateSync.kt`, `core/AndroidSync.kt`, `core/TeacherBridge.kt` (`BeforeSnapshot.hdcLabel/hdcMaxPpm`), `core/TeacherWiring.kt` (`chatTurn` passes the pinned snapshot), `core/AndroidTeacher.kt`, `teacher/LlamaTeacher.kt`, `teacher/LlamaRuntime.kt`, `teacher/NativeLlama.kt`, `app/src/main/cpp/snn_core.{h,cpp}`, `app/src/main/cpp/jni_bridge.cpp`, `app/src/main/cpp/llama_jni.cpp`, `res/values*/strings.xml`, `native-tests/snn_qa_gate_test.cpp`, `native-tests/reservoir_gate_test.cpp`, `native-tests/golden_replay_test.cpp`, `native-tests/golden/replay_v046.txt`; tests `ChatReplyTest` (new), `ChatTurnFlowTest` (new), `EngineCountersTest` (new), `BufferLayoutTest`, `StateSyncTest`, `LlamaTeacherTest`; `app/build.gradle.kts` | done, 370 JVM tests + 8 C++ gates / 101 checks (§5l) |
| **v0.6.9 Chat-send coordinator** (`0.6.8-teacher` sent `"마"` and only the user bubble showed: the send coroutine lived in `ChatScreen`'s `rememberCoroutineScope()`, which `App.kt` cancelled when `when (screen)` unmounted Chat on a `Chat → Lab → Chat` switch, and the `try … finally` had no `catch`. New `ChatSendCoordinator` lives on `SynapseApplication` with its own scope: the user bubble is appended and a `revision` `StateFlow` bumped synchronously so Chat shows it at once; `sending` is a `StateFlow<Set<String>>` per conversation; the turn is the unchanged `ChatTurnFlow.prepare` + `finish` via `chatTurnRunner`; any non-cancellation `Throwable` appends a clean fallback sentence (`chat_reply_error`, error detail in `meta` only) and always clears `sending`) | new `core/ChatSendCoordinator.kt`, `core/AndroidChat.kt` (`chatReplyStrings` / `chatSendStrings` / `chatTurnRunner`), `ui/ChatScreen.kt`, `ui/App.kt`, `SynapseApplication.kt`, `res/values*/strings.xml`, `app/build.gradle.kts`; tests `ChatSendCoordinatorTest` (new), `ChatReplyTest` | done, 379 JVM tests + 8 C++ gates (no C++ change) (§5m) |
| **v0.6.6 device report `[device-20261219-0220]`** (the guard's decision is shown on `BgProgressBoard` the moment it is made — `onDecision` — and PAUSE reads `cooldown · paused` instead of `run 0/rest 0`; `WakeSleep` never drains on cycle 0 or on THROTTLE, `BATCH` 4 → 1; a thermal hold is named on the Lab rows and in `bg_learn.log` as `event=teacher-drain-paused reason=THROTTLE` / `teacher-drain-resumed`; `LlamaTeacher` 4 threads / 512 context / 96 tokens; `llama_jni.cpp` applies the grammar on its own, compacts the masked `-inf` entries before penalties/top_k/top_p, reuses its two vectors, and **breaks as soon as the first complete JSON object closes**; `teacher.log` gains one line per judged case with `outcome=` and `reason=`) | `core/BgProgress.kt`, `core/ThermalGuard.kt`, `core/TeacherWiring.kt`, `bg/BgLearningService.kt`, `core/TeacherBridge.kt`, `teacher/LlamaTeacher.kt`, `app/src/main/cpp/llama_jni.cpp`, `ui/AutoRunPanel.kt`, `ui/LabScreen.kt`, `res/values*/strings.xml`, `native-tests/teacher_prompt_test.cpp`; tests `BgProgressTest`, `TeacherWiringTest`, `LlamaTeacherTest`, `AutoRunTest`; `app/build.gradle.kts` | done, 331 JVM tests + 8 C++ gates / 74 checks (§5j) |
| App | `app/src/main/java/com/corejbh/synapse/**` | **Chat / Lab only** (v0.4.2: Lab holds 4 cards — Auto Run · Brain state · Bench & gates · Sync) |
| Strings | `res/values`, `res/values-ko`, `res/values-ja` | en / ko / ja, system locale (download states included) |
| Icon | `res/drawable/ic_launcher_foreground.xml` + background, `mipmap-anydpi-v26/` | black + `#00E5FF` chip + neuron tail |
| CI | `.github/workflows/build.yml` | **unchanged**: C++ full gate (eight binaries, `teacher_gate` and `teacher_logprob_gate` included through `tools/run_cpp_tests.sh`) + `testDebugUnitTest assembleDebug` + APK artifact. The Stage A additions (a fast-check step and a 4-ABI dot-body compile probe) are prepared in `handoffs/…/ci-build.yml.stage-a.proposed` — see §2f |

The core is **offline by construction**: no score, no chat turn and no learning
step reads or writes the network, and every number shown is one the C++ core
computed on the device.

There is an optional language model, and it is local: Ternary Bonsai 2 2B through
llama.cpp on the CPU (§5w; until 0.8.0 it was a Qwen 0.5B, §2i). It writes quiz
questions and judges; with no model on the phone the deterministic rule-based teacher
runs, and only the shipped questions are asked.

Lab ① has the button that fetches that one pinned file from Hugging Face, verifies its
SHA-256 and only then lets it become a model (§2j). That is the single reason
`android.permission.INTERNET` is in the manifest: no other code path opens a socket
(the study room of 0.7 and 0.8 is gone), and nothing about the user is sent with the
request.

### Debug signing — one fixed key (v0.4.1-sync and later)

`app/debug.keystore` is committed on purpose. It is a throwaway **debug-only**
key, not a production key: `assembleRelease` still throws, and nothing signed
with it may be published.

| Field | Value |
| --- | --- |
| File | `app/debug.keystore` (PKCS12, 2048-bit RSA, valid 10,000 days) |
| Alias / store + key password | `androiddebugkey` / `android` |
| Subject | `CN=Synapse Debug, O=CoreJBH, C=KR` |
| **SHA-256 cert fingerprint** | `5C:37:85:17:C8:FC:BE:32:88:09:E0:66:F0:EC:75:DF:EA:A7:CF:68:33:72:EC:29:9C:5B:15:C2:3C:E8:44:9C` |
| SHA-1 cert fingerprint | `72:D9:70:D4:38:14:AF:07:65:AB:BA:91:57:D3:DA:F0:28:C3:4C:D9` |

`app/build.gradle.kts` binds `signingConfigs.getByName("debug")` to that file, so a
CI runner and a local machine produce the **same** debug signature — a new APK
installs over an older one (`adb install -r`) instead of failing with
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`. No repository secret is needed.

Print the signature of any APK (`keytool -printcert -jarfile` reports "Not a
signed jar file" because minSdk 26 means v2-only signing):

    apksigner verify --print-certs app/build/outputs/apk/debug/app-debug.apk

If the key must be rotated, every installed debug build has to be uninstalled
once first — the signature change is exactly the failure this file prevents.

---

## 2. Snapshot buffer — exact binary layout

Kotlin allocates **one** `ByteBuffer.allocateDirect(38432)` (`ByteOrder.nativeOrder()`,
little-endian on every arm64/x86_64 phone), passes it to `nativeInit` once, and
reads fields directly. The core writes in place: nothing is copied per frame.
(v0.6.8 appended the 32-byte int64 counter block at 38400; the first 38,400 bytes
keep their old layout.)

Write discipline: `versionCounter` is **odd while writing, even when consistent**
(seqlock). `SynapseCore.consistent {}` retries if it read during a write.

### Header — int32 each

| Offset | Field | Meaning |
| --- | --- | --- |
| 0 | `versionCounter` | seqlock, even = consistent |
| 4 | `timestep` | **int32 saturated mirror** of `timestep64` (capped at INT32_MAX, never negative) |
| 8 | `sequenceId` | **int32 saturated mirror** of `sequenceId64` |
| 12 | `droppedEvents` | events the core could not process (must stay 0) |
| 16 | `seed` | PRNG seed (default 42) |
| 20 | `bufferBytes` | 38432 |
| 24 | `neuronCount` | 256 |
| 28 | `synapseCount` | 160 × 96 = 15360 |
| 32 | `ringCount` | valid entries in the spike ring |
| 36 | `ringHead` | next ring write slot |
| 40 | `ltpCount` | **int32 saturated mirror** of `ltp64` (see the int64 block below) |
| 44 | `ltdCount` | **int32 saturated mirror** of `ltd64` |
| 48 | `memoryCount` | stored memories (≤ 1,024 since 0.8.0) |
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
| 20576 | 256 | 8 × uint32[8] | reserved, zero since 0.8.0 (was: memory assembly bitmask) |
| 20832 | 32 | int32 × 8 | reserved, zero since 0.8.0 (was: last score per slot) |
| 20864 | 16384 | int16 × 8 × 1024 | reserved, zero since 0.8.0 (was: HDC prototype per slot) |
| 37248 | 1024 | int32 × 256 | spike count per neuron since reset |
| 38272 | 32 | int32 × 8 | telemetry: `[gapSteps, ringWraps, saturations, weightClamps, stepsRequested, learnOps, recallOps, driveClamps]` |
| 38304 | 48 | int32 × 12 | **Stage 1 HDC telemetry** (see the table below) |
| 38352 | 48 | int32 × 12 | **Stage 2 reservoir telemetry** (see §2c) |
| 38400 | 32 | int64 × 4 | **v0.6.8 int64 counters** `{timestep, sequenceId, ltp, ltd}` — appended after Stage 2 |

### int64 counters (v0.6.8)

`t=15억` (`[chat2-20261219]`: `t=1586237816`, `LTP -1638779978 / LTD -538303958`)
overflowed the old signed 32-bit counters and wrapped negative. They are now
`int64_t` in C++ and `Long` in Kotlin, in a block appended after the reservoir
telemetry (same seqlock write):

| Offset | Field | Meaning |
| --- | --- | --- |
| 38400 | `timestep` (int64) | simulated ms — saturates at `INT64_MAX` |
| 38408 | `sequenceId` (int64) | steps since reset — saturates at `INT64_MAX` |
| 38416 | `ltpCount` (int64) | cumulative LTP events — saturates at `INT64_MAX` |
| 38424 | `ltdCount` (int64) | cumulative LTD events — saturates at `INT64_MAX` |

The int32 header fields at 4/8/40/44 remain (saturated at `INT32_MAX`)
as mirrors; `SynapseCore.timestep()/sequenceId()/pdLtp()/pdLtd()` read the int64 block
(`ByteBuffer.getLong`). `SyncEnvelope.logicalStep` is `Long` too; `groupDigits(Long)`
formats them.

**Saved-state migration** (0.8.0 is **v5**, §5v; this is the v3 → v4 step it still applies): `SYN1` is now **v4**. v4 writes the same 16 int32 counters
(mirrors) followed by the 4 int64 values, then the unchanged SNN/HDC/reservoir
payload. A v3 blob (the phone's existing `snn_state.bin`) is still accepted: its
wrapped counters are recovered with `static_cast<uint32_t>(raw_i32)` → `int64_t`
(`-1638779978` → `2656187318`, `-538303958` → `3756663338`) while memories, WM/LTM
and weights are read from the same offsets untouched; the next save writes v4.
A negative v4 wide counter is rejected as corrupt. `EngineCounters.kt` is the same
rule in Kotlin (`EngineCountersTest`); the C++ gate `snn_gate [6]` builds a real v3
blob from v4 and checks the recovery, the intact memory and saturation at
`INT64_MAX`. `stateHash()` now hashes the 64-bit counters, so the golden
`engine_state_hash` was re-recorded (`58095d2c8dcd6f02` → `199871ecac2745b2`); every
other golden field is unchanged (ltp 89582, ltd 104781, recall 9/10).

### HDC 2-tier telemetry block (`layout::kHdcTelemetry`, int32)

| Offset | Field | Meaning |
| --- | --- | --- |
| 38304 | `wmUsed` | occupied Working Memory slots |
| 38308 | `wmCap` | 64 |
| 38312 | `ltmUsed` | occupied Long-Term Memory slots |
| 38316 | `ltmCap` | 256 |
| 38320 | `lastNovelty` | 1 = the last `teach()` allocated a new WM slot |
| 38324 | `lastMaxPpm` | max cosine over both tiers of the last remember/query |
| 38328 | `promotions` | cumulative WM → LTM promotions |
| 38332 | `evictions` | cumulative LRU evictions (both tiers) |
| 38336 | `hdcDim` | 1024 |
| 38340 | `hdcRamBytes` | `sizeof(HdcMemory)` = 389,184 |
| 38344 | `lastTier` | 0 none, 1 WM, 2 LTM |
| 38348 | `lastTag` | stable tag id of the matched slot, −1 = none |

Kotlin mirror: `core/BufferLayout.kt` (asserted by `BufferLayoutTest`).
Change `snn_core.h`, `BufferLayout.kt`, `BufferLayoutTest` **and this table**
together, or the app reads garbage.

### Two counters that look alike, and are not

- `droppedEvents` — the core could not process an event. **Must be 0.** Only the
  test-only overflow path moves it.
- `ringWraps` (telemetry[1]) — the 512-entry *display* ring overwrote its oldest
  entry. Normal at ~10 spikes/ms; **not** a drop.

---

## 2b. Stage 1 — LifeHD 2-tier HDC memory (`hdc_memory.h/.cpp`)

An associative store that sits beside the SNN, shares its encoder, and is what
the next stages (reservoir, R-STDP) will read from.

| Tier | Slots | Slot contents | RAM |
| --- | --- | --- | --- |
| Working Memory | 64 | `int8_t hv[1024]`, `tagId`, `hits`, `support`, `normSq`, `lastUsedStep` (u64), `label[160]`, `occupied` | 64 × 1,216 B |
| Long-Term Memory | 256 | same | 256 × 1,216 B |

`sizeof(HdcMemory)` = **389,184 B** (≈380 KiB), fixed at compile time; the whole
store lives inside `Engine` and is reported live as `hdcRamBytes`. No `new`,
`malloc`, `vector` or `std::function` runs in `remember()` / `query()` — the gate
binary replaces global `operator new` and measures **0 allocations** across 300
remember+query calls.

### Encoding
One encoder, shared with the SNN: UTF-8 → codepoints → unigrams + adjacent
bigrams → each hashed (xorshift64\*, seed-mixed) to a ±1 vector → bundled → sign.
`hdcEncodeText()` in `hdc_memory.cpp` is now the single implementation;
`Engine::encodeText()` delegates to it, so Stage 0 results are unchanged (the
fixture's HDC cosine is still 439,453 ppm and recall is still 10/10).

### Decision rule (integer only)

```
query/remember:
  best = argmax cosine(hv, slot) over WM then LTM   (tie -> lower tier/index)
  remember(hv):
    best >= kHdcMatchPpm (300,000) -> merge into that slot, hits++, lastUsed=++step
        WM slot with hits >= 3     -> promote to LTM (free slot, else LRU), WM slot freed
    otherwise                      -> new WM slot (free slot, else LRU evict, evictions++)
  query(hv) is read-only: no slot, hit count, LRU key, promotion or eviction changes
```

- Merge: `p += clamp((cue - p) / 4)` (min ±1 step), int8 saturating at ±127.
- Cosine: `dot * 1e6 / isqrt(nq * nm)`, `int32` ppm, no float.
- Novelty threshold **300,000 ppm** was measured, not chosen by taste: on the QA
  fixture the ten paraphrases score 287,109–617,187 ppm and the ten unrelated
  sentences −9,765–214,843 ppm (full list with `./tools/run_cpp_tests.sh -v`).
  The one weak paraphrase below the line ("콩이 맞아?", 287,109) is still
  recalled by the SNN term, so the threshold only decides slot allocation.

### NEON / scalar parity
`hdcDotI8()` has an `__ARM_NEON` path (`vmull_s8` + `vpadalq_s16` into four
`int32` lanes) and a scalar path. Both are exact integer sums: the largest
possible |dot| is 1024 × 127 × 127 = 16.5e6, far under `INT32_MAX`, and integer
addition is associative, so the pairwise NEON accumulation is bit-identical to
the sequential scalar one. The horizontal reduction uses `vadd_s32`/`vget_lane`
so the same code compiles for armv7 NEON and arm64. The host gate prints the
int8 dot next to a 64-bit reference dot and requires equality.

### Persistence
`Engine::serialize()` (magic `SYN1`, **version 2**) now appends the whole HDC
store as a nested `H2T1` block (8-byte header + raw arena, size-checked and
magic-checked on load) and writes an **FNV-1a checksum** into the old reserved
header word; `deserialize()` recomputes it, so an edited or torn blob is
rejected instead of half-loaded. A saved state blob is **456,940 B**
(`kSerializedCap` = 524,288 B in the JNI scratch). Version 1 blobs (no HDC
state, no checksum) are rejected cleanly and the app starts fresh.

### Ablation
`learningEnabled = false` returns −1 from `teach()` *before* encoding, so neither
STDP nor the HDC tier moves: `wmUsed == ltmUsed == 0` after a refused teach. The
Engine gate asserts this; Lab shows it as "learning-OFF freezes tiers".

### What Chat/Brain show
- Chat reply adds `HDC <WM|LTM> · sim 0.439 · <label>` from the same teach/recall
  call, plus `WM n/64 · LTM m/256` in the status line.
- Brain also prints the raw Stage 2 block (38352..38400): neurons, synapses,
  active spikes, mean rate ppm, rho ppm, E/I Q8, readout score/class, arena
  bytes, steps, saturations and the measured step cost in µs — the same 12
  int32 the engine wrote, asserted 1:1 by `res_gate [5]`.
- Brain prints the raw HDC telemetry block (WM/LTM occupancy, novelty, max sim
  ppm, promotions, evictions, dim, RAM) straight from the ByteBuffer, field for
  field the same values the engine holds (asserted by `snn_gate [5]`).
- Lab runs the HDC gate suite on-device and prints novelty, consolidation,
  eviction, persistence, ablation, integration, boundary, dot parity, arena and
  corrupted-state rows, plus the Stage 2 rows (determinism, kernel parity, rate,
  order separation, rho, E/I + Dale, buffer isolation, 1:1 telemetry, arena).
- Lab and Bench both open with the one-touch **Auto Run** panel: button, live
  per-step progress, the finished log and a Copy button, and the background
  learning toggle with its guard text.
- Bench records thermal status and battery temperature before/after the latency
  run and flags throttling next to p50/p95/RAM; the same lines go to
  `filesDir/bench.log`.

---

## 2c. Stage 2 — LSM reservoir (`reservoir.h/.cpp`)

A liquid state machine beside the SNN: a fixed random recurrent pool that turns
the Stage 1 hypervector into a rich spatio-temporal state, plus a small readout
that is the only trained part. The pool never learns; Stage 3 (R-STDP) will.

| Property | Value |
| --- | --- |
| Neurons | **1024** LIF: 819 excitatory (indices 0..818), 205 inhibitory (819..1023) |
| Recurrent wiring | sparse CSR, fan-out **k = 16** → **16,384** synapses, exactly 13,104 E and 3,280 I |
| Weight format | `int16_t` Q8.8 (256 == 1.0); sign from the *source* (Dale's law) |
| E/I balance | `|w_I| = 4 · |w_E|`; measured ratio **1034/256 = 4.04** |
| ρ (operator gain) | scaled to **900,436 ppm** (0.9004); re-measured from a second start vector: **900,421 ppm** |
| Arena | `sizeof(Reservoir)` = **159,856 B** (static_assert < 256 KB and < 64 MB) |
| Firing rate | **21,255 ppm = 2.13 %** over 10,000 steps (windows 20,082..24,152 ppm) |
| Order readout | 2 classes, 2,048-dim two-half projection of r_i(t) — **10/10** pairs |
| Heap | **0** allocations across the whole gate suite (global `operator new` counter) |

### Fixed point (no float anywhere in the state)

    weight        int16 Q8.8, 256 = 1.0, sign from the source neuron
    V_mem, theta  int32 Q8.8 membrane units, rest 0, reset 0, threshold 1024
    I_syn         int32, decay 150/256 per step, ceiling 2^18
    r_i(t)        int32 filtered spike trace, decay 252/256 (tau ~ 62 steps)
    feature       r_i - slow baseline (slow shift 7, tau ~ 128), clamped +-8192
    decay         arithmetic right shift (>> 8) everywhere

`ash(x, k)` is written out explicitly (`x >= 0 ? x >> k : -(((-x) + 2^k - 1) >> k)`)
so the scalar reference is *floor*, exactly what `vshrq_n_s32` does. That is the
whole scalar/NEON parity argument for the rounding.

### Step order (per timestep)

1. `I_syn = ash8(I_syn · 0.586)` — vector kernel
2. background noise, 1024 uniform values in ±40 — scalar RNG (shared by both paths)
3. `V -= ash8(V · 0.156); V += I_syn + drive + noise` — vector kernel, then a
   shared scalar epilogue (saturation guard, refractory shunt, adaptive theta,
   spike decision)
4. event-driven delivery: only firing neurons walk their 16 CSR synapses
   (≈ 160–3,200 MAC/step at 1–20 %), fixed 512-spike event budget
5. `r_i(t)` leaky integration + slow baseline + feature — vector kernel
6. two-half readout accumulation

The two vector kernels compile to `arm_neon.h` on the phone (`vld1q_s32`,
`vaddq_s32`, `vshrq_n_s32`, `vminq_s32`) and to GCC/Clang vector extensions on a
host without NEON, with identical lane semantics. Everything data-dependent
(spike order, CSR walk, RNG, thresholds) stays scalar in both, so the parity gate
compares exactly the arithmetic that differs. `res_gate` prints which body ran.

### Spectral radius: what the number means

`rhoQ16()` is integer power iteration on **WᵀW** (`int64` Q16.16, L2-normalised
vectors, 20 iterations), i.e. **σ_max(W)**, the recurrent operator gain. It is
what the pool is scaled to, and it is reproducible to ±1 ppm across start
vectors and seeds (900,4xx).

It is **not** the same as |λ|max, and the difference is deliberate: a balanced
E/I pool with all-positive excitatory rows and all-negative inhibitory rows is
strongly non-normal, so its largest eigenvalue sits far below its operator norm.
Measured offline with numpy on the shipped seed-42 matrix:

    sigma_max = 0.9006      (what the app reports, and re-measures every run)
    |lambda|max = 0.2321    (ratio 0.2577)
    mean row sum = -0.0037  (E/I balance; the Perron mode is ~0)

So the pool is firmly subcritical, which is what gate 2 ("no divergence") and
the echo-state requirement want. The first design used plain power iteration on
W; it oscillates between 0.78 and 1.17 instead of converging, because the
dominant eigenvalue is a complex-conjugate pair — that is why WᵀW is used.

### Order-sensitive readout (why BoW cannot do it)

The readout is a **two-half temporal projection** of the filtered trace:

    feature = [ mean(r_i(t) - rslow_i over the first half) ,
                mean(r_i(t) - rslow_i over the second half) ]        (2048 dims)

A bag-of-words or n-gram hypervector of "A B" and "B A" is literally the same
vector — HDC bundling is commutative — so Stage 1 cannot separate them by
construction. The two halves can, because the first half answers "what came
first" and the second half "what came second", each through the reservoir's
filtered spikes rather than through the raw tokens.

Training protocol (also the gate's): 2 durations per order (12 and 16 steps per
token), test on a third (14), so the readout cannot simply memorise one
trajectory. Result: **10/10 pairs** separated across seeds 42, 1, 7, 1234, 2026.

### Buffer telemetry — `38352..38400` (int32 × 12, `layout::kReservoirTelemetry`)

| Offset | Field | Meaning |
| --- | --- | --- |
| 38352 | `resNeurons` | 1024 |
| 38356 | `resSynapses` | 16384 |
| 38360 | `resActiveCount` | spikes delivered in the last step |
| 38364 | `resMeanRatePpm` | cumulative mean rate, 10,000–200,000 = 1–20 % |
| 38368 | `resRhoPpm` | 880,000–920,000 |
| 38372 | `resEiRatioQ8` | 1024 == `|w_I| = 4·|w_E|` |
| 38376 | `resReadoutScorePpm` | last order-readout cosine |
| 38380 | `resLastOrderClass` | 0 = A→B, 1 = B→A, −1 = none |
| 38384 | `resArenaBytes` | `sizeof(Reservoir)` |
| 38388 | `resTotalSteps` | reservoir steps since init |
| 38392 | `resSaturations` | membrane / synaptic clamps |
| 38396 | `resStepUs` | last reservoir step, wall-clock µs (measured in `Engine::stepReservoir`, never in the state hash) |

Stage 1's block `38304..38352` is written by the HDC block and by nothing else;
the gate asserts that field by field after a Stage 2 write.

### Persistence

`SYN1` is now **version 3**: the SNN counters, then the LifeHD `H2T1` block, then
a `R2LS` block (16-byte prefix + the raw arena), all covered by the FNV-1a
checksum written into the old reserved header word. A seed-42 state blob is
**616,812 B** (`kSerializedCap` raised to 1,048,576 B). Version 1 and 2 blobs are
rejected cleanly and the app starts fresh. The reservoir block is validated
(magic, size, seed range, rho range, `rowPtr` monotonic with fan-out 16, every
`colIdx` in range) **before** a byte of the live arena is touched.

### Engine wiring

`Engine::init` builds the pool; `Engine::present`/`setStimulus` feed it the same
encoded hypervector the SNN is being driven with; `Engine::step` advances it once
per timestep; `Engine::stateHash` folds its hash in, so HDC/SNN/reservoir
nondeterminism fails the same gate. The reservoir never writes back into Stage 0
or Stage 1 state, which is why every Stage 0/1 gate still passes unchanged.

---

## 2d. Two-phone sync — `SYNSYNC1` (`core/StateSync.kt`)

One `.synapse` file carries the engine's own `SYN1` v3 checkpoint plus the
metadata an import needs to refuse safely. Pure Kotlin, no Android import, no
network permission, no account: the file moves by Quick Share, LocalSend, USB, or
any drive app, and the app is still offline by construction.

### Naming rule (Kaya)

`logicalStep` is the one name for the engine's `timestep` in **every** sync
surface — the file, the preview, the log, this document. `SynapseCore.timestep()`
stays the buffer register's name on the raw Brain screen; `SynapseCore.logicalStep()`
is its sync alias (`core/AndroidSync.kt`), and nothing in the sync path uses the
other word. No two names for one number.

### Container (big-endian, so both phones read the same bytes)

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 8 | magic `"SYNSYNC1"` (ASCII) |
| 8 | 4 | container version = `1` |
| 12 | 4 | header length `N` |
| 16 | `N` | header: UTF-8, one `key=value` per LF-terminated line |
| 16+N | `P` | payload: the raw `SYN1` v3 blob from `nativeSerialize()` |
| 16+N+P | 8 | trailer magic `"SYNEND01"` |
| 24+N+P | 32 | SHA-256 over **every byte above**, trailer magic included |

Header keys, exactly these and no others (an unknown key is a block, so a future
field can never be ignored silently):

```
schemaVersion=1                 CURRENT_SYNC_SCHEMA_VERSION, strictly checked
 deviceId=SYN-4F2A9C           stable per install, generated once (see below)
exportedAt=1765710000123        epoch millis UTC, when the user exported
logicalStep=12045               the engine's timestep at export
wmUsed=3
ltmUsed=1
resTotalSteps=372
payloadLen=616812
payloadSha256=<64 lowercase hex of the payload>
```

On disk a seed-42 file is **≈617 KB** (616,812 B payload + ~180 B header + 40 B
frame). `deviceId` is `SYN-` + 6 uppercase hex from `SecureRandom`, written once
into the `synapse` prefs (`DeviceIds`, key `sync.deviceId`); it is not a hardware
id and never leaves the file.

### Preview — hard block vs warning (`previewSync`)

`decode()` validates in this order, so a torn file is reported as *truncated*, not
as a checksum mismatch: structural length/magic → container version → header
length → trailer magic → envelope digest → header keys/values → `payloadLen` →
payload magic `SYN1` → payload digest → **schemaVersion**.

| Rule | Result |
| --- | --- |
| checksum mismatch (envelope or payload) | **hard block** `checksum` |
| truncated / missing trailer / `payloadLen` mismatch | **hard block** `truncated` |
| bad magic | **hard block** `magic` |
| unknown/missing/non-numeric header field, bad `deviceId` | **hard block** `header` |
| container version ≠ 1 | **hard block** `container` |
| payload is not a `SYN1` blob | **hard block** `payload` |
| incoming `schemaVersion` > `CURRENT_SYNC_SCHEMA_VERSION` | **hard block** `schema-too-new` |
| `schemaVersion` ≤ 0 | **hard block** `schema-invalid` |
| incoming `logicalStep` < this phone's | warning `older-step` — importable, needs the user's yes |
| incoming `exportedAt` < this phone's state-file mtime | warning `older-export` — same |

A hard block leaves the confirm button **absent**: there is no path past it in
the UI. Warnings do not block; they change the button to *Replace anyway* after a
side-by-side row per field (`deviceId`, `logicalStep`, `WM / LTM`,
`schemaVersion`, `exportedAt`, payload size, sha256 prefix). Nothing is ever
applied without a press.

### Apply — atomic, rolled back (`SyncApplier.apply`)

Runs **entirely inside one `CoreWorker.withCore { }`**, so the background
learning loop, Chat, Brain and Auto Run cannot step the engine between the
backup and the rollback.

1. `before = engine.snapshot()` (`nativeSerialize`) — no snapshot, no import.
2. `backup = stateFile.read()` — the only other copy on this phone.
3. `stateFile.write(payload)` — temp file → `fsync` → atomic rename, and it now
   reports whether it landed. Failure ⇒ restore the file, engine untouched,
   `Failed(file-write, stateIntact = true)`.
4. `engine.applyState(payload)` (`nativeDeserialize`). Failure ⇒ rollback.
5. Verify `engine.logicalStep() == envelope.logicalStep`; any mismatch ⇒ rollback.
6. Rollback = `applyState(before)` + rewrite the backup (or delete when there was
   none), then report `rolledBack` / `stateIntact` from what actually happened —
   a rollback that did not complete is reported as not completed, never assumed.

### UI (`ui/SyncSection.kt`, Lab, under Auto Run)

Export / Import buttons, both through the Storage Access Framework
(`CreateDocument("application/octet-stream")`, `OpenDocument` with
`application/octet-stream` + `*/*`): no storage permission, no file picker of our
own. Export name: `synapse-<deviceId>-<logicalStep>.synapse`. The writes use mode
`"wt"` so replacing an existing file truncates instead of appending into a
corrupt envelope. Lab shows `this device SYN-XXXXXX` under the buttons; the result
line carries `logicalStep` and the byte count. Strings in `en` / `ko` / `ja`.

Conversations (`ChatStore`) are **not** in the file — only the engine state. The
preview says so in the replace note.

### Kaya's six sync gates — where each one is proven

| # | Gate | Test (`StateSyncTest`) | Measured |
| --- | --- | --- | --- |
| 1 | Round trip keeps payload + metadata | `roundTripPreservesPayloadAndMetadata`, `handWrittenContainerIsAccepted` | all 7 header fields + payload bytes equal; the hand-written container (built from the spec, not by the encoder) decodes too |
| 2 | Checksum / truncation hard-blocked | `checksumMismatchIsHardBlocked`, `truncatedFileIsHardBlocked`, `invalidMagicAndForeignPayloadAreHardBlocked`, `malformedHeaderIsHardBlocked` | flipped digest, flipped payload byte, edited payload with an unchanged digest line → `checksum`; tail cut, payload cut, over-claimed `payloadLen`, 0- and 4-byte files → `truncated`; bad magic, foreign payload, container 2, extra/missing/non-numeric header key → `magic` / `payload` / `container` / `header`; `importable == false` in every case |
| 3 | Higher `schemaVersion` hard-blocked | `higherSchemaVersionIsHardBlocked` | encoder and hand-written path both `schema-too-new`; `0` → `schema-invalid` |
| 4 | Older checkpoint warns, never silent | `olderLogicalStepWarnsInsteadOfOverwritingSilently`, `olderExportWarnsInsteadOfOverwritingSilently`, `ownBackupIsRecognisedAsSameDevice` | `older-step` alone, `older-export` alone, both together (2 warnings); `importable == true`, `needsConfirm == true`; same `deviceId` recognised |
| 5 | Failed apply rolls back | `failedDeserializeRollsBackStateAndFile`, `failedFileWriteLeavesTheEngineUntouched`, `stepMismatchAfterApplyRollsBack`, `rollbackThatDoesNotCompleteIsReported`, `importWithoutAPriorStateFileSucceeds` | half-applied engine restored byte for byte at the old `logicalStep`, recall flag intact, state file back to the backup; a write that fails never reaches the engine; a rollback that fails is reported as `rolledBack == false`; an import with no prior file succeeds |
| 6 | A → B → A keeps step and bytes | `alternatingPhonesPreserveLogicalStepAndStateBytes`, `alternatingPhonesRoundTripThroughTheFormatDoesNotDrift` | A(120) → B imports (120, identical bytes) → B learns (140) → A imports (140, identical bytes) → A's next export carries B's payload byte for byte; three format round trips do not change a byte |

`./gradlew testDebugUnitTest`: **56 tests, 0 failures** (18 of them sync).

## 2e. Splash — the approved artwork

`/workspace/downloads/synapse-splash-approved.png` (512×512, `#000000`, cyan chip
+ neuron, `SYNAPSE` wordmark) is shipped as
`res/drawable-nodpi/synapse_splash.png` — untouched pixels, no density scaling.

| Path | What it does |
| --- | --- |
| Android 12+ | `Theme.Synapse.Splash` in `values-v31/themes.xml`: `windowSplashScreenBackground` `#000000`, `windowSplashScreenAnimatedIcon` `@mipmap/ic_launcher` (the same approved mark, vector, already inside its own 66 dp safe circle — the wordmark is *not* put in the icon area where the circular mask would crop it), icon background `#000000`, `windowBackground` `#000000` |
| API 26–30 | `Theme.Synapse.Splash` in `values/themes.xml`: `windowBackground` = `drawable/splash_window.xml`, a layer-list of `#000000` + the bitmap `gravity=center` at its own size — no stretch, no crop |
| All versions | `ui/Splash.kt` (`SplashHost`) draws the full approved image 1:1 (`fillMaxWidth(0.62f).aspectRatio(1f)`, `ContentScale.Fit`) centred on `#000000` over the already-composed app, holds 650 ms and fades 280 ms — so the wordmark is shown whole, once, without blocking anything |
| Launcher | `ic_launcher_foreground.xml` and its adaptive icon are **unchanged**; the splash only references them |

`MainActivity` switches the window background to plain `#000000` right after
`setContent`, so the splash bitmap can never flash behind the app on a redraw.


## 2f. Stage A — learning acceleration (`accel.h/.cpp`, burst, fast-check)

Stage A changes **how fast** the phone learns, never **what** it learns. The
proof is a recording: `native-tests/golden/replay_v046.txt` was written from the
pre-Stage-A tree (`78e57e8`, verified by rebuilding that tree separately) and
`golden_replay` prints exactly the same 15 fields afterwards, on x86-64 and on
emulated aarch64.

| Piece | Where | What it does |
| --- | --- | --- |
| int8 dot kernel | `app/src/main/cpp/accel.h`, `accel.cpp` | one exact int32 dot, three bodies, selected at compile time |
| HDC similarity | `hdc_memory.cpp` | `hdcDotI8()` → `accel::dotI8()`; `hdcDotScalarI8()` is the reference |
| stimulus projection | `snn_core.cpp` `computeStimulusCurrent()` | 160 row-dots × 1,024 terms per presented token, now through `accel::dotI8()` |
| reservoir readout | `reservoir.cpp` `updateReadoutFeature()` | scalar and vector bodies, chosen by `vectorStep_` like the other kernels |
| burst duty cycle | `core/ThermalGuard.kt`, `bg/BgLearningService.kt`, `SynapseApplication.kt` | 400 ms run / 100 ms rest while charging or dark and cool |
| fast-check | `tools/fast_check.sh`, `tools/run_cpp_tests.sh --fast` | 1,000 steps + 2 runs + golden replay in a couple of seconds |
| golden replay | `native-tests/golden_replay_test.cpp`, `native-tests/golden/replay_v046.txt` | 15 recorded fields for one fixed Stage 0/1/2 script |

### Which body does each build run?

| Target | Body | How it is proven |
| --- | --- | --- |
| arm64-v8a, NDK default (`armv8-a`) | `vmull_s8` + `vpadalq_s16` → `smull`/`sadalp` | `llvm-objdump -d` on the shipped `libsynapse.so`: 38 `smull`, 4 `sadalp`, 0 `sdot` |
| arm64, `-march=armv8.2-a+dotprod` | `vdotq_s32` → `sdot` | the probe in §2f: `sdot` present in the dotprod object, absent from the baseline one |
| armeabi-v7a | `vmull.s8` + `vpadal.s16` | objdump of the armv7 `libsynapse.so` |
| x86 / x86_64 (host gate) | scalar reduction loop, compiler-vectorised | `accel::buildName()` = `scalar-fallback` |

`arm64-v8a` is **not** built with `-march=armv8.2-a+dotprod` on purpose: an
armv8.2 instruction in the default ABI would crash on the armv8.0 phones this
app supports. The dot-product body is still compiled and verified by CI for the
day the ABI floor moves. Lab's raw readout prints `dotKernel=<body>`, so the
question "what is this phone actually running?" is answered on the phone.

### Why the fast body is the same answer

Every product is int8×int8 (|v| ≤ 16,384), the sum of 1,024 of them is
|v| ≤ 16.5e6 ≪ INT32_MAX, and integer addition is associative — no grouping of
the partial sums can change the int32 result. `accel_gate_test` does not take
that on faith:

1. **kernel parity** — 4 input patterns (the real ±1 hypervector, the clamp
   edges ±127/−128, full-range noise, exact cancellation) × 17 lengths (0, 1, 3,
   4, 7, 15, 16, 17, 31, 32, 63, 64, 255, 1023, 1024, 1025, 2048): every body
   equals the scalar reference and a 64-bit reference;
2. **whole-engine equality** — one script (3 teaches, `setStimulus`, 200 steps,
   11 recalls) run under each body: same engine state hash, same HDC arena hash,
   same reservoir hash, same 15,360 SNN weights, same 16,384 reservoir weights,
   same LTP/LTD counts, same recall serial and ppm;
3. **learning delta** — one `teach()` under each body: identical weight changes
   (0 differing weights, Σ|Δ| = 0), identical HDC arena hash.

Measured for this handoff (seed 42, `dot(1024)` per call and one stimulus
projection of 160 dots):

| Body | Where | dot(1024) | 160-dot projection |
| --- | --- | --- | --- |
| scalar reference | host x86-64 | 26.9 ns | 4.3 µs |
| `scalar-fallback` | host x86-64 | 26.9 ns | 4.3 µs |
| scalar reference | qemu aarch64 | 1,863 ns | 298 µs |
| `neon-vmull` | qemu aarch64 (generic) | 1,237 ns (1.51×) | 197 µs |
| `neon-dotprod` | qemu aarch64 (cortex-a76) | 771 ns (2.43×) | 121 µs |

Run-to-run spread on the emulator is a few percent (1.51–1.54× vmull,
2.43–2.55× dotprod over four runs).

The aarch64 numbers are **emulated** (qemu-user 7.2, static binaries through the
zig C++ cross target): they prove the NEON bodies execute and agree bit for bit,
and they show the instruction-count direction (1.54× vmull, 2.55× vdotq_s32),
but they are not phone timings. `Engine::setStimulus` on the same runs:
349 µs → 247 µs (vmull), 355 µs → 163 µs (dotprod). The x86 host has no
hand-tuned body because its compiler already vectorises the plain loop
(27 ns/call), so a hand-written SSE2 body measured *slower* and was removed —
the honest statement is "accelerated on ARM, unchanged on x86".

The same aarch64 build also passes the **whole** suite under qemu, so the NEON
paths are not only parity-checked but gate-checked on ARM: `hdc_gate` 101 PASS,
`snn_gate` 54, `res_gate` 55 (its parity row prints "vector body: arm_neon.h",
514 array comparisons), `autorun_gate` 15, `accel_gate` 22, `golden_replay` 15 —
262 PASS / 0 FAIL, same as the x86-64 full gate.

How to reproduce the aarch64 side (needs a qemu-user binary and `zig`):

```bash
zig c++ -target aarch64-linux-musl -mcpu=cortex_a76 -std=c++17 -O2 \
  -I app/src/main/cpp -o build/cpp/accel_gate_arm64 \
  native-tests/accel_gate_test.cpp app/src/main/cpp/{snn_core,hdc_memory,reservoir,accel}.cpp
qemu-aarch64 ./build/cpp/accel_gate_arm64        # prints "kernel neon-dotprod"
```

### Burst — learn harder only where the phone is already paying

> Since 0.8.0 there is no run time, only a time between looks (30 s / 5 s / 60 s), and
> `BgDuty` is gone: §5v ③. The conditions in this table still hold.

| Band | Condition | Duty cycle |
| --- | --- | --- |
| NORMAL | thermal NONE/LIGHT, < 38 °C | 100 ms run / 1000 ms rest |
| **BURST** | **charging or screen off**, battery temp < 37 °C, thermal NONE/LIGHT, battery ≥ 30 % **or** charging | **400 ms run / 100 ms rest** |
| THROTTLE | thermal MODERATE or ≥ 38 °C | 20 ms run / 800 ms rest |
| PAUSE | thermal SEVERE+ **or** ≥ 41 °C **or** battery < 20 % | checkpoint, poll every 5 s |

`ThermalGuard.decide()` evaluates the guard **first** and burst **last**, so a
warm phone falls to THROTTLE / PAUSE in the same 500 ms cycle in which it warmed —
burst can never be a way around the guard. `ThermalGuard.burstAllowed()` is the
single predicate: calm (charging or `!screenOn`) AND a *known* battery
temperature below 37 °C (NaN counts as unsafe) AND a **known** thermal status of
NONE or LIGHT (`-1`, i.e. no reading, below API 29 or no thermal service, counts
as unsafe too) AND (≥ 30 % or charging). `SynapseApplication.sampleThermal()`
now fills `charging`
(`EXTRA_PLUGGED` / `EXTRA_STATUS`) and `screenOn` (`PowerManager.isInteractive`,
which needs no permission); an unreadable screen state counts as "on".

Burst changes only the time budget of a cycle. The native call is still
`core.step(BgDuty.STEP_CHUNK)` = `step(20)`, and teach + checkpoint is still
every `BgDuty.TEACH_EVERY` = 5th cycle, both read from one object
(`BgDuty`) that `BgLearningService` and `BurstGuardTest` share — so burst
shortens the gap between checkpoints from ~5.5 s to ~2.5 s and adds no extra
disk writes. `bg_learn.log` gains `charge=`/`screen=` fields and the events
`burst` (entered) / `burst-off` (left for NORMAL or THROTTLE); the card says
`burst · run 400 ms · rest 100 ms`.

`BurstGuardTest` (18 tests) covers activation, every conservative clause,
THROTTLE/PAUSE cancelling burst in one sample, the card/log contract, and the
equivalence check: three guard modes drive a stand-in core with the same chunk
count and must end in the same state, the same step count and the same native
call sequence.

### fast-check vs full gate

```bash
./tools/run_cpp_tests.sh        # FULL GATE — what CI runs and what a release takes
./tools/run_cpp_tests.sh -v     # full gate + every measured score
./tools/fast_check.sh           # FAST-CHECK — 1,000 steps, 2 runs, + golden replay
```

`--fast` lowers the depth (`runQaGate(seed, steps, reproRuns)` and
`runReservoirGate(seed, windows, reproRuns)` are parameterised; the defaults are
the full gate) and adds nothing else: same binaries, same checks, same seed.
The fast-check also runs `golden_replay`, so a regression names the hash that
moved instead of just "a gate failed". It is never a substitute for the full
gate: the intended CI shape is full gate **first**, fast-check as an *extra*
step, so a fast-check that has drifted fails next to the full gate that passed.

**That extra CI step is not in `build.yml` yet.** The Pickle GitHub connection
has no `workflows` permission, so the push that carried Stage A had to leave
`.github/workflows/build.yml` untouched; CI therefore still runs exactly the
full gate it ran before (run 49975375413: `C++17 SNN/HDC gate tests` success,
262 PASS / 0 FAIL, `g++`, `mode: full`). The prepared workflow adds two steps
and is saved as `handoffs/⚡-synapse-stage-a-가속-neon-burst-fast-che/ci-build.yml.stage-a.proposed`
(plus `.patch`); it needs someone with workflow permission — the owner, or the
Pickle GitHub App after "Workflows" is granted — to apply it. Both steps were
run by hand against this tree and pass:

```bash
./tools/fast_check.sh          # 262 PASS / 0 FAIL at 1,000 steps / 2 runs, ~1.2 s incl. build
NDK .../clang++ --target=aarch64-linux-android21 -march=armv8.2-a+dotprod \
  -std=c++17 -O2 -fPIC -c -o /tmp/dotprod.o app/src/main/cpp/accel.cpp     # emits sdot
NDK .../clang++ --target=aarch64-linux-android21 -std=c++17 -O2 -fPIC \
  -c -o /tmp/baseline.o app/src/main/cpp/accel.cpp                          # no sdot
```

| Run | Wall clock (this host, zig c++) |
| --- | --- |
| `./tools/run_cpp_tests.sh` (full gate) | ~1.4 s (compile ~4 s cold) |
| `./tools/fast_check.sh` | ~0.4 s of tests; ~2-3 s including the build |

## 2g. Stage B — on-device teacher bridge (`core/TeacherVerdict.kt`, `core/TeacherBridge.kt`)

A local teacher may judge what Synapse predicted. It never teaches directly: every
answer has to pass a fixed schema, a `before` record taken **before** it was
asked, and three safety gates. The teacher shipped today is the deterministic
rule-based fallback (`rule-based-device`); a quantised Qwen 0.5B–1.5B through
`llama.cpp` is a later plug-in behind the same `TeacherEngine` interface, and
nothing below changes when it arrives.

This stage is Kotlin-only on purpose: the bridge, the store and the gate are pure
Kotlin (no Android import, no native call), so `TeacherBridgeTest` drives exactly
the object the phone runs. The C++ core is untouched, which is why the 262-line
full gate and the golden replay still match byte for byte.

### 1. The verdict — five fields, no free text

| Field | Wire type | Rule |
| --- | --- | --- |
| `verdict` | string | `PASS` / `CORRECT` / `UNCERTAIN` / `REJECT` |
| `correction` | string | the teacher's replacement text, ≤ 512 chars (empty for PASS/UNCERTAIN) |
| `reward` | decimal | −1.0 … +1.0, converted exactly to ppm (1.0 = 1,000,000) |
| `confidence` | decimal | 0.0 … 1.0, ppm |
| `originTag` | string | `USER_EXPLICIT` / `SYNAPSE_MEMORY` / `TEACHER_HINT` / `TEACHER_QUARANTINE` |

`TEACHER_VERDICT_GBNF` (in `core/TeacherVerdict.kt`) constrains the shape for
`llama.cpp`: one flat object, the five fields in this order, the four verdict
literals, the four origin literals, a JSON string and a plain decimal. GBNF cannot
express ranges or cross-field rules, so `TeacherVerdictParser` re-checks every
value the grammar could not. The parser is deliberately narrower than JSON:

| Input | Result |
| --- | --- |
| empty / not an object / array | `schema:empty`, `schema:not-an-object` |
| missing or unknown field, duplicate key | `schema:missing-field:<k>`, `schema:unknown-field:<k>`, `schema:duplicate-field:<k>` |
| nested object/array, boolean/null, trailing bytes | `schema:nested-value`, `schema:unsupported-value`, `schema:trailing-data` |
| wrong type | `schema:<field>-not-a-string` / `-not-a-number` |
| bad literal | `schema:verdict-not-allowed:<v>`, `schema:origin-not-allowed:<v>` |
| outside the range | `schema:reward-out-of-range`, `schema:confidence-out-of-range` |
| more than 6 fraction digits | `schema:reward-precision`, `schema:confidence-precision` |

Every failure returns `TeacherParse.Rejected` — never a partially trusted
verdict — and the bridge quarantines the raw text with that reason. Decimals are
converted by digit arithmetic, not `Double`: `0.649` is exactly 649,000 ppm and
`0.650` is exactly 650,000 ppm, so the gate is decided identically on every phone.
Six fraction digits is exactly ppm, and a seventh is **refused, never rounded**
(§2h finding ④): `0.6499999` is below the gate and used to round up to `0.650`.

### 2. `before` is pinned before the teacher exists

`TeacherBridge.observe()` calls `TeacherCoreApi.captureSnapshot(prompt)` **first**
and copies it into an immutable `TeacherCase`. Nothing recaptures it at drain
time; `TeacherBridgeTest.beforeSnapshotIsFrozenBeforeTheTeacherSeesIt` moves the
fake engine's prediction after queueing and still reads the original prediction,
score and the `SYNAPSE_MEMORY` item in the journal's `before` field. The snapshot
carries `prediction`, `serial`, `scorePpm`, tier, `novel`, `uncertain` and a
timestamp.

A caller that has to **teach** in the same turn cannot use `observe()` alone —
`observe()` recalls the prompt, and by then the recall already contains the fact
the turn just taught. Such a caller uses `captureBefore(prompt, topic)` first and
passes the record back through `observe(..., before = snapshot)`. Both app paths
do this through `TeacherTurnFlow` (§2h finding ①).

### 3. Only novel / uncertain cases, or a batch

`OfferReason.AUTO` queues only `novel || uncertain`; a confident prediction costs
the teacher nothing. `POST_TURN` (a chat turn) and `IDLE_CHARGING` (the
background learner's Wake-Sleep pass) queue the case either way. The queue is a
bounded FIFO (64) deduplicated by topic: a duplicate keeps the **earlier** case,
because its `before` is the oldest honest record. A full queue drops the *new*
case and counts `droppedFull` — a queued case is never silently evicted.

What a chat turn **is** is decided before it is offered (`ChatTurnPolicy`, §2h
finding ②): a question asserts nothing and is offered with an empty `reference`
(so the teacher may PASS or say UNCERTAIN, never invent); a copula declaration or
an explicit correction is `USER_EXPLICIT` and absolute; anything else is context,
offered with the turn itself as the `reference`, which is what lets a `CORRECT`
reach `applied` from a chat turn at all.

### 4. The three gates (Kaya)

| # | Gate | Where it is enforced | Test |
| --- | --- | --- | --- |
| 1 | `confidence < 0.65` → quarantine only, **0 promotions**, no `teach()` call | `TeacherBridge.drain()` CORRECT branch | `confidenceBelowTheGateIsQuarantinedAtExactly0649`, `confidenceAtTheGateIsPromotedAtExactly0650` (649,000 ⟂ 650,000 ppm), `theGateIsDecidedByTheDecimalTheTeacherWrote` |
| 2 | `USER_EXPLICIT` wins over any teacher answer | `TeacherMemoryStore.put()` refuses a non-user item over a user fact, **and** `drain()` refuses before calling the engine | `userExplicitFactCannotBeOverwrittenByATeacher`, `aNewUserStatementBeatsAnAppliedTeacherHint` |
| 3 | `originTag` separation & teacher OFF | teacher text is always stored as `TEACHER_HINT`; facts keep `USER_EXPLICIT`/`SYNAPSE_MEMORY`; the superseded tag survives in the journal | `originTagsStaySeparatedAndTheSupersededTagIsJournaled`, `teacherOffKeepsFactsRecallAndQueueButAppliesNothing`, `aRestartKeepsFactsTagsCountersQuarantineAndTheSwitch` |

Two more refusals fall out of the same place, and both are deliberate:

- **A teacher cannot claim authority.** A verdict with `originTag`
  `USER_EXPLICIT` or `SYNAPSE_MEMORY` is rejected (`claimed-authority`) and
  quarantined — otherwise a hallucinating or hostile model could hand itself the
  user's facts. Only `TEACHER_HINT` / `TEACHER_QUARANTINE` may be applied.
- **A refused engine is not an applied fact.** `applyCorrection()` returning −1
  (learning OFF) quarantines as `engine-refused` instead of storing a correction
  the core never learned.

### 5. Store, quarantine, journal, rollback

| Piece | Behaviour |
| --- | --- |
| `TeacherMemoryStore` | one item per topic (`USER_EXPLICIT` > `SYNAPSE_MEMORY` > `TEACHER_HINT`); persisted in the `synapse` prefs (`synapse.teacher.v1`) with the switch and every counter; refuses a teacher write over a user fact even if the bridge asks |
| `QuarantineStore` | 32 entries, deduplicated by topic+reason (`confidence-below-gate`, `uncertain`, `verdict-reject`, `claimed-authority`, `blank-correction`, `engine-refused`, `user-explicit`, or a `schema:*` reason), persisted (`synapse.teacher.quarantine.v1`); never recalled as a fact |
| journal | every applied mutation with the item before it (256 entries, in memory) |
| `rollback(batchId)` | restores the journal's `before` items **and** the whole-engine checkpoint taken at drain start (`nativeSerialize`/`nativeDeserialize`), then reports what was actually restored; it skips a topic that changed after the batch, and it refuses the whole batch when a `teach` happened after it (§2h finding ⑤), so it cannot undo newer facts. Works with the teacher off. |

A rollback is the deliberate undo of one batch: the engine checkpoint also undoes
anything the engine learned after that point in the session, which is the honest
meaning of "put it back". The checkpoint itself is not persisted — a restart
leaves the facts and counters, not the ability to undo an old batch.

### 6. Where it is connected

- **Chat** (`ui/ChatScreen.kt`): the turn runs through `TeacherTurnFlow.chatTurn`
  (§2h): `captureBefore` → `replyFor` (which teaches) → `markEngineMutation` →
  `observe(before = pinned)`. `ChatTurnPolicy` decides whether the turn is a
  question, a declaration (`USER_EXPLICIT`) or context (a teacher reference), and
  a throw anywhere in the bridge is swallowed so it can never break a turn.
- **Background learner** (`bg/BgLearningService.kt`): each teach cycle runs
  through `TeacherTurnFlow.rehearsal` (pin → teach → `IDLE_CHARGING` case), and
  the same cycle then drains the queue on Wake-Sleep conditions (`WakeSleep`,
  §2h finding ③) inside the `CoreWorker` lock.
- **Lab, card ①** (`ui/LabScreen.kt`, `TeacherBlock`): teacher ON/OFF, `Judge
  queue`, `Rollback last batch`, and the counters — pending, quarantined, applied
  corrections, reinforced (PASS), blocked user facts, engine name. Still four
  cards and two destinations; nothing was added to the bottom bar or the drawer.
- **Every other engine move** (§2h ⑥) goes through `EngineMutations.announce`:
  Lab card ③ `Teach` / `Reset` / restart / `Bench run` / `Run gate` / overflow
  probe, Lab card ② `Brain` `Reset`, Lab card ① `Auto Run` (`AutoRunRunner`), and
  Lab card ④ `SYNSYNC1 import` (`SyncApplier.apply`). Reads — recall, snapshot,
  the Brain telemetry, the sync preview — announce nothing.

### 7. Tests

`./gradlew testDebugUnitTest`: **154 tests, 0 failures** — 108 before Stage B,
**31 in `TeacherBridgeTest`** (25 from the first pass, 5 from §2h, 1 for `rollbackLast`'s
refusal reason), **14 in `TeacherWiringTest`** (§2h ①②③ plus 3 for ⑥), and 1 new in
`BurstGuardTest` for the unknown thermal status (steering below). The bridge tests cover: the frozen `before`, the
AUTO / POST_TURN / IDLE_CHARGING rules, queue bound + dedupe, the 0.649/0.650
boundary and the exact decimal gate, user-fact protection (both directions),
forged `originTag` refusal, tag separation + journal, teacher OFF, restart
persistence, rollback (engine restored, works while off, refused over a newer
teach), malformed JSON (12 shapes), range and precision violations, blank/refused
corrections, PASS reinforcement, batch limit, grammar↔schema sync, encoder round
trip, the rule-based teacher's determinism and the 512-topic store bound. The
wiring tests cover §2h findings ①②③.

### 8. Limits (Stage B)

- The shipped teacher is **rule-based and knowledge-free**: it can approve a
  confident match, restate the `reference` it was given, or answer UNCERTAIN. It
  cannot invent a fact, which is also why it barely ever says CORRECT in normal
  use — a real local LLM is what makes the CORRECT path common, and the gates are
  ready for it.
- No `llama.cpp` binding, no model file, no network: the app still holds no
  network permission and the badge still says `No LLM` for what ships.
- The queue is in memory: a restart keeps every fact, tag and counter but drops
  pending cases (they will be offered again by the next turn/rehearsal).
- Rollback needs the batch in memory; it cannot undo a batch from a previous
  process, and the engine checkpoint is not written to disk. It is also only
  possible while **the engine has not moved since** the batch — a teach, a reset,
  a reload, an import or an Auto Run all count (§2h ⑥): the generation check
  refuses the undo (and says so on the Lab card) instead of restoring a
  checkpoint over a newer fact. Undo the newer batch first and the older one
  becomes undoable again.
- The chat classifier is a marker list, not a parser: a Korean sentence that is
  neither a question nor a copula declaration nor an explicit correction is
  treated as context. Both mistakes lean the safe way — an unrecognised question
  is never locked as a fact, and an unrecognised statement is still replaceable by
  the user.
- The user-fact key is a normalised topic (`TeacherKeys.of`: trimmed, lowercased,
  whitespace collapsed, 96 chars). Two different wordings of one fact do not meet
  unless the caller passes an explicit `topic`; that is a limitation of topic
  extraction, not of the authority rule.
- The fact store keeps the newest **512** topics (oldest non-user item evicted
  first, oldest user fact only if the store is all user facts). A long history of
  chats therefore keeps its most recent authority records, not every one it ever
  wrote.

## 2h. Stage B fix pass — Kaya's five findings (0.5.1-stageb)

Kaya reviewed the shipped paths, not the bridge in isolation, and found five
things that made the Stage B guarantees true in `TeacherBridgeTest` and false on
the phone. All five are fixed, each with its own JVM test. The bridge is still
pure Kotlin; the app-side order and policy now live in `core/TeacherWiring.kt`
(also pure, so the JVM drives exactly what the app calls).

### ① `before` is now captured *before* `teach`, in both real paths

`ChatScreen` and `BgLearningService` used to call `core.teach()` first and
`teacher.observe()` second. `observe()` snapshots the prediction by **recalling**
the prompt — and after a teach the recall returns the memory that same turn had
just formed, so `before.prediction`/`serial`/`uncertain` were already the
*after*. Every gated quantity (novel, uncertain, the journal's `before`, the
teacher's view of what it improved) was therefore measured against a polluted
record.

| | before | now |
| --- | --- | --- |
| bridge | `observe()` captures | `captureBefore(prompt, topic)` pins; `observe(..., before = pinned)` uses it unchanged and never recaptures |
| Chat | `replyFor()` then `observe(text)` | `TeacherTurnFlow.chatTurn` — pin → teach → mark → queue |
| Background | `core.teach(fact)` then `observe(fact)` | `TeacherTurnFlow.rehearsal` — pin → teach → queue (`IDLE_CHARGING`) |

Tests: `TeacherBridgeTest.aSnapshotPinnedByTheCallerIsUsedAsItIsAndNeverRecaptured`,
`TeacherWiringTest.theChatPathPinsTheBeforeSnapshotBeforeItTeaches`,
`TeacherWiringTest.theBackgroundPathPinsBeforeItTeachesTooAndMarksTheEngineMove`
(these assert the recorded call order `["snapshot", "teach"]`, with a core whose
prediction changes on `teach` exactly like the engine's does).

A side effect worth knowing: `matched` / `score` in the reply bubble are read
after `teach`, so they used to be whatever some *earlier* recall had left behind.
They are now the pinned pre-teach recall — what the engine matched for this cue
before it learned it, which is the honest reading of that line.

### ② A chat turn is classified before it is allowed to lock a topic

`Chat` called `observe(text)` with its default `userStated = true`, so **every**
prompt — a question, "ㅋㅋ", a greeting — was registered as a `USER_EXPLICIT` fact
on its own topic. Two consequences: the fact store filled with small talk, and
since the queued case shares that topic, the user-fact gate blocked every
teacher `PASS`/`CORRECT` for the turn — with an empty `reference`, so `applied`
was unreachable from chat.

`ChatTurnPolicy.plan(text)` now returns one of three answers, which the bridge
turns into authority:

| turn | example | intent | store | teacher |
| --- | --- | --- | --- | --- |
| question | `강아지 이름이 뭐야?`, `회의 몇 시야` | `QUESTION` | nothing locked (a confident recall may still be recorded as `SYNAPSE_MEMORY`) | reference empty → PASS or UNCERTAIN, never an invention |
| declaration / correction | `내 강아지 이름은 콩이야`, `회의실은 3층이에요`, `정정: 나비야`, `틀렸어 …`, `기억해 …` | `DECLARATION` | `USER_EXPLICIT` on the fact (the `정정:` prefix is stripped) | offered, and **refused** by the user-fact gate |
| anything else | `오늘 회의는 네 시에 시작해` | `UTTERANCE` | not locked | the turn is the `reference` → a real `CORRECT` can be applied as `TEACHER_HINT` |

Tests: `TeacherWiringTest.aQuestionIsNeverATopicALockedFactOrAReference`,
`anExplicitDeclarationOrCorrectionIsUserExplicit`,
`everythingElseIsContextNotAuthority`, `aChatQuestionQueuesNothingAsAUserFact`,
`aChatUtteranceCanReachAppliedBecauseItsTopicIsNotLocked` (end-to-end `applied`
from a chat turn) and `aChatDeclarationIsStillAbsoluteThroughTheChatPath` (the
same path still blocks, `USER_EXPLICIT` intact).

### ③ Wake-Sleep drains the queue by itself

The queue was filled (`POST_TURN`, `IDLE_CHARGING`) and never worked off: only
the Lab `Judge queue` button ever called `drain()`. `WakeSleep.shouldDrain(mode,
cycleIndex, pending, teacherEnabled)` now decides, and the background cycle calls
`teacher.drain(WakeSleep.BATCH)` **inside the `CoreWorker` lock** (so it can never
run beside a chat turn):

| guard mode | drain |
| --- | --- |
| `BURST` (charging or screen off, cool) | every cycle that has work |
| `NORMAL` / `THROTTLE` | every `IDLE_EVERY` (6) cycles — ≈ 6 s at NORMAL |
| `PAUSE`, teacher OFF, empty queue | never |

A drain that judged something writes one `bg_learn.log` line
(`event=teacher reason="drain judged=N applied=N quarantined=N"`), so Wake-Sleep
is visible on the device and not only in the Lab counters. Chat itself does not
drain (a turn stays a turn); the case waits for the next background pass or the
Lab button.

Tests: `TeacherWiringTest.wakeSleepDrainsOnBurstAndPeriodicallyOtherwise` (the
whole table, including PAUSE and teacher OFF) and
`aWakeSleepPassJudgesTheQueueTheLoopFilled`.

### ④ A seventh decimal is refused, never rounded into the gate

`numberToPpm` rounded the 7th fraction digit, so `0.6499999` became `650000` ppm
(= `0.650`) and was **promoted** — a teacher that was not confident enough got
past the 0.65 gate by rounding. Six digits is exactly ppm, so more is now
refused: `numberToPpm` returns null, the parser answers `schema:confidence-precision`
/ `schema:reward-precision`, and the bridge quarantines the raw text.
`TEACHER_VERDICT_GBNF` was narrowed to the same bound
(`number ::= "-"? ( "0" | [1-9] [0-9]* ) ( "." [0-9]{1,6} )?`) so a local model
that follows the grammar can never produce a value the parser refuses.

Tests: `TeacherBridgeTest.aSeventhDecimalIsRefusedInsteadOfRounded`,
`aCaseAboutToBePromotedByARoundedDecimalIsQuarantinedInstead` (`0.6499999` in a
real verdict → quarantined, `applied 0`, engine untouched), and the grammar↔schema
test now asserts the 6-digit bound.

### ⑤ A rollback never restores an engine checkpoint over a newer teach

`rollback(batchId)` restored the whole-engine snapshot unconditionally. After the
batch, a chat turn or a background cycle may have taught the engine something new;
the store kept that fact (the journal check only covered the batch's own topics)
while the restore deleted it from the engine — the store and the engine then
disagreed about what Synapse knew.

The bridge now keeps an **engine generation**: a counter of every `teach` it knows
about — each applied `CORRECT`, plus every chat/background teach announced through
`markEngineMutation()` (called by `TeacherTurnFlow`, i.e. by both real paths). A
batch records the generation it started at and the one it ended at, and
`rollback` refuses (nothing undone, engine and store untouched) when the current
generation is not the batch's end:

    refused = "newer-teach"   → found = true, entries = 0, engineRestored = false

Nothing is half-undone, so no mismatch is created; the Lab card says so
(`teacher_note_refused`). The refusal is not permanent: undoing the newer batch
first brings the generation back to this batch's end, and then it can be undone
(`rollbackLast()` already picks the newest batch that is undoable, never a stale
one).

Tests: `TeacherBridgeTest.aRollbackRefusesItsEngineCheckpointWhenANewerTeachExists`
(newer teach → `core.restores == 0`, the newer state survives, the store entry is
kept), `aRollbackAfterTheNewerBatchIsUndoneSucceeds` (refused → newer batch undone
→ older batch undone), `rollbackLastReportsNothingWhenEveryBatchIsStale`.

### ⑥ Every remaining engine move is announced

⑤ covered the paths a chat turn and the background learner take. Kaya's second
review listed the rest: the engine also moves from the Lab card, the Brain card,
a one-touch Auto Run and a `SYNSYNC1` import, and **none of them called
`markEngineMutation()`**. A batch stayed `generationAfter == engineGeneration`, so
`Rollback last batch` would restore its whole-engine checkpoint over whatever the
reset, bench, gate suite or import had just done to the engine.

| surface | call | what moves the engine |
| --- | --- | --- |
| Lab ③ `Teach` | `LabScreen` | `teach(fixture)` ×1 |
| Lab ③ `Reset` | `LabScreen` | `reset()` |
| Lab ③ restart | `LabScreen` | `save()` → `reloadFromDisk()` (reset + `nativeDeserialize`) |
| Lab ③ `Bench run` | `LabScreen` | `reset()` + `teach()` ×3 + 500 steps |
| Lab ③ `Run gate` | `LabScreen` | `runGate()` — the native suite resets and teaches on its own |
| Lab ③ overflow probe | `LabScreen` | `overflowTest()` — pushes past the 1024-event ring |
| Lab ② `Brain` `Reset` | `BrainSection` | `reset(seed)` |
| Lab ① `Auto Run` | `core/AutoRun.kt` | `resetTransient`, 3× teach, the gates, a bench |
| Lab ④ `SYNSYNC1 import` | `ui/SyncSection.kt` | `restoreState()` — the file replaces the state |

Each site now wraps its work in `EngineMutations.announce(teacher) { … }`
(`core/TeacherWiring.kt`, pure Kotlin so the JVM drives it):

    EngineMutations.announce(teacher) { core.runGate() }        // Lab ③
    EngineMutations.announce(teacher) { …SyncApplier(…).apply(e) }  // Lab ④
    teacher?.markEngineMutation()                               // Auto Run, once per run

Three rules keep it honest:

- **the mark is in a `finally`** — a bench that threw halfway through its resets or
  an import that failed after `nativeDeserialize` has still moved the engine, so
  the caller is never told "that batch is still undoable" because a block threw;
- **it is deliberately conservative** — the generation moves even when the move
  was undone (a refused import puts the old state back; Auto Run restores the
  user's blob in step 6). Refusing a safe undo costs one button press; restoring a
  checkpoint over a fact Synapse has learned costs the fact;
- **reads announce nothing** — recall, `captureSnapshot`, `captureEngineState`,
  the Brain telemetry and the sync preview leave the generation alone, which is
  what keeps the undo button usable during ordinary use.

`rollbackLast()` now also **names** the reason: when every batch in memory was
overtaken by an engine move it used to answer `found = false` (the Lab card said
"nothing queued"); it now answers `found = true, refused = "newer-teach"`, so the
card says the engine moved after the batch and nothing was undone. With no batch
at all it still reports `found = false`.

The Lab card's refusal line (en / ko / ja) was widened from "a newer fact was
taught" to "the engine moved after this batch (a teach, reset, reload or import)",
because that is now the honest reason.

`SynapseCore`'s class doc names which of its calls move the engine (`teach`,
`reset`, `resetTransient`, `reloadFromDisk`, `restoreState`, `runGate`,
`overflowTest`) and which do not (`step`, `setStimulus`, the flags), so a new
call site has one list to check.

Tests: `TeacherWiringTest.everyEngineMoveOutsideAChatTurnRefusesTheRollbackOfAnOlderBatch`
(one iteration per row of the table — the batch applied, the move announced, then
`rollbackLast()` **and** `rollback(batchId)` refused with `"newer-teach"`,
`entries 0`, `core.restores 0`, the fact kept and the engine still holding the
move), `announceCountsOneMoveEvenWhenTheBlockThrowsAndRunsWithoutABridge`,
`aBatchNothingMovedAfterIsStillUndoable` (reads never refuse an undo),
`TeacherBridgeTest.rollbackLastNamesTheNewerTeachWhenEveryBatchIsStale` and
`rollbackLastStillReportsNothingWhenThereIsNoBatchAtAll`.

### What the pass did not change

No C++ and no native surface: `./tools/run_cpp_tests.sh` (full gate, 262 PASS)
and `./tools/fast_check.sh` still match the golden replay byte for byte. No
release, no version published, `CoreJBH.github.io` untouched. Version moved to
`0.5.1-stageb` (code 11) so the debug APK installs over the previous one.

## 2i. The teacher actually has a model — Qwen 0.5B through llama.cpp (0.6.0-teacher)

Stage B shipped the bridge and a deterministic teacher; the local LLM was a
comment (`a quantised Qwen through llama.cpp later`). §2i is that later.

### What was reused, and what was not

| Reused from Coradian | Kept as-is |
| --- | --- |
| `app/src/main/cpp/llama/` — the vendored llama.cpp **v1.1.1** tree (qwen2/qwen3/qwen35 architectures, CPU only) | the whole tree, unmodified, 44 MB of source, no submodule |
| the CMake switches in `llama-jni/CMakeLists.txt` (no OpenMP, no Vulkan/CLIP/GPU, `GGML_CPU_ARM_ARCH=""`, static ggml, `--exclude-libs,ALL`) | copied into `app/src/main/cpp/CMakeLists.txt` with the same reasons |
| the GGUF header reader, the UTF-8 (`utf8.h`) conversion, the mmap load path, `busy`/free discipline | ported, with the agent's streaming chat loop replaced by one judging call |

What is **not** reused: Coradian's Kotlin `LlamaBridge`, its model catalog, the
Hugging Face *browser* (search, ranking, shop UI) and the whisper engine. Synapse
fetches exactly one known file (§2j) instead of browsing repositories: the Lab
puts *the* model the engine was built against on the phone, and a search UI
would be a way to put arbitrary weights there.

### Native layout

| File | What it is |
| --- | --- |
| `app/src/main/cpp/llama/` | llama.cpp v1.1.1, CPU only (Coradian v1.1.9 policy) |
| `app/src/main/cpp/teacher_prompt.{h,cpp}` | **pure C++17, no llama.cpp, no JNI** — the prompt, the answer extractor and the GBNF constant. Compiled into both the APK and `native-tests/teacher_prompt_test.cpp` |
| `app/src/main/cpp/llama_jni.cpp` | `Java_com_corejbh_synapse_teacher_NativeLlama_*`: inspect, load, free, and one `nativeJudge` that builds the prompt, decodes it, samples **under the grammar**, and reports `[tokens, meanLogprob, ms]` |
| `app/src/main/cpp/utf8.h` | Coradian's UTF-8 header, namespace renamed |

The engine is a **second** shared library, `libsynapse_llama.so` (4.8 MB stripped
in the APK). `libsynapse.so` still links only `log`, so the SNN core is unchanged
and a phone with no model never loads the engine at all (`NativeLlama.loaded` is
read lazily, on the first judgement).

### The grammar is the parser's, and it is checked

`TeacherVerdictSchema.GBNF` (Kotlin) and `synapse::teacher::kGrammar` (C++) must
be the same bytes:

- `native-tests/teacher_prompt_test.cpp` compares the C++ constant with an
  independent literal in the test — and the grammar it pins is identical to the
  Kotlin one because both were copied from §2g's schema;
- `TeacherGrammarParityTest` (JVM) reads `teacher_prompt.cpp`, un-escapes the
  string literal and asserts it equals `TeacherVerdictSchema.GBNF`.

A drift on either side fails a gate instead of turning every answer into
`schema:*`.

### Where the model comes from

No `.gguf` is committed (they are hundreds of MB). Three ways in, and since
v0.6.1 the first is the normal one:

1. **The app downloads it** — Lab ① → `Download Qwen 0.5B (469 MB)`. One pinned
   Hugging Face file, verified by SHA-256, renamed into `filesDir/models` only
   after it passes. Full detail in §2j.
2. **SAF / Download** — Lab → Teacher → `Import .gguf` opens the system picker,
   copies the chosen file into `filesDir/models`, verifies the `GGUF` magic, and
   renames `<name>.part` → `<name>.gguf` only after that. No storage permission
   is involved; the file becomes the app's own copy. Kept as the manual way in.
3. **A path in app storage** — `TeacherModelLibrary.configure(path)` (prefs key
   `synapse.teacher.model.path`) for files already inside the app's dirs.

`resolve()` prefers the configured path, then a Qwen-0.5B-looking name, then the
first `.gguf`. `resolve() == null` is a normal state: `TeacherHealth` becomes
`MODEL_MISSING`, the health line says `rule-based-device (no model on the phone)`,
and `FallbackTeacher` hands every case to `RuleBasedTeacher` — the queue, the
gates and the journal keep working.

### Three states, no crash

| `TeacherHealth.state` | When | What answers |
| --- | --- | --- |
| `MODEL_MISSING` | no `.gguf`, or the engine failed one judgement empty | rule-based |
| `MODEL_ERROR` | `libsynapse_llama` absent from the build, `ENGINE_MISSING`/`NOT_GGUF`/`TRUNCATED`/`UNSUPPORTED_VERSION` from the header reader, load returned 0 (reason kept from ggml's log callback), or a judge threw | rule-based, reason in `health.detail` |
| `MODEL_READY` | the model is loaded and answered | the model; rule-based only if an answer comes back empty |

One model resident at a time: a different file frees the old session first
(`LlamaTeacher.ensureLoaded`). Lab's `Free model` calls
`SynapseApplication.reloadTeacherModel()` so the next case loads what is on disk.

### Confidence calibration — measured, not claimed

`ConfidenceCalibrator` (pure Kotlin, §"gate" unchanged at **0.65 ppm**):

| signal | weight | where it comes from |
| --- | --- | --- |
| the model's claim (`confidence`) | 500 | its own JSON |
| mean token probability, `exp(meanLogProb)` | 300 | the sampler's logits (computed in `nativeJudge`), absent for the rule-based teacher |
| anchoring: does the correction equal the reference or the prediction? | 200 | `TeacherKeys` normalisation |

`calibrated = min(claim, weightedMean)`. **Calibration can only lower a claim** —
a 0.64 answer stays below the 0.65 gate however well it is anchored, so the gate
keeps measuring the teacher rather than the calibrator. `TeacherCalibrationTest`
walks the boundary: 0.9 claim + p≈0.1 tokens + no anchor ≈ 0.58 (quarantined),
0.7 claim + no logits + no anchor ≈ 0.643 (quarantined), 0.7 claim + matching
reference = 0.70 (promoted), 0.649 with perfect support stays 0.649.

### Telemetry — the three numbers the brief asked for

`TeacherTelemetry` (pure Kotlin, persisted in the same prefs, bounded):

| number | definition | where it shows |
| --- | --- | --- |
| **calibration** | mean raw ppm → mean calibrated ppm over parsed answers | Lab row `confidence raw → calibrated`; `teacher.log` `raw=… calibrated=…` |
| **0.65 quarantine rate** | `gateQuarantined / gateChecked` (PASS+CORRECT only) | Lab row `quarantined at 0.65` |
| **malformed rate** | `schema:*` parse failures over all calls | Lab row `malformed answers`; `teacher.log` `malformed=n/calls` |
| **latency** | per-call `engine.judge()` wall time (the engine's own `ms` when reported), nearest-rank `p50`/`p95`/max over the newest 128 calls | Lab row `latency` |
| **thermal** | `ThermalGuard`'s `ThermalSample` before and after each batch, plus the hottest battery temperature | Lab row `thermal (°C)` |
| **memory** | Java heap + `Debug.getNativeHeapAllocatedSize()` before and after each batch | Lab row `heap + native` |

Every batch also appends one line to `filesDir/teacher.log`
(`engine=… state=… batch=… judged=… applied=… quarantined=… rejected=… parse=…`
followed by the counters), rolled at 128 KB, the same discipline as
`bg_learn.log`.

### How to measure it on the phone (the numbers nobody has yet)

1. Install `app-debug.apk` (arm64) over the previous build — same debug key.
2. Lab ① → `Download Qwen 0.5B (469 MB)` and let it finish (§2j). The engine row
   turns `MODEL_READY` when the bar disappears; no second step. (Offline? Copy
   `qwen2.5-0.5b-instruct-q4_k_m.gguf` to `Download/` and use `Import .gguf`.)
3. Teacher ON → `Judge queue` (or let Wake-Sleep drain while charging).
4. Read the rows; `adb pull /data/data/com.corejbh.synapse/files/teacher.log`
   (or the Lab line) gives the same numbers as text.

**Open measurement (still owed, no phone on this host):** a real thermal run —
`p50`/`p95` per judgement, °C before→after over a 10-minute drain, and the
malformed rate with the grammar live. Everything needed to read them is wired;
the numbers themselves need the device.

### ABI

`abiFilters += "arm64-v8a"` since 0.6.0. llama.cpp + ggml is ~5 MB per ABI, and
the other three ABIs cannot run a 0.5B model usefully (armeabi-v7a is a 32-bit
address space; x86/x86_64 are emulators). Coradian ships arm64 only for the same
reason. Nothing in the C++ is arm64-specific: removing the `abiFilters` line
builds all four.

---

## 2j. The model downloads itself — one button, one checksum (0.6.1-teacher)

Iris and Kaya agreed the model should stop being the user's errand. Importing a
`.gguf` still works and is still documented (§2i), but the normal path is now a
button in Lab ① that fetches the one file the engine was built against.

### The artifact is measured, not remembered

| Field | Value | Where it was measured (2026-12-18) |
| --- | --- | --- |
| repository | `Qwen/Qwen2.5-0.5B-Instruct-GGUF` | — |
| file | `qwen2.5-0.5b-instruct-q4_k_m.gguf` | — |
| revision | `9217f5db79a29953eb74d5343926648285ec7e67` | `x-repo-commit` of the `resolve` URL |
| URL | `https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/9217f5d…/qwen2.5-0.5b-instruct-q4_k_m.gguf` | pinned to the commit, so the bytes behind the digest cannot change |
| size | **491,400,032 bytes** (469 MB) | HF API `siblings[].size` **and** `x-linked-size` |
| SHA-256 | `74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db` | `x-linked-etag` (HF serves the LFS digest there) **and** the digest of the whole file downloaded once on this host and hashed locally — the two agree |

The three constants live in `QwenModel.artifact` and `TeacherModelDownloadTest`
asserts their shape (64 lower-case hex, the exact size, the pinned revision in
the URL), so a typo cannot ship as "downloads 469 MB and throws it away".

### The pipeline — and what proves each step

| Step | Code | Test that fails without it |
| --- | --- | --- |
| ① a file with the model's name, length **and** digest is adopted, no request | `downloadLocked` | `aFileAlreadyOnThePhoneIsAdoptedWithoutANetworkRequest` (0 opens) |
| ② free space is checked before byte one | `availableSpace` | `aPhoneWithoutRoomIsToldBeforeAnythingIsWritten` (0 opens) |
| ③ bytes go to `<name>.part`, progress ≤ 5×/s | `fetchOnce` | `aVerifiedDownloadLandsAsTheModel` (monotone bytes, 100 %) |
| ④ a reset / 5xx is retried (3 attempts, 700 ms → 2 s); a 4xx or a portal page is not | `downloadLocked` | `aDroppedConnectionIsRetriedAndTheSecondAttemptSucceeds`, `aServerErrorIsRetriedButAClientErrorIsNot`, `anHtmlPageInsteadOfAModelIsRefusedWithoutRetrying` |
| ⑤ a body shorter than the published size is `SHORT` | `fetchOnce` | `aFileThatEndsEarlyIsRetriedAndThenReportedAsShort` |
| ⑥ `GGUF` magic in the first four bytes | `hasGgufMagic` | `aFileWithoutTheGgufMagicIsRefusedAndNeverBecomesAModel` |
| ⑦ SHA-256 of the file **on disk** vs the published digest | `Sha256.of` | `aWrongChecksumIsRefusedAndTheModelAlreadyOnThePhoneSurvives` (the old model is untouched) |
| ⑧ `Files.move(ATOMIC_MOVE)` — the only step that creates a loadable model | `moveAtomically` | every failure test above asserts the target does not exist |
| ⑨ cancel deletes the `.part` and never installs a model | `ensureActive()` before verify and before the rename | `cancellingMidDownloadLeavesNothingBehind` |
| ⑩ one download at a time | `running` / `BUSY` | `aSecondDownloadWhileOneIsRunningIsRefused` |

The loops are pure Kotlin (`TeacherModelDownloader` knows a `File` and a
`DownloadTransport`, not an `Activity`), which is why the JVM tests run the
production path. Two of them do not fake HTTP: `LocalModelServer` is a real
`ServerSocket` speaking HTTP/1.1 on localhost, and the download goes through the
real `UrlTransport` → `HttpURLConnection`, both for a `200` and for a `206` with
`Content-Range`. (`com.sun.net.httpserver` is not on the Android unit-test
classpath, so the server is hand-written.)

### From the last byte to `MODEL_READY`

The brief's requirement is that the engine row does not keep saying "no model on
the phone" after a successful download. Three calls, in this order, in
`TeacherBlock`:

```
app.teacherModels.configure(file.absolutePath)      // prefs: this is the model
app.reloadTeacherModel(warmUp = true)               // close + LlamaTeacher.preload()
engineState = app.teacherHealth.label()             // "qwen2.5-…gguf · qwen2 · 469 MB"
```

`reloadTeacherModel()` keeps its old behaviour by default (free the session, let
the next case load); `warmUp = true` adds the load. It runs inside
`withContext(Dispatchers.IO)` because it mmaps 469 MB — on the UI thread that is
a frozen screen, the same mistake §5e fixed for the import copy.
`LlamaTeacher.preload()` is `ensureLoaded` without a case, so it leaves exactly
the state the first queued case would: `MODEL_READY`, or `MODEL_ERROR` with the
reason (`aFinishedDownloadTurnsTheEngineReadyThroughPreload`,
`aDownloadThatNeverFinishedLeavesTheEngineWithoutAModel`).

### What the button says (en / ko / ja)

One state object drives the button, the bar and the line under it:
`downloading… 37 % · 173 MB / 469 MB · attempt 1/3` → `verifying SHA-256…` →
`model ready — qwen2.5-0.5b-instruct-q4_k_m.gguf (469 MB)`. While it runs, the
button is `Cancel download`; after a failure it is `Retry download` and the line
names the reason (HTTP code, dropped network, short file, wrong size, not a GGUF,
checksum mismatch, no storage, already running). `busy` disables Import and the
engine controls for the whole run, so a second writer cannot start.

### The permission, said out loud

`android.permission.INTERNET` is now in the manifest. What it means:

- **the download is the only socket in the app** — the SNN core, the teacher
  engine, learning, sync and chat are unchanged and stay local;
- the request carries the URL, a `User-Agent` (`Synapse/0.6.1`) and
  `Accept: application/octet-stream` — no device id, no account, no prompt, no
  content, and Hugging Face needs no account for a public file;
- with the model already on the phone the download makes **no request at all**;
- the FGS comment in the manifest was corrected too: the service still never
  touches the network.

### Tests at handoff

`testDebugUnitTest`: **276 tests, 0 failures** (250 at 0.6.1; the v0.6.2 pass adds
26 — §5f), of which `TeacherModelDownloadTest` is 21. Re-checked by mutation: disabling the SHA-256 comparison fails
`aWrongChecksumIsRefused…`; disabling the magic check fails
`aFileWithoutTheGgufMagic…`.

### What is still owed (§7)

- **A real 469 MB download on a phone**: Wi-Fi and mobile, a backgrounded app, a
  network switch mid-file, and the resulting `MODEL_READY`. The code path is
tested; the phone is the missing instrument.
- **No resume.** An interrupted download starts from zero (the `.part` is
  deleted on failure). Correct, and 469 MB is a minute on Wi-Fi — but a `Range`
  resume is the obvious next step if the owner downloads on mobile data.

---

## 5f. v0.6.2 — the card that said "Learning", and the missing way out (0.6.2-teacher)

JBH's two reports on `v0.6.1-teacher`:

1. **"모델 준비 완료, 백그라운드 ON, 알림 카드 표시 중인데 실행 중만 뜨고 안 돌아감.
   대기 0, 추론 시간 0. 원인 확인해."**
2. **"Synapse에 종료 기능도 넣어. 실행 중 상태에서도 끌 수 있어야 해."**

### ① "실행 중만 뜨고 안 돌아감" — three separate causes, one symptom

| # | Cause | Where the bug was | Fix |
| --- | --- | --- | --- |
| a | **the reader was a photograph** | `ui/LabScreen.kt` `TeacherBlock`: `var status by remember { mutableStateOf(teacher.status()) }` — read at composition, never again. A service that rehearsed (`TeacherTurnFlow.rehearsal`) and drained (`WakeSleep.drain`) all night left `pending 0 · p50 0 · applied 0` on screen | `core/TeacherLiveStatus` owns the reading; `LaunchedEffect(pulse)` (the same 1 s Lab tick that moves the thermal badge) calls `refresh()` and re-reads `teacherHealth.label()` |
| b | **the loop died silently** | `bg/BgLearningService.startLoop()` ran `runCycle()` straight inside its `while`: any throw (a JNI `Error`, a checkpoint write) ended the coroutine, and the card stayed on "Learning" over a dead loop | `core/BgCycleGuard.attempt` contains every throw (`CancellationException` is rethrown, or `stopLoop()` could not stop the service), `recordCycleError` publishes `cycle #N failed · <reason>` and writes `event=error` to `bg_learn.log`, and the loop waits `ERROR_REST_MS` (2 s) so a failing pass cannot spin |
| c | **nothing counted** | the card only restated the guard's decision (`run 100 ms · rest 1000 ms`) and Lab had no cycle at all | `core/BgProgress` + `BgProgressBoard` (a process-wide `StateFlow`): `cycles`, `lastCycleAtMs`, the mode it ran under, `errors`, `lastError`. The card detail and the Lab line are **one function**, `BgProgress.duty(...)` → `run 100 ms · rest 1000 ms · #7` |
| d | **Kaya's finding: the switch was off** | `TeacherMemoryStore.enabled` defaults to `false` (kept for the unit tests), so a phone that downloaded 469 MB or imported a `.gguf` still queued nothing — the same frozen zeros, for a different reason | `TeacherBlock` turns the teacher on at the moment a model becomes usable: `DownloadState.Ready` and a successful SAF import both call `enableTeacher()` (`teacher.teacherEnabled = true`, the button's `enabled` state, one `refresh()`) |

A cycle counts as finished only **after** its own log line (`BgProgressBoard.onCycle`
is the last statement of `runCycle`), so the number on the card is a fact about
completed work, not an intention. The count lives in the board and not in the
service's `cycleIndex`, so a sticky restart continues from `#42` instead of
falling back to `#1`; `onStop()` keeps it, so "it ran 42 cycles" survives the loop.

What each surface now says:

| Surface | Before | Now |
| --- | --- | --- |
| Shade card (learning) | `Learning` / `run 100 ms · rest 1000 ms` | `Learning` / `run 100 ms · rest 1000 ms · #7`, `burst · run 400 ms · rest 100 ms · #3` in burst, `cycle #7 failed · <reason>` when one threw |
| Lab ① teacher rows | `pending 0`, `p50 0`, `applied 0` forever | re-read every second: 대기 / 추론 시간 p50·p95 / 적용 / 격리 / engine state |
| Lab ① background row | nothing | `사이클 #7 · 마지막 2 s 전 · run 100 ms · rest 1000 ms · #7` (localised frame, the technical part is the card's own line), plus `N사이클 실패 · 마지막: <reason>` |

### ② 종료 — the way out that works from the running state

The app had no exit, and its two half-ways-out were each a dead end: the card's
Pause only stopped the *learning loop* (and does not exist on an Auto Run card),
and closing the activity left the foreground service learning in the shade.

**Stop (Auto Run, within the app).** `AutoRunPanel` shows a red **Stop** while a run
is in flight → `AutoRunHost.stop()` cancels the run's `Job`. Cancelling is the
whole stop, because `AutoRunRunner` now owns the other half:

```
run():
  savedBlob = worker.withCore { snapshotState() }      // the user's engine, before step 1
  try    { announceAutoRun(teacher) { runBody(...) } }
  catch (t) {
      withContext(NonCancellable) {                    // a cancelled coroutine would
          worker.withCore { restoreState(savedBlob); save() }   // throw before this ran
          onStep(0, 6, "stopped", FAILED, "engine restored to your saved state")
      }
      throw t
  }
```

So "Stop" means *you are where you were*: the bench fixture and the three teaches
never survive a run that was cut at step 3. `AutoRunHost`'s `finally` releases the
card (`ACTION_RUN_END`) and `_stopped` makes the panel say so instead of showing an
empty log over a dead step list.

**Exit (종료).** Two surfaces, one sequence, and the sequence is decided by
`core/ExitPlanner` (pure Kotlin, `ExitPlanTest`):

| # | Step | What it is |
| --- | --- | --- |
| ① | `CANCEL_RUN` | `AutoRunHost.stop()` — the runner restores and saves the user's engine |
| ② | `STOP_LEARNING` | `ACTION_STOP` to `BgLearningService`: **the user-pause path** — atomic checkpoint (`core.save()`), card 4101 swept (`STOP_FOREGROUND_REMOVE` + `NotificationManager.cancel`), the switch persisted **OFF** (`BgLearningSwitch.setEnabled(this, false)`), `stopSelf()`; a STOP that arrives at a service whose loop never ran now checkpoints before it stops too |
| ③ | `FINISH_TASK` | `Activity.finishAndRemoveTask()`, always last |

`hosted` / `cardPosted` / `learningOn` / `runRunning` decide which steps are in the
plan (a run card left in the shade with the switch off still gets ②, because a card
that outlives "exit" is the bug this pass is for). Surface wiring:

| Surface | How it reaches the plan |
| --- | --- |
| Lab ① background panel | `Exit` button → `AppExit.run(activity)` directly |
| Shade card, **both** kinds | a new `Exit` action → `PendingIntent.getActivity(MainActivity, ACTION_EXIT)`; a service cannot `finishAndRemoveTask()`, so → `MainActivity.onCreate` / `onNewIntent` runs `AppExit.run(this)` and composes nothing for that launch |

The learning card keeps `Pause` **and** gains `Exit`; the Auto Run card, which had
no action at all, now has `Exit`. `MainActivity.onPause` no longer saves the engine
while a run is in flight (that write would have persisted the fixture); the run's
own restore is the save.

Strings: `auto_run_stop`, `auto_run_stopped`, `bg_exit`, `bg_exit_note`, `bg_cycles`,
`bg_cycle_error` — `en` / `ko` / `ja`, and all three files carry the same key set.

### Tests (26 new, `testDebugUnitTest` = 276, 0 failures)

| Test | Pins |
| --- | --- |
| `BgProgressTest` (9) | a loop that has not cycled reads `#0` (not "alive"); each finished cycle moves the counter and its wall clock; stopping keeps the counts and a restarted loop continues at `#43`; a failing cycle is recorded, not thrown away; `run 100 ms · rest 1000 ms · #7` and `burst · … · #3`; the instance and the static format cannot disagree; `reset()` |
| `BgCycleGuardTest` (5) | a good cycle is not a failure; a throwing cycle is contained **and the next one runs**; an `UnsatisfiedLinkError` (a JNI `Error`, not an `Exception`) is contained too; `CancellationException` is rethrown and not counted; the reason falls back to the type name |
| `ExitPlanTest` (8) | every combination of run / hosted / switch / card → the ordered steps; cancel first, finish last, one of each; a run card in the shade with the switch off is still swept; a checkpoint is owed exactly when the loop owned the engine; Kaya's five exit checks mapped onto the plan |
| `TeacherLiveStatusTest` (4) | the first value is the composition read; a background cycle (queue → judge) shows up **on the next tick, not before**; one read per tick whatever the recompositions; the engine label moves from `rule-based-device (no model…)` to the model's label |

`./tools/run_cpp_tests.sh` (full gate), `./tools/fast_check.sh`,
`./gradlew testDebugUnitTest assembleDebug --offline`: all pass; the debug APK is
**15.8 MB** (15,811,521 B in this tree — debug multidex sharding makes an
incremental build vary by a few hundred KB between runs; the CI artifact is the
same `assembleDebug` task), `versionCode 15`, `versionName 0.6.2-teacher`.

---

## 5g. v0.6.3 — PARTIAL_WAKE_LOCK for background learning, and the teacher ANR fix (0.6.3-teacher)

Two changes in one version, both from JBH's device session on `v0.6.2-teacher`.

### ① Background learning keeps the CPU awake — and only while it learns

A pocketed phone deep-sleeps within seconds and Doze freezes the learning loop.
JBH's decision: hold `PowerManager.PARTIAL_WAKE_LOCK` (tag `Synapse:BgLearning`)
while the loop is actually learning, and release it the moment the guard backs
off. Kaya QAs it next to the battery guard.

| Piece | Where | What it does |
| --- | --- | --- |
| permission | `AndroidManifest.xml` | `<uses-permission android:name="android.permission.WAKE_LOCK" />` |
| pure policy + lease | `core/WakeLockPolicy.kt` (`WakeLockPolicy`, `WakeLockDriver`, `BgWakeLockLease`) | the whole hold/release rules, no Android import, JVM-tested |
| real driver | `bg/AndroidWakeLock.kt` (`AndroidWakeLockDriver`) | one non-reference-counted `PARTIAL_WAKE_LOCK`, tag `WakeLockPolicy.TAG` = `Synapse:BgLearning`, every acquire with timeout |
| wiring | `bg/BgLearningService.kt` | `wakeLock.apply(step, decision.mode)` right after `controller.onGuard(...)`, `releaseWakeLock()` in `stopLoop()`, `recordCycleError()`, and the loop coroutine's `finally` |

The rule, in one table:

| State | Lock |
| --- | --- |
| `NORMAL`, `BURST`, `THROTTLE` (card `LEARNING`) | **held** — first cycle acquires with the 10-minute timeout, every following cycle re-arms it (`BgWakeLockLease.renew`) |
| guard `PAUSE` → card `COOLDOWN` (thermal SEVERE+ / ≥ 41 °C / battery < 20 %) | **released in the same cycle**, before the checkpoint write and the 5 s poll; re-acquired when the guard resumes (`NORMAL`/`BURST`/`THROTTLE`) |
| `ACTION_PAUSE` / `ACTION_STOP` / switch off (`BgCard.NONE`) | **released at once** in `stopForUser` → `stopLoop()` |
| `onTimeout`, `onDestroy`, Auto Run host (`ACTION_RUN`), run end without resume | **released at once** in `stopLoop()`; the loop's `finally` releases again (idempotent) |
| a cycle threw (`BgCycleGuard` caught it) | **released** in `recordCycleError` and after the failed attempt, before `ERROR_REST_MS`; the next healthy cycle re-acquires |
| process killed without `onDestroy` | the 10-minute `acquire(timeout)` timeout lets the system drop it on its own |

`BgWakeLockLease` is idempotent: a second `acquire()` while held calls the driver
zero times, a `release()` of a lock that is not held calls the driver zero times,
and a driver that still reports held while the lease flag is clear is released
too. If the system timeout ever fired under a live lease, the next active cycle
notices `held == false` and acquires again.

`bg_learn.log` gains one field: `wake=1` while the lock is held, `wake=0` on a
Cooldown / pause / error line (`formatBgLearnLine(..., wakeHeld = ...)`).

### ② The `v0.6.2` device ANR — the teacher bridge held its monitor across inference

JBH's device: Auto Run PASS, background ON, then **ANR** (app frozen). Root cause
confirmed in code:

- `TeacherBridge.drain()` was `@Synchronized` and called `engine.judge(...)`
  (Qwen 0.5B through llama.cpp — seconds to tens of seconds) while holding the
  `TeacherBridge` monitor;
- `TeacherBlock`'s `LaunchedEffect(pulse)` called `live.refresh()` →
  `teacher.status()` **on the main thread every second**, and `status()` was also
  `@Synchronized` — so the UI thread waited on the judge and Android raised an ANR.

| Fix | Where |
| --- | --- |
| `status()` is **lock-free**: `AtomicReference<TeacherStatus>` snapshot, plain read; the engine label is overlaid live from the volatile `TeacherHealth` | `core/TeacherBridge.kt` |
| `refreshStatus()` rebuilds/publishes the snapshot; called at every state change: `teacherEnabled` setter, `observe`, `recordUserFact`, batch take / each `settleCase` / batch close, `rollback` | `core/TeacherBridge.kt` |
| `drain()` is no longer `@Synchronized`: a private `drainGate` serializes drains **with each other**; `engine.judge(...)` runs with **no bridge monitor held**; the verdict handling moved into `@Synchronized settleCase(...)` (milliseconds), which only takes the monitor for the parse/calibrate/gate/store/journal step | `core/TeacherBridge.kt` |
| `observe()`, `pendingCount()`, `rollbackLast()` therefore never wait on an inference | `core/TeacherBridge.kt` |
| the 1 s Lab tick reads off the main thread: `withContext(Dispatchers.Default) { live.refresh(); app.teacherHealth.label() }`; the telemetry-reset button calls `teacher.refreshStatus()` | `ui/LabScreen.kt` |

### Tests (17 new, `testDebugUnitTest` = 293, 0 failures)

| Test | Pins |
| --- | --- |
| `WakeLockPolicyTest` (15) | tag `Synapse:BgLearning` + 10-min timeout + active modes only; NORMAL / BURST / THROTTLE acquire with the timeout; guard Cooldown (thermal and battery) releases in the same cycle and resume re-acquires; user PAUSE / STOP and switch-off release at once; onDestroy / loop `finally` release; a throwing cycle still releases in `finally`; duplicate acquire/release are idempotent; a drifted driver is still released; each cycle renews the timeout instead of re-acquiring; a system timeout is recovered on the next active cycle; `bg_learn.log` carries `wake=1/0`; not held while the loop is stopped or the switch is off |
| `TeacherBridgeTest.statusReturnsWithin50MsWhileASlowJudgeIsRunning` | a judge blocked on a latch (held > 500 ms) on another thread: `status()` from a second thread returns in **< 50 ms** and reports the engine even before the drain returns |
| `TeacherBridgeTest.observePendingCountAndRollbackDoNotWaitForASlowJudge` | `observe()` still queues, `pendingCount()` and `rollbackLast()` return in **< 50 ms** while the judge is blocked; the case queued mid-judge is still pending afterwards |

`./tools/run_cpp_tests.sh` (full gate), `./tools/fast_check.sh`,
`./gradlew testDebugUnitTest assembleDebug --offline`: all pass; debug APK
**15.1 MB** (15,092,353 B), `versionCode 16`, `versionName 0.6.3-teacher`.

**Owed on the phone** (nobody should claim these from the JVM): a real pocket /
screen-off run with `dumpsys power | grep Synapse` showing `Synapse:BgLearning`
held in NORMAL/BURST and gone in Cooldown, pause, stop and after process death;
the battery cost per hour; and a real Qwen 0.5B background drain while the Lab
card is open, with no ANR and live rows moving.

---

## 5h. v0.6.4 — the teacher's confidence is measured, and the wake lock has an owner (0.6.4-teacher)

Two findings from the 2026-12-18 research pass and Gilbert's code review, both
closed here. Nothing else was changed: queue/rollback persistence and
Dreaming / Reflex / causal-chain / prediction-debt stay out of this version.

### ① The 0.65 gate was measuring the teacher's own claim

Three things were wrong at once, and they compounded:

| # | What the code did | Why it was wrong |
| --- | --- | --- |
| 1 | `ConfidenceCalibrator.anchorPpm` returned **1.0 for every `PASS`** ("there is no text to check") | with `calibrated = min(claim, 0.5·claim + 0.3·tokens + 0.2·anchor)`, an anchor of 1.0 means `0.5·claim ≥ 0.45` clears the gate: **any claim ≥ 0.90 passed at any token probability, including none**. A teacher that wrote `"confidence":0.95` about an unsupported prediction reinforced a stored fact |
| 2 | `meanLogprob` averaged **every** generated token, including the GBNF-forced boilerplate (`{"verdict":"PASS","correction":`, keys, literals, braces) | those tokens are the schema, not the model's choice — the mean mostly measured how well a 0.5B model copied a grammar it could not deviate from |
| 3 | the per-token log-probability was taken over the **raw** logits (all ~151k vocabulary entries, grammar mask not applied) | almost all of that mass sits on tokens the grammar forbids, so a well-constrained answer scored as if the model had been guessing |

**What changed**

| Piece | Where | What it does |
| --- | --- | --- |
| content vs structure | **new** `app/src/main/cpp/teacher_logprob.{h,cpp}` (`VerdictStreamClassifier`) | a small JSON string scanner follows the answer as it is emitted and marks each token: bytes inside the `correction` value are **content**, everything else (keys, punctuation, the verdict/origin literals, numbers) is **structure**. A token that straddles the boundary counts as content; an escaped quote inside the correction does not end it |
| the mean | `LogprobTally` (same file) | averages the content tokens only, keeps the structural mean beside it, and drops NaN/±inf instead of counting them as 0 |
| the denominator | `masked_logprob` (same file) + `llama_jni.cpp` | the sampler chain (`grammar`, penalties, `top_k 40`, `top_p`, `temp`) is applied to the logits **before** the token is read out, and the log-probability is taken over the candidates that survived — the distribution the model was actually choosing from |
| the JNI contract | `llama_jni.cpp` `nativeJudge` | `stats` is now 5 floats `[generatedTokens, meanContentLogprob, elapsedMs, meanStructuralLogprob, contentTokens]` (was 3). A `PASS` has no content token, so its mean is **NaN = "nothing measured"**, never 1.0 |
| the signal | `TeacherSignal` (`core/TeacherCalibration.kt`) | carries `contentTokens` and `structuralLogprob` next to `meanLogprob`; `LlamaTeacher` reads all five slots |
| the PASS anchor | `ConfidenceCalibrator.passAnchorPpm` | a `PASS` is the claim *"what is stored here is right"*, so it is anchored to the fact it would reinforce: prediction agrees with the stored fact (or the reference) **1.0**, contradicts **0.5**, nothing to check **0.6** (`PASS_ANCHOR_NONE_PPM`) |
| the ceiling | `ConfidenceCalibrator.calibrate` | for a `PASS`, `calibrated = min(claim, blend, anchor)` — an approval cannot be surer than its support, however loudly the model claims |
| the circularity | `TeacherStoredFact.independent` | `observe()` writes the prediction into the store as `SYNAPSE_MEMORY`; a `PASS` agreeing with *that* agrees with itself, so `SYNAPSE_MEMORY` is not counted as support. Only a `USER_EXPLICIT` fact or an earlier `TEACHER_HINT` is |

The arithmetic, over the weights that did not change (`claim 500 · tokens 300 · anchor 200`):

| verdict | claim | tokens | anchor | before | after |
| --- | --- | --- | --- | --- | --- |
| PASS, nothing stored, nothing to compare | 1.0 | no signal | 0.6 | **1.00 → promoted** | 0.60 → quarantined |
| PASS, nothing stored, tokens p ≈ 0.05 | 0.95 | 0.05 | 0.6 | **0.69 → promoted** | 0.60 → quarantined |
| PASS, contradicts the stored fact | 1.0 | 1.0 | 0.5 | **0.90 → reinforced** | 0.50 → quarantined |
| PASS, agrees with the stored fact, good tokens | 0.9 | 0.95 | 1.0 | 0.9 → reinforced | 0.9 → reinforced (unchanged) |
| CORRECT, matches nothing, guessed tokens | 0.95 | 0.05 | 0.5 | 0.59 → quarantined | 0.59 → quarantined (unchanged) |

### ② The wake lock could be released by the wrong cycle

`PowerManager.WakeLock` here is **not** reference counted (`setReferenceCounted(false)`),
so one `release()` drops the lock however many times it was acquired. The lease
tracked that with an unsynchronized `flag: Boolean`, which cannot tell *"this
cycle's lock"* from *"a lock"*:

```
t0  cycle A: apply(LEARNING) → acquire            flag=true,  held
t1  guard pauses → apply(COOLDOWN) → release      flag=false, free
t2  resume → apply(LEARNING) → acquire            flag=true,  held
t3  cycle A's finally runs late → release          flag=false, FREE  ← B's lock, dropped
t4  next cycle re-acquires (self-healing, but t3–t4 may sleep)
```

**What changed** (`core/WakeLockPolicy.kt`, `BgWakeLockLease`)

| Piece | What it does |
| --- | --- |
| `synchronized(monitor)` state | every state change under one monitor; `heldGeneration` is `@Volatile` so the lock-free `held` read stays honest |
| `generation: Long` | monotonic, never reused; `0` = never issued |
| `WakeToken(generation)` | proof of ownership returned by `acquire()` / `apply()`; `release(token)` refuses a token from another generation and counts it in **`staleReleases`** |
| system-timeout recovery | `renew()` on a lock the system dropped re-takes it under a **new** generation; `apply()` returns the *current* owner token (`lease.token`), so a caller never holds a token that cannot free the lock |
| `releaseAll()` | stop / `onDestroy` / `onTimeout` / error path — ignores generations on purpose, because a guard that cannot be bypassed is a lock that outlives the loop |
| service wiring | `bg/BgLearningService.kt` keeps `@Volatile cycleToken` between cycles and passes it as `apply(..., current = cycleToken)`; every stop path calls `releaseWakeLock()` → `releaseAll()` |
| observable failures | Gilbert's point: `runCatching { wakeLock.apply(...) }` swallowed a failing lock. It is now `try/catch` → `recordWakeLockError(...)`: `BgProgressBoard.onWakeError` (a new Lab row `bg_wake_error`, en/ko/ja), one `wake-error` line in `bg_learn.log`, and `Log.w`. The learning cycle still runs |

### Tests

- **C++ (`./tools/run_cpp_tests.sh`, 8 gates, **71 checks**)** — the new
  `teacher_logprob_gate` is **43 checks**: a PASS has no content token; exactly the
  correction's four tokens are content in a CORRECT answer; the opening/closing
  quotes, keys, literals and numbers are structure; a token straddling the
  boundary is content; an escaped quote does not end the value; a value under
  `correctionHint` is not the correction; the mean is over content tokens only; no
  content token is NaN (not 1.0); NaN/−inf are dropped; a masked token carries no
  mass; a forced single candidate is `log p = 0`; **the same content token scores
  far lower under the raw vocabulary** (the pre-0.6.4 number); and every
  impossible measurement is NaN.
- **JVM (`./gradlew testDebugUnitTest`): 315 tests, 0 failures** (was 293).
  `WakeLockPolicyTest` 23 (was 15): the seven generation-guard regressions —
  `aStaleFinallyFromThePreviousCycleDoesNotReleaseTheNewLock` (the exact t0–t4
  sequence), `aStaleTokenCannotReleaseAfterASystemTimeoutReacquire`,
  `renewFromAnOlderGenerationIsIgnored`, `releaseAllReleasesEvenWithAStaleToken`,
  `theGenerationOnlyIncreasesAndNeverReusesANumber` (10,000 acquire/release pairs),
  `aCooldownThenResumeKeepsExactlyOneLiveGeneration`, and
  `twoThreadsRacingAcquireAndReleaseNeverLeaveTheLockHeldAfterStop` (2 threads ×
  2,000 passes; every refused release is counted). `TeacherCalibrationTest` 24
  (was 14): the PASS anchor cases plus
  `aPassWithNothingBehindItCannotReachTheGateHoweverSureItSays`,
  `aPassAtNinetyFiveCannotReachTheGateWithoutSupport`,
  `aPassThatOnlyTheModelItselfWroteCannotBePromoted`,
  `aPassThatContradictsTheStoredFactIsQuarantined`,
  `aSynapseMemoryFactIsNotEvidenceForItsOwnPass`, and two positive controls that
  the supported path still reinforces. `TeacherBridgeTest` 37 (was 33): four
  end-to-end drains through the **calibrated** bridge — a Qwen `PASS` at 0.95 with
  no content token is quarantined (`confidence-below-gate`) instead of
  reinforcing, a `PASS` contradicting the user's fact is quarantined, a CORRECT at
  0.95 with guessed tokens is not applied, and a CORRECT that repeats the
  reference still applies. `BgProgressTest` 10 (was 9): a wake-lock failure is
  counted apart from a cycle failure.
- `./tools/fast_check.sh` and `./gradlew assembleDebug --offline`: pass; debug APK
  **15.1 MB** (15,108,561 B), `versionCode 17`, `versionName 0.6.4-teacher` (the
  native library builds with the rewritten sampler loop: `llama_jni.cpp` now
  applies the sampler chain itself, reads the chosen token out of the masked
  candidate array, and never calls `llama_sampler_sample`).

**Owed on the phone — nobody should claim these from the JVM or from a desk:**

- the calibration numbers themselves: ECE / reliability / AUROC / `risk(0.65)` /
  `coverage(0.65)` over the 140-case held-out set (research §3.4). What is proven
  here is that a claim **alone** can no longer clear the gate; whether `0.65` is
  the right gate, and whether the content mean is well calibrated on a 0.5B model,
  is a measurement, not a code change.
- the token weights (`claim 500 · tokens 300 · anchor 200`) are unchanged on
  purpose — the research proposed `300 · 400 · 300`, but that is a tuning
  decision that needs the measurement above first.
- `staleReleases` on a real race: it is a counter, so `bg_learn.log` will show
  whether the `OFF → ON` race ever fires on the phone.
- no wake lock, temperature or battery figure is claimed for this version.

---

## 5i. v0.6.5 — the duplicate return and the NaN token signal (0.6.5-teacher)

JBH's `[auto-20261218]` instruction: two fixes only; queue/rollback persistence
stays out of this version again.

### ① `BgWakeLockLease.apply()` had a duplicate, unreachable `return acquire()`

The last two lines of `apply()` were both `return acquire()`; the second could
never run. Deleted. No behaviour change: `WakeLockPolicyTest` still pins the
single acquisition path and the generation guard.

### ② A `CORRECT` with a NaN token signal could clear 0.65 on claim + anchor

`ConfidenceCalibrator.tokenConfidencePpm` treats NaN/±inf as "no signal" (null),
so the token weight (300) dropped out of the blend. For a `PASS` that is harmless
— the anchor is a ceiling — but for a `CORRECT` it left
`blend = (500·claim + 200·anchor) / 700`: claim 1.0 plus an anchor of 1.0 (the
correction repeats the reference) blended to 1.0 and cleared the gate with no
measured token behind it. `LlamaTeacher` maps a NaN content mean from JNI to
`meanLogprob = null` inside a reported `TeacherSignal`, which hit the same path.

**What changed**

| Piece | Where | What it does |
| --- | --- | --- |
| `ConfidenceCalibrator.hasInvalidTokenSignal(verdict, signal)` | `core/TeacherCalibration.kt` | true only for a `CORRECT` with a **reported** signal (`signal != null`) whose `meanLogprob` is null, NaN or ±inf. `signal == null` (rule-based engine / no logits) is unchanged, and a `PASS` with a null mean is still the normal no-content-token case handled by the anchor ceiling |
| `ConfidenceCalibrator.calibrate` | same | an invalid token signal on a `CORRECT` calibrates to **0** (below the 0.65 gate); claim + anchor alone can no longer pass it |
| `TeacherBridge.settleCase` | `core/TeacherBridge.kt` | explicit `CORRECT` branch before the gate: quarantined with reason `invalid-token-signal` (also protects a bridge whose calibrator is `None`) |

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 320 tests, 0 failures** (was 315).
  `TeacherCalibrationTest` 26 (was 24):
  `aCorrectWithAnInvalidTokenSignalCannotPassOnClaimAndAnchorAlone` (NaN, ±inf,
  and a reported signal with a null mean → 0) and
  `anAbsentSignalStillLeavesTheRuleBasedPathOpen`. `TeacherBridgeTest` 39 (was
  37): `aCorrectionWithANanTokenSignalIsQuarantinedNotTaught` and
  `aCorrectionWithNoContentMeasurementIsQuarantinedEvenWithoutTheCalibrator`.
  `LlamaTeacherTest` 15 (was 14):
  `aNanContentMeanFromTheEngineIsQuarantinedNotTaught` — the production shape
  (JNI NaN → `LlamaTeacher` null → bridge quarantine).
- **C++ (`./tools/run_cpp_tests.sh`): 8 gates, FULL GATE PASSED** (71 checks;
  unchanged — no C++ was touched). `./tools/fast_check.sh`: FAST-CHECK PASSED.
- `./gradlew assembleDebug --offline`: pass; debug APK **15.1 MB**
  (15,108,561 B), `versionCode 18`, `versionName 0.6.5-teacher`.

---

## 5j. v0.6.6 — the cycle counter, the thermal drain hold and the 96 s judge (0.6.6-teacher)

`[device-20261219-0220]` (JBH's screenshot at 02:20) showed three symptoms on the
phone, battery **39.3 °C** (THROTTLE):

- the card said Learning all day with **0 cycles · #0 · run 0 ms · rest 0 ms**
  ("백그라운드 사이클 0회·#0·run/rest 0ms");
- the teacher showed **pending 0 · quarantined 1 · applied 0 · PASS 0**, engine
  `qwen-gguf→rule-based-device`, latency **p50/p95 96,138 ms**, confidence
  **0.48 → 0.48**;
- heap + native 55 → 443 MB.

### ① The cycle counter and its duty never moved before a cycle finished

| Piece | What it did | What changed |
| --- | --- | --- |
| `BgProgressBoard` | `onStart()` wrote `runMs = 0, restMs = 0`; only `onCycle()`, the very last line of `runCycle()`, ever wrote `mode / runMs / restMs` again | **new** `onDecision(mode, runMs, restMs)`, called in `cycleOnce()` right after `machine.update(sample)` — before the cycle's work (or a teacher drain) can hold it. `onCycle()` is still the only place `cycles` moves: the count stays a fact about finished work |
| duty format | `PAUSE` printed `run 0 ms · rest 0 ms` | `BgProgress.duty(PAUSE, …)` is `cooldown · paused · #N`; NORMAL / THROTTLE / BURST are unchanged (`run 100 ms · rest 1000 ms · #7`, `burst · …`) |
| `WakeSleep.shouldDrain` | cycle 0 drained (`0 % IDLE_EVERY == 0`, BURST unconditional), and `THROTTLE` drained on every 6th cycle — while cycle 0 was also the teach + save cycle (`BgDuty.teachesOn(0)`) | `cycleIndex > 0` required; **only NORMAL and BURST** may drain; THROTTLE (38 °C+) and PAUSE never do |
| `WakeSleep.BATCH` | 4 cases per drain | **1** — one slow judge delays the loop by one case, not four |
| thermal hold visibility | at THROTTLE the queue was skipped with nothing said | **new** `WakeSleep.thermalHold(mode, pending, teacherEnabled)` → `"THROTTLE"` / `"PAUSE"` / `""`, and `BgLearningService.noteDrainHold`: at the transition it writes `event=teacher-drain-paused reason=THROTTLE` to `bg_learn.log` (and `teacher-drain-resumed` when the phone cools), sets `BgProgress.drainPaused` (Lab row `bg_drain_paused`, en/ko/ja) and `TeacherBridge.noteDrainPaused` → `TeacherStatus.drainPaused` (Lab teacher row `teacher_drain_paused`). **The learning cycle itself keeps running at THROTTLE** — only the drain is held |
| log reason | `reason=` printed only for `PAUSE` | `formatBgLearnLine` also prints `reason=` for `teacher-drain-paused`, so the line is `… event=teacher-drain-paused reason=THROTTLE` |

The episode the device hit: cycle 0 taught + saved and then entered `teacher.drain()`
**inside `worker.withCore`**, holding the heavy inference in front of the very
first `onCycle()` — so `#0` never moved while the engine wait ran. With cycle 0
excluded and the drain held at THROTTLE, the first cycle finishes in its 20–100 ms
and the counter moves.

### ② 96,138 ms judge and the empty-string fallback

| Cause | Fix |
| --- | --- |
| `DEFAULT_THREADS = cores - 1` (6–7 threads) across big + little cores: every matmul waits on the slowest little core | `LlamaTeacher.DEFAULT_THREADS = 4` (the Coradian baseline) |
| `contextSize = 2048`: KV cache + attention cost per token for a prompt + verdict that fits far inside it | `DEFAULT_CONTEXT_SIZE = 512`; a prompt that would not fit is refused as `PROMPT_TOO_LONG` (blank → rule-based fallback), never truncated |
| `maxTokens = 128` | `DEFAULT_MAX_TOKENS = 96`, now only a runaway bound |
| the grammar sampler masked all 151,936 vocab entries and then penalties / top_k(40) / top_p / temp walked the whole masked array on every token | `llama_jni.cpp` applies the grammar sampler **on its own** first, compacts the `-infinity` entries out in place, then runs penalties / top_k / top_p / temp / dist on what the grammar still allows. The allowed set and the post-mask distribution are the same ones v0.6.4's `masked_logprob` was defined over — the denominator is still "the candidates the sampler kept" |
| generation continued to EOG / the 128-token cap after the object was already closed; a cut at `max_new` left `extract_verdict` returning `""` → `FallbackTeacher` → `RuleBasedTeacher` → `UNCERTAIN 0.48` for a no-reference case → quarantined `0.48→0.48` | the loop **breaks the moment `extract_verdict(output)` is non-empty** — the first complete `{…}` ends generation (the same predicate as the return, so "stopped here" and "returned this" cannot disagree; a `}` inside the correction string does not count). `candidates` and `kept_logits` are allocated once outside the token loop (reserved) and reused with zero per-token allocation |

### ③ `teacher.log` now says why a case was quarantined or moved

`TeacherBridge.settleCase` records one note per judged case, and `drain()` writes
them after the batch summary line (`batch=N case=… offer=… verdict=… outcome=…
reason=… claim=… calibrated=… tokens=… content=… ref=0|1 pred=0|1 lat=…ms topic=…`).
The outcomes are `applied` (`reason=gate-passed`), `reinforced`
(`pass-reinforced` / `pass-no-fact`), `blocked` (`user-explicit`), `quarantined`
(`uncertain` / `confidence-below-gate` / `invalid-token-signal`) and `rejected`
(`verdict-reject` / `claimed-authority` / `blank-correction` / `engine-refused`),
plus `verdict=MALFORMED outcome=quarantined reason=<parse reason>`. The device's
one quarantined case reads
`verdict=UNCERTAIN outcome=quarantined reason=uncertain claim=0.48 calibrated=0.48 ref=0`
— a no-reference case where the fallback could not know better.

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 331 tests, 0 failures** (was 320).
  `BgProgressTest` 13 (was 10): `aGuardDecisionIsShownBeforeTheFirstCycleFinishes`,
  `cooldownIsSaidAsCooldownNotAsZeroMilliseconds`,
  `aDrainHoldIsPublishedAndClearedOnCoolStopAndRestart`. `TeacherWiringTest` 22
  (was 16): the rewritten Wake-Sleep table (cycle 0 never drains, THROTTLE never
  drains at any cycle, BURST/NORMAL after cycle 0),
  `wakeSleepDrainsOneCaseAtATime` (BATCH == 1, 3 → 2 pending after one drain),
  `aThermalHoldNamesWhyTheQueueIsNotDraining`,
  `aThrottledPhoneKeepsLearningWhileTheTeacherQueueWaits` (20 THROTTLE cycles run,
  the teacher is never called, the queued case survives and drains once the phone
  cools to NORMAL), `theBridgeShowsTheDrainHoldUntilTheHoldEnds`,
  `aCaseWithNoReferenceLogsWhyItWasQuarantined`, and
  `appliedPassAndGateQuarantineEachLogTheirTransition` (applied CORRECT,
  PASS below the gate, supported PASS → reinforced). `AutoRunTest` 22 (was 21):
  `aTeacherDrainPauseLineCarriesTheThermalReason` (`39.3 °C` THROTTLE line carries
  `event=teacher-drain-paused reason=THROTTLE`; resumed line carries no reason).
  `LlamaTeacherTest` 16 (was 15):
  `theTeacherAsksForFourThreadsASmallContextAndNinetySixTokens` (load gets 512 /
  4, judge gets 96, and the three constants are pinned).
- **C++ (`./tools/run_cpp_tests.sh`): 8 gates, 74 checks (was 71)** — three new
  `teacher_gate` checks: an object is not complete before its closing brace, is
  complete the moment the brace arrives (the early-stop predicate), and stays
  complete with trailing tokens still to come. `./tools/fast_check.sh`: pass.
- `./gradlew assembleDebug --offline`: pass, native `llama_jni.cpp` rebuilt for
  arm64-v8a; debug APK **15.1 MB** (15,138,037 B), `versionCode 19`,
  `versionName 0.6.6-teacher`.

**Owed on the phone — CI and the JVM cannot time llama.cpp:**

- the real latency after 4 threads / 512 context / early stop, and that the
  `qwen-gguf→rule-based-device` fallback stops appearing on a normal case.
- `event=teacher-drain-paused reason=THROTTLE` on a hot phone, and the cycle count
  moving at THROTTLE while the queue is held.
- a prompt long enough to exceed 512 tokens is refused as `PROMPT_TOO_LONG` and
  falls back (not yet observed on the phone).

---

## 5k. v0.6.7 — the teacher drain leaves the learning cycle (0.6.7-teacher)

`[device-20261219-0727]` (JBH's report): learning stopped at **`#12`, last 52 s
ago, run 100 / rest 1000 · thermal NONE · 35.9 °C · 22 %`**. Cycle 12 is a NORMAL
cadence drain (`12 % WakeSleep.IDLE_EVERY == 0`). `BgLearningService.runCycle()`
still called `teacher.drain(WakeSleep.BATCH)` **inside the `worker.withCore`
block**, so the Qwen 0.5B judge held the single `CoreWorker` mutex for its full
inference: the cycle counter sat at `#12` and Chat / Lab / the loop waited on the
same lock.

### ① The drain runs on its own job, outside `CoreWorker`

| Piece | What changed |
| --- | --- |
| `BgLearningService.runCycle()` | the `teacher.drain(...)` call is **gone from the `withCore` block**; after `onCycle()` (outside the lock) the finished cycle is offered to `BgTeacherDrain.afterCycle(decision, finishedCycle) { stopping || runHost }` |
| **new** `core/BgTeacherDrain.kt` | single-flight rule in pure Kotlin: `WakeSleep.shouldDrain` (NORMAL every 6th cycle, BURST after cycle 0, never THROTTLE/PAUSE/cycle 0, teacher off or empty queue) **and** `inFlight == false` → `scope.launch(Dispatchers.IO)`. One `drainJob` at a time; `active` stays true until a cancelled judge really returns. `onDraining(true)` at start, `false` at end / cancel (on a real change only); `onResult` logs the same `event=teacher reason=drain judged=… applied=… quarantined=…` line to `bg_learn.log` (now one line at a time under `LOG_LOCK`) |
| `SynapseTeacherCore` | takes `CoreWorker` instead of the raw `SynapseCore`: `captureEngineState` / `applyCorrection` / `restoreEngineState` / `flush` (and `captureSnapshot`) go through `CoreWorker.onCoreThread` → raw when already inside `withCore` (mutex non-re-entrant), else `runBlocking { worker.withCore { … } }`. Called from the IO drain thread, never from a `withCore` block |
| **deadlock guard** | the drain now holds `CoreWorker` only briefly, so the lock order is **`CoreWorker → bridge monitor`** (the loop holds the worker inside `withCore` while calling `captureBefore` / `observe`). `settleCase` is split in three phases: parse/gate/store under the monitor, `core.applyCorrection` **outside** it, record under it again; `captureBefore` / `observe` capture the snapshot before taking the monitor. The bridge monitor is never held across a `CoreWorker` wait |
| `TeacherBridge.drain(limit, abort)` | new `abort` predicate checked before and **after** `engine.judge`: a cancelled drain (Pause/Stop/Auto Run takes the card) `requeue`s its case (`TeacherQueue.requeue`, front, dedup kept) instead of settling a correction into an engine an Auto Run owns; returns `judged = 0` |
| rollback guard | the batch's `generationBefore` is read at `takeBatch`; if the engine generation moved during the judge (the loop keeps rehearsing now — a `teach` landed after the checkpoint), the batch is recorded as `NO_ROLLBACK_GENERATION` with its checkpoint dropped and `rollbackLast()` refuses it as overtaken (same message as `REFUSED_NEWER_TEACH`) instead of restoring a checkpoint that predates the newer fact |
| `stopLoop()` / `hostRun()` / `onDestroy()` | `stopLoop` (and so every stop path) calls `teacherDrain.cancel()`: job cancelled, indicator cleared now; `runHost` is `@Volatile` and the abort lambda sees it, so an in-flight judge requeues after returning and no new drain starts; `appendLog` is serialized with `LOG_LOCK`; `cycleIndex` / `runHost` are `@Volatile` |

### ② `draining` is visible while the judge runs

- `BgProgress.draining` + `BgProgressBoard.onDraining(Boolean)` (cleared by `onStop()` and `onStart()`).
- `TeacherStatus.draining` + `TeacherBridge.noteDraining(Boolean)` (set by `drain()` itself, cleared in its `finally`, and explicitly cleared on Pause/Stop).
- `AutoRunPanel`: `bg_draining` line (`teacher drain running · learning continues` / `교사 드레인 실행 중 · 학습 계속` / `教師ドレイン実行中 · 学習は継続`).
- `LabScreen` teacher block: `draining` row (`running (learning continues)` / `실행 중 (학습 계속)` / `実行中 (学習は継続)`).
- Lab `Judge queue` now runs `withContext(Dispatchers.IO) { teacher.drain() }`; `Rollback last batch` stays inside `worker.withCore` (its restore/flush see `onCoreThread` and take the raw core).

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 337 tests, 0 failures** (was 331).
  **new** `TeacherDrainTest` (5): `aSlowJudgeDoesNotBlockTheLearningCycles`
  (cadence cycle 6 starts the one drain; cycles 13–24 are offered while the
  latched judge is held blocked ≥ 600 ms, cycle 18 is refused by single-flight,
  the cycle counter keeps moving, `draining` is true on board and bridge then
  clears), `twoDrainsNeverOverlap` (BURST cycles 1..6, 3 cases, max 1 judge at a
  time, `[true,false]` × 3), `drainingIsSetAtStartClearedAtEndAndClearedImmediatelyOnCancel`
  (cancel flips the indicator at once, the cancelled judge still unwinds, its
  case is requeued untouched, the next drain starts only after it returns, and
  `BgProgressBoard.onStop()` clears too), `anAbortedDrainPutsTheCaseBackWithoutTouchingTheEngine`,
  `aBatchOvertakenByANewerTeachCannotRestoreItsStaleCheckpoint`.
  `BgProgressTest` (14, was 13): `aDrainInFlightIsPublishedAndClearedByStopAndRestart`.
- **C++ (`./tools/run_cpp_tests.sh`): 8 gates, 74 checks** — unchanged (no C++
  change); `./tools/fast_check.sh`: pass.
- `./gradlew assembleDebug --offline`: pass, `versionCode 20`,
  `versionName 0.6.7-teacher`, debug APK **15,128,385 B**.

**Owed on the phone — CI and the JVM cannot time llama.cpp:**

- the cycle counter moving past `#12` while a real Qwen judge runs (no stall),
  and `draining` showing on the Lab row and Auto Run panel for the duration.
- Pause/Stop during a judge: `draining` clears at once, the case returns to
  `pending`, and no correction lands after the stop.
- Rollback of a background batch while the loop kept rehearsing: refused as
  overtaken instead of restoring an older checkpoint.

---

## 5l. v0.6.8 — the 32-bit counter wrap, its saved-state migration, and natural-language Chat (0.6.8-teacher)

`[chat-20261219-0934]` / `[chat2-20261219]` (JBH on the phone): after 1,000
learning cycles Chat "answered" every prompt with the four-line debug ledger
(`Learned memory #N · LTP ... / LTD ...`, `score ... SNN ... HDC ...`, `WM/LTM ...`)
and the footer read **`LTP -1638779978 / LTD -538303958` at `t=1586237816`**.
Two bugs, fixed together (Iris confirmed both, `[chat2-20261219]`).

### ① `timestep`, `sequenceId`, `ltp`, `ltd` are int64 and saturate

| Piece | What changed |
| --- | --- |
| `snn_core.h` | `timestep_`, `seqId_`, `ltp_`, `ltd_` are `int64_t` (were `int`). `ltpCount()/ltdCount()/timestep()/sequenceId()` return `int64_t`; `GateReport.ltp/ltd` are `int64_t`. `kVersion` is **4** (`kLegacyVersion = 3`). `layout::kCounter64 = 38400` → `kTotalBytes = 38432` |
| `snn_core.cpp` | every increment goes through `satInc64()` (stops at `INT64_MAX` — no wrap, no signed-overflow UB). `spikeSeq_` saturates at `INT32_MAX`; ring entries keep the low 32 bits of `timestep_` so the display ring still works past 2^31. `Memory.teachLtp/teachLtd` stay int32 and are clamped per teach. The 16 int32 header counters are written as **saturated mirrors** (`satI32`, never negative); the four true int64 values are appended in the snapshot at 38400..38432 inside the same seqlock write |
| `jni_bridge.cpp` | `GateReport` ltp/ltd are clamped to a non-negative `jint` for the 57-int array (display channel); version string `Core v0.4` |
| `BufferLayout.kt` | `TOTAL = 38432`; `COUNTER64 = 38400`, `TIMESTEP64 = 38400`, `SEQUENCE_ID64 = 38408`, `LTP_COUNT64 = 38416`, `LTD_COUNT64 = 38424`, `COUNTER64_BYTES = 32`; legacy offsets documented as mirrors |
| `SynapseCore.kt` | `timestep()/sequenceId()/pdLtp()/pdLtd()` return `Long` from the int64 block under the same `consistent {}` seqlock |
| `Format.kt` / UI | `groupDigits(Long)` overload; Chat footer, Lab, Brain, Sync read the Long values (`SyncEnvelope.logicalStep`, `SyncNode`, `SyncEnginePort.logicalStep()`, `SyncApplyResult.Applied` are `Long`; schema stays v1, header text unchanged) |
| golden | `stateHash()` hashes the 64-bit counters, so `engine_state_hash` moved (`58095d2c8dcd6f02` → `199871ecac2745b2`); every other golden field is identical (ltp 89582, ltd 104781, recall 9/10, weight sums, HDC/reservoir hashes). Re-recorded in the same commit, as the golden header requires |

### ② A v3 blob on the phone is migrated, not discarded

`SYN1` **v4** = 16-int32 counter block (saturated mirrors) + **four int64**
`{timestep, seqId, ltp, ltd}` + the unchanged SNN/HDC/reservoir payload.
`deserialize()` accepts both:

- **v3** (the phone's existing `snn_state.bin`): the four counters are re-read as
  `static_cast<uint32_t>(raw_i32)` → `int64_t` — `-1638779978` → `2656187318`,
  `-538303958` → `3756663338` — and everything after the counter block is read at
  the old offsets, so memories (labels/serials), WM/LTM slots, weights and both
  reservoirs are untouched. Structural counters (`memCount`, heads, counts) are
  validated exactly as before (a negative `memCount` is still rejected).
- **v4**: the exact int64 values must be ≥ 0 (a negative wide counter is a corrupt
  blob, rejected); the blob length must equal the v4 size (v3 = v4 − 32 bytes).
- saving after a v3 load writes v4, so the recovered counts persist.

`EngineCounters.kt` (pure Kotlin) writes the same rule down: `recoverLegacyInt32`
is `raw.toLong() and 0xFFFF_FFFFL`, `saturatingIncrement` stops at `Long.MAX_VALUE`,
`readBlobCounters` decodes the v3/v4 offsets (`EngineCountersTest`).

### ③ Chat replies are natural language; the ledger is message detail

`ChatScreen.replyFor()` used to return only the four-line ledger. Now:

| Piece | What it does |
| --- | --- |
| **new** `core/ChatReply.kt` | `ChatResponder.draft()` picks one sentence from what was recalled: **MEMORY** (quotes the SNN recall label, or the LifeHD WM/LTM label when its cosine cleared `kHdcMatchPpm = 0.30`), **LEARNED** (acknowledges a `DECLARATION` this turn taught, with the stripped fact), **LEARNING_OFF**, **UNKNOWN_NO_MEMORY** (nothing learned yet), **UNKNOWN** (memories exist, none matched — "그건 잘 모르겠어요…"). No match is never filled with an invented answer. `ChatReplyPrompt` builds the small ChatML prompt grounded only on the recalled memory; `acceptModelReply` strips template tags/quotes, collapses whitespace, and refuses blanks, prompt echoes and verdict JSON |
| **new** `core/ChatTurnFlow.kt` | two halves: `prepare()` runs **inside** `CoreWorker` and inside `TeacherTurnFlow.chatTurn`, so the teacher's pinned `BeforeSnapshot` (now also `hdcLabel`/`hdcMaxPpm`) is the pre-teach recall used for the sentence; `teach(text)` + `save()` still run every SNN turn (learning continues, tied to no teacher queue). `finish()` runs **outside** the worker: a ready Qwen is asked for one short sentence (48 tokens / 1,200 ms); anything else returns the recall draft. `detail` is the old ledger as `key=value` metadata |
| **new** `core/AndroidChat.kt` | `SynapseCore.chatProbe()` adapter (serial → `memoryLabel(serial - 1)`) |
| `core/ChatStore.kt` | `ChatMessage.meta` (optional 8th v1 column; old 7-column files load with empty meta). Chat bubble shows **`message.text` only** — a collapsed `▸ 상세 정보` line under a core bubble reveals `meta` (score/serial/HDC tier/LTP/LTD/t) on tap; the footer status line and Lab are unchanged |
| `core/TeacherWiring.kt` | `TeacherTurnFlow.chatTurn(teacher, text) { before -> … }` passes the pinned `BeforeSnapshot?` to the teach lambda (null when no bridge); `rehearsal` matches. The test lambdas need no change (implicit `it`) |
| `teacher/LlamaTeacher.kt` | two locks: `stateLock` for the session and `generationGate` (`ReentrantLock`) for one generation at a time. `judge` takes `generationGate.lock()`, `tryReply` only **`tryLock()`** → while a drain judge runs, `ready` is false and `tryReply` returns "" at once (never waits for the tens-of-seconds judge). `tryReply` never starts a model load (uses the already-loaded session) |
| `teacher/LlamaRuntime.kt`, `NativeLlama.kt` | `reply(...)` (+ default in the interface so older test fakes compile) → `nativeReply` |
| `app/src/main/cpp/llama_jni.cpp` | `nativeReply`: free-form sampling (no grammar), `session->busy` compare-and-swap (`ENGINE_BUSY` → ""), `timeout_ms` checked before/after prefill and before every token (`REPLY_TIMEOUT` → ""), stops at EOG / `<\|im_end\|>` / max tokens / 512 chars. A timed-out/partial answer is discarded so Kotlin falls back cleanly |
| `ui/ChatScreen.kt` | no `replyFor()` ledger; SNN turn = `worker.withCore { TeacherTurnFlow.chatTurn { ChatTurnFlow.prepare } }` then `withContext(Dispatchers.IO) { ChatTurnFlow.finish(prepared, replyModel) }`. Echo mode returns the echo line without touching the core (as HANDOFF §7 already said) |
| `ui/App.kt` | passes `replyModel = app.teacherEngine` (`LlamaTeacher : ChatReplyModel`) |
| `res/values*/strings.xml` | removed `chat_learn`, `chat_match`, `chat_no_match`, `chat_score`, `chat_hdc_match`, `chat_hdc_none`, `chat_learning_off`; added `chat_reply_memory`, `chat_reply_learned`, `chat_reply_unknown_empty`, `chat_reply_unknown`, `chat_reply_learning_off`, `chat_details` in en / ko / ja |

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 370 tests, 0 failures** (was 337; +33).
  **new** `ChatReplyTest` (11): SNN-memory reply, LifeHD match only at ≥ 0.30,
  declaration acknowledgement, honest unknown/empty answers, STDP-off, no
  telemetry in any reply body, grounded+clipped ChatML prompt, model-answer
  sanitizing, and a source check that the three string files carry the new keys
  (no old debug keys) and `ChatScreen` uses `reply.text` / `meta = prepared.detail`.
  **new** `ChatTurnFlowTest` (11): pinned `before` is used without a second recall,
  teach+save still run, own recall when no snapshot, LifeHD-only match, unmatched
  question honest while still learning, declaration fact, learning-off no teach,
  detail-vs-body ledger, model used only when ready+sanitized, a busy model is
  never called, no model → recall sentence.
  **new** `EngineCountersTest` (7): unsigned recovery of the phone's exact
  negative counts, `Long.MAX_VALUE` saturation, v3 blob decode, v4 wide decode,
  negative-v4 rejection, short/bad-magic/unknown-version rejection, offsets.
  `BufferLayoutTest` (+1, TOTAL 38432 + int64 block offsets/round-trip),
  `StateSyncTest` (`Long` logicalStep assertions),
  `LlamaTeacherTest` (+3: reply only on an already-loaded idle model; a reply
  while a drain judge holds a latch returns "" in < 200 ms and never calls the
  runtime; empty native answer falls back without changing health).
- **C++ (`./tools/run_cpp_tests.sh`): 8 gates, `snn_gate` 101 checks** (was 74),
  exit 0; `./tools/fast_check.sh`: pass.
  `snn_gate [6]` builds a real v3 blob from a v4 one (drops the 32-byte wide
  block, writes the report's negative int32 counters, recomputes FNV checksum):
  v4 round-trip keeps all four counters + memory/WM/LTM, near-`INT64_MAX`
  increments saturate, the legacy int32 snapshot mirror is `INT32_MAX`, a
  negative v4 counter is rejected, a v3 blob migrates to the positive counts
  with labels/weights/WM/LTM intact and recalls 9+/10, re-saves as v4, and a v3
  negative `memCount` is still rejected. `reservoir_gate` checks the new buffer
  end (38352+48 = 38400, +32 = 38432).
- `./gradlew assembleDebug --offline`: pass, `versionCode 21`,
  `versionName 0.6.8-teacher`, local debug APK **15,420,463 B**
  (SHA-256 `ede681dfa436246846d1d0cfedda193ab58d75f8329a8f35349c6561d0e66ca6`).

**Owed on the phone — CI cannot drive llama.cpp or the real saved blob:**

- installing `0.6.8-teacher` over the phone's existing v3 `snn_state.bin` and
  seeing the footer `LTP`/`LTD`/`t` come back positive (the v3 fixture in the
  C++ gate emulates the report's numbers; the actual file lives only on the
  phone).
- a Chat question matched to a learned memory (natural sentence, collapsed
  `상세 정보`), an unknown question ("그건 잘 모르겠어요…"), and a declaration
  acknowledgement.
- with Qwen loaded: a Chat turn while no drain runs (short sentence or a
  fallback at ~1.2 s) and while a drain judge runs (recall sentence appears at
  once, no wait).

---

## 5m. v0.6.9 — a Chat send survives a tab switch (0.6.9-teacher)

Device report after `0.6.8-teacher`: sending `"마"` in Chat showed the user
bubble and **no core reply**. Cause from the code: `ChatScreen.send()` launched
the turn in `rememberCoroutineScope()` inside the `ChatScreen` composable, and
`App.kt`'s `when (screen)` unmounts `ChatScreen` on `Lab` — cancelling the
in-flight coroutine before `chat.append(core)`; the `try … finally` had no
`catch`, so any `Throwable` vanished the same way. Iris approved `0.6.9-teacher`
(`vc22`); Kaya's three QA criteria are the three test groups below.

| Piece | What changed |
| --- | --- |
| **new** `core/ChatSendCoordinator.kt` | pure Kotlin, owns the send outside the composition. `send()` (guarded per conversation) appends the user message to `ChatStore` **synchronously**, sets the conversation id in `sending: StateFlow<Set<String>>`, and bumps `revision: StateFlow<Long>` before returning — the user bubble shows at once. The turn runs on the coordinator's `scope` (`ChatTurnRunner`, a suspend SAM returning `ChatTurnReply`), and the core reply is appended to `ChatStore` with `revision` bumped again. `CancellationException` is rethrown (not a turn failure); **any other `Throwable`** appends a clean fallback sentence (`ChatSendStrings.turnFailed()`) with `error=<Class>: <one clipped line>` in `meta` only; `finally` always removes the id from `sending` and bumps `revision`. Message ids are strictly increasing per conversation |
| `core/AndroidChat.kt` | `chatReplyStrings(context)` (moved from `ChatScreen`), `chatSendStrings(context)` (`chat_echo`, `chat_reply_error`), and `chatTurnRunner(core, worker, teacher, replyModel, sentences)`: the v0.6.8 turn unchanged — `worker.withCore { TeacherTurnFlow.chatTurn(teacher, text) { before -> ChatTurnFlow.prepare(coreNow.chatProbe(), text, before, sentences) } }` then `withContext(Dispatchers.IO) { ChatTurnFlow.finish(prepared, replyModel) }`; body = `reply.text`, ledger = `prepared.detail` → `meta` |
| `SynapseApplication.kt` | creates `chatSends: ChatSendCoordinator` with `CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)` and the production runner (built after `teacher` / `teacherEngine`). The scope outlives tab switches and activity recreation |
| `ui/App.kt` | `val chatSends = app.chatSends`; passes `coordinator = chatSends` to `ChatScreen` (no more `worker` / `teacher` / `replyModel` there) |
| `ui/ChatScreen.kt` | no `rememberCoroutineScope`, no `scope.launch`: `revision` and `sending` are collected (`collectAsState`), `messages = remember(conversationId, revision) { chat.conversation(conversationId)?.messages ?: emptyList() }`, `send()` calls `coordinator.send(conversationId, text, modeSnn)` and clears the input on `true`. On remount after `Lab → Chat` the current `revision` reads the store straight away; `sending` stays accurate because it is the coordinator's state |
| `res/values*/strings.xml` | `chat_reply_error` (en: "Something went wrong on that turn. Please try again." / ko: "이번 턴을 처리하다 문제가 생겼어요. 다시 시도해 주세요." / ja: "このターンの処理中に問題が発生しました。もう一度お試しください。"); `badge_no_llm` → v0.6.9 |
| `app/build.gradle.kts` | `versionCode 22`, `versionName "0.6.9-teacher"` |

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 379 tests, 0 failures** (was 370; +9).
  **new** `ChatSendCoordinatorTest` (9):
  criterion 1 — `theUserBubbleIsShownBeforeTheTurnFinishes` (user bubble in
  `ChatStore`, `sending` set and `revision` bumped synchronously while the runner
  is still blocked on a `CompletableDeferred`; then the reply lands and `sending`
  clears);
  criterion 2 — `leavingAndReturningToChatDoesNotCancelTheTurn` (a separate UI
  scope collecting `revision`/`sending` is cancelled mid-flight; the turn still
  appends the reply to `ChatStore` and `sending` clears; a remount sees
  `[user, core]`), `sendingIsPerConversationAndACancelledTurnClearsIt` (a second
  send in the same conversation is refused in flight, another conversation can
  send, ids and `sending` clear per conversation), `aCancelledJobAppendsNoFallbackAndStillClearsSending`;
  criterion 3 — `anUnexpectedFailureAppendsAFriendlyFallbackAndClearsSending`
  (`IllegalStateException` with a multi-line message → bubble is exactly
  `turnFailed()`, no exception text/stacktrace/telemetry/newline, `meta` is one
  clipped `error=IllegalStateException: …` line, `sending` clears, next send
  works), `anyThrowableIsCaughtNotOnlyRuntimeException` (`AssertionError`);
  plus `echoModeRepliesWithoutCallingTheEngine`, `blankTextAndUnknownConversationDoNothing`,
  and `theWiringKeepsTheSendOutOfTheChatComposition` (source checks: no
  `rememberCoroutineScope`/`scope.launch` in `ChatScreen`, `app.chatSends` in
  `App.kt`, `ChatSendCoordinator(` + `chatTurnRunner(` in `SynapseApplication`,
  runner uses `ChatTurnFlow.prepare`/`finish`/`text = reply.text`/`meta = prepared.detail`,
  and `chat_reply_error` in all three string files).
  `ChatReplyTest` source check updated to follow the turn from `ChatScreen.kt` to
  `core/AndroidChat.kt` (runner), keeping the no-debug-keys assertion on ChatScreen.
- **C++ (`./tools/run_cpp_tests.sh`)**: unchanged (no C++ touched); CI runs the 8 gates.
- `./gradlew assembleDebug --offline`: pass, `versionCode 22`,
  `versionName 0.6.9-teacher`, local debug APK **15,150,473 B**
  (SHA-256 `e8f85be3d1da53fff31c644c533f717524a972411048c91d525a2158034c2763`).
- Implementation commit: `6736f3a215c482d36499c4d7d7c102dfc270eb34`.

**Owed on the phone — CI and the JVM cannot drive Compose or the real engine:**

- sending `"마"` in Chat and immediately switching `Chat → Lab → Chat`: the
  reply appears when Chat returns (and is in history after a restart).
- the same switch during a slow Qwen sentence: reply still lands, `sending` does
  not stay stuck.
- a real engine failure (if one occurs) showing the clean fallback line with the
  detail collapsed behind `Details`.

---

## 5n. v0.7.0 — the uncapped Learning Score (0.7.0-teacher)

`[iq6-20261219]`: JBH asked why there was no intelligence score. Iris + Gilbert
+ Kaya settled one unified spec in the meeting room, Iris approved it and JBH's
rule is absolute: **never call it "IQ"** — the name is **학습 점수 / Learning
Score**. This is `v0.7.0-teacher` (`versionCode 23`); no GitHub release is made
until Kaya's QA passes.

| Piece | What it does |
| --- | --- |
| **new** `core/LearningScore.kt` | the whole pure-Kotlin score: [LearningScoreBank] (12 fixed **anchor** items + 8 **rotating** items), [LearningScoreEvaluator] (phase 1 `probe`, phase 2 `complete`), [LearningScoreScheduler], [LearningScoreStore] + [LearningScoreJson] (`learning_score.json`), [LearningScoreBoard] and [LearningScoreFormat] |
| **new** `core/LearningScoreManager.kt` | the phone adapters: [SynapseEvalProbeCore] (the only engine touch), [LlamaBlindGrader] (blind Qwen via `LlamaTeacher.tryReply`), and [LearningScoreManager] (baseline / auto / manual, single-flight, atomic commit) |
| `SynapseApplication.kt` | builds `learningScore` after the bridge + llama teacher (`learning_score.json`, `EvalFact.from(teacher.facts())`, `SynapseEvalProbeCore(core)`, `LlamaBlindGrader(llama)`, `engineSection = worker.withCore { block() }`), and launches `maybeRunBaseline()` on the score scope |
| `bg/BgLearningService.kt` | card detail = `withScore(detail)` → `학습 점수 142 · …` or `학습 점수 측정 중 · …`; `LearningScoreBoard.observer` repaints the card on every commit (`refreshCardScore`); at the Wake-Sleep cycle end (`runCycle`, after `teacherDrain.afterCycle`) offers `learningScore.afterWakeSleepCycle(mode, charging = sample.charging, idle = !sample.screenOn, stateHash = stateHashNow)` where `stateHashNow = core.stateHash()` was taken inside `withCore` |
| `ui/LabScreen.kt` + `ui/App.kt` | new **top card `00` Learning Score**: uncapped composite, fixed anchor + delta, rotating generalization, 5 sub-scores (`% · n · HH:mm` or `측정 중`), Qwen skip/NA line, and the `지금 평가` button (`manager.evaluateNow()`) |
| `res/values*/strings.xml` | `learning_score_*`, `bg_score`, `bg_score_measuring` in en/ko/ja; `badge_no_llm` → v0.7.0; no string says “IQ” |
| `app/build.gradle.kts` | `versionCode 23`, `versionName "0.7.0-teacher"` |

### The score, as agreed

- **Composite — uncapped**: `composite = Σ (tier × 5)` over every item that
  **passed in this snapshot**. It is recomputed each evaluation from what the
  engine can do now (there is no running average), so a forgotten memory fails
  its probe and the score really drops. More learned facts / corrections add
  items — there is no 100-point ceiling (full baseline is 165: anchor 95 +
  rotating 70).
- **Fixed anchor vs rotating**: 12 **anchor** items (`a-r1..r6`, `a-i1..i3`,
  `a-t1..t3`) are always the same cues + ground-truth keys; `anchorScore` and
  `anchorDelta` come only from them, so question rotation can never swing the
  trend. 8 **rotating** items (`r-*-v0/v1`, chosen by the evaluation count) are
  the paraphrase / anti-memorization set and are reported separately
  (`rotatingScore`).
- **5 sub-scores** (enums `LearningSubScore`): 회상 (Recall), 추론·일관성
  (Reasoning & Consistency), 지시 수행 (Instruction Following), 교정 반영·적응
  (Correction & Adaptation), 망각 저항·안정성 (Retention & Stability). Each
  stores `passed`, `graded` (= n, N/A excluded), `na` and `lastEvaluatedAtMs`;
  `graded == 0` → **측정 중**. Adaptation starts measuring (n = 0) until the
  first `USER_EXPLICIT` correction — nothing is faked.
- **Three-way grader**: deterministic probes with ground-truth keys for Recall
  (`EvalMatch.groundTruthMatches`), Instruction (`SINGLE_WORD` copula-stripped
  answer token / `NO_PREFIX`), Retention (the memory still exists **and** still
  recalls) and Adaptation (correction probes). **Blind Qwen only for Reasoning &
  Consistency** — 5 items per run, cap `QWEN_MAX_ITEMS = 6` (5–8), the rotated
  set is the only Qwen part. `confidence < 0.65` (`650_000` ppm), NaN /
  unreadable confidence, UNCERTAIN, model missing/busy (`tryReply` → "") or
  `temp >= 38.0 °C` (NaN temp is conservative too) → `N/A`, excluded from the
  sub-score, never faked.
- **`USER_EXPLICIT` outranks everything**: a correction whose normalized text
  carries the item's `topic` (강아지/고양이/회의/비트코인/지하철) and contradicts
  its `expected` key **invalidates** the item (excluded from anchor, rotating
  and composite); the correction itself becomes an Adaptation probe
  (`u-adapt-N`, tier 2, set ROTATING, graded on whether the corrected fact is
  recalled).
- **`originTag = EVAL` complete read-only isolation**: every item, fact copy
  and record carries `EvalOrigin.EVAL = "EVAL"` (deliberately **not** an
  `OriginTag` enum member: the teacher GBNF/schema is untouched and a teacher
  can never claim it). `recall()` on the native engine *does* step the timestep,
  so the evaluator does not rely on a "read-only" call: `probe()` takes
  `snapshotState()` first, runs every deterministic probe, and calls
  `restoreState(blob)` in a `finally` — on abort/exception too — and `complete()`
  never touches the engine. It never calls `teach()`, never enqueues into or
  reads live from `TeacherBridge` (facts are copied with `EvalFact.from`), and
  runs no Qwen judge through the bridge.
- **Schedule & guards**: baseline = compact 20 items, run automatically on first
  run while `latest == null` (`maybeRunBaseline`). Auto = at the Wake-Sleep
  cycle end only `charging && !screenOn` (idle), `mode != PAUSE`, engine state
  hash changed since the last committed evaluation
  (`lastEvaluatedStateHash`), at most `DAILY_AUTO_MAX = 2` per local day
  (`dayKey`; a new day resets it). Manual (`지금 평가`) is never capped and does
  not spend the auto budget. **Interruption guard**: `probe()`/`complete()`
  check `aborted()` between items and before commit; an aborted run returns
  null and `commit()` is never reached, so no partial score reaches memory or
  the file. A commit writes the **whole** `LearningScoreState` once through
  temp → fsync → rename (`LearningScoreStore.save`); a failed write leaves the
  previous JSON intact and is treated as no commit.

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 405 tests, 0 failures** (was 379; +26)
  **new** `LearningScoreTest` (26):
  ① stability — `sameEngineStateKeepsAnchorScoreAndTrendEvenWhenRotatingItemsVary`
  (rotation 0 vs 1 with Qwen pass→fail: rotating score moves, anchor 95 / 95,
  delta 0), `forgettingDropsTheCompositeAndTheAnchorTrend` (165 → lower, delta
  negative), `theBankIsTwelveFixedAnchorsPlusEightRotatingIncludingFiveBlindQwenItems`
  (20-item baseline, EVAL tag, no EVAL in `OriginTag`/GBNF, Qwen 5 items);
  ② correction — `userExplicitCorrectionChangesAdaptationAndCompositeScore`
  (before: adaptation measuring n=0; after: 1/1 = 100 %, timestamp set, 7
  contradicted items invalidated, composite 165 → 130),
  `aCorrectionTheEngineDidNotLearnFailsAdaptationAndLowersTheComposite` (0 %,
  penalized), `evalTaggedFactsNeverDriveAdaptation`;
  ③ isolation — `evaluationLeavesEngineCountersAndTeacherQueueBitForBitIdentical`
  (a fake engine whose `probeRecall` mutates timestep/ltp/ltd/HDC/memoryCount:
  snapshot=1, restore=1, all six named counters + state hash + labels equal,
  `bridge.pendingCount() == 1`, `bridge.status()` and `facts()` unchanged),
  `anInterruptedProbeStillRestoresTheEngineAndReturnsNoScore`,
  `aSnapshotThatCannotBeTakenProducesNoScore`, `theEvaluatorSourceOnlyTouchesRecallThroughSnapshotRestore`;
  grading — `thermalAtOrAbove38SkipsQwenAndRecordsNaWithoutFaking` (38.0 skip,
  37.9 grades, NaN skips; composite 110 vs 165), `confidenceBelowTheGateIsNaAndAtTheGateIsGraded`
  (649 000 → N/A, 650 000 → graded), `nanConfidenceUnavailableBusyAndUncertainAllBecomeNa`,
  `blindGradeParserReadsGradeAndConfidenceAndRejectsGarbage`,
  `theQwenPromptIsBlindAndCarriesQuestionFactCandidate`;
  schedule/storage — `autoDecisionNeedsChargingIdleChangedHashAndAllowsTwoPerDay`,
  `managerRunsBaselineOnceThenAutoAtMostTwicePerDayWithHashDedupe`,
  `anInterruptedEvaluationCommitsNothingAndLeavesTheFileUntouched`,
  `stateRoundTripsThroughTheAtomicJsonFile` (64-bit hash as string, EVAL tag),
  `aCorruptFileLoadsAsAFreshStateInsteadOfCrashing`,
  `aFailedWriteLeavesThePreviousCommittedFileIntact`;
  wiring — `notificationDetailCarriesTheCompositeOrMeasuring`,
  `bgServicePrintsTheScoreInTheCardAndRepaintsOnCommit`,
  `labHasTheTopLearningScoreCardAndTheEvaluateNowButton`,
  `versionIsBumpedTo070Teacher`, `stringsExistInAllThreeLocalesAndNeverCallItIq`.
- **C++ (`./tools/run_cpp_tests.sh`)**: unchanged (no C++ touched); CI runs the 8 gates.
- `./gradlew assembleDebug --offline`: pass, `versionCode 23`,
  `versionName 0.7.0-teacher`, local debug APK **15,212,193 B**
  (SHA-256 `ace454581c20890b721ffeea67fcd2c4b2d74c536f492b161d5fbf3c7d21798b`).
- Implementation commit: `6b02f48869cd4345b100252f9ebb4890bbe98ded`.

**Owed on the phone — CI and the JVM cannot drive Compose, the real engine or Qwen:**

- first launch with no score: the 20-item baseline runs by itself, the Lab top
  card `00` moves from `측정 중` to a composite, and `learning_score.json`
  appears in `filesDir`.
- the card detail in the shade reads `학습 점수 N · …` (or `학습 점수 측정 중 · …`)
  and changes the moment `지금 평가` commits.
- after the engine forgot/evicted a fact (or the baseline runs on an empty
  engine), the composite is lower than with the fact — `anchorDelta` negative.
- a chat declaration (`USER_EXPLICIT`, e.g. `정정: 강아지 이름은 나비야`)
  followed by an evaluation: Adaptation stops reading `측정 중` and the
  contradicted 강아지 probes are gone; `learning_score.json`'s
  `invalidated` is > 0.
- `bg_learn.log` / the engine snapshot hash are identical before and after an
  evaluation on the real native engine (the JVM fake proves the restore path;
  the phone proves the native serialize round trip on the live counters).
- at `temp >= 38 °C` the Reasoning row reads `측정 중` and the answer comes back
  fast without a Qwen call.

## 5o. v0.7.1 — `Synapse 학습방` connection and `학습방 프로토콜 v1` (0.7.1-teacher)

`[learnroom-20261219]`: JBH opened `Synapse 학습방` (`GRP·rmxtxmsjt34`) in Core
Teams; Iris·Kaya·Gilbert approved the connection design and Kaya fixed the
implementation gates, then Iris published the **학습방 프로토콜 v1**. This is
`v0.7.1-teacher` (`versionCode 24`); **no GitHub release** is made until Kaya's QA.

| Piece | What it does |
| --- | --- |
| `core/LearningRoom.kt` (**new**) | pure Kotlin: [LearningRoomSchema] (endpoint, room kind, 5-speaker whitelist, gate, backoff, markers), [LearningRoomFilter], [LearningRoomProtocol] (`[SYN-TEACH …]`), [LearningRoomResponse], [LearningRoomCursor] (`sha256(time\|who\|kind\|body)`), [LearningRoomStore]/[LearningRoomJson] (`learning_room.json`), [LearningRoomScheduler], [LearningRoomCheck], [LearningRoomSyncer], [LearningRoomBoard] |
| `core/LearningRoomManager.kt` (**new**) | phone half: [LearningRoomManager] (config, single-flight, manual/background), [HttpLearningRoomFetcher] (`HttpURLConnection`, no logging of the URL), [SynapseLearningRoomEngine] (one `CoreWorker.withCore` section per item) |
| `core/LearningScoreManager.kt` | **Kaya's 0.7.0 condition**: `if (!probe.restored) return null` in `runEvaluation` and `if (!record.restored) return null` in `commit` — a snapshot that could not be restored is never committed (no record, no `LearningScoreState` update, no `learning_score.json` write) |
| `SynapseApplication.kt` | builds `learningRoom` (`learning_room.json`, `LearningRoomStore`, `LearningRoomSyncer(SynapseLearningRoomEngine(worker, teacher))`, `HttpLearningRoomFetcher`, `roomScope`) |
| `bg/BgLearningService.kt` | at the Wake-Sleep cycle end (after the score offer): `learningRoom.maybeBackgroundSync(charging = sample.charging, idle = !sample.screenOn)` — its own IO job, never holding `CoreWorker` |
| `ui/LabScreen.kt` + `ui/App.kt` | new **card `05` `Synapse 학습방`**: masked write-only server-key field (`PasswordVisualTransformation`), room ID field (default `rmxtxmsjt34`), `설정 저장`, `학습방 동기화`, and rows `방 ID · 키 · 마지막 동기화 · 학습 · 건너뜀 · 상태` |
| `res/values*/strings.xml` | `learning_room_*` in en/ko/ja; `badge_no_llm` → v0.7.1 |
| `app/build.gradle.kts` | `versionCode 24`, `versionName "0.7.1-teacher"` |

### ① Kaya's 0.7.0 condition — `restored == false` commits nothing

`LearningScoreEvaluator.probe()` already reports `ProbeResult.restored =
core.restoreState(blob)`. `0.7.0` still committed a record with
`restored = false`. Now `runEvaluation` returns null right after the probe when
`!probe.restored`, and `commit()` refuses `!record.restored` as well, so
`LearningScoreState`, the in-memory `state`/board and `learning_score.json` all
stay byte-for-byte untouched. `LearningScoreTest` adds
`aFailedRestoreIsMarkedNotRestoredAndAbortsTheCommit` and
`restoredFalseAbortsCommitAndLeavesPreviousScoreStateAndFileUntouched` (manual
`runEvaluation` and the `evaluateNow()` job path, then a normal commit once the
restore works again).

### ② Read scope — strict whitelist, in this order

1. **Room + kind**: only `kind == "GRP·<roomId>·발언"` (default
   `GRP·rmxtxmsjt34·발언`). Everything else is `DROP_OTHER_KIND`: the general
   room (`발언`), DMs, `GRP·P`, `읽음`, `입력 중`, `방정보`, other room IDs.
2. **EVAL isolation BEFORE speaker priority** (`DROP_EVAL`): a body containing
   `[EVAL]`, `[EVAL-RESULT]` or `originTag=EVAL` (any spacing/case) is dropped —
   **even when the speaker is 전병헌**. A dropped message never reaches
   `teach`, `probe`/R-STDP or a memory slot (asserted: 0 teach, 0 probe, 0
   labels, 0 USER_EXPLICIT records, 0 mutations). Keyword blocking is not used
   (Kaya: it could hit real questions); the tags are explicit.
3. **App echo/report** (`DROP_ECHO`): `[SYNAPSE-ECHO]`, `[SYNAPSE-REPORT]` are
   never re-learned, whoever posted them (future app posts carry these tags; a
   sender named anything but the five also fails the next step).
4. **5-speaker whitelist**: `전병헌` → `OWNER` (`USER_EXPLICIT`); `Iris`,
   `Kaya`, `Gilbert`, `Stein` → `TEAM` (`TEAM_TEACH`). Any other sender (`Dot`,
   `Synapse`, …) → `DROP_SPEAKER`.

### ③ `학습방 프로토콜 v1`

- **Rule 1**: untagged text is never learned (`TeachParse.Untagged` → skipped).
- **Rule 2**: one item per message, `id` required. Format
  `[SYN-TEACH id=<id> by=<author>] Q: <question> A: <answer> check: exact|contains|probe`;
  single-line (`Q: … A: … check: …`) and multi-line (`Q:`/`A:`/`check:` on their
  own lines) both parse. A missing header/id/Q/A/check or an unknown `check`
  value is `Malformed` (skipped, never half-learned).
- **Dedupe by `id`**: `seenIds` / `learnedIds` (last 512) live in
  `learning_room.json`; an id seen in the same response, in a later message or
  in an earlier sync is skipped. `seed-001`..`seed-004` are each learned once.
- The authority comes from the message's **`who`**, never from `by=`.

### ④ `USER_EXPLICIT` vs `TEAM_TEACH` — the 0.65 gate

- **`전병헌` → `USER_EXPLICIT`**: applied immediately (`teach` + checkpoint,
  no confidence gate). The fact text is `"<question> <answer>"` and is stored
  in the teacher store with `recordUserFact(topic = question, text = factText)`
  → `OriginTag.USER_EXPLICIT`. `LearningScore` reads it through
  `EvalFact.from(teacher.facts())`: contradicted topic items are invalidated
  and the correction becomes an Adaptation probe
  (`ownerCorrectionFromTheRoomDrivesLearningScoreAdaptationAndInvalidation`).
  `markEngineMutation()` advances the teacher generation so an older rollback
  checkpoint refuses to restore over it.
- **`Iris`/`Kaya`/`Gilbert`/`Stein` → `TEAM_TEACH`**: inside **one** locked
  engine section: `snapshot()` → trial `teach(factText)` → `probe(question)` →
  measured confidence = `RoomRecall.confidencePpm` (the SNN recall score of the
  match, or the LifeHD cosine when only LifeHD matched, 0 otherwise) → the item's
  `check` must pass (`contains`: the recalled label carries the answer; `exact`:
  the label is the answer or `"<question> <answer>"` ends with it; `probe`: any
  confident recall). **Kept only when confidence ≥ 650,000 ppm** (the teacher's
  own `CONFIDENCE_GATE_PPM`); then `save()` + `markEngineMutation()`. Below the
  gate (649,000 refused, 650,000 kept) — or a failed check, missing snapshot or
  learning OFF — `restore(blob)` puts the engine back and **no checkpoint is
  written**, so an ungated item cannot survive a restart. TEAM_TEACH never enters
  the teacher fact store (only the engine memory + the room ledger).

### ⑤ Atomic cursor and state

- `learning_room.json` (temp → fsync → rename): `lastSeenTime`, `recentHashes`
  (bounded 128, `sha256("time|who|kind|body")` — kind included, so same-second
  repeats still hash apart), `seenIds`, `learnedIds`, `lastAttemptAtMs`,
  `lastSuccessAtMs`, `lastLearned`, `lastSkipped`, `lastError`,
  `consecutiveFailures`, `totalLearned`. A corrupt file loads as a fresh state.
- Fresh = `time > lastSeenTime`, plus `time == lastSeenTime` whose hash is not in
  `recentHashes` (a same-second boundary message arriving after the last sync).
  Advancing to a new second replaces the hash set; staying in the same second
  merges it.
- The cursor advances **only when the state write landed**. If the save fails,
  the result is `ok = false`, the previous file stays intact and the next sync
  receives the same messages again. A fetch/HTTP/parse failure records
  `lastAttemptAtMs` / `lastError` / `consecutiveFailures` through
  `recordFailure` without touching the cursor.

### ⑥ Schedule and the Lab card

- Manual `학습방 동기화` ignores the schedule (single-flight).
- Background (`BgLearningService`, Wake-Sleep cycle end): needs a stored key,
  **idle (`!screenOn`) or charging**, at least **15 minutes** since the last
  attempt, and after failures an exponential backoff of 15 m → 30 m → 1 h →
  2 h → 4 h (cap). Success resets `consecutiveFailures` to 0.
- Lab card `05` shows the masked key field (write-only — never prefilled, cleared
  after Save; only `hasKey` is shown as `저장됨 · ••••••••`), room ID, and the
  last sync time / learned / skipped / status (`ok` or the sanitized error).

### ⑦ The server key

- **Never hardcoded** — the endpoint constant is the plain web app URL; the key
  is appended as `?key=` only at call time. A test walks `src/main/java`,
  `src/main/res`, `src/test/java` for any `ct-…` literal and asserts the endpoint
  has no key.
- **Stored only** in the app-private prefs (`PrefsKV`, MODE_PRIVATE: keys
  `learning_room_server_key` / `learning_room_id`), entered through the Lab
  field. Never in `learning_room.json`, never in the board/UI state, never in
  `lastError` (fetch exceptions are reduced to `io: <SimpleName>` / `http <code>`)
  and never logged (no `Log.`/`println` in the room sources).

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 427 tests, 0 failures** (was 405; +22)
  **new** `LearningRoomTest` (20): `onlyTheStudyRoomSpeechKindIsRead`,
  `nonWhitelistedSpeakerAndAppEchoAreDropped`,
  `evalIsolationRunsBeforeSpeakerPriorityAndBeforeTeach`,
  `untaggedMessagesAreNeverLearned`,
  `protocolV1ParsesSingleLineAndMultilineItems`,
  `sameIdIsLearnedOnlyOnceAcrossMessagesAndSyncs`,
  `ownerItemAppliesImmediatelyAsUserExplicit`,
  `ownerCorrectionFromTheRoomDrivesLearningScoreAdaptationAndInvalidation`,
  `teamItemNeedsThe065ConfidenceGate`, `checkSemanticsVerifyTheRecalledAnswer`,
  `cursorKeepsSameSecondBoundaryHashesAndAdvancesInOrder`,
  `failedSaveLeavesCursorInPlaceSoTheNextSyncRetries`,
  `failedFetchOrBadResponseRecordsTheFailureWithoutMovingTheCursor`,
  `backgroundScheduleNeedsIdleOrChargingFifteenMinutesAndBacksOff`,
  `responseJsonParsesOkAndMessagesAndRejectsBadSchemas`,
  `stateRoundTripsThroughTheAtomicJsonFile`,
  `managerSyncsWithStoredConfigAndNeverExposesTheKey`,
  `managerBackgroundSyncObeysTheSchedule`,
  `noHardcodedServerKeyAnywhereInSource`, `labAndBackgroundServiceWiring`;
  `LearningScoreTest` (28, +2): the two `restored == false` tests above;
  `versionIsBumpedTo071Teacher` now asserts versionCode 24 / `0.7.1-teacher`.
- **C++ (`./tools/run_cpp_tests.sh`)**: unchanged (no C++ touched); CI runs the 8 gates.
- `./gradlew assembleDebug --offline`: pass, `versionCode 24`,
  `versionName 0.7.1-teacher`, local debug APK **15,550,077 B**
  (SHA-256 `05935d13287f7a19b3ae9f714e93538abe45bb560411b0e20404bd4d6366ea4b`).
- Implementation commit: `cdc1afa4e7c3efee3dc786f48ea6779a73704e18`.

**Owed on the phone — CI and the JVM cannot drive Compose, the real engine or the network:**

- entering the server key in Lab `05` (masked) and pressing `학습방 동기화`: the
  Apps Script GET (~2,400 messages) parses, `seed-001`..`seed-004` are learned
  once each, and a second tap learns 0 (id dedupe + cursor).
- the real engine's recall score clears (or does not clear) 650,000 ppm for a
  TEAM_TEACH trial — the JVM proves the gate arithmetic with a scripted recall;
  the phone proves what a freshly taught fact actually scores.
- a `전병헌` `[SYN-TEACH …]` correction in the room → the next Learning Score
  evaluation shows Adaptation graded and the contradicted items invalidated.
- background sync inside a real Wake-Sleep cycle (idle/charging, 15-minute gap,
  backoff visible in `learning_room.json` / the Lab `상태` row).

---

## 5p. v0.7.2 — `Synapse 학습방` `bad response` diagnosis and fix (0.7.2-teacher)

Owner report (Lab `05` screenshot): after saving the server key and tapping
`학습방 동기화`, the status row showed only `bad response`. The endpoint itself
is healthy — a GET with the current key returns `200 application/json`
(`{"ok":true,"messages":[…2500…]}`, 333,948 chars / 460,297 UTF-8 bytes)
through one `302` redirect to
`https://script.googleusercontent.com/macros/echo…`, and a wrong key returns
`200 {"ok":false,"error":"bad key"}`. The old client collapsed all failure
shapes (HTML, non-JSON, `ok:false`, missing `messages`) into the single string
`bad response`, and stored the pasted key with `trim()` only.

### ① Pasted server key is cleaned (a 0.7.1 key is fixed on read)

`LearningRoomManager.kt` → `sanitizeServerKey(raw)` removes the BOM and every
whitespace character (including `\r` / `\n`, spaces and tabs), then unwraps
matching surrounding `"…"` / `'…'` pairs repeatedly. `saveServerKey` stores the
cleaned value and the `serverKey` getter applies the same function, so a key
already saved by 0.7.1 with stray quotes or newlines works without re-entering
it. The key is still never logged, never in `learning_room.json`, never in an
error string, and never hardcoded (the existing source scan test still passes).

### ② Redirects are followed explicitly (HTTPS only, ≤ 5 hops)

`HttpLearningRoomFetcher` sets `instanceFollowRedirects = false` and
`LearningRoomRedirect` applies the rules itself: 301/302/303/307/308 are
redirects; `Location` is resolved against the current URL (the absolute
`script.googleusercontent.com` target and relative paths both work); every
target must be **https**; at most **5** hops. A missing `Location`, a non-https
target or the hop limit becomes `http <code> (missing location | insecure
redirect | redirect limit)` — fixed detail strings, never a URL or key.
`LearningRoomHttpException(status, detail)` keeps the old `http <code>` message
when there is no detail (e.g. a plain 403).

### ③ Failure reasons instead of `bad response`

`LearningRoomResponse.parseDetailed(raw)` returns `LearningRoomParse.Ok(messages)`
or `LearningRoomParse.Failed(reason)`; `parse(raw)` stays as
`(parseDetailed(raw) as? Ok)?.messages` for compatibility:

| response | reason |
| --- | --- |
| starts with `<` (after BOM/whitespace) | `unexpected html (<n> B)` |
| JSON parse fails or root is not an object | `invalid json (<n> B)` |
| `ok != true` | `server: <sanitized error>` e.g. `server: bad key` |
| `messages` missing / not a list | `missing messages (<n> B)` |

`<n>` is the UTF-8 byte length. The server's `error` text is untrusted: URLs
(`https://…`, `www.…`) are cut, characters outside `[A-Za-z0-9 _-]` become
spaces, `ct-…` key-shaped tokens and ≥ 20-character tokens become `redacted`,
whitespace is collapsed and the result is capped at 48 characters (the reason
becomes `server: error` when nothing remains). `LearningRoomManager.syncOnce()` records the
reason as `lastError` and leaves the cursor untouched.

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 431 tests, 0 failures** (was 427; +4)
  — `LearningRoomTest` (24, +4):
  `responseDiagnosticsNameTheActualFailureWithoutTheKeyOrUrl`,
  `saveServerKeyStripsQuotesWhitespaceAndNewlines`,
  `managerReportsDetailedReasonsForBadResponses`,
  `redirectRulesAreExplicitUpToFiveHopsOverHttpsOnly`;
  `managerSyncsWithStoredConfigAndNeverExposesTheKey` now expects
  `invalid json (7 B)` for a non-JSON body (was `bad response`);
  `LearningScoreTest` (28): `versionIsBumpedTo072Teacher` asserts
  versionCode 25 / `0.7.2-teacher`.
- **C++ (`./tools/run_cpp_tests.sh`)**: unchanged (no C++ touched); CI runs the 8 gates.
- `./gradlew assembleDebug --offline`: pass, `versionCode 25`,
  `versionName 0.7.2-teacher`, local debug APK **15,270,633 B**
  (SHA-256 `e59c0916bfd1dd88d85cae17e67f3ba1377e07f0d2a93a2b46871f2547b7c43a`).
- Implementation commit: `eb21a4f3866d46752494d78245b4762acd0112c1`.

**Owed on the phone — CI and the JVM cannot drive the real network or Compose:**

- with the stored server key, tap `학습방 동기화`: the Apps Script `302` →
  `script.googleusercontent.com` GET returns the JSON and the Lab `상태` row
  shows `ok` (or a named reason: `server: bad key`, `unexpected html (… B)`,
  `invalid json (… B)`, `missing messages (… B)`), never `bad response`.
- a key pasted with surrounding quotes/newlines in Lab `05` saves clean and the
  sync succeeds; a key already saved by 0.7.1 with quotes works on read.

---

## 5q. v0.7.3 — pasted-key wrappers and a length-only key row (0.7.3-teacher)

Follow-up on the 0.7.2 `Synapse 학습방` key input: a server key copied from a
chat bubble, code span or URL can arrive inside backticks or with a `key=` /
`?key=` / `&key=` prefix, and with 0.7.2 only quotes and whitespace were
stripped — a backticked or prefixed key was saved verbatim and the sync failed.
The Lab `키` row also only said `저장됨`, so a key that was pasted truncated or
with a stray wrapper could not be told apart from a clean one.

### ① `sanitizeServerKey` — backticks, `key=` prefixes and mixed quote nesting

`LearningRoomManager.kt` → `sanitizeServerKey(raw)` now loops until the value
stops changing:
- BOM (`\uFEFF`) and **every** whitespace character (`\r`, `\n`, tabs, spaces)
  are removed;
- matching surrounding pairs of `"…"`, `'…'` or `` `…` `` (backticks) are
  unwrapped repeatedly, including mixed nesting (e.g. `` `"'…'"` ``);
- a leading `key=`, `?key=` or `&key=` is stripped **case-insensitively**
  (`KEY=`, `?KeY=` …), then the quote/backtick unwrap runs again.

The same function still applies on `saveServerKey` **and** in the `serverKey`
getter, so a key stored by an older build with wrappers is cleaned on read
without re-entering it. The key is still never logged, never in
`learning_room.json`, never in an error string, never hardcoded.

### ② The key row shows the saved length only

- `LearningRoom.kt`: `LearningRoomUiState` gains `val keyLength: Int = 0` — the
  cleaned length, never the key or any substring of it.
- `LearningRoomManager.kt` → `uiOf` sets `keyLength = serverKey.length` (the
  sanitized getter), so the count always matches the key that is actually sent.
- `LabScreen.kt` `LearningRoomCard`: the `learning_room_key_state` row shows
  `stringResource(R.string.learning_room_key_saved_len, ui.keyLength)` when
  `ui.hasKey`, next to the masked dots: ko `저장됨 (N자) · ••••••••`, en
  `saved (N) · ••••••••`, ja `保存済み (N) · ••••••••` (`values*/strings.xml`,
  new string `learning_room_key_saved_len`; the old `learning_room_key_saved`
  stays for compatibility). When no key is stored the row still says
  `없음` / `not set` / `未設定`.

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 432 tests, 0 failures** (was 431; +1)
  — `LearningRoomTest` (25, +1):
  `pastedBacktickKeyPrefixAndQuotesCleanAndExposeOnlyLength` — pure sanitizer
  (backticks, mixed quotes, `key=` / `?key=` / `&key=` / `KEY=`, BOM, spaces,
  tabs, CRLF mid-key), manager save/read cleanup, a sync through the clean URL,
  and `LearningRoomBoard` / `LearningRoomUiState.keyLength` exposing only the
  length (no key, no head, no tail; state file clean); the Lab wiring test
  asserts `learning_room_key_saved_len, ui.keyLength` and the three locale
  strings; `LearningScoreTest` (28): `versionIsBumpedTo073Teacher` asserts
  versionCode 26 / `0.7.3-teacher`.
- **C++ (`./tools/run_cpp_tests.sh`)**: unchanged (no C++ touched); CI runs the 8 gates.
- `./gradlew assembleDebug --offline`: pass, `versionCode 26`,
  `versionName 0.7.3-teacher`, local debug APK **15,271,213 B**
  (SHA-256 `e7b49d43268dc77f6556c758e1f94e00c462b7cac1f853ecef58281455125e5e`).
- Implementation commit: `8adb4d8a157c9d20c1b9120ae6befc1248def38c`.

**Owed on the phone — CI and the JVM cannot drive the real network or Compose:**

- Lab `05` `키` row with a stored key shows `저장됨 (N자) · ••••••••` where N is
  the cleaned key length, and no part of the key is shown anywhere in the card.
- a key pasted inside backticks or with a `key=` / `?key=` prefix (and quotes/
  whitespace/newlines) saves clean and the sync succeeds; a key already saved
  with such wrappers works on read without re-entering it.

---

## 5r. v0.7.4 — unconditional auto sync, closed-loop `[SYNAPSE-REPORT]` and `exact` answer extraction (0.7.4-teacher)

The first study-room day (2026-12-19) exposed three gaps: of the 12 `day1` items
only 4 stuck (plus 3 seed = total 7, because `check: exact` rejected every exact
item), background sync never ran while the screen was on and had no wake-up once
the app was closed, and the app never told the room what it kept or `total`, so
the team could not refill without asking the owner. 0.7.4 closes all three.

### ① `check: exact` — compare the answer after the LAST `A:`

`LearningRoom.kt` → `LearningRoomCheck`:
- new `answerAfterLastA(label)` — text after the last case-insensitive `A:`,
  trimmed; `null` when the label has no `A:` at all.
- `passed(EXACT, …)`: when the recalled label is the `Q: … A: <answer>` form, the
  extracted text is compared to `answer.trim()` case-insensitively; a label
  without `A:` keeps the pre-0.7.4 rule (`label == answer` or ends with
  `" <answer>"` after flattening). `CONTAINS` / `PROBE` unchanged; an unmatched
  recall never passes. So `day1-004` (`A: 16`) and `gen-009` (`A: 24`) now pass,
  where 0.7.3 compared the whole `Q: … A: …` label with the answer.

### ② `learning_room.json` v1 → v2: one retry of the rejected items

`LearningRoomJson.VERSION = 2`. Loading a v1 (or unversioned) file runs
`migrateFromV1` once: `seenIds` is reset to `learnedIds` **and** the time cursor
(`lastSeenTime`, `recentHashes`) is rewound so the next sync reads the room back
once (without the rewind the cursor would never offer the old messages again).
Already-learned ids stay in `seenIds`/`learnedIds` and are never taught or
recorded again; ids that 0.7.3 rejected (`day1-001/002/004`, `gen-…` exact and
gate failures) are re-evaluated exactly once — that pass puts them back into
`seenIds`, so a later repost is a plain duplicate. The next save writes v2; a v2
file is never migrated again. (The first sync after the update re-reads the
whole room, so `lastSkipped` on the Lab card is large for that one pass — the
room's untagged chatter — then normal.)

### ③ Unconditional auto sync — 5-minute minimum + 15-minute OS job

- `LearningRoomSchema.MIN_SYNC_INTERVAL_MS = 5 * 60_000L`; failure backoff
  unchanged (15 m → 30 m → 1 h → 2 h → 4 h cap).
- `LearningRoomScheduler.decision` no longer checks `charging || idle`: with a
  stored key the sync runs screen-on/off, charging or not (the `charging`/`idle`
  parameters remain for the callers, the decision ignores them).
- New `bg/LearningRoomSyncJob.kt` — Android SDK `JobScheduler` + `JobService`
  (`androidx.work` is not a dependency of this project and is not in the offline
  cache): `LearningRoomSyncJobService`, job id `4105`,
  `setPeriodic(15 * 60_000L)`, `NETWORK_TYPE_ANY`, `setPersisted(true)`
  (manifest `RECEIVE_BOOT_COMPLETED`; service exported with
  `android.permission.BIND_JOB_SERVICE`). `schedule()` is idempotent (an
  already pending job with the same period/network/persisted flag is left
  alone), `cancel()` removes it. `onStartJob` calls
  `maybeBackgroundSync(charging = false, idle = false)` and reports
  `jobFinished` when that job completes.
- Registration: `SynapseApplication.onCreate()` (when `hasKey`) and
  `LearningRoomManager.saveServerKey()` via `onKeyStateChanged(hasKey)`
  (`clearServerKey()` cancels). App start also calls
  `maybeBackgroundSync(charging = false, idle = false)` once.
  `BgLearningService`'s cycle-end call is unchanged (the gate lives in the
  scheduler).

### ④ `[SYNAPSE-REPORT]` — the closed loop back to the room

- `LearningRoomSyncResult` gains `learnedIds` / `skippedIds`: ids kept in this
  pass and ids evaluated-and-rejected in this pass (already-seen duplicates and
  untagged/filtered posts carry no id and are not listed).
- `LearningRoomManager.syncOnce()`: after a successful sync with
  `learnedIds.isNotEmpty() || skippedIds.isNotEmpty()`, POSTs to the same Apps
  Script endpoint (`LearningRoomSchema.ENDPOINT`, no `?key=` query):
  `{"key": serverKey, "who": "Synapse", "kind": "GRP·<roomId>·발언", "body": "[SYNAPSE-REPORT] device=<DeviceIds.shortId> v=0.7.4-teacher total=<total> learned=[id1,id2] skipped=[id3]"}`
  (`LearningRoomReport.body/payload`; `v=` from `BuildConfig.VERSION_NAME`,
  `total=` is `totalLearned`). `HttpLearningRoomPoster` sends it as a
  `text/plain` JSON body; Apps Script's 302 after storing counts as accepted
  (2xx/3xx).
- Best-effort: any POST failure is swallowed — the sync stays successful, no
  `lastError`, no backoff count; no log line, and the key is never in state, UI
  or error text. `device=` is the 6-hex part of `DeviceIds.deviceId()`
  (`DeviceIds.shortId("SYN-A1B2C3") == "A1B2C3"`).
- Re-learning pollution 0%: the room filter drops `[SYNAPSE-REPORT]` before
  speaker priority (`DROP_ECHO`) and `who=Synapse` is not in the 5-speaker
  whitelist; a report coming back in the next GET adds no ids, so it never
  triggers another report.

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 439 tests, 0 failures** (was 432; +7)
  — `LearningRoomTest` (32, +7):
  `exactCheckExtractsTheAnswerAfterTheLastA` (extraction, trim, case, last `A:`,
  legacy fallback, unmatched recall, syncer end-to-end keep),
  `v1StateMigratesOnceAndRetriesRejectedItemsWithoutRelearning` (v1 → seenIds
  reset + cursor rewind, exact day1/gen retried once, learned seed not
  re-taught, v2 file not re-migrated, failed id not retried on repost),
  `syncerReportsOnlyNewlyLearnedAndRejectedIds`,
  `synapseReportFormatPayloadAndFilterDropArePinned` (exact body, payload JSON,
  `BuildConfig.VERSION_NAME`, DROP_ECHO for Synapse/Iris/Stein/owner, not a
  teach item), `managerPostsSynapseReportAfterNewItemsAndPostFailureNeverFailsSync`
  (learned/skipped reports, POST failure harmless, no report on a quiet sync,
  report message in the room → no loop),
  `saveServerKeyRegistersAndClearServerKeyCancelsTheJobCallback`,
  `deviceShortIdIsTheHexPartOfTheDeviceId`; updated
  `backgroundScheduleIgnoresIdleChargingRunsEveryFiveMinutesAndBacksOff`,
  `managerBackgroundSyncObeysTheSchedule`, the v2 JSON round-trip and the
  wiring test (JobService, manifest, `HttpLearningRoomPoster`, app start call).
  `LearningScoreTest` (28): `versionIsBumpedTo074Teacher` asserts versionCode 27
  / `0.7.4-teacher`.
- **C++ (`./tools/run_cpp_tests.sh`)**: unchanged (no C++ touched); CI runs the 8 gates.
- `./gradlew assembleDebug --offline`: pass, `versionCode 27`,
  `versionName 0.7.4-teacher`, local debug APK **15,271,321 B**
  (SHA-256 `5ecd840f2c4b3531545786e6bb0785d85aa43647fb53c9b8c0b7cb5331b32e83`).
  Merged manifest (aapt2): `RECEIVE_BOOT_COMPLETED`,
  `com.corejbh.synapse.bg.LearningRoomSyncJobService` with
  `android.permission.BIND_JOB_SERVICE`, exported=true.
- Implementation commit: `d8ce6d524778163f1c362316d296f06e91a0acae`.

**Owed on the phone — CI and the JVM cannot drive the real network, JobScheduler or Compose:**

- After updating over 0.7.3 with a stored key: the first sync re-reads the room
  once, `day1-001/002/004` and the `gen-…` exact items land and `total` rises;
  no already-learned id is taught twice.
- A sync with new items posts one `[SYNAPSE-REPORT] device=… v=0.7.4-teacher
  total=… learned=[…] skipped=[…]` message (who `Synapse`, kind
  `GRP·rmxtxmsjt34·발언`) to the room; that message does not come back as a new
  learned item on the next sync.
- While the screen is on and not charging, syncs run at most once every 5
  minutes; with the app closed (or BgLearningService off) the OS job wakes the
  sync about every 15 minutes; the job survives a reboot.

---

## 5s. v0.7.5 — report as `Stein`, `{"ok":false}` POST detection, persisted `pendingReport` retry, Lab `보고` row (0.7.5-teacher)

0.7.4's `[SYNAPSE-REPORT]` went out as `who="Synapse"`, and the Apps Script room
rejects a speaker it does not know with **HTTP 200 `{"ok":false,"error":"bad who"}`**.
The 0.7.4 poster counted any 2xx/3xx as accepted and swallowed failures, so the
report never landed and was never retried: the phone that had already learned 16
items showed no report in the room. 0.7.5 sends the report as `Stein`, detects the
`ok:false` body as a failure, and keeps the report body on disk until the POST is
confirmed.

### ① `who = "Stein"` report, still `DROP_ECHO` before the speaker whitelist

- `LearningRoomSchema.REPORT_WHO = "Stein"`; `LearningRoomReport.WHO` is that
  constant, so `LearningRoomReport.payload(...)` sends `"who":"Stein"`.
- `LearningRoomFilter.classify` order is unchanged: kind whitelist → EVAL → app
  echo/report marker (`DROP_ECHO`) → 5-speaker whitelist. `Stein` IS in `TEAM`, so
  this order is what keeps the report out of learning: a `[SYNAPSE-REPORT]` body
  from `Stein` (or from Iris / 전병헌 / Synapse) is `DROP_ECHO`, never `TEAM`. The
  same `Stein` without the marker is `TEAM`, and a `[SYN-TEACH]` item from `Stein`
  is taught as `TEAM_TEACH` as before; `who=Synapse` is still `DROP_SPEAKER`.

### ② `HttpLearningRoomPoster` — `{"ok":false}` body is a failure

- `LearningRoomReport.parsePostResponse(raw)` → `LearningRoomPostParse.Accepted`
  or `.Rejected(error)`:
  - empty / whitespace-only body (302 with no body) or HTML (redirect hand-off
    page) → `Accepted`;
  - not JSON → `Accepted` (normal 2xx/3xx stays a success);
  - JSON with `"ok": false` → `Rejected(sanitizeServerError(error))` — the same
    scrub as the GET diagnostics (URLs cut, `ct-…`/≥20-char tokens redacted,
    `[A-Za-z0-9 _-]` only, max 48 chars); missing/blank error → `"error"`;
  - any other JSON (`ok:true`, no `ok`) → `Accepted`.
- `HttpLearningRoomPoster.post()` runs `parsePostResponse` on the 2xx/3xx body
  and throws `LearningRoomHttpException(status, parsed.error)` for `Rejected`
  (Apps Script's JSON error comes with status 200 → `http 200 (bad who)`).
  Neither the key, the URL nor the request body is ever in the detail.

### ③ `pendingReport` — persist before POST, retry on every sync, clear once

- `LearningRoomState` + `LearningRoomJson` (v2, no version bump — a 0.7.4 v2 file
  loads the new fields as defaults) gain `pendingReport: String = ""`,
  `lastReportAtMs: Long = 0L`, `lastReportError: String = ""`, stored atomically
  in `learning_room.json` (never the key).
- `LearningRoomManager.syncOnce()`, after a successful sync:
  1. `pendingReportFor(result)` builds the body when (a) this pass had new
     learned/skipped ids — `learned=[…]` is this pass's ids, or, on a phone that
     has never had a report accepted (`lastReportAtMs == 0`), all ids in
     `learnedIds`, `skipped=[…]` this pass's rejected ids, `total=` cumulative —
     or (b) no new ids but `totalLearned > 0 && lastReportAtMs == 0L &&
     pendingReport.isEmpty()`: one initial catch-up report with the current
     `total` and `learnedIds` (`skipped=[]`), so a 0.7.4 phone that had learned
     16 items without a landed report sends them on its first 0.7.5 sync.
  2. The pending body is saved to `learning_room.json` **before** the POST.
  3. `postPendingReport(key)` POSTs `LearningRoomReport.payload(key, roomId, body)`
     to `LearningRoomSchema.ENDPOINT`.
     - accepted → `pendingReport = ""`, `lastReportAtMs = now`,
       `lastReportError = ""` saved (a quiet sync then posts nothing → no
       duplicate).
     - failed → `pendingReport` kept, only `lastReportError = describeError(t)`
       recorded (`http 200 (bad who)`, `io: IOException`, …); `lastError`,
       `consecutiveFailures` and the sync backoff are NOT touched.
  4. Every later `syncOnce()` re-posts while `pendingReport` is non-empty — even
     when `fresh` is empty.

### ④ Lab `보고` row

- `LearningRoomUiState` gains `hasPendingReport: Boolean = false`,
  `lastReportAtMs: Long = 0L`, `lastReportError: String = ""` (filled from the
  state by `uiOf`).
- `LabScreen.kt` `LearningRoomCard` adds `learning_room_report_label`
  (`보고` / `report` / `報告`) after the `상태` row: pending → `대기 중`
  (`pending` / `待機中`) and ` · <lastReportError>` when there is one; otherwise an
  error if present; otherwise `전송됨 (<HH:mm>)` (`learning_room_report_sent`,
  `sent (%1$s)` / `送信済み (%1$s)`); otherwise `없음`/`never`/`なし`.

### Tests

- **JVM (`./gradlew testDebugUnitTest`): 443 tests, 0 failures** (was 439; +4)
  — `LearningRoomTest` (36, +4):
  `postResponseOkFalseIsADetectedFailureWithSanitizedError` (`{"ok":false,"error":"bad who"}`
  → Rejected("bad who"), BOM/space trim, missing error → "error", key/URL/token
  scrubbed, empty/HTML/`ok:true`/no-`ok`/non-JSON accepted),
  `httpLearningRoomPosterTreatsAnOkFalseBodyAsFailureAndEmptyOrHtmlAsSuccess`
  (real `HttpLearningRoomPoster` against a loopback `java.net.ServerSocket`:
  200 ok:false → `LearningRoomHttpException(200, "bad who")`, echoed key/URL
  redacted, 200 ok:true accepted, 302 empty body accepted, HTML accepted),
  `pendingReportIsSavedBeforePostRetriedAfterFailureAndClearedOnce` (pending on
  disk at POST time, bad-who failure keeps pending + `lastReportError`, sync
  clean/no backoff, UI state `hasPendingReport`/`lastReportError`, next sync
  with no new messages retries the same body and accepts → cleared +
  `lastReportAtMs`, further quiet sync posts nothing),
  `initialCatchUpReportForItemsLearnedBeforeTheUpgradeAndUiStateExposure`
  (0.7.4 v2 file with 16 learned ids and no report fields → one catch-up
  `total=16 learned=[16 ids] skipped=[]`), plus updated
  `synapseReportFormatPayloadAndFilterDropArePinned` (WHO=Stein=REPORT_WHO, in
  TEAM; payload who Stein; Stein `[SYNAPSE-REPORT]` → DROP_ECHO; Stein chatter /
  `[SYN-TEACH]` → TEAM; Synapse → DROP_SPEAKER),
  `managerPostsSynapseReportAfterNewItemsAndPostFailureNeverFailsSync` (who
  Stein, pending kept on failure, retried and cleared on the next quiet sync,
  no duplicate, Stein report back in the GET → 1 skipped, no loop),
  `stateRoundTripsThroughTheAtomicJsonFile` (new fields + 0.7.4 file defaults),
  `labAndBackgroundServiceWiring` (report strings in 3 locales, Lab row wiring,
  `REPORT_WHO` / `parsePostResponse` / `pendingReportFor` / `postPendingReport`).
  `LearningScoreTest` (28): `versionIsBumpedTo075Teacher` asserts versionCode 28
  / `0.7.5-teacher`.
- **C++ (`./tools/run_cpp_tests.sh`)**: unchanged (no C++ touched); CI runs the 8 gates.
- `./gradlew assembleDebug --offline`: pass, `versionCode 28`,
  `versionName 0.7.5-teacher`, local debug APK **15,289,133 B**
  (SHA-256 `45ecff98253050991a7e8480ab2753f309f16b32e46a33acf8793fff9ab0c843`).
- Implementation commit: `0045fad7287e09cd83180be27b94539d0a45000a`.

**Owed on the phone — CI and the JVM cannot drive the real Apps Script room or Compose:**

- After updating over 0.7.4 with a stored key: the first sync POSTs one
  `[SYNAPSE-REPORT] device=… v=0.7.5-teacher total=<total> learned=[…] skipped=[…]`
  as `who=Stein`; the room shows it (no `bad who`), and the Lab `보고` row moves
  from `대기 중` to `전송됨 (HH:mm)`.
- If the POST is rejected (e.g. wrong key → `server: bad key` / `http 200 (bad key)`),
  `보고` shows `대기 중 · http 200 (bad key)` and the same report goes out on the
  next 5-minute sync once the server accepts it.
- The report message coming back in the next GET is dropped as `DROP_ECHO` and
  never learned even though `Stein` is a teacher speaker.

---

## 5t. v0.7.6 — per-item confidence and rejection reason in `[SYNAPSE-REPORT]` `skipped=[…]` (0.7.6-teacher)

0.7.5's report listed rejected ids only (`skipped=[gen-fail]`), so the room could
not tell a low-confidence miss from a failed check or a refused teach (Kaya's QA
request, Iris's approval). 0.7.6 writes each rejected item as
`<id>@<confidence 0.xx>:<reason>` in `skipped=[…]` — e.g.
`sup20261220-001@0.61:gate`, `g20261220-003@0.72:check` — while `learned=[…]`,
`seenIds` and `learnedIds` stay plain ids.

### ① Format — `LearningRoomSkip` + `LearningRoomApply` (`LearningRoom.kt`)

- `LearningRoomSkip.REASON_TEACH = "teach"`, `REASON_GATE = "gate"`,
  `REASON_CHECK = "check"`, `REASON_BOTH = "both"`.
- `LearningRoomSkip.format(itemId, confidencePpm, reason)` →
  `"$itemId@${String.format(Locale.US, "%.2f", confidencePpm / 1_000_000.0)}:$reason"`
  (two decimals, Locale.US so no comma locale slips in).
- `LearningRoomApply(applied, confidencePpm, reason)` is what `applyOwner` /
  `applyTeam` return; `sync()` formats only rejected items into `newlySkipped`
  (→ `LearningRoomSyncResult.skippedIds` → `[SYNAPSE-REPORT] skipped=[…]`).

### ② Reason per rejected item

- `serial <= 0` → `teach`, `confidencePpm = 0` (`0.00`). The same `teach` 0.00 is
  used when the TEAM snapshot is unavailable (nothing could be taught) and when
  the owner's item is refused by the engine (`serial <= 0`).
- Otherwise `confidencePpm = recall.confidencePpm`, `gatePassed =
  confidencePpm >= gatePpm` (0.65), `checkPassed = LearningRoomCheck.passed(
  item.check, item.answer, recall)`:
  - `!gatePassed && !checkPassed` → `both`
  - `!gatePassed` → `gate`
  - `!checkPassed` → `check`
  - both pass → kept (`save()`, `markEngineMutation()`), unchanged.
- A rejected TEAM item is still restored from its snapshot and never saved.

### ③ What stays plain, and what does not change

- `learnedIds` / `newlyLearned` stay plain `item.id`; the `seen += item.id` and
  `learnedIds += item.id` ledger never receives the `@0.xx:reason` suffix, so
  dedup, `seenIds`/`learnedIds` in `learning_room.json` and `learned=[…]` are
  untouched. Duplicates are still not listed in `skippedIds`.
- `LearningRoomJson.VERSION` stays **2** — no cursor rewind and no v1→v2
  migration retrigger.
- `[SYNAPSE-REPORT]` stays single-line (`@`, `.`, `:` only — no comma or space
  inside an entry) and the `DROP_ECHO`-before-speaker-whitelist order is
  unchanged; entries are joined with `,` by `LearningRoomReport.body` as before.
- `LearningRoomManager.pendingReportFor` passes `result.skippedIds` straight into
  the report body, so `pendingReport` (and the retry path) keeps the formatted
  `skipped=[…]` verbatim. `LabScreen.kt` shows only the `lastSkipped` count
  (`learning_room_skipped`), so no UI change was needed.

### Tests

- **JVM (`./gradlew testDebugUnitTest --offline`): 444 tests, 0 failures** (was
  443; +1) — `LearningRoomTest` (37, +1):
  `skippedIdsCarryConfidenceAndRejectionReasonPerItem` (`LearningRoomSkip.format`
  pins `sup20261220-001@0.61:gate` / `g20261220-003@0.72:check` / `id@0.00:teach`
  / `id@0.40:both`; a TEAM `gate` at 0.62 → `s-gate@0.62:gate`, `check` at 0.80
  → `s-check@0.80:check`, `both` at 0.40 → `s-both@0.40:both`, `serial <= 0` →
  `s-teach@0.00:teach` with no probe, owner refused → `s-owner@0.00:teach`;
  `seenIds` / `learnedIds` hold only plain ids, file stays `{"v":2`; a kept item
  keeps `learnedIds=[s-ok]` while the rejected one is `s-low@0.80:check`; a
  `pendingReport` kept after a failed POST is
  `… v=0.7.6-teacher total=0 learned=[] skipped=[sup20261220-001@0.61:gate]`
  verbatim on disk and in the POST json), plus updated
  `v1StateMigratesOnceAndRetriesRejectedItemsWithoutRelearning` (`gen-fail@0.80:check`),
  `syncerReportsOnlyNewlyLearnedAndRejectedIds` (`id-2@0.80:check`),
  `managerPostsSynapseReportAfterNewItemsAndPostFailureNeverFailsSync`
  (`skipped=[gen-fail@0.80:check]`), `synapseReportFormatPayloadAndFilterDropArePinned`
  (v=0.7.6-teacher, a formatted skip entry in the body), and the 0.7.6-teacher
  version strings in the report tests. `LearningScoreTest` (28):
  `versionIsBumpedTo076Teacher` asserts `versionCode = 29` / `0.7.6-teacher`.
- **C++ (`./tools/run_cpp_tests.sh`)**: unchanged (no C++ touched).
- `./gradlew assembleDebug --offline`: pass, `versionCode 29`,
  `versionName 0.7.6-teacher`, local debug APK **15,289,133 B**
  (SHA-256 `894598d43eef4dfa6243bec7f35d41246680750e3a193b2cbcaf2084c2cec336`).
- Implementation commit: `b10234f9eb2e183626729e16918edb6807cfd457`.
- CI run `50563888911` (https://github.com/CoreJBH/synapse/actions/runs/50563888911):
  both jobs `success` — `C++17 SNN/HDC gate tests` and `Android unit tests + debug
  APK`. CI APK artifact `synapse-debug-apk` (id 17340771042, expires
  2027-01-19): 15,292,317 B, SHA-256
  `b104016363da1b209dc294951d0a161d5f57a88425ab761be6c1c1e0a8b8d20e`.

**Owed on the phone — CI and the JVM cannot drive the real Apps Script room:**

- After updating to 0.7.6, the next `[SYNAPSE-REPORT]` with a rejected item shows
  `skipped=[<id>@<0.xx>:<reason>]` in the room (e.g. a below-gate TEAM item as
  `…@0.61:gate`, a gate-passing item with a wrong answer as `…@0.72:check`), and
  `learned=[…]` stays plain ids.
- Kaya QA and Iris approval are still pending; **no GitHub Release** was made.

---

## 5u. v0.7.7 — L1 collapse fix, fallback inversion fix, `learned`/`skipped` score·snn·hdc logging (0.7.7-teacher)

The 2026-12-21 room report had 14/18 `skipped` at `0.43~0.50` and only 4
`learned`. Diagnosis (`🔬-synapse-snnppm-원인-진단`): `snnPpm` was exactly `0`
on all 14 (`score = 0.55*hdcPpm`), because L1 had collapsed after ~13
cumulative teaches, and when `snnPpm == 0` a **higher** `hdcPpm` produced a
**lower** confidence (0.55*hdc ≥ 0.42 → SNN-path score 0.43~0.50 fails the 0.65
gate, while 0.55*hdc < 0.42 → `serial = -1` → HDC fallback `hdcMaxPpm`
0.70~0.90 passes). 0.7.7 fixes the core dynamics, removes the inversion, and
logs the two components on every report entry.

### ① Core fix — `app/src/main/cpp/snn_core.cpp`, `snn_core.h`

- **STDP trace window** (was 7/8 per step, `≈56` steps nonzero): now **3/4 per
  step with a floor at 0** (`t - (t >> 2)`, `< 32 → 0`). The long LTD window
  depressed every post spike's weights for dozens of later L0 spikes, giving
  LTD 28k–42k vs LTP 0–10k per teach; the shorter window balances causal LTP
  against anti-causal LTD.
- **`homeostaticRenormalize()`**: still zero-mean per L1 column (assembly stays
  input-selective) **plus a fixed column L1 norm** (`kColL1Target = 2560`,
  `mean|w| = 16`, deterministic integer rescale with rounding). `mean|w|` no
  longer creeps 16 → 47, no weight reaches the ±512 clamp.
- **`homeostaticExcitability(counts)`**: L1 population threshold homeostasis in
  the already-serialized `baseTheta_` — total L1 spikes of a teach above 320 →
  raise all L1 `baseTheta_` proportionally (`120 + excess*2`, cap 1200 µV per
  teach); below 120 → lower it; shift capped at ±24,000 µV. The adaptive
  threshold in `stepInternal` now relaxes toward `baseTheta_` in **both**
  directions so a raised base is tracked. Activity cannot run away to
  saturation and cannot fall silent.
- **Collapse rescue (`rehabilitateL1()`)**: inside `teach()`, if the teach
  presentation gives `< 40` L1 spikes or `< 12` non-zero `actProfile_` neurons,
  the L0→L1 matrix is re-seeded deterministically from the engine RNG (same
  `[-32, 32]` matrix `init()` builds), L1 `v_/theta_/baseTheta_/traces` reset,
  every stored memory's L1 profile refreshed from its label with the new matrix,
  and the teach is presented again. A dead L1 state (including a real
  0.7.6-collapsed save, 616,844 B, verified with a local harness) recovers on
  the next teach instead of staying permanently dead.
- **Fallback inversion (`scoreMemories`)**: `score = snnPpm > 0 ? (snnPpm*45 +
  hdcPpm*55)/100 : hdcPpm`. When the SNN term carries no evidence the score is
  the HDC cosine, never `0.55*hdcPpm`; `recall()` cannot rank a stronger HDC
  memory below a weaker one around the 0.42 threshold. `recall()` early-return
  resets `lastSnnPpm_/lastHdcPpm_`; `teach()` also leaves `lastSnnPpm_/lastHdcPpm_`
  of its internal probe.
- **Format compatibility**: snapshot buffer (38,432 B) and `SYN1` v4 blob layout
  are **unchanged** (reuses already-serialized `w_/theta_/baseTheta_`); v3 and
  v4 blobs still load; no new persistent field. New read-only accessors
  `Engine::l1ActivationProfile(j)` and `Engine::l1CumulativeSpikes()` are for
  the regression gate only.
- **Golden replay re-recorded** (intentional arithmetic change): new
  `native-tests/golden/replay_v046.txt` — engine hash `3bc1e27ecf658ad1`, snn
  weight sum `103003`, recall `10/10`, ltp `96307`, ltd `76618`, last score
  `686208` (was `199871ecac2745b2` / `46041` / `9/10` / `89582` / `104781` /
  `592004`).

### ② Logging + fallback confidence — `LearningRoom.kt`, `LearningRoomManager.kt`

- `RoomRecall` gains `snnPpm` / `hdcPpm`. `confidencePpm`: matched + `serial >
  0`: weighted `scorePpm` when `snnPpm > 0`; when `snnPpm == 0` →
  `max(scorePpm, hdcPpm, HDC match hdcMaxPpm)`; `serial <= 0` → `hdcMaxPpm`
  (HDC fallback) as before.
- `LearningRoomEntry` formats ppm as `0.xx` (Locale.US): kept
  `<id>@<conf>(<snn>/<hdc>)` (e.g. `id@0.82(0.75/0.88)`), rejected
  `<id>@<conf>:<reason>(<snn>/<hdc>)` (e.g. `id@0.48:gate(0.00/0.87)`) —
  `LearningRoomSkip.format(...)` delegates to it. `LearningRoomApply` carries
  `snnPpm` / `hdcPpm`; `applyTeam` fills them from the probe, `applyOwner` runs
  a **diagnostic-only** probe after `teach` (still never gated / never rolled
  back) so owner items also report measured components.
- `LearningRoomSyncResult`: `learnedIds` stays **plain** ids (ledger form) and
  new `learnedEntries` holds the formatted report entries; `skippedIds` holds
  the formatted entries. `LearningRoomIds.plain(entry) = substringBefore('@')`
  is used for dedup and strips any `@…` suffix if one ever lands in
  `seenIds`/`learnedIds` (JSON decode strips on load). `LearningRoomJson.VERSION`
  stays **2**, cursor unchanged, `DROP_ECHO` (marker before speaker whitelist)
  unchanged.
- `LearningRoomManager.pendingReportFor` uses `result.learnedEntries` when the
  phone has reported before; on the first accepted report (`lastReportAtMs ==
  0`) it lists every ledger id and substitutes the measured entry for ids kept
  in this pass (older ids without a measurement stay plain; the catch-up report
  for pre-0.7.7 items stays plain ids).
- `SynapseLearningRoomEngine.Session.probe` reads `core.lastSnnPpm()` /
  `core.lastHdcPpm()` and normalises the logged components to agree with the
  confidence rule: `serial > 0` & `snn == 0` → `hdcPpm = max(score, HDC match)`;
  `serial <= 0` → `snnPpm = 0`, `hdcPpm = HDC match maxPpm` (or the best-score
  memory's `hdcPpm` when unmatched).

### Tests

- **C++ (`./tools/run_cpp_tests.sh`, 8 binaries): FULL GATE PASSED**
  (`snn_gate` 540 ms; 327 `[PASS]` lines across the suite). New `snn_gate`
  section **[7]** (`native-tests/snn_qa_gate_test.cpp`):
  - 21 aging facts + 18 room items (`factText = "<question> <answer>"`, 39
    cumulative teaches): min L1 spikes/teach **122**, min `actProfile_`
    non-zero **31/96**, **18/18** items `serial>0 · snnPpm>0 · score ≥ 0.65`
    (min `snnPpm` **751,027**, min score **763,352 ppm**), `mean|w|` **16.1**,
    `max|w|` **106**, 0 weights at 512, `weightClamps` 0, saturations 0.
  - dead-L1 v4 blob (all-zero `w_`, checksum rewritten): loads, rescue teach
    `L1spikes=211 · profileNz=49 · snn=885,524 · score=874,364 · serial=2`.
  - zero-profile v4 blob: `snnPpm == 0`, `score == hdcPpm` (`439,453`; the old
    `0.55*hdc` would be `241,699`) and `lastRecallSerial > 0`.
  - golden replay re-recorded (15/15 fields match); v3 migration, weight
    equality and all 0.7.6 checks still pass.
- **JVM (`./gradlew testDebugUnitTest --offline`): 447 tests, 0 failures /
  0 errors / 0 skipped** (was 444, +3) — `LearningRoomTest` 40 (+3):
  new `learnedAndSkippedEntriesCarryScoreSnnHdcComponents` (`comp-ok@0.82(0.75/0.88)`,
  `comp-low@0.50:gate(0.00/0.50)`, plain ledger ids), `snnZeroUsesHdcInsteadOf055HdcAndNeverInverts`
  (`RoomRecall` confidence `440k < 870k`, `snn=0 + hdc 0.87` kept at `0.87(0.00/0.87)`
  with 0 restores, `snn=0 + hdc 0.40` gate-skipped at `0.40(0.00/0.40)`),
  `ledgerStripsAtSuffixAndFormattedReportEchoesAreDropped`; updated every
  report expectation to v0.7.7 entries and version `0.7.7-teacher`,
  `ownerItemAppliesImmediatelyAsUserExplicit` now asserts the diagnostic probe
  (1 call) still applies at score 0.10. `LearningScoreTest`:
  `versionIsBumpedTo077Teacher` (`versionCode = 30`, `"0.7.7-teacher"`).
- `./gradlew assembleDebug --offline`: pass, `versionCode 30`,
  `versionName 0.7.7-teacher`, local debug APK **15,289,133 B**, SHA-256
  `bc563b41fe30e3975fb0455aa3537fd323fb43ffd84913a8a946c0caf987d153`.
- Implementation commit: `1d1da87dd9199dad66ff2cf0a7fb7e10830c112b`.
  CI run `50795312996` (https://github.com/CoreJBH/synapse/actions/runs/50795312996):
  both jobs `success` — `C++17 SNN/HDC gate tests` and `Android unit tests +
  debug APK`. CI APK artifact `synapse-debug-apk` (id 17435413283, expires
  2027-01-20): 15,292,317 B, SHA-256
  `4e184ad31ae7efb59142447e8ab77fd233bf55e0af1b61f55aaad4d1f90495ff`.

**Owed on the phone — CI and the JVM cannot drive the real Apps Script room:**

- After updating to 0.7.7, the next `[SYNAPSE-REPORT]` should show
  `learned=[<id>@0.xx(snn/hdc)]` and `skipped=[<id>@0.xx:<reason>(snn/hdc)]`, and
  the 2026-12-21 items should clear the 0.65 gate with a non-zero `snnPpm`
  instead of the old `0.4x` gate skips (an already-collapsed 0.7.6 save
  recovers on its next teach).
- Kaya QA and Iris approval are still pending; **no GitHub Release** was made.

---

## 5v. v0.8.0 — an event-driven memory network, and a background loop that rests (0.8.0)

**What was wrong, measured.** The bench is ParaKQC: 1,000 Korean intents, ten
wordings each. One wording is taught, four others are asked, and wordings of facts
that were *not* taught are asked too. Half of the intents (dev) were used while
changing the code; the numbers here are the other half (test), 10 seeds.

| facts taught | 0.7.7 answers right | invents | 0.8.0 answers right | invents |
| --- | --- | --- | --- | --- |
| 8 | 77.5 % | 0.9 % | 93.3 % | 0.7 % |
| 32 | 64.5 % | 12.3 % | 93.6 % | 4.1 % |
| 64 | 48.7 % | 35.2 % | 86.2 % | 5.4 % |
| 128 | 17.5 % | 62.2 % | 75.8 % | 4.7 % |
| 250 | 11.8 % | 47.7 % | 66.0 % | 5.3 % |

*Invents* = a question about something never taught that was still answered from
memory. Causes, in order of size:

1. Eight dense memories. A ninth fact pushed out the least-used one, and what was
   left was the HDC store, which merges facts more than 0.30 alike and keeps only
   the first one's label.
2. The dense L0→L1 matrix was moved by every step. Fifty background cycles after
   eight facts took the right answers from 81 % to 27 % (dev half).
3. Chat stored questions, and a stored question is the best match for itself.
4. The background loop taught five example sentences for ever ("내 강아지 이름은
   콩이야"). An app updated from 0.7.7 may still hold them; a newer sentence about
   the same subject wins over them.

### ① `assoc_net.h/.cpp` — the network that now remembers

- **Inputs**: a sentence is 20-60 spikes: syllables, syllables without their final
  consonant, pairs of those, and word beginnings. Each distinct one is an input neuron.
- **Memories**: 1,024 slots. Teaching is one pass: the new memory grows one synapse
  per spike (65,535 in total, 1.2 MB, no heap).
- **Synaptic depression**: every synapse an input grows weakens that input's others,
  so a syllable that is in everything says little. Past 128 it stops driving.
- **Synaptic scaling**: a memory's total input weight is normalised, so long
  sentences do not win by length.
- **Event-driven**: a cue touches only the synapses of the inputs that spiked: 54
  to 1,383 of them at 8 to 250 facts, against 15,360 dense weights for 24+ steps.
- **Knowing that it does not know**: the match needed rises with the number of
  memories, `300,000` or `120,000 + 42,000·log2(N)` ppm, whichever is higher. It was
  fitted on the dev half for about 5 % invention.
- **A newer answer wins** when two memories have the same subject (`…은/는/이/가`) and
  match nearly as well. Full means the least-used, then oldest, memory goes.

It is honest to say what this is: with these rules the score is close to an
IDF-weighted cosine over character n-grams, computed sparsely. The brain-like parts are
that nothing runs until a spike arrives, that learning is local and one-shot, and
that forgetting is by use. It makes no claim about brain-level efficiency.

**Against the alternative.** At the same 5 % invention rate, HDC with one exact slot
per fact gets 59.5 % at 128 facts and 47.3 % at 250; this network gets 76.0 % and 65.4 %.
`assoc_gate [1]` keeps that comparison.

| PC cost, one call | 0.7.7 | 0.8.0 |
| --- | --- | --- |
| recall | 420-600 µs | 2.3-17 µs |
| teach | 1,300-1,750 µs | 66-121 µs (the network 4-6 µs, the HDC yardstick the rest) |

**Weak spot.** KorSTS (short captions, many nearly alike), test half: at 8 facts it
answers 91.7 % right but also answers 43.8 % of the things it was never told (0.7.7: 77.1
and 41.7). At 64 facts it is 74.2 / 7.8 against 20.3 / 82.8. A sentence that shares
most of its words with a memory looks like that memory.

Reproduce: `tools/recall_bench.sh`. The two datasets are CC BY-SA 4.0 and are not in
this repository; the script says where they come from.

### ② Engine and saved state

- `teach()` / `recall()` use only the network. The dense SNN and the reservoir still
  exist for Lab and the gates, and move only on `step()`.
- `hdc_.remember()` still runs on teach as a yardstick; `recall()` no longer
  consults HDC, so `hdcMatchTier` is 0 after it. `hdcProbe()` asks HDC on its own.
- `serial = slot + 1`, `-1` below the threshold. Recall changes nothing that is saved.
- **`SYN1` v5**: the eight dense memories are replaced by a `NET1` block at the end.
  v3 and v4 load and are migrated: LTM/WM labels first, then the eight memories, oldest
  first, so the newer fact about a subject still wins. A label that ends in `?` is
  dropped (cause 3). Checked with blobs written by the real 0.7.7 engine after 0, 5, 40
  and 300 teaches: no other label is lost. What 0.7.7 had already merged away cannot
  come back.
- **An older app cannot read v5.** The first time a v3/v4 file is read, a copy stays
  beside it as `snn_state.v4.bak`. Two-phone sync needs 0.8.0 on both phones.
- The snapshot stays 38,432 bytes; the memory signature, score and prototype sections
  are reserved and zero. New JNI: `nativeNetStats`.
- Golden replay re-recorded on purpose: recall and teach no longer step the network.

### ③ The background loop

| | 0.7.7 | 0.8.0 |
| --- | --- | --- |
| screen on, not charging | 100 ms of stepping every 1.1 s | a look every 30 s |
| charging or screen off | 400 ms of every 500 ms | a look every 5 s |
| warm (38-41 °C) | 20 ms every 820 ms | a look every 60 s |
| state file (~600 KB) | every fifth cycle, changed or not | only when the state hash moved |
| wake lock | held the whole time | held during a cycle or a teacher judgement |

By calculation the old schedule wrote 9-10 GB a day to flash. A "look" is one
thermal sample and one state hash. `GuardDecision.runMs`, `BgDuty`, `BgCycle` and the
`FACTS` / `CUES` corpus are gone; the temperature and battery limits are unchanged.

### ④ Chat

A turn no longer steps the engine 24 times, and a question is answered but not stored.
Because a statement mistaken for a question would now be lost, `…하니까` (a reason) is
no longer read as `…합니까` (a question).

### Owed on the phone

**Battery drain and temperature were not measured**: this was built without a phone.
The PC numbers show how much less is computed, not how many milliamps that is. Compare
one night of `bg_learn.log` (`battTempC=`, `level=`) with one from 0.7.7.

## 5w. v0.9.0 — it learns by itself, and the study room is gone (0.9.0)

The owner asked for on-device AI that automates the learning, no more `학습방 동기화`, and
nothing to do but leave the app running. §5o-§5u (the study room) are history: none of
that code is left.

### ① Why asking, and not repeating

Teaching a memory its own sentence again changes nothing it is asked for. Asking it in other
words, and strengthening only a miss, does. ParaKQC, test half, 6 held-out questions per
fact, after 0 to 3 quiz questions per fact:

| facts | before | 1 | 2 | 3 | invents, before → after |
| --- | --- | --- | --- | --- | --- |
| 32 | 93.5 % | 95.2 % | 96.4 % | 97.8 % | 4.0 → 4.0 % |
| 128 | 74.3 % | 82.9 % | 86.5 % | 90.1 % | 4.4 → 6.8 % |
| 250 | 64.4 % | 72.7 % | 79.1 % | 83.6 % | 4.8 → 6.4 % |

**The quiz questions here were written by people.** A model's will be worse; how much is
unmeasured. Reproduce with `recall_bench --quiz K` (`tools/recall_bench.sh`).

- `AssocNet::reinforce(slot, cue)`: the cue's inputs that already reach the memory gain
  `kNetWeightStep`, up to `kNetWeightMax`; missing ones grow at `kNetWeightNew`, except into
  an input near habituation. `Engine::forget(serial)` drops one memory.
- "Barely" (score < 1.25 × threshold) counts as a miss.

### ② The loop — `core/SelfQuiz.kt` (Android-free), `SelfQuizRunner.kt`

One step: take the due memory asked least → a question → recall → *right*: leave it 1, 3, 7,
21, 60 days; *missed*: `reinforce`, then ask its earlier questions, and those of the memory
that answered instead, again. If any of them broke, the snapshot is put back. Next question
after an hour. A newer sentence about the same subject that answers is not a miss.

- **Questions**: a shipped fact brings two or three. For the rest the model writes one
  (`questionPrompt`), `usableQuestion` refuses anything that is not a question about that
  sentence in its script, and the model must then say `예` that the sentence answers it. 12
  refusals in a row rest the model for six hours.
- **New facts**: only `assets/facts_ko.tsv`, 109 sentences in our own words (capitals,
  element symbols, planets, SI units, one ocean), sources in its header. 30 a day, only
  while there are fewer than 700 memories, and never about a subject the memory already has
  something on, so a user's sentence is not displaced. The model never supplies a fact.
  On the PC, 208 of the pack's 305 questions are answered right after teaching, 300 after
  one round.
- **When**: BURST only, asked again before every question. On the charger, runs of 30 while
  something is due; on battery 6 an hour. The model is unloaded after a run on battery or
  when nothing is due. One at a time with the teacher drain. The model is called outside
  `CoreWorker`, so Chat never waits for it; a Chat turn in that time gets the recall reply
  instead of the model's sentence.
- **Record**: `files/self_quiz.tsv`; one `event=quiz` line per run in `bg_learn.log`; Lab ①;
  the card says `정답률 82% · 다시 배움 14회` once something was asked.

### ③ Nothing to press

`MainActivity.onStart` turns background learning on once per launch while
`BgLearningSwitch.isAutomatic`. The Lab switch and the card's Pause clear that, turning it on
sets it, Exit leaves it alone. The first launch asks for the notification permission; if it is
blocked nothing starts and the Lab row says why. Learning does not start after a reboot until
the app is opened (`RECEIVE_BOOT_COMPLETED` went with the study room).

### ④ The model — Ternary Bonsai 2 2B

`prism-ml/Ternary-Bonsai-2-2B-gguf`, `Ternary-Bonsai-2-2B-Q2_0.gguf`, 546,689,504 bytes,
pinned to a commit and a SHA-256 (`BonsaiModel`), Apache 2.0. Architecture `qwen35`, so
prompts are ChatML with an empty thought (`skip_thinking`). An older Qwen 0.5B file stays
where it is and still judges, but `BonsaiModel.writes` keeps it from writing questions.

The engine is its own CMake project, `cpp/llama-jni/`, built three times (base, dot product,
i8mm), and `CpuProfile` picks one at run time, as in Coradian. The i8mm kernel for this
model's Q2_0 blocks is Coradian's; under qemu it agrees with the plain one to 2.0e-7. At most
three threads.

### ⑤ What the first start removes — `LeftBehind`

The study room's server key and room id (blanked from the prefs), `learning_room.json`, job
4105, and the five example sentences the old loop taught, unless the user said one of them.

### Owed on the phone

**The model has not been run.** Not measured: whether its Korean questions are any good, its
speed, heat and battery cost. Look at `event=quiz` lines (`right=`, `undone=`), `battTempC=`
and `level=` over one night on the charger and one off it.

Known limit: the network matches characters, so a question about something not in memory
but worded like the pack comes close to an answer ("제논 원소 기호가 뭐야?" scores 401,582
against a threshold of 404,263). Some of those will get through with a wrong element.

## 5x. v0.9.1 — what the first run of 0.9.0 on a phone showed

A Galaxy Z Flip 6 (SM-F741N) at 40.7 °C, thermal MODERATE, screen on, not charging.

| on the screen | what it was | now |
| --- | --- | --- |
| `rule-based-device (no model on the phone)`, model downloaded | `TeacherHealth` began as `MODEL_MISSING` and went back to it after `모델 해제`; only a load moved it, and a hot phone never got to one | `MODEL_IDLE` / `MODEL_LOADING`; `refreshHealth()` reads the folder at start |
| a download that vanished | it ran on the Lab composition: another tab or a fold cancelled it and deleted the `.part` | `ModelFetch` on the application scope, with a wake lock |
| `1. teach` failed, `no memory formed (1/3)` | the check wanted three serials from three presentations; since 0.8.0 the network keeps one memory of one sentence. It had learned: 10/10 after, 10/10 reloaded | `teachStepState`: all accepted, and a memory is there |
| `RESULT: PASS` under a red cross | step 1 was not part of `AutoRunReport.pass` | any failed step fails the run (`failedSteps`) |
| `LTM 1/256` | the HDC yardstick's size, which never answers | the log has `memories 1/1024` and names the yardstick as one |
| `nan → nan °C`, zeros | nothing had been judged yet | `아직 없음` |
| `사이클 2회` with the screen on | looks at the phone (a temperature and a hash), no quiz: that is BURST only | called `폰 상태 확인`; the row says what the quiz waits for |

Found on the way:

- The teacher drain ran the model in NORMAL too, every sixth look, so it could load a phone
  in a hand. With a model it now waits for BURST like the quiz (`usesModel`).
- Auto Run said `user state untouched` without looking, and saved whatever was in the engine.
  It now saves only after the user's state came back.
- A file brought in through the picker could get a name without "bonsai" and was then never
  used for questions. The picker's own name is kept, and the exact size counts too.
- A load that takes the process down leaves `files/model_loading.mark`. After two in a row it is
  not tried again until the user asks.

`ModelStatus` is the one answer every screen draws (`ModelPanel`): none, waiting for Wi-Fi,
downloading, checking, on the phone, loading, in use, could not be loaded (why), download
failed (why).

**Not known from the screenshot:** whether the file was really there. In 0.9.0 the button checks
that: a file that is there is hashed and used, not fetched. Whether Bonsai loads and runs on
that phone, and where its heat came from, is still unmeasured.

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
| `nativeTeach(text): Int` | grows one memory in the network, or adds a hit to the same sentence; **returns −1 when learning is OFF** |
| `nativeRecall(text): Int` | read-only; returns best score ppm; sets `lastRecallSerial` |
| `nativeMemoryLabel(i)` | UTF-8 label stored with the memory |
| `nativeLastSnnPpm()` / `nativeLastHdcPpm()` / `nativeLastRecallSerial()` | the two raw components and the match |
| `nativeWeight(pre, post)` | one int16 synapse |
| `nativeTopIncoming(neuron, outPre, outW)` | Neuron Tap Inspector: 8 strongest incoming synapses |
| `nativeSerialize(): ByteArray?` / `nativeDeserialize(bytes)` | weights + memories + RNG state + **HDC 2-tier store**, magic `SYN1` v2 with checksum |
| `nativeStateHash(): Long` | FNV-1a over `V_mem`, `theta`, `w`, `act`, counters, memory prototypes, **HDC state** |
| `nativeNetStats(): IntArray` | memories, cap, synapses, cap, inputs, cap, events of the last recall, threshold ppm, forgotten |
| `nativeHdcMatchLabel(): String` | label of the WM/LTM slot the last remember/query matched |
| `nativeVectorPathNeon(): Int` | 1 = this build's reservoir step runs the real `arm_neon.h` body (Brain card shows it as the kernel) |
| `nativeRunGate(): IntArray` | the whole QA suite (**57 ints**: Stage 0/1 = 36, Stage 2 = 21; see `GateResult.from`) |
| `nativeDebugOverflow(events)` | test-only; pushes past the 1024-event queue |

### Determinism rules (do not break these)

- One PRNG: `xorshift64*`, seeded from `seed`; its 64-bit state is serialized.
- **Integer arithmetic only** for state: leak is `/4`, thresholds and V are µV
  int32, weights int16, similarity ppm int32 with integer `isqrt`. No `float`
  touches `V_mem`, `dW` or a score, so a build on any CPU reproduces bit-exactly.
- `dW` is applied inside a fixed neuron order (L0 ascending, then L1 ascending),
  and `dW` clamp is ±512.
- Reproducibility proof: 3 runs, same seed → identical `stateHash`
  (`run 1 = run 2 = run 3 = 6344f8f60277e1df` for the SNN script and
  `8805230295623660054` → same for the pure HDC script at the time of writing).
  The hash now includes the 2-tier HDC state, so HDC nondeterminism would fail it.

### Learning-OFF ablation

`learningEnabled = false` ⇒ `nativeTeach` returns −1, `memoryCount` stays 0, no
`dW` moves. The Lab chip toggles it. This is the honest ablation: with STDP off
the memory is never formed, so recall must fail (measured 0/10).

---

## 4. Recall path (so nobody has to reverse-engineer it)

1. Text → spikes: punctuation dropped, ASCII lower-cased, then syllables, open
   syllables, pairs of open syllables and word beginnings (`AssocNet::spikesOf`).
2. Each spike adds its input's current strength to the memories it has a synapse on.
   Strength falls as an input grows more synapses; past 128 it is silent.
3. Score = that sum over the memory's and the cue's norms, 0..1,000,000 ppm.
4. If a newer memory with the same subject scores at least 88 % of the best, it wins.
5. Match when the score reaches `thresholdPpm()`, which rises with the number of
   memories. Below it `lastRecallSerial` is −1 and the app says it does not know.
6. `lastSnnPpm` is the network score and `lastHdcPpm` is 0. HDC is asked separately,
   by `hdcProbe()`, and never changes an answer.

The dense SNN, the reservoir and their homeostasis run only inside `step()` (Lab and
the gates). Up to 0.7.7 recall was `(SNN × 45 + HDC × 55) / 100` over eight memories;
§5v says why it is not any more.

---

## 5. How to run the gates

Standalone (what CI runs first):

```bash
./tools/run_cpp_tests.sh          # FULL GATE: snn_gate, hdc_gate, res_gate, autorun_gate, accel_gate, golden replay, teacher_gate
./tools/run_cpp_tests.sh -v       # prints every cue / unrelated score, every HDC cosine, every order pair
./tools/fast_check.sh             # FAST-CHECK: same suites at 1,000 steps / 2 runs + golden replay (~2-3 s)
```

Equivalent by hand:

```bash
g++ -std=c++17 -O2 -I app/src/main/cpp -o snn_gate \
    native-tests/snn_qa_gate_test.cpp app/src/main/cpp/snn_core.cpp \
    app/src/main/cpp/hdc_memory.cpp app/src/main/cpp/reservoir.cpp app/src/main/cpp/accel.cpp
g++ -std=c++17 -O2 -I app/src/main/cpp -o hdc_gate \
    native-tests/hdc_memory_gate_test.cpp app/src/main/cpp/hdc_memory.cpp app/src/main/cpp/accel.cpp
g++ -std=c++17 -O2 -I app/src/main/cpp -o res_gate \
    native-tests/reservoir_gate_test.cpp app/src/main/cpp/reservoir.cpp \
    app/src/main/cpp/snn_core.cpp app/src/main/cpp/hdc_memory.cpp app/src/main/cpp/accel.cpp
g++ -std=c++17 -O2 -I app/src/main/cpp -o accel_gate \
    native-tests/accel_gate_test.cpp app/src/main/cpp/snn_core.cpp \
    app/src/main/cpp/hdc_memory.cpp app/src/main/cpp/reservoir.cpp app/src/main/cpp/accel.cpp
g++ -std=c++17 -O2 -I app/src/main/cpp -o golden_replay \
    native-tests/golden_replay_test.cpp app/src/main/cpp/snn_core.cpp \
    app/src/main/cpp/hdc_memory.cpp app/src/main/cpp/reservoir.cpp app/src/main/cpp/accel.cpp
g++ -std=c++17 -O2 -I app/src/main/cpp -o teacher_gate \
    native-tests/teacher_prompt_test.cpp app/src/main/cpp/teacher_prompt.cpp
./snn_gate && ./hdc_gate && ./res_gate && ./accel_gate && ./golden_replay && ./teacher_gate
```

`golden_replay --record` rewrites the golden file — only in the commit that
changes the arithmetic on purpose, never to make a failure go away.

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
| 3 runs identical (V_mem, spikes, dW, HDC) | 3/3 | 3/3, hash `6344f8f60277e1df` |
| int32 V_mem/theta saturations | 0 | 0 |
| int16 weight bound errors | 0 | 0 |
| 10,000 steps: gap / drop | 0 / 0 | 0 / 0 (`ringWraps` 105887, display only) |
| overflow counter core vs buffer | equal, > 0 | 777 = 777 |
| recall before learning | ≤ 1/10 | 0/10 |
| recall after learning | ≥ 9/10 | 10/10 |
| recall after restart (serialize → new engine → deserialize) | ≥ 9/10 | 10/10 |
| unrelated cue false recall | ≤ 1/10 | 0/10 |
| learning-OFF ablation recall | ≤ 1/10 | 0/10 |
| HDC: 3 scripted runs identical | 3/3 | 3/3, hash `8805230295623660054` |
| HDC: int8 dot == 64-bit reference | equal | 632 = 632 (fixture pair) |
| HDC novelty: novel → 1 slot, repeat → same slot | 1 / 1 | 1 / 1 |
| HDC consolidation: 3rd hit WM → LTM | 1 promotion | 1, WM freed, tag/label kept |
| HDC WM LRU: 65 novel items | evict 1, oldest gone | 64/64, evictions 1, oldest gone |
| HDC LTM LRU: 257th promotion | evict 1, oldest gone | 256/256, evictions 1, oldest gone |
| HDC persistence round-trip | identical hash + score | identical, truncated/magic blobs rejected |
| HDC zero heap allocation | 0 | 0 across 300 remember+query |
| HDC query is read-only | no change | hits/LRU/promotions/evictions unchanged |
| HDC learning-OFF ablation | tiers frozen | WM 0 / LTM 0 after refused teach |
| HDC Engine integration | teach → WM, 3rd → LTM, recall → LTM | ok |
| HDC novelty boundary | 300,781 match / 298,828 novel | exact |
| HDC NEON vs scalar dot | bit-identical | 25/25 pairs |
| HDC fixed arena after churn | slots == counters | 64/64 WM, 256/256 LTM |
| HDC corrupted state | rejected before mutation | bad magic, truncated, bad checksum all `false` |
| **Stage A: int8 dot bodies (kernel parity)** | every body == scalar == int64 reference | 68 comparisons: 4 patterns × 17 lengths, 0 mismatches |
| **Stage A: scalar build vs vector build** | same state, same weights | identical engine/HDC/reservoir hashes, 15,360 + 16,384 weights, LTP 111,168 / LTD 111,179 |
| **Stage A: one teach() weight delta** | identical | 0 of 15,360 weights differ, Σ|Δ| = 0 |
| **Stage A: golden replay** | 15 fields match `replay_v046.txt` | matches on x86-64 and aarch64 (dotprod) |
| **Stage A: accel heap** | 0 | 0 allocations across both whole-engine runs |

`./tools/run_cpp_tests.sh -v` at handoff: **155 PASS / 0 FAIL, exit 0**
(`snn_gate` + `hdc_gate`).

### Kaya's six Stage-1 gates — where each one is proven

| # | Kaya gate | Test | Measured |
| --- | --- | --- | --- |
| 1 | Novelty boundary, frequency promotion, LRU eviction order, overflow counter without crash | `hdc_gate [2][2b][3][4][5]`, `runHdcMemoryGate` | threshold straddled: 358 flipped dims = **300,781 ppm → match**, 359 = **298,828 ppm → novel**; 3rd hit promotes; 65th novel → WM eviction, 257th promotion → LTM eviction, counter +1 each, no crash |
| 2 | Recall pre/post/restart/unrelated/ablation | `snn_gate [3]`, `runQaGate` | 0/10 · 10/10 · 10/10 · 0/10 · 0/10 |
| 3 | 3-run determinism; save/restore counts + checksum; corrupted file must not crash and must fail explicitly | `hdc_gate [6][9]`, `snn_gate [4]`, `runQaGate (5)` | hashes identical 3/3; restored WM/LTM/promotions/evictions/tag/arena hash identical; bad magic, truncated and checksum-flipped blobs all return `false` **before touching state**, source engine hash unchanged and still recalls |
| 4 | Hot path 0 heap, arena overflow 0, int8 saturation edges, NEON == scalar int32 dot | `hdc_gate [1b][1c][4][5][8]`, `runHdcMemoryGate` | 0 allocations over 300 remember+query; occupied slots == used counters after 65/257 churn; clamp edges 128→127, −128→−127, merge sweep stays inside [−127,127] and between p and cue; 25 vector pairs `hdcDotI8 == hdcDotScalarI8` (on the phone this compares the real NEON path — Lab row "NEON / scalar int32 dot") |
| 5 | Bench records thermal start/end + throttling with p95/RAM | `Bench` screen | `PowerManager.currentThermalStatus` and battery temperature captured before/after the run; `throttled` = status rose to ≥ MODERATE or battery warmed ≥ 2 °C; shown on screen and written to `filesDir/bench.log` as `thermal start=… end=… throttled=…` / `batteryTemp start=… end=…` next to p50/p95/RAM |
| 6 | Brain shows WM/LTM, novelty flag/score, promotion/eviction/drop counters 1:1 with the runtime | `snn_gate [5]` | `writeSnapshot` values compared field by field with the engine: wmUsed, wmCap, ltmUsed, ltmCap, novelty, lastMaxPpm, promotions, evictions, dim, ramBytes, tier, tag and droppedEvents all equal |

The Lab screen runs `runQaGate()` on the device and shows every row above
(boundary, dot parity, arena, corrupted-state rows included), so the same
experiment is visible on the phone.

### Kaya's five Stage-2 gates — where each one is proven

| # | Kaya gate | Test | Measured (seed 42) |
| --- | --- | --- | --- |
| 1 | Determinism + NEON/scalar bit parity | `res_gate [1]`, `runReservoirGate` | 3 runs × 10,000 steps → identical state hash `729c0f88b5da9456`; V_mem, r_i(t), slow trace and readout dot **bit-identical scalar vs vector** on 514 array comparisons (8 tokens × 64 steps × 2 arrays + 2 dots) |
| 2 | Firing rate & stability, 0 heap | `res_gate [2]`, `operator new` counter | mean **21,255 ppm (2.13 %)**, window min 20,082 / max 24,152 ppm, silent windows 0, drops 0, saturations 0, **0 heap allocations** for the whole suite |
| 3 | Order-sensitive separation | `res_gate [3]` | **10/10** pairs (`alpha/beta`, `gamma/delta`, `red/blue`, `north/south`, `summer/winter`, `river/mountain`, `dog/cat`, `light/dark`, `콩이/밥`, `빨강/파랑`); 10/10 also on seeds 1, 7, 1234, 2026 |
| 4 | Spectral radius & E/I | `res_gate [4]` | rho **900,436 ppm**, verify start **900,421 ppm** (both inside 0.88–0.92); E/I **1034/256 = 4.04**; Dale's law holds on all 16,384 synapses |
| 5 | Buffer isolation & Brain 1:1 | `res_gate [5]`, `snn_gate [4]`, `BufferLayoutTest` | Stage 2 writes only 38352..38400; all 12 int32 equal the runtime accessors; Stage 1 block 38304..38352 unchanged field by field; Stage 0 telemetry at 38272 untouched; seqlock even after the write |

`./tools/run_cpp_tests.sh -v` at handoff: **`snn_gate` + `hdc_gate` + `res_gate` +
`autorun_gate`, all PASS, exit 0** — 231 `[PASS]` lines, 0 `[FAIL]` (Stage 0/1
numbers unchanged from §5 below; the reservoir adds 10,000 steps × 3 runs of its
own, `autorun_gate` adds §5a).

### One-touch Auto Run (UI)

One button in **Lab card ①** (the only place it lives since v0.4.2 — the old
Bench copy and the drawer shortcut are gone) runs:

1. reset to a clean engine (§5a), teach ×3 (so WM → LTM consolidates) + recall
   before / after / after reload / unrelated,
2. native QA gates, Stage 0 + Stage 1 + Stage 2 (`runGate()`),
3. Stage 2 order separation readout,
4. bench: 100 × `step(100)` for p50/p95, heap, thermal start/end + throttling,
5. restore — the run first serializes the user's engine state and puts it back
   afterwards, so Auto Run never eats a learned memory.

Everything executes on the **single core worker** (`Dispatchers` off the UI
thread), the panel shows live per-step progress, and the finished run writes
`filesDir/auto_run.log` (same text as `bench.log`'s bench section) plus a
one-tap **Copy** button. The log header carries `appId versionName (code
versionCode)`, device/sdk, start time, duration, **seed**, saved-state bytes, and
then every step's numbers. `AutoRunTest` covers the formatting, the verdict
rules and the 57-field `GateResult` mapping.

### 5a. Auto Run recall accounting — what the first on-device run got wrong

JBH's phone reported `recall before 10/10, after 0/10, reload 0/10` (FAIL) on an
engine that was healthy (Stage 2 10/10, bench p95 959 µs, 17 MB). Two separate
mistakes, both in the **counting**, not in the core:

1. **"before" counted the misses.** The first build counted a hit when
   `lastRecallSerial < 0` (correctly found nothing), so a clean engine printed
   `10/10` and then failed the `recallBefore <= 1` verdict. It now counts what
   the C++ gate counts — a hit is a **false** recall (`serial >= 0`) — so the
   number is `0/10` and the direction is printed next to it in `auto_run.log`.
2. **"after" compared against one arbitrary serial.** The fixture is taught three
   times because the *3rd* presentation is what promotes the HDC working-memory
   slot into LTM (`kHdcConsolidateHits = 3`). The SNN side keeps **one memory per
   presentation** — serials 1, 2, 3 in slots 0, 1, 2 — and a cue can match any of
   them: `Engine::recall` breaks a tie on the lowest slot index. The phone
   therefore answered every cue with serial 1 while Auto Run compared it with the
   3rd teach's serial 3 → `0/10`; the host answers serial 3 for 7 of 10 cues →
   `7/10`, still a FAIL. A hit is now "the core matched a memory **this fixture**
   created" (`AutoRunRecall.teachFixture` returns the taught set, and
   `taughtRecalls` counts membership), which is the honest question.

Both rules live in one testable place: `AutoRunRecall` in `core/AutoRun.kt`,
driven through the `RecallProbe` interface so the JVM test can reproduce the
device tie with a fake (`AutoRunTest.deviceTieOnTheFirstTaughtSerialIsTenOfTenNotZero`),
and through the real engine in `native-tests/autorun_gate_test.cpp`:

| gate | clean engine | dirty engine (taught before, 500 steps) |
| --- | --- | --- |
| false recalls before teaching | 0/10 | 0/10 **after the Auto Run reset** (7/10 without it — the reset is what makes "before" mean anything) |
| three teaches | serials 1, 2, 3 · HDC WM 0 / LTM 1 | same |
| recall after teaching (any taught memory) | 10/10 | 10/10 |
| recall after save → reset → load | 10/10 | — |
| unrelated cue recalls a taught memory | 0/10 | — |
| STDP OFF | teach refuses → 0/10 | — |

### 5b. Two destinations, four Lab cards (v0.4.2)

JBH's decision: **only `Chat` and `Lab`**. `Screen` has exactly two values, the
bottom bar has exactly two entries, and the drawer is conversation history only
(no Brain / Bench / Auto Run items, no separate developer menu).

`Lab` is one scroll of four numbered cards (`ui/LabScreen.kt`):

| # | Card | Contents |
| --- | --- | --- |
| 01 | Auto Run & background learning | the one-touch button, live thermal/battery badge, per-step progress, `RESULT:`, Copy + log path, the background-learning toggle |
| 02 | Brain state | live WM/LTM, memories, reservoir (neurons · synapses · arena, rate, rho, E/I, order class · score, steps · µs), `logicalStep`, the kernel this build runs (`NEON body` / `scalar shim`); **"show raw registers"** expands the HDC raw block, the telemetry strip, the oscilloscope, the neuron-tap heatmap, the spike stream, the dW table, the 64×64 weight grid and Run / Pause / +1 dt / Reset |
| 03 | Bench & gates | latency (p50/p95), heap, thermal/battery/throttled, state hash ×3, integrity counters, overflow test, Save log, then the full Kaya gate suite (Stage 0 / Stage 1 / Stage 2 rows, PASS/FAIL) plus the 1-memory manual tests and the saved-state size |
| 04 | Two-phone sync | `SYNSYNC1` export / import with the conflict preview |

No control appears twice: the Auto Run panel exists only in 01, reservoir
telemetry only in 02, and the old Bench tab's Auto Run copy and reservoir rows
are gone. `en` / `ko` / `ja` strings were rewritten together (15 new keys, 8
unused navigation/bench keys removed) and all three files carry the same 200
keys.

### Background auto-learning + thermal/battery guard

`BgLearningService` is a `foregroundServiceType="specialUse"` foreground service
(§2f: `dataSync` is hard-capped at 6 h per 24 h on Android 15+), started from the
same Auto Run panel (toggle) in Lab and Bench. It shares the
**one** native engine through `SynapseApplication` and the **one** `CoreWorker`,
so it can never step the core beside Chat, Brain, Lab or Auto Run.

| Band | Condition | Duty cycle |
| --- | --- | --- |
| NORMAL | thermal NONE/LIGHT and < 38 °C | 100 ms run / 1000 ms rest |
| **BURST** (Stage A) | charging **or** screen off, battery temp < 37 °C, NONE/LIGHT, battery ≥ 30 % or charging | **400 ms run / 100 ms rest** |
| THROTTLE | thermal MODERATE or 38–41 °C | 20 ms run / 800 ms rest |
| PAUSE | thermal SEVERE+ **or** ≥ 41 °C **or** battery < 20 % | checkpoint (`save()`, atomic temp+fsync+rename) and poll every 5 s |

The notification is one line — **Idle / Learning / Cooldown** with the reason —
and carries one **Pause** action. The two pauses are deliberately different, and
`core/BgLearningController.kt` owns that decision (`BgLearningControllerTest`):

| Pause | Who | Card | Loop | Return |
| --- | --- | --- | --- | --- |
| **user** | card Pause button, or the Lab toggle off | **removed** — `stopForeground(STOP_FOREGROUND_REMOVE)` + `NotificationManager.cancel()` | cancelled, `stopSelf()` after an atomic checkpoint | only a fresh switch-on (`ACTION_START`) |
| **guard** | thermal SEVERE+ / ≥ 41 °C / battery < 20 % | stays, says Cooldown + reason | polls every 5 s | automatic once the phone cools down or charges |

The user's switch is persisted (`bg/BgLearningSwitch.kt`, key
`bg_learning_enabled` in the app's `synapse` prefs), so the Lab toggle and the
card's Pause button are the same switch, the card still reads off after a
restart, and a sticky service restart can tell "the user paused me" (stay dead,
no card) from "the system killed me while the switch was on" (start again).
`GuardStateMachine` records `pauseReason`, `pausedAtMs`, `resumedAtMs` and the
transition count; a user pause also writes one `event=pause reason=user` line.

`filesDir/bg_learn.log` gets one greppable record per cycle and per transition:

```
2025-12-17T19:33:20Z app=0.3.0-stage2(3) seed=42 mode=THROTTLE thermal=MODERATE
  battTempC=38.4 level=64 run=20 rest=800 cycle=7 teach=#3 recall=2/3
...
2025-12-17T19:34:20Z app=0.3.0-stage2(3) seed=42 mode=NORMAL thermal=NONE
  battTempC=33.0 level=60 run=100 rest=200 cycle=9 event=resume resumedAt=2025-12-17T19:34:20Z
```

`ThermalGuardTest` walks the whole state machine (NORMAL → THROTTLE → PAUSE →
RESUME, sticky pause, battery-only pause/resume), `BurstGuardTest` (§2f) does the
same for NORMAL → BURST → NORMAL plus every burst guard clause, and `AutoRunTest`
checks the log line fields; all three run in `testDebugUnitTest` with no phone
attached. The Stage B pass added
`BurstGuardTest.unknownThermalStatusNeverUnlocksBurst`: `thermalStatus = -1` (no
reading) stays NORMAL on the charger and with the screen off, while a known
NONE/LIGHT still bursts.

---

### 5c. The card that was never shown (0.5.2-stageb)

JBH's report on `v0.5.1-stageb`: **"자동실행을 했는데 알림이 안 뜬다. 포그라운드
알림이 안 뜨면 백그라운드 유지도 의심된다."** Two separate faults, both real:

1. **Auto Run had no card at all.** It ran as a `rememberCoroutineScope`
   coroutine inside `SynapseApp`, so nothing was posted and a swipe of the task
   cancelled the run halfway. The shade card belonged only to
   `BgLearningService`, which the toggle starts.
2. **The permission was asked at the wrong moment and the answer was thrown
   away.** `setBackgroundLearning(context, true)` fired
   `ActivityCompat.requestPermissions(...)`, then *immediately* called
   `startForegroundService`. A freshly installed app targeting 33+ has
   notifications **off by default**, so the service posted a card the system
   suppressed; granting afterwards does not reveal a post that was already
   dropped. Nothing in `Lab` said so — the switch simply read "on" over an empty
   shade.

The fix keeps every decision in one pure place and makes the phone's real state
visible:

| Module | Owns |
| --- | --- |
| `core/NotificationGate.judge` | API level + permission + rationale + asked-before + app switch + channel → `GRANTED` / `ASK` / `BLOCKED` |
| `core/BgTogglePolicy.decide` | one tap on the toggle → `STOP` / `START` / `ASK_THEN_START` / `REFUSE`; `switchOn()` is true **only** for `START` |
| `core/BgRunHandoff.afterRun` | run over → `RESUME_LEARNING` (user switch was on) or `REMOVE_CARD` |
| `core/RunCardLease` | the foreground slot a run borrows: acquire before the first engine call, release in `finally`, never release a host it did not start |
| `bg/NotificationStatus` | the Android queries behind those, a `StateFlow` for `Lab`, and `isCardPosted()` read from `NotificationManager.getActiveNotifications()` (real posts, not an app flag) |

What changed on the phone:

- **`MainActivity` asks properly**: `ActivityResultContracts.RequestPermission`,
  one dialog at a time, and the caller's action runs **only after** the answer.
  The toggle starts the service after a grant, and on a denial it stays **off**
  with a toast plus the row's reason. `ASK` → dialog; `BLOCKED` (denied twice,
  app notifications off, or channel at `IMPORTANCE_NONE`) → no fake dialog, the
  row points at `ACTION_APP_NOTIFICATION_SETTINGS`. A grant made in settings is
  picked up in `onResume`, and a card the system suppressed is re-posted
  (`ACTION_RUN` / `ACTION_START`).
- **`AutoRunHost`** owns the run on the **application** scope and borrows
  `BgLearningService` through `ACTION_RUN` / `ACTION_RUN_END`. The service posts
  the card as `Synapse · Auto Run` (active teal, **no Pause action** — pausing
  learning is not a way to pause a run) and stops the learning loop, so the run's
  bench and recall numbers are never measured against a loop stepping between its
  `withCore` calls. `ACTION_RUN_END` hands the card back to learning only if the
  user's switch was on, and otherwise removes the card and stops the service. A
  run whose card is hidden (permission blocked) still runs — the foreground
  service is what keeps a swipe from killing it — and the row says
  "포그라운드 서비스" rather than claiming a visible card.
- **`Lab`** now shows three facts instead of one: the persisted switch, the
  notification access (`ASK`/`BLOCKED` row with Allow/Settings), and whether
  card 4101 is really posted (`isCardPosted()` polled while learning is on). The
  Auto Run subtitle and the running line say which surface owns the card.

Proven on the JVM (`testDebugUnitTest`, 173 tests, 0 failures):
`BgTogglePolicyTest` covers Kaya's three cases — ① lease/handoff (a failing run
still releases; a refused host still runs the body; no double release; the card
is taken away when the switch was off), ② a denial never leaves the switch on
(every `NotificationAccess` × on/off), ③ channel off and app notifications off
are `BLOCKED`/`REFUSE` on every API level — and `NotificationGateTest` pins the
API-33 boundary, the first-ask vs denied-twice distinction and the precedence of
the app switch and channel over the permission.

**Still owed on the phone** (nobody should claim these from the JVM): swiping the
app away mid-run and watching the card and the run finish, the real dialog on a
clean install, and the settings round trip that re-posts a suppressed card.

---

### 5d. The two holes Kaya's re-QA found (0.5.3-stageb)

Kaya re-ran §5c on the phone and found two places where the fix was still a
claim rather than a fact. Both are now decided in `core/RunHost.kt`, a pure file
so `AutoRunHostGateTest` (14 tests) runs the exact branch the phone does.

**Hole 1 — the run threw the permission answer away.** `SynapseApp.startAutoRun`
was `onRequestNotifications { autoRun.start() }`: the dialog's answer went into
the lambda's void, `ACTION_RUN` started the foreground service anyway, and on a
denied / blocked phone the panel read "앱을 밀어도 이어진다" (`hosted = true`) over
a card the system suppresses for the whole session.

| Now | Where |
| --- | --- |
| `AutoRunGate.hostMode(granted, access)` → `HOST` only for a real grant **and** `NotificationGate` = `GRANTED` | `core/RunHost.kt` |
| the tap reads both and passes the mode to `AutoRunHost.start(mode)` | `ui/App.kt` |
| `HOST` is the only mode that takes the lease: `startForegroundService` is **never** called for an unhosted run, so `hosted` stays false and nothing is suppressed | `AutoRunHost.kt` |
| the panel says which of the three states it is in — card up, host refused by the system, or no permission — and offers Allow (still askable) or Settings (denied / app switch / channel); the tap also raises a toast, because a fast run can finish before the line is read | `ui/AutoRunPanel.kt` (`HostedLine`) |
| a grant made mid-run no longer re-posts `ACTION_RUN` for a run that never acquired a host (nothing would have sent `ACTION_RUN_END`, so the shade would have kept "Synapse · Auto Run") | `MainActivity.repostCard` |

The run itself still happens when it is unhosted — it is a valid run in the open
app; it just never claims a card it cannot show.

**Hole 2 — an OFF / PAUSE during a run killed the run's own card.** `d5f0a75`
deferred only the `ON` side. `PAUSE` / `STOP` still produced `stopService = true`,
and `stopForUser` never consulted `runHost`: it swept the card, called
`stopSelf()` and wrote `core.save()` **between** the run's `withCore` calls, so
the card and the swipe protection vanished mid-run.

`LearningCommandPlan.of(step, userEnabled, hostedRun)` now says what a command
does, and while a run hosts the answer is only "write the switch"
(`deferToRunEnd = true`, no card sweep, no checkpoint, no loop).
`ACTION_RUN_END` → `LearningCommandPlan.atRunEnd(handoff, deferredPause)` is the
only place the deferred cleanup happens: `REMOVE_CARD` sweeps the card, saves the
checkpoint the pause owed and writes its one `pause · user` line in `bg_learn.log`
(only when the OFF really arrived mid-run — a run started with the switch off
invents no pause); `RESUME_LEARNING` hands the card back and starts the loop.

**Known limit, left for Kaya's next pass:** an unhosted run does not borrow the
service, so a learning loop that is *already* running is not stopped for its
duration (a hosted run still stops it). The run's own numbers are taken inside
single `withCore` blocks, so the loop cannot interleave inside them, but it can
teach between them. Reaching it needs learning on while notifications are
denied/off — which §5c's own gate now refuses for a fresh switch-on.

### 5e. The two holes Kaya's Qwen QA found (0.6.1-teacher)

Kaya's pass over `e8aa19f` left two places where the teacher's promises were
still assertions. Both are fixed, and each has a test or a measured path that
would fail if it came back.

**Hole 1 — the `.gguf` import copied 400–500 MB on the main thread.**
`TeacherBlock`'s SAF result handler ran `app.teacherModels.importFrom(uri)`
inside `scope.launch { … }` with no dispatcher, so the `InputStream.copyTo` of a
Qwen 0.5B file blocked the UI thread for the length of the write — a freeze, and
an ANR on a slow SD card. The picker itself was never the problem; the copy was.

| Now | Where |
| --- | --- |
| `importFrom()` and the `configure(path)` write run in `withContext(Dispatchers.IO)`; only the result is handled back on the UI thread | `ui/LabScreen.kt` (`importPicker`) |
| `busy` is set before the copy and cleared after it, so every Lab button stays disabled for the whole copy (the same flag the judge / rollback buttons use) | `ui/LabScreen.kt` |
| a second result while one import is running returns immediately (`if (busy) return@…`) instead of starting a second copy of the same file | `ui/LabScreen.kt` |
| the line reads `copying the model into the app…` (`teacher_note_importing`, en/ko/ja) from the tap until the copy ends, instead of an empty note over dead buttons | `values*/strings.xml` |
| the health reload (`reloadTeacherModel()`) and `engineState` still run on the UI thread — they touch the engine handle and Compose state, not the file | `ui/LabScreen.kt` |

**Hole 2 — a phone with no model loaded `libsynapse_llama.so` anyway.**
`LlamaTeacher.judge()` asked `runtime.available` first. On device that property
is `NativeLlama.loaded`, and reading it is what `System.loadLibrary`es the 10 MB
engine — so the common case (no `.gguf` on the phone) paid for the engine before
it discovered there was nothing to judge with, and a broken library could turn a
plain `MODEL_MISSING` into a load error.

`modelFile()` is now asked for first: no file → `health.markMissing()` and an
empty answer, `FallbackTeacher` hands the case to the rule-based teacher, and
`runtime.available` is never read. The engine-missing path is unchanged — with a
file present, a missing library is still `MODEL_ERROR` with
`libsynapse_llama is not in this build`.

Regression tests (`LlamaTeacherTest`, the fake runtime now counts reads of
`available`):

| Test | Asserts |
| --- | --- |
| `aMissingModelIsDecidedBeforeTheEngineIsAsked` | 0 reads of `runtime.available`, 0 `inspect`, 0 `load`, `MODEL_MISSING`, rule-based answered |
| `aModelDeletedMidSessionStopsTouchingTheEngine` | first case reads it once and loads once; after the file is gone, the count stays at 1 and no reload happens |
| `anEngineMissingFromTheApkFallsBackInsteadOfCrashing` (extended) | with a file present the engine is asked exactly once, and the state is still `MODEL_ERROR` |

Re-checked against the old order: temporarily putting `runtime.available` back in
front makes exactly those two new tests fail (`14 tests completed, 2 failed`),
and the fixed order makes all 14 pass.

---

## 6. Verified vs still owed

**Verified here**
- **v0.7.7 L1 collapse fix, fallback inversion fix, score·snn·hdc logging
  (§5u): 447 JVM tests + 8 C++ gates (full gate, golden re-recorded)** — STDP
  trace 3/4 with floor, zero-mean + fixed-L1-norm L1 weights (`mean|w|` 16), L1
  population threshold homeostasis in `baseTheta_`, collapse rescue on teach
  (`<40` spikes / `<12` profile neurons → deterministic re-seed + profile
  refresh), `snnPpm == 0 → score = hdcPpm`, `RoomRecall.snnPpm/hdcPpm`,
  `learned=[id@conf(snn/hdc)]` and `skipped=[id@conf:reason(snn/hdc)]`, plain
  ledgers (strip `@…` defensively), v2 cursor / `DROP_ECHO` unchanged, v3/v4
  blobs compatible. `snn_gate` [7]: 39-teach sequence min spikes 122, min
  profile non-zero 31/96, 18/18 items gate-pass (min snn 751,027, min score
  763,352 ppm), `mean|w|` 16.1, max|w| 106, 0 clamps; dead-L1 v4 blob rescue
  `L1spikes=211 profileNz=49 snn=885,524 score=874,364`; zero-profile blob
  `score == hdcPpm` 439,453. Local `assembleDebug --offline`: `versionCode 30` /
  `0.7.7-teacher`, APK 15,289,133 B. Impl commit `1d1da87` CI run 50795312996
  both jobs success. No release yet.
- **v0.7.6 per-item confidence and rejection reason in `[SYNAPSE-REPORT]`
  `skipped=[…]` (§5t): 444 JVM tests + 8 C++ gates (C++ untouched)** — each
  rejected item is `<id>@<0.xx>:<reason>` (`gate` / `check` / `both` / `teach`;
  `LearningRoomSkip.format`, `Locale.US`, two decimals; `teach` and 0.00 when
  `serial <= 0` or no snapshot). `learnedIds` / `seenIds` / `learnedIds` in
  `learning_room.json` stay plain `item.id`, `LearningRoomJson.VERSION` stays 2
  (no migration), `[SYNAPSE-REPORT]` stays single-line and `DROP_ECHO` is
  untouched; `pendingReport` keeps the formatted `skipped=[…]` verbatim. Local
  `./gradlew testDebugUnitTest --offline` and `./gradlew assembleDebug --offline`
  pass at `versionCode 29` / `0.7.6-teacher`; local debug APK 15,289,133 B. CI run
  50563888911 both jobs success. No release yet (Kaya QA first).
- **v0.7.5 report as `Stein`, `{"ok":false}` detection, persisted `pendingReport`
  retry, Lab `보고` row (§5s): 443 JVM tests + 8 C++ gates (C++ untouched)** —
  `LearningRoomSchema.REPORT_WHO = "Stein"` and `LearningRoomReport.WHO` is it
  (`payload` sends `who=Stein`); the filter still checks the `[SYNAPSE-REPORT]`
  marker before the speaker whitelist so a `Stein` report is `DROP_ECHO` (normal
  `Stein` posts remain `TEAM`). `LearningRoomReport.parsePostResponse` treats
  JSON `{"ok":false,"error":…}` (Apps Script HTTP 200) as `Rejected` with the
  sanitized error; `HttpLearningRoomPoster` throws `LearningRoomHttpException`
  for it (empty/HTML/non-JSON/`ok:true` remain accepted). `learning_room.json`
  v2 stores `pendingReport` / `lastReportAtMs` / `lastReportError`; the report is
  saved before the POST, cleared + stamped on acceptance (no duplicate), kept +
  `lastReportError` on failure (sync status/backoff untouched) and retried by the
  next sync even with no new messages; a phone with `totalLearned > 0 &&
  lastReportAtMs == 0` builds one catch-up report (`total` + `learnedIds`).
  `LearningRoomUiState.hasPendingReport` / `lastReportAtMs` / `lastReportError`
  drive the Lab `보고` row (`대기 중`, `전송됨 (<시각>)`, last error; ko/en/ja).
  `./gradlew testDebugUnitTest` and `./gradlew assembleDebug --offline` pass at
  `versionCode 28` / `0.7.5-teacher`; local debug APK 15,289,133 B. No release yet
  (Kaya QA first).
- **v0.7.4 unconditional auto sync, `[SYNAPSE-REPORT]` and exact extraction
  (§5r): 439 JVM tests + 8 C++ gates (C++ untouched)** — `check: exact` compares
  the text after the LAST case-insensitive `A:` of a `Q: … A: <answer>` recall
  label (trimmed, case-insensitive; no `A:` keeps the old rule); `learning_room.json`
  v2 migrates a v1 file once (`seenIds = learnedIds`, cursor rewound) so 0.7.3's
  rejected `day1`/`gen` exact items are re-evaluated once and learned ids are
  never taught twice; `MIN_SYNC_INTERVAL_MS = 5 min`, idle/charging gate removed
  (backoff 15 m → 4 h kept); `LearningRoomSyncJobService` (SDK `JobScheduler`,
  15-min periodic, `NETWORK_TYPE_ANY`, persisted/boot permission) registered on
  app start and on key save; app start calls `maybeBackgroundSync(false, false)`;
  after new items the app POSTs `[SYNAPSE-REPORT] device=<short> v=0.7.4-teacher
  total=… learned=[…] skipped=[…]` as `who=Synapse` to `GRP·<room>·발언`
  (best-effort, key never logged; filter drops the marker/sender so no
  re-learning). `./gradlew testDebugUnitTest` and `./gradlew assembleDebug
  --offline` pass at `versionCode 27` / `0.7.4-teacher`; local debug APK
  15,271,321 B. No release yet (Kaya QA first).
- **v0.7.3 pasted-key wrappers and a length-only key row (§5q): 432 JVM tests +
  8 C++ gates (C++ untouched)** — `sanitizeServerKey` loops until stable:
  BOM + all whitespace removed, matching `"…"` / `'…'` / `` `…` `` pairs
  unwrapped repeatedly (mixed nesting too), a leading `key=` / `?key=` / `&key=`
  stripped case-insensitively, then quotes unwrapped again; applied on save and
  on read. `LearningRoomUiState.keyLength` carries only the cleaned key length;
  the Lab `키` row shows `저장됨 (N자) · ••••••••` / `saved (N) · ••••••••` /
  `保存済み (N) · ••••••••` (`learning_room_key_saved_len` in all three
  locales) with no part of the key. `./gradlew testDebugUnitTest` and
  `./gradlew assembleDebug --offline` pass at `versionCode 26` /
  `0.7.3-teacher`; local debug APK 15,271,213 B. No release yet (Kaya QA first).
- **v0.7.2 `Synapse 학습방` `bad response` diagnosis and fix (§5p): 431 JVM
  tests + 8 C++ gates (C++ untouched)** — a pasted server key is cleaned on
  save and on read (BOM, all whitespace/CR/LF, surrounding `"…"`/`'…'` quotes);
  Apps Script redirects are followed explicitly (`instanceFollowRedirects =
  false`, 301/302/303/307/308, relative/absolute `Location`, HTTPS only, max 5
  hops, fixed `http <code> (<detail>)` errors); every response failure is named
  — `server: bad key` (error text sanitized: URLs cut, `ct-…`/long tokens
  redacted, `[A-Za-z0-9 _-]` only, max 48 chars), `unexpected html (<n> B)`,
  `invalid json (<n> B)`, `missing messages (<n> B)` — instead of `bad
  response`, with `parse(raw)` kept as a wrapper. `./gradlew
  testDebugUnitTest` and `./gradlew assembleDebug --offline` pass at
  `versionCode 25` / `0.7.2-teacher`; local debug APK 15,270,633 B. No release
  yet (Kaya QA first).
- **v0.7.1 `Synapse 학습방` + `학습방 프로토콜 v1` + `restored=false` guard (§5o):
  427 JVM tests + 8 C++ gates (C++ untouched)** — kind whitelist
  `GRP·rmxtxmsjt34·발언` only; `[EVAL]`/`originTag=EVAL`/`[EVAL-RESULT]`
  dropped before speaker priority and before teach/probe/memory-slot entry;
  app echo/report markers dropped; strict 5-speaker whitelist (전병헌
  USER_EXPLICIT, Iris/Kaya/Gilbert/Stein TEAM_TEACH, everyone else dropped);
  untagged text never learned; `[SYN-TEACH id=… by=…] Q:/A:/check:` parsed
  single- and multi-line; id dedupe persisted atomically; TEAM_TEACH trial-taught
  and kept only at/above the 0.65 gate (649,000 refused, 650,000 kept),
  USER_EXPLICIT applied immediately and fed to Learning Score as Adaptation +
  conflict invalidation; atomic `learning_room.json` cursor
  (`lastSeenTime` + `sha256(time|who|kind|body)` recent hashes, no advance on a
  failed save); 15-minute minimum + idle/charging + exponential backoff
  15 m/30 m/1 h/2 h/4 h; server key only in app-private prefs from the masked
  Lab field (never in source/state/errors/logs); Learning Score commit refused
  when `restored == false`. `./gradlew testDebugUnitTest` and `./gradlew
  assembleDebug --offline` pass at `versionCode 24` / `0.7.1-teacher`; local
  debug APK 15,550,077 B. No release yet (Kaya QA first).
- **v0.7.0 uncapped Learning Score (`[iq6-20261219]`, §5n): 405 JVM tests + 8
  C++ gates (C++ untouched)** — composite = snapshot-recomputed tier-weighted
  sum of passed items (uncapped; full baseline 165); 12 fixed anchor items
  drive `anchorScore`/`anchorDelta`, 8 rotating paraphrase + 5 blind-Qwen
  reasoning items are the generalization set; 5 sub-scores carry rate, n and
  last time with `측정 중` at n = 0; `originTag = EVAL` read-only isolation via
  snapshot → probes → restore in `finally` (memoryCount, hdcWmUsed,
  hdcLtmUsed, pdLtp, pdLtd, timestep, state hash and the `TeacherBridge`
  queue identical); `USER_EXPLICIT` corrections invalidate contradicted items
  and drive Adaptation; Qwen only for Reasoning (5 items, cap 6), confidence
  < 0.65 / NaN / unavailable / busy / ≥ 38 °C → N/A; 20-item baseline on first
  run, auto at Wake-Sleep cycle end only charging + idle + state hash changed,
  max 2/day, manual Lab button, interrupted runs commit nothing, atomic
  `learning_score.json`; BgLearningService card shows `학습 점수 N` /
  `학습 점수 측정 중` and repaints on commit; Lab top card `00`.
  `./gradlew testDebugUnitTest` and `./gradlew assembleDebug` pass at
  `versionCode 23` / `0.7.0-teacher`; local debug APK 15,212,193 B. No release
  yet (Kaya QA first).
- **v0.6.8 device report `[chat-20261219-0934]` / `[chat2-20261219]` (§5l): 370
  JVM tests + 8 C++ gates (`snn_gate` 101 checks)** — `timestep`/`sequenceId`/
  `ltp`/`ltd` are int64/Long and saturate at `INT64_MAX`; the 38,432-byte snapshot
  carries them at 38400..38432 while the int32 header stays a saturated mirror;
  `SYN1` v4 writes the wide block and a legacy v3 blob migrates via
  `static_cast<uint32_t>` without touching memories/WM/LTM/weights; the golden
  `engine_state_hash` was re-recorded (all other fields identical). Chat replies
  are natural language from recall (memory quote / declaration acknowledgement /
  honest unknown), the ledger is collapsed message `meta`, and the optional Qwen
  sentence is `tryLock` + 1.2 s timeout + native `busy` CAS so a teacher drain
  means an instant recall fallback. `./tools/run_cpp_tests.sh`, `./tools/fast_check.sh`,
  `./gradlew testDebugUnitTest` and `./gradlew assembleDebug` pass at
  `versionCode 21` / `0.6.8-teacher`; local debug APK 15,420,463 B.
- **v0.6.7 device report `[device-20261219-0727]` (§5k): 337 JVM tests + 8 C++
  gates (74 checks)** — the Wake-Sleep drain runs on one `Dispatchers.IO` job
  outside `CoreWorker` and single-flight (a slow judge does not block cycles and
  never overlaps); `draining` shows on `BgProgressBoard` / `TeacherStatus` /
  Lab / Auto Run panel and clears on end/cancel/Stop/Start; a cancelled drain
  requeues its case without touching the engine; a batch overtaken by a newer
  teach is not rollbackable; `SynapseTeacherCore` serializes the short engine
  touches through the worker (`onCoreThread` re-entrancy for rollback).
  `./tools/run_cpp_tests.sh`, `./tools/fast_check.sh`,
  `./gradlew testDebugUnitTest` and `./gradlew assembleDebug` pass at
  `versionCode 20` / `0.6.7-teacher`; debug APK 15,128,385 B.
- **v0.6.6 device report `[device-20261219-0220]` (§5j): 331 JVM tests + 8 C++
  gates (74 checks)** — the guard decision is on `BgProgressBoard` before a cycle
  finishes and PAUSE reads `cooldown · paused`; Wake-Sleep never drains on cycle 0
  or THROTTLE and hands one case at a time; a thermal hold shows on the Lab rows
  and in `bg_learn.log` (`event=teacher-drain-paused reason=THROTTLE`);
  `LlamaTeacher` loads 512 context / 4 threads / 96 tokens; `llama_jni.cpp`
  compacts grammar-masked entries before the chain and stops at the first complete
  JSON object; `teacher.log` has a per-case outcome/reason line. `./tools/run_cpp_tests.sh`,
  `./tools/fast_check.sh`, `./gradlew testDebugUnitTest` and `./gradlew assembleDebug`
  pass at `versionCode 19` / `0.6.6-teacher`; debug APK 15,138,037 B.
- **v0.6.5 NaN token signal + duplicate return (§5i): 320 JVM tests + 8 C++
  gates (71 checks)** — the duplicate `return acquire()` is gone; a `CORRECT`
  whose reported token signal is NaN/±inf/missing calibrates to 0 and is
  quarantined as `invalid-token-signal` in `TeacherCalibrationTest` (26),
  `TeacherBridgeTest` (39) and `LlamaTeacherTest` (15, the JNI-NaN production
  path). `./tools/run_cpp_tests.sh`, `./tools/fast_check.sh`,
  `./gradlew testDebugUnitTest` and `./gradlew assembleDebug` pass at
  `versionCode 18` / `0.6.5-teacher`; debug APK 15,108,561 B.
- **v0.6.4 confidence gate + wake-lock generation (§5h): 315 JVM tests + 8 C++
  gates (71 checks)** — the new `teacher_logprob_gate` (43 checks) pins the
  content/structure split and the post-mask log-probability; `WakeLockPolicyTest`
  (23) adds the seven `OFF → ON` generation regressions including a two-thread
  race; `TeacherCalibrationTest` (24) and four end-to-end drains in
  `TeacherBridgeTest` prove a `PASS` at `claim 0.95` with nothing behind it lands
  in quarantine instead of reinforcing. `./tools/run_cpp_tests.sh`,
  `./tools/fast_check.sh`, `./gradlew testDebugUnitTest` and
  `./gradlew assembleDebug` (native library included) pass at `versionCode 17` /
  `0.6.4-teacher`.
- **v0.6.3 wake lock + teacher ANR fix (§5g): 17 JVM tests** — `WakeLockPolicyTest`
  (15) pins the `PARTIAL_WAKE_LOCK` contract over the exact policy/lease/guard/
  controller classes the service runs (active modes only, same-cycle release on
  guard Cooldown, user pause/stop, onDestroy, `finally` after a throw, idempotency,
  10-minute renew per cycle, system-timeout recovery, `wake=1/0` log field), and
  `TeacherBridgeTest` adds two concurrency regressions: `status()` returns in
  < 50 ms while `engine.judge(...)` is blocked > 500 ms, and `observe()` /
  `pendingCount()` / `rollbackLast()` do not wait for the judge either.
  `testDebugUnitTest`: **293 tests, 0 failures**; `./tools/run_cpp_tests.sh` (full
  gate) and `./tools/fast_check.sh` pass; `assembleDebug` builds a 15.1 MB arm64
  debug APK at `versionCode 16` / `0.6.3-teacher`.
- **In-app model download (§2j): 21 JVM tests** — the published digest and size
  as constants, a clean download (progress monotone, 100 % at the end, `.part`
  gone, one request), an intact copy adopted with zero requests, a damaged copy
  replaced, a dropped connection retried then successful, a repeated reset
  reported after three attempts, a short body (`SHORT`) retried, a 5xx retried
  but a 4xx not, a portal page refused without retrying, a file without the GGUF
  magic refused, a wrong SHA-256 refused **with the user's old model untouched**,
  an announced size that disagrees refused before writing, no-space refused
  before any request, a cancel mid-file leaving no `.part` and no model, a second
  concurrent download refused (`BUSY`), a real localhost HTTP socket for `200`
  and `206`, and the two ends of the `MODEL_READY` transition through
  `LlamaTeacher.preload()`. `testDebugUnitTest`: **276 tests, 0 failures**;
  `./tools/run_cpp_tests.sh` (full gate) and `./tools/fast_check.sh` pass;
  `assembleDebug` builds a 15.1 MB arm64 debug APK.
- **v0.6.2 stop/exit + live rows (§5f): 26 JVM tests** — the background cycle
  counter and the one duty format (`run 100 ms · rest 1000 ms · #7`), a failing
  cycle contained instead of killing the loop (an `Error` too, and
  `CancellationException` still rethrown), the exit plan over every combination of
  run / hosted / switch / card with cancel first and finish last, a run card left
  in the shade still swept, and the teacher rows proving that a background cycle
  (`rehearsal` → drain) shows up **on the next 1 s tick** — and that one read per
  tick is all it takes. The engine restore on a stopped run is in
  `AutoRunRunner`'s `NonCancellable` catch (a bench run has no JVM double), so it
  is compiled and reviewed, not driven by a unit test — §7 keeps it owed.
- **Teacher engine (§2i): 42 JVM tests + 1 C++ gate (28 checks)** — `LlamaTeacherTest`
  (model missing / engine missing / not-a-GGUF / load failure all fall back with
  the right state and no crash, one load per file, a new file reloads once, the
  grammar passed to the sampler is the parser's, a weak-token 0.9 claim lands in
  quarantine at 0.65, three garbage shapes count as malformed, an empty answer
  becomes a fallback, thermal/memory/latency land on the batch, and §5e's load
  order — `runtime.available` is never read while there is no model),
  `TeacherCalibrationTest` (the seven boundary cases above plus token-probability
  and anchoring), `TeacherTelemetryTest` (nearest-rank p50/p95, malformed and gate
  rates, per-batch thermal/memory, bounded latency window, restart persistence,
  reset, report denominators), `TeacherGrammarParityTest` (Kotlin constant == C++
  literal, read out of the source). `teacher_gate` (C++) checks the prompt budget,
  UTF-8 clipping and the answer extractor. `testDebugUnitTest`: **229 tests, 0
  failures**; `./tools/run_cpp_tests.sh` and `./tools/fast_check.sh` pass;
  `assembleDebug` builds a 15.6 MB arm64 debug APK with `libsynapse_llama.so`
  (4.8 MB stripped).
- **Stage B (§2g + §2h): 41 JVM tests** — frozen `before`, the novel/uncertain/batch
  offer rules, queue bound + dedupe, 0.649 quarantined ⟂ 0.650 promoted, the
  exact-decimal gate, `USER_EXPLICIT` protection in both directions, forged
  `originTag` refusal, tag separation + journal, teacher OFF, restart
  persistence, rollback (own batch, engine restored, works while off), 12
  malformed-JSON shapes, range violations, blank/engine-refused corrections,
  PASS reinforcement, batch limit, grammar↔schema sync, encoder round trip,
  rule-based determinism and the 512-topic store bound.
  `testDebugUnitTest`: **150 tests, 0 failures**.
- **Notification / Auto Run host (§5c, §5d): 31 JVM tests** — `BgTogglePolicyTest`
  (lease + handoff for the Auto Run card, a denial never persisting the switch
  on, channel/app-switch off refused on every API level), `AutoRunHostGateTest`
  (Kaya's two re-QA holes: a host only for a grant + a card-capable app/channel,
  and an OFF/PAUSE during a run that writes the switch and leaves the card, the
  service and the checkpoint to `ACTION_RUN_END`) and `NotificationGateTest`
  (API-33 boundary, first ask vs denied twice, app switch and channel outranking
  the permission). `testDebugUnitTest`: **227 tests, 0
  failures**; `assembleDebug` builds the debug APK (four ABIs then, arm64 only now — §2i).
- All five Kaya gates above, on host g++ (CI) and via the Lab screen path.
- **Two-phone sync (§2d): 18 JVM tests** — round trip, every hard block (checksum,
  truncation, magic, header, container, payload, newer schema), older-checkpoint
  warnings, apply-failure rollback (state + file + recall), and A → B → A byte
  stability. `testDebugUnitTest`: 108 tests, 0 failures (includes the 17
  `BurstGuardTest` cases from Stage A).- **Splash (§2e):** the approved PNG ships unchanged in `drawable-nodpi`; the
  compiled APK carries `drawable-nodpi-v4/synapse_splash.png` and
  `style/Theme.Synapse.Splash` with the v31 attributes
  (`windowSplashScreenBackground`, `windowSplashScreenAnimatedIcon`,
  `windowSplashScreenIconBackgroundColor`, `windowSplashScreenAnimationDuration`)
  and the legacy `windowBackground → drawable/splash_window`; debug APK builds.
- All five Stage 2 gates (§2c table): 3×10,000-step determinism, scalar/vector
  bit parity, 2.13 % firing rate with zero drops/saturations, 10/10 order pairs,
  rho 0.9004/0.9004, E/I 4.04, 38352..38400 isolation, 0 heap allocations.
- `SYN1` v3 round-trip (616,812 B) including the reservoir arena; truncated,
  wrong-magic and checksum-flipped blobs rejected.
- JVM: `BufferLayoutTest` (Stage 2 block adjacency), `ChatStoreTest` (57-int
  `GateResult`), `AutoRunTest` (log format, verdict rules, bg log fields),
  `ThermalGuardTest` (NORMAL→THROTTLE→PAUSE→RESUME, sticky pause, battery pause).
- Debug APK builds locally (four ABIs before §2i; arm64-v8a since the teacher engine).
- Stage 1 HDC gates (determinism, novelty, consolidation, WM/LTM LRU, persistence,
  read-only query, zero heap, learning-OFF ablation, Engine integration).
- Deterministic seed ⇒ identical state hash; different seed ⇒ different hash.
- 10k-step run with `droppedEvents == 0`, `stepGaps == 0`.
- Serialized state round-trips (456,940 B); truncated, edited (checksum) and
  wrong-magic blobs are rejected.
- Snapshot layout constants (C++ `static` checks in the test + `BufferLayoutTest`),
  including the new HDC telemetry block inside the reserved padding.
- Kotlin JVM unit tests: buffer layout, chat persistence round-trip, formatting,
  32-int `GateResult`.
- Debug APK builds locally with NDK 30.0.16248370 and in CI (all four ABIs until §2i, arm64-v8a since)
  (artifact `synapse-debug-apk`).

**Not yet measured — nobody should claim these**
- The Lab `05` `키` row on a phone with a stored key: `저장됨 (N자) · ••••••••`
  next to the masked dots (N = cleaned key length), and a backticked/`?key=`
  prefixed key saving clean and syncing (0.7.3; JVM proves the sanitizer, the
  length field and the wiring string only).
- The phone's own `Synapse 학습방` sync after the 0.7.2 fix: with the stored key
  the `302` → `script.googleusercontent.com` GET returns the JSON, the Lab
  `상태` row shows `ok`, and a wrong/pasted-quoted key shows the named reason
  (`server: bad key` / `invalid json (… B)` / `unexpected html (… B)`), never
  `bad response` (CI/JVM prove the parsing, redirect rules and sanitizer only).
- A real phone sync of `Synapse 학습방` (`0.7.1-teacher`): the Apps Script GET
  (~2,400 messages) against the stored key, `seed-001`..`seed-004` learned once
  each, a second sync learning 0, and the TEAM_TEACH recall score ppm the real
  engine gives a freshly taught fact against the 0.65 gate (the JVM scripts the
  recall).
- v0.6.8 on the phone's own saved blob: installing `0.6.8-teacher` over the existing
  v3 `snn_state.bin` and reading positive `LTP`/`LTD`/`t` in the footer (the C++
  gate emulates the report's numbers; the file is only on the phone).
- Chat with the loaded Qwen: a short model sentence when idle, and the recall
  sentence appearing immediately while a drain judge runs (CI/JVM prove the
  lock-free fallback; they cannot time llama.cpp).
- A real-device teacher session: the rule-based bridge compiling is not the same
  as watching `pending → judged → quarantined/applied` move on a phone while the
  0.65 gate holds (the JVM test proves the arithmetic, the Lab card is where the
  numbers are read).
- A real two-phone export/import round trip over Quick Share / LocalSend / a drive
  app. The format, the preview rules and the rollback are proven on the JVM; the
  SAF picker path itself has only been compiled, not driven on a device.
- The splash on a real phone: cold start on Android 12+ (system splash) and on
  API 26–30 (window background), and how the 650 ms Compose hold reads.
- Reservoir step cost on a real phone (host g++ measured 7 µs per reservoir step;
  the phone reports its own `resStepUs` in Brain/Bench and in `auto_run.log`).
- Whether the background loop actually survives a multi-hour Doze window, and
  how much battery the NORMAL duty cycle costs per hour.
- Auto Run duration on a phone (host: a few seconds; the phone writes its own
  `duration` line).
- Turn latency on a real phone: **p95 ≤ 500 ms** per chat turn, now including the
  HDC scan (≤ 320 × 1024 int8 MACs).
- Peak RAM **≤ 256 MB** (core buffers are now ~389 KB HDC + ~70 KB SNN + 38 KB
  snapshot; Compose dominates).
- 10-minute continuous run: crash / thermal / battery. Bench now records thermal
  start/end, throttling and battery temperature, but no phone run has supplied
  those numbers yet.
- Real-device p50/p95 of `nativeStep` and of `teach()`; Bench writes
  `filesDir/bench.log` (now with WM/LTM/promotions/evictions/RAM).
- STDP numeric stability over very long sessions (hours of teaches), and whether
  64+256 slots are enough for a day of chat (WM evicts, LTM evicts at 256).

---

## 7. Known limits (by design, say them out loud)

- 1,024 one-sentence memories: a **memory demonstrator**, not a general assistant.
  It answers with a sentence it was given; it does not combine two of them.
- The memory network matches characters, not meaning: "강아지" does not find "멍멍이".
  With few memories and many shared words it also answers things it was never told
  (§5v, KorSTS).
- The reservoir's "rho" is the operator gain σ_max (0.900), not |λ|max (0.232).
  Both are stated in §2c; the pool is subcritical on purpose.
- The HDC tier understands character/token n-grams, not meaning: two different
  facts that share most characters ("강아지 이름은 콩이" vs "고양이 이름은 나비")
  score ~0.28 and may land in one cluster. The threshold is measured on the
  fixture, not universal.
- A memory is the *verbatim* taught text; at 250 facts about a third of reworded
  questions get no answer or a wrong one.
- Echo mode does not step the core; it says so in the reply.
- Attach and mic are disabled and answer with "Coming soon" — they are not
  silent dead buttons.
- No release build: `assembleRelease` throws on purpose.
- Sync moves the **engine state only**. Chat conversations, drafts and prefs stay
  on the phone that wrote them; importing does not merge two diverging phones —
  the later file wins, after a preview and a press, and the loser is only
  recoverable from its own state file.
- `deviceId` is per **install**, not per device: reinstalling gives a new id, so a
  backup taken before the reinstall shows up as "another device" in the preview.
- **Stage A acceleration is verified, not yet phone-measured.** The NEON bodies
  are proven bit-identical on emulated aarch64 (qemu-user) and compiled for all
  four ABIs, but the only real timings in §2f come from a PC and from qemu. The
  phone numbers to collect are `dotKernel=neon-vmull` plus Lab's
  `Engine::setStimulus` / order-readout cost on a real device.
- **Burst has not run on a phone.** The activation and cancel rules are pinned by
  `BurstGuardTest`, but "400/100 ms while charging and cool actually stays under
  the thermal service's comfort" is a device question: read `bg_learn.log` for
  `mode=BURST` lines and the battery temperature trend next to them.
- arm64-v8a ships the `vmull` body, not `vdotq_s32`, because the default NDK ABI
  is armv8-a. Raising it is a decision about the oldest phone this app supports,
  not a build tweak.
- **The model is the user's file, and there is none in the repository.** With no
  `.gguf` on the phone the teacher is the deterministic rule-based one (§2h
  limits still apply: it mostly PASSes or says UNCERTAIN). The Qwen path is real
  and gate-tested, but **no real model has been run on a phone from this host**,
  so the per-judgement latency, the thermal rise and the live malformed rate are
  wired, not measured — §2i says exactly which numbers to collect. Since v0.6.1
  the app can fetch that file itself (§2j), and **that download is tested on the
  JVM, not on a phone**: a real 469 MB over Wi-Fi and over mobile, a network
  switch mid-file, and the resulting `MODEL_READY` are still owed.
- **Stop / Exit is proven on the JVM, not on a phone.** `ExitPlanTest` pins the
  order and the conditions and `BgProgressTest`/`BgCycleGuardTest` pin the loop's
  bookkeeping, but nobody has yet pressed Stop mid-bench, or Exit from the shade
  card with a hosted run alive, and watched the card 4101 disappear and
  `finishAndRemoveTask()` close the task. The one thing not unit-tested at all is
  `AutoRunRunner`'s restore on cancellation (it needs a native engine): it is the
  same `snapshotState`/`restoreState` pair step 6 already uses.
- **Exit from the card opens `MainActivity` for an instant.** A service cannot
  `finishAndRemoveTask()`, so the card's Exit item is an activity intent
  (`ACTION_EXIT`, `SINGLE_TOP | CLEAR_TOP`) that runs the sequence before anything
  is composed. An app-switcher flash on a very slow launch is possible; the
  alternative (a service that stops learning and leaves the activity alone) would
  not close the task the user asked to close.
- **The download does not resume.** A dropped connection restarts from zero (the
  `.part` is deleted). Correct, but a `Range` resume is the next step if the
  owner downloads on mobile data.
- **The download is the only network path in the app.** `INTERNET` is in the
  manifest for it alone; if any future feature opens a socket, this line and
  §2j's promise have to be rewritten with it.
- **A 0.5B model is a small judge, not a knowledge source.** The grammar
  guarantees the *shape* of an answer and the gates guarantee it cannot overwrite
  a user fact; neither guarantees the correction is true. That is why a teacher
  correction is a `TEACHER_HINT` (rank 1) and never a fact.
- **arm64-v8a only since 0.6.0.** `libsynapse_llama.so` would add ~5 MB per ABI
  for three ABIs that cannot run the model usefully (§2i).
- The teacher queue and the rollback checkpoint live in memory: a restart keeps
  every fact, tag and counter but drops pending cases and cannot undo an old
  batch.

## 8. Next natural steps

0a. The teacher's own measurement (v0.6.4 built the instrument; this is the
   reading): the 140-case held-out set from research §3.4 — 40 reference-match,
   40 reference-contradicting, 40 no-reference, 20 `USER_EXPLICIT` — one
   `TeacherCallRecord` per case, then ECE (raw vs calibrated), reliability table,
   AUROC, `risk(0.65)` and `coverage(0.65)`. Only after that: whether the weights
   move (research proposed `claim 300 · tokens 400 · anchor 300`) and whether
   `0.65` stays a constant or becomes `θ_eff = max(0.65, risk-bound)`.
0. Stage A follow-through: one real-device session with background learning on
   while charging, then read `bg_learn.log` for `mode=BURST` / `event=burst` and
   the battery temperature around them; and one Bench/Auto Run pass to record
   `dotKernel` and the stimulus-projection cost on the phone.
1. Real-device bench log → fill the p95 / RAM / 10-minute / background-battery
   gaps above.
2. Stage 2 follow-ups that Stage 3 will want: feed the reservoir's readout
   *class* back into Chat ("this turn looks like A→B"), and expose the reservoir
   feature vector as the Stage 3 eligibility substrate.
3. Stage 3: R-STDP with two-timescale `E_fast`/`E_slow` eligibility and the AGMP
   astrocyte gate, plus idle Wake-Sleep replay from the LTM tier.
4. Learning from mistakes: on the dev half, asking a memory in new words and
   strengthening only what was missed lifts right answers at 250 facts from 68 % to
   78 % at 5 % invention. Replaying a memory's own text changes nothing.
5. If a small quantized LLM is added later, keep this contract: SNN/HDC chooses
   *which* memory is injected and shows its raw score; the LLM never replaces the
   numbers on screen.
6. The download's own device pass (§2j): one 469 MB run over Wi-Fi and one over
   mobile data, with a network switch at ~50 %, then `import` of the same file to
   prove both paths leave the same `MODEL_READY`. After that, `Range` resume is a
   contained change — the `.part` file and the digest already exist.
