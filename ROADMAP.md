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

## Done in 0.11.0

- The app's own renderer for video files: correct eyes on curved screens and VR domes, swap eyes, anaglyph, brightness
- Volume slider, reset view button for VR
- Anaglyph in colour, matched per spot rather than guessed (0.11.2)
- TrueHD silence fix, dialogue fix for 5.1 files

## Done in 0.12.0

- Network shares (SMB): discs and video files straight off a computer or NAS, no copying
- Network scanning, a share and folder browser, remembered computers, folders kept in the library (0.12.1)

## Done in 0.13.0

- Dolby Vision profile 5 coloured by the app, profile 7 remuxes play their HDR10 layer
- Cutout (green and blue screens, auto, own colour, pick from the picture)
- 3D sound through Android's spatializer for files and discs, sound delay per output, Bluetooth skipping fixed
- Corner handles for resizing, a stronger push and pull, controls you can place, VR controls where you look
- Folders made in the library, Keep main folder only, a details card for video files, default languages
- Faster network reading for 8K VR, early seeks and resume over the network

## Done in 0.13.1

- MV-HEVC files with empty stereo view flags, and Dolby Vision 3D (profile 20), play in 3D
- Updates from GitHub, with a switch (Update right from Settings in 0.13.2)

## Done in 0.13.3

- Library search and a filter menu, Back that steps back inside the app, tidier Settings with a theme picker that shows each theme

## Done in 0.14.0

- Plex: linking with a code, film and TV libraries, the original file played untouched, resume and watched synced both ways, 3D & VR only, quality away from home, Plex subtitles, skip intro
- TV shows (Plex and S01E02-named files), the next episode playing by itself
- Library tabs, Continue watching, versions of one film, labels on covers, Label as…, disc details, the More panel's fold-away sections

## Done in 0.14.1

- The time, battery and end time on the controls, a sort menu with Recently added and Recently released, 3D & VR only per tab, Look for new files on Plex, a calmer Terminal theme, What's new in Settings, a quicker start

## Done in 0.14.2

- Dolby Vision 3D (profile 20, MV-HEVC) in 3D with its real colours: the two-layer stream is folded into one plain HEVC stream so the hardware decoder hands back both eyes, and the app applies the Dolby Vision metadata to each. MP4s that keep their subtitles at the start of the file no longer stall over the network. Processor and graphics load in the stats, and the picture rows tidied. A file's place is kept for every file, not only the last twelve.

## Done in 0.15.0

- Downloads and offline: Plex films, episodes and seasons, and files from shares, to the headset or a plugged-in drive, named the way media apps expect, with Plex's subtitles; they play from the copy and sync back to Plex. Offline mode, by hand or by itself. Local and Network sub-tabs (drives, apps like Paragon, computers) that can be renamed, extras kept with their film, the More panel on either side, and a Network row in the stats.

## Done in 0.15.1

- Downloads carry on with the glasses asleep, progress in the library header, Up next with arrows to change the order (moved ahead, it takes over), sorting for finished downloads, and Recenter that works in a dark room.

## Done in 0.15.2

- A seek bar that is easier to grab and reaches for the pointer, download speed and time left, play from Downloads, file size in the stats, an internet speed test, themes that fit the rounded window corners, and no flash of the library window when a video closes.

## Next

- Versions for TV episodes (the same episode on Plex and a share shown once).

- **HDR tone mapping options** for HDR10 and HLG files (Dolby Vision profile 5 already gets the app's own tone mapping), with a choice of curves, a brightness target and dithering so gradients don't band.

- **Online subtitle search** (OpenSubtitles style) from inside the player. Subtitle files and text tracks are in as of 0.12.3, so this is next.

- **MVC in MKV and MP4** (what MakeMKV gives you), in 3D. Right now those play flat.
- Picture subtitle files (.idx/.sub) and subtitle delay for tracks inside video files.
- Two-hand resize that feels as good as the corner handles.
- More retro skins for the controls, with proper bevels and textures.
- Controls that curve toward you. The system window they live in can only be flat, so this means drawing them onto their own curved surface.

## Later

- **A prism theme.** The rainbow a CD's underside throws: edges that bend and split the light into a faint spectrum where you look, on the controls and the covers.
- **A music visualizer.** Nostalgic, in the spirit of the old Windows Media Player and Xbox media player visualizers, for music files and for films' soundtracks, and in 3D around you.
- **More network options.** FTP and WebDAV.
- Surround sound output instead of a stereo mixdown.

## Probably not

- **Disc menus.** Most Blu-ray menus are small Java programs (BD-J). Running those on a headset is a project of its own, and all I ever do in the menu is press Play anyway.
- **Encrypted discs.** No.
