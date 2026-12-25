package com.kslite.timer;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import io.github.libxposed.api.XposedModule;

import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 极简测试版守卫：全部运行在快手主进程内，时长存在快手私有目录。
 * 打开时弹出调时长的对话框（1–120 分钟）；快到点弹窗可延长同样时长或忽略；到点自动关闭。
 */
final class Guard implements Application.ActivityLifecycleCallbacks {

    private static final String TAG = "KSLiteTimer";
    private static final String STATE_PREFS = "kslite_guard_state";
    private static final String K_DAY = "day";
    private static final String K_USED = "used_ms";
    private static final String K_EXTRA = "extra_ms";
    private static final String K_LIMIT = "limit_min";
    private static final String K_WARNED = "warned_quota";

    private static final long BACKGROUND_GRACE_MS = 600L;
    private static final long WARN_LEAD_MS = 60_000L;

    private final XposedModule module;
    private final Application app;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<WeakReference<Activity>> activities = new ArrayList<>();

    private SharedPreferences state;

    private long limitMs = Config.DEF_LIMIT_MIN * 60000L;
    private long usedBase = 0L;
    private long extraMs = 0L;
    private long warnedQuota = -1L;

    private boolean foreground = false;
    private long fgStart = 0L;
    private int resumedCount = 0;

    private WeakReference<Activity> current;
    private AlertDialog dialog;
    private AlertDialog warnDialog;
    private boolean closing = false;
    private boolean limitDialogShown = false;

