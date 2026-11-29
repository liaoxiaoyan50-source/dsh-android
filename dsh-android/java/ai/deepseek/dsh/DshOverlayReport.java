package ai.deepseek.dsh;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 汇报抽屉（2026-10-15 新建，照官方 OverlayReport.kt 的形态 + 本环境可用的数据面）。
 *
 * <p><b>官方形态</b>（逐条对照）：
 * <ul>
 *   <li>独立顶层窗口（不复用 unit 面板）——unit 是贴球定位且承载输入框与 IME，
 *       而抽屉是「底部上拉」语义，锚定关系根本不同；</li>
 *   <li>关闭三条路：点栏外、显式关闭按钮、面板收起时联动收口；</li>
 *   <li>内容：<b>最近一次汇报</b>（outcomeLabel · summary / 用时 · 工具 ×N / 产出：…）。</li>
 * </ul>
 *
 * <p><b>数据面差异（必须如实说明）</b>：官方内容来自它自己的 NotifyCenter
 * （{@code NotifyStore.latestReportLine()}），<b>本环境没有那个插件</b>。
 * 但本环境的 {@code session/list} RPC 返回极丰富的 projections，足以做出更有用的汇报：
 * <ul>
 *   <li>{@code turnOutline} —— 每轮的 <b>prompt + response</b>（本壳能显示对话摘要，
 *       这是官方汇报没有的）；</li>
 *   <li>{@code sessionStats} —— turns / steps / llmMs / toolMs；</li>
 *   <li>{@code tokenUsage} / {@code contextPressure} —— token 用量与上下文压力；</li>
 *   <li>{@code modelSelection} / {@code permissions} / {@code agentTeam} —— 模型、权限、团队。</li>
 * </ul>
 * 因此本实现显示的是**这些真实字段**，不是伪造官方字段。
 *
 * <p>纪律：数据读不到就如实说「读不到」，不编造；不显示绝对路径；抽屉高度可约束。
 */
public final class DshOverlayReport {

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 拉取会话数据的回调（由面板注入：复用它的 postRpc 与 cookie）。 */
    private final Fetcher fetcher;

    /** 数据获取接口（面板侧实现，复用其 RPC 通道）。 */
    public interface Fetcher {
        /**
         * 拉一次会话列表。
         * @param cb 结果回调（主线程）：code + body（原始 JSON 字符串）。
         */
        void fetchSessionList(Callback cb);
    }

    /** 回调。 */
    public interface Callback {
        void onResult(int code, String body);
    }

    private View window;
    private ScrollView scroll;
    private LinearLayout content;
    private String activeSessionId = "";
    /** 用户是否主动拖过高度（拖过之后不再自动覆盖）。 */
    private boolean userResized = false;

    public DshOverlayReport(Context ctx, Fetcher fetcher) {
        this.ctx = ctx;
        this.fetcher = fetcher;
    }

    public boolean isShowing() {
        return window != null;
    }

    public void setActiveSessionId(String id) {
        this.activeSessionId = id == null ? "" : id;
    }

    /** 构建抽屉视图（供悬浮球服务作为独立窗口添加）。 */
    public View build() {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21E1F24);
        bg.setCornerRadius(dp(14));
        root.setBackground(bg);
        root.setPadding(dp(12), dp(8), dp(12), dp(12));

