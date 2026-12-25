# Synapse's llama.cpp engine: one shared library with the JNI bridge, libllama and a
# static ggml. Built once per kind of processor by ../CMakeLists.txt.
#
# teacher_prompt.cpp and teacher_logprob.cpp have no llama dependency, so
# native-tests/ compiles the same files on the host.
cmake_minimum_required(VERSION 3.22)
project(synapse_llama C CXX)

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
# The -march for ggml's kernels, empty for the armv8-a baseline, and the suffix of the
# library's name. Only the kernels are compiled for it: the bridge and libllama stay at
# the baseline.
set(SYNAPSE_ARM_ARCH "" CACHE STRING "-march for the ggml CPU kernels")
set(SYNAPSE_ENGINE_SUFFIX "" CACHE STRING "suffix of the library name")
set(GGML_CPU_ARM_ARCH "${SYNAPSE_ARM_ARCH}" CACHE STRING "" FORCE)

add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../llama ${CMAKE_CURRENT_BINARY_DIR}/llama)

add_library(synapse_llama SHARED
        llama_jni.cpp
        ../teacher_prompt.cpp
        ../teacher_logprob.cpp)
set_target_properties(synapse_llama PROPERTIES
        OUTPUT_NAME "synapse_llama${SYNAPSE_ENGINE_SUFFIX}")
target_include_directories(synapse_llama PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/..)

target_compile_features(synapse_llama PRIVATE cxx_std_17)
target_compile_options(synapse_llama PRIVATE -O2 -ffp-contract=off)
target_link_libraries(synapse_llama PRIVATE llama ggml android log)
target_link_options(synapse_llama PRIVATE
        -Wl,--exclude-libs,ALL
        -Wl,-Bsymbolic
        -Wl,--gc-sections
        -Wl,--no-undefined)
