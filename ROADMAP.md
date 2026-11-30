# Roadmap

Rough order. Things move around depending on what annoys me most that week.

Versions: 0.x is a bigger step, 0.x.y is fixes and small changes on top of it. 1.0 is when I'm actually happy with it.

## Done in 0.7

- UI pass: a wide control bar that fits how the glasses actually see (wider than tall), quick buttons next to the transport, and screen settings that slide out to the side instead of piling up underneath
- A second, quieter control layout (just a timeline and words). Pick either in settings.
- Seek bar wakes up under the pointer and shows where you'd land
- Library with a list view and a gallery view, an "always resume" switch, and a real settings page
- Controls fully disappear when you tap the screen. No leftover handle.
- Grab the screen to move it, double tap to play/pause, double tap left or right to skip
- Lock for hand controls, unlocked with a pinch and hold
- "Follow me": the screen trails your view until you tap it
- A less cluttered title list when you open a disc, with cover art when the disc has it

## Done in 0.7.1

- Picture fix (0.7.0 shipped with sound and no video)
- Folder scanning, gallery by default, details button, back to the library when a movie closes
- Five retro control themes

## Done in 0.7.2

- Controls hang right under the screen and move with it
- Themes carry over to the menus (with a switch to turn that off), plus Black glass and Glass taskbar
- Hover labels on the icon buttons, theme picker in the screen drawer, an actual gear for settings

## Done in 0.7.3 and 0.7.4

- Screen settings drawer is its own panel, angled toward you
- Smooth curved screen with a curve slider
- A pointer on the picture
- Themes rebuilt so each one has its own shapes, textures, fonts and seek bar

## Done in 0.8.0

- Video files: MV-HEVC, side-by-side and over-under, with layout and shape overrides
- Pause/play/skip flash, per-slider reset, hover states on buttons

## Done in 0.9.0

- 3D VR180 for video files
- HUD follow mode with smooth catch-up

## Done in 0.10

- Dolby and DTS sound for video files on devices that can't decode them
- Curve and "dim surroundings" as small sliders that pop up over the seek bar
- Library sorting, filters by kind, thumbnails for everything, select and remove
- Wider VR lenses and fisheye, and the dome takes taps and the lock now
- Follow remembers its spot. Recenter carries the screen with your view until you pinch.
- Subtitle delay
- Left hand pinch for follow, turning and zooming VR video, scroll gestures on the bar (0.10.2)

## Next

- **More subtitles.** Load an .srt next to the file, then search online for one (OpenSubtitles style) from inside the player. This needs text subtitles for video files first, which is the item below.

- **MVC in MKV and MP4** (what MakeMKV gives you), in 3D. Right now those play flat.
- **Video files through the app's own renderer.** Right now files go straight from the system decoder to the screen, so the app can't touch the picture. Running them through the renderer the discs use unlocks the next four items in one go:
  - Subtitles, brightness and the pointer for video files, the way discs have them
  - Anaglyph (red/cyan) files, split back into two eyes
  - Correct eye order for side-by-side and over-under files on a curved screen or VR dome
  - Swap eyes for any file
- A frame grab as the thumbnail for discs that don't carry cover art.
- Two-hand pinch to resize that actually feels good. There's a first attempt in 0.7.
- More retro skins for the controls, with proper bevels and textures.
- Controls that curve toward you. The system window they live in can only be flat, so this means drawing them onto their own curved surface.

## Later

- **Network playback.** SMB first, since that's what most home servers and NAS boxes speak. FTP and WebDAV after that.
- **Plex.** Bigger job. Browsing is easy enough, but getting it to hand over the original 3D file untouched is the real work.
- Surround sound output instead of a stereo mixdown.

## Probably not

- **Disc menus.** Most Blu-ray menus are small Java programs (BD-J). Running those on a headset is a project of its own, and all I ever do in the menu is press Play anyway.
- **Encrypted discs.** No.
