package dev.netherlink.app;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import dev.netherlink.R;
import dev.netherlink.app.ui.Palette;
import dev.netherlink.app.ui.Ui;

/** 存档：手机上的存档列表，可以新建、改设置、删除和直接进入。数据来自 agent（与 nlk world 相同）。 */
public final class WorldsActivity extends NlActivity implements AgentClient.Observer {
    private Ui ui;
    private AgentClient client;
    private JSONObject state;
    private String gameKey;
    private LinearLayout list;
    private JSONArray worlds;
    private boolean busy;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ui = new Ui(this, Palette.of(this));
        Screens.applyWindow(this, ui.palette);
        setContentView(buildLayout());
        client = new AgentClient(this, this);
    }

    @Override
    protected void onStart() {
        super.onStart();
        client.connect();
        refresh();
    }

    @Override
    protected void onStop() {
        client.disconnect();
        super.onStop();
    }

    @Override
    public void onState(JSONObject next) {
        state = next;
        // 游戏开始或结束会改变"正在使用"和存档大小
        JSONObject game = next.optJSONObject("game");
        String key = game != null ? game.optString("phase") + "|" + game.optString("session") : "";
        if (gameKey != null && !key.equals(gameKey)) {
            refresh();
        }
        gameKey = key;
    }

    @Override
    public void onUnavailable(String message) {
        showMessage(message);
    }

    private View buildLayout() {
        Palette p = ui.palette;
        LinearLayout root = ui.column();
        root.setBackgroundColor(p.background);
        LinearLayout bar = ui.row();
        bar.setPadding(ui.dp(4), ui.dp(8), ui.dp(16), ui.dp(4));
        bar.addView(ui.iconButton(R.drawable.ic_arrow_left, "返回", v -> finish()));
        bar.addView(ui.text("存档", 22, p.text, true), ui.start(Ui.weight(), 4));
        bar.addView(ui.button("新建存档", Ui.ButtonStyle.FILLED, v -> create()));
        root.addView(bar, Ui.fill());

        ScrollView scroll = new ScrollView(this);
        list = ui.column();
        list.setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(24));
        list.setClipToPadding(false);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        showMessage("正在读取存档…");
        return root;
    }

    private void showMessage(String text) {
        list.removeAllViews();
        list.addView(ui.body(text), ui.top(Ui.fill(), 16));
    }

    private void refresh() {
        client.call(service -> service.world("world.list", "{}"), result -> {
            if (isDestroyed()) {
                return;
            }
            if (!result.optBoolean("ok")) {
                JSONObject error = result.optJSONObject("error");
                showMessage(error != null ? error.optString("message") : "读取存档失败");
                return;
            }
            worlds = Worlds.list(result);
            render();
        });
    }

    private void render() {
        if (worlds == null) {
            return;
        }
        list.removeAllViews();
        List<JSONObject> sorted = new ArrayList<>();
        for (int index = 0; index < worlds.length(); index++) {
            JSONObject world = worlds.optJSONObject(index);
            if (world != null) {
                sorted.add(world);
            }
        }
        // 最近玩过的在前；刚新建、还没进入过的排在最前面
        sorted.sort((a, b) -> Long.compare(order(b), order(a)));
        for (JSONObject world : sorted) {
            list.addView(card(world), ui.top(Ui.fill(), 12));
        }
    }

    private static long order(JSONObject world) {
        if (world.optBoolean("configured") && !world.optBoolean("created")) {
            return Long.MAX_VALUE;
        }
        return world.optLong("last_played");
    }

    private View card(JSONObject world) {
        Palette p = ui.palette;
        String id = world.optString("id");
        String name = world.optString("name", id);
        boolean created = world.optBoolean("created");
        LinearLayout card = ui.card();

        LinearLayout head = ui.row();
        head.addView(Ui.singleLine(ui.text(name, 18, p.text, true)), Ui.weight());
        if (world.optBoolean("in_use")) {
            head.addView(ui.pill("正在使用", p.successContainer, p.success), ui.start(Ui.wrap(), 8));
        } else if (!created) {
            head.addView(ui.pill("还没进入过", p.surfaceHigh, p.textSecondary), ui.start(Ui.wrap(), 8));
        }
        card.addView(head);

        if (world.optBoolean("configured") || !created) {
            card.addView(ui.caption(Worlds.nameOf(Worlds.TYPES, Worlds.TYPE_NAMES, world.optString("type"))
                    + " · " + Worlds.nameOf(Worlds.MODES, Worlds.MODE_NAMES, world.optString("game_mode"))
                    + " · " + Worlds.nameOf(Worlds.DIFFICULTIES, Worlds.DIFFICULTY_NAMES, world.optString("difficulty"))), ui.top(Ui.fill(), 8));
            String seed = world.optString("seed");
            TextView seedView = ui.caption("种子 " + seed + " · 点按复制");
            seedView.setPadding(0, ui.dp(6), 0, ui.dp(6));
            seedView.setOnClickListener(v -> copySeed(seed));
            card.addView(seedView, Ui.fill());
        } else {
            // 不是用 NetherLink 建的存档：配置里没有它，类型和种子无从得知
            card.addView(ui.caption("没有 NetherLink 设置，进入时保持原样"), ui.top(Ui.fill(), 8));
        }
        StringBuilder detail = new StringBuilder("ID ").append(id);
        if (created) {
            detail.append(" · ").append(Formatter.formatShortFileSize(this, world.optLong("size_bytes")));
        }
        if (world.optLong("last_played") > 0) {
            detail.append(" · ").append(Format.ago(world.optLong("last_played"))).append("玩过");
        }
        int packs = length(world, "behavior_packs") + length(world, "resource_packs");
        if (packs > 0) {
            detail.append(" · ").append(packs).append(" 个 Mod 包");
        }
        TextView detailView = ui.caption(detail);
        detailView.setTextColor(p.textTertiary);
        card.addView(detailView, ui.top(Ui.fill(), 2));

        LinearLayout actions = ui.row();
        TextView delete = ui.button("删除", Ui.ButtonStyle.TEXT, v -> confirmDelete(id, name));
        delete.setTextColor(p.danger);
        TextView settings = ui.button("设置", Ui.ButtonStyle.TEXT, v -> startActivity(new Intent(this, WorldEditActivity.class)
                .putExtra(WorldEditActivity.EXTRA_WORLD, world.toString())));
        TextView enter = ui.button("进入", Ui.ButtonStyle.FILLED, v -> enter(id, name));
        ui.setEnabled(delete, !busy);
        ui.setEnabled(settings, !busy);
        ui.setEnabled(enter, !busy);
        actions.addView(delete);
        actions.addView(settings);
        actions.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1f));
        actions.addView(enter);
        card.addView(actions, ui.top(Ui.fill(), 12));
        return card;
    }

    private static int length(JSONObject world, String key) {
        JSONArray array = world.optJSONArray(key);
        return array != null ? array.length() : 0;
    }

    private void setBusy(boolean value) {
        busy = value;
        if (!isDestroyed()) {
            render();
        }
    }

    private void create() {
        ArrayList<String> ids = new ArrayList<>();
        for (int index = 0; worlds != null && index < worlds.length(); index++) {
            JSONObject world = worlds.optJSONObject(index);
            if (world != null) {
                ids.add(world.optString("id"));
            }
        }
        startActivity(new Intent(this, WorldEditActivity.class).putStringArrayListExtra(WorldEditActivity.EXTRA_IDS, ids));
    }

    private void enter(String id, String name) {
        Worlds.enter(this, client, state, id, name, () -> setBusy(true), started -> setBusy(false));
    }

    private void confirmDelete(String id, String name) {
        new AlertDialog.Builder(this)
                .setTitle("删除“" + name + "”？")
                .setMessage("存档里的建筑、物品和进度都会永久删除，不能恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (dialog, which) -> {
                    setBusy(true);
                    client.call(service -> service.world("world.remove", Worlds.object("id", id).toString()), result -> {
                        setBusy(false);
                        if (!result.optBoolean("ok")) {
                            Worlds.showError(this, "没能删除存档", result, null);
                        }
                        refresh();
                    });
                })
                .show();
    }

    private void copySeed(String seed) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("seed", seed));
            Toast.makeText(this, "已复制种子", Toast.LENGTH_SHORT).show();
        }
    }
}
