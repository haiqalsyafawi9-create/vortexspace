cmake_minimum_required(VERSION 3.22.1)
project("vortex_native")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Core virtual engine library: IO redirection (PLT/GOT hook engine) + native crash guard
add_library(vortex_core SHARED
    io_redirector.cpp
)

find_library(log-lib log)

target_link_libraries(vortex_core
    ${log-lib}
    dl
)

# Separate shared library for lazy-loaded Memory Scanner (only loaded when enabled in Settings)
add_library(vortex_memscan SHARED
    mem_scanner.cpp
)

target_link_libraries(vortex_memscan
    ${log-lib}
)
