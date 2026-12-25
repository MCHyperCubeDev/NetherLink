package dev.netherlink.agent;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import dev.netherlink.root.DisplayHost;

/** 用 root 开的一块后台屏幕（见 DisplayHost）。游戏在上面运行时，手机可以锁屏、息屏或用别的应用。 */
final class RootDisplay {
    private static final String TAG = "NetherLink";
    private static final int MIN_SDK = 33;
    private static final int WIDTH = 1280;
    private static final int HEIGHT = 720;
    private static final int DENSITY = 320;
    /** 第一次使用时，root 管理器会等用户点允许。 */
    private static final long OPEN_TIMEOUT_S = 20;

    private final Process process;
    final int id;

    private RootDisplay(Process process, int id) {
        this.process = process;
        this.id = id;
    }

    /** 失败时异常的 message 可以直接给用户看。 */
    static RootDisplay open(Context context) throws IOException {
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            throw new IOException("后台屏幕需要 Android 13 以上");
        }
        String command = "CLASSPATH='" + context.getPackageCodePath() + "' exec app_process /system/bin "
                + DisplayHost.class.getName() + " " + WIDTH + " " + HEIGHT + " " + DENSITY;
        Process process;
        try {
            // 先由 root 切换到 shell 用户：创建可信虚拟屏需要的是 shell 的权限，不需要一直以 root 运行
            process = new ProcessBuilder("su", "2000", "-c", command).redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new IOException("没有找到 su：手机没有 root，或 root 管理器对 NetherLink 隐藏了它", e);
        }
        BlockingQueue<String> first = new ArrayBlockingQueue<>(1);
        Thread reader = new Thread(() -> read(process, first), "nl-root-display");
        reader.setDaemon(true);
        reader.start();
        String line = null;
        try {
            line = first.poll(OPEN_TIMEOUT_S, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (line != null && line.matches("display \\d+")) {
            return new RootDisplay(process, Integer.parseInt(line.substring("display ".length())));
        }
        close(process);
        throw new IOException(line == null ? "等待 root 授权超时：请在 root 管理器里允许 NetherLink"
                : "无法创建后台屏幕：" + (line.isEmpty() ? "root 被拒绝，请在 root 管理器里允许 NetherLink" : line));
    }

    // 第一个结果之前的其他输出（root 管理器或系统的提示）留作失败原因
    private static void read(Process process, BlockingQueue<String> first) {
        String last = "";
        try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                Log.i(TAG, "root_display " + line);
                if (line.matches("display \\d+") || line.startsWith("error ")) {
                    first.offer(line);
                }
                last = line;
            }
        } catch (IOException ignored) {
            // 进程已结束
        }
        first.offer(last);
    }

    boolean alive() {
        return process.isAlive();
    }

    void close() {
        close(process);
    }

    private static void close(Process process) {
        try {
            process.getOutputStream().close(); // DisplayHost 读到结束后自己退出；它不是本应用的进程，不能直接杀
        } catch (IOException ignored) {
            // 已经退出
        }
    }
}
