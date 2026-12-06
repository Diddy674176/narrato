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
    static final String CH = "unmeasured_playback";
    static final String A_TOGGLE = "toggle", A_BACK = "back", A_FWD = "fwd", A_STOP = "stop";
    static final int NOTE_ID = 7;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final List<String> names = new ArrayList<>();
    private final List<String> files = new ArrayList<>();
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
    /** 0 = off, -1 = end of chapter, otherwise clock time (ms) to stop at. */
    volatile long sleepAt = 0;
    private boolean pausedByFocus = false, noisyRegistered = false, inForeground = false;
    private long pausedSince = 0;

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { pause(); }
    };

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (wantPlay) save();
            if (sleepAt > 0 && System.currentTimeMillis() >= sleepAt) { sleepAt = 0; pause(); }
            if (!wantPlay && inForeground && pausedSince > 0 && SystemClock.elapsedRealtime() - pausedSince > 30 * 60_000L) {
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
        try (InputStream in = getAssets().open("www/book.json")) {
            byte[] b = readAll(in);
            JSONArray chs = new JSONObject(new String(b, "UTF-8")).getJSONArray("chapters");
            for (int i = 0; i < chs.length(); i++) {
                names.add(chs.getJSONObject(i).getString("name"));
                files.add(chs.getJSONObject(i).getString("file"));
            }
        } catch (Exception e) { throw new RuntimeException(e); }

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

        session = new MediaSession(this, "UNMEASURED");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onStop() { pause(); }
            @Override public void onSkipToNext() { seek(ch + 1, 0, wantPlay); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onFastForward() { skip(30); }
            @Override public void onRewind() { skip(-15); }
            @Override public void onSeekTo(long pos) { seekMs(pos); }
        }, h);
        session.setSessionActivity(PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE));
        session.setActive(true);

        rate = prefs.getFloat("rate", 1f);
        load(Math.max(0, Math.min(names.size() - 1, prefs.getInt("ch", 0))), prefs.getLong("pos", 0), false);
        h.postDelayed(ticker, 2000);
    }

    static byte[] readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        return o.toByteArray();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (A_TOGGLE.equals(a)) { if (wantPlay) pause(); else play(); }
        else if (A_BACK.equals(a)) skip(-15);
        else if (A_FWD.equals(a)) skip(30);
        else if (A_STOP.equals(a)) { pause(); stopForeground(STOP_FOREGROUND_REMOVE); inForeground = false; }
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ---------- player ----------
    private void load(int i, long posMs, boolean autoplay) {
        if (i < 0 || i >= files.size()) return;
        ch = i; prepared = false; durMs = 0; pendingSeek = Math.max(0, posMs);
        wantPlay = autoplay;
        if (mp != null) { mp.release(); mp = null; }
        mp = new MediaPlayer();
        mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
        final MediaPlayer me = mp;
        try (AssetFileDescriptor fd = getAssets().openFd("audio/" + files.get(i))) {
            mp.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
        } catch (Exception e) { return; }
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
            if (ch + 1 < files.size()) load(ch + 1, 0, true);
            else { wantPlay = false; load(0, 0, false); afterPause(); }
        });
        mp.setOnErrorListener((p, what, extra) -> { wantPlay = false; publish(); return true; });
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
        if (i < 0 || i >= files.size()) return;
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

    public void setSleep(int minutes) {
        sleepAt = minutes == -1 ? -1 : minutes > 0 ? System.currentTimeMillis() + minutes * 60_000L : 0;
    }

    void save() {
        prefs.edit().putInt("ch", ch).putLong("pos", pos()).putFloat("rate", rate).apply();
    }

    // ---------- lock screen + notification ----------
    private void publish() {
        boolean playing = wantPlay;
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, names.get(ch))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "UNMEASURED")
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "Book One: The Stranger of Eldrath")
                .putLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER, ch + 1)
                .putLong(MediaMetadata.METADATA_KEY_NUM_TRACKS, names.size())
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
                .setContentTitle(names.get(ch))
                .setContentText("UNMEASURED · Book One")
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
        if (!wantPlay) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
    }

    @Override public void onDestroy() {
        save();
        h.removeCallbacksAndMessages(null);
        if (noisyRegistered) { try { unregisterReceiver(noisy); } catch (Exception ignored) { } }
        am.abandonAudioFocusRequest(focus);
        session.release();
        if (mp != null) mp.release();
        instance = null;
        super.onDestroy();
    }
}