    private final Runnable tickRunnable = this::schedule;
    private final Runnable warnCountdownRunnable = new Runnable() {
        @Override
        public void run() {
            AlertDialog d = warnDialog;
            if (d == null || !d.isShowing() || closing || !foreground) {
                return;
            }
            long remain = Math.max(0L, quota() - usedNow());
            try {
                d.setMessage(warnMessage(remain));
            } catch (Throwable ignored) {
            }
            handler.postDelayed(this, 1000L);
        }
    };
    private final Runnable backgroundRunnable = () -> {
        if (resumedCount == 0) {
            endForeground();
        }
    };
    /** 前台期间每 30 秒把胶囊上的剩余时间刷一遍，后台立即停，只改一个 TextView。 */
    private final Runnable iconRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (!foreground || closing) {
                return;
            }
            refreshLauncherIcon();
            handler.postDelayed(this, 30_000L);
        }
    };

    Guard(XposedModule module, Application app) {
        this.module = module;
        this.app = app;
    }

    void attach() {
        try {
            state = app.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
            resetIfNewDay();
            // 进程启动即视为新会话，清掉上次耗尽遗留的已用值，避免一进来就被判超额
            usedBase = 0L;
            extraMs = 0L;
            warnedQuota = -1L;
            limitMs = Math.max(1, (int) lng(K_LIMIT, Config.DEF_LIMIT_MIN)) * 60000L;
            state.edit()
                    .putLong(K_USED, 0L)
                    .putLong(K_EXTRA, 0L)
                    .putLong(K_WARNED, -1L)
                    .commit();
            app.registerActivityLifecycleCallbacks(this);
            log("attached: fresh session, quota=" + (quota() / 60000L) + "min");
        } catch (Throwable t) {
            log("attach failed: " + t);
        }
    }

    // ------------------------------------------------ 状态

    private static String todayKey() {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
    }

    private void resetIfNewDay() {
        String today = todayKey();
        String saved = state.getString(K_DAY, "");
        if (today.equals(saved)) {
            return;
        }
        usedBase = 0L;
        extraMs = 0L;
        warnedQuota = -1L;
        state.edit()
                .putString(K_DAY, today)
                .putLong(K_USED, 0L)
                .putLong(K_EXTRA, 0L)
                .putLong(K_WARNED, -1L)
                .apply();
        log("new day, counters reset");
    }

    private long quota() {
        return limitMs + extraMs;
    }

    /** 兼容历史上混存的 Integer/Long，读 Long 失败就按 Integer 读。 */
    private long lng(String key, long def) {
        try {
            return state.getLong(key, def);
        } catch (Throwable t) {
            try {
                return state.getInt(key, (int) def);
            } catch (Throwable ignored) {
                return def;
            }
        }
    }

    private long usedNow() {
        return usedBase + (foreground ? SystemClock.elapsedRealtime() - fgStart : 0L);
    }

    private void persist() {
        if (foreground) {
            usedBase = usedNow();
            fgStart = SystemClock.elapsedRealtime();
        }
        state.edit()
                .putString(K_DAY, todayKey())
                .putLong(K_USED, Math.max(0L, usedBase))
                .putLong(K_EXTRA, Math.max(0L, extraMs))
                .putLong(K_LIMIT, (int) (limitMs / 60000L))
                .putLong(K_WARNED, warnedQuota)
                .commit();
    }

    private void stopCounting() {
        usedBase = usedNow();
        foreground = false;
        fgStart = 0L;
        handler.removeCallbacks(tickRunnable);
        handler.removeCallbacks(iconRefreshRunnable);
        stopLimitRefresh();
        stopWarnCountdown();
    }

    // ------------------------------------------------ 生命周期

    @Override
    public void onActivityCreated(Activity activity, android.os.Bundle savedInstanceState) {
    }

    @Override
    public void onActivityStarted(Activity activity) {
    }

    @Override
    public void onActivityResumed(Activity activity) {
        try {
            if (closing) {
                return;
            }
            current = new WeakReference<>(activity);
            remember(activity);
            resumedCount++;
            handler.removeCallbacks(backgroundRunnable);
            ensureLauncherIcon(activity);
            handler.removeCallbacks(iconRefreshRunnable);
            handler.postDelayed(iconRefreshRunnable, 30_000L);

            if (!foreground) {
                resetIfNewDay();
                usedBase = state != null ? lng(K_USED, 0L) : 0L;
                extraMs = state != null ? lng(K_EXTRA, 0L) : 0L;
                warnedQuota = state != null ? lng(K_WARNED, -1L) : -1L;
                limitMs = Math.max(1, (int) (state != null ? lng(K_LIMIT, Config.DEF_LIMIT_MIN) : Config.DEF_LIMIT_MIN)) * 60000L;
                foreground = true;
                fgStart = SystemClock.elapsedRealtime();
            }

            // 每次冷启动先弹调时长框（这就是调整入口），保存后才开始计时
            if (!limitDialogShown) {
                showLimitDialog(activity);
                return;
            }
            if (usedNow() >= quota()) {
                stopCounting();
                showExhaustedDialog(activity);
                return;
            }
            AlertDialog wd = warnDialog;
            if (wd != null && wd.isShowing()) {
                startWarnCountdown();
            }
            schedule();
        } catch (Throwable t) {
            log("onResume failed: " + t);
        }
    }

    @Override
    public void onActivityPaused(Activity activity) {
        resumedCount = Math.max(0, resumedCount - 1);
        if (resumedCount == 0) {
            handler.removeCallbacks(backgroundRunnable);
            handler.postDelayed(backgroundRunnable, BACKGROUND_GRACE_MS);
        }
    }

    @Override
    public void onActivityStopped(Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(Activity activity, android.os.Bundle outState) {
    }

    @Override
    public void onActivityDestroyed(Activity activity) {
        forget(activity);
        removeLauncherIcon(activity);
        WeakReference<Activity> ref = current;
        if (ref != null && ref.get() == activity) {
            current = null;
        }
    }

    // ------------------------------------------------ 界面上的入口图标

    private static final int ICON_ID = 0x4B53001;

    private int dp(Activity activity, int value) {
        return (int) (value * activity.getResources().getDisplayMetrics().density + 0.5f);
    }

    /**
     * 在解当前界面上挂一个半透明小按钮，点一下就能调时长。
     * 只是一个静态 View，不刷新、不轮询，几乎零开销。
     */
    private void ensureLauncherIcon(Activity activity) {
        try {
            View decor = activity.getWindow().getDecorView();
            if (!(decor instanceof ViewGroup)) {
                return;
            }
            ViewGroup root = (ViewGroup) decor;
            View exist = root.findViewById(ICON_ID);
            if (exist instanceof TextView) {
                ((TextView) exist).setText("时长 " + shortRemain());
                return;
            }
            TextView icon = new TextView(activity);
            icon.setId(ICON_ID);
            icon.setText("时长 " + shortRemain());
            icon.setTextSize(11f);
            icon.setTextColor(0xFFFFFFFF);
            icon.setGravity(Gravity.CENTER);
            int ph = dp(activity, 9);
            int pv = dp(activity, 6);
            icon.setPadding(ph, pv, ph, pv);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0x99000000);
            bg.setCornerRadius(dp(activity, 14));
            icon.setBackground(bg);
            icon.setAlpha(0.75f);
            icon.setFocusable(false);
            icon.setClickable(true);
            icon.setOnClickListener(v -> reopenLimitDialog());

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.topMargin = dp(activity, 96);
            lp.rightMargin = dp(activity, 4);
            root.addView(icon, lp);
            icon.bringToFront();
            log("launcher icon attached: " + activity.getClass().getName());
        } catch (Throwable t) {
            log("launcher icon failed: " + t);
        }
    }

    /** 把胶囊上的剩余时间刷新一下（只在 resume / 关弹窗时调用，不轮询）。 */
    private void refreshLauncherIcon() {
        try {
            Activity activity = currentActivity();
            if (activity == null) {
                return;
            }
            View decor = activity.getWindow().getDecorView();
            if (decor instanceof ViewGroup) {
                View v = ((ViewGroup) decor).findViewById(ICON_ID);
                if (v instanceof TextView) {
                    ((TextView) v).setText("时长 " + shortRemain());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void removeLauncherIcon(Activity activity) {
        try {
            View decor = activity.getWindow().getDecorView();
            if (decor instanceof ViewGroup) {
                View v = ((ViewGroup) decor).findViewById(ICON_ID);
                if (v != null) {
                    ((ViewGroup) decor).removeView(v);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void endForeground() {
        if (!foreground) {
            return;
        }
        usedBase = usedNow();
        foreground = false;
        fgStart = 0L;
        handler.removeCallbacks(tickRunnable);
        handler.removeCallbacks(iconRefreshRunnable);
        stopLimitRefresh();
        stopWarnCountdown();
        persist();
        log("background, used=" + (usedBase / 1000L) + "s");
    }

    // ------------------------------------------------ 数值格式化

    private static String fmt(long ms) {
        long total = Math.max(0L, ms) / 1000L;
        long m = total / 60L;
        long s = total % 60L;
        if (m <= 0) {
            return s + " 秒";
        }
        return m + " 分 " + s + " 秒";
    }

    /** 胶囊上显示的短标签：剩 28分 / 剩 45秒。 */
    private String shortRemain() {
        long remain = Math.max(0L, quota() - usedNow()) / 1000L;
        if (remain >= 60L) {
            return "剩 " + (remain / 60L) + "分";
        }
        return "剩 " + remain + "秒";
    }

    /** 调时长框顶部的实时状态：已用多久、还剩多久、配额多少。 */
    private String statusText() {
        long used = Math.max(0L, usedNow());
        long q = quota();
        long remain = Math.max(0L, q - used);
        StringBuilder sb = new StringBuilder();
        sb.append("本次已用　").append(fmt(used)).append('\n');
        sb.append("剩余　").append(fmt(remain)).append('\n');
        sb.append("配额　").append(q / 60000L).append(" 分钟");
        if (extraMs > 0L) {
            sb.append("（含加时 ").append(extraMs / 60000L).append(" 分钟）");
        }
        if (!foreground) {
            sb.append("\n（当前不在前台，计时已暂停）");
        }
        return sb.toString();
    }

    // ------------------------------------------------ 调时长对话框

    private void showLimitDialog(final Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }

        // 上半部分：当前剩余 / 已用 / 配额，弹窗可见期间每秒刷新
        final TextView status = new TextView(activity);
        status.setPadding(60, 36, 60, 20);
        status.setTextSize(15f);
        status.setText(statusText());

        final TextView label = new TextView(activity);
        label.setPadding(60, 0, 60, 10);
        final int[] minutes = {(int) (limitMs / 60000L)};
        label.setText("限制时长：" + minutes[0] + " 分钟");

        SeekBar bar = new SeekBar(activity);
        bar.setMax(119);
        bar.setProgress(Math.max(0, Math.min(119, minutes[0] - 1)));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                minutes[0] = progress + 1;
                label.setText("限制时长：" + minutes[0] + " 分钟");
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
            }
        });

        android.widget.LinearLayout box = new android.widget.LinearLayout(activity);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.addView(status);
        box.addView(label);
        box.addView(bar);

        AlertDialog d = new AlertDialog.Builder(activity)
                .setTitle("快手极速版时间管家 · 设置时长")
                .setView(box)
                .setPositiveButton("保存并开始", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d0, int which) {
                        limitMs = minutes[0] * 60000L;
                        // 重新设置时长即从 0 开始，避免上次耗尽后一进来又被判超额
                        usedBase = 0L;
                        extraMs = 0L;
                        warnedQuota = -1L;
                        if (!foreground) {
                            foreground = true;
                        }
                        fgStart = SystemClock.elapsedRealtime();
                        persist();
                        log("limit set to " + minutes[0] + "min, counter reset");
                        refreshLauncherIcon();
                        toast("已生效：限制 " + minutes[0] + " 分钟，从 0 重新计时（剩余 " + fmt(quota()) + "）");
                        schedule();
                    }
                })
                .setNegativeButton("不调整", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d0, int which) {
                        toast("未修改：仍按 " + (quota() / 60000L) + " 分钟计时，剩余 " + fmt(quota() - usedNow()));
                        schedule();
                    }
                })
                .create();
        d.setOnDismissListener(d0 -> {
            stopLimitRefresh();
            refreshLauncherIcon();
        });
        try {
            d.show();
            limitDialogShown = true;
            limitStatus = status;
            startLimitRefresh();
        } catch (Throwable t) {
            // 窗口还没就绪时不吞掉入口，下次 resume 再试
            limitDialogShown = false;
            log("limit dialog failed: " + t);
        }
    }

    /** 只在调时长框可见期间每秒刷新一次状态，关掉即停。 */
    private TextView limitStatus;

    private final Runnable limitRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            TextView tv = limitStatus;
            if (tv == null || !foreground) {
                return;
            }
            try {
                tv.setText(statusText());
            } catch (Throwable ignored) {
            }
            handler.postDelayed(this, 1000L);
        }
    };

    private void startLimitRefresh() {
        handler.removeCallbacks(limitRefreshRunnable);
        handler.postDelayed(limitRefreshRunnable, 1000L);
    }

    private void stopLimitRefresh() {
        handler.removeCallbacks(limitRefreshRunnable);
        limitStatus = null;
    }

    private void toast(String text) {
        try {
            Toast.makeText(app, text, Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            log("toast failed: " + t);
        }
    }

    /** 计时过程中从提醒弹窗再次打开调时长框。 */
    private void reopenLimitDialog() {
        stopWarnCountdown();
        warnDialog = null;
        dialog = null;
        limitDialogShown = false;
        Activity activity = currentActivity();
        if (activity != null && !activity.isFinishing()) {
            showLimitDialog(activity);
        }
    }

    // ------------------------------------------------ 音量键呼出菜单

    private boolean volUpDown;
    private boolean volDownDown;
    private boolean menuShownForCombo;

    /**
     * 音量上 + 下同时按下呼出调整菜单。
     * @return true 表示本次按键已消费（菜单已呼出），框架不再向下派发。
     */
    boolean onKeyEvent(android.view.KeyEvent ev) {
        if (ev == null || closing) {
            return false;
        }
        int code = ev.getKeyCode();
        if (code != android.view.KeyEvent.KEYCODE_VOLUME_UP
                && code != android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false;
        }
        if (ev.getAction() == android.view.KeyEvent.ACTION_DOWN) {
            if (code == android.view.KeyEvent.KEYCODE_VOLUME_UP) {
                volUpDown = true;
            } else {
                volDownDown = true;
            }
            if (volUpDown && volDownDown && !menuShownForCombo) {
                menuShownForCombo = true;
                reopenLimitDialog();
                return true;
            }
        } else {
            if (code == android.view.KeyEvent.KEYCODE_VOLUME_UP) {
                volUpDown = false;
            } else {
                volDownDown = false;
            }
            if (!volUpDown && !volDownDown) {
                menuShownForCombo = false;
            }
        }
        return false;
    }

    // ------------------------------------------------ 计时 / 提醒 / 关闭

    private void schedule() {
        handler.removeCallbacks(tickRunnable);
        if (!foreground || closing) {
            return;
        }
        long used = usedNow();
        long quota = quota();
        if (used >= quota) {
            onExhausted();
            return;
        }
        long warnAt = quota - WARN_LEAD_MS;
        boolean needWarn = warnedQuota != quota;
        if (needWarn && used >= warnAt) {
            onWarn();
            // 弹窗不是终点：继续排期到“到点关闭”，弹窗期间计时照常推进
            schedule();
            return;
        }
        long target = needWarn ? warnAt : quota;
        long delay = Math.max(50L, target - used);
        handler.postDelayed(tickRunnable, delay);
    }

    private void onWarn() {
        long quota = quota();
        warnedQuota = quota;
        persist();

        Activity activity = currentActivity();
        if (activity == null) {
            handler.postDelayed(tickRunnable, 300L);
            return;
        }
        long remainMs = Math.max(0L, quota - usedNow());
        int extendMin = (int) (limitMs / 60000L);
        AlertDialog d = new AlertDialog.Builder(activity)
                .setTitle("使用时长提醒")
                .setMessage(warnMessage(remainMs))
                .setCancelable(false)
                .setPositiveButton("延长 " + extendMin + " 分钟", (d0, w) -> extend())
                .setNeutralButton("调整时长", (d0, w) -> reopenLimitDialog())
                .setNegativeButton("忽略", (d0, w) -> {
                    persist();
                    schedule();
                })
                .create();
        dialog = d;
        warnDialog = d;
        try {
            d.show();
            startWarnCountdown();
            log("warn dialog shown, remain=" + (remainMs / 1000L) + "s");
        } catch (Throwable t) {
            log("warn dialog failed: " + t);
            warnDialog = null;
            schedule();
        }
    }

    private String warnMessage(long remainMs) {
        return String.format(Locale.CHINA,
                "本次已用 %s　配额 %d 分钟\n还剩 %s，到点将自动关闭快手极速版。\n现在计时仍在继续。",
                fmt(usedNow()), quota() / 60000L, fmt(remainMs));
    }

    /** 只在这个弹窗可见期间每秒刷新一次剩余秒数，弹窗关掉即停，不会常驻。 */
    private void startWarnCountdown() {
        handler.removeCallbacks(warnCountdownRunnable);
        handler.postDelayed(warnCountdownRunnable, 1000L);
    }

    private void stopWarnCountdown() {
        handler.removeCallbacks(warnCountdownRunnable);
    }

    private void onExhausted() {
        usedBase = usedNow();
        stopCounting();
        persist();
        log("quota reached, used=" + (usedBase / 60000L) + "min");
        closeApp("quota reached");
    }

    private void extend() {
        usedBase = usedNow();
        fgStart = SystemClock.elapsedRealtime();
        extraMs += limitMs;
        warnedQuota = -1L;
        handler.removeCallbacks(backgroundRunnable);
        stopWarnCountdown();
        warnDialog = null;
        persist();
        log("extended, quota=" + (quota() / 60000L) + "min");
        refreshLauncherIcon();
        handler.removeCallbacks(iconRefreshRunnable);
        handler.postDelayed(iconRefreshRunnable, 30_000L);
        toast("已延长 " + (limitMs / 60000L) + " 分钟，剩余 " + fmt(quota() - usedNow()));
        schedule();
    }

    private void showExhaustedDialog(Activity activity) {
        int extendMin = (int) (limitMs / 60000L);
        AlertDialog d = new AlertDialog.Builder(activity)
                .setTitle("今日时长已用完")
                .setMessage("今日已累计到 " + (quota() / 60000L) + " 分钟配额，可以延长继续使用，或退出。")
                .setCancelable(false)
                .setPositiveButton("延长 " + extendMin + " 分钟", (d0, w) -> extend())
                .setNegativeButton("立即退出", (d0, w) -> closeApp("user chose exit"))
                .create();
        dialog = d;
        try {
            d.show();
        } catch (Throwable t) {
            closeApp("dialog failed");
        }
    }

    private void closeApp(String reason) {
        if (closing) {
            return;
        }
        closing = true;
        handler.removeCallbacks(tickRunnable);
        handler.removeCallbacks(backgroundRunnable);
        handler.removeCallbacks(iconRefreshRunnable);
        stopLimitRefresh();
        stopWarnCountdown();
        log("closing app: " + reason);

        AlertDialog wd = warnDialog;
        warnDialog = null;
        dialog = null;
        if (wd != null && wd.isShowing()) {
            try {
                wd.dismiss();
            } catch (Throwable ignored) {
            }
        }

        Activity activity = currentActivity();
        if (activity != null) {
            try {
                Toast.makeText(activity, "使用时长已到，已退出快手极速版", Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
        }
        for (WeakReference<Activity> ref : new ArrayList<>(activities)) {
            Activity act = ref.get();
            if (act == null) {
                continue;
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    act.finishAndRemoveTask();
                } else {
                    act.finish();
                }
            } catch (Throwable ignored) {
            }
        }
        activities.clear();
        handler.postDelayed(() -> {
            try {
                Process.killProcess(Process.myPid());
            } catch (Throwable ignored) {
            }
        }, 400L);
    }

    // ------------------------------------------------ 工具

    private Activity currentActivity() {
        WeakReference<Activity> ref = current;
        if (ref != null) {
            Activity a = ref.get();
            if (a != null && !a.isFinishing()) {
                return a;
            }
        }
        for (WeakReference<Activity> r : activities) {
            Activity a = r.get();
            if (a != null && !a.isFinishing()) {
                return a;
            }
        }
        return null;
    }

    private void remember(Activity activity) {
        for (WeakReference<Activity> ref : activities) {
            if (ref.get() == activity) {
                return;
            }
        }
        activities.add(new WeakReference<>(activity));
    }

    private void forget(Activity activity) {
        for (int i = activities.size() - 1; i >= 0; i--) {
            Activity a = activities.get(i).get();
            if (a == null || a == activity) {
                activities.remove(i);
            }
        }
    }

    private void log(String msg) {
        try {
            module.log(Log.INFO, TAG, msg);
        } catch (Throwable ignored) {
        }
    }
}
