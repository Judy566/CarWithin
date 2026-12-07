cmake_minimum_required(VERSION 3.16)
project(carwithin_yuv C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(LY_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/libyuv)

# libyuv 的官方 CMakeLists 会顺带编译 cpuid/yuvconvert 两个可执行文件，对 APK 没意义，
# 这里只取源码自己建一个 so，避免多余产物。
file(GLOB LY_SOURCES ${LY_ROOT}/source/*.cc)
# 剔除用不上的架构内核（HVX / LoongArch / RISC-V / SVE / SME / Wasm / Windows），
# 它们在 arm64 上要么不编译要么全靠宏关掉，留着只会拖慢构建。
list(FILTER LY_SOURCES EXCLUDE REGEX "_(hvx|la|lsx|lasx|rvv|sve|sme|wasm|win)\\.cc$")

add_library(carwithin_yuv SHARED ${LY_SOURCES} yuv_jni.cpp)

target_include_directories(carwithin_yuv PRIVATE ${LY_ROOT}/include ${LY_ROOT}/source)

target_compile_definitions(carwithin_yuv PRIVATE
    LIBYUV_DISABLE_SVE
    LIBYUV_DISABLE_SME
    LIBYUV_DISABLE_LSX
    LIBYUV_DISABLE_LASX
)

# 16KB 页对齐：Android 15 起新设备按 16KB 页大小装载 so，老的对齐方式会直接装不上。
target_link_options(carwithin_yuv PRIVATE "-Wl,-z,max-page-size=16384")

find_library(log-lib log)
target_link_libraries(carwithin_yuv ${log-lib})
