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

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.regex.Pattern;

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

    private static final Pattern SIZE_METHOD = Pattern.compile("(?i)width|height|resize|rect|metrics|surface|screensize|displaysize");

    private final Activity activity;
    private final boolean wanted;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable enterFirst = this::enterFirst;
    private final Runnable enterTimeout = this::enterTimedOut;
    private boolean started; // 已经进入过；之后用户展开时保持全屏，离开时再回到画中画
    private boolean failed;
    private boolean entering;
    private long waitingSince;

    PipMode(Activity activity, boolean wanted) {
        this.activity = activity;
        this.wanted = wanted;
    }

    /** 把 dev 版中与尺寸有关的方法写进会话记录，用于查明引擎从哪里得到小窗的尺寸。 */
    private void recordSizeMethods() {
        StringBuilder found = new StringBuilder();
        for (Class<?> type = activity.getClass().getSuperclass(); type != null
                && !type.getName().startsWith("androidx.") && type != Activity.class; type = type.getSuperclass()) {
            Method[] methods;
            try {
                methods = type.getDeclaredMethods();
            } catch (LinkageError error) { // 签名里有 dev 版没有打包的类
                found.append(type.getSimpleName()).append(": ").append(error.getMessage()).append("; ");
                continue;
            }
            for (Method method : methods) {
                if (SIZE_METHOD.matcher(method.getName()).find()) {
                    found.append(method.getReturnType().getSimpleName()).append(' ').append(method.getName()).append('(');
                    for (Class<?> parameter : method.getParameterTypes()) {
                        found.append(parameter.getSimpleName()).append(' ');
                    }
                    found.append(Modifier.isStatic(method.getModifiers()) ? ") static; " : "); ");
                }
            }
        }
        Bootstrap.record("pip_size_methods", Bootstrap.detail("methods", found.toString()));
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
        if (active && !started) {
            started = true;
            recordSizeMethods();
        }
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
