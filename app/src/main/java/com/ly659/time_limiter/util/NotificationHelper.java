package com.ly659.time_limiter.util;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.ly659.time_limiter.R;
import com.ly659.time_limiter.receiver.NotificationActionReceiver;
import com.ly659.time_limiter.ui.MainActivity;

import java.util.HashMap;

/**
 * 通知构建与发送。
 */
public class NotificationHelper {

    public static final String CH_GUARD = "guard_status";   // 常驻计时通知
    public static final String CH_ALERT = "time_up";        // 超时提醒

    /// 守护常驻通知ID（注意必须<1010，以免和冷静常驻通知ID重复）
    public static final int ID_GUARD = 1001;
    /// 弹出式通知的ID（注意必须<1010，以免和冷静常驻通知ID重复）
    public static final int ID_ALERT = 1002;
    /// 每次冷静的App包名对应一个冷静常驻通知ID，存储在这里。冷静期结束，键值对即刻删除。
    public static HashMap<String, Integer> ID_COOLDOWN;

    /// 上一个冷静期的通知ID（用于创建新的）
    private static int previousNotificationId = 1010;

    public static final String ACTION_STOP_TIMING = "com.ly659.time_limiter.STOP_TIMING";

    public static void createChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;

        NotificationChannel guard = new NotificationChannel(
                CH_GUARD, ctx.getString(R.string.ch_guard), NotificationManager.IMPORTANCE_LOW);
        guard.setDescription(ctx.getString(R.string.ch_guard_desc));
        guard.setShowBadge(false);
        guard.setSound(null, null);
        nm.createNotificationChannel(guard);

        NotificationChannel alert = new NotificationChannel(
                CH_ALERT, ctx.getString(R.string.ch_alert), NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription(ctx.getString(R.string.ch_alert_desc));
        alert.enableVibration(true);
        nm.createNotificationChannel(alert);
    }

    private static PendingIntent openApp(Context ctx) {
        Intent i = new Intent(ctx, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(ctx, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * 构建后台守护常驻通知。此通知有以下2种显示：<br>
     * - 常规通知：显示“当前没有被限制的应用”<br>
     * - 剩余时长通知：显示当前应用的剩余使用时长<br>
     *
     * @param appLabel   当前正在使用的目标 App 名称
     * @param remaining  剩余时长（毫秒）
     * @param total      总时长（毫秒）
     * @param limitShown 秒级刷新模式（true 显示 mm:ss）
     */
    public static Notification buildGuardNotification(Context ctx, String appLabel,
                                                      long remaining, long total,
                                                      boolean limitShown) {
        int percent = total <= 0 ? 0 : (int) Math.min(100, remaining * 100 / total);
        String title = appLabel == null
                ? ctx.getString(R.string.notif_idle_title)
                : ctx.getString(R.string.notif_using_title, appLabel);
        String text = appLabel == null
                ? ctx.getString(R.string.notif_idle_text)
                : ctx.getString(R.string.notif_remaining, TimeFormat.hms(remaining));

        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CH_GUARD)
                .setSmallIcon(R.drawable.ic_timer)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openApp(ctx))
                .setOngoing(true)           // 常驻通知（不能被划掉）
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);

        if (appLabel != null) {
            b.setProgress(100, percent, false);
            if (!limitShown && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                b.setSubText(TimeFormat.hms(remaining));
            }
            Intent stop = new Intent(ctx, NotificationActionReceiver.class)
                    .setAction(ACTION_STOP_TIMING);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 1, stop,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.addAction(new NotificationCompat.Action.Builder(
                    androidx.core.graphics.drawable.IconCompat.createWithResource(
                            ctx, R.drawable.ic_stop),
                    ctx.getString(R.string.action_finish_early), pi).build());
        }
        return b.build();
    }

