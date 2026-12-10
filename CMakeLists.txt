# SPDX-License-Identifier: GPL-3.0-or-later

cmake_minimum_required(VERSION 3.22)
project(idroid LANGUAGES CXX ASM)

# Android arm64 only: configure with the NDK toolchain (scripts/build.sh).
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_compile_options(-Wall -Wextra -Wno-unused-parameter -fno-exceptions -fno-rtti
                    -fno-stack-protector -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0)

add_executable(ikernel
  kernel/main.cpp
  kernel/log.cpp
  kernel/darwin.cpp
  kernel/vm.cpp
  kernel/loader.cpp
  kernel/commpage.cpp
  kernel/path.cpp
  kernel/signals.cpp
  kernel/entry.S
  kernel/trap.cpp
  kernel/bsd.cpp
  kernel/bsd_sysctl.cpp
  kernel/bsd_proc.cpp
  kernel/bsd_fs.cpp
  kernel/bsd_misc.cpp
  kernel/codesign.cpp
  kernel/mach.cpp
  kernel/mig.cpp
  kernel/ipc.cpp
  kernel/iosurface.cpp
  kernel/gpu.cpp
  kernel/shm.cpp
  kernel/proc.cpp
  kernel/memobj.cpp
  kernel/iokit.cpp
  kernel/hostlink.cpp
  kernel/threads.cpp
  kernel/kevent.cpp
)
target_include_directories(ikernel PRIVATE kernel)
target_link_options(ikernel PRIVATE -static)

option(IDROID_BUILD_HOST_TESTS "Build Android host-side regression tests" OFF)
if(IDROID_BUILD_HOST_TESTS)
  get_target_property(host_test_sources ikernel SOURCES)
  list(REMOVE_ITEM host_test_sources kernel/main.cpp)
  add_executable(vmcopytest tests/host/vmcopytest.cpp ${host_test_sources})
  target_include_directories(vmcopytest PRIVATE kernel)
  target_link_options(vmcopytest PRIVATE -static)
endif()
