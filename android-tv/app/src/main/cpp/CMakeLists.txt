cmake_minimum_required(VERSION 3.21)
project(projectm_jni LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(PROJECTM_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/projectm/include")
set(PROJECTM_SO "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libprojectM-4.so")

add_library(projectm_jni SHARED projectm_jni.cpp)

if(EXISTS "${PROJECTM_SO}")
    message(STATUS "VinylViz: Linking libprojectM-4.so for ${ANDROID_ABI}")
    add_library(projectM-4 SHARED IMPORTED)
    set_target_properties(projectM-4 PROPERTIES IMPORTED_LOCATION "${PROJECTM_SO}")
    target_include_directories(projectm_jni PRIVATE "${PROJECTM_INCLUDE_DIR}")
    target_compile_definitions(projectm_jni PRIVATE HAVE_PROJECTM=1)
    target_link_libraries(projectm_jni
        projectM-4
        EGL
        GLESv3
        android
        log
    )
else()
    message(STATUS "VinylViz: libprojectM-4.so not present for ${ANDROID_ABI}; building without native projectM (run scripts/build-projectm-android.sh to enable)")
    target_compile_definitions(projectm_jni PRIVATE HAVE_PROJECTM=0)
    target_link_libraries(projectm_jni
        EGL
        GLESv3
        android
        log
    )
endif()

set(LIBAVS_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/libavs/include")
set(LIBAVS_SO "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libavs.so")

add_library(avs_jni SHARED avs_jni.cpp)

if(EXISTS "${LIBAVS_SO}" AND EXISTS "${LIBAVS_INCLUDE_DIR}/avs.h")
    message(STATUS "VinylViz: Linking libavs.so for ${ANDROID_ABI}")
    add_library(avs SHARED IMPORTED)
    set_target_properties(avs PROPERTIES IMPORTED_LOCATION "${LIBAVS_SO}")
    target_include_directories(avs_jni PRIVATE "${LIBAVS_INCLUDE_DIR}")
    target_compile_definitions(avs_jni PRIVATE HAVE_LIBAVS=1)
    target_link_libraries(avs_jni
        avs
        log
    )
else()
    message(STATUS "VinylViz: libavs.so not present for ${ANDROID_ABI}; building without native AVS (run scripts/build-libavs-android.sh to enable)")
    target_compile_definitions(avs_jni PRIVATE HAVE_LIBAVS=0)
    target_link_libraries(avs_jni
        log
    )
endif()

add_library(vinylviz_dsp SHARED dsp_core.cpp dsp_jni.cpp)
target_compile_options(vinylviz_dsp PRIVATE -O3 -fno-math-errno -fno-trapping-math -Wall -Wextra)
target_link_libraries(vinylviz_dsp log)
