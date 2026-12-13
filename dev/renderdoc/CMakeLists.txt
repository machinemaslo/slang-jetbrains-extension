cmake_minimum_required(VERSION 3.22)
project(RenderDocPlayground LANGUAGES CXX)

find_package(Vulkan REQUIRED)
find_path(RENDERDOC_INCLUDE renderdoc_app.h REQUIRED)
find_program(SLANGC slangc HINTS "${CMAKE_CURRENT_SOURCE_DIR}/../../vcpkg_installed/x64-linux/tools/shader-slang" REQUIRED)

add_executable(playground main.cpp)
target_compile_features(playground PRIVATE cxx_std_20)
target_include_directories(playground PRIVATE "${RENDERDOC_INCLUDE}")
target_link_libraries(playground PRIVATE Vulkan::Vulkan ${CMAKE_DL_LIBS})

foreach(shader fullscreen.vert resolve.frag tonemap.frag fill.comp blend.frag)
    set(source "${CMAKE_CURRENT_SOURCE_DIR}/../playground/renderdoc/${shader}.slang")
    set(output "${CMAKE_CURRENT_BINARY_DIR}/${shader}.spv")
    add_custom_command(OUTPUT "${output}"
        COMMAND "${SLANGC}" "${source}" -entry main -target spirv -profile spirv_1_5 -g3 -O0 -o "${output}"
        DEPENDS "${source}" VERBATIM)
    target_sources(playground PRIVATE "${output}")
endforeach()

set(stripped "${CMAKE_CURRENT_BINARY_DIR}/stripped.spv")
set(source "${CMAKE_CURRENT_SOURCE_DIR}/../playground/renderdoc/blend.frag.slang")
add_custom_command(OUTPUT "${stripped}"
    COMMAND "${SLANGC}" "${source}" -entry main -target spirv -profile spirv_1_5 -O3 -g0 -o "${stripped}"
    DEPENDS "${source}" VERBATIM)
target_sources(playground PRIVATE "${stripped}")
