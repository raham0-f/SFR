cmake_minimum_required(VERSION 3.20)
project(SfrDesktop VERSION 2.9.1 LANGUAGES CXX)

if (NOT WIN32)
    message(FATAL_ERROR "ApexPad targets Windows (Win32 + Direct2D + WinSock2 + ViGEmBus).")
endif()

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(APEXPAD_USE_LOCAL_VIGEM "Prefer local third_party/ViGEmClient before FetchContent" ON)

set(LOCAL_VIGEM_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/ViGEmClient")

if (APEXPAD_USE_LOCAL_VIGEM AND EXISTS "${LOCAL_VIGEM_DIR}/CMakeLists.txt")
    message(STATUS "ApexPad: Using local ViGEmClient at ${LOCAL_VIGEM_DIR}")
    set(ViGEmClient_DLL OFF CACHE BOOL "" FORCE)
    add_subdirectory("${LOCAL_VIGEM_DIR}" "${CMAKE_BINARY_DIR}/ViGEmClient" EXCLUDE_FROM_ALL)
else()
    include(FetchContent)
    message(STATUS "ApexPad: Fetching ViGEmClient via CMake FetchContent...")
    set(ViGEmClient_DLL OFF CACHE BOOL "" FORCE)
    FetchContent_Declare(
        ViGEmClient
        GIT_REPOSITORY https://github.com/nefarius/ViGEmClient.git
        GIT_TAG        master
        GIT_SHALLOW    TRUE
    )
    FetchContent_MakeAvailable(ViGEmClient)
endif()

if (MINGW)
    target_compile_definitions(ViGEmClient PUBLIC "_Function_class_(x)=")
endif()

set(APEXPAD_CORE_SOURCES
    src/protocol.h
    src/diag_log.h
    src/diag_log.cpp
    src/qr_console.h
    src/qr_console.cpp
    src/mouse_handler.h
    src/mouse_handler.cpp
    src/keyboard_handler.h
    src/keyboard_handler.cpp
    src/media_handler.h
    src/media_handler.cpp
    src/clipboard_sync.h
    src/clipboard_sync.cpp
    src/packet_auth.h
    src/packet_auth.cpp
    src/racing_telemetry.h
    src/racing_telemetry.cpp
    src/network_profiler.h
    src/config_backup.h
    src/config_backup.cpp
    src/ima_adpcm.h
    src/ima_adpcm.cpp
    src/audio_chime.h
    src/audio_chime.cpp
    src/audio_broadcast_engine.h
    src/audio_broadcast_engine.cpp
    src/authority_manager.h
    src/authority_manager.cpp
    src/fps_collector.h
    src/fps_collector.cpp
    src/fps_monitor.h
    src/fps_monitor.cpp
    src/system_monitor.h
    src/system_monitor.cpp
    src/system_state_monitor.h
    src/system_state_monitor.cpp
    src/usb_direct_transport.h
    src/usb_direct_transport.cpp
    src/usb_aoa_transport.h
    src/usb_aoa_transport.cpp
    src/window_mirror.h
    src/window_mirror.cpp
    src/active_window_watcher.h
    src/active_window_watcher.cpp
    src/macro_executor.h
    src/macro_executor.cpp
    src/dsu_server.h
    src/dsu_server.cpp
    src/controller_manager.h
    src/controller_manager.cpp
    src/network_server.h
    src/network_server.cpp
)

# 1. Native Win32 + Direct2D Desktop GUI Application (apexpad_desktop.exe)
add_executable(apexpad_desktop WIN32
    ${APEXPAD_CORE_SOURCES}
    src/resource.h
    src/apexpad.rc
    src/desktop_helpers.h
    src/desktop_helpers.cpp
    src/rules_dialog.h
    src/rules_dialog.cpp
    src/v25_tools_dialog.h
    src/v25_tools_dialog.cpp
    src/audio_broadcast_dialog.h
    src/audio_broadcast_dialog.cpp
    src/window_mirror_dialog.h
    src/window_mirror_dialog.cpp
    src/sfr_osd.h
    src/sfr_osd.cpp
    src/desktop_app.h
    src/desktop_app.cpp
    src/desktop_main.cpp
)

target_include_directories(apexpad_desktop PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/src")
target_compile_definitions(apexpad_desktop PRIVATE
    WIN32_LEAN_AND_MEAN
    NOMINMAX
    _WIN32_WINNT=0x0A00
    UNICODE
    _UNICODE
)
target_link_libraries(apexpad_desktop PRIVATE
    ViGEmClient::ViGEmClient
    ws2_32
    setupapi
    iphlpapi
    winmm
    d2d1
    dwrite
    windowscodecs
    dwmapi
    gdi32
    shell32
    ole32
    oleaut32
    uuid
    advapi32
    comdlg32
    comctl32
)

# 2. Optional Headless Console Server (apexpad_server.exe)
add_executable(apexpad_server
    ${APEXPAD_CORE_SOURCES}
    src/main.cpp
)
target_include_directories(apexpad_server PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/src")
target_compile_definitions(apexpad_server PRIVATE
    WIN32_LEAN_AND_MEAN
    NOMINMAX
    _WIN32_WINNT=0x0A00
    UNICODE
    _UNICODE
)
target_link_libraries(apexpad_server PRIVATE
    ViGEmClient::ViGEmClient
    ws2_32
    setupapi
    iphlpapi
    winmm
    dwmapi
    gdi32
    shell32
    ole32
    oleaut32
    uuid
    advapi32
    comdlg32
    comctl32
)

foreach(tgt apexpad_desktop apexpad_server)
    if (MSVC)
        target_compile_options(${tgt} PRIVATE /W4 /O2 /permissive- /utf-8)
    elseif (MINGW)
        target_compile_options(${tgt} PRIVATE -Wall -Wextra -O2)
        target_link_options(${tgt} PRIVATE -s -static-libgcc -static-libstdc++)
    endif()
endforeach()

if (MINGW)
    target_link_options(apexpad_desktop PRIVATE -municode -mwindows)
endif()

set_target_properties(apexpad_desktop PROPERTIES OUTPUT_NAME "sfr_desktop")
set_target_properties(apexpad_server  PROPERTIES OUTPUT_NAME "sfr_server")
