# Narrato Brain

Turns a whole book into an MP3 audiobook **on your own PC**, with an AI voice that runs offline.
Send the book from your phone, and your phone can play the chapters as they're made.

- **Books it reads:** PDF, EPUB, TXT, DOCX, Markdown, HTML
- **What you get:** one MP3 per chapter (with chapter names and track numbers), plus a playlist
- **Voices:** Kokoro (natural AI voice, female "Heart" by default, ~300 MB one-time download),
  any Piper voice you already have, or the voices built into Windows
- **Nothing leaves your PC.** No account, no internet needed after the first setup.

## Start it (Windows)

1. Download this repo (green **Code** button → **Download ZIP**) and unzip it, e.g. to `D:\narrato`.
2. Open the `brain` folder and double-click **Start Narrato Brain.bat**.
   - The first time it installs what it needs and downloads the voice. That takes a few minutes.
   - If Windows asks whether to allow network access, click **Allow** (private networks), so your phone can reach it.
3. The window shows an address like `http://192.168.1.20:8765`, an **access code**, and a QR code.
4. On your phone, scan the QR code (or type the address) while on the same Wi-Fi.
   Tip: use your browser's **Add to Home Screen** so it feels like an app.

Keep the window open while it works. Close it to stop.

## Use it

- **From your phone:** tap **Send a book to your PC**, pick the file. You'll see progress, and
  you can start listening as soon as chapter 1 is done. **Download all** gives you a ZIP of the MP3s.
- **On the PC:** drop a book into `D:\Narrato\Inbox`. The MP3s appear in `D:\Narrato\Books\<book name>`.
  (No `D:` drive? It uses `Narrato` in your user folder.)

Rough speed on a normal PC: an hour of audio takes about 10 to 30 minutes to make, depending on the PC.

## Away from home

Install [Tailscale](https://tailscale.com/download) (free) on the PC and your phone and sign in to both
with the same account. The Brain window then also shows a `100.x.x.x` address that works from anywhere.

## When the PC is off

Use the Narrato app on your phone (https://diddy674176.github.io/narrato/). It reads books with an
AI voice right on the phone. Its **Add** screen has a "Make an MP3 audiobook on your PC" card that
remembers your PC's address.

## Settings

`D:\Narrato\settings.json` (made on first run):

| Setting | Meaning |
|---|---|
| `voice` | Default voice id, e.g. `af_heart`, `af_bella`, `bf_emma` (`null` = Heart) |
| `speed` | 0.5 to 2.0 |
| `engine` | `kokoro`, `piper` or `windows` |
| `model_size` | `full` (best) or `small` (faster, 90 MB) |
| `port` | default `8765` |
| `access_code` | what your phone needs to type once |

Piper voices: put `*.onnx` + `*.onnx.json` in `D:\Narrato\models\piper` (or set `NARRATO_PIPER_DIR`),
`pip install piper-tts` into `.venv`, and set `engine` to `piper`.

Command line extras: `python -m narrato_brain --convert "D:\book.epub"` converts one book and exits;
`--home`, `--port`, `--engine`, `--no-code` are also available.

## Limits

- Scanned PDFs (pictures of pages) have no text to read. Open those in the Narrato phone app, which can OCR them.
- Only read books you're allowed to. Narrato doesn't remove DRM.
