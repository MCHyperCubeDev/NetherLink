package dev.netherlink.app;

import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import dev.netherlink.R;
import dev.netherlink.app.ui.Palette;
import dev.netherlink.app.ui.Ui;

/** 新建存档，或修改已有存档的设置。种子和世界类型只在第一次进入、生成存档时生效，之后不能再改。 */
public final class WorldEditActivity extends NlActivity implements AgentClient.Observer {
    /** 要修改的存档（world.list 里的一项）；没有时是新建。 */
    static final String EXTRA_WORLD = "world";
    /** 新建时：已有的存档 ID。 */
    static final String EXTRA_IDS = "ids";

    private static final String STATE_DRAFT = "draft";
    private static final int MAX_NAME_LENGTH = 40;

    private Ui ui;
    private AgentClient client;
    private JSONObject state;
    private JSONObject original;
    /** 表单当前的值，键与 world.create / world.configure 的参数相同。 */
    private JSONObject draft;
    private TextView saveButton;
    private TextView enterButton;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        original = parse(getIntent().getStringExtra(EXTRA_WORLD));
        draft = parse(saved != null ? saved.getString(STATE_DRAFT) : null);
        if (draft == null) {
            draft = initialDraft();
        }
        ui = new Ui(this, Palette.of(this));
        Screens.applyWindow(this, ui.palette);
        setContentView(buildLayout());
        client = new AgentClient(this, this);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(STATE_DRAFT, draft.toString());
    }

    @Override
    protected void onStart() {
        super.onStart();
        client.connect();
    }

    @Override
    protected void onStop() {
        client.disconnect();
        super.onStop();
    }

    @Override
    public void onState(JSONObject next) {
        state = next;
    }

    private static JSONObject parse(String text) {
        try {
            return text == null ? null : new JSONObject(text);
        } catch (JSONException e) {
            return null;
        }
    }

    private JSONObject initialDraft() {
        JSONObject from = original != null ? original : new JSONObject();
        JSONObject value = Worlds.object("name", from.optString("name"), "seed", from.optString("seed"),
                "type", from.optString("type", "flat"), "game_mode", from.optString("game_mode", "creative"),
                "difficulty", from.optString("difficulty", "peaceful"));
        for (String[] rule : Worlds.RULES) {
            put(value, rule[0], from.optBoolean(rule[0], true));
        }
        return value;
    }

    private static void put(JSONObject target, String key, Object value) {
        try {
            target.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- 布局 ----------------------------------------------------------------

    private View buildLayout() {
        Palette p = ui.palette;
        boolean editing = original != null;
        boolean generated = editing && original.optBoolean("created");
        LinearLayout root = ui.column();
        root.setBackgroundColor(p.background);
        LinearLayout bar = ui.row();
        bar.setPadding(ui.dp(4), ui.dp(8), ui.dp(8), ui.dp(4));
        bar.addView(ui.iconButton(R.drawable.ic_arrow_left, "返回", v -> finish()));
        bar.addView(ui.text(editing ? "存档设置" : "新建存档", 22, p.text, true), ui.start(Ui.weight(), 4));
        root.addView(bar, Ui.fill());

        ScrollView scroll = new ScrollView(this);
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(24));
        body.setClipToPadding(false);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout basic = ui.card();
        if (generated && !original.optBoolean("configured")) {
            basic.addView(ui.body("这个存档还没有 NetherLink 设置。下面是默认值，不是它现在的设置；保存后，每次进入都会按这里的设置写入。"));
            basic.addView(ui.space(16));
        }
        basic.addView(label("名称"));
        basic.addView(textField("name", "给存档起个名字", MAX_NAME_LENGTH), ui.top(Ui.fill(), 10));
        if (!generated) {
            basic.addView(label("种子"), ui.top(Ui.fill(), 20));
            basic.addView(textField("seed", "留空则随机", Worlds.MAX_SEED_BYTES), ui.top(Ui.fill(), 10));
            basic.addView(label("世界类型"), ui.top(Ui.fill(), 20));
            basic.addView(choice("type", Worlds.TYPES, Worlds.TYPE_NAMES), ui.top(Ui.fill(), 10));
            basic.addView(ui.caption("种子和世界类型在第一次进入后就不能再改"), ui.top(Ui.fill(), 10));
        } else if (original.optBoolean("configured")) {
            basic.addView(ui.caption("种子 " + original.optString("seed") + " · "
                    + Worlds.nameOf(Worlds.TYPES, Worlds.TYPE_NAMES, original.optString("type"))
                    + "。地形已经生成，这两项不能再改。"), ui.top(Ui.fill(), 12));
        }
        body.addView(basic);

        LinearLayout play = ui.card();
        play.addView(label("游戏模式"));
        play.addView(choice("game_mode", Worlds.MODES, Worlds.MODE_NAMES), ui.top(Ui.fill(), 10));
        play.addView(label("难度"), ui.top(Ui.fill(), 20));
        play.addView(choice("difficulty", Worlds.DIFFICULTIES, Worlds.DIFFICULTY_NAMES), ui.top(Ui.fill(), 10));
        body.addView(play, ui.top(Ui.fill(), 12));

        LinearLayout rules = ui.card();
        rules.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(8));
        for (String[] rule : Worlds.RULES) {
            rules.addView(toggle(rule[0], rule[1], rule[2]), Ui.fill());
        }
        body.addView(rules, ui.top(Ui.fill(), 12));
        if (editing) {
            body.addView(ui.caption("修改在下次进入这个存档时生效。"), ui.top(Ui.fill(), 12));
        }

        LinearLayout actions = ui.row();
        actions.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12));
        saveButton = ui.button(editing ? "保存" : "只新建", Ui.ButtonStyle.OUTLINED, v -> save(false));
        enterButton = ui.button(editing ? "保存并进入" : "新建并进入", Ui.ButtonStyle.FILLED, v -> save(true));
        actions.addView(saveButton, Ui.weight());
        actions.addView(enterButton, ui.start(Ui.weight(), 12));
        root.addView(actions, Ui.fill());
        return root;
    }

    private TextView label(String text) {
        return ui.text(text, 16, ui.palette.text, true);
    }

    private EditText textField(String key, String hint, int maxLength) {
        EditText edit = ui.input(hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(maxLength)});
        edit.setText(draft.optString(key));
        edit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable text) {
                put(draft, key, text.toString().trim());
            }
        });
        return edit;
    }

    /** 分段选择：选中项变化时重建自己。 */
    private LinearLayout choice(String key, String[] values, String[] names) {
        LinearLayout holder = ui.column();
        holder.addView(ui.segmented(names, Worlds.indexOf(values, draft.optString(key)), selected -> {
            put(draft, key, values[selected]);
            ViewGroup parent = (ViewGroup) holder.getParent();
            int position = parent.indexOfChild(holder);
            ViewGroup.LayoutParams params = holder.getLayoutParams();
            parent.removeViewAt(position);
            parent.addView(choice(key, values, names), position, params);
        }), Ui.fill());
        return holder;
    }

    private LinearLayout toggle(String key, String title, String subtitle) {
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(12), 0, ui.dp(12));
        LinearLayout texts = ui.column();
        texts.addView(ui.text(title, 16, ui.palette.text, false));
        texts.addView(ui.caption(subtitle), ui.top(Ui.fill(), 4));
        row.addView(texts, Ui.weight());
        Switch control = new Switch(this);
        control.setContentDescription(title);
        control.setChecked(draft.optBoolean(key));
        control.setOnCheckedChangeListener((button, checked) -> put(draft, key, checked));
        row.addView(control, ui.start(Ui.wrap(), 12));
        row.setOnClickListener(v -> control.performClick());
        return row;
    }

    // ---- 操作 ----------------------------------------------------------------

    private void setBusy(boolean busy) {
        ui.setEnabled(saveButton, !busy);
        ui.setEnabled(enterButton, !busy);
    }

    private void save(boolean enter) {
        String name = draft.optString("name");
        String seed = draft.optString("seed");
        boolean generated = original != null && original.optBoolean("created");
        if (name.isEmpty()) {
            Toast.makeText(this, "请先填写名称", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!generated && seed.getBytes(StandardCharsets.UTF_8).length > Worlds.MAX_SEED_BYTES) {
            Toast.makeText(this, "种子太长了", Toast.LENGTH_SHORT).show();
            return;
        }
        JSONObject params = parse(draft.toString());
        String id;
        if (original != null) {
            id = original.optString("id");
        } else {
            List<String> ids = getIntent().getStringArrayListExtra(EXTRA_IDS);
            Set<String> taken = new HashSet<>();
            if (ids != null) {
                taken.addAll(ids);
            }
            id = Worlds.newId(name, taken);
        }
        put(params, "id", id);
        if (seed.isEmpty() || generated) {
            params.remove("seed"); // 新建时不给种子，由 agent 随机生成
        }
        if (generated) {
            params.remove("type");
        }
        String method = original != null ? "world.configure" : "world.create";
        setBusy(true);
        client.call(service -> service.world(method, params.toString()), result -> {
            if (isDestroyed()) {
                return;
            }
            if (!result.optBoolean("ok")) {
                setBusy(false);
                Worlds.showError(this, original != null ? "没能保存设置" : "没能新建存档", result, null);
                return;
            }
            if (!enter) {
                finish();
                return;
            }
            // 存档已经建好：无论进没进去都回到列表，避免再点一次重复新建
            Worlds.enter(this, client, state, id, name, () -> {}, started -> finish());
        });
    }
}
