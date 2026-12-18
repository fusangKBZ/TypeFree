# SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
# SPDX-License-Identifier: GPL-3.0-or-later

cmake_minimum_required(VERSION 3.22.1)

project(typeneo_v2 VERSION 2.0.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(TYPENEO_V2_CORE_SOURCES
  layered_dat_lexicon.cpp
  unified_flypy14_lattice.cpp
  neural_core_v2.cpp
  native_opencc.cpp
  native_punctuator.cpp
  typeneo_v2_engine.cpp
)

if(ANDROID)
  find_library(ANDROID_LOG_LIB log)
  add_library(typeneo_v2 SHARED
    ${TYPENEO_V2_CORE_SOURCES}
    typeneo_v2_jni.cpp
  )
  target_compile_options(typeneo_v2 PRIVATE
    -O3
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
  )
  target_link_options(typeneo_v2 PRIVATE
    "LINKER:-z,max-page-size=16384"
    "LINKER:--build-id=none"
    "LINKER:--gc-sections"
    "LINKER:--strip-all"
  )
  target_link_libraries(typeneo_v2 PRIVATE ${ANDROID_LOG_LIB})
else()
  add_library(typeneo_v2_core STATIC ${TYPENEO_V2_CORE_SOURCES})
  target_include_directories(typeneo_v2_core PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}")

  if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/tests/test_typeneo_v2.cpp")
    add_executable(test_typeneo_v2 tests/test_typeneo_v2.cpp)
    target_link_libraries(test_typeneo_v2 PRIVATE typeneo_v2_core)
  endif()
endif()
