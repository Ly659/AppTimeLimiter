package com.ly659.time_limiter.service;

import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.ly659.time_limiter.data.LimitRepository;
import com.ly659.time_limiter.data.Rule;
import com.ly659.time_limiter.data.UsageState;
import com.ly659.time_limiter.util.AppInfoUtil;
import com.ly659.time_limiter.util.NotificationHelper;

/**
 * 后台守护服务，该服务包括本软件的核心功能。<br>
 * <br>
 * 一、核心业务逻辑：<br>
 *      1. 轮询前台应用，发现目标 App 时开始计时；<br>
 *      2. 常驻通知显示剩余时间（秒级刷新，带手动结束按钮）；<br>
 *      3. 时长用尽时弹窗提醒并强制退出目标 App，进入冷静期；<br>
 * <br>
 * 二、服务生命周期：<br>
 *      1. 创建服务：当“限制的应用列表”有至少一个App，且”使用守护”总开关打开；<br>
 *      2. 销毁服务：关闭“使用守护”总开关。<br>
 * <br>
 *
 */
public class GuardService extends Service {

    private static final String TAG = "GuardService";
    public static final String ACTION_START = "com.ly659.time_limiter.action.START";
    public static final String ACTION_STOP = "com.ly659.time_limiter.action.STOP";
    public static final String ACTION_FINISH_SESSION = "com.ly659.time_limiter.action.FINISH_SESSION";
    public static final String ACTION_TICK_ONCE = "com.ly659.time_limiter.action.TICK_ONCE";

    /** 前台检测App剩余时间的轮询间隔 */
    private static final long POLL_INTERVAL_MS = 700;
    /** 通知刷新间隔（毫秒） */
    private static final long NOTIFY_INTERVAL_MS = 5000;
    /** 一次 tick 中最多计入的时长，防止休眠唤醒后被一次性计入 */
    private static final long MAX_TICK_MS = 3000;
    /** 与 UsageStats 对账的时间窗口（必须大于对账间隔 15s） */
    private static final long REALIGN_WINDOW_MS = 60 * 1000L;

    /** 标记此服务是否启动。
     * 仅第一次启动服务前（没有被杀掉重新启动）以及服务销毁后，此值为假。 */
    private static volatile boolean isRunning = false;
    private Handler handler;
    private LimitRepository repo;
    private UsageStatsManager usm;
    private ActivityManager am;
    private WindowManager windowManager;

    /// 当前正在使用的目标 App 包名（null 表示没有）
    private String currentPkg;
    /// 当前正在使用的目标 App 显示名称
    private String currentLabel;
    /// 从系统开机到会话开始的时间（毫秒）
    private long sessionStartElapsed;
    private long lastRealignMs;
    private long lastNotifyMs;
    private long lastLoggedUsageMs;
    private String lastForeground;
    

