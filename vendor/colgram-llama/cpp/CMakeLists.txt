cmake_minimum_required(VERSION 3.22.1)
project(colgram_nexus VERSION 59.0.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 100% Pure-NEXUS v59.0 FRONTIER Native Inference Engine (ZERO llama.cpp / ggml / mtmd dependencies!)
set(NEXUS_CORE_SOURCES
    nexus/nexus_guard.cpp
    nexus/nexus_nexter.cpp
    nexus/nexus_kv_kernels.cpp
    nexus/nexus_quant_kernels.cpp
    nexus/nexus_xplane.cpp
    nexus/nexus_sam.cpp
    nexus/nexus_vision.cpp
    nexus/nexus_gemm_ext.cpp
    nexus/nexus_bpe_tokenizer.cpp
    nexus/nexus_qwen3vl_vision.cpp
    nexus/nexus_engine.cpp
)

set(NEXUS_ARM64_I8MM_ENABLED OFF)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set_source_files_properties(nexus/nexus_quant_i8mm.cpp PROPERTIES
        COMPILE_OPTIONS "-O3;-DNDEBUG;-march=armv8.2-a+dotprod+fp16+i8mm;-ffunction-sections;-fdata-sections"
        COMPILE_DEFINITIONS "NEXUS_ENABLE_I8MM_KERNELS=1;NEXUS_BUILD_DLL"
    )
    list(APPEND NEXUS_CORE_SOURCES nexus/nexus_quant_i8mm.cpp)
    set(NEXUS_ARM64_I8MM_ENABLED ON)
endif()

add_library(nexus_core STATIC ${NEXUS_CORE_SOURCES})

target_include_directories(nexus_core PUBLIC
    "${CMAKE_CURRENT_SOURCE_DIR}/nexus"
)

target_compile_features(nexus_core PUBLIC cxx_std_20)
target_compile_definitions(nexus_core PRIVATE NEXUS_BUILD_DLL)
if(NEXUS_ARM64_I8MM_ENABLED)
    target_compile_definitions(nexus_core PRIVATE NEXUS_ENABLE_I8MM_KERNELS=1)
endif()
set_target_properties(nexus_core PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(colgram_llama SHARED
    colgram_llama_jni.cpp
)

target_compile_features(colgram_llama PRIVATE cxx_std_20)
target_include_directories(colgram_llama PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/nexus"
)

target_link_libraries(colgram_llama PRIVATE
    nexus_core
    android
    log
)

target_link_options(colgram_llama PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    # Compile base TUs with -march=armv8-a to prevent SIGILL on ARMv8.0/8.1 devices;
    # dotprod/fp16/i8mm stay strictly behind runtime HWCAP_ASIMDDP / HWCAP2_I8MM checks.
    set(NEXUS_ARCH_FLAGS -O3 -DNDEBUG -march=armv8-a -ffunction-sections -fdata-sections)
    target_compile_options(nexus_core PRIVATE ${NEXUS_ARCH_FLAGS})
    target_compile_options(colgram_llama PRIVATE ${NEXUS_ARCH_FLAGS})
elseif(ANDROID_ABI STREQUAL "x86_64")
    # Compile base TUs with -msse4.2 to prevent SIGILL on non-AVX2 x86_64 emulators/CPUs.
    set(NEXUS_ARCH_FLAGS -O3 -DNDEBUG -msse4.2 -ffunction-sections -fdata-sections)
    target_compile_options(nexus_core PRIVATE ${NEXUS_ARCH_FLAGS})
    target_compile_options(colgram_llama PRIVATE ${NEXUS_ARCH_FLAGS})
else()
    target_compile_options(nexus_core PRIVATE -O3 -DNDEBUG -ffunction-sections -fdata-sections)
    target_compile_options(colgram_llama PRIVATE -O3 -DNDEBUG -ffunction-sections -fdata-sections)
endif()
