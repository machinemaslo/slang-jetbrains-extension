cmake_minimum_required(VERSION 3.23)
project(Playground LANGUAGES CXX)

if(CMAKE_CONFIGURATION_TYPES)
    message(FATAL_ERROR "The reflection playground uses one CMake configuration.")
endif()
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Playground)
endif()

set(slang_tools "${CMAKE_CURRENT_SOURCE_DIR}/.idea/slang-tools.path")
if(EXISTS "${slang_tools}")
    file(STRINGS "${slang_tools}" slang_tool_directory LIMIT_COUNT 1 ENCODING UTF-8)
endif()
find_program(playground_slangc NAMES slangc HINTS "${slang_tool_directory}")
get_filename_component(slang_program_directory "${playground_slangc}" DIRECTORY)
find_package(slang 2026.22 CONFIG REQUIRED HINTS
    "${slang_program_directory}/.." "${slang_program_directory}/../..")

set(helper "${CMAKE_CURRENT_SOURCE_DIR}/reflection/jb-slanglsp-reflection-meta.hpp")
if(NOT EXISTS "${helper}")
    set(helper "${CMAKE_CURRENT_SOURCE_DIR}/../../src/main/resources/reflection/jb-slanglsp-reflection-meta.hpp")
endif()
add_executable(playground_generator reflection/GenerateBindings.cpp "${helper}")
target_link_libraries(playground_generator PRIVATE slang::slang)
get_filename_component(helper_directory "${helper}" DIRECTORY)
target_include_directories(playground_generator PRIVATE "${helper_directory}")
set_target_properties(playground_generator PROPERTIES CXX_STANDARD 17 CXX_STANDARD_REQUIRED YES)

set(shader "${CMAKE_CURRENT_SOURCE_DIR}/reflection.slang")
set(generated "${CMAKE_CURRENT_BINARY_DIR}/generated")
file(MAKE_DIRECTORY "${generated}")
set(header "${generated}/bindings.hpp")
set(spirv "${generated}/reflection.spv")
string(SHA256 variant "cmake\nplayground\n${CMAKE_BUILD_TYPE}\n")
set(pack "${CMAKE_CURRENT_BINARY_DIR}/.jb-slanglsp/reflection/v1/${variant}.pack")

set(generator_command "$<TARGET_FILE:playground_generator>")
if(WIN32)
    list(PREPEND generator_command "${CMAKE_COMMAND}" -E env
        "PATH=$<TARGET_FILE_DIR:slang::slang>$<SEMICOLON>$ENV{PATH}")
endif()
add_custom_command(
    OUTPUT "${pack}" "${header}"
    BYPRODUCTS "${spirv}"
    COMMAND ${generator_command} cmake
        "${CMAKE_CURRENT_SOURCE_DIR}" "${CMAKE_CURRENT_BINARY_DIR}" playground "$<CONFIG>"
        "${shader}" "${header}" MaterialConstants
    DEPENDS "${shader}" playground_generator
    VERBATIM
)
add_custom_target(playground_bindings DEPENDS "${pack}" "${header}" SOURCES "${pack}")

# CLion Nova needs the generated header listed directly on the C++ target.
add_executable(playground reflection/main.cpp reflection/material.cpp "${header}")
target_include_directories(playground PRIVATE "${generated}")
add_dependencies(playground playground_bindings)
target_compile_features(playground PRIVATE cxx_std_17)
