package com.alidinler.yuzyuze;

import android.Manifest;
import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.util.Base64;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.Person;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.drawable.IconCompat;

public final class Notifier {
    public static final int ID_LINK = 1;
    public static final int ID_CALL = 2;
    private static final int FLAGS = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;

    private Notifier() { }

    private static PendingIntent open(Context c, String action, String code, int req) {
        Intent i = new Intent(c, MainActivity.class);
        i.setAction(action);
        if (code != null) i.putExtra("code", code);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(c, req, i, FLAGS);
    }

    static boolean canNotify(Context c) {
        return Build.VERSION.SDK_INT < 33
                || ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    /** Ön plan servisinin bildirimi: boştayken en düşük önem (durum çubuğu ve kilit ekranında görünmez),
     *  görüşme sürerken "süren arama" bildirimi (kapat düğmeli). */
    public static Notification link(Context c, boolean inCall) {
        if (inCall) {
            Intent hang = new Intent(c, KeepAliveService.class).setAction(KeepAliveService.A_HANGUP);
            PendingIntent hangPi = PendingIntent.getForegroundService(c, 5, hang, FLAGS);
            NotificationCompat.Builder b = new NotificationCompat.Builder(c, App.CH_ONGOING)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("Yüz Yüze · görüşme sürüyor")
                    .setContentText("Dokunarak görüşmeye dön")
                    .setOngoing(true)
                    .setSilent(true)
                    .setShowWhen(true).setUsesChronometer(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setContentIntent(open(c, MainActivity.ACT_SHOW, null, 0));
            try { b.setStyle(NotificationCompat.CallStyle.forOngoingCall(new Person.Builder().setName("Yüz Yüze").build(), hangPi)); }
            catch (Exception e) { b.addAction(0, "Kapat", hangPi); }
            return b.build();
        }
        return new NotificationCompat.Builder(c, App.CH_LINK)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Yüz Yüze")
                .setContentText("Arka planda bağlı")
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(open(c, MainActivity.ACT_SHOW, null, 0))
                .build();
    }

    /** data:image/...;base64 → Bitmap (küçük profil fotoğrafı) */
    public static Bitmap decodePhoto(String dataUrl) {
        try {
            if (dataUrl == null || dataUrl.length() < 40 || !dataUrl.startsWith("data:image/")) return null;
            int i = dataUrl.indexOf(',');
            if (i < 0 || dataUrl.length() > 200000) return null;
            byte[] bytes = Base64.decode(dataUrl.substring(i + 1), Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Exception e) {
            return null;
        }
    }

    /** Fotoğrafı yuvarlak kırp (bildirim büyük simgesi için) */
    static Bitmap circle(Bitmap src) {
        try {
            int s = Math.min(src.getWidth(), src.getHeight());
            Bitmap out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(out);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            cv.drawCircle(s / 2f, s / 2f, s / 2f, p);
            p.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
            int left = (src.getWidth() - s) / 2, top = (src.getHeight() - s) / 2;
            cv.drawBitmap(src, new Rect(left, top, left + s, top + s), new Rect(0, 0, s, s), p);
            return out;
        } catch (Exception e) {
            return src;
        }
    }

    static Person person(String name, String key, Bitmap photo) {
        Person.Builder pb = new Person.Builder().setName(name == null || name.isEmpty() ? "Yüz Yüze" : name).setImportant(true);
        if (key != null) pb.setKey(key);
        if (photo != null) { try { pb.setIcon(IconCompat.createWithBitmap(circle(photo))); } catch (Exception ignored) { } }
        return pb.build();
    }

    public static void message(Context c, String title, String body, String code, Bitmap photo) {
        if (!canNotify(c)) return;
        int id = code == null || code.isEmpty() ? 100 : ("m" + code).hashCode();
        Person me = new Person.Builder().setName("Ben").build();
        Person sender = person(title, code, photo);
        NotificationCompat.MessagingStyle style = new NotificationCompat.MessagingStyle(me)
                .addMessage(body, System.currentTimeMillis(), sender);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, App.CH_MSG)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(style)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setContentIntent(open(c, MainActivity.ACT_OPEN, code, id));
        if (photo != null) b.setLargeIcon(circle(photo));
        if (code != null && !code.isEmpty()) b.setShortcutId("yy-" + code);
        NotificationManagerCompat.from(c).notify(id, b.build());
    }

    public static void incoming(Context c, String name, String kind, Bitmap photo) {
        if (!canNotify(c)) return;
        boolean video = "video".equals(kind);
        Intent decline = new Intent(c, KeepAliveService.class).setAction(KeepAliveService.A_DECLINE);
        PendingIntent declinePi = PendingIntent.getForegroundService(c, 3, decline, FLAGS);
        PendingIntent answerPi = open(c, MainActivity.ACT_ANSWER, null, 4);
        PendingIntent show = open(c, MainActivity.ACT_SHOW, null, 2);
        Person caller = person(name, null, photo);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, App.CH_CALL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(name)
                .setContentText(video ? "Görüntülü arıyor…" : "Sesli arıyor…")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setFullScreenIntent(show, true)
                .setContentIntent(show);
        if (photo != null) b.setLargeIcon(circle(photo));
        try {
            NotificationCompat.CallStyle style = NotificationCompat.CallStyle.forIncomingCall(caller, declinePi, answerPi);
            style.setIsVideo(video);
            b.setStyle(style);
        } catch (Exception e) {
            b.addAction(0, "Reddet", declinePi).addAction(0, "Cevapla", answerPi);
        }
        NotificationManagerCompat.from(c).notify(ID_CALL, b.build());
    }

    public static void cancelIncoming(Context c) {
        NotificationManagerCompat.from(c).cancel(ID_CALL);
    }
}
