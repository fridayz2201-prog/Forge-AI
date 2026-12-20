cmake_minimum_required(VERSION 3.22.1)
project(llama_bridge LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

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
    add_subdirectory("${LLAMA_CPP_DIR}" "${CMAKE_BINARY_DIR}/llama_cpp_build")

    target_compile_definitions(llama_bridge PRIVATE FORGE_HAS_LLAMA_CPP=1)
    target_include_directories(llama_bridge PRIVATE "${LLAMA_CPP_DIR}/include" "${LLAMA_CPP_DIR}/ggml/include")
    target_link_libraries(llama_bridge llama)
else()
    message(WARNING "FORGE AI: third_party/llama.cpp not found. Building bridge with backend marked unavailable (no fake output).")
    target_compile_definitions(llama_bridge PRIVATE FORGE_HAS_LLAMA_CPP=0)
endif()
