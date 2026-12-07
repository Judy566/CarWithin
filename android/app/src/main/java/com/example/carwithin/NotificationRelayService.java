package com.example.carwithin;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

public final class NotificationRelayService extends NotificationListenerService {

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        if (!NotificationAccess.isEnabled(this)) return;
        if (sbn.getPackageName().equals(getPackageName())) return;
        Notification n = sbn.getNotification();
        if (n == null) return;

        int flags = n.flags;
        // 群聊摘要、常驻通知（音乐/下载/自己前台服务）都不显示，否则会一直刷。
        if ((flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        if ((flags & Notification.FLAG_ONGOING_EVENT) != 0) return;
        if (Build.VERSION.SDK_INT >= 26) {
            String channelId = n.getChannelId();
            if (channelId != null) {
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null) {
                    try {
                        NotificationChannel ch = nm.getNotificationChannel(channelId);
                        if (ch != null && ch.getImportance() <= NotificationManager.IMPORTANCE_MIN) return;
                    } catch (Exception ignored) {}
                }
            }
        }

        Bundle ex = n.extras;
        if (ex == null) return;
        String title = text(ex.getCharSequence(Notification.EXTRA_TITLE));
        String body = text(ex.getCharSequence(Notification.EXTRA_TEXT));
        if (body.isEmpty()) body = text(ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
        if (body.isEmpty()) body = text(ex.getCharSequence(Notification.EXTRA_SUB_TEXT));
        if (title.isEmpty()) title = text(ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
        if (title.isEmpty() && body.isEmpty()) return;

        NotificationBanner.post(appLabel(sbn.getPackageName()), title, body, icon(n));
    }

    private static String text(CharSequence cs) {
        return cs == null ? "" : cs.toString().replace('\n', ' ').trim();
    }

    private String appLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    private Bitmap icon(Notification n) {
        try {
            Drawable d = n.getSmallIcon() == null ? null : n.getSmallIcon().loadDrawable(this);
            if (d == null) return null;
            int size = 96;
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, size, size);
            d.draw(c);
            return bmp;
        } catch (Exception e) {
            return null;
        }
    }
}
