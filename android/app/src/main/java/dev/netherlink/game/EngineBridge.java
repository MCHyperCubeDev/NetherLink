package dev.netherlink.game;

import android.app.Activity;
import android.content.res.Configuration;
import android.view.SurfaceHolder;

import com.facebook.react.bridge.Callback;

/**
 * 游戏内 Python 桥：经 libnetherlink_game.so 转发到 dev 版引擎导出的 nativeJsCall。
 * 只在游戏类加载器中加载，保证与 libminecraftpe.so 处在同一个 linker namespace。
 */
final class EngineBridge {
    static {
        System.loadLibrary("netherlink_game");
    }

    private static boolean initialized;

    private EngineBridge() {}

    static synchronized void initialize(String enginePath) {
        if (!initialized) {
            nativeInitialize(enginePath);
            initialized = true;
        }
    }

    /** message：{"module_name":..., "func_name":..., "args":[...], "use_instance":false} */
    static void call(Activity activity, String message, Callback callback) {
        nativeJsCall(activity, message, callback);
    }

    /**
     * 只执行平台 Activity 自己的 onPause / onResume，跳过 dev 版各级父类的重写，引擎因此不知道暂停。
     * Java 的 super 只能调用直接父类，所以经 JNI 的非虚调用完成。
     */
    static void frameworkPause(Activity activity) {
        nativeActivityOnly(activity, "onPause");
    }

    static void frameworkResume(Activity activity) {
        nativeActivityOnly(activity, "onResume");
    }

    /**
     * 只执行 GameActivity 的处理，跳过 dev 版 MainActivity 的重写：后者会把小窗的实际尺寸另行告诉引擎（见 PipMode）。
     * 返回 false 表示没有执行。
     */
    static boolean surfaceChanged(Activity activity, SurfaceHolder holder, int format, int width, int height) {
        return nativeSurfaceChanged(activity, holder, format, width, height);
    }

    static boolean configurationChanged(Activity activity, Configuration configuration) {
        return nativeConfigurationChanged(activity, configuration);
    }

    private static native boolean nativeSurfaceChanged(Activity activity, SurfaceHolder holder, int format, int width, int height);

    private static native boolean nativeConfigurationChanged(Activity activity, Configuration configuration);

    private static native void nativeActivityOnly(Activity activity, String method);

    private static native void nativeInitialize(String enginePath);

    private static native void nativeJsCall(Object activity, String message, Object callback);
}
