cmake_minimum_required(VERSION 3.20)
project(vulkanmod_native CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(JNI REQUIRED)

if(ANDROID)
    # NDK sysroot 自带 Vulkan 头
    include_directories("$ENV{ANDROID_NDK_HOME}/sysroot/usr/include")
else()
    find_package(Vulkan REQUIRED)
    include_directories(${Vulkan_INCLUDE_DIRS})
endif()

add_library(vulkanmod_native SHARED vkm_native.cpp)
target_include_directories(vulkanmod_native PRIVATE ${JNI_INCLUDE_DIRS})

if(ANDROID)
    target_link_libraries(vulkanmod_native android log dl EGL)
elseif(WIN32)
    target_link_libraries(vulkanmod_native ${Vulkan_LIBRARIES} opengl32)
else()
    target_link_libraries(vulkanmod_native dl EGL)
endif()
