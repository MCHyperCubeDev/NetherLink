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

    // 继承自 GameActivity：把窗口的变化通知引擎
    protected native void onStartNative(long handle);

    protected native void onStopNative(long handle);

    protected void onContentRectChangedNative(long handle, int x, int y, int width, int height) {
        throw new UnsupportedOperationException("compile-only");
    }

    protected void onConfigurationChangedNative(long handle, android.content.res.Configuration configuration) {
        throw new UnsupportedOperationException("compile-only");
    }

    protected void onSurfaceChangedNative(long handle, android.view.Surface surface, int format, int width, int height) {
        throw new UnsupportedOperationException("compile-only");
    }

    // 屏幕方向与尺寸，由 native 层或 dev 版自己调用
    public int getOrientation() {
        throw new UnsupportedOperationException("compile-only");
    }

    public int getDeviceOrientation() {
        throw new UnsupportedOperationException("compile-only");
    }

    public void changeOrientation(int orientation) {
        throw new UnsupportedOperationException("compile-only");
    }

    public void changeOrientationOnUiThread(int orientation) {
        throw new UnsupportedOperationException("compile-only");
    }

    public boolean checkKeepStartSize() {
        throw new UnsupportedOperationException("compile-only");
    }

    public void repairDisplayMetrics() {
        throw new UnsupportedOperationException("compile-only");
    }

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

    public native void nativeChangeOrientation(int orientation);

    /** native 层每帧回调。 */
    public void tick() {
        throw new UnsupportedOperationException("compile-only");
    }
}
