package dev.netherlink.game;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.content.res.loader.ResourcesLoader;
import android.content.res.loader.ResourcesProvider;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.Window;
import android.view.WindowManager;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 继承 dev 版 MainActivity 的薄子类，只做这些事：
 * 1. 让 Activity 的资源与主题来自 dev 版 APK（ResourcesLoader，API 30+；主题 ID 读自 dev 版 Manifest）；
 * 2. getClassLoader 返回游戏类加载器；
 * 3. 跳过网易 SDK 初始化与登录（unisdkInit），改为引擎就绪后经 Python 桥离线进世界（OfflineLauncher）；
 * 4. 不注册 dev 版的移动网络提醒（见 registerReceiver）；
 * 5. 后台启动时以画中画运行（见 PipMode），或在后台屏幕上运行（EXTRA_OFFSCREEN），期间不让引擎暂停；
 * 6. 记录生命周期证据。
 * 除 unisdkInit 外，不改写任何 native 回调的行为（setRuntimeMsg、tick 只观察后交还父类）。
 *
 * 本类只在游戏类加载器中使用；编译时依赖 engine-contract 中的空声明。
 */
public class NlGameActivity extends com.mojang.minecraftpe.MainActivity implements PipMode.Engine {
    private static String runtimeApk;
    private static String[] runtimeSplits = new String[0];
    private static String runtimeLibDir;
    private static String sessionDir;

    /** dev 版在 onResume 注册、onPause 注销的网络监听：Wi-Fi 断开且有移动网络时弹"正在使用移动网络"提醒。 */
    private static final String NETWORK_NAG = "com.mojang.minecraftpe.mcNetWorkStateReceiver";

    private OfflineLauncher launcher;
    private AgentLink agentLink;
    private BroadcastReceiver suppressedReceiver;
    private PipMode pip;
    private boolean offscreen; // 见 GameContract.EXTRA_OFFSCREEN
    /** 引擎所知的状态；画中画期间与系统给 Activity 的状态不同。 */
    private boolean engineResumed;
    private boolean engineFocused;
    private Configuration windowConfiguration;
    private long nativeHandle; // GameActivity 的 native 对象，取自它自己的回调
    private int surfaceFormat;
    private int sizeNotes;
    private final Map<String, Object> answers = new ConcurrentHashMap<>();
    private final Set<String> nativeQueries = ConcurrentHashMap.newKeySet();

    /** 由 GameComponentFactory 在构造实例前通过反射调用。 */
    public static void configure(String apk, String[] splits, String libDir, String session) {
        runtimeApk = apk;
        runtimeSplits = splits == null ? new String[0] : splits;
        runtimeLibDir = libDir;
        sessionDir = session;
        Bootstrap.open(session, "game");
    }

    @Override
    protected void attachBaseContext(Context base) {
        Bootstrap.record("attach_base_context");
        try {
            Context context = base.createConfigurationContext(base.getResources().getConfiguration());
            ResourcesLoader loader = new ResourcesLoader();
            addApk(loader, runtimeApk);
            for (String split : runtimeSplits) {
                addApk(loader, split);
            }
            context.getResources().addLoaders(loader);
            // dev 版部分代码通过 Application 的 Resources 读取自身资源（如 SetImageBitMap -> openRawResource）。
            // :game 进程的 Application 只服务游戏，同样挂上 dev 版资源。
            boolean applicationAttached = false;
            Context application = base.getApplicationContext();
            if (application != null) {
                application.getResources().addLoaders(loader);
                applicationAttached = true;
            }
            super.attachBaseContext(context);
            Bootstrap.record("resources_attached", Bootstrap.detail("apk", runtimeApk, "splits", runtimeSplits.length,
                    "application_resources", applicationAttached));
        } catch (IOException | RuntimeException error) {
            Bootstrap.record("resources_failed", Bootstrap.error(error));
            throw new IllegalStateException("NetherLink: cannot attach runtime resources", error);
        }
    }