    /**
     *
     * 如果pkg已存在，返回它对应的冷却期通知ID。否则，新增一个新的冷静期通知ID，并返回。
     * @param pkg 应用包名
     * @return 新ID
     */
    public static int getNewCoolDownNotificationID(@NonNull String pkg) {
        // 初始化数组
        if (ID_COOLDOWN == null) {
            ID_COOLDOWN = new HashMap<>();
        }

        Integer id = ID_COOLDOWN.get(pkg);
        if (id != null) {
            // 数组中已经存在这个键和值：直接返回这个值
            return id;
        } else {
            // 向数组中添加一个数字，比数组中最后一个数字大1
            int newId = NotificationHelper.previousNotificationId + 1;
            ID_COOLDOWN.put(pkg, newId);
            previousNotificationId++;

            // 返回添加的数字
            return newId;
        }
    }

    /**
     * 删除冷却常驻通知，并删除记录的冷却期通知ID。
     * @param pkg 应用包名
     */
    public static void removeCooldownNotification(Context ctx, @NonNull String pkg) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        Integer id = ID_COOLDOWN.get(pkg);
        if (id != null) {
            nm.cancel(id);          // 取消通知
            ID_COOLDOWN.remove(pkg);        // 删除键值对
        }
    }

    /**
     * 构建冷静期剩余时长常驻显示通知。
     * 此通知与守护通知共用一个通道。
     * @param appLabel 应用显示名称
     * @param total 冷静期总时长（毫秒）
     * @param remaining 剩余时长（毫秒）
     * @return 通知对象
     */
    public static Notification buildCoolDownNotification(Context ctx, @NonNull String appLabel,
                                                         long total, long remaining) {

        NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, CH_GUARD)
                .setSmallIcon(R.drawable.ic_timer)      // 通知图标
                .setContentTitle(appLabel + " 使用限制")
                .setContentText("请等待冷静期结束后继续使用")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);

        int percent = total <= 0 ?
                0 : (int) Math.min(100, remaining * 100 / total);    // 计算进度条显示的百分比

        // 进度条
        builder.setProgress(100, percent, false);

        // 剩余时间显示
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            builder.setSubText(TimeFormat.hms(remaining));
        }

        return builder.build();
    }

    /** 显示超时提醒通知。此重载适用于单次使用时间用完后，进入冷静期时。
     * @param packageName App包名
     * @param appLabel App显示名称
     * @param cooldownMs 冷静期时长（毫秒）
     */
    public static void showTimeUpNotification(Context ctx, String packageName,
                                              String appLabel, long cooldownMs) {
        Intent i = new Intent(ctx, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("focus_pkg", packageName);
        PendingIntent pi = PendingIntent.getActivity(ctx, 10, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String cd = cooldownMs > 0 ? TimeFormat.human(cooldownMs) : "";
        String text = TextUtils.isEmpty(cd)
                ? ctx.getString(R.string.notif_timeup_text, appLabel)
                : ctx.getString(R.string.notif_timeup_text_cooldown, appLabel, cd);

        Notification n = new NotificationCompat.Builder(ctx, CH_ALERT)
                .setSmallIcon(R.drawable.ic_timer)
                .setContentTitle(ctx.getString(R.string.notif_timeup_title))
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .build();
        try {
            NotificationManagerCompat.from(ctx).notify(ID_ALERT, n);
        } catch (SecurityException ignored) {
            // 未授予通知权限
        }
    }

    /** 显示超时提醒通知。此重载适用于单日全部时间用完后。
     * @param packageName App包名
     * @param appLabel App显示名称
     */
    public static void showTimeUpNotification(Context ctx, String packageName,
                                              String appLabel) {
        Intent i = new Intent(ctx, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("focus_pkg", packageName);
        PendingIntent pi = PendingIntent.getActivity(ctx, 10, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);


        String text = appLabel + " 今日时间已用完，明天再来吧~~~";

        Notification n = new NotificationCompat.Builder(ctx, CH_ALERT)
                .setSmallIcon(R.drawable.ic_timer)
                .setContentTitle(ctx.getString(R.string.notif_timeup_title))
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .build();
        try {
            NotificationManagerCompat.from(ctx).notify(ID_ALERT, n);
        } catch (SecurityException ignored) {
            // 未授予通知权限
        }
    }
    public static void cancel(Context ctx, int id) {
        NotificationManagerCompat.from(ctx).cancel(id);
    }
}
