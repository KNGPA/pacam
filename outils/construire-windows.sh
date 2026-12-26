#!/bin/bash
# Fabrique dist/PACAM-OBS-Installateur.exe depuis Ubuntu 24.04.
# Paquets : g++-mingw-w64-x86-64 cmake ninja-build nasm nsis libobs-dev dpkg-dev (et les sources « deb-src » activées)
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd); T=${PACAM_CACHE:-$HOME/.cache/pacam}; mkdir -p "$T"
VERSION=$(sed -n 's/^project(pacam.*VERSION \([0-9.]*\)).*/\1/p' "$R/plugin/CMakeLists.txt")

if [ ! -f "$T/ffwin/lib/libavcodec.a" ]; then
  mkdir -p "$T/ff"; cd "$T/ff"; apt-get source -qq --download-only ffmpeg; tar xf ffmpeg_*.orig.tar.xz; cd ffmpeg-*/
  D=h264,hevc; A=h264_d3d11va,h264_d3d11va2,hevc_d3d11va,hevc_d3d11va2
  ./configure --arch=x86_64 --target-os=mingw32 --cross-prefix=x86_64-w64-mingw32- --prefix="$T/ffwin" \
    --enable-static --disable-shared --disable-everything --disable-programs --disable-doc --disable-avdevice \
    --disable-avfilter --disable-avformat --disable-swscale --disable-swresample --disable-postproc --disable-network \
    --disable-autodetect --enable-w32threads --enable-d3d11va --enable-decoder=$D --enable-parser=$D --enable-hwaccel=$A
  make -j"$(nproc)" >/dev/null; make install >/dev/null
fi
cd "$T"
if [ ! -d winrt ]; then pip download -q --no-deps winrt-sdk==3.2.1 -d w; unzip -qo w/winrt_sdk*.whl -d winrt; fi
if [ ! -d adb ]; then # adb.exe signé par Google
  pip download -q --no-deps --platform win_amd64 --only-binary=:all: adbutils==2.12.0 -d w; unzip -qo w/adbutils*win_amd64.whl -d adb; fi
rm -rf obsinc; mkdir obsinc; cp -rL /usr/include/obs/. obsinc/
x86_64-w64-mingw32-dlltool -d "$R/plugin/obs.def" -l libobs.a -m i386:x86-64
printf 'set(CMAKE_SYSTEM_NAME Windows)\nset(CMAKE_C_COMPILER x86_64-w64-mingw32-gcc-posix)\nset(CMAKE_CXX_COMPILER x86_64-w64-mingw32-g++-posix)\n' > tc.cmake
cmake -S "$R/plugin" -B build -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_TOOLCHAIN_FILE="$T/tc.cmake" -DPACAM_TESTS=ON \
  -DOBS_INCLUDE="$T/obsinc" -DOBS_LIB="$T/libobs.a" -DWINRT_INCLUDE="$T/winrt/winrt_sdk/cppwinrt" \
  -DFFMPEG_INCLUDE_DIRS="$T/ffwin/include" -DFFMPEG_LIBRARY_DIRS="$T/ffwin/lib" "-DFFMPEG_LIBRARIES=avcodec;avutil" >/dev/null
ninja -C build | tail -1
S="$T/stage"; rm -rf "$S"; mkdir -p "$S/bin/64bit" "$S/data/adb" "$R/dist"
cp build/pacam.dll "$S/bin/64bit/"; cp -r "$R/plugin/data/." "$S/data/"
cp adb/adbutils/binaries/{adb.exe,AdbWinApi.dll,AdbWinUsbApi.dll} "$S/data/adb/"
makensis -V2 -INPUTCHARSET UTF8 -DVERSION="$VERSION" -DSTAGE="$S" -DSORTIE="$R/dist/PACAM-OBS-Installateur.exe" "$R/plugin/installeur.nsi"
ls -la "$R/dist/PACAM-OBS-Installateur.exe"
