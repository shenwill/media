cmake_minimum_required(VERSION 3.18.1)
project("dovi_jni")

set(DOVI_LIB_PATH "${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libdovi.so")

if(NOT "${ANDROID_ABI}" STREQUAL "x86" AND EXISTS "${DOVI_LIB_PATH}")
    add_library(dovi SHARED IMPORTED)
    set_target_properties(dovi PROPERTIES
            IMPORTED_LOCATION "${DOVI_LIB_PATH}"
            IMPORTED_NO_SONAME TRUE
    )

    add_library(dovi_jni SHARED dovi_jni.c)
    find_library(log-lib log)
    target_include_directories(dovi_jni PRIVATE "${CMAKE_SOURCE_DIR}")
    target_link_options(dovi_jni PRIVATE "-Wl,-z,max-page-size=16384")
    target_link_libraries(dovi_jni ${log-lib} dovi)
else()
    message(STATUS "Skipping dovi_jni for ABI '${ANDROID_ABI}' (missing ${DOVI_LIB_PATH} or excluded)")
endif()