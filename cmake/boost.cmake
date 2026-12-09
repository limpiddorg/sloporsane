include(FetchContent)
if(POLICY CMP0135)
    cmake_policy(SET CMP0135 NEW)
endif()
find_package(Boost 1.86 QUIET CONFIG)
if(NOT TARGET Boost::headers)
    FetchContent_Declare(sos_boost
        URL https://archives.boost.io/release/1.86.0/source/boost_1_86_0.tar.bz2
        URL_HASH SHA256=1bed88e40401b2cb7a1f76d4bab499e352fa4d0c5f31c0dbae64e24d34d7513b
        SOURCE_SUBDIR unused
    )
    FetchContent_MakeAvailable(sos_boost)
    add_library(sos-boost-headers INTERFACE)
    target_include_directories(sos-boost-headers SYSTEM INTERFACE "${sos_boost_SOURCE_DIR}")
    add_library(Boost::headers ALIAS sos-boost-headers)
endif()
