package com.ly659.time_limiter.ui;

import android.app.Dialog;
import android.content.Context;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.ly659.time_limiter.R;
import com.ly659.time_limiter.data.Rule;
import com.ly659.time_limiter.util.TimeFormat;

import java.util.Locale;

/**
 * 本类负责规则编辑弹窗的显示：
 * 设置「每天可用时长」与「强制关闭后的最小间隔」。
 */
public class LimitDialog {

    public interface OnSaved {
        void onSaved(Rule rule);
    }

    public interface OnDelete {
        void onDelete(Rule rule);
    }

    /**
     * 显示限制规则编辑弹窗。若使用此重载，则移除按钮没有任何作用（onDelete为null）。
     * @param ctx 上下文
     * @param rule 默认的规则配置（用于设置滑动条的默认位置）
     * @param onSaved 回调接口，保存配置时调用
     * @see LimitDialog#show(Context, Rule, OnSaved, OnDelete) 查看此方法的另一个重载。
     */
    public static void show(Context ctx, Rule rule, OnSaved onSaved) {
        show(ctx, rule, onSaved, null);
    }

    /** 每天可用时长：5 分钟 ~ 8 小时，步长 5 分钟 */
    private static final int LIMIT_MIN = 5;
    private static final int LIMIT_MAX = 480;
    private static final int LIMIT_STEP = 5;

    /** 冷却期时长候选（分钟） */
    private static final int[] COOLDOWN_CHOICES = {
            1, 2, 5, 10, 15, 20, 30, 45, 60, 90, 120, 180, 240, 360, 480
    };
    /** 单次使用时间候选（分钟） */
    private static final int[] ONCE_LIMIT_CHOICES = {
            1, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120
    };


