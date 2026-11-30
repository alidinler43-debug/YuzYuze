package com.alidinler.yuzyuze;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

/**
 * Ön plan servisi: WebView'i yaşatır, böylece uygulama kapalıyken bile
 * arama ve mesaj gelir. Görüşme sırasında kamera/mikrofon türleriyle çalışır.
 */
public class KeepAliveService extends Service {
    public static final String A_DECLINE = "com.alidinler.yuzyuze.DECLINE";
    public static final String A_CALL_ON = "com.alidinler.yuzyuze.CALL_ON";
    public static final String A_CALL_OFF = "com.alidinler.yuzyuze.CALL_OFF";
    public static final String A_HANGUP = "com.alidinler.yuzyuze.HANGUP";

    private static boolean inCall = false;

    /* Kalp atışı: arka planda WebView zamanlayıcıları kısılır; sunucu bağlantısını
       canlı tutan nabzı bu yüzden telefon tarafı 15 sn'de bir tetikler. */
    private final android.os.Handler beatHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable beat = new Runnable() {
        @Override
        public void run() {
            // Ekran kapalıyken nabız atmayız: telefon derin uykuya geçebilsin. Bağlantı açık kalır,
            // sunucu dakikada bir dürter (KA) ve gelen mesaj/arama telefonu zaten uyandırır.
            boolean screen = true;
            try { android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE); screen = pm == null || pm.isInteractive(); } catch (Exception ignored) { }
            if (screen) {
                try { WebHost.get(KeepAliveService.this).js("window.__beat && window.__beat()"); } catch (Exception ignored) { }
            }
            beatHandler.postDelayed(this, 15000);
        }
    };

    /** Ekran açılınca / kilit açılınca hemen bağlantıyı tazele (çevrimiçi görünmek ve kaçanı almak için) */
    private final android.content.BroadcastReceiver screenRx = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            try { WebHost.get(c).js("window.__beat && window.__beat()"); } catch (Exception ignored) { }
        }
    };
    private boolean screenRxOn = false;

    /** Servis öldürülürse 10 dk içinde yeniden başlatan bekçi alarmı (Doze'da en sık 9 dk'da bir çalışabilir). */
    public static void scheduleWatchdog(Context c) {
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(c, WatchdogReceiver.class);
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(c, 7, i, android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            long at = System.currentTimeMillis() + 10 * 60 * 1000L;
            boolean exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
            if (exact) am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
            else am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
        } catch (Exception ignored) { }
    }

    public static void start(Context c) {
        try {
            ContextCompat.startForegroundService(c, new Intent(c, KeepAliveService.class));
        } catch (Exception ignored) { }
    }

    public static void setCall(Context c, boolean on) {
        try {
            ContextCompat.startForegroundService(c,
                    new Intent(c, KeepAliveService.class).setAction(on ? A_CALL_ON : A_CALL_OFF));
        } catch (Exception ignored) { }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        foreground(inCall);
        WebHost.get(this).ensure();
        beatHandler.removeCallbacks(beat);
        beatHandler.postDelayed(beat, 15000);
        scheduleWatchdog(this);
        try {
            android.content.IntentFilter f = new android.content.IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(screenRx, f);
            screenRxOn = true;
        } catch (Exception ignored) { }
    }

    @Override
    public void onDestroy() {
        scheduleWatchdog(this); // öldürülsek bile geri geleceğiz
        beatHandler.removeCallbacks(beat);
        if (screenRxOn) { try { unregisterReceiver(screenRx); } catch (Exception ignored) { } screenRxOn = false; }
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (A_CALL_ON.equals(a)) {
            foreground(true);
        } else if (A_CALL_OFF.equals(a)) {
            foreground(false);
        } else if (A_DECLINE.equals(a)) {
            foreground(inCall);
            Notifier.cancelIncoming(this);
            WebHost.get(this).js("window.__decline && window.__decline()");
        } else if (A_HANGUP.equals(a)) {
            foreground(inCall);
            WebHost.get(this).js("window.__hangup && window.__hangup()");
        } else {
            foreground(inCall);
        }
        WebHost.get(this).ensure();
        return START_STICKY;
    }

    private void foreground(boolean call) {
        inCall = call;
        int type = 0;
        if (Build.VERSION.SDK_INT >= 29) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (call && Build.VERSION.SDK_INT >= 30) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
        }
        try {
            ServiceCompat.startForeground(this, Notifier.ID_LINK, Notifier.link(this, call), type);
        } catch (Exception e) {
            try {
                startForeground(Notifier.ID_LINK, Notifier.link(this, call));
            } catch (Exception ignored) { }
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Kullanıcı uygulamayı son uygulamalardan kaydırsa da servis ve WebView yaşamaya devam eder.
        super.onTaskRemoved(rootIntent);
        foreground(inCall);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
