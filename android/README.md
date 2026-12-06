# Narrato for Android

The Narrato web app (everything in ../src) packaged as an Android app, plus an **Audiobooks** tab:
a native player for finished audiobooks (MP3/M4B/M4A, or Narrato Brain output with readalong.json)
that keeps playing with the screen off, remembers the spot in each book, and highlights the text as it reads.

- The web app is served from inside the APK at https://appassets.androidplatform.net/narrato/ with the
  cross-origin isolation headers, so the in-browser Kokoro voice gets WASM threads without a service worker.
- `src/lib/player/mediaSession.ts` tells the app what the AI voice is reading (window.Native.webMeta/webState);
  the app then holds a foreground service + wake lock so reading continues with the screen off, and routes
  lock-screen buttons back through window.narratoMedia(action).
- The Audiobooks tab is `public/audiobooks/index.html` in a frame (src/ui/screens/AudiobooksScreen.tsx).

- `app/src/main/java/...` plain Android (no AndroidX): `PlaybackService` (MediaPlayer + MediaSession +
  media notification, foreground service, saves chapter/position/speed every 2 s) and `MainActivity` (WebView UI + JS bridge).
- A built-in book is optional and NOT in git: pass BOOK_ASSETS (www/book.json + audio/chNN.mp3) to build.sh.

## Making book.json (sentence timings)
narrato does not store line timings, so they are recovered after the fact:
1. `tools/plan_lines.py BRAIN_DIR BOOK.pdf cast.json lines.json` rebuilds the exact lines narrato spoke.
2. `tools/align2.py lines.json CHAPTER_MP3_DIR timed.json` finds the silences narrato inserts after each line,
   transcribes the audio between them (whisper tiny.en via sherpa-onnx) and lines them up with the text.
3. `tools/make_book.py timed.json app/src/main/assets CHAPTER_MP3_DIR` writes book.json and copies the audio.

## Build
`./build.sh` runs `vite build`, then aapt2, javac, d8, zipalign and apksigner straight from an Android SDK (no Gradle). See the top of the script for its environment variables.