    private static void addApk(ResourcesLoader loader, String path) throws IOException {
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.MODE_READ_ONLY)) {
            loader.addProvider(ResourcesProvider.loadFromApk(fd));
        }
    }

    @Override
    public ClassLoader getClassLoader() {
        return NlGameActivity.class.getClassLoader();
    }

    @Override
    public void onCreate(Bundle state) {
        int theme = getIntent().getIntExtra(GameContract.EXTRA_RUNTIME_THEME, 0);
        Bootstrap.record("on_create_enter", Bootstrap.detail(
                "has_params", getIntent().hasExtra(GameContract.EXTRA_ENGINE_PARAMS),
                "theme", "0x" + Integer.toHexString(theme)));
        if (theme != 0) {
            // GameActivity 继承 AppCompatActivity，必须在 super.onCreate 之前换成 dev 版声明的 AppCompat 主题
            setTheme(theme);
        }
        offscreen = isOffscreen(this);
        pip = new PipMode(this, getIntent().getBooleanExtra(GameContract.EXTRA_PICTURE_IN_PICTURE, false), this);
        try {
            super.onCreate(state);
        } catch (RuntimeException | Error error) {
            Bootstrap.record("on_create_failed", Bootstrap.error(error));
            throw error;
        }
        Bootstrap.record("on_create_exit", Bootstrap.detail("finishing", isFinishing()));
        if (offscreen) {
            super.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            noteDisplay();
        }
        try {
            String worldId = getIntent().getStringExtra(GameContract.EXTRA_WORLD_ID);
            String worldName = getIntent().getStringExtra(GameContract.EXTRA_WORLD_NAME);
            launcher = OfflineLauncher.create(new File(runtimeLibDir, "libminecraftpe.so").getAbsolutePath(),
                    new File[]{getExternalFilesDir(null), getFilesDir()}, new File(sessionDir),
                    new File(getFilesDir(), "nl/worlds"),
                    worldId != null ? worldId : GameContract.DEFAULT_WORLD_ID,
                    worldName != null ? worldName : GameContract.DEFAULT_WORLD_NAME,
                    getIntent().getStringExtra(GameContract.EXTRA_DEBUG_SCRIPT),
                    getIntent().getIntExtra(GameContract.EXTRA_RUNTIME_PORT, 0),
                    getIntent().getStringExtra(GameContract.EXTRA_RUNTIME_TOKEN));
            Bootstrap.record("offline_launcher_ready", Bootstrap.detail(
                    "external_root", String.valueOf(getExternalFilesDir(null)), "internal_root", getFilesDir().getAbsolutePath(),
                    "debug_script", String.valueOf(getIntent().getStringExtra(GameContract.EXTRA_DEBUG_SCRIPT))));
        } catch (Exception error) {
            Bootstrap.record("offline_launcher_failed", Bootstrap.error(error));
        }
        // 绑定 agent：游戏与 agent 同生共死（见 AgentLink）。证据同时转发给 agent。
        String sessionId = getIntent().getStringExtra(GameContract.EXTRA_SESSION_ID);
        if (sessionId == null) {
            sessionId = new File(sessionDir).getName();
        }
        agentLink = new AgentLink(this, sessionId, (port, token) -> {
            OfflineLauncher current = launcher;
            if (current != null) {
                current.retarget(port, token);
            }
        });
        Bootstrap.setSink(agentLink::report);
        agentLink.bind();
    }

    /**
     * 不注册移动网络提醒。它用 onReceive 收到的 Context 弹 AlertDialog，而本类的 base context 是带 dev 版资源的
     * 配置 Context（见 attachBaseContext），不是 Activity，没有窗口令牌：一弹就抛 BadTokenException，整个游戏进程崩溃
     * （模拟器的虚拟 Wi-Fi 偶尔掉线就会触发）。这个提醒对 AI 驱动没有意义，弹出来还会挡住游戏，所以直接不注册。
     * 其他监听原样交给父类。
     */
    @Override
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter) {
        if (receiver != null && NETWORK_NAG.equals(receiver.getClass().getName())) {
            if (suppressedReceiver == null) {
                Bootstrap.record("network_nag_suppressed");
            }
            suppressedReceiver = receiver;
            return null;
        }
        return super.registerReceiver(receiver, filter);
    }

    @Override
    public void unregisterReceiver(BroadcastReceiver receiver) {
        if (receiver != null && receiver == suppressedReceiver) {
            return; // 从未注册：交给父类会抛 IllegalArgumentException
        }
        super.unregisterReceiver(receiver);
    }

    /** 跳过网易 SDK 初始化：它会进入用户协议与账号登录，自动化测试不需要也不能依赖它。 */
    @Override
    public boolean unisdkInit() {
        Bootstrap.record("unisdk_init_skipped");
        return true;
    }

    @Override
    public void setRuntimeMsg(String message) {
        OfflineLauncher current = launcher;
        if (current != null) {
            current.onRuntimeMessage(message);
        }
        super.setRuntimeMsg(message);
    }

    @Override
    public void tick() {
        super.tick();
        OfflineLauncher current = launcher;
        if (current != null) {
            current.tick(this);
        }
    }

    @Override
    protected void onStart() {
        Bootstrap.record("on_start");
        super.onStart();
    }

    @Override
    protected void onResume() {
        Bootstrap.record("on_resume");
        if (engineResumed) {
            EngineBridge.frameworkResume(this); // 从画中画展开：引擎一直在运行
        } else {
            super.onResume();
            engineResumed = true;
        }
        pip.onResume();
        if (offscreen) {
            // Android 13 的后台屏幕没有自己的焦点，窗口可能一直收不到
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (engineResumed && !engineFocused) {
                    focusEngine(true);
                }
            }, 2_000);
        }
    }

    static boolean isOffscreen(Activity activity) {
        return activity.getIntent().getBooleanExtra(GameContract.EXTRA_OFFSCREEN, false);
    }

    private void noteDisplay() {
        Display display = getDisplay();
        Bootstrap.record("offscreen_display", Bootstrap.detail("id", display == null ? -1 : display.getDisplayId(),
                "state", display == null ? -1 : display.getState()));
    }

    @Override
    protected void onPause() {
        if (!engineResumed) { // 离开全屏前已经暂停，见 suspend
            EngineBridge.frameworkPause(this);
            return;
        }
        if (offscreen || pip.keepsRunning()) {
            EngineBridge.frameworkPause(this);
            if (!engineFocused) { // 熄屏再亮屏后直接回到画中画：窗口不会再得到焦点
                focusEngine(true);
            }
            return;
        }
        pauseEngine();
    }

    private void pauseEngine() {
        Bootstrap.record("on_pause");
        engineResumed = false;
        super.onPause();
    }

    @Override
    public void suspend() {
        if (engineFocused) {
            focusEngine(false);
        }
        if (engineResumed) {
            pauseEngine();
        }
    }

    @Override
    public void resume() {
        if (!engineResumed) {
            super.onResume();
            engineResumed = true;
        }
        if (!engineFocused) {
            focusEngine(true);
        }
        refresh();
    }

    @Override
    public void refresh() {
        SurfaceView view = ScreenCapture.findSurface(getWindow().getDecorView());
        if (nativeHandle == 0 || view == null || !view.getHolder().getSurface().isValid()) {
            return;
        }
        int width = view.getWidth();
        int height = view.getHeight();
        resetMetrics("activity", super.getResources(), width, height);
        resetMetrics("application", getApplicationContext().getResources(), width, height);
        if (windowConfiguration != null) {
            super.onConfigurationChangedNative(nativeHandle, new Configuration(windowConfiguration));
        }
        super.onSurfaceChangedNative(nativeHandle, view.getHolder().getSurface(), surfaceFormat, width, height);
        // 引擎可能忽略与上次相同的区域，所以先给一个不同的
        super.onContentRectChangedNative(nativeHandle, 0, 0, width - 2, height);
        super.onContentRectChangedNative(nativeHandle, 0, 0, width, height);
        noteSize("resent", width + "x" + height);
    }

    /** 游戏的 Context 不随窗口更新（见 attachBaseContext）：屏幕旋转后，其中的尺寸会是整个竖屏。 */
    private void resetMetrics(String owner, Resources resources, int width, int height) {
        DisplayMetrics metrics = resources.getDisplayMetrics();
        noteSize("metrics_" + owner, metrics.widthPixels + "x" + metrics.heightPixels);
        metrics.widthPixels = width;
        metrics.heightPixels = height;
    }

    // 引擎由这三项得知窗口尺寸。记下每次变化：切换小窗后引擎仍用旧尺寸时，据此查明它信了哪一项。
    @Override
    protected void onContentRectChangedNative(long handle, int x, int y, int width, int height) {
        nativeHandle = handle;
        noteSize("rect", x + "," + y + " " + width + "x" + height);
        super.onContentRectChangedNative(handle, x, y, width, height);
    }

    @Override
    protected void onSurfaceChangedNative(long handle, Surface surface, int format, int width, int height) {
        nativeHandle = handle;
        surfaceFormat = format;
        noteSize("surface", width + "x" + height);
        super.onSurfaceChangedNative(handle, surface, format, width, height);
    }

    @Override
    protected void onConfigurationChangedNative(long handle, Configuration configuration) {
        nativeHandle = handle;
        noteSize("config", configuration.screenWidthDp + "x" + configuration.screenHeightDp + "dp "
                + (configuration.orientation == Configuration.ORIENTATION_PORTRAIT ? "portrait" : "landscape"));
        super.onConfigurationChangedNative(handle, configuration);
    }

    private void noteSize(String source, String size) {
        if (sizeNotes++ < 80) {
            Bootstrap.record("engine_size", Bootstrap.detail(source, size));
        }
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        windowConfiguration = configuration;
        super.onConfigurationChanged(configuration);
    }

    @Override
    public WindowManager getWindowManager() {
        noteNativeQuery("getWindowManager");
        return super.getWindowManager();
    }

    @Override
    public Object getSystemService(String name) {
        noteNativeQuery("getSystemService " + name);
        return super.getSystemService(name);
    }

    @Override
    public Resources getResources() {
        noteNativeQuery("getResources");
        return super.getResources();
    }

    @Override
    public Window getWindow() {
        noteNativeQuery("getWindow");
        return super.getWindow();
    }

    // 画中画的游戏始终是横屏，与桌面的方向无关。dev 版会把整个屏幕的方向告诉引擎：回到竖屏桌面后，引擎就把宽高对调，
    // 小窗里只剩背景色。所以查询方向一律答 0，也不让它改变方向或改写屏幕尺寸。
    @Override
    public int getOrientation() {
        int actual = super.getOrientation();
        noteAnswer("getOrientation", actual);
        return fixedOrientation() ? 0 : actual;
    }

    @Override
    public int getDeviceOrientation() {
        int actual = super.getDeviceOrientation();
        noteAnswer("getDeviceOrientation", actual);
        return fixedOrientation() ? 0 : actual;
    }

    @Override
    public boolean checkKeepStartSize() {
        boolean actual = super.checkKeepStartSize();
        noteAnswer("checkKeepStartSize", actual);
        return !fixedOrientation() && actual;
    }

    @Override
    public void changeOrientation(int orientation) {
        noteAnswer("changeOrientation", orientation);
        if (!fixedOrientation()) {
            super.changeOrientation(orientation);
        }
    }

    @Override
    public void changeOrientationOnUiThread(int orientation) {
        noteAnswer("changeOrientationOnUiThread", orientation);
        if (!fixedOrientation()) {
            super.changeOrientationOnUiThread(orientation);
        }
    }

    @Override
    public void nativeChangeOrientation(int orientation) {
        noteAnswer("nativeChangeOrientation", orientation);
        if (!fixedOrientation()) {
            super.nativeChangeOrientation(orientation);
        }
    }

    @Override
    public void repairDisplayMetrics() {
        noteAnswer("repairDisplayMetrics", "called");
        if (!fixedOrientation()) {
            super.repairDisplayMetrics();
        }
    }

    @Override
    public int getScreenWidth() {
        int actual = super.getScreenWidth();
        noteAnswer("getScreenWidth", actual);
        return windowSize(true, actual);
    }

    @Override
    public int getScreenHeight() {
        int actual = super.getScreenHeight();
        noteAnswer("getScreenHeight", actual);
        return windowSize(false, actual);
    }

    @Override
    public int getDisplayWidth() {
        int actual = super.getDisplayWidth();
        noteAnswer("getDisplayWidth", actual);
        return windowSize(true, actual);
    }

    @Override
    public int getDisplayHeight() {
        int actual = super.getDisplayHeight();
        noteAnswer("getDisplayHeight", actual);
        return windowSize(false, actual);
    }

    /** dev 版答的是整个手机的尺寸，竖屏桌面上是 1440×3200；小窗启动的游戏改答自己画面的尺寸。 */
    private int windowSize(boolean width, int actual) {
        SurfaceView view = fixedOrientation() ? ScreenCapture.findSurface(getWindow().getDecorView()) : null;
        int size = view == null ? 0 : width ? view.getWidth() : view.getHeight();
        return size > 0 ? size : actual;
    }

    private boolean fixedOrientation() {
        return offscreen || pip != null && pip.wanted();
    }

    /** 每个查询只在答案变化时记录。 */
    private void noteAnswer(String what, Object value) {
        if (answers != null && !value.equals(answers.put(what, value))) {
            noteSize(what, String.valueOf(value));
        }
    }

    /** 记下 native 层与 dev 版代码经哪些方法查询窗口（每个调用处一次），用于查明引擎从哪里得到渲染尺寸。 */
    private void noteNativeQuery(String what) {
        if (nativeQueries == null || nativeQueries.size() >= 40) {
            return;
        }
        StackTraceElement[] stack = new Throwable().getStackTrace(); // [0] 本方法，[1] 被重写的方法，[2] 调用者
        String caller = "native";
        if (stack.length > 2) {
            StackTraceElement frame = stack[2];
            if (frame.getClassName().startsWith("com.mojang")) {
                caller = frame.getClassName().replace("com.mojang.minecraftpe.", "") + "." + frame.getMethodName();
            } else if (!frame.isNativeMethod()) {
                return;
            } else {
                caller = "native in " + frame.getMethodName();
            }
        }
        if (nativeQueries.add(what + caller)) {
            Bootstrap.record("native_query", Bootstrap.detail("what", what, "caller", caller));
        }
    }

    private void focusEngine(boolean focused) {
        engineFocused = focused;
        super.onWindowFocusChanged(focused);
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        if (focused || !offscreen && (pip == null || !pip.keepsRunning())) {
            focusEngine(focused);
        }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        pip.onUserLeave();
    }

    @Override
    public void onPictureInPictureModeChanged(boolean active, Configuration configuration) {
        super.onPictureInPictureModeChanged(active, configuration);
        windowConfiguration = configuration;
        pip.onChanged(active);
    }

    @Override
    protected void onStop() {
        Bootstrap.record("on_stop");
        if (offscreen) {
            noteDisplay();
        }
        pip.onStop();
        // 画中画被关闭或熄屏：补上之前没有告诉引擎的失去焦点与暂停
        if (engineFocused) {
            focusEngine(false);
        }
        if (engineResumed) {
            pauseEngine();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        Bootstrap.record("on_destroy", Bootstrap.detail("finishing", isFinishing()));
        if (isFinishing() && agentLink != null) {
            agentLink.unbind();
        }
        super.onDestroy();
    }
}
