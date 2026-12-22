cmake_minimum_required(VERSION 3.20)

project(sloporsane LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    set(CMAKE_EXPORT_COMPILE_COMMANDS ON)
endif()

set(CMAKE_RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin")
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib")
set(CMAKE_ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib")

if(APPLE)
    find_program(SOS_HOMEBREW_EXECUTABLE brew PATHS /opt/homebrew/bin /usr/local/bin)
    if(SOS_HOMEBREW_EXECUTABLE)
        execute_process(COMMAND "${SOS_HOMEBREW_EXECUTABLE}" --prefix
            OUTPUT_VARIABLE SOS_HOMEBREW_PREFIX
            OUTPUT_STRIP_TRAILING_WHITESPACE
            COMMAND_ERROR_IS_FATAL ANY)
        list(PREPEND CMAKE_PREFIX_PATH "${SOS_HOMEBREW_PREFIX}")
        # Boost 1.86 SSL headers require OpenSSL 3, not Homebrew's newer default.
        if(EXISTS "${SOS_HOMEBREW_PREFIX}/opt/openssl@3")
            list(PREPEND CMAKE_PREFIX_PATH "${SOS_HOMEBREW_PREFIX}/opt/openssl@3")
        endif()
        # Override cached Conda paths whose yaml-cpp includes can shadow Homebrew JSON headers.
        set(nlohmann_json_DIR
            "${SOS_HOMEBREW_PREFIX}/opt/nlohmann-json/share/cmake/nlohmann_json"
            CACHE PATH "Homebrew JSON package directory" FORCE)
        set(yaml-cpp_DIR
            "${SOS_HOMEBREW_PREFIX}/opt/yaml-cpp/lib/cmake/yaml-cpp"
            CACHE PATH "Homebrew yaml-cpp package directory" FORCE)
    endif()
endif()

find_package(nlohmann_json 3.12.0 QUIET)
if(NOT nlohmann_json_FOUND)
    include(FetchContent)
    if(POLICY CMP0135)
        cmake_policy(SET CMP0135 NEW)
    endif()
    FetchContent_Declare(nlohmann_json
        URL https://github.com/nlohmann/json/releases/download/v3.12.0/json.tar.xz
    )
    FetchContent_MakeAvailable(nlohmann_json)
endif()

option(SOS_WEB_ONLY "Build only the native web proxy and host relay" OFF)
option(SOS_BUILD_TEXTUAL "Build and install the Python/Textual integration" ON)
option(SOS_BUILD_VOICE "Expose the local dictation helper without the Textual integration" OFF)
option(SOS_BUILD_DESKTOP_MCP "Build the optional Linux virtual desktop controller" OFF)
# Only the packaged application and the web image need the native web transport.
if(SOS_WEB_ONLY OR SOS_BUILD_TEXTUAL)
    add_subdirectory(src/web)
endif()
if(SOS_WEB_ONLY)
    return()
endif()

add_subdirectory(src/agent-runtime)
add_subdirectory(src/daemon)
if(SOS_BUILD_DESKTOP_MCP)
    add_subdirectory(src/desktop-mcp)
    configure_file(src/daemon/desktop/start.sh "${CMAKE_RUNTIME_OUTPUT_DIRECTORY}/sos-desktop.sh" COPYONLY)
    add_dependencies(sosd sos-desktop-mcp)
endif()

include(CTest)
if(BUILD_TESTING)
    add_subdirectory(tests)
endif()

if(SOS_BUILD_TEXTUAL)
    add_subdirectory(cmake/build-tui)
elseif(SOS_BUILD_VOICE)
    add_subdirectory(integrations/voice voice EXCLUDE_FROM_ALL)
endif()
