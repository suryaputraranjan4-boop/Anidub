cmake_minimum_required(VERSION 3.22.1)
project(voxcpm2_android_jni C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Build static internal libraries and link them into a single clean libvoxcpm2_jni.so
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

# Enable ONLY llama + ggml + llama-common; skip unrelated omni vision/mtmd/server/CLI tools
set(LLAMA_BUILD_COMMON   ON  CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_UI       OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL        OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL           OFF CACHE BOOL "" FORCE)
set(LLAMA_ALL_WARNINGS   OFF CACHE BOOL "" FORCE)
set(LLAMA_FATAL_WARNINGS OFF CACHE BOOL "" FORCE)

# Deterministic offline Android arm64-v8a CPU backend (pthreads, no external libomp.so or FetchContent)
set(GGML_NATIVE          OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP          OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE       ON  CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI    OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE          OFF CACHE BOOL "" FORCE)
set(GGML_CUDA            OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN          OFF CACHE BOOL "" FORCE)
set(GGML_METAL           OFF CACHE BOOL "" FORCE)

set(LLAMA_OMNI_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp-omni")
set(VOXCPM2_DIR    "${LLAMA_OMNI_DIR}/tools/omni/voxcpm2")

add_subdirectory("${LLAMA_OMNI_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/llama_omni_build" EXCLUDE_FROM_ALL)

# VoxCPM2 MiniCPMLM wrapper
add_library(voxcpm2_llm STATIC
    "${VOXCPM2_DIR}/voxcpm2_llm.cpp"
    "${VOXCPM2_DIR}/voxcpm2_llm.h"
)
target_link_libraries(voxcpm2_llm PUBLIC llama llama-common)
target_include_directories(voxcpm2_llm PUBLIC
    "${LLAMA_OMNI_DIR}/tools/omni"
    "${VOXCPM2_DIR}"
)
target_include_directories(voxcpm2_llm PRIVATE "${LLAMA_OMNI_DIR}")
target_compile_features(voxcpm2_llm PRIVATE cxx_std_17)

# VoxCPM2 FSQ module
add_library(voxcpm2_fsq STATIC
    "${VOXCPM2_DIR}/voxcpm2_fsq.cpp"
    "${VOXCPM2_DIR}/voxcpm2_fsq.h"
)
target_link_libraries(voxcpm2_fsq PUBLIC ggml llama-common)
target_include_directories(voxcpm2_fsq PUBLIC
    "${LLAMA_OMNI_DIR}/tools/omni"
    "${VOXCPM2_DIR}"
)
target_include_directories(voxcpm2_fsq PRIVATE "${LLAMA_OMNI_DIR}")
target_compile_features(voxcpm2_fsq PRIVATE cxx_std_17)

# VoxCPM2 acoustic modules (LocEnc / LocDiT / CFM / AudioVAE V2)
add_library(voxcpm2_acoustic STATIC
    "${VOXCPM2_DIR}/voxcpm2_transformer.cpp"
    "${VOXCPM2_DIR}/voxcpm2_transformer.h"
    "${VOXCPM2_DIR}/voxcpm2_localenc.cpp"
    "${VOXCPM2_DIR}/voxcpm2_localenc.h"
    "${VOXCPM2_DIR}/voxcpm2_locdit.cpp"
    "${VOXCPM2_DIR}/voxcpm2_locdit.h"
    "${VOXCPM2_DIR}/voxcpm2_cfm.cpp"
    "${VOXCPM2_DIR}/voxcpm2_cfm.h"
    "${VOXCPM2_DIR}/voxcpm2_components.cpp"
    "${VOXCPM2_DIR}/voxcpm2_components.h"
    "${VOXCPM2_DIR}/voxcpm2_audiovae.cpp"
    "${VOXCPM2_DIR}/voxcpm2_audiovae.h"
)
target_link_libraries(voxcpm2_acoustic PUBLIC ggml llama-common)
target_include_directories(voxcpm2_acoustic PUBLIC
    "${LLAMA_OMNI_DIR}/tools/omni"
    "${VOXCPM2_DIR}"
)
target_include_directories(voxcpm2_acoustic PRIVATE "${LLAMA_OMNI_DIR}")
target_compile_features(voxcpm2_acoustic PRIVATE cxx_std_17)

# VoxCPM2 integrated runtime
add_library(voxcpm2_runtime STATIC
    "${VOXCPM2_DIR}/voxcpm2_runtime.cpp"
    "${VOXCPM2_DIR}/voxcpm2_runtime.h"
)
target_link_libraries(voxcpm2_runtime PUBLIC voxcpm2_llm voxcpm2_fsq voxcpm2_acoustic llama ggml llama-common)
target_include_directories(voxcpm2_runtime PUBLIC
    "${LLAMA_OMNI_DIR}/tools/omni"
    "${VOXCPM2_DIR}"
)
target_include_directories(voxcpm2_runtime PRIVATE "${LLAMA_OMNI_DIR}")
target_compile_features(voxcpm2_runtime PRIVATE cxx_std_17)

# Android JNI shared library
add_library(voxcpm2_jni SHARED
    "${CMAKE_CURRENT_SOURCE_DIR}/voxcpm2_jni.cpp"
)
target_include_directories(voxcpm2_jni PRIVATE
    "${VOXCPM2_DIR}"
    "${LLAMA_OMNI_DIR}/include"
    "${LLAMA_OMNI_DIR}/ggml/include"
    "${LLAMA_OMNI_DIR}/common"
)
target_link_libraries(voxcpm2_jni PRIVATE
    voxcpm2_runtime
    llama
    llama-common
    ggml
    android
    log
)
target_compile_features(voxcpm2_jni PRIVATE cxx_std_17)
target_link_options(voxcpm2_jni PRIVATE "-Wl,-z,max-page-size=16384")
