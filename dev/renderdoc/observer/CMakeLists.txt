cmake_minimum_required(VERSION 3.22)
project(SlangSubmissionObserver LANGUAGES CXX)
find_package(Vulkan REQUIRED)
add_library(slang_observer SHARED observer.cpp)
target_compile_features(slang_observer PRIVATE cxx_std_20)
target_include_directories(slang_observer PRIVATE "${Vulkan_INCLUDE_DIRS}")
target_link_libraries(slang_observer PRIVATE ${CMAKE_DL_LIBS})
set_target_properties(slang_observer PROPERTIES CXX_VISIBILITY_PRESET hidden)
option(TEST_SUBMISSION "Build the Slang in-memory reload and recording benchmark" OFF)
if(TEST_SUBMISSION)
    find_package(OpenSSL REQUIRED)
    find_path(SLANG_HEADERS slang.h REQUIRED)
    find_library(SLANG_LIBRARY slang-compiler REQUIRED)
    add_executable(submission_test submission_test.cpp)
    target_compile_features(submission_test PRIVATE cxx_std_20)
    target_include_directories(submission_test PRIVATE "${SLANG_HEADERS}")
    target_link_libraries(submission_test PRIVATE Vulkan::Vulkan OpenSSL::Crypto "${SLANG_LIBRARY}")
    enable_testing()
    add_test(NAME submission_transitions COMMAND submission_test)
    add_test(NAME submission_wraparound COMMAND submission_test --wrap)
    set_tests_properties(submission_transitions submission_wraparound PROPERTIES
        ENVIRONMENT "VK_ADD_IMPLICIT_LAYER_PATH=$<TARGET_FILE_DIR:slang_observer>;SLANG_OBSERVE_VULKAN=1;SLANG_RENDERDOC_SUBMITTED=${CMAKE_CURRENT_BINARY_DIR}/submitted"
        TIMEOUT 60)
endif()
file(GENERATE OUTPUT "$<TARGET_FILE_DIR:slang_observer>/VkLayer_slang_observer.json" CONTENT
"{
  \"file_format_version\": \"1.2.0\",
  \"layer\": {
    \"name\": \"VK_LAYER_SLANG_submission_observer\",
    \"type\": \"GLOBAL\",
    \"library_path\": \"./$<TARGET_FILE_NAME:slang_observer>\",
    \"api_version\": \"1.4.0\",
    \"enable_environment\": { \"SLANG_OBSERVE_VULKAN\": \"1\" },
    \"disable_environment\": { \"SLANG_DISABLE_VULKAN_OBSERVER\": \"1\" },
    \"implementation_version\": \"1\",
    \"description\": \"Slang IDE shader submission observer\"
  }
}
")
