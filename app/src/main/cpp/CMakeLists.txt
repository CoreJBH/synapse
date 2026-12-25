cmake_minimum_required(VERSION 3.22.1)
project(synapse LANGUAGES C CXX)

include(ExternalProject)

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
target_link_libraries(synapse PRIVATE ${log-lib})

# Stage A note: accel.cpp picks its int8 dot body at compile time —
#   __ARM_FEATURE_DOTPROD -> vdotq_s32  (only when a toolchain enables it)
#   __ARM_NEON            -> vmull_s8 + vpadalq_s16  (the NDK's armv8-a default)
#   otherwise             -> the scalar reduction loop (x86 ABIs, host gate)
# We deliberately do NOT raise -march for arm64-v8a: an armv8.2 instruction in
# the default ABI would crash on the armv8.0 phones this app still supports.
# Lab/Brain print which body was compiled via nativeDotKernel().

# ---------------------------------------------------------------------------
# The on-device model engine (llama.cpp v1.1.1, the tree Coradian uses too).
#
# It is a CMake project of its own, llama-jni/, built three times, once for each kind
# of phone processor. Only ggml's kernels differ, and they are most of the speed and
# most of the heat: the dot-product and matrix instructions do in one step what the
# baseline does in many. CpuProfile.kt picks the build at run time and must name the
# same libraries and the same instructions.
#
#   libsynapse_llama.so          every arm64 phone from Android 8 up
#   libsynapse_llama_dotprod.so  ARMv8.2 with dot products, about 2018 and later
#   libsynapse_llama_i8mm.so     adds 8-bit matrix products and fp16, about 2022 and
#                                later (Snapdragon 8 Gen 1, Exynos 2200 onwards)
#
# A phone without a model loads none of them.
# ---------------------------------------------------------------------------
if (NOT CMAKE_LIBRARY_OUTPUT_DIRECTORY)
    set(CMAKE_LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/out")
endif()
file(MAKE_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")

set(_engine_args
    -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}
    -DCMAKE_BUILD_TYPE=${CMAKE_BUILD_TYPE}
    -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM}
    -DCMAKE_LIBRARY_OUTPUT_DIRECTORY=${CMAKE_LIBRARY_OUTPUT_DIRECTORY}
)
foreach (var ANDROID_ABI ANDROID_PLATFORM ANDROID_NDK ANDROID_STL)
    if (${var})
        list(APPEND _engine_args -D${var}=${${var}})
    endif()
endforeach()

function(synapse_add_llama suffix arch)
    ExternalProject_Add(synapse_llama${suffix}_engine
        PREFIX "${CMAKE_CURRENT_BINARY_DIR}/llama${suffix}-engine"
        SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama-jni"
        BINARY_DIR "${CMAKE_CURRENT_BINARY_DIR}/llama${suffix}-engine/build"
        CMAKE_GENERATOR Ninja
        CMAKE_ARGS ${_engine_args}
            -DSYNAPSE_ARM_ARCH=${arch}
            -DSYNAPSE_ENGINE_SUFFIX=${suffix}
        BUILD_COMMAND ${CMAKE_COMMAND} --build <BINARY_DIR> --target synapse_llama -- -j2
        BUILD_BYPRODUCTS "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/libsynapse_llama${suffix}.so"
        INSTALL_COMMAND ""
        UPDATE_COMMAND ""
        # Re-enter the inner build each time; Ninja there rebuilds only what changed.
        # Without it an edit under llama/ would package the previous engine.
        BUILD_ALWAYS ON
    )
    # The packaging step picks up libraries it knows as targets, not every file in the
    # output folder.
    add_library(synapse_llama${suffix} SHARED IMPORTED GLOBAL)
    set_target_properties(synapse_llama${suffix} PROPERTIES
        IMPORTED_LOCATION "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/libsynapse_llama${suffix}.so")
endfunction()

synapse_add_llama("" "")
synapse_add_llama("_dotprod" "armv8.2-a+dotprod")
synapse_add_llama("_i8mm" "armv8.2-a+dotprod+i8mm+fp16")

# libsynapse.so calls none of the engines. Naming them here only makes them part of
# this build, and --as-needed keeps them out of its dependency list: all three export
# the same names, so a phone must load exactly one.
target_link_options(synapse PRIVATE -Wl,--as-needed)
target_link_libraries(synapse PRIVATE synapse_llama synapse_llama_dotprod synapse_llama_i8mm)
add_dependencies(synapse
    synapse_llama_engine synapse_llama_dotprod_engine synapse_llama_i8mm_engine)
