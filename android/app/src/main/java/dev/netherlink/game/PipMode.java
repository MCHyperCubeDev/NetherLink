package dev.netherlink.game;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Rational;
import android.view.SurfaceView;

/**
 * 电脑或 Agent 启动的游戏以画中画运行（GameLauncher.Request 决定，经 EXTRA_PICTURE_IN_PICTURE 传入）。
 *
 * 系统把画中画里的 Activity 视为"可见但已暂停"，窗口也只有几百像素宽。游戏必须感觉不到这两件事：
 * - NlGameActivity 按 keepsRunning() 不把暂停与失去焦点交给引擎；
 * - 进入前把 SurfaceView 的缓冲区固定为全屏尺寸，由系统缩放显示：引擎的分辨率、界面布局、截图和触控坐标都不变。
 * 只在主线程使用。
 */
final class PipMode {
    private static final long POLL_MS = 50;
    private static final long LANDSCAPE_WAIT_MS = 3_000;
    private static final long GIVE_UP_MS = 15_000;
    private static final long ENTER_TIMEOUT_MS = 3_000;
    private static final int MAX_REFUSALS = 3;
    /** 系统允许的最大宽高比是 2.39:1。 */
    private static final float MAX_RATIO = 2.39f;

    private final Activity activity;
    private final boolean wanted;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::tryEnter;
    private final Runnable enterTimeout = this::enterTimedOut;
    private boolean started; // 已经进入过；之后用户展开时保持全屏，离开时再回到画中画
    private boolean failed;
    private boolean entering;
    private long waitingSince;
    private int refusals;

    PipMode(Activity activity, boolean wanted) {
        this.activity = activity;
        this.wanted = wanted;
    }

    /** 正在或即将处于画中画：引擎继续运行。 */
    boolean keepsRunning() {
        return entering || activity.isInPictureInPictureMode();
    }

    void onResume() {
        if (wanted && !started && !failed && !keepsRunning()) {
            waitingSince = SystemClock.uptimeMillis();
            main.removeCallbacks(poll);
            main.post(poll);
        }
    }

    void onStop() {
        main.removeCallbacks(poll);
        main.removeCallbacks(enterTimeout);
        entering = false;
    }

    /** 用户从全屏回到桌面或切换应用。 */
    void onUserLeave() {
        if (wanted && !keepsRunning()) { // 还没来得及进入时用户就离开，也在这里进入
            enter();
        }
    }

    void onChanged(boolean active) {
        main.removeCallbacks(enterTimeout);
        entering = false;
        SurfaceView surface = surface();
        if (active) {
            started = true;
        } else if (surface != null) {
            surface.getHolder().setSizeFromLayout();
        }
        Bootstrap.record(active ? "pip_entered" : "pip_exited");
    }

    // 等窗口取得焦点并转为横屏：此时 SurfaceView 的大小就是全屏尺寸
    private void tryEnter() {
        if (activity.isFinishing() || activity.isDestroyed() || keepsRunning()) {
            return;
        }
        long waited = SystemClock.uptimeMillis() - waitingSince;
        SurfaceView surface = surface();
        boolean ready = activity.hasWindowFocus() && surface != null && surface.getWidth() > 0 && surface.getHeight() > 0
                && (surface.getWidth() > surface.getHeight() || waited > LANDSCAPE_WAIT_MS);
        if (ready && enter()) {
            return;
        }
        if (refusals >= MAX_REFUSALS || waited > GIVE_UP_MS) {
            failed = true;
            Bootstrap.record("pip_failed", Bootstrap.detail("refusals", refusals, "surface", surface != null, "supported",
                    activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)));
            return;
        }
        main.postDelayed(poll, ready ? 500 : POLL_MS);
    }

    private boolean enter() {
        SurfaceView surface = surface();
        if (surface == null || surface.getWidth() <= 0 || surface.getHeight() <= 0) {
            return false;
        }
        int width = Math.max(surface.getWidth(), surface.getHeight());
        int height = Math.min(surface.getWidth(), surface.getHeight());
        PictureInPictureParams.Builder params = new PictureInPictureParams.Builder()
                .setAspectRatio(width <= height * MAX_RATIO ? new Rational(width, height) : new Rational(239, 100));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setSeamlessResizeEnabled(true);
        }
        surface.getHolder().setFixedSize(width, height);
        entering = true; // 系统可能在 enterPictureInPictureMode 返回前就调用 onPause
        boolean accepted;
        try {
            accepted = activity.enterPictureInPictureMode(params.build());
        } catch (RuntimeException error) { // 设备不支持，或 Activity 已不在前台
            Bootstrap.record("pip_refused", Bootstrap.error(error));
            accepted = false;
        }
        if (accepted) {
            main.postDelayed(enterTimeout, ENTER_TIMEOUT_MS);
        } else {
            refusals++;
            entering = false;
            surface.getHolder().setSizeFromLayout();
        }
        return accepted;
    }

    private void enterTimedOut() {
        if (entering && !activity.isInPictureInPictureMode()) {
            entering = false;
            SurfaceView surface = surface();
            if (surface != null) {
                surface.getHolder().setSizeFromLayout();
            }
            Bootstrap.record("pip_failed", Bootstrap.detail("reason", "timeout"));
        }
    }

    private SurfaceView surface() {
        return activity.getWindow() == null ? null : ScreenCapture.findSurface(activity.getWindow().getDecorView());
    }
}
