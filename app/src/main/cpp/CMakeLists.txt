cmake_minimum_required(VERSION 3.22.1)
project(synapse LANGUAGES CXX)

# The same C++17 sources build here, on the NDK, and in the standalone C++17 gate
# test (native-tests/snn_qa_gate_test.cpp). snn_core.cpp has no JNI or Android
# dependency on purpose: Kaya's gates must be runnable with plain g++.
add_library(synapse SHARED
        snn_core.cpp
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
