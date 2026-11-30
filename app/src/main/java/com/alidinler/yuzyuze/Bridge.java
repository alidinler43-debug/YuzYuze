package com.alidinler.yuzyuze;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.os.Handler;
import android.os.Looper;
import android.provider.ContactsContract;
import android.webkit.JavascriptInterface;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;

/** window.Android — sayfanın telefona ulaştığı köprü. JS iş parçacığından çağrılır. */
public class Bridge {
    private final Context app;
    private final WebHost host;
    private final Handler ui = new Handler(Looper.getMainLooper());

    Bridge(Context app, WebHost host) {
        this.app = app;
        this.host = host;
    }

    @JavascriptInterface
    public boolean isForeground() {
        return host.foreground;
    }

    /** Birlikte izle: tam ekran + yan çevir (true) ya da normale dön (false) */
    @JavascriptInterface
    public void watchFullscreen(final boolean on) {
        ui.post(new Runnable() { public void run() { MainActivity a = host.activity(); if (a != null) a.setWatchFullscreen(on); } });
    }

    /** Sayfanın kendi tam ekranından çık (izleme kapanırken) */
    @JavascriptInterface
    public void exitCustomFullscreen() {
        ui.post(new Runnable() { public void run() { MainActivity a = host.activity(); if (a != null) a.hideCustomView(); } });
    }

    /** Ekran açık mı? Kapalıyken kalp atışı gönderilmez (telefon uyusun); sunucu gerekirse dürter. */
    @JavascriptInterface
    public boolean screenOn() {
        try { android.os.PowerManager pm = (android.os.PowerManager) app.getSystemService(Context.POWER_SERVICE); return pm == null || pm.isInteractive(); } catch (Exception e) { return true; }
    }

