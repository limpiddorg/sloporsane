include("${PROJECT_SOURCE_DIR}/cmake/boost.cmake")
find_package(OpenSSL REQUIRED COMPONENTS SSL Crypto)
find_package(Threads REQUIRED)
include(cmake/sources.cmake)
add_executable(sos-web-native ${SOS_WEB_SOURCES}
    ../agent-runtime/common/path_resolution.cpp)
target_include_directories(sos-web-native PRIVATE "${PROJECT_SOURCE_DIR}/src")
target_link_libraries(sos-web-native PRIVATE Boost::headers OpenSSL::SSL OpenSSL::Crypto
    Threads::Threads nlohmann_json::nlohmann_json)
