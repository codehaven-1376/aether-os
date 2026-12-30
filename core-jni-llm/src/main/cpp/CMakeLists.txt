cmake_minimum_required(VERSION 3.22.1)

project(aether_native)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(aether_native SHARED aether_native.cpp)

find_library(log-lib log)

target_link_libraries(aether_native ${log-lib})
