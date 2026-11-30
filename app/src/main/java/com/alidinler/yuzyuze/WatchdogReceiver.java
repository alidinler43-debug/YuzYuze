package com.alidinler.yuzyuze;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Bekçi: 10 dakikada bir (Doze'da bile) servisin ayakta olduğundan emin olur, bağlantı kopmuşsa
 * yeniden kurdurur ve bir sonraki kontrolü kurar.
 */
public class WatchdogReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm != null) { android.os.PowerManager.WakeLock wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "connect:watchdog"); wl.setReferenceCounted(false); wl.acquire(20000); }
        } catch (Exception ignored) { }
        KeepAliveService.start(context);
        try { WebHost.get(context).js("window.__wake && window.__wake()"); } catch (Exception ignored) { }
        KeepAliveService.scheduleWatchdog(context);
    }
}
