# ISO Player

MVC 3D .iso player for Android XR.

I have a pile of 3D Blu-ray images and couldn't find a native player that would actually play them on my Xreal Aura. I also really didn't want to re-encode everything on a PC first. So this opens the .iso and plays it in 3D, on the fly.

It's early. It works on my Aura, and that's the only device it has been tested on.

## What it does

- Opens a 3D Blu-ray .iso straight from device storage and plays it in stereo
- Decodes MVC (the second eye) in software, so there's no conversion step
- Audio: Dolby Digital, DD+, TrueHD, DTS, DTS-HD MA and LPCM, mixed down to stereo
- PGS subtitles, with depth, size and position controls
- A floating screen you can resize, push back, raise, curve, and dim the room around
- 3D, swapped eyes, or plain 2D
- Chapters, seeking, and resume where you left off
- Tap the screen to show or hide the controls

## What it doesn't do

- **Encrypted discs.** It only plays unencrypted images, like a decrypted backup of a disc you own. There's no AACS or BD+ code in here and there won't be.
- **Disc menus.** It lists the playlists on the disc and treats the longest 3D one as the main feature.
- **MKV, MV-HEVC, SBS or VR180 files.** Not yet. See [ROADMAP.md](ROADMAP.md).

## Install

Grab the latest APK from [Releases](../../releases) and sideload it:

```
adb install -r ISOPlayer-x.y.apk
```

Or just open the APK on the device. It needs Android XR.

## Performance

The second eye has no hardware decoder on Android, so both views are decoded on the CPU. On the Aura a 1080p disc takes about 27 ms per stereo frame on a single thread. It has to stay under 41.7 ms to hold 24 fps, so there's headroom, but not a ton.

The decoder setting defaults to Auto: it starts single threaded and switches to multiple threads if the picture starts stalling. Multi-thread is faster but the decoder's author still calls it experimental. If you want to see how your device is doing, turn on "Show playback stats".

## Building

You need the Android SDK (platform `android-37.1`), NDK 28.2 and Gradle 9.

```
ANDROID_HOME=/path/to/sdk gradle :app:assembleRelease
```

FFmpeg is prebuilt in `third_party/ffmpeg/android-arm64`. To rebuild it, see `tools/build_ffmpeg.sh`.

There's also a small Linux test setup for the playback core, no headset needed:

```
cmake -G Ninja -S app/src/main/cpp -B build/host && ninja -C build/host
build/host/mvctest some-disc.iso 200
```

`mvctest` opens an image, decodes frames and prints timing. It can also do random seeks and a real-time run with a fake sound card (read `app/src/main/cpp/host/test_main.cpp`, it's short).

## How it's put together

- `third_party/libbluray` and `libudfread` read the image and its playlists.
- `app/src/main/cpp/core/ts_demux.*` reads the two video clips (left eye and the dependent right eye) side by side.
- `core/player.*` pairs the two views by timestamp, feeds them to `third_party/edge264`, decodes audio and subtitles with FFmpeg, and keeps everything on one clock.
- `core/scene_gl.*` draws both eyes side by side with OpenGL ES. `android/renderer_gl.cpp` hands that to a Jetpack XR `SurfaceEntity`.
- `app/src/main/java/.../XrScreen.kt` places the screen and the control bar in the room.

## Third-party code

- [edge264](https://github.com/tvlabs/edge264), BSD-3-Clause. This is the MVC decoder and the reason any of this works.
- [libbluray](https://code.videolan.org/videolan/libbluray) and [libudfread](https://code.videolan.org/videolan/libudfread), LGPL-2.1+
- [FFmpeg](https://ffmpeg.org), LGPL-2.1+ as configured here (audio decoders and PGS subtitles only)
