# ISO Player

<img src="docs/icon.png" width="128" alt="ISO Player icon">

MVC 3D .iso player for the Xreal Aura.

This opens decrypted .iso files and plays them in 3D, on the fly, on the Aura. It plays regular 3D video files too.

It's early, and it has only been tested on the Aura. It's built on Android XR, so it might run on other headsets like Galaxy XR, but I haven't tried it and I'm not promising anything there.

## What it does

- Opens a 3D Blu-ray .iso straight from device storage and plays it in stereo
- Shows up under "Open with" for video files and .iso images in the Files app and elsewhere. Play once, or keep them in the library (a switch in Settings).
- Point it at your movie folders, on the headset or on a computer or NAS on your network (SMB, with network scanning and a folder browser), and it lists every .iso and video file it finds, in one list or with their folders kept, with cover art or a frame from the video as the thumbnail
- Search the library, sort it by recent, name or type, and filter by kind (discs, 3D, VR, 2D), watched state and where the files are
- Pinch and hold a title to select it, then rename it, take it off the list, move it to the private shelf, or put it in a folder you make in the app. The files themselves are never touched.
- Details for any video file: video, HDR, 3D, audio and subtitle tracks, size and bitrate
- Default audio and subtitle languages
- A private shelf for things you'd rather keep off the main screen. Tap the "ISO Player" name at the top of the library to get there and back. It's a second list, not a vault.
- Video files too: MV-HEVC (including files with empty stereo flags, and Dolby Vision 3D), side-by-side, over-under and red/cyan anaglyph, in MKV, MP4 or MOV, with manual overrides when auto-detect gets it wrong
- Dolby Vision, including profile 5, which the app colours itself, and profile 7 remuxes, which play their HDR10 layer
- Cutout: a green or blue backdrop in a video turns see-through, so the room shows (auto, by colour, or picked from the picture)
- 3D VR180 video files, with options for wider lenses (190, 200, 220, 360) and fisheye
- A follow mode that keeps the screen parked in your view, HUD style, and remembers where you like it
- Recenter that sticks to your view until you tap, so you can drop the screen exactly where you want it
- Decodes MVC (the second eye) in software, so there's no conversion step
- Audio: Dolby Digital, DD+, TrueHD, DTS, DTS-HD MA and LPCM. Surround goes to Android's spatializer for 3D sound, or gets mixed down to stereo, your pick. Video files get the same decoders when the device has none of its own. A sound delay for wireless headphones, remembered per output.
- Subtitles: the disc's own (PGS), text tracks inside video files, and subtitle files (.srt, .vtt, .ass, .ssa, .sub) picked up from next to the movie or added by hand. All with depth, size, position and delay controls.
- A floating screen you can resize (corner handles, or two hands), push back, raise and curve, with your surroundings dimmed as much as you like
- Controls you can move closer, higher or lower, and in VR they come up wherever you're looking
- 3D, swapped eyes, or plain 2D
- Chapters, seeking, and resume where you left off
- Tap the screen to show or hide the controls. Double tap to play/pause, double tap the sides to skip, pinch and drag to move the screen.
- A lock for hand controls, so a stray pinch doesn't move anything
- Look at your left hand and pinch to flip follow on or off
- VR video you can turn with a pinch and drag, and zoom with two hands
- A handful of looks for the controls, from a plain console strip to Windows 95 and System 7 flavored ones. All dark, and the menus can wear them too.

## What it doesn't do

- **Encrypted discs.** It only plays unencrypted images, like a decrypted backup of a disc you own. There's no AACS or BD+ code in here and there won't be.
- **Disc menus.** It lists the playlists on the disc and treats the longest 3D one as the main feature.
- **MVC inside MKV.** Files like that play in 2D for now. As an .iso they play in 3D.
- See [ROADMAP.md](ROADMAP.md) for what's coming.

## Install

Grab the latest APK from [Releases](../../releases) and sideload it:

```
adb install -r ISOPlayer-x.y.apk
```

Or just open the APK on the device. It's made for the Aura. Other Android XR devices are untested.

From 0.13.1 on, the app can update itself: it checks GitHub for a newer release now and then and offers it in the library (Android asks before installing). There's a switch for it in Settings.

## Performance

The second eye has no hardware decoder on Android, so both views are decoded on the CPU. On my Aura a 1080p disc takes about 27 ms per stereo frame on a single thread. It has to stay under 41.7 ms to hold 24 fps, so there's headroom, but not a ton.

The decoder setting defaults to Auto: it starts single threaded and switches to multiple threads if the picture starts stalling. Multi-thread is faster but the decoder's author still calls it experimental. If you want to see how your device is doing, turn on "Show playback stats".

## Building

You need the Android SDK (platform `android-37.1`) and NDK 28.2. The Gradle wrapper pulls Gradle 9 itself.

```
ANDROID_HOME=/path/to/sdk ./gradlew :app:assembleRelease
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
- `FileGl.kt` is the app's own renderer for video files (anaglyph, swapped eyes, cutout, curved screens). `DoviRpu.kt` reads Dolby Vision metadata and `DoviGl.kt` applies it; the maths follows the published Dolby Vision, BT.2390 and PQ formulas the way libplacebo uses them (read, not copied).

## Third-party code

- [edge264](https://github.com/tvlabs/edge264), BSD-3-Clause. This is the MVC decoder and the reason any of this works.
- [libbluray](https://code.videolan.org/videolan/libbluray) and [libudfread](https://code.videolan.org/videolan/libudfread), LGPL-2.1+
- [FFmpeg](https://ffmpeg.org), LGPL-2.1+ as configured here (audio decoders and PGS subtitles only)

Fonts: [VT323](https://fonts.google.com/specimen/VT323) and [Silkscreen](https://fonts.google.com/specimen/Silkscreen), both under the SIL Open Font License.

## Fine print

This is for playing discs you own. It only reads unencrypted images, it has no decryption code of any kind, and it never will. I don't condone piracy and I'm not going to help anyone with it.

Blu-ray, Blu-ray 3D, Dolby, DTS and Xreal are trademarks of their owners. This project isn't affiliated with or endorsed by any of them.

## License

GPL-3.0. See [LICENSE](LICENSE). You can use it, change it and share it, but if you put out your own version it has to stay open source too.

The third-party libraries above keep their own licenses.
