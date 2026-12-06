set(SOS_WEB_SOURCES
    main.cpp
    common.hpp
    credentials.cpp
    credentials.hpp
    relay.cpp
    relay.hpp
    bridge.cpp
    bridge.hpp
    server.cpp
    server.hpp
    launch.cpp
    launch.hpp
    host_control.cpp
    host_control.hpp
    # Compiled directly so the launcher shares global paths without linking the agent runtime.
    ../agent-runtime/common/path_resolution.cpp
)
