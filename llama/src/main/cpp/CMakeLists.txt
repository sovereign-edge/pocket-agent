cmake_minimum_required(VERSION 3.31.6)

project("pocketllama" VERSION 1.0.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED true)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED true)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_SYSTEM_ARCH "ARM")
    set(GGML_CPU_KLEIDIAI ON)
    # llama.cpp's own Android release build leaves OpenMP off; it also avoids a runtime dependency under hardened_malloc.
    set(GGML_OPENMP OFF)
else()
    message(FATAL_ERROR "Pocket Agent's on-device engine targets arm64-v8a only (got ${ANDROID_ABI})")
endif()

set(LLAMA_SRC ${CMAKE_CURRENT_LIST_DIR}/llama.cpp)
add_subdirectory(${LLAMA_SRC} build-llama)

add_library(pocketllama SHARED pocketllama.cpp)

target_include_directories(pocketllama PRIVATE
        ${LLAMA_SRC}/common
        ${LLAMA_SRC}/include
        ${LLAMA_SRC}/ggml/include
        ${LLAMA_SRC}/vendor)

target_link_libraries(pocketllama
        llama
        llama-common
        android
        log)
