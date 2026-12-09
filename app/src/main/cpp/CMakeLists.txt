cmake_minimum_required(VERSION 3.22.1)
project(fuckgboard_marisa LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(MARISA_DIR "${CMAKE_CURRENT_SOURCE_DIR}/marisa")

add_library(fuckgboard_marisa SHARED
    marisa_jni.cpp
    "${MARISA_DIR}/lib/marisa/agent.cc"
    "${MARISA_DIR}/lib/marisa/exception.cc"
    "${MARISA_DIR}/lib/marisa/keyset.cc"
    "${MARISA_DIR}/lib/marisa/trie.cc"
    "${MARISA_DIR}/lib/marisa/grimoire/io/mapper.cc"
    "${MARISA_DIR}/lib/marisa/grimoire/io/reader.cc"
    "${MARISA_DIR}/lib/marisa/grimoire/io/writer.cc"
    "${MARISA_DIR}/lib/marisa/grimoire/trie/louds-trie.cc"
    "${MARISA_DIR}/lib/marisa/grimoire/trie/tail.cc"
    "${MARISA_DIR}/lib/marisa/grimoire/vector/bit-vector.cc"
)

target_include_directories(fuckgboard_marisa PRIVATE
    "${MARISA_DIR}/include"
    "${MARISA_DIR}/lib"
)

target_compile_options(fuckgboard_marisa PRIVATE
    -O2
    -fexceptions
    -fvisibility=hidden
)

target_link_options(fuckgboard_marisa PRIVATE
    "-Wl,-z,max-page-size=16384"
)
