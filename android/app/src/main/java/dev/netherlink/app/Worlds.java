package dev.netherlink.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Set;

/** 存档页与存档设置页共用：选项的取值与名称、进入存档、错误说明。取值与 agent 的 world.* 方法一致（mod_store.cpp）。 */
final class Worlds {
    static final String[] TYPES = {"flat", "infinite", "old"};
    static final String[] TYPE_NAMES = {"超平坦", "无限", "旧版有限"};
    static final String[] MODES = {"creative", "survival", "adventure"};
    static final String[] MODE_NAMES = {"创造", "生存", "冒险"};
    static final String[] DIFFICULTIES = {"peaceful", "easy", "normal", "hard"};
    static final String[] DIFFICULTY_NAMES = {"和平", "简单", "普通", "困难"};
    static final String[][] RULES = {
            {"cheats", "允许作弊", "可以使用命令"},
            {"keep_inventory", "死亡不掉落", "死亡后保留物品"},
            {"daylight_cycle", "昼夜更替", "关闭后时间停住"},
            {"weather_cycle", "天气变化", "关闭后天气不再改变"},
            {"mob_spawn", "生成生物", "和平难度下仍然没有怪物"},
    };
    /** agent 限制种子最多 32 字节。 */
    static final int MAX_SEED_BYTES = 32;

    private static final int MAX_ID_LENGTH = 40;

    private Worlds() {}

    static int indexOf(String[] values, String value) {
        for (int index = 0; index < values.length; index++) {
            if (values[index].equals(value)) {
                return index;
            }
        }
        return 0;
    }

    static String nameOf(String[] values, String[] names, String value) {
        return names[indexOf(values, value)];
    }

    /** 由存档名生成 ID（目录名，只能用字母、数字和 _-）；没有可用字符或已被占用时用时间。 */
    static String newId(String name, Set<String> taken) {
        String id = name.trim().replaceAll("\\s+", "_");
        if (id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0," + (MAX_ID_LENGTH - 1) + "}")) {
            boolean free = true;
            for (String other : taken) {
                free &= !other.equalsIgnoreCase(id); // 外部存储不区分大小写
            }
            if (free) {
                return id;
            }
        }
        return "world_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date());
    }

    static JSONArray list(JSONObject result) {
        JSONObject value = result.optJSONObject("result");
        JSONArray worlds = value != null ? value.optJSONArray("worlds") : null;
        return worlds != null ? worlds : new JSONArray();
    }

    /** 全屏进入存档。游戏已在运行时先确认，因为会先关掉它。onStart 在真正开始启动时调用，onDone 给出是否启动成功。 */
    static void enter(Activity activity, AgentClient client, JSONObject state, String id, String name,
                      Runnable onStart, java.util.function.Consumer<Boolean> onDone) {
        JSONObject game = state != null ? state.optJSONObject("game") : null;
        String phase = game != null ? game.optString("phase", "none") : "none";
        boolean live = !phase.isEmpty() && !"none".equals(phase) && !"exited".equals(phase);
        if (!live) {
            launch(activity, client, id, name, onStart, onDone);
            return;
        }
        String current = game.optString("world_name", "");
        new AlertDialog.Builder(activity)
                .setTitle("关掉正在运行的游戏？")
                .setMessage((current.isEmpty() ? "游戏正在运行。" : "游戏正在运行“" + current + "”。")
                        + "继续会先关掉它，再进入“" + name + "”。如果 AI 正在使用游戏，它的操作会中断。")
                .setNegativeButton("取消", (dialog, which) -> onDone.accept(false))
                .setOnCancelListener(dialog -> onDone.accept(false))
                .setPositiveButton("关掉并进入", (dialog, which) -> launch(activity, client, id, name, onStart, onDone))
                .show();
    }

    private static void launch(Activity activity, AgentClient client, String id, String name,
                               Runnable onStart, java.util.function.Consumer<Boolean> onDone) {
        onStart.run();
        String request = object("world", id, "world_name", name).toString();
        client.call(service -> service.launchGame(request), result -> {
            boolean ok = result.optBoolean("ok");
            if (!ok) {
                showError(activity, "没能进入存档", result, () -> onDone.accept(false));
            } else {
                onDone.accept(true);
            }
        });
    }

    static void showError(Activity activity, String title, JSONObject result, Runnable onClose) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        JSONObject error = result.optJSONObject("error");
        String code = error != null ? error.optString("code") : "";
        String message;
        if ("game_world_not_ready".equals(code)) {
            message = "游戏正在使用这个存档，请先停止游戏。";
        } else {
            message = error != null ? error.optString("message", "未知错误") : "未知错误";
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle(title).setMessage(message)
                .setPositiveButton("知道了", null)
                .setOnDismissListener(d -> {
                    if (onClose != null) {
                        onClose.run();
                    }
                });
        if ("needs_user_action".equals(code) || "runtime_not_installed".equals(code)) {
            dialog.setNeutralButton("去处理", (d, which) -> activity.startActivity(new Intent(activity, OnboardingActivity.class)));
        }
        dialog.show();
    }

    static JSONObject object(Object... pairs) {
        JSONObject value = new JSONObject();
        try {
            for (int index = 0; index + 1 < pairs.length; index += 2) {
                value.put((String) pairs[index], pairs[index + 1]);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return value;
    }
}
