package ai.deepseek.dsh;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;

/**
 * DSH 设备控制无障碍服务（2026-10-15 新建）。
 *
 * <p>背景：本壳原先只有「跳转到无障碍设置页」的按钮（{@code openA11ySettings}），
 * 却没有任何无障碍服务声明与实现——所以用户在系统列表里找不到开关，跳过去是空的。
 * 本类补上服务本体，让「手机控制 → 无障碍」这条链路真正可用。
 *
 * <p>能力面（与 {@code res/xml/accessibility_service_config.xml} 一致）：
 * <ul>
 *   <li>{@link #snapshotJson()}：把当前屏幕的控件树导出成 JSON（"看"）；</li>
 *   <li>{@link #tap(int, int)}：坐标点击（"点"，用 dispatchGesture 做兜底）；</li>
 *   <li>{@link #swipe(int, int, int, int)}：滑动手势；</li>
 *   <li>{@link #isConnected()}：服务是否已连接（供 a11yStatus 如实汇报）。</li>
 * </ul>
 *
 * <p>设计纪律（照官方 DeviceControlService 的口径）：
 * <ul>
 *   <li>只订阅窗口/内容/滚动三类事件，且事件里<b>不做</b>遍历（遍历按需触发）；</li>
 *   <li>不在事件回调里持有节点引用（快照用完即弃，页面变化即失效）；</li>
 *   <li>服务断开时把 connected 置回 false，绝不让页面看到"看起来还活着"的假状态。</li>
 * </ul>
 *
 * <p>隐私说明：无障碍服务在系统层面能读取屏幕上的一切内容。本实现只在
 * 被显式调用（snapshotJson/tap/swipe）时才访问节点树，不做后台持续采集，
 * 不写入任何文件，也不联网。
 */
public class DshAccessibilityService extends AccessibilityService {

    /** 当前连接实例；未开启时为 null。 */
    private static volatile DshAccessibilityService INSTANCE;

    /** 单次快照最多遍历的节点数，避免超大页面把主线程拖死。 */
    private static final int MAX_NODES = 600;

    // ------------------------------------------------------------------
    // 落地证据（照官方 DeviceControlService 的 KEY_A11Y / KEY_HEARTBEAT 口径）
    //
    // 为什么需要：ColorOS 会以 o-stop(40) 反复 force-stop 本应用（实测
    // dumpsys activity exit-info 连续 4 条同一死因）。进程被杀后重新拉起时，
    // 静态 INSTANCE 归 null，而系统**不会**立刻重发 onServiceConnected
    //（Android 只在需要时 rebind），于是界面显示「未开启」，用户每次开 App
    // 都要去系统设置里重新勾一次——这就是「无障碍老是掉」的真因。
    //
    // 上游为此把「服务已连接」写进 prefs（KEY_A11Y + KEY_HEARTBEAT 时间戳），
    // 并在 onServiceConnected 置 true、onUnbind/onDestroy 置 false。
    // 本壳照做：既保留内存判据（最快、最准），又用 prefs 作为**跨进程存活证据**，
    // 用来区分「服务真没开」与「进程刚被重启、回调还没来」。
    // ------------------------------------------------------------------

    /** prefs 文件（官方同名 dsh-adb）。 */
    public static final String PREFS = "dsh-adb";
    /** 服务是否已连接（布尔，官方 KEY_A11Y）。 */
    public static final String KEY_A11Y = "a11yEnabled";
    /** 心跳时间戳（epoch ms，官方 KEY_HEARTBEAT）。 */
    public static final String KEY_HEARTBEAT = "controlHeartbeat";

    public static boolean isConnected() {
        return INSTANCE != null;
    }

    public static DshAccessibilityService get() {
        return INSTANCE;
    }

