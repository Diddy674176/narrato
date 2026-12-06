# Narrato for Android

The phone side of Narrato. It makes no speech itself: books are turned into audiobooks by
Narrato Brain on the PC (../brain).

- **My PC** tab: connect to Narrato Brain (address + access code), send a book file, watch progress,
  and download finished audiobooks (every chapter MP3 plus readalong.json) into the app.
- **Audiobooks** tab: native player that keeps playing with the screen off (foreground media service,
  MediaSession, lock-screen controls), remembers the spot and speed in each book, sleep timer, and
  read-along highlighting when a book has a readalong.json. Also plays MP3/M4B/M4A files or folders
  already on the phone (M4B chapters are read from the file).
- UI: `app/src/main/assets/www/index.html` in a WebView, talking to Java through `window.Native`.
- A built-in book is optional and NOT in git: pass BOOK_ASSETS (www/book.json + audio/chNN.mp3) to build.sh.

## Making book.json (sentence timings)
narrato does not store line timings, so they are recovered after the fact:
1. `tools/plan_lines.py BRAIN_DIR BOOK.pdf cast.json lines.json` rebuilds the exact lines narrato spoke.
2. `tools/align2.py lines.json CHAPTER_MP3_DIR timed.json` finds the silences narrato inserts after each line,
   transcribes the audio between them (whisper tiny.en via sherpa-onnx) and lines them up with the text.
3. `tools/make_book.py timed.json app/src/main/assets CHAPTER_MP3_DIR` writes book.json and copies the audio.

## Build
`./build.sh` runs aapt2, javac, d8, zipalign and apksigner straight from an Android SDK (no Gradle). See the top of the script for its environment variables.
