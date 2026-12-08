cmake_minimum_required(VERSION 3.22.1)

project(AndroidSysVSHM C)
include(CheckCCompilerFlag)

check_c_compiler_flag("-mcpu=oryon-1" COMPILER_SUPPORTS_ORYON_1)
if(COMPILER_SUPPORTS_ORYON_1)
    set(ORYON_CPU_FLAG "-mcpu=oryon-1")
else()
    set(ORYON_CPU_FLAG "-march=armv8.7-a+crypto+dotprod+i8mm+bf16")
endif()

set(CMAKE_VERBOSE_MAKEFILE on)
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} ${ORYON_CPU_FLAG} -O3 -flto=thin -mno-sve -mno-sve2 -Wall -std=gnu99 -shared -fPIC")
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -flto=thin")

message(STATUS "Compiler options: ${CMAKE_C_FLAGS}")

add_library(android-sysvshm SHARED android_sysvshm.c)