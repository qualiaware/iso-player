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

## Next

- **MVC in MKV and MP4** (what MakeMKV gives you), in 3D. Right now those play flat.
- Subtitles, brightness and the pointer for video files, the way discs have them.
- Anaglyph (red/cyan) as an input format.
- **3D VR180.**
- **HUD mode.** The screen smoothly follows your view and you can pinch it to wherever you want it in your field of view. Gestures only in that mode, with the same lock and pinch-and-hold unlock.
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
