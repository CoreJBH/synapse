// Synapse Stage A — one int8 dot product, three bodies, one exact answer.
//
// Every place the core multiplies two int8 vectors (HDC similarity search, the
// SNN's 1024 -> 160 stimulus projection) goes through accel::dotI8(), so a CPU
// with NEON dot-product instructions, a plain NEON core, and a host without
// NEON all run the same contract:
//
//   |sum| <= n * 127 * 127  (n = 1024 -> 16.5e6, far under INT32_MAX)
//   integer addition is associative, so no grouping of the partial sums can
//   change the int32 result. The bodies differ only in how they group.
//
//   Kernel::Scalar  one accumulator, strictly in order      (reference)
//   Kernel::Vector  the build's SIMD body                   (NEON / pairwise)
//   Kernel::Auto    Vector on every build (the shipped path)
//
// The gate binary (native-tests/accel_gate_test.cpp) forces each body on the
// same inputs and requires bit-identical results, then runs a whole Engine
// script under both and requires the same state hash, the same HDC arena hash
// and the same SNN/HDC/reservoir weights.
//
// The forced kernel is a test-only switch: the JVM app never calls
// setForcedKernel(), so the phone always runs Auto.

#pragma once

#include <cstdint>
#include <cstddef>

namespace synapse {
namespace accel {

// ------------------------------------------------------------------ builds
// Which body this translation unit compiled. Chosen at compile time from the
// target's instruction set, reported so Brain/Lab can print the truth.
enum class Build : int {
  ScalarFallback = 0,  // no NEON: the compiler vectorises the plain loop itself
  NeonVmull = 1,       // arm_neon.h: vmull_s8 + vpadalq_s16 (ARMv7 NEON, ARMv8.0)
  NeonDotProd = 2,     // arm_neon.h: vdotq_s32 (__ARM_FEATURE_DOTPROD, ARMv8.2+)
};

Build build();
const char* buildName(Build b);
/** Short name of the body this build runs: "neon-dotprod" / "neon-vmull" / "scalar-fallback". */
const char* buildName();

// ------------------------------------------------------------------ kernels
enum class Kernel : int {
  Auto = 0,    // the build's body (what the app uses)
  Scalar = 1,  // strict in-order reference
  Vector = 2,  // the SIMD body explicitly
};

/** The body dotI8() would run with the current override ("Auto" -> build()). */
Build activeBuild();
const char* kernelName(Kernel k);

// Test-only override. Returns the previous setting so a gate can restore it.
Kernel setForcedKernel(Kernel k);
Kernel forcedKernel();

// ------------------------------------------------------------------- kernel
// Exact int8 dot product over n elements. Same int32 for every kernel.
int32_t dotI8(const int8_t* a, const int8_t* b, int n);

// The two bodies, callable directly (the gate compares them lane by lane).
int32_t dotI8Scalar(const int8_t* a, const int8_t* b, int n);
int32_t dotI8Vector(const int8_t* a, const int8_t* b, int n);

}  // namespace accel
}  // namespace synapse