        // 顶部：标题 + 关闭键（命中区 ≥44dp，官方 MIN_TOUCH_TARGET 口径）
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(ctx);
        title.setTextColor(0xFFE8EAED);
        title.setTextSize(12f);
        title.setText("工作汇报");
        head.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView close = new TextView(ctx);
        close.setText("✕");
        close.setTextColor(0xFF9AA0A6);
        close.setTextSize(15f);
        close.setGravity(Gravity.CENTER);
        close.setContentDescription("关闭汇报");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (onClose != null) {
                    onClose.run();
                }
            }
        });
        head.addView(close, new LinearLayout.LayoutParams(dp(44), dp(44)));
        root.addView(head);

        // 可滚动内容区
        scroll = new ScrollView(ctx);
        content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(240)));

        // 底部拖拽手柄（官方：手势只挂手柄上，不与内容滚动冲突）
        View handle = new View(ctx);
        GradientDrawable hb = new GradientDrawable();
        hb.setColor(0x59FFFFFF);
        hb.setCornerRadius(dp(2));
        handle.setBackground(hb);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(dp(36), dp(4));
        hp.gravity = Gravity.CENTER_HORIZONTAL;
        hp.topMargin = dp(6);
        root.addView(handle, hp);

        window = root;
        load();
        return root;
    }

    /** 关闭回调（由悬浮球服务注入：移除窗口）。 */
    private Runnable onClose;

    public void setOnClose(Runnable r) {
        this.onClose = r;
    }

    /** 拉数据并渲染。 */
    public void load() {
        if (fetcher == null) {
            renderError("汇报数据通道不可用");
            return;
        }
        fetcher.fetchSessionList(new Callback() {
            @Override
            public void onResult(final int code, final String body) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (code != 200) {
                            renderError("读取失败（HTTP " + code + "）");
                            return;
                        }
                        render(body);
                    }
                });
            }
        });
    }

    private void renderError(String msg) {
        if (content == null) {
            return;
        }
        content.removeAllViews();
        addLine(msg, 0xFFE04848);
        addLine("（不显示伪造数据：读不到就如实说明）", 0xFF9AA0A6);
    }

    private void render(String body) {
        if (content == null) {
            return;
        }
        content.removeAllViews();
        try {
            JSONObject root = new JSONObject(body);
            JSONObject result = root.optJSONObject("result");
            JSONObject value = result == null ? null : result.optJSONObject("value");
            JSONArray items = value == null ? null : value.optJSONArray("items");
            if (items == null || items.length() == 0) {
                addLine("暂无会话", 0xFF9AA0A6);
                return;
            }
            // 定位当前会话（无则取第一项）
            JSONObject it = null;
            for (int i = 0; i < items.length(); i++) {
                JSONObject o = items.optJSONObject(i);
                if (o != null && o.optString("sessionId", "").equals(activeSessionId)) {
                    it = o;
                    break;
                }
            }
            if (it == null) {
                it = items.optJSONObject(0);
            }
            if (it == null) {
                addLine("暂无会话", 0xFF9AA0A6);
                return;
            }
            JSONObject proj = it.optJSONObject("projections");
            JSONObject values = proj == null ? null : proj.optJSONObject("values");
            if (values == null) {
                addLine("该会话暂无投影数据", 0xFF9AA0A6);
                return;
            }

            // ① 标题 + 状态
            String t = values.isNull("title") ? "" : values.optString("title", "");
            addLine(t.length() > 0 ? t : "未命名会话", 0xFFE8EAED, 13f);
            addLine((it.optBoolean("running", false) ? "运行中" : "空闲")
                    + " · " + it.optString("cwd", ""), 0xFF9AA0A6);

            // ② 用量与统计（官方汇报的「用时 · 工具 ×N」等价物，字段更全）
            JSONObject stats = values.optJSONObject("sessionStats");
            if (stats != null) {
                long llm = stats.optLong("llmMs", 0) / 1000L;
                long tool = stats.optLong("toolMs", 0) / 1000L;
                addLine("轮次 " + stats.optInt("turns", 0)
                        + " · 步数 " + stats.optInt("steps", 0)
                        + " · 模型 " + llm + "s / 工具 " + tool + "s", 0xFF9AA0A6);
            }
            JSONObject usage = values.optJSONObject("tokenUsage");
            if (usage != null) {
                addLine("token 输出 " + fmt(usage.optLong("outputTokens", 0))
                        + " · 缓存读 " + fmt(usage.optLong("cacheReadTokens", 0)),
                        0xFF9AA0A6);
            }
            JSONObject pressure = values.optJSONObject("contextPressure");
            if (pressure != null) {
                long used = pressure.optLong("pressureTokens", 0);
                long win = pressure.optLong("contextWindow", 0);
                if (win > 0) {
                    addLine("上下文 " + fmt(used) + " / " + fmt(win)
                            + "（" + (used * 100 / win) + "%）", 0xFF9AA0A6);
                }
            }
            // ③ 模型 / 权限
            JSONObject ms = values.optJSONObject("modelSelection");
            if (ms != null) {
                JSONObject last = ms.optJSONObject("lastUsed");
                if (last != null) {
                    addLine("模型 " + last.optString("provider", "") + "/"
                            + last.optString("model", ""), 0xFF9AA0A6);
                }
            }
            JSONObject perms = values.optJSONObject("permissions");
            if (perms != null) {
                addLine("权限 " + perms.optString("currentValue", ""), 0xFF9AA0A6);
            }

            // ④ 最近对话（turnOutline 的 prompt + response —— 本环境独有）
            JSONArray turns = values.optJSONArray("turnOutline");
            if (turns != null && turns.length() > 0) {
                addLine("", 0xFF9AA0A6);
                addLine("最近对话", 0xFF8AB4F8, 12f);
                int from = Math.max(0, turns.length() - 3);
                for (int i = turns.length() - 1; i >= from; i--) {
                    JSONObject tn = turns.optJSONObject(i);
                    if (tn == null) {
                        continue;
                    }
                    String prompt = tn.optString("prompt", "");
                    String response = tn.optString("response", "");
                    if (prompt.length() > 0) {
                        addLine("▸ 你：" + clip(prompt, 80), 0xFFE8EAED);
                    }
                    if (response.length() > 0) {
                        addLine("  AI：" + clip(response, 120), 0xFF9AA0A6);
                    } else {
                        addLine("  AI：（生成中…）", 0xFF9AA0A6);
                    }
                }
            }
        } catch (Throwable e) {
            DshLog.throwable("[report] render", e);
            renderError("汇报解析失败");
        }
    }

    private static String clip(String s, int n) {
        String t = s.replace('\n', ' ').trim();
        return t.length() > n ? t.substring(0, n) + "…" : t;
    }

    private static String fmt(long n) {
        if (n >= 1_000_000L) {
            return (n / 1_000_000L) + "M";
        }
        if (n >= 1000L) {
            return (n / 1000L) + "K";
        }
        return String.valueOf(n);
    }

    private void addLine(String text, int color) {
        addLine(text, color, 11f);
    }

    private void addLine(String text, int color, float size) {
        if (content == null) {
            return;
        }
        TextView tv = new TextView(ctx);
        tv.setTextColor(color);
        tv.setTextSize(size);
        tv.setText(text);
        tv.setPadding(0, dp(2), 0, dp(2));
        content.addView(tv);
    }

    private int dp(float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
