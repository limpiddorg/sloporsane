include(cmake/sources.cmake)

find_package(GTest 1.17.0 QUIET)
if(NOT GTest_FOUND)
    include(FetchContent)
    if(POLICY CMP0135)
        cmake_policy(SET CMP0135 NEW)
    endif()
    FetchContent_Declare(googletest
        URL https://github.com/google/googletest/archive/refs/tags/v1.17.0.tar.gz
    )
    set(INSTALL_GTEST OFF CACHE BOOL "Install GoogleTest" FORCE)
    FetchContent_MakeAvailable(googletest)
endif()

add_executable(agent-runtime-tests ${AGENT_RUNTIME_TEST_SOURCES})
target_link_libraries(agent-runtime-tests PRIVATE sos::agent-runtime GTest::gtest_main)
target_link_libraries(agent-runtime-tests PRIVATE ixwebsocket::ixwebsocket)

include(GoogleTest)
gtest_discover_tests(agent-runtime-tests)

add_executable(daemon-transport-tests ${DAEMON_TRANSPORT_TEST_SOURCES})
target_link_libraries(daemon-transport-tests PRIVATE daemon-transport GTest::gtest_main)
gtest_discover_tests(daemon-transport-tests)

find_package(OpenSSL REQUIRED COMPONENTS Crypto)
add_executable(daemon-session-tests ${DAEMON_SESSION_TEST_SOURCES})
target_link_libraries(daemon-session-tests PRIVATE daemon-sessions OpenSSL::Crypto GTest::gtest_main)
gtest_discover_tests(daemon-session-tests)

if(SOS_BUILD_DESKTOP_MCP)
    add_executable(desktop-tests desktop_test.cpp)
    add_dependencies(desktop-tests sos-desktop-mcp)
    target_link_libraries(desktop-tests PRIVATE daemon-sessions GTest::gtest_main)
    gtest_discover_tests(desktop-tests PROPERTIES TIMEOUT 40)
endif()

add_executable(session-fixture session_fixture.cpp)
target_link_libraries(session-fixture PRIVATE daemon-sessions)

find_package(Python3 REQUIRED COMPONENTS Interpreter)
if(SOS_BUILD_DESKTOP_MCP)
    add_test(NAME desktop-session COMMAND "${Python3_EXECUTABLE}" -B
        "${CMAKE_CURRENT_SOURCE_DIR}/desktop_session.py" $<TARGET_FILE:sosd>)
    set_tests_properties(desktop-session PROPERTIES TIMEOUT 65)
    foreach(scenario browser media)
        add_test(NAME desktop-${scenario} COMMAND "${Python3_EXECUTABLE}" -B
            "${CMAKE_CURRENT_SOURCE_DIR}/desktop_${scenario}.py" $<TARGET_FILE_DIR:sos-desktop-mcp>)
        set_tests_properties(desktop-${scenario} PROPERTIES TIMEOUT 120)
    endforeach()
endif()
add_test(NAME daemon-service-transport COMMAND "${Python3_EXECUTABLE}" "${CMAKE_CURRENT_SOURCE_DIR}/daemon_service_test.py"
    $<TARGET_FILE:sosd> $<TARGET_FILE:session-fixture>)
# Start the 30-second lifecycle check while other tests can still fill the workers.
set_tests_properties(daemon-service-transport PROPERTIES TIMEOUT 55 COST 30)

add_test(NAME daemon-session-recovery COMMAND "${Python3_EXECUTABLE}" -B "${CMAKE_CURRENT_SOURCE_DIR}/daemon_recovery_test.py"
    $<TARGET_FILE:sosd>)
set_tests_properties(daemon-session-recovery PROPERTIES TIMEOUT 45)

add_test(NAME daemon-mode-preference COMMAND "${Python3_EXECUTABLE}" -B "${CMAKE_CURRENT_SOURCE_DIR}/daemon_mode_test.py"
    $<TARGET_FILE:sosd>)
set_tests_properties(daemon-mode-preference PROPERTIES TIMEOUT 30)

add_test(NAME daemon-native-edit COMMAND "${Python3_EXECUTABLE}" -B "${CMAKE_CURRENT_SOURCE_DIR}/daemon_edit_test.py"
    $<TARGET_FILE:sosd>)
set_tests_properties(daemon-native-edit PROPERTIES TIMEOUT 45)

add_test(NAME daemon-native-memory COMMAND "${Python3_EXECUTABLE}" -B "${CMAKE_CURRENT_SOURCE_DIR}/daemon_memory_test.py"
    $<TARGET_FILE:sosd>)
set_tests_properties(daemon-native-memory PROPERTIES TIMEOUT 65)

add_test(NAME daemon-child-descriptors COMMAND "${Python3_EXECUTABLE}" -B "${CMAKE_CURRENT_SOURCE_DIR}/daemon_recovery_test.py"
    $<TARGET_FILE:sosd> --child-descriptors)
set_tests_properties(daemon-child-descriptors PROPERTIES TIMEOUT 30)

if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
    add_test(NAME daemon-launcher-recovery COMMAND "${Python3_EXECUTABLE}" "${CMAKE_CURRENT_SOURCE_DIR}/daemon_launcher_test.py"
        $<TARGET_FILE:sosd>)
    set_tests_properties(daemon-launcher-recovery PROPERTIES TIMEOUT 30)
endif()
