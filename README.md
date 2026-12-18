# AlphaCut

Offline video background removal for Android (Jetpack Compose, Material 3 / Material You).
No internet permission. The CI build fails if one ever sneaks in.

## Build
1. Push this folder to a GitHub repo.
2. Actions tab -> "Build APK" -> download the `alphacut-apk` artifact.
   - `app-release.apk` is minified (preferred). `app-debug.apk` is the fallback.
   - Both are signed with the debug key. Add your own `signingConfig` in `app/build.gradle.kts` before publishing.

## Use
1. Choose a video, scrub the timeline, and watch the live cutout.
2. Tune **Refine edges** (zoom the preview to inspect). Presets: Sharp / Balanced / Soft.
3. Pick an output (Matte / Green / Packed / WebM), sound on or off, and size, then Export.
4. Files land in `Movies/AlphaCut/`. The app asks for "All files access" to write there.

## Edge refinement
The model outputs a 256x256 mask, which gives staircase edges at video resolution. AlphaCut:
upsamples it, blurs it (Smoothness), runs a guided filter using the video's own luma (Edge snap),
evaluates the result against full-resolution luma, then applies a contrast curve (Edge position, Feather).
Stability blends consecutive frames to reduce flicker.

## ffmpeg tips (PC)
Packed file -> split into colour + alpha, then key:
    ffmpeg -i packed.mp4 -filter_complex "[0:v]crop=iw/2:ih:0:0[c];[0:v]crop=iw/2:ih:iw/2:0,format=gray[a];[c][a]alphamerge" -c:v libvpx-vp9 -pix_fmt yuva420p out.webm
Green screen -> transparent:
    ffmpeg -i green.mp4 -vf "chromakey=0x00FF00:0.12:0.05" -c:v libvpx-vp9 -pix_fmt yuva420p out.webm

## Outputs
- Matte: black & white H.264 MP4, no sound.
- Green and Packed: H.264 MP4 with the original sound copied as-is (AAC/AMR only; other audio is skipped with a note).
- WebM: transparent VP8 (colour + alpha stream) with sound converted to Opus. Needs the phone's software VP8 and Opus
  encoders, so it is slower. If sound conversion fails the video is still exported, with a note.
  Android's own player shows only the colour layer; check transparency in Chrome, OBS or ffmpeg (`-c:v libvpx`).

## Known limits
- Export runs in the foreground: keep the app open (the screen is kept on).
- Assumes standard limited-range SDR video.
- Needs a hardware H.264 encoder that accepts the chosen size (the app shrinks it if not).
