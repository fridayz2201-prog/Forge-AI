cmake_minimum_required(VERSION 3.22.1)
project(llama_bridge LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Force Release optimizations even for Debug APK builds.
# Without this, ggml's C quantization kernels compile at -O0 (~100-200x slower).
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O3 -DNDEBUG -funroll-loops -fomit-frame-pointer")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3 -DNDEBUG -funroll-loops -fomit-frame-pointer")
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -march=armv8.2-a+dotprod+fp16")
    set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -march=armv8.2-a+dotprod+fp16")
endif()

# Optional real llama.cpp integration if cloned into <repo>/third_party/llama.cpp
set(LLAMA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp")

add_library(llama_bridge SHARED llama_bridge.cpp)

find_library(log-lib log)
target_link_libraries(llama_bridge ${log-lib})

if(EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(STATUS "FORGE AI: Linking llama.cpp from ${LLAMA_CPP_DIR}")
    set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
    set(GGML_CPU_REPACK ON CACHE BOOL "" FORCE)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
    endif()
    add_subdirectory("${LLAMA_CPP_DIR}" "${CMAKE_BINARY_DIR}/llama_cpp_build")

    target_compile_definitions(llama_bridge PRIVATE FORGE_HAS_LLAMA_CPP=1)
    target_include_directories(llama_bridge PRIVATE "${LLAMA_CPP_DIR}/include" "${LLAMA_CPP_DIR}/ggml/include")
    target_link_libraries(llama_bridge llama)
else()
    message(WARNING "FORGE AI: third_party/llama.cpp not found. Building bridge with backend marked unavailable.")
    target_compile_definitions(llama_bridge PRIVATE FORGE_HAS_LLAMA_CPP=0)
endif()
