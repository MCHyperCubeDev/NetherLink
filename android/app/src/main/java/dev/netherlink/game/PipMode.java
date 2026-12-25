package dev.netherlink.game;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Rational;

/**
 * 电脑或 Agent 启动的游戏以画中画运行（GameLauncher.Request 决定，经 EXTRA_PICTURE_IN_PICTURE 传入）。
 *
 * 系统把画中画里的 Activity 视为"可见但已暂停"。NlGameActivity 按 keepsRunning() 不把暂停与失去焦点交给引擎，
 * 游戏因此继续运行。
 *
 * 渲染尺寸跟随小窗，不用 setFixedSize 保持全屏尺寸：实测引擎会按小窗的大小绘制，缓冲区更大时只画左下角一块，
 * 其余是花屏；锁住交给引擎的内容区域、Configuration 与 MainActivity 的屏幕尺寸方法也改变不了。
 * 只在主线程使用。
 */
final class PipMode {
    private static final long RETRY_MS = 100;
    private static final long GIVE_UP_MS = 15_000;
    private static final long ENTER_TIMEOUT_MS = 3_000;
    /** 系统允许的最大宽高比是 2.39:1。 */
    private static final float MAX_RATIO = 2.39f;

    private final Activity activity;
    private final boolean wanted;
    private final BlankRepair repair;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable enterFirst = this::enterFirst;
    private final Runnable enterTimeout = this::enterTimedOut;
    private boolean started; // 已经进入过；之后用户展开时保持全屏，离开时再回到画中画
    private boolean failed;
    private boolean entering;
    private long waitingSince;

    PipMode(Activity activity, boolean wanted, BlankRepair repair) {
        this.activity = activity;
        this.wanted = wanted;
        this.repair = repair;
    }

    /** 正在或即将处于画中画：引擎继续运行。 */
    boolean keepsRunning() {
        return entering || activity.isInPictureInPictureMode();
    }

    void onResume() {
        if (wanted && !started && !failed && !keepsRunning()) {
            waitingSince = SystemClock.uptimeMillis();
            main.removeCallbacks(enterFirst);
            main.post(enterFirst);
        }
    }

    void onStop() {
        main.removeCallbacks(enterFirst);
        main.removeCallbacks(enterTimeout);
        entering = false;
        repair.cancel();
    }

    /** 用户从全屏回到桌面或切换应用。 */
    void onUserLeave() {
        if (wanted && !keepsRunning() && !enter()) {
            Bootstrap.record("pip_refused");
        }
    }

    void onChanged(boolean active) {
        main.removeCallbacks(enterTimeout);
        entering = false;
        Bootstrap.record(active ? "pip_entered" : "pip_exited");
        repair.watch();
        if (started) { // 第一次进入时引擎还没有画面
            repair.check();
        }
        started |= active;
    }

    // 启动动画期间系统可能暂时拒绝，过一会儿再试
    private void enterFirst() {
        if (activity.isFinishing() || activity.isDestroyed() || keepsRunning() || enter()) {
            return;
        }
        if (SystemClock.uptimeMillis() - waitingSince > GIVE_UP_MS) {
            failed = true;
            Bootstrap.record("pip_failed", Bootstrap.detail("supported",
                    activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)));
            return;
        }
        main.postDelayed(enterFirst, RETRY_MS);
    }

    @SuppressWarnings("deprecation") // 需要整个屏幕的尺寸，而不是当前窗口的
    private boolean enter() {
        DisplayMetrics display = new DisplayMetrics();
        activity.getWindowManager().getDefaultDisplay().getRealMetrics(display);
        int width = Math.max(display.widthPixels, display.heightPixels);
        int height = Math.min(display.widthPixels, display.heightPixels);
        PictureInPictureParams.Builder params = new PictureInPictureParams.Builder()
                .setAspectRatio(width <= height * MAX_RATIO ? new Rational(width, height) : new Rational(239, 100));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setSeamlessResizeEnabled(true);
        }
        entering = true; // 系统可能在 enterPictureInPictureMode 返回前就调用 onPause
        try {
            entering = activity.enterPictureInPictureMode(params.build());
        } catch (RuntimeException error) { // 设备不支持，或 Activity 已不在前台
            entering = false;
        }
        if (entering) {
            main.postDelayed(enterTimeout, ENTER_TIMEOUT_MS);
        }
        return entering;
    }

    private void enterTimedOut() {
        if (entering && !activity.isInPictureInPictureMode()) {
            entering = false;
            Bootstrap.record("pip_failed", Bootstrap.detail("reason", "timeout"));
        }
    }
}
