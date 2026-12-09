# Builds libveingram_js for the host (not Android) so that the JVM tests can load it. See run_jni.sh.
cmake_minimum_required(VERSION 3.16)
project(veingram_host_test C CXX)
find_package(JNI REQUIRED)
include(${CMAKE_CURRENT_LIST_DIR}/../veingram.cmake)
target_include_directories(veingram_js PRIVATE ${JNI_INCLUDE_DIRS})
