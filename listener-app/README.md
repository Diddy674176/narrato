# UNMEASURED Listener (Android)

A small offline Android app that plays a finished narrato audiobook with the screen off,
remembers where you stopped, and has a read-along page that highlights each sentence and scrolls with the voice.

- `app/src/main/java/...` plain Android (no AndroidX): `PlaybackService` (MediaPlayer + MediaSession +
  media notification, foreground service, saves chapter/position/speed every 2 s) and `MainActivity` (WebView UI + JS bridge).
- `app/src/main/assets/www/index.html` the whole UI.
- The book itself is NOT in git: `assets/audio/chNN.mp3` and `assets/www/book.json` are generated.

## Making book.json (sentence timings)
narrato does not store line timings, so they are recovered after the fact:
1. `tools/plan_lines.py BRAIN_DIR BOOK.pdf cast.json lines.json` rebuilds the exact lines narrato spoke.
2. `tools/align2.py lines.json CHAPTER_MP3_DIR timed.json` finds the silences narrato inserts after each line,
   transcribes the audio between them (whisper tiny.en via sherpa-onnx) and lines them up with the text.
3. `tools/make_book.py timed.json app/src/main/assets CHAPTER_MP3_DIR` writes book.json and copies the audio.

## Build
`./build.sh` uses aapt2, javac, d8, zipalign and apksigner straight from an Android SDK (no Gradle).
