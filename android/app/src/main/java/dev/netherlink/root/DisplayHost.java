package dev.netherlink.root;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 后台屏幕的持有者：不在应用进程里，而由 RootDisplay 经 su 以 shell 身份（uid 2000）用 app_process 运行。
 * shell 有权创建"可信、独立供电、始终解锁"的虚拟屏，普通应用没有（见 docs/spike-results.md #13）。
 *
 * 创建成功后向标准输出写一行 "display <id>"，失败写 "error <原因>"。标准输入关闭（agent 主动关闭或已经死亡）时退出，
 * 虚拟屏随之销毁，上面的游戏也一起结束，不会跳到手机屏幕上。
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
@TargetApi(33)
public final class DisplayHost {
    private static final int SHELL_UID = 2000;
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final long KEEP_AWAKE_MS = 3_000;

    // DisplayManager 的 VIRTUAL_DISPLAY_FLAG_*，后几项是隐藏 API
    private static final int PUBLIC = 1; // 公开的可信屏允许应用自己把 Activity 启动上去
    private static final int OWN_CONTENT_ONLY = 1 << 3;
    private static final int SUPPORTS_TOUCH = 1 << 6;
    private static final int DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int TRUSTED = 1 << 10;
    private static final int OWN_DISPLAY_GROUP = 1 << 11; // 与手机屏幕分开供电
    private static final int ALWAYS_UNLOCKED = 1 << 12;
    private static final int TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int OWN_FOCUS = 1 << 14; // Android 14：不抢手机屏幕上的输入焦点

    private DisplayHost() {}

    public static void main(String[] args) {
        try {
            VirtualDisplay display = create(Integer.parseInt(args[0]), Integer.parseInt(args[1]), Integer.parseInt(args[2]));
            int id = display.getDisplay().getDisplayId();
            System.out.println("display " + id);
            System.out.flush();
            Thread awake = new Thread(() -> keepAwake(id), "keep-awake");
            awake.setDaemon(true);
            awake.start();
            while (System.in.read() >= 0) {
                // 只等待关闭
            }
            display.release();
        } catch (IOException closed) {
            // 与 agent 的管道已断开
        } catch (Throwable error) {
            Throwable cause = error;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            System.out.println("error " + String.valueOf(cause).replace('\n', ' '));
            System.out.flush();
        }
        System.exit(0);
    }

    private static VirtualDisplay create(int width, int height, int density) throws ReflectiveOperationException {
        Looper.prepareMainLooper();
        HandlerThread thread = new HandlerThread("frames");
        thread.start();
        // 没有输出目标的虚拟屏会被当作关闭；画面本身用不到（截图直接抓游戏的图层），取出就丢
        ImageReader reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(source -> {
            Image image = source.acquireLatestImage();
            if (image != null) {
                image.close();
            }
        }, new Handler(thread.getLooper()));

        int flags = PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT_ON_REMOVAL
                | TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | TOUCH_FEEDBACK_DISABLED;
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            flags |= OWN_FOCUS;
        }
        Constructor<DisplayManager> constructor = DisplayManager.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        VirtualDisplay display = constructor.newInstance(shellContext())
                .createVirtualDisplay("NetherLink", width, height, density, reader.getSurface(), flags);
        if (display == null) {
            throw new IllegalStateException("system returned no display");
        }
        return display;
    }

    /** app_process 里没有 Application：补一个 ActivityThread 取得系统 Context，并以 shell 的包名示人。 */
    private static Context shellContext() throws ReflectiveOperationException {
        Class<?> type = Class.forName("android.app.ActivityThread");
        Constructor<?> constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object thread = constructor.newInstance();
        Field current = type.getDeclaredField("sCurrentActivityThread");
        current.setAccessible(true);
        current.set(null, thread);
        Field system = type.getDeclaredField("mSystemThread");
        system.setAccessible(true);
        system.setBoolean(thread, true);
        Context base = (Context) type.getDeclaredMethod("getSystemContext").invoke(thread);
        return new ContextWrapper(base) {
            @Override
            public String getPackageName() {
                return SHELL_PACKAGE;
            }

            @Override
            public String getOpPackageName() {
                return SHELL_PACKAGE;
            }

            @Override
            public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(SHELL_UID).setPackageName(SHELL_PACKAGE).build();
            }

            @Override
            public Context getApplicationContext() {
                return this;
            }
        };
    }

    /** 独立供电的屏幕也有自己的息屏计时：定期报告活动，只作用于这块屏，不会点亮手机屏幕。 */
    private static void keepAwake(int displayId) {
        try {
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "power");
            Object power = Class.forName("android.os.IPowerManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            Method activity = Class.forName("android.os.IPowerManager")
                    .getMethod("userActivity", int.class, long.class, int.class, int.class);
            while (true) {
                activity.invoke(power, displayId, SystemClock.uptimeMillis(), 0, 0);
                SystemClock.sleep(KEEP_AWAKE_MS);
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            // 游戏窗口自己也要求保持亮屏，这里只是补充
            System.out.println("warning keep-awake: " + error);
            System.out.flush();
        }
    }
}
