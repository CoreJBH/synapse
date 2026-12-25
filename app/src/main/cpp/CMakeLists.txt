cmake_minimum_required(VERSION 3.22.1)
project(synapse LANGUAGES C CXX)

# The same C++17 sources build here, on the NDK, and in the standalone C++17 gate
# test (native-tests/snn_qa_gate_test.cpp). snn_core.cpp has no JNI or Android
# dependency on purpose: Kaya's gates must be runnable with plain g++.
add_library(synapse SHARED
        snn_core.cpp
        assoc_net.cpp
        hdc_memory.cpp
        reservoir.cpp
        accel.cpp
        jni_bridge.cpp)

target_compile_features(synapse PRIVATE cxx_std_17)
target_compile_options(synapse PRIVATE
        -Wall -Wextra -Wno-unused-parameter
        -O2
        -ffp-contract=off)

find_library(log-lib log)
target_link_libraries(synapse ${log-lib})

# Stage A note: accel.cpp picks its int8 dot body at compile time —
#   __ARM_FEATURE_DOTPROD -> vdotq_s32  (only when a toolchain enables it)
#   __ARM_NEON            -> vmull_s8 + vpadalq_s16  (the NDK's armv8-a default)
#   otherwise             -> the scalar reduction loop (x86 ABIs, host gate)
# We deliberately do NOT raise -march for arm64-v8a: an armv8.2 instruction in
# the default ABI would crash on the armv8.0 phones this app still supports.
# Lab/Brain print which body was compiled via nativeDotKernel().

# ---------------------------------------------------------------------------
# Stage B follow-up — the on-device teacher engine (Qwen 0.5B through llama.cpp).
#
# `llama/` is Coradian's vendored llama.cpp v1.1.1 tree, reused as-is (same
# version, same build switches, same CPU-only policy: no Vulkan, no OpenCL, no
# GPU device registered, ggml linked statically with every static symbol hidden
# so the engine cannot interpose on the SNN core's own library).
#
# It builds as its own shared library, `libsynapse_llama.so`:
#
#   * the SNN core stays free of a 40 MB third-party tree — `libsynapse.so`
#     links only `log`, exactly as before;
#   * a phone without a model never loads this library at all (Kotlin catches
#     the UnsatisfiedLinkError and stays on the rule-based teacher);
#   * the JNI surface is one class, `com.corejbh.synapse.teacher.NativeLlama`.
#
# `teacher_prompt.cpp` has no llama dependency, so the same prompt builder and
# JSON extractor are compiled into native-tests/teacher_prompt_test.cpp on the
# host. `teacher_logprob.cpp` is the same trick for the measurement side (v0.6.4):
# the token classifier and the post-mask log-probability are pure C++17, so
# native-tests/teacher_logprob_gate_test.cpp runs exactly what the phone runs.
# ---------------------------------------------------------------------------
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)

# llama.cpp build switches (identical to Coradian's llama-jni/CMakeLists.txt):
# everything that is not the inference core is off. Android has no OpenMP, and
# GGML_VULKAN is forced OFF rather than left at its default because a build
# directory configured by an older Coradian release still carries
# `GGML_VULKAN:BOOL=ON` in its CMake cache.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_ALL_WARNINGS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_BLAS OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE OFF CACHE BOOL "" FORCE)
set(GGML_ALL_WARNINGS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
# No -march=fancy: an APK installs on every arm64 device from Android 8 up, and
# a dotprod/i8mm kernel would fault on the older cores.
set(GGML_CPU_ARM_ARCH "" CACHE STRING "" FORCE)

add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/llama ${CMAKE_CURRENT_BINARY_DIR}/llama)

add_library(synapse_llama SHARED
        llama_jni.cpp
        teacher_prompt.cpp
        teacher_logprob.cpp)

target_compile_features(synapse_llama PRIVATE cxx_std_17)
target_compile_options(synapse_llama PRIVATE -O2 -ffp-contract=off)
target_link_libraries(synapse_llama PRIVATE llama ggml android log)
target_link_options(synapse_llama PRIVATE
        -Wl,--exclude-libs,ALL
        -Wl,-Bsymbolic
        -Wl,--gc-sections
        -Wl,--no-undefined)
