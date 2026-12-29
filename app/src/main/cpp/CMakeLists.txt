cmake_minimum_required(VERSION 3.22.1)
project(probe C CXX)

# The app ships as the Gradle "debug" variant, for which CMake would otherwise build all native code unoptimised.
# Set before the subdirectories so that they get it too.
add_compile_options(-O2)
# no messages at the Light diagnostics level
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -include \"${CMAKE_CURRENT_SOURCE_DIR}/quiet.h\"")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -include \"${CMAKE_CURRENT_SOURCE_DIR}/quiet.h\"")

add_subdirectory(libadrenotools)

add_library(probe SHARED probe.c kgsltrace.c bench.c)
target_compile_definitions(probe PRIVATE VK_NO_PROTOTYPES VK_USE_PLATFORM_ANDROID_KHR)
target_link_libraries(probe adrenotools android log dl)

# Behaves like a game's native library: links libvulkan.so normally (DT_NEEDED).
add_library(guesttest SHARED guesttest.c)
target_link_libraries(guesttest vulkan log)

# Vulkan forwarding shim, generated from the NDK's own Vulkan headers.
if(CMAKE_SYSROOT)
    set(VK_SYSROOT "${CMAKE_SYSROOT}")
else()
    set(VK_SYSROOT "${ANDROID_NDK}/toolchains/llvm/prebuilt/linux-x86_64/sysroot")
endif()
set(SHIM_C "${CMAKE_CURRENT_BINARY_DIR}/vkshim_gen.c")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
             "${CMAKE_CURRENT_SOURCE_DIR}/gen_shim.py")
execute_process(
    COMMAND python3 "${CMAKE_CURRENT_SOURCE_DIR}/gen_shim.py"
            "${VK_SYSROOT}/usr/include/vulkan" "${SHIM_C}"
    RESULT_VARIABLE GEN_RES
    OUTPUT_VARIABLE GEN_OUT
    ERROR_VARIABLE GEN_ERR)
if(NOT GEN_RES EQUAL 0)
    message(FATAL_ERROR "Vulkan shim generation failed: ${GEN_ERR} ${GEN_OUT}")
endif()
# TAA's shaders, compiled with the NDK's own glslc into C arrays (taa.c includes them)
file(GLOB GLSLC_DIRS "${ANDROID_NDK}/shader-tools/*")
find_program(GLSLC glslc HINTS ${GLSLC_DIRS} NO_CMAKE_FIND_ROOT_PATH REQUIRED)
set(TAA_INCS "")
foreach(s full.vert luma.frag motion.frag resolve.frag sharpen.frag down.frag refine.frag median.frag)
    string(REGEX REPLACE "\\..*$" "" n "${s}")
    set(inc "${CMAKE_CURRENT_BINARY_DIR}/taa_${n}.inc")
    add_custom_command(OUTPUT "${inc}"
        COMMAND "${GLSLC}" -O -mfmt=num "${CMAKE_CURRENT_SOURCE_DIR}/shaders/taa/${s}" -o "${inc}"
        DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/shaders/taa/${s}" VERBATIM)
    list(APPEND TAA_INCS "${inc}")
endforeach()
add_library(vkshim SHARED "${SHIM_C}" cas.c sgsr.c rec.c diag.c pcache.c depthdiag.c vrs.c pacer.c taa.c ${TAA_INCS})
target_include_directories(vkshim PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
target_compile_definitions(vkshim PRIVATE VK_NO_PROTOTYPES)
target_link_libraries(vkshim dl log m)

add_subdirectory(lsfg)
add_subdirectory(winfg)
add_subdirectory(zerofg)

# EpiShaders: ReShade effects (compiled with ReShade's own compiler) run as extra passes after the upscaler.
file(GLOB EPIFX_SRC "${CMAKE_CURRENT_SOURCE_DIR}/epifx/reshadefx/*.cpp")
list(FILTER EPIFX_SRC EXCLUDE REGEX "fxtest")
add_library(epifx SHARED epifx/epifx.cpp ${EPIFX_SRC})
target_compile_features(epifx PRIVATE cxx_std_20)
target_include_directories(epifx PRIVATE epifx epifx/reshadefx epifx/spirv)
target_compile_options(epifx PRIVATE -fvisibility=hidden -fexceptions -frtti -Wno-everything)
target_link_libraries(epifx log android dl)
