package com.cooper.unmeasured;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.AssetFileDescriptor;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Plays the book chapter by chapter, keeps going with the screen off, and remembers the spot. */
public class PlaybackService extends Service {
    public static volatile PlaybackService instance;

    /** The Narrato page (AI voice reading) gets lock-screen button presses through this. */
    public interface WebHook { void send(String action); }
    public static volatile WebHook webHook;
    static final String CH = "unmeasured_playback";
    static final String A_TOGGLE = "toggle", A_BACK = "back", A_FWD = "fwd", A_STOP = "stop";
    static final int NOTE_ID = 7;

    private final Handler h = new Handler(Looper.getMainLooper());
    volatile Library.Book book;
    volatile String bookId = Library.BUILTIN;
    private MediaPlayer mp;
    private MediaSession session;
    private AudioManager am;
    private AudioFocusRequest focus;
    private SharedPreferences prefs;

    volatile int ch = 0;
    volatile boolean prepared = false, wantPlay = false;
    volatile float rate = 1f;
    volatile long durMs = 0;
    private long pendingSeek = 0;
    volatile String error = null;
    /** 0 = off, -1 = end of chapter, otherwise clock time (ms) to stop at. */
    volatile long sleepAt = 0;
    private boolean pausedByFocus = false, noisyRegistered = false, inForeground = false;
    private long pausedSince = 0;
    /** True when the last thing that played was the Narrato page, not an audiobook. */
    volatile boolean webActive = false;
    volatile boolean webPlaying = false;
    private String webTitle = "Narrato", webChapter = "";
    private PowerManager.WakeLock webLock;

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { pause(); }
    };

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (wantPlay) save();
            if (sleepAt > 0 && System.currentTimeMillis() >= sleepAt) { sleepAt = 0; pause(); }
            if (!wantPlay && !webPlaying && inForeground && pausedSince > 0 && SystemClock.elapsedRealtime() - pausedSince > 30 * 60_000L) {
                stopForeground(STOP_FOREGROUND_DETACH);
                inForeground = false;
            }
            h.postDelayed(this, 2000);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        prefs = getSharedPreferences("progress", MODE_PRIVATE);
        bookId = prefs.getString("current", Library.BUILTIN);
        book = Library.get(this, bookId);
        if (book == null) { book = Library.fallback(this); bookId = book.id; }

        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        AudioAttributes attrs = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attrs)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(this::onFocus, h).build();

        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel nc = new NotificationChannel(CH, "Playback", NotificationManager.IMPORTANCE_LOW);
        nc.setShowBadge(false);
        nm.createNotificationChannel(nc);

        session = new MediaSession(this, "Narrato");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { if (webActive) web("play"); else play(); }
            @Override public void onPause() { if (webActive) web("pause"); else pause(); }
            @Override public void onStop() { if (webActive) web("pause"); else pause(); }
            @Override public void onSkipToNext() { if (webActive) web("nexttrack"); else seek(ch + 1, 0, wantPlay); }
            @Override public void onSkipToPrevious() { if (webActive) web("previoustrack"); else prev(); }
            @Override public void onFastForward() { if (webActive) web("seekforward"); else skip(30); }
            @Override public void onRewind() { if (webActive) web("seekbackward"); else skip(-15); }
            @Override public void onSeekTo(long pos) { if (!webActive) seekMs(pos); }
        }, h);
        session.setSessionActivity(PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE));
        session.setActive(true);

        restore();
        h.postDelayed(ticker, 2000);
    }

    private void restore() {
        if (book.srcs.isEmpty()) { ch = 0; publish(); return; }
        rate = prefs.getFloat(bookId + ".rate", prefs.getFloat("rate", 1f));
        int c = prefs.getInt(bookId + ".ch", Library.BUILTIN.equals(bookId) ? prefs.getInt("ch", 0) : 0);
        long p = prefs.getLong(bookId + ".pos", Library.BUILTIN.equals(bookId) ? prefs.getLong("pos", 0) : 0);
        load(Math.max(0, Math.min(book.srcs.size() - 1, c)), p, false);
    }

    /** Switch to another book, picking up where that book was left. */
    public void openBook(String id) {
        if (id.equals(bookId) && mp != null) return;
        Library.Book b = Library.get(this, id);
        if (b == null || b.srcs.isEmpty()) return;
        if (wantPlay) pause();
        save();
        sleepAt = 0;
        sleepPosMs = -1;
        book = b; bookId = id;
        prefs.edit().putString("current", id).apply();
        restore();
    }

    /** Called when a book is removed from the library. */
    public void bookRemoved(String id) {
        prefs.edit().remove(id + ".ch").remove(id + ".pos").remove(id + ".rate").apply();
        if (id.equals(bookId)) {
            pause();
            if (mp != null) { mp.release(); mp = null; }
            Library.Book f = Library.fallback(this);
            bookId = "";
            if (f.srcs.isEmpty()) { book = f; bookId = f.id; ch = 0; durMs = 0; prepared = false; publish(); }
            else openBook(f.id);
        }
    }

    static byte[] readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        return o.toByteArray();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (webActive && a != null) {
            if (A_TOGGLE.equals(a)) web(webPlaying ? "pause" : "play");
            else if (A_BACK.equals(a)) web("seekbackward");
            else if (A_FWD.equals(a)) web("seekforward");
            else if (A_STOP.equals(a)) { web("pause"); stopForeground(STOP_FOREGROUND_REMOVE); inForeground = false; }
            return START_NOT_STICKY;
        }
        if (A_TOGGLE.equals(a)) { if (wantPlay) pause(); else play(); }
        else if (A_BACK.equals(a)) skip(-15);
        else if (A_FWD.equals(a)) skip(30);
        else if (A_STOP.equals(a)) { pause(); stopForeground(STOP_FOREGROUND_REMOVE); inForeground = false; }
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ---------- player ----------
    private void load(int i, long posMs, boolean autoplay) {
        if (i < 0 || i >= book.srcs.size()) return;
        ch = i; prepared = false; durMs = 0; pendingSeek = Math.max(0, posMs);
        wantPlay = autoplay;
        if (mp != null) { mp.release(); mp = null; }
        mp = new MediaPlayer();
        mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
        final MediaPlayer me = mp;
        String src = book.srcs.get(i);
        try {
            if (src.startsWith("asset:")) {
                try (AssetFileDescriptor fd = getAssets().openFd(src.substring(6))) {
                    mp.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
                }
            } else if (src.startsWith("file:")) mp.setDataSource(src.substring(5));
            else mp.setDataSource(this, android.net.Uri.parse(src));
        } catch (Exception e) { wantPlay = false; error = "This file can't be opened. It may have been moved or deleted."; publish(); return; }
        error = null;
        mp.setOnPreparedListener(p -> {
            if (me != mp) return;
            prepared = true; durMs = p.getDuration();
            if (pendingSeek > 0) p.seekTo(Math.min(pendingSeek, Math.max(0, durMs - 1000)), MediaPlayer.SEEK_CLOSEST);
            pendingSeek = 0;
            if (wantPlay) startNow(); else publish();
        });
        mp.setOnCompletionListener(p -> {
            if (me != mp) return;
            if (sleepAt == -1) { sleepAt = 0; wantPlay = false; load(ch + 1, 0, false); afterPause(); return; }
            if (ch + 1 < book.srcs.size()) load(ch + 1, 0, true);
            else { wantPlay = false; load(0, 0, false); afterPause(); }
        });
        mp.setOnErrorListener((p, what, extra) -> { wantPlay = false; error = "This file can't be played."; publish(); return true; });
        mp.prepareAsync();
        publish();
        save();
    }

    private void startNow() {
        if (mp == null || !prepared) return;
        if (am.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { wantPlay = false; publish(); return; }
        try { mp.setPlaybackParams(new PlaybackParams().setSpeed(rate)); } catch (Exception ignored) { }
        mp.start();
        if (!mp.isPlaying()) mp.start();
        pausedSince = 0;
        if (!noisyRegistered) {
            registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
            noisyRegistered = true;
        }
        publish();
        goForeground();
    }

    public void play() {
        if (book == null || book.srcs.isEmpty()) return;
        if (webPlaying) web("pause");
        webActive = false;
        pausedByFocus = false;
        wantPlay = true;
        if (mp == null) load(ch, 0, true);
        else if (prepared) startNow();
        else publish();
    }

    public void pause() {
        wantPlay = false; pausedByFocus = false;
        if (mp != null && prepared && mp.isPlaying()) mp.pause();
        afterPause();
    }

    private void afterPause() {
        pausedSince = SystemClock.elapsedRealtime();
        if (noisyRegistered) { try { unregisterReceiver(noisy); } catch (Exception ignored) { } noisyRegistered = false; }
        save();
        publish();
    }

    private void onFocus(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) { pause(); am.abandonAudioFocusRequest(focus); }
        else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (wantPlay) { pause(); pausedByFocus = true; }
        } else if (change == AudioManager.AUDIOFOCUS_GAIN && pausedByFocus) { play(); }
    }

    public long pos() {
        if (mp == null || !prepared) return pendingSeek;
        try { return mp.getCurrentPosition(); } catch (Exception e) { return 0; }
    }

    public boolean isPlaying() {
        try { return mp != null && prepared && mp.isPlaying(); } catch (Exception e) { return false; }
    }

    public void seek(int i, double sec, boolean autoplay) {
        if (i < 0 || i >= book.srcs.size()) return;
        long ms = (long) (sec * 1000);
        if (i == ch && mp != null) { seekMs(ms); if (autoplay && !wantPlay) play(); }
        else load(i, ms, autoplay);
    }

    public void seekMs(long ms) {
        if (mp != null && prepared) {
            mp.seekTo(Math.max(0, Math.min(ms, durMs - 300)), MediaPlayer.SEEK_CLOSEST);
            publish(); save();
        } else pendingSeek = ms;
    }

    public void skip(double sec) { seekMs(pos() + (long) (sec * 1000)); }

    public void prev() { if (pos() > 5000) seekMs(0); else if (ch > 0) seek(ch - 1, 0, wantPlay); }

    public void setRate(float r) {
        rate = r;
        if (mp != null && prepared) {
            boolean was = mp.isPlaying();
            try { mp.setPlaybackParams(new PlaybackParams().setSpeed(r)); } catch (Exception ignored) { }
            if (!was && mp.isPlaying()) mp.pause();  // setting params can start a paused player
        }
        save(); publish();
    }

    private long sleepPosMs = -1;
    private final Runnable sleepWatch = new Runnable() {
        @Override public void run() {
            if (sleepAt != -1 || sleepPosMs < 0) return;
            if (pos() >= sleepPosMs) { sleepAt = 0; sleepPosMs = -1; pause(); return; }
            h.postDelayed(this, 250);
        }
    };

    /** End-of-chapter sleep for a single file with chapters inside: stop when playback reaches ms. */
    public void setSleepAtPosition(long ms) {
        sleepAt = -1; sleepPosMs = ms;
        h.removeCallbacks(sleepWatch);
        h.post(sleepWatch);
    }

    // ---------- the Narrato page reading aloud ----------
    private void web(String action) {
        WebHook hk = webHook;
        if (hk != null) hk.send(action);
    }

    public void webMeta(String title, String chapter) {
        webTitle = title == null || title.isEmpty() ? "Narrato" : title;
        webChapter = chapter == null ? "" : chapter;
        if (webActive) publish();
    }

    public void webState(String state) {
        boolean playing = "playing".equals(state);
        if (playing) {
            if (wantPlay) pause();
            webActive = true;
            webPlaying = true;
            if (webLock == null) {
                webLock = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "narrato:web");
                webLock.setReferenceCounted(false);
            }
            webLock.acquire(6 * 60 * 60_000L);
            pausedSince = 0;
            publish();
            goForeground();
        } else {
            if (!webActive) return;
            webPlaying = false;
            if (webLock != null && webLock.isHeld()) webLock.release();
            pausedSince = SystemClock.elapsedRealtime();
            if ("none".equals(state)) {
                webActive = false;
                if (inForeground) { stopForeground(STOP_FOREGROUND_REMOVE); inForeground = false; }
            }
            publish();
        }
    }

    public void setSleep(int minutes) {
        sleepPosMs = -1; h.removeCallbacks(sleepWatch);
        sleepAt = minutes == -1 ? -1 : minutes > 0 ? System.currentTimeMillis() + minutes * 60_000L : 0;
    }

    void save() {
        if (bookId.isEmpty()) return;
        prefs.edit().putString("current", bookId).putInt(bookId + ".ch", ch).putLong(bookId + ".pos", pos())
                .putFloat(bookId + ".rate", rate).putLong(bookId + ".at", System.currentTimeMillis()).apply();
    }

    // ---------- lock screen + notification ----------
    private void publish() {
        if (webActive) {
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, webChapter.isEmpty() ? webTitle : webChapter)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Narrato")
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, webTitle).build());
            session.setPlaybackState(new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                            | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND)
                    .setState(webPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                            PlaybackState.PLAYBACK_POSITION_UNKNOWN, webPlaying ? 1f : 0f, SystemClock.elapsedRealtime())
                    .build());
            if (inForeground || webPlaying)
                getSystemService(NotificationManager.class).notify(NOTE_ID, buildNote(webPlaying));
            return;
        }
        boolean playing = wantPlay;
        if (book == null || book.srcs.isEmpty() || ch >= book.names.size()) return;
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, book.names.get(ch))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, book.title)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, book.title)
                .putLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER, ch + 1)
                .putLong(MediaMetadata.METADATA_KEY_NUM_TRACKS, book.names.size())
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durMs).build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_STOP)
                .setState(playing ? (isPlaying() ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_BUFFERING) : PlaybackState.STATE_PAUSED,
                        pos(), playing ? rate : 0f, SystemClock.elapsedRealtime())
                .build());
        if (inForeground || playing) {
            getSystemService(NotificationManager.class).notify(NOTE_ID, buildNote(playing));
        }
    }

    private PendingIntent act(String a, int code) {
        return PendingIntent.getService(this, code, new Intent(this, PlaybackService.class).setAction(a), PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNote(boolean playing) {
        Notification.Builder b = new Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_note)
                .setContentTitle(webActive ? (webChapter.isEmpty() ? webTitle : webChapter) : (ch < book.names.size() ? book.names.get(ch) : book.title))
                .setContentText(webActive ? webTitle : book.title)
                .setContentIntent(session.getController().getSessionActivity())
                .setDeleteIntent(act(A_STOP, 4))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(playing)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_back), "Back 15 seconds", act(A_BACK, 1)).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, playing ? R.drawable.ic_pause : R.drawable.ic_play), playing ? "Pause" : "Play", act(A_TOGGLE, 2)).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_fwd), "Forward 30 seconds", act(A_FWD, 3)).build())
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    private void goForeground() {
        if (inForeground) { getSystemService(NotificationManager.class).notify(NOTE_ID, buildNote(true)); return; }
        Notification n = buildNote(true);
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTE_ID, n);
            inForeground = true;
        } catch (Exception e) {
            getSystemService(NotificationManager.class).notify(NOTE_ID, n);
        }
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        save();
        if (webActive) { webPlaying = false; webActive = false; if (webLock != null && webLock.isHeld()) webLock.release(); publish(); }
        if (!wantPlay) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
    }

    @Override public void onDestroy() {
        save();
        h.removeCallbacksAndMessages(null);
        if (noisyRegistered) { try { unregisterReceiver(noisy); } catch (Exception ignored) { } }
        if (webLock != null && webLock.isHeld()) webLock.release();
        am.abandonAudioFocusRequest(focus);
        session.release();
        if (mp != null) mp.release();
        instance = null;
        super.onDestroy();
    }
}
