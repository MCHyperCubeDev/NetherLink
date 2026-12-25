package com.mojang.minecraftpe;

/**
 * 只参与编译的声明。运行时由 dev 版（com.netease.mctest）提供真实实现：
 * public class MainActivity extends com.google.androidgamesdk.GameActivity。
 * 这里只声明 NetherLink 的薄子类需要覆盖的部分（签名已与 dev 3.10.100.301421 的 dex 核对），
 * 不要在这里添加任何实现。
 */
public class MainActivity extends android.app.Activity {
    /** native 层在登录流程中回调，用于初始化网易 SDK。 */
    public boolean unisdkInit() {
        throw new UnsupportedOperationException("compile-only");
    }

    /** native 层上报运行时状态（JSON），其中包含 engineIsReady、top_screen 等。 */
    public void setRuntimeMsg(String message) {
        throw new UnsupportedOperationException("compile-only");
    }

    /** 继承自 GameActivity：窗口内容区域变化时通知引擎，引擎据此决定视口大小。 */
    protected void onContentRectChangedNative(long handle, int x, int y, int width, int height) {
        throw new UnsupportedOperationException("compile-only");
    }

    /** 继承自 GameActivity：把配置变化通知引擎。 */
    protected void onConfigurationChangedNative(long handle, android.content.res.Configuration configuration) {
        throw new UnsupportedOperationException("compile-only");
    }

    protected void onSurfaceChangedNative(long handle, android.view.Surface surface, int format, int width, int height) {
        throw new UnsupportedOperationException("compile-only");
    }

    /** 继承自 GameActivity：SurfaceHolder.Callback。 */
    public void surfaceChanged(android.view.SurfaceHolder holder, int format, int width, int height) {
        throw new UnsupportedOperationException("compile-only");
    }

    // native 层查询屏幕尺寸
    public int getScreenWidth() {
        throw new UnsupportedOperationException("compile-only");
    }

    public int getScreenHeight() {
        throw new UnsupportedOperationException("compile-only");
    }

    public int getDisplayWidth() {
        throw new UnsupportedOperationException("compile-only");
    }

    public int getDisplayHeight() {
        throw new UnsupportedOperationException("compile-only");
    }

    /** 通知引擎尺寸变化。 */
    public void nativeResize(int width, int height) {
        throw new UnsupportedOperationException("compile-only");
    }

    /** native 层每帧回调。 */
    public void tick() {
        throw new UnsupportedOperationException("compile-only");
    }
}
