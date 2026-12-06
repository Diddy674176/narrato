package com.cooper.unmeasured;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.InputStream;

public class MainActivity extends Activity {
    private WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String bookJson;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        startService(new Intent(this, PlaybackService.class));
        try (InputStream in = getAssets().open("www/book.json")) {
            bookJson = new String(PlaybackService.readAll(in), "UTF-8");
        } catch (Exception e) { bookJson = "null"; }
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

    class Bridge {
        @JavascriptInterface public String book() { return bookJson; }
        @JavascriptInterface public String state() {
            PlaybackService s = PlaybackService.instance;
            if (s == null) return "{\"ready\":false}";
            try {
                long sl = s.sleepAt;
                return new JSONObject()
                        .put("ready", true).put("ch", s.ch).put("t", s.pos() / 1000.0)
                        .put("d", s.durMs / 1000.0).put("playing", s.isPlaying()).put("wants", s.wantPlay)
                        .put("rate", (double) s.rate)
                        .put("sleep", sl > 0 ? (sl - System.currentTimeMillis()) / 1000.0 : (double) sl)
                        .toString();
            } catch (Exception e) { return "{\"ready\":false}"; }
        }
        @JavascriptInterface public void play() { on(PlaybackService::play); }
        @JavascriptInterface public void pause() { on(PlaybackService::pause); }
        @JavascriptInterface public void seek(int ch, double sec) { on(s -> s.seek(ch, sec, s.wantPlay)); }
        @JavascriptInterface public void skip(double sec) { on(s -> s.skip(sec)); }
        @JavascriptInterface public void rate(double r) { on(s -> s.setRate((float) r)); }
        @JavascriptInterface public void sleep(int m) { on(s -> s.setSleep(m)); }
    }
}
