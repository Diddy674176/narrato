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
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final int PICK_FILES = 11, PICK_FOLDER = 12;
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
        web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new WebViewClient());
        setContentView(web);
        web.loadUrl("file:///android_asset/www/index.html");
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
    }

    @Override protected void onResume() {
        super.onResume();
        if (PlaybackService.instance == null) startService(new Intent(this, PlaybackService.class));
    }

    @Override public void onBackPressed() {
        web.evaluateJavascript("window.onBack ? window.onBack() : false", r -> {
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
    private void tell(String msg) { js("window.onImport && window.onImport(" + JSONObject.quote(msg) + ")"); }

    // ---------- adding books ----------
    private static final class Item {
        final Uri uri; final String name;
        Item(Uri u, String n) { uri = u; name = n; }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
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
