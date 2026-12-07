package com.example.carwithin;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;

/**
 * 通知使用权（BIND_NOTIFICATION_LISTENER_SERVICE）：系统特殊权限，没有运行时对话框可以授予，
 * 只能跳到系统设置页让用户手动打开。这里统一收口：状态检测、开关偏好、跳转（尽量直达本服务的详情页）。
 */
public final class NotificationAccess {
    private NotificationAccess() {}

    private static final String PREFS = "notifications";
    private static final String KEY = "notify_banner";

    public static ComponentName component(Context c) {
        return new ComponentName(c, NotificationRelayService.class);
    }

    public static boolean isGranted(Context c) {
        ComponentName cn = component(c);
        if (Build.VERSION.SDK_INT >= 27) {
            android.app.NotificationManager nm =
                (android.app.NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            try { return nm != null && nm.isNotificationListenerAccessGranted(cn); } catch (Exception ignored) {}
        }
        String enabled = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return enabled != null && enabled.contains(cn.flattenToString());
    }

    public static boolean isEnabled(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false);
    }

    public static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply();
        if (on) rebind(c);
    }

    /** 授权后系统一般会自动绑定；已授权但服务还没起来时主动请求一次重绑。 */
    public static void rebind(Context c) {
        try { NotificationListenerService.requestRebind(component(c)); } catch (Exception ignored) {}
    }

    /** 打开系统的“通知使用权”页面；Android 11+ 优先直达本服务，失败再退到列表页。 */
    public static void openSettings(Context c) {
        if (Build.VERSION.SDK_INT >= 30) {
            Intent detail = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS);
            detail.putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component(c));
            detail.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { c.startActivity(detail); return; } catch (Exception ignored) {}
        }
        try {
            Intent list = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
            list.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(list);
        } catch (Exception ignored) {
            try {
                Intent app = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                app.setData(Uri.parse("package:" + c.getPackageName()));
                app.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(app);
            } catch (Exception ignored2) {}
        }
    }
}
