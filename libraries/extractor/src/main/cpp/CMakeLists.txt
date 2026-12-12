cmake_minimum_required(VERSION 3.18.1)
project("dovi_jni")

add_library(dovi SHARED IMPORTED)
set_target_properties(dovi PROPERTIES
        IMPORTED_LOCATION "${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libdovi.so"
        IMPORTED_NO_SONAME TRUE
)

add_library(dovi_jni SHARED dovi_jni.c)
find_library(log-lib log)
target_include_directories(dovi_jni PRIVATE "${CMAKE_SOURCE_DIR}")
target_link_options(dovi_jni PRIVATE "-Wl,-z,max-page-size=16384")
target_link_libraries(dovi_jni ${log-lib} dovi)