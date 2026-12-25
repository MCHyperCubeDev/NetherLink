package dev.netherlink.game;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Rational;
import android.view.SurfaceView;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 电脑或 Agent 启动的游戏以画中画运行（GameLauncher.Request 决定，经 EXTRA_PICTURE_IN_PICTURE 传入）。
 *
 * 系统把画中画里的 Activity 视为"可见但已暂停"，窗口也只有几百像素宽。游戏必须感觉不到这两件事：
 * - NlGameActivity 按 keepsRunning() 不把暂停与失去焦点交给引擎；
 * - 整个会话都按横屏的全屏尺寸渲染：SurfaceView 的缓冲区、交给引擎的内容区域与 Configuration、
 *   引擎查询到的屏幕尺寸全部一致（缺一个，引擎就会按小窗的大小只画缓冲区的一角），由系统缩放显示。界面布局、截图和触控坐标因此都不变。
 * 只在主线程使用。
 */
final class PipMode {
    private static final long RETRY_MS = 100;
    private static final long GIVE_UP_MS = 15_000;
    private static final long ENTER_TIMEOUT_MS = 3_000;
    /** 系统允许的最大宽高比是 2.39:1。 */
    private static final float MAX_RATIO = 2.39f;

    /** 渲染尺寸与对应的配置；只在 wanted() 时使用。 */
    final int width;
    final int height;
    final Configuration configuration;

    private static final Pattern SIZE_METHOD = Pattern.compile("(?i)width|height|resize|rect|metrics|surface|screensize|displaysize");

    private final Activity activity;
    private final Set<String> sources = ConcurrentHashMap.newKeySet();
    private final boolean wanted;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable enterFirst = this::enterFirst;
    private final Runnable enterTimeout = this::enterTimedOut;
    private boolean started; // 已经进入过；之后用户展开时保持全屏，离开时再回到画中画
    private boolean failed;
    private boolean entering;
    private long waitingSince;

    @SuppressWarnings("deprecation") // 需要整个屏幕的尺寸，而不是当前窗口的
    PipMode(Activity activity, boolean wanted) {
        this.activity = activity;
        this.wanted = wanted;
        DisplayMetrics display = new DisplayMetrics();
        activity.getWindowManager().getDefaultDisplay().getRealMetrics(display);
        width = Math.max(display.widthPixels, display.heightPixels);
        height = Math.min(display.widthPixels, display.heightPixels);
        configuration = new Configuration(activity.getResources().getConfiguration());
        configuration.orientation = Configuration.ORIENTATION_LANDSCAPE;
        configuration.screenWidthDp = Math.round(width / display.density);
        configuration.screenHeightDp = Math.round(height / display.density);
    }

    boolean wanted() {
        return wanted;
    }

    /** 取渲染尺寸，并在会话记录里留下引擎从哪里取尺寸（每个来源一次）；可在引擎线程调用。 */
    int width(String source) {
        if (sources.size() < 12 && sources.add(source)) {
            Bootstrap.record("pip_size", Bootstrap.detail("source", source));
        }
        return width;
    }

    int height(String source) {
        width(source);
        return height;
    }

    /** dev 版更新后可能换用别的方法取尺寸：把相关方法的签名写进会话记录，小窗画面不对时据此排查。 */
    void recordSizeMethods() {
        if (!wanted) {
            return;
        }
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

    void keepSize() {
        SurfaceView surface = activity.getWindow() == null ? null
                : ScreenCapture.findSurface(activity.getWindow().getDecorView());
        if (!wanted || surface == null) {
            return;
        }
        Rect frame = surface.getHolder().getSurfaceFrame();
        if (frame.width() != width || frame.height() != height) {
            surface.getHolder().setFixedSize(width, height);
        }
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
        started |= active;
        keepSize();
        Bootstrap.record(active ? "pip_entered" : "pip_exited");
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

    private boolean enter() {
        keepSize();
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
