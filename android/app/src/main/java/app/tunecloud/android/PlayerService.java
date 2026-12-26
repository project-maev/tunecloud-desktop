package app.tunecloud.android;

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
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import androidx.media.session.MediaButtonReceiver;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Музыка в фоне и на экране блокировки (26.12). Звук играет страница (тот же плеер, что в Telegram); служба:
 * • держит приложение живым, пока играет (служба переднего плана «музыка» + уведомление ⏮ ⏯ ⏭ с обложкой);
 * • экран блокировки, часы, наушники, Bluetooth в машине — через MediaSession; нажатия уходят в плеер (MainActivity.toPage);
 * • вынули наушники / отключился Bluetooth — пауза (звонок и другое приложение со звуком окно плеера обрабатывает само:
 *   у WebView свой «фокус звука» — СВОЙ здесь не просить, иначе окно считает, что звук забрали, и ставит паузу, 26.12);
 * • процессор и Wi-Fi не засыпают, пока играет (песни идут из сети).
 * Пауза — уведомление остаётся, его можно смахнуть; «Играть» с него снова включает музыку.
 */
public class PlayerService extends Service {
    static volatile boolean playing;
    private static PlayerService self;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // последнее состояние от плеера (music-android-bridge.js)
    private static String title = "", artist = "", art = "";
    private static long durMs = 0, posMs = 0, posAt = 0;
    private static float rate = 1f;

    private static final String CH = "play";
    private static final int ID = 1;
    private static final int ART_MAX = 3 * 1024 * 1024;

    private MediaSessionCompat session;
    private boolean foreground, noisyOn;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    private String artFor = "";
    private Bitmap artBmp;

    /** Новое состояние от страницы. Запускает службу, когда музыка заиграла. */
    static void update(Context app, JSONObject m) {
        String t = m.optString("title"), a = m.optString("artist"), img = m.optString("art"), st = m.optString("state");
        title = t;
        artist = a;
        art = img;
        durMs = (long) (m.optDouble("dur", 0) * 1000);
        posMs = (long) (m.optDouble("pos", 0) * 1000);
        posAt = SystemClock.elapsedRealtime();
        rate = (float) m.optDouble("rate", 1);
        boolean nowPlaying = "playing".equals(st);
        playing = nowPlaying;
        if (self != null) self.sync();
        else if (nowPlaying) {
            try {
                ContextCompat.startForegroundService(app, new Intent(app, PlayerService.class));
            } catch (Exception ignored) {
                // Android 12+: из фона без касания нельзя — заиграет без уведомления, как в браузере
            }
        }
    }

