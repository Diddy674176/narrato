package com.cooper.unmeasured;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/** Talks to Narrato Brain on the PC: the PC makes the audio, the phone only sends books and plays them. */
final class Pc {
    interface Progress { void at(String msg); }

    private Pc() { }

    static String base(String address) {
        String a = address.trim();
        if (a.endsWith("/")) a = a.substring(0, a.length() - 1);
        if (!a.startsWith("http://") && !a.startsWith("https://")) a = "http://" + a;
        // A bare address gets Narrato Brain's port; https (e.g. "tailscale serve") uses its own.
        if (a.startsWith("http://") && !a.matches("^http://[^/]+:\\d+.*$")) a = a + ":8765";
        return a;
    }

    static HttpURLConnection open(String address, String code, String method, String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base(address) + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(8000);
        c.setReadTimeout(60000);
        if (code != null && !code.isEmpty()) c.setRequestProperty("X-Access-Code", code.trim());
        return c;
    }

    /** Returns {status, body}. */
    static String[] call(String address, String code, String method, String path) {
        try {
            HttpURLConnection c = open(address, code, method, path);
            int st = c.getResponseCode();
            InputStream in = st >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = in == null ? "" : new String(PlaybackService.readAll(in), "UTF-8");
            c.disconnect();
            return new String[]{String.valueOf(st), body};
        } catch (Exception e) {
            return new String[]{"0", "Can't reach your PC. Check that Narrato Brain is running and the address is right."};
        }
    }

    /** Sends a book file to the PC, which starts turning it into an audiobook. */
    static String[] upload(Context ctx, String address, String code, Uri file, String name, String voice, Progress p) {
        try (InputStream in = ctx.getContentResolver().openInputStream(file)) {
            byte[] data = PlaybackService.readAll(in);
            String q = "/api/books?filename=" + URLEncoder.encode(name, "UTF-8")
                    + (voice != null && !voice.isEmpty() ? "&voice=" + URLEncoder.encode(voice, "UTF-8") : "");
            HttpURLConnection c = open(address, code, "PUT", q);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(data.length);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            try (OutputStream out = c.getOutputStream()) {
                int step = 256 * 1024;
                for (int i = 0; i < data.length; i += step) {
                    out.write(data, i, Math.min(step, data.length - i));
                    p.at("Sending… " + (100L * Math.min(data.length, i + step) / data.length) + "%");
                }
            }
            int st = c.getResponseCode();
            InputStream r = st >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = r == null ? "" : new String(PlaybackService.readAll(r), "UTF-8");
            return new String[]{String.valueOf(st), body};
        } catch (Exception e) {
            return new String[]{"0", "Couldn't send it. Check that Narrato Brain is running and the address is right."};
        }
    }

    /** Downloads a finished book (every chapter MP3 plus readalong.json) and adds it to the phone's library. */
    static Library.Book download(Context ctx, String address, String code, String bookId, Progress p) throws Exception {
        String[] r = call(address, code, "GET", "/api/books/" + Uri.encode(bookId));
        if (!"200".equals(r[0])) throw new Exception(r[0].equals("0") ? r[1] : errorText(r[1]));
        JSONObject book = new JSONObject(r[1]);
        JSONArray chs = book.getJSONArray("chapters");
        File dir = new File(ctx.getExternalFilesDir(null), "books/" + bookId);
        dir.mkdirs();
        Library.Book b = new Library.Book();
        b.id = "pc-" + bookId;
        b.title = book.optString("title", "Book");
        for (int i = 0; i < chs.length(); i++) {
            JSONObject ch = chs.getJSONObject(i);
            String f = ch.optString("file", "");
            if (f.isEmpty()) throw new Exception("That book isn't finished on your PC yet.");
            File out = new File(dir, f);
            if (!out.exists() || out.length() == 0) {
                p.at("Downloading chapter " + (i + 1) + " of " + chs.length() + "…");
                fetch(address, code, "/api/books/" + Uri.encode(bookId) + "/audio/" + Uri.encode(f), out);
            }
            b.names.add(ch.optString("title", "Chapter " + (i + 1)));
            b.srcs.add("file:" + out.getAbsolutePath());
            b.durs.add(ch.optDouble("seconds", 0));
        }
        File ra = new File(dir, "readalong.json");
        try {
            fetch(address, code, "/api/books/" + Uri.encode(bookId) + "/readalong", ra);
            b.text = "file:" + ra.getAbsolutePath();
        } catch (Exception ignored) { ra.delete(); }
        return b;
    }

    private static void fetch(String address, String code, String path, File out) throws Exception {
        HttpURLConnection c = open(address, code, "GET", path);
        int st = c.getResponseCode();
        if (st != 200) throw new Exception("Download failed (" + st + ").");
        File part = new File(out.getPath() + ".part");
        try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(part)) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        }
        if (!part.renameTo(out)) throw new Exception("Couldn't save the file.");
    }

    static String errorText(String body) {
        try { return new JSONObject(body).optString("error", body); } catch (Exception e) { return body; }
    }
}