    /** 心跳时间戳（进程被杀后 onDestroy 不保证执行，故用心跳而不是纯布尔）。 */
    public static long heartbeat(android.content.Context ctx) {
        try {
            return ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                    .getLong(KEY_HEARTBEAT, 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** prefs 里记录的服务开关（官方 KEY_A11Y）。 */
    public static boolean enabledFlag(android.content.Context ctx) {
        try {
            return ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                    .getBoolean(KEY_A11Y, false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 写落地证据（官方 setEnabledFlag 同构）。 */
    private static void setEnabledFlag(android.content.Context ctx, boolean enabled) {
        try {
            android.content.SharedPreferences.Editor e = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_A11Y, enabled);
            if (enabled) {
                e.putLong(KEY_HEARTBEAT, System.currentTimeMillis());
            } else {
                e.remove(KEY_HEARTBEAT);
            }
            e.apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 系统侧真相：本组件是否出现在 {@code Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES} 里。
     *
     * <p>为什么必须有这条判据（实测决定）：2026-10-16 05:02 那次启动后，
     * {@code dumpsys accessibility} 的 Bound/Enabled 段里都有本服务，系统侧一切正常；
     * 但当前进程从未收到 {@code onServiceConnected}（最后一次在 05:01:42，属于上一个进程），
     * 于是 {@link #isConnected()} 返回 false → 界面显示「未开启」→ 用户被迫再去系统设置里勾一次。
     * 也就是说「老是掉」是<b>判定撒谎</b>，不是服务真的掉了。
     *
     * <p>读取该 Secure 设置不需要任何权限（公开可读），只是用户手动配置的镜像。
     * 口径：只要系统设置里列着本组件，就认为「用户已开启」——
     * 至于此刻能否执行动作，由 {@link #isConnected()} 另行如实汇报（两者不互相污染，
     * 与官方 EngineProbe 对 running/auth 的正交分层同一纪律）。
     */
    public static boolean systemEnabled(android.content.Context ctx) {
        try {
            String flat = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (flat == null || flat.length() == 0) {
                return false;
            }
            String me = ctx.getPackageName() + "/" + DshAccessibilityService.class.getName();
            String meShort = ctx.getPackageName() + "/.DshAccessibilityService";
            String[] parts = flat.split(":");
            for (String part : parts) {
                String c = part.trim();
                if (c.equalsIgnoreCase(me) || c.equalsIgnoreCase(meShort)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 刷新心跳（供状态查询等高频路径调用）。 */
    public static void touch(android.content.Context ctx) {
        if (INSTANCE == null) {
            return;
        }
        try {
            ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_A11Y, true)
                    .putLong(KEY_HEARTBEAT, System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        // 系统可能先于 DshService 拉起本服务；先保证日志有落点，否则这行会丢。
        DshLog.ensureDefaultSink(this);
        setEnabledFlag(this, true);
        DshLog.line("[a11y] service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 轻载：这里刻意不做任何遍历。快照由调用方按需触发。
    }

    @Override
    public void onInterrupt() {
        // 系统要求实现；无需处理。
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        INSTANCE = null;
        setEnabledFlag(this, false);
        DshLog.line("[a11y] service unbound");
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        INSTANCE = null;
        setEnabledFlag(this, false);
        DshLog.line("[a11y] service destroyed");
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // 快照：把当前窗口的控件树导出成 JSON
    // ------------------------------------------------------------------

    /**
     * 导出当前屏幕的控件树。
     * 每项字段：{@code text / desc / cls / pkg / id / bounds[4] / clickable / editable /
     * scrollable / checked / enabled / depth}。
     */
    public String snapshotJson() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) {
                return "{\"ok\":false,\"reason\":\"no-root\"}";
            }
            JSONArray items = new JSONArray();
            ArrayDeque<Object[]> queue = new ArrayDeque<Object[]>();
            queue.add(new Object[]{root, 0});
            int visited = 0;
            while (!queue.isEmpty() && visited < MAX_NODES) {
                Object[] pair = queue.poll();
                AccessibilityNodeInfo node = (AccessibilityNodeInfo) pair[0];
                int depth = (Integer) pair[1];
                visited++;
                try {
                    JSONObject o = new JSONObject();
                    CharSequence t = node.getText();
                    CharSequence d = node.getContentDescription();
                    o.put("text", t == null ? "" : t.toString());
                    o.put("desc", d == null ? "" : d.toString());
                    o.put("cls", node.getClassName() == null ? "" : node.getClassName().toString());
                    o.put("pkg", node.getPackageName() == null ? "" : node.getPackageName().toString());
                    o.put("id", node.getViewIdResourceName() == null ? "" : node.getViewIdResourceName());
                    Rect r = new Rect();
                    node.getBoundsInScreen(r);
                    JSONArray b = new JSONArray();
                    b.put(r.left); b.put(r.top); b.put(r.right); b.put(r.bottom);
                    o.put("bounds", b);
                    o.put("clickable", node.isClickable());
                    o.put("editable", node.isEditable());
                    o.put("scrollable", node.isScrollable());
                    o.put("checked", node.isChecked());
                    o.put("enabled", node.isEnabled());
                    o.put("depth", depth);
                    items.put(o);
                    for (int i = 0; i < node.getChildCount(); i++) {
                        AccessibilityNodeInfo c = node.getChild(i);
                        if (c != null) {
                            queue.add(new Object[]{c, depth + 1});
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("count", items.length());
            out.put("truncated", visited >= MAX_NODES);
            out.put("nodes", items);
            return out.toString();
        } catch (Throwable t) {
            DshLog.throwable("[a11y] snapshot", t);
            return "{\"ok\":false,\"reason\":\"snapshot-failed\"}";
        }
    }

    // ------------------------------------------------------------------
    // 手势：点击与滑动
    // ------------------------------------------------------------------

    /** 坐标点击（走 dispatchGesture，不依赖节点是否 clickable）。 */
    public boolean tap(int x, int y) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                return false;
            }
            Path p = new Path();
            p.moveTo(x, y);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(p, 0, 60);
            GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
            return dispatchGesture(gd, null, null);
        } catch (Throwable t) {
            DshLog.throwable("[a11y] tap", t);
            return false;
        }
    }

    /** 滑动手势（长按由 durationMs 控制；<=200 视为滑动）。 */
    public boolean swipe(int x1, int y1, int x2, int y2, int durationMs) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                return false;
            }
            Path p = new Path();
            p.moveTo(x1, y1);
            p.lineTo(x2, y2);
            int dur = durationMs <= 0 ? 240 : durationMs;
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(p, 0, dur);
            GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
            return dispatchGesture(gd, null, null);
        } catch (Throwable t) {
            DshLog.throwable("[a11y] swipe", t);
            return false;
        }
    }

    /**
     * 在当前焦点输入框里输入文字。
     * 优先用 ACTION_SET_TEXT（可靠、支持中文）；找不到可编辑节点时返回 false，
     * 由调用方决定是否回退到别的通道。
     */
    public boolean typeText(String text) {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null || text == null) {
                return false;
            }
            AccessibilityNodeInfo target = findEditable(root, 0);
            if (target == null) {
                return false;
            }
            android.os.Bundle args = new android.os.Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        } catch (Throwable t) {
            DshLog.throwable("[a11y] typeText", t);
            return false;
        }
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) {
            return null;
        }
        try {
            if (node.isEditable() && node.isEnabled()) {
                return node;
            }
            if (node.isFocused()) {
                AccessibilityNodeInfo f = node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f != null && f.isEditable()) {
                    return f;
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo r = findEditable(node.getChild(i), depth + 1);
                if (r != null) {
                    return r;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