    /** Страница закрыта/упала — убрать уведомление и отпустить всё. */
    static void pageGone(Context app) {
        playing = false;
        if (self != null) self.stopAll();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        self = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
            NotificationChannel ch = new NotificationChannel(CH, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        session = new MediaSessionCompat(this, "TuneCloud");
        session.setCallback(new MediaSessionCompat.Callback() {
            @Override public void onPlay() { MainActivity.toPage("play", -1); }
            @Override public void onPause() { MainActivity.toPage("pause", -1); }
            @Override public void onStop() { MainActivity.toPage("pause", -1); }
            @Override public void onSkipToNext() { MainActivity.toPage("nexttrack", -1); }
            @Override public void onSkipToPrevious() { MainActivity.toPage("previoustrack", -1); }
            @Override public void onSeekTo(long ms) { MainActivity.toPage("seekto", ms / 1000.0); }
        });
        session.setSessionActivity(openApp());
        session.setActive(true);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TuneCloud:play");
        cpu.setReferenceCounted(false);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            wifi = wm.createWifiLock(Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_HIGH_PERF : WifiManager.WIFI_MODE_FULL, "TuneCloud:play");
            wifi.setReferenceCounted(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // обещали системе передний план — показываем уведомление сразу (иначе через 5 с приложение закроют)
        goForeground();
        if (intent != null && Intent.ACTION_MEDIA_BUTTON.equals(intent.getAction())) {
            android.view.KeyEvent key = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
            if (key != null && key.getKeyCode() == android.view.KeyEvent.KEYCODE_MEDIA_STOP && !playing) {
                // смахнули уведомление на паузе — убрать совсем, не показывать снова
                stopAll();
                return START_NOT_STICKY;
            }
            MediaButtonReceiver.handleIntent(session, intent);
        }
        sync();
        return START_NOT_STICKY;
    }

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void goForeground() {
        Notification n = notification();
        int type = Build.VERSION.SDK_INT >= 29 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK : 0;
        try {
            ServiceCompat.startForeground(this, ID, n, type);
            foreground = true;
        } catch (Exception e) {
            // система не дала (фон, Android 12+) — без уведомления
            foreground = false;
        }
    }

    private void sync() {
        long pos = posMs + (playing ? (long) ((SystemClock.elapsedRealtime() - posAt) * rate) : 0);
        MediaMetadataCompat.Builder md = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist);
        if (durMs > 0) md.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durMs);
        if (artBmp != null && art.equals(artFor)) md.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artBmp);
        session.setMetadata(md.build());
        session.setPlaybackState(new PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY | PlaybackStateCompat.ACTION_PAUSE | PlaybackStateCompat.ACTION_PLAY_PAUSE
                        | PlaybackStateCompat.ACTION_SKIP_TO_NEXT | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackStateCompat.ACTION_SEEK_TO | PlaybackStateCompat.ACTION_STOP)
                .setState(playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED, Math.max(0, pos),
                        playing ? rate : 0f, SystemClock.elapsedRealtime())
                .build());
        loadArt();
        if (playing) {
            noisy(true);
            if (!cpu.isHeld()) cpu.acquire(6 * 60 * 60 * 1000L);
            if (wifi != null && !wifi.isHeld()) wifi.acquire();
            if (!foreground) goForeground();
            else notifyNow();
        } else {
            noisy(false);
            if (cpu.isHeld()) cpu.release();
            if (wifi != null && wifi.isHeld()) wifi.release();
            if (foreground) {
                // пауза: уведомление остаётся, но его можно смахнуть; приложение больше не держим
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH);
                foreground = false;
            }
            notifyNow();
        }
    }

    private void notifyNow() {
        try {
            getSystemService(NotificationManager.class).notify(ID, notification());
        } catch (SecurityException ignored) {
            // уведомления запрещены — экран блокировки всё равно работает через MediaSession
        }
    }

    private Notification notification() {
        NotificationCompat.Action prev = new NotificationCompat.Action(R.drawable.ic_prev, getString(R.string.prev),
                MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS));
        NotificationCompat.Action toggle = playing
                ? new NotificationCompat.Action(R.drawable.ic_pause, getString(R.string.pause),
                        MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PAUSE))
                : new NotificationCompat.Action(R.drawable.ic_play, getString(R.string.play),
                        MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY));
        NotificationCompat.Action next = new NotificationCompat.Action(R.drawable.ic_next, getString(R.string.next),
                MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_NEXT));
        return new NotificationCompat.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_note)
                .setContentTitle(title.isEmpty() ? getString(R.string.appName) : title)
                .setContentText(artist)
                .setLargeIcon(artBmp != null && art.equals(artFor) ? artBmp : null)
                .setContentIntent(openApp())
                .setDeleteIntent(MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_STOP))
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setShowWhen(false)
                .setOngoing(playing)
                .addAction(prev)
                .addAction(toggle)
                .addAction(next)
                .setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .build();
    }

    // ── обложка: качаем в фоне, уменьшаем до ≤ 512 ──
    private void loadArt() {
        final String want = art;
        if (want.isEmpty() || want.equals(artFor)) return;
        artFor = want;
        artBmp = null;
        if (!want.startsWith("https://")) return; // только https (адрес пришёл со страницы)
        new Thread(() -> {
            Bitmap b = null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(want).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                byte[] buf;
                try (InputStream in = c.getInputStream(); java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
                    byte[] chunk = new byte[16384];
                    int n;
                    while ((n = in.read(chunk)) > 0) {
                        out.write(chunk, 0, n);
                        if (out.size() > ART_MAX) throw new java.io.IOException("большая");
                    }
                    buf = out.toByteArray();
                }
                // сначала размер, потом уменьшенная — огромная картинка не съест память
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(buf, 0, buf.length, o);
                if (o.outWidth <= 0 || o.outHeight <= 0 || (long) o.outWidth * o.outHeight > 40_000_000L) throw new java.io.IOException("размер");
                int s = 1;
                while (Math.max(o.outWidth, o.outHeight) / (s * 2) >= 512) s *= 2;
                BitmapFactory.Options d = new BitmapFactory.Options();
                d.inSampleSize = s;
                Bitmap raw = BitmapFactory.decodeByteArray(buf, 0, buf.length, d);
                if (raw != null && Math.max(raw.getWidth(), raw.getHeight()) > 512) {
                    float k = 512f / Math.max(raw.getWidth(), raw.getHeight());
                    b = Bitmap.createScaledBitmap(raw, Math.round(raw.getWidth() * k), Math.round(raw.getHeight() * k), true);
                } else b = raw;
            } catch (Throwable ignored) {
                // без обложки (в том числе нехватка памяти — не роняем приложение)
            } finally {
                if (c != null) c.disconnect();
            }
            final Bitmap got = b;
            MAIN.post(() -> {
                if (self == null || !want.equals(artFor) || got == null) return;
                artBmp = got;
                sync();
            });
        }).start();
    }

    // ── вынули наушники / отключился Bluetooth — пауза ──
    private final BroadcastReceiver onNoisy = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (playing) MainActivity.toPage("pause", -1);
        }
    };

    private void noisy(boolean on) {
        if (on == noisyOn) return;
        noisyOn = on;
        if (on) ContextCompat.registerReceiver(this, onNoisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED);
        else unregisterReceiver(onNoisy);
    }

    private void stopAll() {
        noisy(false);
        if (cpu.isHeld()) cpu.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        foreground = false;
        getSystemService(NotificationManager.class).cancel(ID);
        stopSelf();
    }

    @Override
    public void onTaskRemoved(Intent root) {
        // смахнули из «Недавних»: играет — играем дальше (как Spotify), на паузе — закрываемся совсем
        if (!playing) {
            stopAll();
            MAIN.post(() -> {
                if (MainActivity.web != null && !playing) {
                    MainActivity.web.destroy();
                    MainActivity.web = null;
                    MainActivity.page = null;
                    MainActivity.painted = false;
                }
            });
        }
        super.onTaskRemoved(root);
    }

    @Override
    public void onDestroy() {
        if (self == this) self = null;
        noisy(false);
        if (cpu.isHeld()) cpu.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        session.setActive(false);
        session.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
