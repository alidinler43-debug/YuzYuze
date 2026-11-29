package com.alidinler.yuzyuze;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Bekçi: 15 dakikada bir servisin ayakta olduğundan emin olur ve bir sonraki kontrolü kurar. */
public class WatchdogReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        KeepAliveService.start(context);
        KeepAliveService.scheduleWatchdog(context);
    }
}
