cmake_minimum_required(VERSION 4.1.2)
project(nve LANGUAGES CXX)

add_library(nve SHARED
    bridge.cpp
    archive_io.cpp
    rpf7.cpp
    ng.cpp
    ng_jni.cpp
    oiv.cpp
    oiv_jni.cpp
    compatibility.cpp
    compat_jni.cpp
    pipeline.cpp
    pipeline_jni.cpp
)

set_target_properties(nve PROPERTIES
    CXX_STANDARD 23
    CXX_STANDARD_REQUIRED YES
    CXX_EXTENSIONS NO
    CXX_VISIBILITY_PRESET hidden
)
target_compile_definitions(nve PRIVATE _FILE_OFFSET_BITS=64)
target_compile_options(nve PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(nve PRIVATE z)

# NVE full LTO. AGP selects Release explicitly even with RelWithDebInfo.
option(NVE_STRIP_RELEASE "Strip the Release ELF after linking" OFF)
if(ANDROID)
    set_property(TARGET nve PROPERTY INTERPROCEDURAL_OPTIMIZATION FALSE)
    target_compile_options(nve PRIVATE -O3 -flto=full -g)
    target_link_options(nve PRIVATE -O3 -flto=full -g)
    if(NVE_STRIP_RELEASE)
        if(NOT CMAKE_STRIP)
            message(FATAL_ERROR "Missing NDK strip tool")
        endif()
        add_custom_command(TARGET nve POST_BUILD
            COMMAND "${CMAKE_COMMAND}" -E make_directory "${CMAKE_CURRENT_BINARY_DIR}/symbols"
            COMMAND "${CMAKE_COMMAND}" -E copy "$<TARGET_FILE:nve>"
                    "${CMAKE_CURRENT_BINARY_DIR}/symbols/libnve.so.unstripped"
            COMMAND "${CMAKE_STRIP}" --strip-unneeded "$<TARGET_FILE:nve>"
            COMMENT "Saving symbols and stripping Release libnve.so"
            VERBATIM)
    endif()
endif()
