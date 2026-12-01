package com.squidlaser.musica;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Base64;

/**
 * Servizio musica: tiene viva l'app in secondo piano, mostra i comandi nella
 * tendina e nella schermata di blocco, mette in pausa se si staccano le cuffie
 * o se arriva una chiamata. La musica vera suona sempre nella pagina.
 */
public class MusicService extends Service {

    static final String CH = "musica";
    static final int NOTIF_ID = 7;
    static final String ACTION_UPDATE = "update";
    static final String ACTION_CMD = "cmd";

    private static MusicService self;

    // ---------- registro Android (per la schermata Diagnostica) ----------
    private static final java.util.ArrayDeque<String> NLOG = new java.util.ArrayDeque<>();
    static synchronized void nlog(String m) {
        String ts = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ITALY).format(new java.util.Date());
        NLOG.addLast(ts + " [android] " + m);
        while (NLOG.size() > 120) NLOG.removeFirst();
    }
    static synchronized String nlogText() { return android.text.TextUtils.join("\n", NLOG); }

    private MediaSession session;
    private AudioManager am;
    private AudioFocusRequest focusReq;
    private boolean noisyRegistered = false;
    private boolean resumeAfterFocus = false;
    private long focusRequestedAt = 0;
    private final Handler handler = new Handler(Looper.getMainLooper());
    // in pausa il servizio resta attivo 15 minuti (così il tasto play della notifica funziona sempre), poi si chiude
    private final Runnable idleStop = this::stopSelf;
    private static final long IDLE_MS = 15 * 60 * 1000;

    static void setFocusEnabled(Context c, boolean on) {
        c.getSharedPreferences("musica", MODE_PRIVATE).edit().putBoolean("focus", on).apply();
        if (!on && self != null && self.am != null) {
            if (Build.VERSION.SDK_INT >= 26 && self.focusReq != null) self.am.abandonAudioFocusRequest(self.focusReq);
            else if (Build.VERSION.SDK_INT < 26) self.am.abandonAudioFocus(self.focus);
        }
    }

    private boolean focusEnabled() {
        return getSharedPreferences("musica", MODE_PRIVATE).getBoolean("focus", true);
    }

    private String title = "SquidSound", artist = "";
    private boolean playing = false;
    private long pos = 0, dur = 0;
    private Bitmap cover;

    // ---------- chiamato dalla pagina (tramite MainActivity) ----------
    static void update(Context c, String t, String a, boolean pl, long p, long d) {
        Intent i = new Intent(c, MusicService.class).setAction(ACTION_UPDATE)
                .putExtra("t", t).putExtra("a", a).putExtra("pl", pl).putExtra("p", p).putExtra("d", d);
        if (self == null && !pl) return;              // niente servizio se non sta suonando nulla
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    static void setCover(String dataUrl) {
        if (self == null) return;
        Bitmap b = null;
        try {
            if (dataUrl != null && dataUrl.startsWith("data:")) {
                byte[] bytes = Base64.decode(dataUrl.substring(dataUrl.indexOf(',') + 1), Base64.DEFAULT);
                b = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            }
        } catch (Exception ignored) { }
        self.cover = b;
        self.publish();
    }

    static void stopAll(Context c) {
        if (self != null) self.stopSelf();
    }

    // ---------- servizio ----------
    @Override
    public void onCreate() {
        super.onCreate();
        self = this;
        nlog("servizio avviato");
        am = (AudioManager) getSystemService(AUDIO_SERVICE);

        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
            NotificationChannel ch = new NotificationChannel(CH, "Musica in riproduzione", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }

        session = new MediaSession(this, "SquidSound");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { nlog("schermata di blocco/cuffie: play"); send("play"); }
            @Override public void onPause() { nlog("schermata di blocco/cuffie: pausa"); send("pause"); }
            @Override public void onSkipToNext() { send("next"); }
            @Override public void onSkipToPrevious() { send("prev"); }
            @Override public void onSeekTo(long ms) { send("seek:" + ms); }
            @Override public void onStop() { send("pause"); }
        });
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        session.setSessionActivity(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        session.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Android vuole subito la notifica quando il servizio parte
        startInForeground();
        if (intent != null) {
            if (ACTION_UPDATE.equals(intent.getAction())) {
                title = intent.getStringExtra("t");
                artist = intent.getStringExtra("a");
                boolean was = playing;
                playing = intent.getBooleanExtra("pl", false);
                pos = intent.getLongExtra("p", 0);
                dur = intent.getLongExtra("d", 0);
                if (playing && !was) onStartPlaying();
                if (!playing && was) onStopPlaying();
                publish();
            } else if (ACTION_CMD.equals(intent.getAction())) {
                String c = intent.getStringExtra("c");
                nlog("tasto notifica: " + c);
                if ("dismiss".equals(c)) {                      // notifica tolta a mano
                    if (!playing) stopSelf();
                } else {
                    send(c);
                }
            }
        }
        return START_NOT_STICKY;
    }

    private void startInForeground() {
        Notification n = build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void publish() {
        if (session == null) return;
        MediaMetadata.Builder m = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist == null || artist.isEmpty() ? "SquidSound" : artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
        if (cover != null) m.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover);
        session.setMetadata(m.build());

        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, pos, playing ? 1f : 0f, SystemClock.elapsedRealtime())
                .build());

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(NOTIF_ID, build());
        handler.removeCallbacks(idleStop);
        if (!playing) handler.postDelayed(idleStop, IDLE_MS);
    }

    private Notification build() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        b.setSmallIcon(R.drawable.ic_note)
                .setContentTitle(title)
                .setContentText(artist == null || artist.isEmpty() ? "SquidSound" : artist)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setDeleteIntent(cmd("dismiss", 9))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(playing);
        if (cover != null) b.setLargeIcon(cover);
        b.addAction(new Notification.Action.Builder(android.R.drawable.ic_media_previous, "Indietro", cmd("prev", 1)).build());
        b.addAction(playing
                ? new Notification.Action.Builder(android.R.drawable.ic_media_pause, "Pausa", cmd("pause", 2)).build()
                : new Notification.Action.Builder(android.R.drawable.ic_media_play, "Play", cmd("play", 3)).build());
        b.addAction(new Notification.Action.Builder(android.R.drawable.ic_media_next, "Avanti", cmd("next", 4)).build());
        if (session != null) {
            b.setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        }
        return b.build();
    }

    private PendingIntent cmd(String c, int code) {
        Intent i = new Intent(this, MusicService.class).setAction(ACTION_CMD).putExtra("c", c);
        return Build.VERSION.SDK_INT >= 26
                ? PendingIntent.getForegroundService(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                : PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void send(String c) {
        if (c == null) return;
        MainActivity.remote(c);
    }

    // ---------- cuffie staccate e chiamate ----------
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) { nlog("cuffie staccate"); send("pause"); }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focus = change -> {
        // la pagina stessa potrebbe chiedere il focus subito dopo di noi: quelle perdite le ignoriamo
        nlog("focus audio: " + change);
        if (SystemClock.elapsedRealtime() - focusRequestedAt < 1500 && change == AudioManager.AUDIOFOCUS_LOSS) return;
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS:
                resumeAfterFocus = false;
                send("pause");
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:          // chiamata, sveglia, navigatore...
                if (playing) { resumeAfterFocus = true; send("pause"); }
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                if (resumeAfterFocus) { resumeAfterFocus = false; send("play"); }
                break;
        }
    };

    private void onStartPlaying() {
        if (!noisyRegistered) {
            IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, f, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(noisy, f);
            noisyRegistered = true;
        }
        focusRequestedAt = SystemClock.elapsedRealtime();
        if (!focusEnabled()) { nlog("focus audio disattivato"); return; }
        nlog("chiedo focus audio");
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusReq == null) {
                focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setWillPauseWhenDucked(false)
                        .setOnAudioFocusChangeListener(focus).build();
            }
            am.requestAudioFocus(focusReq);
        } else {
            am.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
    }

    private void onStopPlaying() {
        if (noisyRegistered) {
            try { unregisterReceiver(noisy); } catch (Exception ignored) { }
            noisyRegistered = false;
        }
        // il focus resta finché siamo in pausa per una chiamata, così poi possiamo riprendere
        if (!resumeAfterFocus) {
            if (Build.VERSION.SDK_INT >= 26 && focusReq != null) am.abandonAudioFocusRequest(focusReq);
            else if (Build.VERSION.SDK_INT < 26) am.abandonAudioFocus(focus);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        nlog("app tolta dalle recenti");
        // app chiusa dalle recenti: si ferma tutto
        stopSelf();
    }

    @Override
    public void onDestroy() {
        nlog("servizio chiuso");
        handler.removeCallbacks(idleStop);
        if (playing) { playing = false; onStopPlaying(); }
        if (noisyRegistered) { try { unregisterReceiver(noisy); } catch (Exception ignored) { } }
        if (session != null) { session.setActive(false); session.release(); session = null; }
        stopForeground(true);
        self = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
