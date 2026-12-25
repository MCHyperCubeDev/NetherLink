package dev.netherlink.agent;

import android.content.Context;

import java.io.File;

/**
 * 跨进程共享的小标记，存为私有目录下的文件（多进程下 SharedPreferences 有缓存问题）。
 */
public final class AgentPrefs {
    private static final String CONSOLE = "agent/console-enabled";
    private static final String ROOT_DISPLAY = "agent/root-display-enabled";

    private AgentPrefs() {}

    /** 悬浮控制台（用户调试路线，design.md §16）是否开启；agent 重启后保持。 */
    static boolean consoleEnabled(Context context) {
        return new File(context.getFilesDir(), CONSOLE).isFile();
    }

    static void setConsoleEnabled(Context context, boolean enabled) {
        set(context, CONSOLE, enabled);
    }

    /** 电脑或 Agent 启动的游戏是否放到后台屏幕上运行（需要 root，见 RootDisplay）。 */
    public static boolean rootDisplayEnabled(Context context) {
        return new File(context.getFilesDir(), ROOT_DISPLAY).isFile();
    }

    static void setRootDisplayEnabled(Context context, boolean enabled) {
        set(context, ROOT_DISPLAY, enabled);
    }

    private static void set(Context context, String name, boolean enabled) {
        File file = new File(context.getFilesDir(), name);
        if (enabled) {
            AgentController.write(file, String.valueOf(System.currentTimeMillis()));
        } else if (file.isFile() && !file.delete()) {
            android.util.Log.w("NetherLink", "cannot clear " + name);
        }
    }
}
