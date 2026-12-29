cmake_minimum_required(VERSION 3.22)
project(RenderDocPlayground LANGUAGES CXX)

find_package(Vulkan REQUIRED)
option(WRITE_SHADER_MANIFEST "Exercise the optional manifest integration" OFF)
if(WRITE_SHADER_MANIFEST)
    find_package(Python3 REQUIRED COMPONENTS Interpreter)
endif()
find_path(RENDERDOC_INCLUDE renderdoc_app.h REQUIRED)
find_program(SLANGC slangc HINTS "${CMAKE_CURRENT_SOURCE_DIR}/../../vcpkg_installed/x64-linux/tools/shader-slang" REQUIRED)

add_executable(playground main.cpp)
target_compile_features(playground PRIVATE cxx_std_20)
target_include_directories(playground PRIVATE "${RENDERDOC_INCLUDE}")
target_link_libraries(playground PRIVATE Vulkan::Vulkan ${CMAKE_DL_LIBS})

set(SLANG_INDEX "${CMAKE_CURRENT_SOURCE_DIR}/../playground/renderdoc/.slang-index" CACHE PATH "Indexed project directory")
function(compile_shader shader name)
    set(source "${CMAKE_CURRENT_SOURCE_DIR}/../playground/renderdoc/${shader}.slang")
    set(output "${CMAKE_CURRENT_BINARY_DIR}/${name}.spv")
    set(options -entry main -target spirv -profile spirv_1_5 ${ARGN})
    if(WRITE_SHADER_MANIFEST AND name STREQUAL "stripped")
        set(wrapper "${CMAKE_CURRENT_SOURCE_DIR}/compile_shader.py")
        set(manifest "${SLANG_INDEX}/${name}.slangbuild")
        add_custom_command(OUTPUT "${output}" "${manifest}"
            COMMAND Python3::Interpreter "${wrapper}" "${SLANGC}" "${source}" "${output}" "${manifest}"
                    fragment ${options}
            DEPFILE "${output}.d" DEPENDS "${source}" "${wrapper}" VERBATIM)
    else()
        add_custom_command(OUTPUT "${output}"
            COMMAND "${SLANGC}" "${source}" ${options} -depfile "${output}.d" -o "${output}"
            DEPFILE "${output}.d" DEPENDS "${source}" VERBATIM)
    endif()
    target_sources(playground PRIVATE "${output}")
endfunction()

foreach(shader fullscreen.vert resolve.frag tonemap.frag fill.comp blend.frag)
    compile_shader("${shader}" "${shader}" -g3 -O0)
endforeach()
compile_shader(blend.frag stripped -O3 -g0)
