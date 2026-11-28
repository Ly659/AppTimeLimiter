package com.ly659.time_limiter.data;

/**
 * 此类的实例用于封装单个 App 在当前这一天的使用状态。
 */
public class UsageState {

    /** 属于哪一天，格式 yyyyMMdd */
    public String day;
    /** 今天已累计使用时长（毫秒） */
    public long usedMs = 0;
    ///冷静期结束的时间戳（0表示当前不在冷静期）
    public long cooldownUntil = 0;
    /// 上次冷却结束时，应用的usedMs
    public long usedMs_lastCooldownEnded = 0;

    public UsageState(String day) {
        this.day = day;
    }

    public boolean isCoolingDown(long now) {
        return cooldownUntil > now;
    }

    /**
     * 获取现在距离冷静期结束的时间（单位：毫秒）。
     * <br>注：若现在冷静期已结束，返回0。
     * @param now 现在的时间戳
     * @return 距离冷静期结束的时间
     */
    public long remainingCooldown(long now) {
        return Math.max(0, cooldownUntil - now);
    }

    /**
     * 获取当前是否已经用完了单次的使用时长。
     * @param onceLimitMs 单次限制使用时长（毫秒）
     * @return 是否已用完单次时长
     */
    public boolean isOnceUsedUp(long onceLimitMs) {
        return usedMs_lastCooldownEnded == 0 ?
                usedMs >= onceLimitMs :
                usedMs - usedMs_lastCooldownEnded >= onceLimitMs;
    }
}
