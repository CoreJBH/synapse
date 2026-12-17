// Synapse Stage A — the int8 dot product bodies. See accel.h.

#include "accel.h"

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

namespace synapse {
namespace accel {
namespace {

// --------------------------------------------------------------- build tag
#if defined(__ARM_FEATURE_DOTPROD)
constexpr Build kBuild = Build::NeonDotProd;
#elif defined(__ARM_NEON) || defined(__ARM_NEON__)
constexpr Build kBuild = Build::NeonVmull;
#else
constexpr Build kBuild = Build::ScalarFallback;
#endif

// Test-only override; Auto by default. A plain int (not atomic) on purpose:
// the engines are single-threaded and the gate that flips it runs alone.
Kernel gForced = Kernel::Auto;

}  // namespace

Build build() { return kBuild; }

const char* buildName(Build b) {
  switch (b) {
    case Build::NeonDotProd:
      return "neon-dotprod";
    case Build::NeonVmull:
      return "neon-vmull";
    case Build::ScalarFallback:
      return "scalar-fallback";
  }
  return "scalar-fallback";
}

const char* buildName() { return buildName(kBuild); }

Kernel setForcedKernel(Kernel k) {
  const Kernel previous = gForced;
  gForced = k;
  return previous;
}

Kernel forcedKernel() { return gForced; }

Build activeBuild() { return kBuild; }

const char* kernelName(Kernel k) {
  switch (k) {
    case Kernel::Scalar:
      return "scalar";
    case Kernel::Vector:
      return buildName(kBuild);
    case Kernel::Auto:
      break;
  }
  return buildName(kBuild);
}

// ------------------------------------------------------------------ bodies
int32_t dotI8Scalar(const int8_t* a, const int8_t* b, int n) {
  // The reference: one accumulator, strictly in order. Written so the gate can
  // read it as the definition of the answer, with no compiler trickery that
  // could reorder the additions into a different (still exact) grouping.
  int32_t s = 0;
  for (int i = 0; i < n; ++i) s += (int32_t)a[i] * (int32_t)b[i];
  return s;
}

int32_t dotI8Vector(const int8_t* a, const int8_t* b, int n) {
#if defined(__ARM_FEATURE_DOTPROD)
  // ARMv8.2 dot product: vdotq_s32 adds four int8 products per int32 lane.
  // Max |lane| = 4 * 127 * 127 = 64,516; 64 lanes of 1024 dimensions ->
  // |sum| <= 16.5e6, exact in int32.
  int32x4_t acc = vdupq_n_s32(0);
  int i = 0;
  for (; i + 16 <= n; i += 16) {
    acc = vdotq_s32(acc, vld1q_s8(a + i), vld1q_s8(b + i));
  }
  int32x2_t pairSum = vadd_s32(vget_low_s32(acc), vget_high_s32(acc));
  int32_t s = vget_lane_s32(pairSum, 0) + vget_lane_s32(pairSum, 1);
  for (; i < n; ++i) s += (int32_t)a[i] * (int32_t)b[i];
  return s;
#elif defined(__ARM_NEON) || defined(__ARM_NEON__)
  // Plain NEON (ARMv7 NEON, ARMv8.0): widen to int16 products, then pair-add
  // into int32 lanes. Max |product| = 128 * 128 = 16,384 and a summed pair is
  // 32,768, both inside int32, so nothing saturates and nothing is lost.
  int32x4_t acc = vdupq_n_s32(0);
  int i = 0;
  for (; i + 16 <= n; i += 16) {
    const int8x16_t va = vld1q_s8(a + i);
    const int8x16_t vb = vld1q_s8(b + i);
    acc = vpadalq_s16(acc, vmull_s8(vget_low_s8(va), vget_low_s8(vb)));
    acc = vpadalq_s16(acc, vmull_s8(vget_high_s8(va), vget_high_s8(vb)));
  }
  // vadd_s32 / vget_lane keep this compiling for armv7 NEON as well as arm64.
  int32x2_t pairSum = vadd_s32(vget_low_s32(acc), vget_high_s32(acc));
  int32_t s = vget_lane_s32(pairSum, 0) + vget_lane_s32(pairSum, 1);
  for (; i < n; ++i) s += (int32_t)a[i] * (int32_t)b[i];
  return s;
#else
  // No NEON (the x86 host gate, and the x86 ABI of the app): the plain
  // reduction loop. The compiler vectorises it with whatever the host has, and
  // the result is exact for the same reason every other body is -- integer
  // addition is associative and no partial sum can leave int32.
  return dotI8Scalar(a, b, n);
#endif
}

int32_t dotI8(const int8_t* a, const int8_t* b, int n) {
  if (!a || !b || n <= 0) return 0;
  switch (gForced) {
    case Kernel::Scalar:
      return dotI8Scalar(a, b, n);
    case Kernel::Vector:
    case Kernel::Auto:
      break;
  }
  return dotI8Vector(a, b, n);
}

}  // namespace accel
}  // namespace synapse
