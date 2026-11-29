package ai.deepseek.dsh;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 悬浮球任务面板（2026-10-15 新建，照官方 OverlayPanel.kt 的功能面实现）。
 *
 * <p><b>功能</b>（官方 1499 行源码的功能清单，逐项对齐）：
 * <ul>
 *   <li><b>实时工具调用</b>：订阅 {@code api-session/status} 事件，显示忙闲与最近事件；</li>
 *   <li><b>待处理提问</b>：{@code waterfall user-questions/request} → 渲染选项/输入框 → 作答；</li>
 *   <li><b>待处理审批</b>：{@code waterfall approval/request} → 批准/拒绝；</li>
 *   <li><b>一键停止</b>：引擎忙时可用；</li>
 *   <li><b>输入回复</b>：把消息送进当前会话。</li>
 * </ul>
 *
 * <p><b>协议</b>（与官方 MuxClient/OverlayPanel 一致，字段逐个核对）：
 * <pre>
 * 下行帧：{"type":"item","streamId":…,"value":{…}}
 *   value.type = "ready"                          → 记 clientId
 *   value.type = "waterfall", event, eventId, request
 *   value.type = "emit", event, args
 * 应答：POST /api/$events/result
 *   {"type":"client-request","rpcId":…,"method":"$events/result",
 *    "payload":{"args":{"clientId":…,"eventId":…,"outcome":{…}}}}
 *   审批 outcome = {"kind":"result","value":"allowed-once"|"rejected"}
 *   提问 outcome = {"kind":"result","value":{"answers":[{"id","selected":[…],"custom"?}]}}
 * </pre>
 *
 * <p><b>数据纪律</b>（照官方）：
 * <ul>
 *   <li>受理 ≠ 移除：HTTP 200 只代表已提交，卡片保留并起 15s 兜底计时；</li>
 *   <li>事件只在回调线程收，UI 一律 post 主线程；</li>
 *   <li>读不到就如实显示"不可读"，不伪造数据。</li>
 * </ul>
 */
