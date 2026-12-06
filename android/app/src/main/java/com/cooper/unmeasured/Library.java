package com.cooper.unmeasured;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The books on this phone. Each book is a list of tracks (one per chapter) and, if it came with
 * a read-along file, the sentence timings. Stored as JSON in SharedPreferences.
 * A track source is either "asset:path/in/apk" or a content:// URI the user picked.
 */
public final class Library {
    public static final String BUILTIN = "unmeasured";
    private static final String PREFS = "library";

    private Library() { }

    public static final class Book {
        public String id, title, text;  // text: where the read-along JSON is, or null
        public boolean builtin;
        public final List<String> names = new ArrayList<>();
        public final List<String> srcs = new ArrayList<>();
        public final List<Double> durs = new ArrayList<>();
        public JSONArray marks;  // chapters inside a single M4B file: [{name, start}]

        JSONObject toJson() throws Exception {
            JSONArray tr = new JSONArray();
            for (int i = 0; i < srcs.size(); i++)
                tr.put(new JSONObject().put("name", names.get(i)).put("src", srcs.get(i)).put("dur", durs.get(i)));
            return new JSONObject().put("id", id).put("title", title).put("builtin", builtin)
                    .put("text", text == null ? JSONObject.NULL : text).put("tracks", tr)
                    .put("marks", marks == null ? JSONObject.NULL : marks);
        }

        static Book fromJson(JSONObject o) throws Exception {
            Book b = new Book();
            b.id = o.getString("id");
            b.title = o.getString("title");
            b.builtin = o.optBoolean("builtin");
            b.text = o.isNull("text") ? null : o.optString("text", null);
            b.marks = o.optJSONArray("marks");
            JSONArray tr = o.getJSONArray("tracks");
            for (int i = 0; i < tr.length(); i++) {
                JSONObject t = tr.getJSONObject(i);
                b.names.add(t.getString("name"));
                b.srcs.add(t.getString("src"));
                b.durs.add(t.optDouble("dur", 0));
            }
            return b;
        }
    }

    static String readAsset(Context c, String path) throws Exception {
        try (InputStream in = c.getAssets().open(path)) {
            return new String(PlaybackService.readAll(in), "UTF-8");
        }
    }

    static String readSource(Context c, String src) throws Exception {
        if (src.startsWith("asset:")) return readAsset(c, src.substring(6));
        if (src.startsWith("file:")) {
            try (InputStream in = new java.io.FileInputStream(src.substring(5))) {
                return new String(PlaybackService.readAll(in), "UTF-8");
            }
        }
        try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(src))) {
            return new String(PlaybackService.readAll(in), "UTF-8");
        }
    }

    private static Book builtin(Context c) {
        Book b = new Book();
        b.id = BUILTIN;
        b.title = "UNMEASURED";
        b.builtin = true;
        b.text = "asset:www/book.json";
        try {
            JSONArray chs = new JSONObject(readAsset(c, "www/book.json")).getJSONArray("chapters");
            for (int i = 0; i < chs.length(); i++) {
                JSONObject ch = chs.getJSONObject(i);
                b.names.add(ch.getString("name"));
                b.srcs.add("asset:audio/" + ch.getString("file"));
                b.durs.add(ch.optDouble("duration", 0));
            }
        } catch (Exception e) { return null; }  // this build has no built-in book
        return b;
    }

    private static Book cachedBuiltin;

    public static synchronized List<Book> all(Context c) {
        List<Book> out = new ArrayList<>();
        if (cachedBuiltin == null) cachedBuiltin = builtin(c);
        if (cachedBuiltin != null) out.add(cachedBuiltin);
        try {
            JSONArray a = new JSONArray(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("books", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(Book.fromJson(a.getJSONObject(i)));
        } catch (Exception ignored) { }
        return out;
    }

    public static Book get(Context c, String id) {
        for (Book b : all(c)) if (b.id.equals(id)) return b;
        return null;
    }

    /** The book to open when none is chosen: the built-in one, or the first added, or an empty one. */
    public static Book fallback(Context c) {
        List<Book> all = all(c);
        if (!all.isEmpty()) return all.get(0);
        Book b = new Book();
        b.id = "none"; b.title = "Narrato";
        return b;
    }

    public static synchronized void add(Context c, Book b) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        try {
            JSONArray old = new JSONArray(p.getString("books", "[]")), a = new JSONArray();
            for (int i = 0; i < old.length(); i++) if (!old.getJSONObject(i).getString("id").equals(b.id)) a.put(old.get(i));
            a.put(b.toJson());
            p.edit().putString("books", a.toString()).apply();
        } catch (Exception ignored) { }
    }

    public static synchronized void remove(Context c, String id) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        try {
            JSONArray a = new JSONArray(p.getString("books", "[]")), keep = new JSONArray();
            for (int i = 0; i < a.length(); i++) if (!a.getJSONObject(i).getString("id").equals(id)) keep.put(a.get(i));
            p.edit().putString("books", keep.toString()).apply();
        } catch (Exception ignored) { }
        if (id.startsWith("pc-")) {  // downloaded from the PC: the files are ours to delete
            java.io.File dir = new java.io.File(c.getExternalFilesDir(null), "books/" + id.substring(3));
            java.io.File[] fs = dir.listFiles();
            if (fs != null) for (java.io.File f : fs) f.delete();
            dir.delete();
        }
    }

    /** Duration in seconds plus album and title tags, read from the file itself. */
    static String[] probe(Context c, String src) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            if (src.startsWith("asset:")) {
                try (AssetFileDescriptor fd = c.getAssets().openFd(src.substring(6))) {
                    r.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
                }
            } else if (src.startsWith("file:")) r.setDataSource(src.substring(5));
            else r.setDataSource(c, Uri.parse(src));
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return new String[]{d, r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)};
        } catch (Exception e) {
            return new String[]{null, null, null};
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }
}
