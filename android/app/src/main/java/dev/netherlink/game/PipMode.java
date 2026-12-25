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
import android.view.SurfaceView;

/**
 * 电脑或 Agent 启动的游戏以画中画运行（GameLauncher.Request 决定，经 EXTRA_PICTURE_IN_PICTURE 传入）。
 *
 * 系统把画中画里的 Activity 视为"可见但已暂停"。NlGameActivity 按 keepsRunning() 不把暂停与失去焦点交给引擎，
 * 游戏因此继续运行。
 *
 * 例外是用户从全屏离开的那一刻：系统会先销毁画面图层、旋转屏幕，再按小窗大小重建。引擎若在此期间运行，会按过渡中的
 * 尺寸重设画面，之后只清屏、不再绘制。所以离开前先让引擎正常暂停，小窗稳定后再恢复；并让图层在切换期间保留：
 * 实测图层没有被销毁的那次画面正常，被销毁重建的几次都是空白。恢复时不重复发送尺寸，引擎会自己处理积压的窗口事件。
 *
 * 渲染尺寸跟随小窗，不用 setFixedSize 保持全屏尺寸：实测引擎会按小窗的大小绘制，缓冲区更大时只画左下角一块，
 * 其余是花屏；锁住交给引擎的内容区域、Configuration 与 MainActivity 的屏幕尺寸方法也改变不了。
 * 只在主线程使用。
 */
final class PipMode {
    private static final long RETRY_MS = 100;
    private static final long GIVE_UP_MS = 15_000;
    private static final long ENTER_TIMEOUT_MS = 3_000;
    /** 图层保持同样大小这么多次检查后，视为切换已经结束。 */
    private static final int SETTLED_CHECKS = 4;
    private static final int MAX_CHECKS = 50;

    /** 引擎的生命周期，由 NlGameActivity 实现；都可以重复调用。 */
    interface Engine {
        void suspend();

        void resume();

        /** 只通知引擎"已停止"或"已启动"，系统的 Activity 状态不变；在 suspend 与 resume 之间使用。 */
        void stopped(boolean stopped);

        /** 把窗口当前的尺寸重新告诉引擎。 */
        void refresh();
    }

    /** 系统允许的最大宽高比是 2.39:1。 */
    private static final float MAX_RATIO = 2.39f;

    private final Activity activity;
    private final boolean wanted;
    private final Engine engine;
    private final BlankRepair repair;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable enterFirst = this::enterFirst;
    private final Runnable enterTimeout = this::enterTimedOut;
    private boolean started; // 已经进入过；之后用户展开时保持全屏，离开时再回到画中画
    private boolean failed;
    private boolean entering;
    private long waitingSince;
    private boolean suspended; // 离开全屏时暂停了引擎，等小窗稳定后恢复
    private int generation;
    private String refusal;

    PipMode(Activity activity, boolean wanted, Engine engine) {
        this.activity = activity;
        this.wanted = wanted;
        this.engine = engine;
        this.repair = new BlankRepair(activity, engine);
    }

    boolean wanted() {
        return wanted;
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
        generation++;
        suspended = false; // 之后由系统的 onResume 恢复
        keepSurface(false);
        repair.cancel();
    }

    /** 用户从全屏回到桌面或切换应用。 */
    void onUserLeave() {
        if (!wanted || keepsRunning()) {
            return;
        }
        repair.cancel();
        engine.suspend();
        keepSurface(true);
        suspended = enter();
        if (!suspended) { // 引擎保持暂停：游戏正在退到后台
            keepSurface(false);
            Bootstrap.record("pip_refused", Bootstrap.detail("reason", refusal));
        }
    }

    void onChanged(boolean active) {
        main.removeCallbacks(enterTimeout);
        entering = false;
        Bootstrap.record(active ? "pip_entered" : "pip_exited");
        repair.watch();
        int current = ++generation;
        if (active && suspended) {
            resumeWhenSettled(current, 0, 0, 0);
        } else if (started) { // 第一次进入时引擎还没有画面
            keepSurface(false);
            repair.check();
        }
        suspended &= active;
        started |= active;
    }

    /** 平时图层随窗口的可见性销毁；切换期间改为只要视图还在就保留（Android 14 起支持）。 */
    private void keepSurface(boolean keep) {
        SurfaceView surface = ScreenCapture.findSurface(activity.getWindow().getDecorView());
        if (surface != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            surface.setSurfaceLifecycle(keep ? SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT
                    : SurfaceView.SURFACE_LIFECYCLE_DEFAULT);
        }
    }

    private void resumeWhenSettled(int current, int checks, int same, int lastSize) {
        if (current != generation || !activity.isInPictureInPictureMode()) {
            return;
        }
        SurfaceView surface = ScreenCapture.findSurface(activity.getWindow().getDecorView());
        boolean valid = surface != null && surface.getHolder().getSurface().isValid();
        int size = valid ? surface.getWidth() * 10_000 + surface.getHeight() : 0;
        int unchanged = valid && size == lastSize ? same + 1 : 0;
        if (unchanged < SETTLED_CHECKS && checks < MAX_CHECKS) {
            main.postDelayed(() -> resumeWhenSettled(current, checks + 1, unchanged, size), RETRY_MS);
            return;
        }
        suspended = false;
        keepSurface(false);
        engine.resume();
        Bootstrap.record("pip_resumed", Bootstrap.detail("checks", checks));
        repair.check();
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
        refusal = "returned false";
        entering = true; // 系统可能在 enterPictureInPictureMode 返回前就调用 onPause
        try {
            entering = activity.enterPictureInPictureMode(params.build());
        } catch (RuntimeException error) { // 设备不支持，或 Activity 已不在前台
            entering = false;
            refusal = String.valueOf(error);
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
