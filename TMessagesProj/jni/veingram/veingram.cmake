# libveingram_js: the plugin JavaScript runtime. Loaded only by the isolated plugin process (VeingramPluginService).
# Included from jni/CMakeLists.txt; the host test (test/CMakeLists.txt) includes it too, and adds the JDK's jni.h.
set(VEINGRAM_DIR ${CMAKE_CURRENT_LIST_DIR})
set(VEINGRAM_QJS ${VEINGRAM_DIR}/quickjs)

if (NOT EXISTS ${VEINGRAM_QJS}/quickjs.c)
    message(FATAL_ERROR "veingram: the quickjs submodule is missing (git submodule update --init TMessagesProj/jni/veingram/quickjs)")
endif ()

add_library(veingram_js SHARED
        ${VEINGRAM_DIR}/vg_runtime.c
        ${VEINGRAM_DIR}/vg_jni.cpp
        ${VEINGRAM_QJS}/quickjs.c
        ${VEINGRAM_QJS}/dtoa.c
        ${VEINGRAM_QJS}/libregexp.c
        ${VEINGRAM_QJS}/libunicode.c)

target_include_directories(veingram_js PRIVATE ${VEINGRAM_DIR} ${VEINGRAM_QJS})
target_compile_definitions(veingram_js PRIVATE _GNU_SOURCE)
target_compile_options(veingram_js PRIVATE -O2 -fvisibility=hidden -w)
set_target_properties(veingram_js PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON CXX_STANDARD 17)
target_link_libraries(veingram_js m)
