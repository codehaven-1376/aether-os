cmake_minimum_required(VERSION 3.22.1)

project(aether_native)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Existing tiny helpers: every ABI, no dependencies.
add_library(aether_native SHARED aether_native.cpp)
find_library(log-lib log)
target_link_libraries(aether_native ${log-lib})

# Local VLM (SmolVLM via llama.cpp + libmtmd): arm64-v8a + x86_64 only.
# armeabi-v7a gets no aether_vlm.so; VlmBridge guards loading and the
# judge honestly reports the model unavailable there.
if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    include(FetchContent)

    # Pinned llama.cpp release. Verified 2026-12-30: tag b6500 exists and
    # tools/mtmd/mtmd.h there is the C API used by aether_vlm.cpp
    # (mtmd_init_from_file / mtmd_bitmap_init / mtmd_tokenize /
    # mtmd_helper_eval_chunks).
    set(LLAMA_CPP_TAG "b6500")

    set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)

    FetchContent_Declare(llama_cpp
        GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
        GIT_TAG ${LLAMA_CPP_TAG}
        GIT_SHALLOW TRUE)
    FetchContent_MakeAvailable(llama_cpp)

    # Compile libmtmd sources directly instead of add_subdirectory(tools/mtmd):
    # that CMakeLists also declares CLI executables (llama-mtmd-cli linking
    # the common lib we deliberately do not build), which would break the
    # Android build. Same sources, same headers, no executables.
    add_library(aether_vlm SHARED
        aether_vlm.cpp
        ${llama_cpp_SOURCE_DIR}/tools/mtmd/mtmd.cpp
        ${llama_cpp_SOURCE_DIR}/tools/mtmd/mtmd-audio.cpp
        ${llama_cpp_SOURCE_DIR}/tools/mtmd/clip.cpp
        ${llama_cpp_SOURCE_DIR}/tools/mtmd/mtmd-helper.cpp)

    target_include_directories(aether_vlm PRIVATE
        ${llama_cpp_SOURCE_DIR}/include
        ${llama_cpp_SOURCE_DIR}/ggml/include
        ${llama_cpp_SOURCE_DIR}/tools/mtmd
        ${llama_cpp_SOURCE_DIR}/vendor)

    target_compile_options(aether_vlm PRIVATE -Wno-cast-qual)

    # llama target links ggml; both static, folded into libaether_vlm.so.
    target_link_libraries(aether_vlm llama ${log-lib})
endif()
