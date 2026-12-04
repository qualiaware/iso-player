cmake_minimum_required(VERSION 3.22)
project(mvcplayer C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_C_STANDARD 11)
set(TP ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()
# Source paths end up in the library through __FILE__ (libbluray's messages); keep only paths relative to the project,
# so an APK handed to others doesn't carry the folders it was built in.
get_filename_component(PROJECT_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
add_compile_options("-ffile-prefix-map=${PROJECT_ROOT}=." "-fmacro-prefix-map=${PROJECT_ROOT}=.")

# ---- edge264 (unity build of one translation unit) ----
add_library(edge264 STATIC ${TP}/edge264/src/edge264.c)
target_include_directories(edge264 PUBLIC ${TP}/edge264)
target_compile_options(edge264 PRIVATE -std=gnu11 -O3 -flax-vector-conversions -Wno-override-init -w -pthread)
target_compile_definitions(edge264 PRIVATE NDEBUG)
if(NOT ANDROID)
  target_compile_options(edge264 PRIVATE -march=native)
endif()

# ---- libudfread ----
set(UDF ${TP}/libudfread/src)
add_library(udfread STATIC ${UDF}/default_blockinput.c ${UDF}/ecma167.c ${UDF}/udf_fs.c ${UDF}/udf_volume.c ${UDF}/udfread.c ${UDF}/udfread-version.c)
target_include_directories(udfread PUBLIC ${TP}/gen PRIVATE ${TP}/gen/cfg ${UDF})
target_compile_definitions(udfread PRIVATE HAVE_CONFIG_H=1)
target_compile_options(udfread PRIVATE -w)

# ---- libbluray (no libaacs/libbdplus shipped: plain, unencrypted discs only) ----
set(BR ${TP}/libbluray/src)
file(GLOB BR_SRC ${BR}/libbluray/*.c ${BR}/libbluray/bdnav/*.c ${BR}/libbluray/decoders/*.c ${BR}/libbluray/disc/*.c
     ${BR}/libbluray/hdmv/*.c ${BR}/libbluray/bdj/*.c ${BR}/libbluray/bdj/native/*.c ${BR}/util/*.c)
list(APPEND BR_SRC ${BR}/file/file.c ${BR}/file/filesystem.c ${BR}/file/dir_posix.c ${BR}/file/dirs_xdg.c ${BR}/file/dl_posix.c ${BR}/file/file_posix.c ${BR}/file/mount.c)
add_library(bluray STATIC ${BR_SRC})
target_include_directories(bluray PUBLIC ${BR} ${BR}/libbluray PRIVATE ${TP}/gen/cfg ${BR}/libbluray/bdj/native)
target_compile_definitions(bluray PRIVATE HAVE_CONFIG_H=1 BLURAY_API_EXPORT)
target_compile_options(bluray PRIVATE -w)
target_link_libraries(bluray PUBLIC udfread)
if(NOT ANDROID)
  find_package(JNI REQUIRED)
  target_include_directories(bluray PRIVATE ${JNI_INCLUDE_DIRS})
endif()

# ---- FFmpeg (prebuilt, audio + PGS subtitle decoders only) ----
if(ANDROID)
  set(FF ${TP}/ffmpeg/android-arm64)
else()
  set(FF ${TP}/ffmpeg/host)   # build it with tools/build_ffmpeg.sh host
endif()
add_library(ffaudio INTERFACE)
target_include_directories(ffaudio INTERFACE ${FF}/include)
target_link_libraries(ffaudio INTERFACE ${FF}/lib/libavcodec.a ${FF}/lib/libswresample.a ${FF}/lib/libavutil.a m)

# ---- player core ----
add_library(core STATIC core/bd_source.cpp core/ts_demux.cpp core/player.cpp)
target_include_directories(core PUBLIC core)
target_link_libraries(core PUBLIC bluray edge264 ffaudio)
target_compile_options(core PRIVATE -O2 -Wall)

if(ANDROID)
  add_library(mvcplayer SHARED android/jni.cpp android/renderer_gl.cpp android/audio_aaudio.cpp android/ffaudio_jni.cpp core/scene_gl.cpp)
  target_link_libraries(mvcplayer core android log EGL GLESv3 aaudio -Wl,-Bsymbolic)
  target_link_options(mvcplayer PRIVATE -Wl,-z,max-page-size=16384)
  if(ARM_TEST)   # static test binary, runnable under qemu-aarch64
    add_executable(mvctest_arm host/test_main.cpp host/arm_stubs.c)
    target_link_libraries(mvctest_arm core -static)
  endif()
else()
  find_package(Threads REQUIRED)
  add_executable(mvctest host/test_main.cpp)
  target_link_libraries(mvctest core Threads::Threads dl)
  if(GLES_INC)   # optional: render check through Mesa (needs EGL/GLES headers)
    add_executable(rendertest host/render_test.cpp core/scene_gl.cpp)
    target_include_directories(rendertest PRIVATE ${GLES_INC})
    target_link_libraries(rendertest core Threads::Threads dl /usr/lib/x86_64-linux-gnu/libEGL.so.1 /usr/lib/x86_64-linux-gnu/libGLESv2.so.2)
  endif()
endif()