    /**
     * 显示限制规则编辑弹窗。
     * @param ctx 上下文
     * @param rule 默认的规则配置（用于设置滑动条的默认位置）
     * @param onSaved 回调接口，保存配置时调用
     * @param onDelete 回调接口，移除应用时调用
     * @see LimitDialog#show(Context, Rule, OnSaved) 查看此方法的另一个重载。
     */
    public static void show(Context ctx, Rule rule, OnSaved onSaved, OnDelete onDelete) {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp2px(ctx, 24);
        root.setPadding(pad, dp2px(ctx, 8), pad, 0);

        // ========== 每日可用时长 滑动条 ========== //
        TextView tvLimit = new TextView(ctx);
        tvLimit.setTextSize(16);
        tvLimit.setTextColor(ctx.getColor(R.color.text_primary));
        SeekBar sbLimit = new SeekBar(ctx);
        sbLimit.setMax((LIMIT_MAX - LIMIT_MIN) / LIMIT_STEP);

        int limitMin = (int) Math.max(LIMIT_MIN, Math.min(LIMIT_MAX,
                Math.round(rule.dailyLimitMs / 60000.0)));
        limitMin = Math.round(limitMin / (float) LIMIT_STEP) * LIMIT_STEP;
        limitMin = Math.max(LIMIT_MIN, Math.min(LIMIT_MAX, limitMin));
        sbLimit.setProgress((limitMin - LIMIT_MIN) / LIMIT_STEP);
        tvLimit.setText(String.format(Locale.CHINA, "每天最大使用时间：%s", TimeFormat.human(limitMin * 60000L)));

        sbLimit.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int minutes = LIMIT_MIN + progress * LIMIT_STEP;
                tvLimit.setText(String.format(Locale.CHINA, "每天最大使用时间：%s",
                        TimeFormat.human(minutes * 60000L)));
            }
        });

        // ========== 单次可用时长 滑动条 ========== //
        TextView tvOnceLimit = new TextView(ctx);
        tvOnceLimit.setTextSize(16);
        tvOnceLimit.setTextColor(ctx.getColor(R.color.text_primary));

        SeekBar sbOnceLimit = new SeekBar(ctx);
        sbOnceLimit.setMax(ONCE_LIMIT_CHOICES.length - 1);

        int onceIdx = nearestOnceLimitIndex(rule.onceLimitMs);
        sbOnceLimit.setProgress(onceIdx);       // 设置滑动条位置（接近默认值的位置）
        tvOnceLimit.setText(String.format(Locale.CHINA, "单次最大使用时间：%s",
                TimeFormat.human(ONCE_LIMIT_CHOICES[onceIdx] * 60000L)));

        // 滑动动作监听器
        sbOnceLimit.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int i, boolean b) {
                tvOnceLimit.setText(String.format(Locale.CHINA, "单次最大使用时间：%s",
                        TimeFormat.human(ONCE_LIMIT_CHOICES[i] * 60000L)));
            }
        });

        // ========== 冷却期时长 滑动条 ========== //
        TextView tvCooldown = new TextView(ctx);    // 文字组件
        tvCooldown.setTextSize(16);
        tvCooldown.setTextColor(ctx.getColor(R.color.text_primary));
        SeekBar sbCool = new SeekBar(ctx);          // 滑动条组件
        sbCool.setMax(COOLDOWN_CHOICES.length - 1);

        int coolIdx = nearestCooldownIndex(rule.cooldownMs);
        sbCool.setProgress(coolIdx);
        tvCooldown.setText(String.format(Locale.CHINA, "冷静时间（单次使用后）：%s",
                TimeFormat.human(COOLDOWN_CHOICES[coolIdx] * 60000L)));

        // 滑动动作监听器
        sbCool.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                tvCooldown.setText(String.format(Locale.CHINA,
                        "冷静时间（单次使用后）：%s",
                        TimeFormat.human(COOLDOWN_CHOICES[progress] * 60000L)));
            }
        });


        // =============== 文字说明 =============== //
        TextView hint = new TextView(ctx);
        hint.setTextSize(12);
        hint.setTextColor(ctx.getColor(R.color.text_secondary));
        hint.setPadding(0, dp2px(ctx, 16), 0, 0);
        hint.setText(R.string.dialog_hint);


        // 将组件添加到LinearLayout进行布局（必须，这里决定了组件排列的先后顺序）
        root.addView(tvLimit);
        root.addView(sbLimit);
        root.addView(tvOnceLimit);
        root.addView(sbOnceLimit);
        root.addView(tvCooldown);
        root.addView(sbCool);
        root.addView(hint);

        // 创建对话框对象
        Dialog dlg = new MaterialAlertDialogBuilder(ctx)
                // 标题：目标App名称
                .setTitle(rule.appLabel == null ? rule.packageName : rule.appLabel)
                // 对话框内容控件
                .setView(root)
                // 保存按钮
                .setPositiveButton(R.string.save, (d, w) -> {
                    // 将新的规则保存
                    Rule updated = new Rule(rule.packageName, rule.appLabel,
                            (LIMIT_MIN + (long) sbLimit.getProgress() * LIMIT_STEP) * 60000L,
                            COOLDOWN_CHOICES[sbCool.getProgress()] * 60000L,
                            ONCE_LIMIT_CHOICES[sbOnceLimit.getProgress()] * 60000L);
                    updated.enabled = rule.enabled;
                    onSaved.onSaved(updated);
                })
                // 取消按钮
                .setNegativeButton(android.R.string.cancel, null)
                // 移除按钮
                .setNeutralButton(R.string.delete, (d, w) -> {
                    if (onDelete != null) onDelete.onDelete(rule);
                })

                .create();
        dlg.show();
    }

    /**
     * 传入一个毫秒值，返回在候选挡位列表中最接近它的那个挡位。
     * @param ms 毫秒值
     * @return 挡位序号（1， 2， 3……）
     */
    private static int nearestCooldownIndex(long ms) {
        long minutes = Math.max(1, Math.round(ms / 60000.0));
        int best = 0;
        long bestDiff = Long.MAX_VALUE;
        for (int i = 0; i < COOLDOWN_CHOICES.length; i++) {
            long diff = Math.abs(COOLDOWN_CHOICES[i] - minutes);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    /**
     * 传入一个毫秒值，返回在候选挡位列表中最接近它的那个挡位。
     * @param ms 毫秒值
     * @return 挡位序号（1， 2， 3……）
     */
    private static int nearestOnceLimitIndex(long ms) {
        long minutes = Math.max(1, Math.round(ms / 60000.0));
        int best = 0;
        long bestDiff = Long.MAX_VALUE;
        for (int i = 0; i < ONCE_LIMIT_CHOICES.length; i++) {
            long diff = Math.abs(ONCE_LIMIT_CHOICES[i] - minutes);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    private static int dp2px(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private abstract static class SimpleSeekListener implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {
        }

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {
        }
    }
}