    private static android.os.PowerManager.WakeLock rxLock;
    /** Uykudayken gelen mesaj/arama işlenene kadar işlemciyi kısa süre (en çok 30 sn) uyanık tut. */
    @JavascriptInterface
    public void wake(int ms) {
        try {
            int t = Math.max(1000, Math.min(30000, ms));
            synchronized (Bridge.class) {
                if (rxLock == null) {
                    android.os.PowerManager pm = (android.os.PowerManager) app.getSystemService(Context.POWER_SERVICE);
                    if (pm == null) return;
                    rxLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "connect:rx");
                    rxLock.setReferenceCounted(false);
                }
                rxLock.acquire(t);
            }
        } catch (Exception ignored) { }
    }

    @JavascriptInterface
    public void notify(final String title, final String body, final String code) {
        ui.post(new Runnable() { public void run() { Notifier.message(app, title, body, code, null); } });
    }

    /** Fotoğraflı mesaj bildirimi (photo: data:image/...;base64 ya da boş) */
    @JavascriptInterface
    public void notify2(final String title, final String body, final String code, final String photo) {
        ui.post(new Runnable() { public void run() { Notifier.message(app, title, body, code, Notifier.decodePhoto(photo)); } });
    }

    @JavascriptInterface
    public void callRinging2(final String name, final String kind, final String photo) {
        ui.post(new Runnable() { public void run() { Notifier.incoming(app, name, kind, Notifier.decodePhoto(photo)); } });
    }

    @JavascriptInterface
    public void share(final String text) {
        ui.post(new Runnable() {
            public void run() {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, text);
                Intent chooser = Intent.createChooser(send, "Davet gönder");
                MainActivity a = host.activity();
                if (a != null) a.startActivity(chooser);
                else { chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); app.startActivity(chooser); }
            }
        });
    }

    @JavascriptInterface
    public boolean hasContactsPermission() {
        return ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
    }

    /** Rehberi JSON olarak verir: [{name, tels:[...]}]. İzin yoksa "" döner ve izni ister. */
    @JavascriptInterface
    public String getContacts() {
        if (!hasContactsPermission()) {
            ui.post(new Runnable() { public void run() { MainActivity a = host.activity(); if (a != null) a.askContactsPermission(); } });
            return "";
        }
        JSONArray out = new JSONArray();
        Cursor c = null;
        try {
            c = app.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{
                            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE LOCALIZED ASC");
            LinkedHashMap<String, JSONObject> byContact = new LinkedHashMap<>();
            if (c != null) {
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    String name = c.getString(1);
                    String num = c.getString(2);
                    if (num == null || id == null) continue;
                    JSONObject o = byContact.get(id);
                    if (o == null) {
                        o = new JSONObject();
                        o.put("name", name == null ? "" : name);
                        o.put("tels", new JSONArray());
                        byContact.put(id, o);
                    }
                    o.getJSONArray("tels").put(num);
                }
            }
            for (JSONObject o : byContact.values()) out.put(o);
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return out.toString();
    }

    @JavascriptInterface
    public void callRinging(final String name, final String kind) {
        ui.post(new Runnable() { public void run() { Notifier.incoming(app, name, kind, null); } });
    }

    @JavascriptInterface
    public void callStop() {
        ui.post(new Runnable() { public void run() { Notifier.cancelIncoming(app); } });
    }

    @JavascriptInterface
    public void callActive(final String kind) {
        ui.post(new Runnable() {
            public void run() {
                Notifier.cancelIncoming(app);
                KeepAliveService.setCall(app, true);
                AudioRouter.start(app, "video".equals(kind));
            }
        });
    }

    @JavascriptInterface
    public void callIdle() {
        ui.post(new Runnable() {
            public void run() {
                Notifier.cancelIncoming(app);
                KeepAliveService.setCall(app, false);
                AudioRouter.stop(app);
            }
        });
    }

    @JavascriptInterface
    public void setSpeaker(final boolean on) {
        ui.post(new Runnable() { public void run() { AudioRouter.speaker(app, on); } });
    }

    @JavascriptInterface
    public boolean isSpeaker() {
        return AudioRouter.isSpeaker(app);
    }

    @JavascriptInterface
    public void keepAwake(final boolean on) {
        ui.post(new Runnable() {
            public void run() {
                host.keepAwake = on;
                MainActivity a = host.activity();
                if (a != null) a.applyKeepAwake();
            }
        });
    }

    /** Arka plan kontrol listesi: pil muafiyeti, bildirim izni, tam ekran arama izni */
    @JavascriptInterface
    public String bgStatus() {
        boolean battery = false, notif = true, fsi = true;
        try { android.os.PowerManager pm = (android.os.PowerManager) app.getSystemService(Context.POWER_SERVICE); battery = pm != null && pm.isIgnoringBatteryOptimizations(app.getPackageName()); } catch (Exception ignored) { }
        try { if (android.os.Build.VERSION.SDK_INT >= 33) notif = ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED; } catch (Exception ignored) { }
        try { if (android.os.Build.VERSION.SDK_INT >= 34) { android.app.NotificationManager nm = app.getSystemService(android.app.NotificationManager.class); fsi = nm == null || nm.canUseFullScreenIntent(); } } catch (Exception ignored) { }
        return "{\"battery\":" + battery + ",\"notif\":" + notif + ",\"fsi\":" + fsi + ",\"brand\":\"" + android.os.Build.MANUFACTURER.replace("\"", "") + "\"}";
    }

    @JavascriptInterface
    public void requestBattery() {
        ui.post(new Runnable() { public void run() {
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:" + app.getPackageName()));
                MainActivity a = host.activity(); if (a != null) a.startActivity(i); else { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); app.startActivity(i); }
            } catch (Exception ignored) { }
        } });
    }

    @JavascriptInterface
    public void requestFullScreen() {
        ui.post(new Runnable() { public void run() {
            try {
                if (android.os.Build.VERSION.SDK_INT < 34) return;
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, android.net.Uri.parse("package:" + app.getPackageName()));
                MainActivity a = host.activity(); if (a != null) a.startActivity(i); else { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); app.startActivity(i); }
            } catch (Exception ignored) { }
        } });
    }

    /** Üreticinin otomatik başlatma / arka plan ekranını açmayı dener; olmazsa uygulama bilgisi sayfası */
    @JavascriptInterface
    public void openBackgroundSettings() {
        ui.post(new Runnable() { public void run() {
            String[][] comps = {
                {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"},
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
                {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"},
                {"com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"},
            };
            MainActivity a = host.activity();
            for (String[] c : comps) {
                try {
                    Intent i = new Intent(); i.setComponent(new android.content.ComponentName(c[0], c[1]));
                    if (a == null) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    if (app.getPackageManager().resolveActivity(i, 0) != null) { if (a != null) a.startActivity(i); else app.startActivity(i); return; }
                } catch (Exception ignored) { }
            }
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + app.getPackageName()));
                if (a != null) a.startActivity(i); else { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); app.startActivity(i); }
            } catch (Exception ignored) { }
        } });
    }

    /* ---------- Dosya kaydetme: JS parça parça (base64) gönderir, telefon galeriye/İndirilenler'e yazar ---------- */
    private java.io.OutputStream fileOut;
    private android.net.Uri fileUri;
    private java.io.File fileTmp;
    private String fileMime;

    @JavascriptInterface
    public boolean fileBegin(String name, String mime, String kind) {
        fileClose();
        try {
            String safe = (name == null || name.trim().isEmpty() ? "dosya" : name).replaceAll("[\\\\/:*?\"<>|]", "_");
            if (safe.length() > 100) safe = safe.substring(safe.length() - 100);
            fileMime = mime == null || mime.isEmpty() ? "application/octet-stream" : mime;
            boolean media = "image".equals(kind) || "video".equals(kind) || "audio".equals(kind);
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, safe);
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, fileMime);
                android.net.Uri coll;
                if ("image".equals(kind)) { coll = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI; cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_PICTURES + "/Connect"); }
                else if ("video".equals(kind)) { coll = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI; cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_MOVIES + "/Connect"); }
                else if ("audio".equals(kind)) { coll = android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI; cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_MUSIC + "/Connect"); }
                else { coll = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI; cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/Connect"); }
                cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
                fileUri = app.getContentResolver().insert(coll, cv);
                if (fileUri == null) return false;
                fileOut = app.getContentResolver().openOutputStream(fileUri);
                return fileOut != null;
            }
            // Android 8–9: uygulamanın kendi dışsal klasörü (FileProvider ile açılır)
            java.io.File dir = new java.io.File(app.getExternalFilesDir(null), media ? "medya" : "belgeler");
            dir.mkdirs();
            fileTmp = new java.io.File(dir, System.currentTimeMillis() + "_" + safe);
            fileOut = new java.io.FileOutputStream(fileTmp);
            return true;
        } catch (Exception e) {
            fileClose();
            return false;
        }
    }

    @JavascriptInterface
    public boolean fileChunk(String b64) {
        try {
            if (fileOut == null) return false;
            fileOut.write(android.util.Base64.decode(b64, android.util.Base64.DEFAULT));
            return true;
        } catch (Exception e) { return false; }
    }

    /** Yazmayı bitirir, dosyanın adresini döner ("" başarısız). */
    @JavascriptInterface
    public String fileEnd() {
        try {
            if (fileOut == null) return "";
            fileOut.flush(); fileOut.close(); fileOut = null;
            if (fileUri != null && android.os.Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
                app.getContentResolver().update(fileUri, cv, null, null);
                String u = fileUri.toString(); fileUri = null; return u;
            }
            if (fileTmp != null) {
                android.net.Uri u = androidx.core.content.FileProvider.getUriForFile(app, app.getPackageName() + ".files", fileTmp);
                if (fileMime != null && fileMime.startsWith("image/") || fileMime != null && fileMime.startsWith("video/")) {
                    try { android.media.MediaScannerConnection.scanFile(app, new String[]{fileTmp.getAbsolutePath()}, new String[]{fileMime}, null); } catch (Exception ignored) { }
                }
                fileTmp = null; return u.toString();
            }
            return "";
        } catch (Exception e) {
            fileClose();
            return "";
        }
    }

    private void fileClose() {
        try { if (fileOut != null) fileOut.close(); } catch (Exception ignored) { }
        fileOut = null;
        try { if (fileUri != null && android.os.Build.VERSION.SDK_INT >= 29) app.getContentResolver().delete(fileUri, null, null); } catch (Exception ignored) { }
        fileUri = null; fileTmp = null;
    }

    /** Kaydedilmiş dosyayı sistemdeki uygun uygulamayla açar. */
    @JavascriptInterface
    public void openFile(final String uri, final String mime) {
        ui.post(new Runnable() { public void run() {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(android.net.Uri.parse(uri), mime == null || mime.isEmpty() ? "*/*" : mime);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                MainActivity a = host.activity();
                Intent ch = Intent.createChooser(i, "Aç");
                if (a != null) a.startActivity(ch); else { ch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); app.startActivity(ch); }
            } catch (Exception ignored) { }
        } });
    }

    /** Titreşim deseni: "300,120,300" (ms: titre, bekle, titre…) */
    @JavascriptInterface
    public void vibrate(final String csv) {
        ui.post(new Runnable() { public void run() {
            try {
                String[] parts = (csv == null ? "200" : csv).split(",");
                long[] pat = new long[parts.length + 1]; pat[0] = 0;
                for (int i = 0; i < parts.length; i++) pat[i + 1] = Math.max(0, Math.min(3000, Long.parseLong(parts[i].trim())));
                android.os.Vibrator v;
                if (android.os.Build.VERSION.SDK_INT >= 31) { android.os.VibratorManager vm = (android.os.VibratorManager) app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE); v = vm == null ? null : vm.getDefaultVibrator(); }
                else v = (android.os.Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
                if (v == null || !v.hasVibrator()) return;
                if (pat.length == 2 && pat[1] == 0) { v.cancel(); return; } // "0" → durdur
                v.vibrate(android.os.VibrationEffect.createWaveform(pat, -1));
            } catch (Exception ignored) { }
        } });
    }

    /* ---------- Birlikte izle: web sayfası oynatıcısı (CSS piksel → cihaz pikseli) ---------- */
    private int dp(double css) { return (int) Math.round(css * app.getResources().getDisplayMetrics().density); }

    @JavascriptInterface
    public boolean webSupported() { return true; }

    @JavascriptInterface
    public void webOpen(final String url, final double top, final double bottom) {
        ui.post(new Runnable() { public void run() {
            MainActivity a = host.activity(); if (a == null || url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return;
            WebPlayer.open(a, a.holder(), url, dp(top), dp(bottom));
        } });
    }

    @JavascriptInterface
    public void webBounds(final double top, final double bottom) {
        ui.post(new Runnable() { public void run() { WebPlayer.bounds(dp(top), dp(bottom)); } });
    }

    @JavascriptInterface
    public void webShow(final boolean on) {
        ui.post(new Runnable() { public void run() { WebPlayer.show(on); } });
    }

    @JavascriptInterface
    public void webCmd(final String json) {
        ui.post(new Runnable() { public void run() { WebPlayer.cmd(json); } });
    }

    @JavascriptInterface
    public void webClose() {
        ui.post(new Runnable() { public void run() { WebPlayer.close(); } });
    }

    @JavascriptInterface
    public void bringToFront() {
        ui.post(new Runnable() {
            public void run() {
                if (host.activity() != null) return;
                Intent i = new Intent(app, MainActivity.class);
                i.setAction(MainActivity.ACT_SHOW);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                try { app.startActivity(i); } catch (Exception ignored) { }
            }
        });
    }
}