public final class DshOverlayPanel {

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());

    public DshOverlayPanel(Context ctx) {
        this.ctx = ctx;
    }

    // ── 状态 ──────────────────────────────────────────────────────────
    private OverlayMux mux;
    private String clientId = "";
    /** 会话 id → 是否运行中。 */
    private final Map<String, Boolean> sessionBusy = new LinkedHashMap<>();
    /** 最近事件行（工具调用/状态），最多保留 N 条。 */
    private final List<String> feed = new ArrayList<>();
    /** 待处理：审批 eventId → request。 */
    private final Map<String, JSONObject> pendingApprovals = new LinkedHashMap<>();
    /** 待处理：提问 eventId → request。 */
    private final Map<String, JSONObject> pendingQuestions = new LinkedHashMap<>();

    private View root;
    private TextView statusText;
    private TextView pickerRow;      // 会话选择行（照官方：一行式目标显示）
    private TextView feedText;
    private LinearLayout pendingBox;
    private EditText inputBox;

    /** 会话列表项（照官方 PickerSession）。 */
    private static final class PickerSession {
        final String id;
        final String label;
        final boolean running;
        final String time;
        PickerSession(String id, String label, boolean running, String time) {
            this.id = id;
            this.label = label;
            this.running = running;
            this.time = time;
        }
    }

    // ── 待处理卡的作答暂存（照官方 OverlayPanel 的字段与语义）──
    /** 多选暂存：questionId → 已选 label 列表。 */
    private final Map<String, List<String>> multiSel = new LinkedHashMap<>();
    /** 单选暂存：questionId → label。 */
    private final Map<String, String> qSingle = new LinkedHashMap<>();
    /** 自定义答案：questionId → text。 */
    private final Map<String, String> qCustom = new LinkedHashMap<>();
    /** 多问分页（官方「问题 1/N」风格）。 */
    private int qPage = 0;
    /** 已展开全部选项的 questionId 集合（官方 qOptsExpanded）。 */
    private final List<String> qOptsExpanded = new ArrayList<>();
    /** 审批「批准一次」的二次确认态（官方 P0-9）：首次点击只待确认，窗口内二次点击才放行。 */
    private String approvalArmedId = null;
    private long approvalArmedAtMs = 0L;
    /** 当前卡指纹（kind:eventId），变化即清作答态（官方 pendingKey）。 */
    private String pendingKey = "";
    /** 已渲染卡指纹，防 live 流重绘打断输入（官方 renderedCardKey）。 */
    private String renderedCardKey = "";
    /** 运行时钟锚点（官方 turnStartedAt：忙态置位时刻）。 */
    private volatile long turnStartedAt = 0L;
    /** 时钟视图（官方 clockText：仅忙态且超过 15s 才显示）。 */
    private TextView clockText;
    /** 完成提醒文案（官方 templateCompletion：「已完成，可查看汇报」）。 */
    private volatile String completionLabel = "";
    /** 状态行容器（换肤需要改背景/描边）。 */
    private LinearLayout panelBox;
    /** 会话选择器弹窗（官方 pickerWindow：独立顶层窗口）。 */
    private View pickerWindow;
    /** 审批确认窗口（官方 APPROVAL_ARM_MS）。 */
    private static final long APPROVAL_ARM_MS = 10_000L;
    /** 选项默认展示上限（官方：超过 6 项时给「还有 N 项」入口，不静默丢弃）。 */
    private static final int MAX_VISIBLE_OPTIONS = 6;

    private final List<PickerSession> pickerSessions = new ArrayList<>();
    private String pickerLoadError = "";
    /** 目标会话（官方 activeSessionId；空 = 未定）。 */
    private volatile String activeSessionId = "";
    /** 当前轮次的工具调用计数（官方 toolChip 的「工具 ×N」）。 */
    private volatile int toolCount = 0;

    /** 收起面板的回调（由悬浮球服务注入）。 */
    private Runnable onCollapse;

    /** 设置收起回调。 */
    public void setOnCollapse(Runnable r) {
        this.onCollapse = r;
    }

    /** 「查看汇报」回调（由悬浮球服务打开抽屉窗口）。 */
    private Runnable onShowReport;

    public void setOnShowReport(Runnable r) {
        this.onShowReport = r;
    }

    private static final int MAX_FEED = 40;

    /** 面板根视图（展开时显示）。 */
    public View view() {
        if (root != null) {
            return root;
        }
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21E1F24);
        bg.setCornerRadius(dp(12));
        box.setBackground(bg);
        box.setPadding(dp(10), dp(8), dp(10), dp(8));

        // ── 会话选择行（照官方：一行式目标显示 + 点击切换）──
        LinearLayout pickerLine = new LinearLayout(ctx);
        pickerLine.setOrientation(LinearLayout.HORIZONTAL);
        pickerLine.setGravity(Gravity.CENTER_VERTICAL);

        pickerRow = new TextView(ctx);
        pickerRow.setTextColor(0xFF8AB4F8);       // 官方 chevron 色系
        pickerRow.setTextSize(11f);
        pickerRow.setText("正在读取会话…");
        pickerRow.setPadding(0, dp(2), 0, dp(2));
        pickerRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cycleSession();
            }
        });
        pickerLine.addView(pickerRow, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 收起按钮 ✕（官方 S2-18：命中区 ≥44dp）
        TextView close = new TextView(ctx);
        close.setText("✕");
        close.setTextColor(0xFF9AA0A6);
        close.setTextSize(14f);
        close.setGravity(Gravity.CENTER);
        close.setContentDescription("收起面板");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (onCollapse != null) {
                    onCollapse.run();
                }
            }
        });
        pickerLine.addView(close, new LinearLayout.LayoutParams(dp(44), dp(44)));
        box.addView(pickerLine);

        // 状态行（含工具计数）+ 右侧「查看汇报」入口（官方 P5-1：可见入口，不靠隐藏长按）
        LinearLayout statusLine = new LinearLayout(ctx);
        statusLine.setOrientation(LinearLayout.HORIZONTAL);
        statusLine.setGravity(Gravity.CENTER_VERTICAL);

        statusText = new TextView(ctx);
        statusText.setTextColor(0xFFE8EAED);
        statusText.setTextSize(12f);
        statusText.setText("DSH 手机控制");
        statusLine.addView(statusText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView reportEntry = new TextView(ctx);
        reportEntry.setText("查看汇报");
        reportEntry.setTextColor(0xFF8AB4F8);
        reportEntry.setTextSize(11f);
        reportEntry.setPadding(dp(6), dp(2), dp(6), dp(2));
        reportEntry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (onShowReport != null) {
                    onShowReport.run();
                }
            }
        });
        statusLine.addView(reportEntry);

        // 时钟（官方 clockText：仅忙态且 >15s 才显示）
        clockText = new TextView(ctx);
        clockText.setTextColor(0xFF81858C);
        clockText.setTextSize(11f);
        clockText.setVisibility(View.GONE);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(6);
        statusLine.addView(clockText, clp);
        box.addView(statusLine);

        // 事件流（可滚动）
        ScrollView sc = new ScrollView(ctx);
        feedText = new TextView(ctx);
        feedText.setTextColor(0xFF9AA0A6);
        feedText.setTextSize(11f);
        feedText.setText("正在连接引擎事件流…");
        sc.addView(feedText);
        LinearLayout.LayoutParams scp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(120));
        scp.topMargin = dp(6);
        box.addView(sc, scp);

        // 待处理卡片容器
        pendingBox = new LinearLayout(ctx);
        pendingBox.setOrientation(LinearLayout.VERTICAL);
        pendingBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbp.topMargin = dp(6);
        box.addView(pendingBox, pbp);

        // 输入行
        LinearLayout inputRow = new LinearLayout(ctx);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams irp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        irp.topMargin = dp(6);
        box.addView(inputRow, irp);

        inputBox = new EditText(ctx);
        inputBox.setHint("发消息开新一轮…");
        inputBox.setTextColor(0xFFE8EAED);
        inputBox.setHintTextColor(0xFF9AA0A6);
        inputBox.setTextSize(12f);
        inputBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        GradientDrawable ibg = new GradientDrawable();
        ibg.setColor(0xFF2A2D33);
        ibg.setCornerRadius(dp(6));
        inputBox.setBackground(ibg);
        inputBox.setPadding(dp(8), dp(6), dp(8), dp(6));
        inputRow.addView(inputBox, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button send = new Button(ctx);
        send.setText("发送");
        send.setTextSize(11f);
        send.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestSend();
            }
        });
        // ⚠️ 每个 addView 必须用**独立的** LayoutParams 实例（2026-10-15 修）：
        // 同一个实例 addView 两次时，第二次会把它从第一个视图上摘下来，
        // 导致 send 按钮丢失布局参数、尺寸异常——用户看到的正是面板里那个错位白块。
        LinearLayout.LayoutParams sp1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp1.leftMargin = dp(4);
        inputRow.addView(send, sp1);

        Button stop = new Button(ctx);
        stop.setText("停止");
        stop.setTextSize(11f);
        stop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestStop();
            }
        });
        LinearLayout.LayoutParams sp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp2.leftMargin = dp(4);
        inputRow.addView(stop, sp2);

        panelBox = box;
        applyThemeColors();
        root = box;
        return root;
    }

    // ── 事件流生命周期 ────────────────────────────────────────────────

    /** 打开事件流（幂等）。 */
    public void start() {
        if (mux != null) {
            return;
        }
        mux = new OverlayMux(new OverlayMux.FrameSink() {
            @Override
            public void onFrame(String text) {
                handleFrame(text);
            }
        });
        // 时钟轮询（官方 updateClock 由定时器驱动；这里 1 秒一次）
        main.post(new Runnable() {
            @Override
            public void run() {
                updateClock();
                main.postDelayed(this, 1000);
            }
        });
        // 拉一次会话列表（官方 refreshSessionPicker 的时机：面板就绪时）
        refreshSessionList();
        // 2026-10-15 修：启动竞态——面板构造早于引擎监听 3080，首次 session/list
        // 常见 http=-1（连接被拒），选择器显示「读取失败」直到用户手动点重试。
        // 官方 refreshSessionPicker 同样有「失败要如实」的口径，但它的重读时机在
        // 展开面板时（每次 showPanel 都会重拉）；本壳的面板常驻，因此补一次延迟重试。
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (pickerLoadError != null && pickerLoadError.length() > 0
                        && pickerSessions.isEmpty()) {
                    DshLog.line("[panel] session list retry after startup race");
                    refreshSessionList();
                }
            }
        }, 5000);
        DshLog.line("[panel] mux started");
    }

    public void stop() {
        if (mux != null) {
            mux.close();
            mux = null;
        }
    }

    /** 处理一帧（在 mux 线程）。 */
    private void handleFrame(String text) {
        try {
            JSONObject j = new JSONObject(text);
            if ("item".equals(j.optString("type"))) {
                JSONObject value = j.optJSONObject("value");
                if (value != null) {
                    handleEventValue(value);
                }
            } else if ("end".equals(j.optString("type")) || "error".equals(j.optString("type"))) {
                // 流终止：交给重连循环；这里只记一笔
                DshLog.line("[panel] stream " + j.optString("type"));
            }
        } catch (Throwable t) {
            // 非 JSON 帧忽略（协议里不该出现）
        }
    }

    private void handleEventValue(JSONObject value) {
        final String type = value.optString("type");
        if ("ready".equals(type)) {
            clientId = value.optString("clientId", "");
            DshLog.line("[panel] ready clientId=" + (clientId.length() > 8 ? clientId.substring(0, 8) : clientId));
            pushFeed("已连接引擎事件流");
            return;
        }
        if ("waterfall".equals(type)) {
            String event = value.optString("event", "");
            String eventId = value.optString("eventId", "");
            JSONObject request = value.optJSONObject("request");
            if ("user-questions/request".equals(event) && request != null) {
                synchronized (pendingQuestions) {
                    pendingQuestions.put(eventId, request);
                }
                pushFeed("AI 提问待回答");
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        renderPending();
                    }
                });
            } else if ("approval/request".equals(event) && request != null) {
                synchronized (pendingApprovals) {
                    pendingApprovals.put(eventId, request);
                }
                pushFeed("待审批：" + request.optString("toolName", "工具"));
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        renderPending();
                    }
                });
            }
            return;
        }
        if ("emit".equals(type)) {
            String event = value.optString("event", "");
            JSONArray args = value.optJSONArray("args");
            if ("api-session/status".equals(event) && args != null && args.length() >= 2) {
                String agentId = args.optString(0, "");
                boolean running = args.optBoolean(1, false);
                sessionBusy.put(agentId, running);
                pushFeed((running ? "▶ 运行中 " : "■ 空闲 ") + shortId(agentId));
            } else if ("api-session/added".equals(event)) {
                pushFeed("会话：" + describeSession(args));
            }
            return;
        }
    }

    private static String shortId(String id) {
        return id == null ? "" : (id.length() > 8 ? id.substring(0, 8) : id);
    }

    private static String describeSession(JSONArray args) {
        try {
            if (args != null && args.length() > 0) {
                JSONObject o = args.optJSONObject(0);
                if (o != null) {
                    String t = o.optString("title", "");
                    String id = o.optString("id", "");
                    return (t.length() > 0 ? t : shortId(id));
                }
            }
        } catch (Throwable ignored) {
        }
        return "(未知会话)";
    }

    private void pushFeed(final String line) {
        synchronized (feed) {
            feed.add(0, line);
            while (feed.size() > MAX_FEED) {
                feed.remove(feed.size() - 1);
            }
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                if (feedText != null) {
                    StringBuilder sb = new StringBuilder();
                    synchronized (feed) {
                        for (String s : feed) {
                            sb.append(s).append('\n');
                        }
                    }
                    feedText.setText(sb.toString());
                }
                if (statusText != null) {
                    boolean busy = false;
                    synchronized (sessionBusy) {
                        for (Boolean b : sessionBusy.values()) {
                            if (Boolean.TRUE.equals(b)) {
                                busy = true;
                                break;
                            }
                        }
                    }
                    // 输入框 hint 随忙闲切换（官方：插话 vs 开新一轮）
                    if (inputBox != null) {
                        inputBox.setHint(busy ? "发消息可插话…" : "发消息开新一轮…");
                    }
                    // 忙态锚点（官方 turnStartedAt：忙起来那一刻）
                    if (busy && turnStartedAt == 0L) {
                        turnStartedAt = System.currentTimeMillis();
                    } else if (!busy && turnStartedAt != 0L) {
                        // 转为空闲 = 本轮完成 → 置完成提醒（官方 templateCompletion）
                        completionLabel = "已完成，可查看汇报";
                        turnStartedAt = 0L;
                    }
                    String base;
                    if (busy) {
                        base = "DSH · 任务运行中";
                    } else if (completionLabel.length() > 0) {
                        base = completionLabel;   // 官方：「已完成，可查看汇报」
                    } else {
                        base = "DSH · 空闲";
                    }
                    if (toolCount > 0) {
                        base += "   工具 ×" + toolCount;
                    }
                    // 待用户处理态优先（官方 pendingKind 派生口径）
                    boolean hasQ = false;
                    synchronized (pendingQuestions) {
                        hasQ = !pendingQuestions.isEmpty();
                    }
                    boolean hasA = false;
                    synchronized (pendingApprovals) {
                        hasA = !pendingApprovals.isEmpty();
                    }
                    if (hasQ) {
                        base = "等待你的回答…";
                    } else if (hasA) {
                        base = "等待权限审批…";
                    }
                    statusText.setText(base);
                    updateClock();
                }
            }
        });
    }

    // ── 待处理卡片 ────────────────────────────────────────────────────

    /**
     * 渲染待处理卡片（主线程）——照官方 renderPendingCard 的完整交互。
     *
     * <p>与上一版的差别（官方逐项对照后补齐）：
     * <ul>
     *   <li><b>多问题分页</b>：官方「问题 1/N」+ 上一题/下一题/跳过本题；</li>
     *   <li><b>选项上限与展开</b>：默认最多 6 项，超出给「还有 N 项（点此展开）」——
     *       官方 P0-8：旧实现 {@code coerceAtMost(6)} 直接丢弃第 7 项起且无提示，用户只能手打；</li>
     *   <li><b>批准二次确认</b>：首次点击「批准一次」只进入待确认（按钮变「确认批准（执行）」+ 出现「取消」），
     *       {@link #APPROVAL_ARM_MS} 内二次点击才真正放行——官方 P0-9：放行的是一次真实工具执行；</li>
     *   <li><b>作答暂存</b>：单选/多选/自定义文本按 questionId 暂存，换卡即清（防串卡）。</li>
     * </ul>
     */
    private void renderPending() {
        if (pendingBox == null) {
            return;
        }
        List<String> approvalIds = new ArrayList<>();
        synchronized (pendingApprovals) {
            approvalIds.addAll(pendingApprovals.keySet());
        }
        List<String> questionIds = new ArrayList<>();
        synchronized (pendingQuestions) {
            questionIds.addAll(pendingQuestions.keySet());
        }
        // 卡指纹：kind:首个 eventId（官方 pendingKey 口径）
        String key = (approvalIds.isEmpty() ? "" : ("approval:" + approvalIds.get(0)))
                + (questionIds.isEmpty() ? "" : ("|question:" + questionIds.get(0)));
        resetCardStateIfChanged(key);

        pendingBox.removeAllViews();
        boolean any = false;

        // ── 审批卡 ──
        for (final String id : approvalIds) {
            JSONObject req;
            synchronized (pendingApprovals) {
                req = pendingApprovals.get(id);
            }
            any = true;
            LinearLayout card = card();
            TextView head = new TextView(ctx);
            head.setTextColor(0xFFEBBE3C);          // 官方 PENDING 琥珀
            head.setTextSize(11f);
            head.setText("权限审批");
            card.addView(head);

            TextView body = new TextView(ctx);
            body.setTextColor(0xFFE8EAED);
            body.setTextSize(11f);
            String toolName = req == null ? "" : req.optString("toolName", "");
            String reason = req == null ? "" : req.optString("reason", "");
            body.setText("工具 " + toolName + "\n" + reason);
            card.addView(body);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            final boolean armed = approvalArmed(id);
            Button approve = smallButton(armed ? "确认批准（执行）" : "批准一次",
                    armed ? 0xFFE04848 : 0xFF4176E6);
            approve.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (!approvalArmed(id)) {
                        // 首次点击：只进入待确认（官方两步语义）
                        approvalArmedId = id;
                        approvalArmedAtMs = System.currentTimeMillis();
                        pushFeed("再点一次「确认批准」才真正放行（10 秒内有效）");
                        renderPending();
                        return;
                    }
                    approvalArmedId = null;
                    respondApproval(id, "allowed-once");
                }
            });
            row.addView(approve);
            if (armed) {
                Button cancel = smallButton("取消", 0xFF2A2D33);
                cancel.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        approvalArmedId = null;
                        renderPending();
                    }
                });
                row.addView(cancel);
                // 10 秒后自动撤臂（官方：超窗视为未确认）
                main.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (approvalArmedId != null && approvalArmedId.equals(id)
                                && !approvalArmed(id)) {
                            approvalArmedId = null;
                            renderPending();
                        }
                    }
                }, APPROVAL_ARM_MS + 200);
            }
            Button reject = smallButton("拒绝", 0xFFE04848);
            reject.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    approvalArmedId = null;
                    respondApproval(id, "rejected");
                }
            });
            row.addView(reject);
            card.addView(row);
            pendingBox.addView(card);
        }

        // ── 提问卡（多问题分页）──
        for (final String id : questionIds) {
            JSONObject req;
            synchronized (pendingQuestions) {
                req = pendingQuestions.get(id);
            }
            any = true;
            JSONArray qs = req == null ? null : req.optJSONArray("questions");
            int total = qs == null ? 0 : qs.length();
            if (qPage >= total) {
                qPage = 0;
            }
            LinearLayout card = card();

            TextView head = new TextView(ctx);
            head.setTextColor(0xFFEBBE3C);
            head.setTextSize(11f);
            head.setText(total > 1 ? ("等待你的回答…  问题 " + (qPage + 1) + "/" + total) : "等待你的回答…");
            card.addView(head);

            final JSONObject q = (qs != null && qPage < total) ? qs.optJSONObject(qPage) : null;
            if (q == null) {
                pendingBox.addView(card);
                continue;
            }
            final String qid = q.optString("id", "");

            TextView body = new TextView(ctx);
            body.setTextColor(0xFFE8EAED);
            body.setTextSize(11f);
            body.setText(q.optString("header", "") + "\n" + q.optString("question", ""));
            card.addView(body);

            // 选项（默认 ≤6 项；超出给展开入口）
            JSONArray opts = q.optJSONArray("options");
            final boolean multi = q.optBoolean("multiSelect", false);
            int totalOpts = opts == null ? 0 : opts.length();
            boolean expanded = qOptsExpanded.contains(qid);
            int shown = expanded ? totalOpts : Math.min(totalOpts, MAX_VISIBLE_OPTIONS);
            for (int i = 0; i < shown; i++) {
                final JSONObject op = opts.optJSONObject(i);
                if (op == null) {
                    continue;
                }
                final String label = op.optString("label", "");
                final String value = op.optString("value", label);
                boolean selected = multi
                        ? (multiSel.get(qid) != null && multiSel.get(qid).contains(value))
                        : value.equals(qSingle.get(qid));
                Button ob = smallButton((selected ? "✓ " : "") + label,
                        selected ? 0xFF4176E6 : 0xFF2A2D33);
                ob.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (multi) {
                            List<String> cur = multiSel.get(qid);
                            if (cur == null) {
                                cur = new ArrayList<>();
                                multiSel.put(qid, cur);
                            }
                            if (cur.contains(value)) {
                                cur.remove(value);
                            } else {
                                cur.add(value);
                            }
                        } else {
                            qSingle.put(qid, value);
                        }
                        renderPending();
                    }
                });
                card.addView(ob);
            }
            if (!expanded && totalOpts > MAX_VISIBLE_OPTIONS) {
                Button more = smallButton("展开剩余 " + (totalOpts - MAX_VISIBLE_OPTIONS) + " 个选项", 0xFF2A2D33);
                more.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        qOptsExpanded.add(qid);
                        renderPending();
                    }
                });
                card.addView(more);
            }

            // 自定义输入
            final EditText custom = new EditText(ctx);
            custom.setHint("输入你的答案");
            custom.setTextColor(0xFFE8EAED);
            custom.setHintTextColor(0xFF9AA0A6);
            custom.setTextSize(11f);
            if (qCustom.containsKey(qid)) {
                custom.setText(qCustom.get(qid));
            }
            custom.addTextChangedListener(new android.text.TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s2, int st, int c, int a) {
                }

                @Override
                public void onTextChanged(CharSequence s2, int st, int b, int c) {
                }

                @Override
                public void afterTextChanged(android.text.Editable e2) {
                    qCustom.put(qid, e2.toString());
                }
            });
            card.addView(custom);

            // 底部动作行：上一题 / 跳过本题 / 下一题 / 提交
            LinearLayout nav = new LinearLayout(ctx);
            nav.setOrientation(LinearLayout.HORIZONTAL);
            if (total > 1) {
                Button prev = smallButton("上一题", 0xFF2A2D33);
                prev.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        qPage = Math.max(0, qPage - 1);
                        renderPending();
                    }
                });
                nav.addView(prev);
                Button skip1 = smallButton("跳过本题", 0xFF2A2D33);
                skip1.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        qPage = Math.min(total - 1, qPage + 1);
                        renderPending();
                    }
                });
                nav.addView(skip1);
                if (qPage < total - 1) {
                    Button next = smallButton("下一题", 0xFF2A2D33);
                    next.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            qPage = Math.min(total - 1, qPage + 1);
                            renderPending();
                        }
                    });
                    nav.addView(next);
                }
            }
            Button submit = smallButton("提交", 0xFF4176E6);
            submit.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    respondQuestionAll(id);
                }
            });
            nav.addView(submit);
            card.addView(nav);
            pendingBox.addView(card);
        }

        pendingBox.setVisibility(any ? View.VISIBLE : View.GONE);
    }


    private LinearLayout card() {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF2A2D33);
        bg.setCornerRadius(dp(8));
        card.setBackground(bg);
        card.setPadding(dp(8), dp(6), dp(8), dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        card.setLayoutParams(lp);
        return card;
    }

    private Button smallButton(String text, int color) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setTextSize(10f);
        b.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(6));
        b.setBackground(bg);
        return b;
    }

    // ── 应答（照官方 postEventResult 的格式，逐字段对齐） ──────────────

    /** 审批应答：outcome = {"kind":"result","value":"allowed-once"|"rejected"}。 */
    private void respondApproval(final String eventId, final String outcome) {
        try {
            JSONObject value = new JSONObject().put("kind", "result").put("value", outcome);
            postEventResult(eventId, value, "已批准（等待引擎确认）", "已拒绝");
        } catch (Throwable t) {
            DshLog.throwable("[panel] respondApproval", t);
        }
    }

    /**
     * 提问应答（照官方 respondQuestion）：
     * {@code outcome = {"kind":"result","value":{"answers":[…]}}}，
     * answers <b>按 questions 原序配对</b>（协议硬约束）；单选 custom 与 selected 互斥。
     */
    private void respondQuestionAll(final String eventId) {
        try {
            JSONObject req;
            synchronized (pendingQuestions) {
                req = pendingQuestions.get(eventId);
            }
            JSONArray qs = req == null ? null : req.optJSONArray("questions");
            JSONArray answers = new JSONArray();
            if (qs != null) {
                for (int i = 0; i < qs.length(); i++) {
                    JSONObject q = qs.optJSONObject(i);
                    if (q == null) {
                        continue;
                    }
                    String qid = q.optString("id", "");
                    boolean multi = q.optBoolean("multiSelect", false);
                    String customText = qCustom.get(qid);
                    if (customText == null) {
                        customText = "";
                    } else {
                        customText = customText.trim();
                    }
                    List<String> sel = new ArrayList<>();
                    if (multi) {
                        List<String> cur = multiSel.get(qid);
                        if (cur != null) {
                            sel.addAll(cur);
                        }
                    } else if (customText.length() == 0) {
                        String one = qSingle.get(qid);
                        if (one != null) {
                            sel.add(one);
                        }
                    }
                    JSONObject entry = new JSONObject();
                    entry.put("id", qid);
                    entry.put("selected", new JSONArray(sel));
                    if (customText.length() > 0) {
                        entry.put("custom", customText);
                    }
                    answers.put(entry);
                }
            }
            JSONObject value = new JSONObject().put("answers", answers);
            JSONObject outcome = new JSONObject().put("kind", "result").put("value", value);
            postEventResult(eventId, outcome, "已回答（等待引擎确认）", "应答失败");
        } catch (Throwable t) {
            DshLog.throwable("[panel] respondQuestionAll", t);
        }
    }


    /**
     * POST /api/$events/result（照官方信封格式）。
     * <p>受理 ≠ 移除：HTTP 200 只代表已提交，卡片保留并起 15s 兜底。
     */
    private void postEventResult(final String eventId, final JSONObject outcome,
                                 final String okText, final String failText) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean accepted = false;
                try {
                    JSONObject args = new JSONObject()
                            .put("clientId", clientId)
                            .put("eventId", eventId)
                            .put("outcome", outcome);
                    JSONObject envelope = new JSONObject()
                            .put("type", "client-request")
                            .put("rpcId", "overlay-event-" + System.currentTimeMillis())
                            .put("method", "$events/result")
                            .put("payload", new JSONObject().put("args", args));

                    for (int attempt = 0; attempt <= 1; attempt++) {
                        HttpURLConnection c = (HttpURLConnection)
                                new URL("http://127.0.0.1:3080/api/$events/result").openConnection(java.net.Proxy.NO_PROXY);
                        c.setRequestMethod("POST");
                        c.setDoOutput(true);
                        c.setConnectTimeout(3000);
                        c.setReadTimeout(8000);
                        c.setRequestProperty("content-type", "application/json");
                        String cookie = EngineAuth.cookieHeader();
                        if (cookie != null && cookie.length() > 0) {
                            c.setRequestProperty("Cookie", cookie);
                        }
                        OutputStream os = c.getOutputStream();
                        os.write(envelope.toString().getBytes("UTF-8"));
                        os.close();
                        int code = c.getResponseCode();
                        if (code == 401 && attempt == 0) {
                            EngineAuth.invalidate();
                            c.disconnect();
                            continue;
                        }
                        accepted = (code == 200);
                        DshLog.line("[panel] $events/result http=" + code);
                        c.disconnect();
                        break;
                    }
                } catch (Throwable ex) {
                    DshLog.throwable("[panel] postEventResult", ex);
                }
                final boolean ok = accepted;
                pushFeed(ok ? okText : failText);
                if (ok) {
                    main.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            synchronized (pendingApprovals) {
                                pendingApprovals.remove(eventId);
                            }
                            synchronized (pendingQuestions) {
                                pendingQuestions.remove(eventId);
                            }
                            renderPending();
                        }
                    }, 15_000);
                }
            }
        }, "dsh-panel-respond");
        t.setDaemon(true);
        t.start();
    }

    // ── 发送 / 停止 ───────────────────────────────────────────────────

    /** 发送输入框内容到当前会话。 */
    public void requestSend() {
        try {
            if (inputBox == null) {
                return;
            }
            final String text = inputBox.getText() == null ? "" : inputBox.getText().toString().trim();
            if (text.length() == 0) {
                return;
            }
            inputBox.setText("");
            pushFeed("已发送：" + (text.length() > 20 ? text.substring(0, 20) + "…" : text));
            // 发送走引擎的会话输入端点（需要会话上下文，这里先如实记录；
            // 真正投递由 ShellInput 直连完成——见 requestSendViaShell）
            sendToEngine(text);
        } catch (Throwable t) {
            DshLog.throwable("[panel] requestSend", t);
        }
    }

    /**
     * 停止当前轮次（照官方 requestStop）。
     * <p>POST /api/session/cancel，payload = {args:{request:{sessionId}}}。
     * 无轮次/无会话时给出可见回执（官方口径：按钮置灰之外仍要防渲染与点击的竞态，
     * 用户视角里「点了没反应」正是这样产生的）。
     */
    public void requestStop() {
        String target = activeSessionId();
        if (!isBusy()) {
            pushFeed("当前没有正在运行的任务");
            return;
        }
        if (target == null) {
            pushFeed("无活动会话");
            return;
        }
        try {
            org.json.JSONObject request = new org.json.JSONObject();
            request.put("sessionId", target);
            postRpc("session/cancel", "request", request, new RpcCallback() {
                @Override
                public void onResult(int code, String body) {
                    pushFeed(code == 200 ? "已发送停止指令" : ("停止失败（HTTP " + code + "）"));
                }
            });
        } catch (Throwable t) {
            DshLog.throwable("[panel] requestStop", t);
        }
    }

    /** 当前是否有会话在跑（引擎的 api-session/status 事件维护）。 */
    private boolean isBusy() {
        synchronized (sessionBusy) {
            for (Boolean b : sessionBusy.values()) {
                if (Boolean.TRUE.equals(b)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 活动会话 id（官方口径：默认目标 = 正在跑的会话，否则最近的非空会话）。
     * <p>会话列表由 {@link #refreshSessionList()} 从 {@code session/list} 拉取，
     * 不在 {@code api-session/status} 的 agent id 上猜——官方注释明确警告过
     * 「agent ids from api-session/status must never be stored as session ids」。
     */
    private String activeSessionId() {
        if (activeSessionId != null && activeSessionId.length() > 0) {
            return activeSessionId;
        }
        return null;
    }

    /**
     * 从引擎拉会话列表（照官方 refreshSessionPicker）。
     * <p>可见性规则与官方一致：跳过 {@code origin=subagent}；{@code blank} 会话只保留当前项。
     * 标签回退链：{@code title → cwd basename → 时间}。
     * 默认目标：第一个 running；否则第一个非 blank。
     * <p>失败**如实上报**（官方 S2-9：旧实现把非 200 静默当空列表，
     * 「页脚写共 0 个会话」= 把失败画成合法空态）。
     */
    public void refreshSessionList() {
        postRpc("session/list", "_request", new org.json.JSONObject(), new RpcCallback() {
            @Override
            public void onResult(int code, String body) {
                pickerSessions.clear();
                pickerLoadError = (code == 200) ? "" : ("会话列表读取失败（HTTP " + code + "）");
                String runningId = "";
                String recentId = "";
                if (code == 200) {
                    try {
                        JSONObject result = new JSONObject(body).optJSONObject("result");
                        JSONObject value = result == null ? null : result.optJSONObject("value");
                        JSONArray arr = value == null ? null : value.optJSONArray("items");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject it = arr.optJSONObject(i);
                                if (it == null) {
                                    continue;
                                }
                                String sid = it.optString("sessionId", "");
                                if (sid.length() == 0) {
                                    continue;
                                }
                                if ("subagent".equals(it.optString("origin", ""))) {
                                    continue;
                                }
                                boolean blank = it.optBoolean("blank", false);
                                if (blank && !sid.equals(activeSessionId)) {
                                    continue;
                                }
                                boolean running = it.optBoolean("running", false);
                                if (runningId.length() == 0 && running) {
                                    runningId = sid;
                                }
                                if (recentId.length() == 0 && !blank) {
                                    recentId = sid;
                                }
                                pickerSessions.add(new PickerSession(sid, labelOf(it), running, ""));
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                // 默认目标：running 优先，否则最近非空（官方 0.13.5 口径）
                if (activeSessionId == null || activeSessionId.length() == 0
                        || !containsSession(activeSessionId)) {
                    activeSessionId = runningId.length() > 0 ? runningId : recentId;
                }
                DshLog.line("[panel] session list: " + pickerSessions.size()
                        + " items, target=" + shortId(activeSessionId)
                        + (pickerLoadError.length() > 0 ? (" (" + pickerLoadError + ")") : ""));
                renderPickerRow();
            }
        });
    }

    private boolean containsSession(String id) {
        for (PickerSession ps : pickerSessions) {
            if (ps.id.equals(id)) {
                return true;
            }
        }
        return false;
    }

    /** 标签回退链（官方 A-R2）：title → cwd basename → 会话 id 短形式。 */
    private static String labelOf(JSONObject it) {
        try {
            JSONObject proj = it.optJSONObject("projections");
            JSONObject values = proj == null ? null : proj.optJSONObject("values");
            if (values != null && values.has("title") && !values.isNull("title")) {
                String t = values.optString("title", "");
                if (t.length() > 0) {
                    return t;
                }
            }
            String cwd = it.optString("cwd", "");
            if (cwd.length() > 0) {
                String t = cwd;
                while (t.endsWith("/")) {
                    t = t.substring(0, t.length() - 1);
                }
                int slash = t.lastIndexOf('/');
                return slash >= 0 ? t.substring(slash + 1) : t;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 刷新会话选择行的显示（主线程）。 */
    private void renderPickerRow() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (pickerRow == null) {
                    return;
                }
                String label = null;
                for (PickerSession ps : pickerSessions) {
                    if (ps.id.equals(activeSessionId)) {
                        label = ps.label;
                        break;
                    }
                }
                String text;
                if (pickerLoadError.length() > 0) {
                    text = pickerLoadError + "（点此重试）";
                } else if (label != null && label.length() > 0) {
                    text = "会话：" + label + " ▾";
                } else if (pickerSessions.isEmpty()) {
                    text = "无可用会话 ▾";
                } else {
                    text = "选择会话 ▾";
                }
                pickerRow.setText(text);
            }
        });
    }

    /**
     * 打开会话选择器弹窗（照官方 OverlayPanel.openPickerWindow）。
     *
     * <p>官方把它做成 <b>独立顶层 overlay 窗口</b>而非 Spinner 子窗口，
     * 理由（官方注释）：Spinner 的子窗口几何受父 frame 支配，列表会被面板裁切。
     * 本实现同样交给悬浮球服务用独立窗口承载——这里只提供列表内容的构建。
     *
     * @return 列表视图（由服务 addView）；无会话时返回 null 并给出回执。
     */
    public View buildPickerList() {
        if (pickerSessions.isEmpty()) {
            // 如实提示 + 重试入口（官方：「会话列表读取失败，点此重试」）
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            TextView t = new TextView(ctx);
            t.setText(pickerLoadError.length() > 0
                    ? (pickerLoadError + "，点此重试")
                    : "暂无可用会话，点此重试");
            t.setTextColor(0xFF8AB4F8);
            t.setTextSize(12f);
            t.setPadding(dp(12), dp(10), dp(12), dp(10));
            t.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    refreshSessionList();
                    if (onPickerRefresh != null) {
                        onPickerRefresh.run();
                    }
                }
            });
            box.addView(t);
            return box;
        }
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(isDarkTheme() ? 0xF21E1F24 : 0xF2F8F9FA);
        bg.setCornerRadius(dp(10));
        box.setBackground(bg);
        box.setPadding(dp(4), dp(4), dp(4), dp(4));

        for (final PickerSession ps : pickerSessions) {
            TextView row = new TextView(ctx);
            boolean current = ps.id.equals(activeSessionId);
            row.setText((ps.running ? "▶ " : "") + (ps.label.length() > 0 ? ps.label : ps.id)
                    + (current ? "   ✓" : ""));
            row.setTextColor(current ? 0xFF8AB4F8 : (isDarkTheme() ? 0xFFE8EAED : 0xFF202124));
            row.setTextSize(12f);
            row.setPadding(dp(10), dp(10), dp(10), dp(10));
            row.setContentDescription("选择会话");
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    activeSessionId = ps.id;
                    pushFeed("目标会话：" + (ps.label.length() > 0 ? ps.label : ps.id));
                    renderPickerRow();
                    if (onPickerClose != null) {
                        onPickerClose.run();   // 选完即关（官方：选择动作即时、显式）
                    }
                }
            });
            box.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return box;
    }

    /** 由服务注入：关闭选择器窗口。 */
    private Runnable onPickerClose;

    public void setOnPickerClose(Runnable r) {
        this.onPickerClose = r;
    }

    /** 由服务注入：选择器需要重试时刷新列表。 */
    private Runnable onPickerRefresh;

    public void setOnPickerRefresh(Runnable r) {
        this.onPickerRefresh = r;
    }

    /** 点击会话行：请求服务打开选择器窗口（官方 togglePickerWindow）。 */
    private void cycleSession() {
        if (onShowPicker != null) {
            onShowPicker.run();
        }
    }

    /** 由服务注入：打开选择器窗口。 */
    private Runnable onShowPicker;

    public void setOnShowPicker(Runnable r) {
        this.onShowPicker = r;
    }





    /**
     * 发送/插话（照官方 requestSend）。
     * <p>POST /api/session/prompt，payload = {args:{request:{requestId,sessionId,mode,content}}}。
     * mode：忙时 "steer"（打断当前轮），空闲时 "queue"（新轮次）——
     * requestId 是必填幂等键（0.1.2-rc.1 的 SessionPromptRequest）。
     */
    private void sendToEngine(final String text) {
        final String target = activeSessionId();
        if (target == null) {
            pushFeed("没有可用会话：请先在 Web UI 里打开一个会话");
            return;
        }
        final boolean steer = isBusy();
        try {
            org.json.JSONArray content = new org.json.JSONArray();
            org.json.JSONObject part = new org.json.JSONObject();
            part.put("type", "text");
            part.put("text", text);
            content.put(part);

            org.json.JSONObject request = new org.json.JSONObject();
            request.put("requestId", "overlay-" + System.currentTimeMillis()
                    + "-" + (int) (Math.random() * 1000));
            request.put("sessionId", target);
            request.put("mode", steer ? "steer" : "queue");
            request.put("content", content);

            postRpc("session/prompt", "request", request, new RpcCallback() {
                @Override
                public void onResult(int code, String body) {
                    pushFeed(code == 200
                            ? (steer ? "已插话（打断当前轮）" : "已发送")
                            : ("发送失败（HTTP " + code + "）"));
                }
            });
        } catch (Throwable t) {
            DshLog.throwable("[panel] sendToEngine", t);
        }
    }



    /**
     * 引擎 RPC 调用（照官方 OverlayService.postRpc 的 wire 格式，逐字段对齐）。
     *
     * <p>⚠️ 2026-10-15 修正：上一版我把控制面做成「WebSocket 上的 Typert RPC」，
     * 端点/方法名/参数名三处都错。官方注释（0.13.3 W9 对账）写得很明确：
     * <pre>
     *   网关 wire = POST /api/&lt;ns&gt;/&lt;method&gt;        （斜杠式端点，不是 WS）
     *   payload   = {args:{&lt;wire 参数名&gt;:&lt;值&gt;}}   （Typert 描述符强校验，
     *               缺 args 即 "Remote payload must contain exactly one plain-object args field"）
     *   方法名     = "session/cancel" / "session/prompt" / "session/create"
     *   参数名     = "request"（session/list 用 "_request"）
     * </pre>
     *
     * @param method      形如 {@code session/cancel}。
     * @param wireArgName wire 参数名（通常 "request"）。
     * @param argValue    参数值对象。
     * @param cb          结果回调（主线程）。
     */
    /** 供汇报抽屉复用同一条 RPC 通道（它需要 session/list 的投影数据）。 */
    void fetchSessionListForReport(final String ignored, final DshOverlayReport.Callback cb) {
        postRpc("session/list", "_request", new org.json.JSONObject(), new RpcCallback() {
            @Override
            public void onResult(int code, String body) {
                cb.onResult(code, body);
            }
        });
    }

    /** 当前目标会话 id（供汇报抽屉定位）。 */
    String currentSessionId() {
        return activeSessionId == null ? "" : activeSessionId;
    }

    private void postRpc(final String method, final String wireArgName,
                         final org.json.JSONObject argValue, final RpcCallback cb) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                int code = -1;
                String body = "";
                try {
                    org.json.JSONObject inner = new org.json.JSONObject();
                    inner.put(wireArgName, argValue);
                    org.json.JSONObject payload = new org.json.JSONObject();
                    payload.put("args", inner);

                    org.json.JSONObject envelope = new org.json.JSONObject();
                    envelope.put("type", "client-request");
                    envelope.put("rpcId", "overlay-" + System.currentTimeMillis());
                    envelope.put("method", method);
                    envelope.put("payload", payload);

                    for (int attempt = 0; attempt <= 1; attempt++) {
                        HttpURLConnection c = (HttpURLConnection)
                                new URL("http://127.0.0.1:3080/api/" + method).openConnection(java.net.Proxy.NO_PROXY);
                        c.setRequestMethod("POST");
                        c.setDoOutput(true);
                        c.setConnectTimeout(3000);
                        c.setReadTimeout(8000);
                        c.setRequestProperty("content-type", "application/json");
                        String cookie = EngineAuth.cookieHeader();
                        if (cookie != null && cookie.length() > 0) {
                            c.setRequestProperty("Cookie", cookie);
                        }
                        OutputStream os = c.getOutputStream();
                        os.write(envelope.toString().getBytes("UTF-8"));
                        os.close();
                        code = c.getResponseCode();
                        if (code == 401 && attempt == 0) {
                            c.disconnect();
                            EngineAuth.invalidate();
                            continue;
                        }
                        InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
                        if (is != null) {
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            byte[] buf = new byte[2048];
                            int n;
                            while ((n = is.read(buf)) > 0) {
                                bos.write(buf, 0, n);
                            }
                            is.close();
                            body = bos.toString("UTF-8");
                        }
                        DshLog.line("[panel] rpc " + method + " http=" + code);
                        c.disconnect();
                        break;
                    }
                } catch (Throwable ex) {
                    DshLog.throwable("[panel] postRpc " + method, ex);
                }
                final int fCode = code;
                final String fBody = body;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (cb != null) {
                            cb.onResult(fCode, fBody);
                        }
                    }
                });
            }
        }, "dsh-panel-rpc");
        t.setDaemon(true);
        t.start();
    }

    /** RPC 结果回调。 */
    private interface RpcCallback {
        void onResult(int code, String body);
    }

    /**
     * 审批「批准一次」是否处于<b>已确认待放行</b>态（照官方 approvalArmed 纯函数）。
     * <p>放行的是一次真实工具执行（reason 里往往就是待执行命令）。判据：
     * ① 必须是同一张卡（armedId 相等）——换卡即撤臂，杜绝陈旧状态把后来的一次单击变成放行；
     * ② 必须落在确认窗口内（超窗视为未确认）。
     */
    private boolean approvalArmed(String eventId) {
        return approvalArmedId != null
                && approvalArmedId.equals(eventId)
                && (System.currentTimeMillis() - approvalArmedAtMs) >= 0
                && (System.currentTimeMillis() - approvalArmedAtMs) < APPROVAL_ARM_MS;
    }

    /** 卡片换卡时清空作答暂存（官方 onPendingChanged 的 pendingKey 机制）。 */
    private void resetCardStateIfChanged(String key) {
        if (!key.equals(pendingKey)) {
            pendingKey = key;
            multiSel.clear();
            qSingle.clear();
            qCustom.clear();
            qOptsExpanded.clear();
            qPage = 0;
            renderedCardKey = "";
            approvalArmedId = null;   // 卡换了就撤臂
        }
    }

    /** 是否深色主题（照官方 OverlayTheme.isDarkTheme：读 uiMode）。 */
    private boolean isDarkTheme() {
        try {
            int mode = ctx.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return true;   // 读不到按深色（官方默认档）
        }
    }

    /**
     * 应用主题色板（照官方 OverlayTheme.themeColors 的两套值）。
     * <p>官方说明：unit 背景/描边、状态文字色随系统明暗切换——
     * 旧实现只有一档，浅色页面上白色文字不可见。
     */
    private void applyThemeColors() {
        try {
            boolean dark = isDarkTheme();
            int unitBg = dark ? 0xF21E1F24 : 0xF2F8F9FA;
            int unitStroke = dark ? 0xFF3A3D45 : 0xFFDADCE0;
            int idleText = dark ? 0xFF8A8F98 : 0xFF5F6368;
            int inputBg = dark ? 0xFF2A2D33 : 0xFFFFFFFF;
            int inputText = dark ? 0xFFE8EAED : 0xFF202124;
            int hintColor = dark ? 0xFF9AA0A6 : 0xFF80868B;

            if (panelBox != null) {
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(unitBg);
                bg.setCornerRadius(dp(12));
                bg.setStroke(dp(1), unitStroke);
                panelBox.setBackground(bg);
            }
            if (statusText != null) {
                statusText.setTextColor(idleText);
            }
            if (pickerRow != null) {
                pickerRow.setTextColor(dark ? 0xFF8AB4F8 : 0xFF1A73E8);
            }
            if (feedText != null) {
                feedText.setTextColor(dark ? 0xFF9AA0A6 : 0xFF5F6368);
            }
            if (inputBox != null) {
                GradientDrawable ib = new GradientDrawable();
                ib.setColor(inputBg);
                ib.setCornerRadius(dp(6));
                inputBox.setBackground(ib);
                inputBox.setTextColor(inputText);
                inputBox.setHintTextColor(hintColor);
            }
        } catch (Throwable t) {
            DshLog.throwable("[panel] applyThemeColors", t);
        }
    }

    /** 时钟刷新：仅忙态且超过 15 秒才显示（照官方 updateClock：避免一闪而过）。 */
    private void updateClock() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (clockText == null) {
                    return;
                }
                if (!isBusy() || turnStartedAt <= 0) {
                    clockText.setVisibility(View.GONE);
                    return;
                }
                long elapsed = System.currentTimeMillis() - turnStartedAt;
                if (elapsed < 15_000L) {
                    clockText.setVisibility(View.GONE);
                    return;
                }
                clockText.setVisibility(View.VISIBLE);
                clockText.setText(durationText(elapsed));
            }
        });
    }

    /** 时长文案（照官方 UserCopy.durationText 的口径：45s / 2分05秒）。 */
    private static String durationText(long ms) {
        long sec = ms / 1000L;
        if (sec < 60) {
            return sec + "s";
        }
        long m = sec / 60;
        long s2 = sec % 60;
        if (m < 60) {
            return m + "分" + (s2 < 10 ? "0" : "") + s2 + "秒";
        }
        return (m / 60) + "时" + (m % 60) + "分";
    }

    private int dp(float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
