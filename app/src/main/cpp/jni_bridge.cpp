// JNI surface for the Synapse SNN/HDC core.
//
// The Kotlin side owns one direct ByteBuffer (38432 bytes) and passes it in
// once; every call writes raw state straight into that memory, so reading
// V_mem or a spike never copies. See HANDOFF.md for the binary layout.

#include <jni.h>

#include <cstring>
#include <cstdint>
#include <string>

#include "accel.h"
#include "snn_core.h"

namespace {

synapse::Engine* gEngine = nullptr;
uint8_t* gBuffer = nullptr;

synapse::Engine* engine() {
  if (!gEngine) {
    gEngine = new synapse::Engine();  // once, outside any inference loop
    gEngine->init(synapse::kSeedDefault);
  }
  return gEngine;
}

void writeSnapshot() {
  if (gEngine && gBuffer) gEngine->writeSnapshot(gBuffer);
}

std::string toStd(JNIEnv* env, jstring s) {
  if (!s) return std::string();
  const char* p = env->GetStringUTFChars(s, nullptr);
  if (!p) return std::string();
  std::string out(p);
  env->ReleaseStringUTFChars(s, p);
  return out;
}

jintArray makeIntArray(JNIEnv* env, const jint* v, int n) {
  jintArray arr = env->NewIntArray(n);
  if (arr) env->SetIntArrayRegion(arr, 0, n, v);
  return arr;
}

// The gate result is a jint array; a counter that grew past INT32_MAX (v0.6.8
// made ltp/ltd int64) is clamped for this display-only channel, never wrapped.
jint clampJint(int64_t v) {
  if (v > (int64_t)INT32_MAX) return INT32_MAX;
  if (v < 0) return 0;
  return (jint)v;
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeInit(JNIEnv* env, jobject,
                                                       jobject buffer, jint seed) {
  gBuffer = buffer ? (uint8_t*)env->GetDirectBufferAddress(buffer) : nullptr;
  engine()->init((int)seed);
  engine()->setStimulus("synapse");
  writeSnapshot();
}

JNIEXPORT void JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeReset(JNIEnv*, jobject, jint seed) {
  engine()->reset((int)seed);
  engine()->setStimulus("synapse");
  writeSnapshot();
}

JNIEXPORT void JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeStep(JNIEnv*, jobject, jint steps) {
  engine()->step((int)steps);
  writeSnapshot();
}

JNIEXPORT void JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeSetRunning(JNIEnv*, jobject, jboolean on) {
  engine()->setRunning(on != 0);
  writeSnapshot();
}

JNIEXPORT void JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeSetLearningEnabled(JNIEnv*, jobject,
                                                                    jboolean on) {
  engine()->setLearningEnabled(on != 0);
  writeSnapshot();
}

JNIEXPORT void JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeSetStimulus(JNIEnv* env, jobject, jstring text) {
  std::string s = toStd(env, text);
  engine()->setStimulus(s.c_str());
  writeSnapshot();
}

JNIEXPORT void JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeClearStimulus(JNIEnv*, jobject) {
  engine()->clearStimulus();
  writeSnapshot();
}

JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeTeach(JNIEnv* env, jobject, jstring text) {
  std::string s = toStd(env, text);
  int serial = engine()->teach(s.c_str());
  writeSnapshot();
  return (jint)serial;
}

JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeRecall(JNIEnv* env, jobject, jstring text) {
  std::string s = toStd(env, text);
  int ppm = engine()->recall(s.c_str());
  writeSnapshot();
  return (jint)ppm;
}

JNIEXPORT jstring JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeMemoryLabel(JNIEnv* env, jobject, jint i) {
  const char* label = engine()->memoryLabel((int)i);
  return env->NewStringUTF(label);
}

JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeLastRecallSerial(JNIEnv*, jobject) {
  return (jint)engine()->lastRecallSerial();
}

JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeLastSnnPpm(JNIEnv*, jobject) {
  return (jint)engine()->lastSnnPpm();
}

JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeLastHdcPpm(JNIEnv*, jobject) {
  return (jint)engine()->lastHdcPpm();
}

JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeWeight(JNIEnv*, jobject, jint pre, jint post) {
  if (pre < 0 || pre >= synapse::kL0 || post < 0 || post >= synapse::kL1) return 0;
  return (jint)engine()->weight((int)pre, (int)post);
}

JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeDroppedEvents(JNIEnv*, jobject) {
  return (jint)engine()->droppedEvents();
}

JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeDebugOverflow(JNIEnv*, jobject, jint events) {
  int dropped = engine()->debugOverflow((int)events);
  writeSnapshot();
  return (jint)dropped;
}

JNIEXPORT jlong JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeStateHash(JNIEnv*, jobject) {
  return (jlong)engine()->stateHash();
}

JNIEXPORT jstring JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeVersion(JNIEnv* env, jobject) {
  return env->NewStringUTF("Synapse core v0.8 (event-driven memory + HDC + reservoir)");
}

// Label of the slot the last HDC query/remember matched (WM or LTM).
JNIEXPORT jstring JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeHdcMatchLabel(JNIEnv* env, jobject) {
  return env->NewStringUTF(engine()->hdcMatchLabel());
}

JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeReinforce(JNIEnv* env, jobject, jint serial,
                                                            jstring cue) {
  const std::string s = toStd(env, cue);
  const int changed = engine()->reinforce(serial, s.c_str());
  writeSnapshot();
  return changed;
}

JNIEXPORT jboolean JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeForget(JNIEnv*, jobject, jint serial) {
  const bool gone = engine()->forget(serial);
  writeSnapshot();
  return gone ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jintArray JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeNetStats(JNIEnv* env, jobject) {
  const synapse::AssocNet& n = engine()->net();
  const jint v[9] = {n.count(),
                     synapse::kNetMemCap,
                     n.synapses(),
                     synapse::kNetSynCap,
                     n.inputs(),
                     synapse::kNetInputCap,
                     engine()->lastRecallEvents(),
                     n.thresholdPpm(),
                     n.forgotten()};
  return makeIntArray(env, v, 9);
}

// 1 = the reservoir step runs the real arm_neon.h body on this build/CPU.
JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeVectorPathNeon(JNIEnv*, jobject) {
  return (jint)synapse::reservoirVectorPathNeon();
}

// Stage A: which int8 dot body this build compiled — "neon-dotprod",
// "neon-vmull" or "scalar-fallback". Printed next to the reservoir kernel so
// the profiler shows what the phone is actually executing.
JNIEXPORT jstring JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeDotKernel(JNIEnv* env, jobject) {
  return env->NewStringUTF(synapse::accel::buildName());
}

// State persistence: the app writes these bytes to filesDir so a learned
// memory survives a process restart.
JNIEXPORT jbyteArray JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeSerialize(JNIEnv* env, jobject) {
  size_t n = engine()->serializedSize();
  jbyteArray arr = env->NewByteArray((jsize)n);
  if (!arr) return nullptr;
  static uint8_t scratch[synapse::kSerializedCap];
  if (n > sizeof(scratch)) return nullptr;
  size_t written = engine()->serialize(scratch, sizeof(scratch));
  if (written == 0) return nullptr;
  env->SetByteArrayRegion(arr, 0, (jsize)written, (const jbyte*)scratch);
  return arr;
}

JNIEXPORT jboolean JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeDeserialize(JNIEnv* env, jobject, jbyteArray data) {
  if (!data) return JNI_FALSE;
  jsize len = env->GetArrayLength(data);
  static uint8_t scratch[synapse::kSerializedCap];
  if (len <= 0 || (size_t)len > sizeof(scratch)) return JNI_FALSE;
  env->GetByteArrayRegion(data, 0, len, (jbyte*)scratch);
  bool ok = engine()->deserialize(scratch, (size_t)len);
  writeSnapshot();
  return ok ? JNI_TRUE : JNI_FALSE;
}

// Runs the whole Kaya gate suite on fresh internal engines and returns it as
// ints: [pass, reproRuns, reproIdentical, saturations, int32Errors,
//  int16Errors, steps, gaps, drops, ringWraps, overflowDropped, overflowBuffer,
//  recallBefore, recallAfter, recallAfterReload, recallUnrelated,
//  recallAblation, ltp, ltd, memoryCount,
//  hdcPass, hdcReproIdentical, hdcWmUsed, hdcLtmUsed, hdcPromotions,
//  hdcEvictions, hdcNoveltyOk, hdcConsolidateOk, hdcEvictOk, hdcPersistOk,
//  hdcAblationOk, hdcIntegrationOk, hdcBoundaryOk, hdcDotParityOk, hdcArenaOk,
//  hdcCorruptOk,
//  --- Stage 2: LSM reservoir
//  resPass, resReproIdentical, resParityOk, resVectorPathNeon, resSteps,
//  resMeanRatePpm, resMinRatePpm, resMaxRatePpm, resSilentWindows, resDropped,
//  resSaturations, resOrderSeparated, resOrderPairs, resRhoPpm, resRhoVerifyPpm,
//  resEiRatioQ8, resDaleOk, resBufferIsolationOk, resStage1Intact, resTelemetryOk,
//  resArenaBytes]
JNIEXPORT jintArray JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeRunGate(JNIEnv* env, jobject) {
  synapse::GateReport g = synapse::runQaGate(synapse::kSeedDefault);
  jint v[57] = {g.pass,
                g.reproRuns,
                g.reproIdentical,
                g.reproSaturations,
                g.reproInt32Errors,
                g.reproInt16Errors,
                g.stepsRun,
                g.stepGaps,
                g.droppedEvents,
                g.ringWraps,
                g.overflowDropped,
                g.overflowBuffer,
                g.recallBefore,
                g.recallAfter,
                g.recallAfterReload,
                g.recallUnrelated,
                g.recallAblation,
                clampJint(g.ltp),
                clampJint(g.ltd),
                g.memoryCount,
                g.hdcPass,
                g.hdcReproIdentical,
                g.hdcWmUsed,
                g.hdcLtmUsed,
                g.hdcPromotions,
                g.hdcEvictions,
                g.hdcNoveltyOk,
                g.hdcConsolidateOk,
                g.hdcEvictOk,
                g.hdcPersistOk,
                g.hdcAblationOk,
                g.hdcIntegrationOk,
                g.hdcBoundaryOk,
                g.hdcDotParityOk,
                g.hdcArenaOk,
                g.hdcCorruptOk,
                g.resPass,
                g.resReproIdentical,
                g.resParityOk,
                g.resVectorPathNeon,
                g.resSteps,
                g.resMeanRatePpm,
                g.resMinRatePpm,
                g.resMaxRatePpm,
                g.resSilentWindows,
                g.resDropped,
                g.resSaturations,
                g.resOrderSeparated,
                g.resOrderPairs,
                g.resRhoPpm,
                g.resRhoVerifyPpm,
                g.resEiRatioQ8,
                g.resDaleOk,
                g.resBufferIsolationOk,
                g.resStage1Intact,
                g.resTelemetryOk,
                g.resArenaBytes};
  return makeIntArray(env, v, 57);
}

// Neuron Tap Inspector: the strongest incoming synapses of one neuron.
// Fills (pre, w, dW-flag) triples sorted by |w| descending; returns the count.
JNIEXPORT jint JNICALL
Java_com_corejbh_synapse_core_SynapseNative_nativeTopIncoming(JNIEnv* env, jobject, jint neuronId,
                                                              jintArray outPre, jintArray outW) {
  int id = (int)neuronId;
  if (id < synapse::kL1Index || id >= synapse::kNeurons) return 0;
  int post = id - synapse::kL1Index;
  int n = 0;
  jint pres[64];
  jint ws[64];
  for (int pre = 0; pre < synapse::kL0; ++pre) {
    int w = engine()->weight(pre, post);
    int abs = w < 0 ? -w : w;
    // insertion into a small top-8 list
    int pos = n;
    while (pos > 0 && ws[pos - 1] < abs) --pos;
    if (pos >= 8) continue;
    int limit = n < 8 ? n : 7;
    for (int k = limit; k > pos; --k) {
      pres[k] = pres[k - 1];
      ws[k] = ws[k - 1];
    }
    pres[pos] = pre;
    ws[pos] = abs;
    if (n < 8) ++n;
  }
  if (outPre && outW) {
    env->SetIntArrayRegion(outPre, 0, n, pres);
    env->SetIntArrayRegion(outW, 0, n, ws);
  }
  return (jint)n;
}

}  // extern "C"
