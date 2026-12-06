package com.cooper.unmeasured;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final int PICK_FILES = 11, PICK_FOLDER = 12, WEB_FILE = 13, PICK_SEND = 14;
    private String[] pendingSend;
    /** The Narrato web app ships inside the APK and is served from this made-up https origin. */
    static final String HOST = "appassets.androidplatform.net";
    private ValueCallback<Uri[]> fileCallback;
    private static final String[] AUDIO = {"mp3", "m4b", "m4a", "aac", "ogg", "opus", "oga", "flac", "wav", "wma", "mp4"};

    private WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        startService(new Intent(this, PlaybackService.class));
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#16131d"));
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(true);
        web.getSettings().setDatabaseEnabled(true);
        web.getSettings().setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return serve(r.getUrl());
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;  // other sites open in the browser
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                try {
                    Intent i = params.createIntent();
                    if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(i, WEB_FILE);
                } catch (Exception e) { fileCallback = null; cb.onReceiveValue(null); return false; }
                return true;
            }
        });
        setContentView(web);
        PlaybackService.webHook = action -> js("window.narratoMedia && window.narratoMedia(" + JSONObject.quote(action) + ")");
        web.loadUrl("file:///android_asset/www/index.html");
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
    }

    @Override protected void onDestroy() {
        PlaybackService.webHook = null;
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        if (PlaybackService.instance == null) startService(new Intent(this, PlaybackService.class));
    }

    /** Serves the bundled web app with the headers that let the AI voice use several CPU cores. */
    private WebResourceResponse serve(Uri u) {
        if (!HOST.equals(u.getHost())) return null;
        String path = u.getPath() == null ? "" : u.getPath();
        if (!path.startsWith("/narrato/")) return null;
        path = path.substring("/narrato/".length());
        if (path.isEmpty() || path.endsWith("/")) path += "index.html";
        Map<String, String> h = new HashMap<>();
        h.put("Cross-Origin-Opener-Policy", "same-origin");
        h.put("Cross-Origin-Embedder-Policy", "credentialless");
        h.put("Cross-Origin-Resource-Policy", "same-origin");
        h.put("Cache-Control", "no-cache");
        try {
            InputStream in = getAssets().open("web/" + path);
            return new WebResourceResponse(mime(path), null, 200, "OK", h, in);
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", h, new java.io.ByteArrayInputStream(new byte[0]));
        }
    }

    private static String mime(String p) {
        String e = ext(p);
        switch (e) {
            case "html": return "text/html";
            case "js": case "mjs": return "text/javascript";
            case "css": return "text/css";
            case "json": case "webmanifest": return "application/json";
            case "svg": return "image/svg+xml";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "webp": return "image/webp";
            case "woff2": return "font/woff2";
            case "woff": return "font/woff";
            case "wasm": return "application/wasm";
            case "mp3": return "audio/mpeg";
            case "txt": return "text/plain";
            default: return "application/octet-stream";
        }
    }

    @Override public void onBackPressed() {
        web.evaluateJavascript("window.narratoBack ? window.narratoBack() : false", r -> {
            if (!"true".equals(r)) moveTaskToBack(true);
        });
    }

    private interface Op { void run(PlaybackService s); }
    private void on(Op op) {
        main.post(() -> {
            PlaybackService s = PlaybackService.instance;
            if (s != null) op.run(s);
            else startService(new Intent(this, PlaybackService.class));
        });
    }

    private void js(String code) { main.post(() -> web.evaluateJavascript(code, null)); }
    private void pcMsg(String msg) { js("window.onPcMsg && window.onPcMsg(" + JSONObject.quote(msg) + ")"); }
    private void tell(String msg) { js("window.onImport && window.onImport(" + JSONObject.quote(msg) + ")"); }

    // ---------- adding books ----------
    private static final class Item {
        final Uri uri; final String name;
        Item(Uri u, String n) { uri = u; name = n; }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == WEB_FILE) {
            ValueCallback<Uri[]> cb = fileCallback;
            fileCallback = null;
            if (cb != null) cb.onReceiveValue(multi(res, data));
            return;
        }
        if (req == PICK_SEND) {
            String[] cfg = pendingSend;
            pendingSend = null;
            if (res != RESULT_OK || data == null || data.getData() == null || cfg == null) { pcMsg(""); return; }
            Uri u = data.getData();
            String name = displayName(u);
            new Thread(() -> {
                String[] r = Pc.upload(this, cfg[0], cfg[1], u, name, cfg[2], this::pcMsg);
                if (r[0].equals("201") || r[0].equals("200")) pcMsg("Sent “" + name + "”. Your PC is making the audiobook now.");
                else pcMsg(r[0].equals("0") ? r[1] : Pc.errorText(r[1]));
                js("window.onPcChanged && window.onPcChanged()");
            }).start();
            return;
        }
        if (res != RESULT_OK || data == null) { tell(""); return; }
        final int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (req == PICK_FILES) {
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
            else if (data.getData() != null) uris.add(data.getData());
            tell("Adding your book…");
            new Thread(() -> {
                List<Item> items = new ArrayList<>();
                for (Uri u : uris) {
                    try { getContentResolver().takePersistableUriPermission(u, flags); } catch (Exception ignored) { }
                    items.add(new Item(u, displayName(u)));
                }
                importBook(items, null);
            }).start();
        } else if (req == PICK_FOLDER) {
            Uri tree = data.getData();
            if (tree == null) { tell(""); return; }
            try { getContentResolver().takePersistableUriPermission(tree, flags); } catch (Exception ignored) { }
            tell("Adding your book…");
            new Thread(() -> {
                List<Item> items = new ArrayList<>();
                listTree(tree, DocumentsContract.getTreeDocumentId(tree), items, 0);
                String folder = DocumentsContract.getTreeDocumentId(tree);
                folder = folder.substring(folder.lastIndexOf('/') + 1);
                folder = folder.substring(folder.lastIndexOf(':') + 1);
                importBook(items, folder.isEmpty() ? null : folder);
            }).start();
        }
    }

    private static Uri[] multi(int res, Intent data) {
        if (res != RESULT_OK || data == null) return null;
        ClipData clip = data.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            Uri[] out = new Uri[clip.getItemCount()];
            for (int i = 0; i < out.length; i++) out[i] = clip.getItemAt(i).getUri();
            return out;
        }
        return data.getData() == null ? null : new Uri[]{data.getData()};
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        String s = u.getLastPathSegment();
        return s == null ? "Track" : s.substring(s.lastIndexOf('/') + 1);
    }

    private void listTree(Uri tree, String docId, List<Item> out, int depth) {
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor c = getContentResolver().query(kids, cols, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String id = c.getString(0), name = c.getString(1), mime = c.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    if (depth < 2) listTree(tree, id, out, depth + 1);
                } else out.add(new Item(DocumentsContract.buildDocumentUriUsingTree(tree, id), name));
            }
        } catch (Exception ignored) { }
    }

    private static String ext(String name) {
        int d = name.lastIndexOf('.');
        return d < 0 ? "" : name.substring(d + 1).toLowerCase(Locale.ROOT);
    }

    private static String stem(String name) {
        int d = name.lastIndexOf('.');
        return d < 0 ? name : name.substring(0, d);
    }

    /** Sorts "2 - x" before "10 - x" by comparing runs of digits as numbers. */
    private static int natural(String a, String b) {
        Pattern p = Pattern.compile("(\\d+)|(\\D+)");
        Matcher ma = p.matcher(a.toLowerCase(Locale.ROOT)), mb = p.matcher(b.toLowerCase(Locale.ROOT));
        while (ma.find() && mb.find()) {
            String x = ma.group(), y = mb.group();
            int c;
            if (ma.group(1) != null && mb.group(1) != null) {
                c = Long.compare(Long.parseLong(x.length() > 18 ? x.substring(0, 18) : x), Long.parseLong(y.length() > 18 ? y.substring(0, 18) : y));
            } else c = x.compareTo(y);
            if (c != 0) return c;
        }
        return a.length() - b.length();
    }

    private void importBook(List<Item> items, String folderName) {
        List<Item> audio = new ArrayList<>();
        Item readAlong = null;
        for (Item it : items) {
            String e = ext(it.name);
            for (String a : AUDIO) if (a.equals(e)) { audio.add(it); break; }
            if (e.equals("json") && readAlong == null) readAlong = it;
        }
        if (audio.isEmpty()) { tell("No audio files found there. Pick MP3, M4B or M4A files, or the folder that holds them."); return; }
        Collections.sort(audio, (x, y) -> natural(x.name, y.name));

        Library.Book b = new Library.Book();
        b.id = "b" + System.currentTimeMillis();
        String textTitle = null;
        // A narrato read-along file names each chapter's audio file and holds the sentence timings.
        if (readAlong != null) {
            try {
                JSONObject j = new JSONObject(Library.readSource(this, readAlong.uri.toString()));
                JSONArray chs = j.getJSONArray("chapters");
                Map<String, Item> byName = new HashMap<>();
                for (Item it : audio) byName.put(it.name, it);
                List<Item> ordered = new ArrayList<>();
                for (int i = 0; i < chs.length(); i++) {
                    Item it = byName.get(chs.getJSONObject(i).optString("file"));
                    if (it == null) { ordered = null; break; }
                    ordered.add(it);
                }
                if (ordered != null && ordered.size() == chs.length()) {
                    audio = ordered;
                    b.text = readAlong.uri.toString();
                    textTitle = j.optString("title", null);
                    for (int i = 0; i < chs.length(); i++) b.names.add(chs.getJSONObject(i).optString("name", stem(audio.get(i).name)));
                }
            } catch (Exception ignored) { }
        }
        String album = null;
        for (int i = 0; i < audio.size(); i++) {
            Item it = audio.get(i);
            String[] meta = Library.probe(this, it.uri.toString());
            if (i == 0) album = meta[1];
            b.srcs.add(it.uri.toString());
            double d = 0;
            try { d = Long.parseLong(meta[0]) / 1000.0; } catch (Exception ignored) { }
            b.durs.add(d);
            if (b.text == null) {
                String n = audio.size() == 1 && meta[2] != null && !meta[2].isEmpty() ? meta[2] : stem(it.name);
                b.names.add(n.replace('_', ' ').trim());
            }
            if (audio.size() > 4 && i % 3 == 0) tell("Adding your book… " + (i + 1) + " of " + audio.size() + " files");
        }
        if (audio.size() == 1 && b.text == null) {
            List<M4bChapters.Mark> marks = M4bChapters.read(this, audio.get(0).uri);
            if (marks != null) {
                b.marks = new JSONArray();
                for (M4bChapters.Mark mk : marks) {
                    try { b.marks.put(new JSONObject().put("name", mk.name).put("start", mk.start)); } catch (Exception ignored) { }
                }
            }
        }
        b.title = textTitle != null && !textTitle.isEmpty() ? textTitle
                : album != null && !album.trim().isEmpty() ? album.trim()
                : folderName != null ? folderName
                : stem(audio.get(0).name).replace('_', ' ');
        Library.add(this, b);
        String msg = "Added “" + b.title + "” (" + audio.size() + (audio.size() == 1 ? " file" : " files")
                + (b.marks != null ? ", " + b.marks.length() + " chapters" : "")
                + (b.text != null ? ", with read-along" : "") + ").";
        main.post(() -> { PlaybackService s = PlaybackService.instance; if (s != null) s.openBook(b.id); });
        js("window.onImport && window.onImport(" + JSONObject.quote(msg) + "," + JSONObject.quote(b.id) + ")");
    }

    class Bridge {
        @JavascriptInterface public String library() {
            try {
                SharedPreferences p = getSharedPreferences("progress", MODE_PRIVATE);
                JSONArray out = new JSONArray();
                for (Library.Book b : Library.all(MainActivity.this)) {
                    JSONArray chs = new JSONArray();
                    double total = 0, before = 0;
                    int ch = p.getInt(b.id + ".ch", b.builtin ? p.getInt("ch", 0) : 0);
                    long pos = p.getLong(b.id + ".pos", b.builtin ? p.getLong("pos", 0) : 0);
                    for (int i = 0; i < b.names.size(); i++) {
                        chs.put(new JSONObject().put("name", b.names.get(i)).put("duration", b.durs.get(i)));
                        if (i < ch) before += b.durs.get(i);
                        total += b.durs.get(i);
                    }
                    out.put(new JSONObject().put("id", b.id).put("title", b.title).put("builtin", b.builtin)
                            .put("hasText", b.text != null).put("chapters", chs)
                            .put("marks", b.marks == null ? JSONObject.NULL : b.marks).put("total", total)
                            .put("done", before + pos / 1000.0).put("ch", ch).put("at", p.getLong(b.id + ".at", 0)));
                }
                return out.toString();
            } catch (Exception e) { return "[]"; }
        }
        @JavascriptInterface public String text(String id) {
            Library.Book b = Library.get(MainActivity.this, id);
            if (b == null || b.text == null) return "null";
            try { return Library.readSource(MainActivity.this, b.text); } catch (Exception e) { return "null"; }
        }
        @JavascriptInterface public String state() {
            PlaybackService s = PlaybackService.instance;
            if (s == null || s.book == null) return "{\"ready\":false}";
            try {
                long sl = s.sleepAt;
                return new JSONObject()
                        .put("ready", true).put("book", s.bookId).put("ch", s.ch).put("t", s.pos() / 1000.0)
                        .put("d", s.durMs / 1000.0).put("playing", s.isPlaying()).put("wants", s.wantPlay)
                        .put("rate", (double) s.rate).put("error", s.error == null ? "" : s.error)
                        .put("sleep", sl > 0 ? (sl - System.currentTimeMillis()) / 1000.0 : (double) sl)
                        .toString();
            } catch (Exception e) { return "{\"ready\":false}"; }
        }
        @JavascriptInterface public void open(String id) { on(s -> s.openBook(id)); }

        /** Asks Narrato Brain something; the answer comes back as window.onPc(id, status, body). */
        @JavascriptInterface public void pc(int id, String address, String code, String method, String path) {
            new Thread(() -> {
                String[] r = Pc.call(address, code, method, path);
                js("window.onPc && window.onPc(" + id + "," + r[0] + "," + JSONObject.quote(r[1]) + ")");
            }).start();
        }
        @JavascriptInterface public void pcSend(String address, String code, String voice) {
            main.post(() -> {
                pendingSend = new String[]{address, code, voice};
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                try { startActivityForResult(i, PICK_SEND); } catch (Exception e) { pcMsg("This phone has no file picker."); }
            });
        }
        @JavascriptInterface public void pcDownload(String address, String code, String bookId) {
            new Thread(() -> {
                try {
                    Library.Book b = Pc.download(MainActivity.this, address, code, bookId, MainActivity.this::pcMsg);
                    Library.add(MainActivity.this, b);
                    pcMsg("“" + b.title + "” is in Audiobooks" + (b.text != null ? ", with read-along." : "."));
                    js("window.onPcChanged && window.onPcChanged(" + JSONObject.quote(b.id) + ")");
                } catch (Exception e) {
                    pcMsg(e.getMessage() == null ? "Download failed." : e.getMessage());
                }
            }).start();
        }
        @JavascriptInterface public void webMeta(String title, String chapter) { on(s -> s.webMeta(title, chapter)); }
        @JavascriptInterface public void webState(String state) { on(s -> s.webState(state)); }
        @JavascriptInterface public void play() { on(PlaybackService::play); }
        @JavascriptInterface public void pause() { on(PlaybackService::pause); }
        @JavascriptInterface public void seek(int ch, double sec) { on(s -> s.seek(ch, sec, s.wantPlay)); }
        @JavascriptInterface public void skip(double sec) { on(s -> s.skip(sec)); }
        @JavascriptInterface public void rate(double r) { on(s -> s.setRate((float) r)); }
        @JavascriptInterface public void sleep(int m) { on(s -> s.setSleep(m)); }
        @JavascriptInterface public void sleepAtMs(long ms) { on(s -> s.setSleepAtPosition(ms)); }
        @JavascriptInterface public void remove(String id) {
            if (Library.BUILTIN.equals(id)) return;
            Library.Book b = Library.get(MainActivity.this, id);
            Library.remove(MainActivity.this, id);
            on(s -> s.bookRemoved(id));
            if (b != null) for (String src : b.srcs) {
                try { getContentResolver().releasePersistableUriPermission(Uri.parse(src), Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
            }
        }
        @JavascriptInterface public void addFiles() {
            main.post(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "application/json", "application/octet-stream", "video/mp4"});
                try { startActivityForResult(i, PICK_FILES); } catch (Exception e) { tell("This phone has no file picker."); }
            });
        }
        @JavascriptInterface public void addFolder() {
            main.post(() -> {
                try { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER); }
                catch (Exception e) { tell("This phone has no folder picker."); }
            });
        }
    }
}