    public static boolean isRunning() {
        return isRunning;
    }

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, GuardService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, GuardService.class).setAction(ACTION_STOP);
        ctx.startService(i);
    }

    /** 通知栏按钮：提前结束本轮计时 */
    public static void finishSession(Context ctx) {
        Intent i = new Intent(ctx, GuardService.class).setAction(ACTION_FINISH_SESSION);
        ctx.startService(i);
    }


    // ========================= 生命周期方法 ========================== //
    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        repo = LimitRepository.get();
        repo.init(this);
        usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // intent为null说明服务不是第一次启动了（而是系统杀掉后自动重启）
        String action = intent == null ? ACTION_START : intent.getAction();

        // 关闭服务
        if (ACTION_STOP.equals(action)) {   // 规避空指针，这里调用常量的equals方法
            stopSelfSafely();
            return START_NOT_STICKY;
        }
        // 结束当前会话（用户手动点击“结束使用”）
        if (ACTION_FINISH_SESSION.equals(action)) {
            finishCurrentSession();
            return START_STICKY;
        }

        // 构建通知对象（提升前台服务需要）
        Notification n = NotificationHelper.buildGuardNotification(this, null, 0, 0, false);
        // 提升为前台服务
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14 及以上：需要指定前台服务类型
            startForeground(NotificationHelper.ID_GUARD, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            // Android 14 以下
            startForeground(NotificationHelper.ID_GUARD, n);
        }

        // 1. 当前是第一次启动：初始化，使服务正式启动
        if (!isRunning) {
            isRunning = true;
            Log.i(TAG, "service started");
            handler.removeCallbacks(tickRunnable);  // 删除已经存在的任务，避免任务重叠
            handler.post(tickRunnable);             // 新增后台任务，监控目标App（核心功能）
        }
        // 2. 当前是被结束了一次后重新启动：
        if (ACTION_TICK_ONCE.equals(action)) {
            handler.post(tickRunnable);             // 重新新增后台任务
        }

        // 服务被杀后，自动重新启动（即重新调用此方法，新传入的intent参数为null）
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        handler.removeCallbacksAndMessages(null);
        if (currentPkg != null) {
            commitUsage();
        }
        Log.i(TAG, "service destroyed");
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        // 用户从最近任务划掉本 App 后，守护应当继续
        if (repo.isGuardEnabled()) {
            Intent restart = new Intent(this, GuardService.class).setAction(ACTION_START);
            PendingIntent pi = PendingIntent.getService(this, 99, restart,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            android.app.AlarmManager alarmMgr =
                    (android.app.AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (alarmMgr != null) {
                alarmMgr.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 1000, pi);
            }
        }
    }

    private void stopSelfSafely() {
        if (currentPkg != null) commitUsage();
        isRunning = false;
        NotificationHelper.cancel(this, NotificationHelper.ID_GUARD);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }


    // =========================== 主循环 =========================== //

    // 核心代码！！！用于后台循环检查所有限制的App，并在已经用完使用时间时关闭
    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                checkOnce();
                Log.i(TAG, "tick once");
            } catch (Exception e) {
                Log.e(TAG, "tick error", e);
            }

            // 隔POLL_INTERVAL_MS后再重新执行此Runnable
            handler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private void checkOnce() {
        long now = System.currentTimeMillis();
        boolean isScreenOn = isScreenOn();

        // 屏幕熄灭时不计时：把当前会话的计时基准往后推
        if (!isScreenOn) {
            if (currentPkg != null) {
                sessionStartElapsed = SystemClock.elapsedRealtime();
            }
            Log.i(TAG, "Screen isn't on");
            return;
        }

        // ========== 以下是没有熄屏时执行的代码 ========== //
        String fg = getForegroundPackage();
        if (fg == null) return;

        // 1. 累计用量
        commitUsage();

        if (currentPkg != null) {
            // 每 15 秒做一次与 UsageStats 的对账，修正轮询误差
            if (now - lastRealignMs > 15000) {
                realignWithUsageStats(now);
                lastRealignMs = now;
            }
        }

        // 判断是否该踢出App
        Rule fgRule = repo.findRule(fg);
        if (fgRule != null && fgRule.enabled) {

            // 用完了单日时长后发现目标App启动：直接踢出
            if (currentPkg != null) {
                Rule rule = repo.findRule(currentPkg);
                if (rule != null) {
                    UsageState st = repo.getState(this, currentPkg);
                    if (st.usedMs >= rule.dailyLimitMs) {
                        onLimitReached(currentPkg, rule);
                        return;
                    }
                }
            }

            UsageState fgState = repo.getState(this, fg);

            // 冷静期刚刚结束：保存此刻的usedMs
            if (fgState.cooldownUntil > 0 && !fgState.isCoolingDown(now)) {
                Log.i(TAG, "Cooldown over");
                repo.clearCooldown(this, fg);       // 结束冷静
                fgState.usedMs_lastCooldownEnded = fgState.usedMs;
                NotificationHelper.removeCooldownNotification(this, fg);     // 删除冷却期通知
                //fgState.cooldownUntil = 0;    // 复位冷静时间，保证每次冷静期结束只执行一次此if分支 clearCooldown已经实现

                Log.i(TAG,  fg + " cooldown over");
            }
            // 冷却期内发现目标App启动：直接踢出
            else if (fgState.isCoolingDown(now)) {
                if (!fg.equals(currentPkg)) currentLabel = fgRule.appLabel;
                coolDownKick(fg, fgRule);
                return;
            }
            // 达到单次的使用时长：关闭App，进入冷静期；冷静期过后才能继续使用
            else if (fgState.isOnceUsedUp(fgRule.onceLimitMs)) {
                //kickApp(fg);
                onLimitReached(fg, fgRule);

            }
        }

        // 前台应用变化（用户切换应用）的处理逻辑
        if (!fg.equals(lastForeground)) {
            onForegroundChanged(fg);
            lastForeground = fg;
        }

        // 4. 刷新通知显示
        if (now - lastNotifyMs >= NOTIFY_INTERVAL_MS) {
            lastNotifyMs = now;

            // 常驻通知
            updateNotification();
            // 冷却通知（若有）
            if (NotificationHelper.ID_COOLDOWN == null) return;     // 没有一个应用在冷静

            for (String appPkg : NotificationHelper.ID_COOLDOWN.keySet()) {
                Rule appRule = repo.findRule(appPkg);
                UsageState appState = repo.getState(this, appPkg);

                if (appState.remainingCooldown(now) == 0) Log.i(TAG, appState.cooldownUntil + " &&& "+ appState.usedMs + " &&& "+ appState.usedMs_lastCooldownEnded  + " &&& " + now);
                Notification appNotify = NotificationHelper.buildCoolDownNotification
                        (this, appRule.appLabel, appRule.cooldownMs, appState.remainingCooldown(now));
                try {
                    android.app.NotificationManager nm = (android.app.NotificationManager)
                            getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null)
                        nm.notify(NotificationHelper.getNewCoolDownNotificationID(appPkg), appNotify);
                } catch (Exception e) {
                    Log.e(TAG, "cooldown notify refresh failed", e);
                }
            }
        }
    }

    /**
     * 此方法负责在用户切换前台应用时（例如：从桌面打开App，或切到后台等），开始或停止计时。
     * @param fg 切换后，新前台应用的包名
     */
    private void onForegroundChanged(String fg) {
        Log.i(TAG, "onForegroundChanged");

        // 尝试获取该新前台App的限制规则
        Rule rule = repo.findRule(fg);
        boolean target = rule != null && rule.enabled;

        // 1. 如果新App不是被限制的App：说明用户暂停使用限制的App，停止计时
        if (!target) {
            if (currentPkg != null) {
                Log.i(TAG, "session end by switch or setting changes: " + currentPkg);
                commitUsage();
                clearSession();
            }
            updateNotification();
            return;
        }

        // 2. 如果新App是限制的App：说明用户开始使用被限制的App
        //    需要进一步判断当前能不能继续使用
        long now = System.currentTimeMillis();
        UsageState st = repo.getState(this, fg);

        // （1）冷却期内打开 → 立即踢出
        if (st.isCoolingDown(now)) {
            return;
        }
        // （2）今日额度已用尽 → 立即踢出
        if (st.usedMs >= rule.dailyLimitMs) {
            return;
        }

        // （3）用完单次时长：立即踢出
        if (st.isOnceUsedUp(rule.onceLimitMs)) {
            return;
        }

        // （4）还有剩余使用时间：开始继续计时
        if (currentPkg != null && !currentPkg.equals(fg)) {
            commitUsage();
        }
        currentPkg = fg;
        currentLabel = rule.appLabel != null ? rule.appLabel : AppInfoUtil.getLabel(this, fg);
        sessionStartElapsed = SystemClock.elapsedRealtime();
        lastRealignMs = now;
        lastLoggedUsageMs = st.usedMs;
        Log.i(TAG, "session start: " + fg + " used=" + st.usedMs);
        updateNotification();
    }

    private void clearSession() {
        currentPkg = null;
        currentLabel = null;
        sessionStartElapsed = 0;
        lastLoggedUsageMs = 0;
    }

    /** 返回手机是否处于亮屏状态。 */
    private boolean isScreenOn() {
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 计算从上一次调用此方法到现在，currentPkg对应App的使用时长，校验合法后存入repo。
     */
    private void commitUsage() {
        if (currentPkg == null) return;
        long elapsed = SystemClock.elapsedRealtime();
        long tickMs = Math.max(0, Math.min(elapsed - sessionStartElapsed, MAX_TICK_MS));
        if (tickMs > 0) repo.addUsage(this, currentPkg, tickMs);
        sessionStartElapsed = elapsed;
    }

    /**
     * 与 UsageStats 对账：UsageStats 记录的是真实的前台时长，
     * 取最近 60 秒窗口的差值，把轮询漏计的时长补上（只补正，不扣减）。
     * 注意：窗口必须大于对账间隔，否则两次对账会重复计算同一段时间。
     */
    private void realignWithUsageStats(long now) {
        if (usm == null || currentPkg == null) return;
        long begin = now - REALIGN_WINDOW_MS;
        long statsMs = queryForegroundTime(currentPkg, begin, now);
        long repoNow = repo.getUsedMs(this, currentPkg);
        long repoDelta = repoNow - lastLoggedUsageMs;
        if (repoDelta < 0) return;
        long diff = statsMs - repoDelta;
        // 只有明显漏计才补，且最多补一个窗口长度
        if (diff > 5000) {
            repo.addUsage(this, currentPkg, Math.min(diff, REALIGN_WINDOW_MS));
            Log.i(TAG, "realign +" + diff + "ms for " + currentPkg);
        }
        lastLoggedUsageMs = repo.getUsedMs(this, currentPkg);
    }

    private long queryForegroundTime(String pkg, long begin, long end) {
        try {
            UsageEvents events = usm.queryEvents(begin, end);
            if (events == null) return 0;
            UsageEvents.Event e = new UsageEvents.Event();
            long lastResume = -1;
            long total = 0;
            while (events.hasNextEvent()) {
                events.getNextEvent(e);
                if (e.getPackageName() == null || !e.getPackageName().equals(pkg)) continue;
                int type = e.getEventType();
                boolean resume = type == UsageEvents.Event.MOVE_TO_FOREGROUND
                        || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        && type == UsageEvents.Event.ACTIVITY_RESUMED);
                boolean pause = type == UsageEvents.Event.MOVE_TO_BACKGROUND
                        || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        && type == UsageEvents.Event.ACTIVITY_PAUSED);
                if (resume) {
                    lastResume = e.getTimeStamp();
                } else if (pause && lastResume > 0) {
                    total += Math.max(0, e.getTimeStamp() - lastResume);
                    lastResume = -1;
                }
            }
            if (lastResume > 0) total += Math.max(0, end - lastResume);
            return total;
        } catch (Exception ex) {
            return 0;
        }
    }

    /** 取当前前台应用包名。
     * @return 当前前台应用包名。若系统不兼容，可能返回 null。
     */
    private String getForegroundPackage() {
        // 方式一：UsageStats（Android 5.0+，需要“使用情况访问权限”）
        if (usm != null) {
            long now = System.currentTimeMillis();
            UsageEvents events = usm.queryEvents(now - 60 * 60 * 1000L, now);
            if (events != null) {
                UsageEvents.Event e = new UsageEvents.Event();
                String latest = null;
                long latestTs = 0;
                while (events.hasNextEvent()) {
                    events.getNextEvent(e);
                    int type = e.getEventType();
                    boolean fgEvent = type == UsageEvents.Event.MOVE_TO_FOREGROUND
                            || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                            && type == UsageEvents.Event.ACTIVITY_RESUMED);
                    if (fgEvent && e.getTimeStamp() >= latestTs) {
                        latestTs = e.getTimeStamp();
                        latest = e.getPackageName();
                    }
                }
                if (latest != null) return latest;
            }
        }
        // 方式二：旧接口兜底（Android 5.x 部分机型可用）
        try {
            if (am != null) {
                java.util.List<ActivityManager.RunningAppProcessInfo> procs =
                        am.getRunningAppProcesses();
                if (procs != null) {
                    for (ActivityManager.RunningAppProcessInfo p : procs) {
                        if (p.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                            return p.processName;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ---------------------------------------------------------------- 通知刷新

    /**
     * 此方法负责刷新常驻通知栏的剩余时间显示通知。
     */
    private void updateNotification() {
        Notification n;
        if (currentPkg != null) {
            Rule rule = repo.findRule(currentPkg);
            long total = rule == null ? 0 : rule.dailyLimitMs;
            long remaining = repo.getRemainingMs(this, currentPkg);
            n = NotificationHelper.buildGuardNotification(this, currentLabel, remaining, total, true);
        } else {
            n = NotificationHelper.buildGuardNotification(this, null, 0, 0, false);
        }
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NotificationHelper.ID_GUARD, n);
        } catch (Exception e) {
            Log.e(TAG, "notify failed", e);
        }
    }

    // ---------------------------------------------------------------- 拦截

    /**
     * 当App达到使用限制（单次时间用完，或者当日时间全部用完）时，调用此方法。
     * @param pkg 该App的包名
     * @param rule 该App的限制策略
     */
    private void onLimitReached(String pkg, Rule rule) {
        // 获取目标App的使用状态（剩余时间等）
        UsageState st = repo.getState(this, pkg);
        String label = currentLabel != null ? currentLabel : AppInfoUtil.getLabel(this, pkg);

        // 判断：当前是否已经用完单日最大时长
        if (st.usedMs < rule.dailyLimitMs) {
            // 1. 尚未用完：进入冷静期
            long cooldownMs = Math.max(0, rule.cooldownMs);
            repo.setCooldown(this, pkg, System.currentTimeMillis() + cooldownMs);
            kickApp(pkg);

            // 冷却期 弹出式通知
            NotificationHelper.showTimeUpNotification(this, pkg, label, cooldownMs);

            // 冷静期 常驻通知
            Notification coolDownNotify = NotificationHelper.buildCoolDownNotification
                    (this, label, rule.cooldownMs, st.remainingCooldown(System.currentTimeMillis()));
            try {
                android.app.NotificationManager nm =
                        (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NotificationHelper.getNewCoolDownNotificationID(pkg), coolDownNotify);

            } catch (Exception e) {
                Log.e(TAG, "cooldown notify failed", e);
            }

            Log.i(TAG, "limit reached: " + pkg + ", cooldown=" + cooldownMs);

        } else {
            // 2. 已经用完：直接踢出App，明天再来
            kickApp(pkg);
            NotificationHelper.showTimeUpNotification(this, pkg, label);
            NotificationHelper.removeCooldownNotification(this, pkg);     // 尝试删除冷却期通知（没什么用，已移除也没关系）
            Log.i(TAG, "limit reached: " + pkg + ", All time used up.");
        }

        // 先把本轮用量刷盘
        commitUsage();      // 提交App使用时长
        clearSession();     // 复位
        updateNotification();

    }

    /**
     * 在冷静期内打开目标App时，调用此函数，踢出该App并显示通知。
     */
    private void coolDownKick(@NonNull String pkg, @NonNull Rule rule) {
        if (pkg.equals(currentPkg)) clearSession();
        kickApp(pkg);

        // 显示进入冷静期的通知
        long remain = rule.cooldownMs;
        String label = rule.appLabel != null
                ? rule.appLabel : AppInfoUtil.getLabel(this, pkg);
        NotificationHelper.showTimeUpNotification(this, null, label, remain);

    }

    /** 把目标App踢出（返回到桌面）的底层逻辑。
     * @param pkg 目标App的包名。
     */
    private void kickApp(String pkg) {
        try {
            // 1. 尝试 finishAndRemoveTask（部分系统生效）
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_HOME);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(i);
        } catch (Exception e) {
            Log.e(TAG, "kick failed", e);
        }
        if (pkg != null) lastForeground = null; // 触发下一轮重新判定
    }

    /**
     * 调用此方法，提前结束本轮后台服务（用户点了通知栏的“结束使用” ）
     */
    private void finishCurrentSession() {
        if (currentPkg != null) {
            commitUsage();
            String pkg = currentPkg;
            Rule rule = repo.findRule(pkg);
            if (rule != null) {
                // 手动结束后立即进入冷静期
                repo.setCooldown(this, pkg, System.currentTimeMillis() + rule.cooldownMs);
            }
            String label = currentLabel;
            clearSession();
            updateNotification();

            kickApp(pkg);
            NotificationHelper.showTimeUpNotification(this, pkg, label,
                    rule == null ? 0 : rule.cooldownMs);
        }
    }
    
    /** 静态工具：是否已获得“使用情况访问权限” */
    public static boolean hasUsageStatsPermission(Context ctx) {
        try {
            AppOpsManager ops = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            if (ops == null) return false;
            int mode;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                        android.os.Process.myUid(), ctx.getPackageName());
            } else {
                mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                        android.os.Process.myUid(), ctx.getPackageName());
            }
            if (mode == AppOpsManager.MODE_DEFAULT) {
                return ctx.checkCallingOrSelfPermission(
                        android.Manifest.permission.PACKAGE_USAGE_STATS)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

}
