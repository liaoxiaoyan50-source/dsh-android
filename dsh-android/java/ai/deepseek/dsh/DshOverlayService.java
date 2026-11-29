package ai.deepseek.dsh;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 悬浮球 / 虚拟屏浮窗覆盖层（2026-10-15 新建）。
 *
 * <p>背景：本壳的 {@code setOverlayEnabled} 原先只写 SharedPreferences 然后
 * <b>硬编码 return false</b>（源码注释自己写着「D6: 悬浮球尚未实现」），
 * {@code setVdisplayFloatEnabled} 也只存了个偏好值——两者都没有任何浮窗。
 * 用户看到的现象就是「开关点了没反应」。
 *
 * <p>本服务补上真正的覆盖层：
 * <ul>
 *   <li>{@code TYPE_APPLICATION_OVERLAY} 窗口（需要 SYSTEM_ALERT_WINDOW 权限）；</li>
 *   <li>可拖拽的圆形悬浮球；</li>
 *   <li>点击后展开一个面板，显示虚拟屏状态并提供跳转。</li>
 * </ul>
 *
 * <p>设计纪律：
 * <ul>
 *   <li>没有权限时 {@link #canDraw} 返回 false，且 {@code setOverlayEnabled} 会如实
 *       回 false 并引导用户去授权——不假装已开启；</li>
 *   <li>服务实例不在场时 {@link #isShowing()} 为 false，让 {@code getOverlayEnabled}
 *       能如实回读（偏好 &amp;&amp; 权限 &amp;&amp; 实例在场）；</li>
 *   <li>只在本机 UI 上画一个球，不采集任何屏幕内容。</li>
 * </ul>
 */
public class DshOverlayService extends Service {

    /** 球径（官方 OverlayService.ballSizeDp = 34dp）。 */
    private static final int BALL_SIZE_DP = 34;
    /** 贴边最小边距（官方 BALL_EDGE_MARGIN_DP = 8）；haloSize = ballSize + 2×它。 */
    private static final int BALL_EDGE_MARGIN_DP = 8;

    /** 光环窗口（独立窗口，FLAG_NOT_TOUCHABLE）与其布局参数。 */
    private View haloView;
    private WindowManager.LayoutParams haloParams;

    /**
     * 进程级窗口清单：凡 {@code wm.addView} 成功的窗都登记在这里，
     * 任何摘窗路径都按清单兜底清一遍。
     *
     * <p>为什么要这个清单（2026-10-16 真机取证）：窗口句柄只由单个字段持有，
     * 一旦某条路径把字段<b>覆盖</b>（而不是先摘旧窗再赋值），上一个窗就再也没有
     * 引用能碰到它——{@code dumpsys window windows} 里出现过 3 个本应用 overlay 窗
     * （1 球 + <b>2 光环</b>），多出来的那个只能杀进程才能消掉，也就是用户报的
     * 「原地留了一个弄不掉」。清单是唯一不依赖单字段引用的收口点。
     */
    private static final java.util.List<View> ACTIVE_WINDOWS = new java.util.ArrayList<>();

    /**
     * 服务是否已销毁。{@code haloTick} 自我续期的唯一闸门（2026-10-16 审计发现）。
     *
     * <p>为什么不能只靠 {@code removeCallbacks}：{@code onDestroy()} 跑在主线程，
     * 而 {@code haloTick.run()} 也在主线程。若销毁发生在 tick 正执行的那一瞬，
     * {@code removeCallbacks} 只能摘掉**队列里**的那份，而 tick 结尾的无条件
     * {@code postDelayed(this, 3000)} 会立刻把新的排进去 ⇒ Runnable 永久复活，
     * 服务销毁后仍每 3 秒跑一次引擎探测，并一直持有 Service 实例不放。
     * 上游 OverlayService 没有这个轮询，因此不存在这个问题。
     */
    private volatile boolean destroyed = false;

    /** 任务面板（事件流 + 待处理 + 输入 + 停止）。 */
    private DshOverlayPanel panel;

    /** 汇报抽屉（独立顶层窗口，官方 OverlayReport 形态）。 */
    private DshOverlayReport report;
    private View reportView;

    /** 会话选择器窗口（独立顶层窗口，官方 pickerWindow 形态）。 */
    private View pickerView;

    /**
     * 悬浮球四态（照官方 OverlayHalo.kt 的 Halo 枚举，ARGB 字面量逐字节保留）。
     *
     * <p>⚠️ 官方源码里有一段警告值得照抄过来：这些字面量极易把 g/b 两个字节写反
     *（作者本轮 PENDING 实际踩到：205,235,190,60 的正确拆解是
     * a=CD r=EB <b>g=BE</b> <b>b=3C</b> → 0xCDEBBE3C，曾误写成 0xCDEBBC3C）。
     * 所以这里一律用十六进制字面量，不经过任何颜色换算函数。
     *
     * <p>fade 是同色相的次强档，用于把可见光晕撑宽（官方 setHaloColors 的四段 stop）。
     */
    enum Halo {
        IDLE(0x60FFFFFF, 0x3AFFFFFF),
        WORKING(0xAA5C84FF, 0x665C84FF),
        PENDING(0xCDEBBE3C, 0x7BEBBE3C),
        ERROR(0xA0E04848, 0x60E04848);

        final int color;
        final int fade;

        Halo(int color, int fade) {
            this.color = color;
            this.fade = fade;
        }
    }

    /** 当前态（由引擎状态派生；读不到时按 ERROR 处理，不冒充空闲）。 */
    private volatile Halo halo = Halo.IDLE;

    /**
     * 状态派生（照官方 deriveHalo 的判据顺序，逐条对齐）：
     * <pre>
     *   !engineRunning          -> ERROR
     *   pendingKind 非空        -> PENDING
     *   sessionBusy             -> WORKING
     *   else                    -> IDLE
     * </pre>
     * 官方那三个字段来自 OverlayService 的内部状态；本壳没有那条实时通道，
     * 因此这里用「能否读到引擎」作为 engineRunning 的判据，
     * 其余两态在拿不到实时数据时保持假（宁可显示 IDLE，不冒充"忙"或"待处理"）。
     */
    /** 引擎可达性的最近一次探测结果（后台线程写、主线程读）。 */
    private volatile boolean engineReachable = false;
    /** 是否已经探测过一次（未探测时不要把"未知"当成"不可达"而显示 ERROR）。 */
    private volatile boolean engineProbed = false;

    /**
     * 状态派生（照官方 deriveHalo 的判据顺序）。
     *
     * <p>⚠️ 2026-10-15 修正：本方法在<b>主线程</b>被调用（haloTick 跑在 main looper），
     * 而上一版直接在这里发 HTTP 探测引擎——Android 抛
     * {@code NetworkOnMainThreadException}，被 catch 吞掉后恒返回 ERROR，
     * 用户看到的就是「光晕一直是红的」。现在只读后台线程缓存的结果。
     */
    private Halo deriveHalo() {
        if (!engineProbed) {
            return halo;          // 还没探测过：保持当前态，不冒充 ERROR
        }
        return engineReachable ? Halo.IDLE : Halo.ERROR;
    }

    /**
     * 后台线程探测引擎可达性（唯一允许发 HTTP 的地方）。
     * 探测结果写入 {@link #engineReachable}，主线程只读。
     */
    private void probeEngineReachable() {
        final boolean[] result = new boolean[]{false};
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                java.net.HttpURLConnection c = null;
                try {
                    // ⚠️ 必须 Proxy.NO_PROXY（官方 #118）：URL.openConnection() 默认走
                    // 系统 HTTP 代理——WiFi 配了代理时，loopback 请求会被发去代理网关
                    // （它回不到 127.0.0.1）→ 探测超时 → 光晕在 IDLE/ERROR 间跳变，
                    // 而 WebView 和 curl 都绕过代理，形成"网页能开、App 却说引擎离线"的矛盾。
                    c = (java.net.HttpURLConnection)
                            new java.net.URL("http://127.0.0.1:3080/")
                                    .openConnection(java.net.Proxy.NO_PROXY);
                    c.setConnectTimeout(1000);
                    c.setReadTimeout(1000);
                    int code = c.getResponseCode();
                    // 401 也算可达（引擎在跑，只是需要 token）
                    result[0] = code > 0;
                } catch (Throwable ignored) {
                    result[0] = false;
                } finally {
                    if (c != null) {
                        try {
                            c.disconnect();
                        } catch (Throwable ignored) {
                        }
                    }
                    engineReachable = result[0];
                    engineProbed = true;
                }
            }
        }, "dsh-halo-probe");
        t.setDaemon(true);
        t.start();
    }


    public static final String ACTION_SHOW = "ai.deepseek.dsh.overlay.SHOW";
    public static final String ACTION_HIDE = "ai.deepseek.dsh.overlay.HIDE";

    private static volatile DshOverlayService INSTANCE;

    private WindowManager wm;
    private View ballView;
    private View panelView;
    private WindowManager.LayoutParams ballParams;
    private boolean panelShown = false;

    /** 服务实例是否在场（供 getOverlayEnabled 真值回读）。 */
    public static boolean isShowing() {
        return INSTANCE != null && INSTANCE.ballView != null;
    }

    /** 是否持有悬浮窗权限。 */
    public static boolean canDraw(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                return Settings.canDrawOverlays(ctx);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_HIDE.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            if (!canDraw(this)) {
                DshLog.line("[overlay] no SYSTEM_ALERT_WINDOW permission");
                stopSelf();
                return START_NOT_STICKY;
            }
            // 幂等守卫：本服务的生命周期由「开关」显式驱动，同一时刻只应有一套窗。
            // 判据从「只看球」放宽为「球 / 光环 / 面板任一在场」（2026-10-16）：
            // 只判球时，若球窗建失败而光环或面板已挂上，重复启动会再建一套 →
            // 旧的那套即刻沦为无人持有的孤儿窗（就是用户报的「原地留了一个」）。
            if (INSTANCE != null
                    && (INSTANCE.ballView != null
                            || INSTANCE.haloView != null
                            || INSTANCE.panel != null)) {
                return START_NOT_STICKY;
            }
            INSTANCE = this;
            // 任务面板：连引擎事件流（remote.mux）——这是"实时工具调用/待处理提醒"的数据源
            if (panel == null) {
                panel = new DshOverlayPanel(this);
                panel.start();
            }
            showBall();
            // 启动四态轮询（3 秒一次，与官方 OverlayService 的状态上报节奏同量级）
            haloHandler.removeCallbacks(haloTick);
            haloHandler.postDelayed(haloTick, 3000);
            DshLog.line("[overlay] floating ball shown");
        } catch (Throwable t) {
            DshLog.throwable("[overlay] start", t);
            stopSelf();
        }
        // ⚠️ 必须用 START_NOT_STICKY（2026-10-15 实测修正）。
        // 用 START_STICKY 时，系统会在服务被销毁后【用 null intent 自动重建】它，
        // 而 onStartCommand(null) 会再次走到 showBall() → 再被销毁 → 再重建：
        // 实测日志里出现 6 次「floating ball shown / service destroyed」交替，
        // 悬浮球因此闪烁。本服务的生命周期应由开关显式驱动，不交给系统重建。
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        // 先立闸门再摘回调：两步顺序不能反。若 tick 此刻正在主线程执行，
        // 只有 destroyed=true 能阻止它在 removeCallbacks 之后重新排队。
        destroyed = true;
        try {
            haloHandler.removeCallbacks(haloTick);
        } catch (Throwable ignored) {
        }
        try {
            closeReport();
            closePicker();
        } catch (Throwable ignored) {
        }
        try {
            if (panel != null) {
                panel.stop();
                panel = null;
            }
        } catch (Throwable ignored) {
        }
        // 窗口收口：照上游 OverlayService.kt:186-188 的三条 removeWindow（rootView / haloView /
        // panel.unitView）——本壳原先只摘 panel 与球，漏了光环，光环窗因此在服务销毁后
        // 继续留在屏上（用户报「原地留了一个弄不掉」，dumpsys 里 1 球 + 2 光环可证）。
        // 统一走 tearDownWindows()：先按字段摘，再按清单兜底。
        try {
            tearDownWindows();
        } catch (Throwable ignored) {
        }
        INSTANCE = null;
        DshLog.line("[overlay] service destroyed");
        super.onDestroy();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * 摘掉本服务挂过的全部窗口（幂等）。照上游 {@code removeWindow(v)} 的做法：
     * 逐个 try/catch，任何一个失败都不影响其余。
     *
     * <p>收口纪律（2026-10-16 真机取证后定）：<b>先按字段摘，再按 {@link #ACTIVE_WINDOWS} 清单兜底</b>。
     * 字段只记得住最后一次赋值的窗；清单记得住每一个曾成功 addView 的窗——两者缺一，
     * 就会出现「屏上还剩一个窗，任何代码路径都碰不到它」。
     */
    private void tearDownWindows() {
        // 判据与上游 hidePanel() 同源：`if (unit.parent != null) wm.removeView(unit)`。
        // 窗一旦摘掉 parent 即为 null，因此这里既幂等、也不会给同一个窗打两条日志。
        for (View v : new View[]{panelView, reportView, pickerView, ballView, haloView}) {
            removeWindow(v);
            ACTIVE_WINDOWS.remove(v);
        }
        if (wm != null) {
            for (View leftover : ACTIVE_WINDOWS) {
                if (removeWindow(leftover)) {
                    DshLog.line("[overlay] removed orphan window");
                }
            }
        }
        ACTIVE_WINDOWS.clear();
        panelView = null;
        reportView = null;
        pickerView = null;
        ballView = null;
        haloView = null;
        haloParams = null;
        panelShown = false;
    }

    /**
     * 摘一个窗（幂等）。@return 是否真的摘掉了（供「孤儿窗」日志判定，避免误报）。
     *
     * <p>照上游 {@code removeWindow(v: View?)}：内部 try/catch，任何失败都不外抛。
     */
    private boolean removeWindow(View v) {
        if (v == null || wm == null || v.getParent() == null) {
            return false;
        }
        try {
            wm.removeView(v);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 构造「球体 + 光晕」两层 drawable（照官方把 ring/glow 合成在同一个 background 的做法：
     * 不新增窗口，也就不会触碰 z 序与触摸语义）。
     *
     * @param h     当前四态。
     * @param ballPx 球直径（px）。
     * @param glowPx 光晕半径（px）。
     */
        /**
     * 光环 drawable = 两层合成（照官方 OverlayHalo.newHaloDrawable）：
     * <ul>
     *   <li>layer 0 = glow：径向渐变，透明 → 色 → fade → 透明；</li>
     *   <li>layer 1 = ring：<b>硬边</b> OVAL 描边（让光环有一圈清晰的边）。</li>
     * </ul>
     *
     * <p>⚠️ 与上一版的差别：上一版把<b>白色球体</b>也画进了这个 drawable——
     * 但官方球体在**另一个窗口**里（球窗 = 白底圆 + 鲸鱼），光环窗是独立的、
     * FLAG_NOT_TOUCHABLE 的纯光晕。把球画进来会导致光晕窗盖住球（官方真机踩过的
     * 「不是一圈氛围光而是整个球变红」那类问题）。
     *
     * @param h        当前四态。
     * @param sizePx   光环窗口边长（= 球径 + 2×8dp 边距）。
     */
    private android.graphics.drawable.Drawable haloBackground(Halo h, int sizePx) {
        final int transparent = 0x00000000;
        int glowRadius = dp(24);   // 官方 haloGlowPx = 24dp

        GradientDrawable glow = new GradientDrawable();
        glow.setShape(GradientDrawable.OVAL);
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow.setGradientRadius(glowRadius);
        glow.setGradientCenter(0.5f, 0.5f);
        if (Build.VERSION.SDK_INT >= 29) {
            // 官方口径：峰值内移到 0.45、0.74 过渡一段，可见环更宽更亮
            // （2026-09-10 用户反馈「光晕不够可见」的修法）
            glow.setColors(new int[]{transparent, h.color, h.fade, transparent},
                    new float[]{0f, 0.45f, 0.74f, 1f});
        } else {
            glow.setColors(new int[]{transparent, h.color, transparent});
        }

        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(transparent);
        ring.setStroke(dp(2), h.color);   // 同一次调用里用同一个 color（官方「同源」纪律）

        android.graphics.drawable.LayerDrawable layers =
                new android.graphics.drawable.LayerDrawable(
                        new android.graphics.drawable.Drawable[]{glow, ring});
        int inset = dp(6);
        layers.setLayerInset(1, inset, inset, inset, inset);
        layers.setBounds(0, 0, sizePx, sizePx);
        return layers;
    }


    /** 切换四态（重绘 background，不 remove/re-add 窗口——官方 F8 的 z 序硬约束）。 */
    

    /** 周期性刷新四态（官方由 OverlayService 内部状态驱动；本壳用轮询引擎可达性）。 */
    private final android.os.Handler haloHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable haloTick = new Runnable() {
        @Override
        public void run() {
            try {
                // 探测放到后台线程（主线程发 HTTP 会抛 NetworkOnMainThreadException）
                probeEngineReachable();
                setHalo(deriveHalo());
            } catch (Throwable ignored) {
            }
            // ⚠️ 必须带闸门：服务已销毁就绝不续期，否则会与 onDestroy 的
            // removeCallbacks 赛跑，把 Runnable 永久留在主线程队列里。
            if (!destroyed) {
                haloHandler.postDelayed(this, 3000);
            }
        }
    };

    /**
     * 构建球窗口 + 光环窗口（2026-10-15 改为对齐官方 OverlayService.buildRoot）。
     *
     * <p>⚠️ 与上一版的差别（用户指出"这不是上游的样子"，核对官方源码后确认属实）：
     * <ul>
     *   <li>球体：<b>白底圆 + 黑鲸鱼图标</b>（ic_launcher_foreground，内容撑球径 76%），
     *       不是蓝底 + 文字"DSH"；</li>
     *   <li>球径 <b>34dp</b>（官方 ballSizeDp），不是 44dp；</li>
     *   <li>光环是<b>独立窗口</b>（FLAG_NOT_TOUCHABLE，触摸穿透），
     *       尺寸 = 球径 + 2×8dp 边距，不是画在球背景里；</li>
     *   <li>初始位置：<b>右上角贴边</b>（右缘留 12dp），y = 屏高/3。</li>
     * </ul>
     *
     * <p>官方还有一条真机实测的 z 序教训，这里照做：
     * <b>光环窗必须先于球窗 addView</b>——同 TYPE_APPLICATION_OVERLAY 窗口按添加顺序叠放，
     * 后加者在上；旧顺序会让辉光整窗盖住球面（表现为"不是一圈氛围光而是整个球变红"）。
     */
    private void showBall() {
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);

        // 幂等守卫（2026-10-16 真机取证补）。上游 buildRoot() 只在 onCreate() 里被调用一次
        // （OverlayService.kt:171），而本壳的 showBall() 挂在 onStartCommand 上、可被反复进入。
        // 没有这道守卫时，第二次进入会直接覆盖 ballView/haloView 字段 → 旧窗再无人持有
        // → dumpsys 里出现「1 球 + 2 光环」，多出来的光环只能杀进程才能消掉。
        // 先按清单把旧窗摘干净，再建新的；这样即使真被重入，屏上也只可能有一套窗。
        if (ballView != null || haloView != null || !ACTIVE_WINDOWS.isEmpty()) {
            DshLog.line("[overlay] showBall reentrant -> tearing down existing windows");
            tearDownWindows();
        }

        final int ballSize = dp(BALL_SIZE_DP);
        final int edgeMargin = dp(BALL_EDGE_MARGIN_DP);
        final int haloSize = ballSize + 2 * edgeMargin;

        // ── 球体：白底圆 + 黑鲸鱼（官方 buildRoot 同款：裁剪 bbox x[102..328] y[130..300]，撑 76%）──
        android.widget.LinearLayout ball = new android.widget.LinearLayout(this);
        ball.setOrientation(android.widget.LinearLayout.VERTICAL);
        ball.setGravity(Gravity.CENTER);
        GradientDrawable ballBg = new GradientDrawable();
        ballBg.setShape(GradientDrawable.OVAL);
        ballBg.setColor(Color.WHITE);
        ball.setBackground(ballBg);

        android.widget.ImageView whale = new android.widget.ImageView(this);
        try {
            whale.setImageDrawable(getResources().getDrawable(
                    getResources().getIdentifier("ic_launcher_foreground", "mipmap", getPackageName()), null));
        } catch (Throwable t) {
            DshLog.throwable("[overlay] whale icon", t);
        }
        whale.setScaleType(android.widget.ImageView.ScaleType.MATRIX);
        int dstW = Math.round(ballSize * 0.76f);
        int dstH = Math.round(dstW * 171f / 227f);
        ball.addView(whale, new android.widget.LinearLayout.LayoutParams(dstW, dstH));
        // 内容 bbox (102,130)-(328,300)，源宽 227 / 高 171，等比缩放后居中
        final float srcW = 227f, srcH = 171f;
        float scale = Math.min(dstW / srcW, dstH / srcH);
        float dx = (dstW - srcW * scale) / 2f - 102f * scale;
        float dy = (dstH - srcH * scale) / 2f - 130f * scale;
        android.graphics.Matrix mtx = new android.graphics.Matrix();
        mtx.setScale(scale, scale);
        mtx.postTranslate(dx, dy);
        whale.setImageMatrix(mtx);

        FrameLayout root = new FrameLayout(this);
        root.addView(ball, new FrameLayout.LayoutParams(ballSize, ballSize));
        ballView = root;

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        ballParams = new WindowManager.LayoutParams(
                ballSize, ballSize, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        ballParams.gravity = Gravity.TOP | Gravity.START;
        ballParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        // 初始位置：右上角贴边（右缘留 12dp），纵向 1/3 处（官方同款）
        ballParams.x = Math.max(0, getResources().getDisplayMetrics().widthPixels
                - ballSize - dp(12));
        ballParams.y = getResources().getDisplayMetrics().heightPixels / 3;

        // ── 光环：独立窗口，FLAG_NOT_TOUCHABLE（触摸穿透，不吞手势）──
        halo = deriveHalo();
        View haloWindow = new View(this);   // ⚠️ 勿命名为 haloView：那会遮蔽字段（旧 bug 的成因之一）
        haloWindow.setBackground(haloBackground(halo, haloSize));
        haloParams = new WindowManager.LayoutParams(
                haloSize, haloSize, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        haloParams.gravity = Gravity.TOP | Gravity.START;
        haloParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        // 中心对齐球窗中心：halo.x = ball.x + ball/2 - halo/2
        haloParams.x = ballParams.x + ballSize / 2 - haloSize / 2;
        haloParams.y = ballParams.y + ballSize / 2 - haloSize / 2;

        // z 序：光环先加（后加者在上，反过来会盖住球面）
        try {
            wm.addView(haloWindow, haloParams);
            haloView = haloWindow;
            ACTIVE_WINDOWS.add(haloWindow);
        } catch (Throwable t) {
            DshLog.throwable("[overlay] addView halo", t);
            haloView = null;
        }
        try {
            wm.addView(ballView, ballParams);
            ACTIVE_WINDOWS.add(ballView);
        } catch (Throwable t) {
            DshLog.throwable("[overlay] addView ball", t);
            ballView = null;
            throw new RuntimeException(t);
        }

        installBallTouch(ball);
    }

    /** 拖动球：同时同步光环窗口位置（官方 syncHalo），并做四向钳制。 */
    private void installBallTouch(View ball) {
        final float[] down = new float[2];
        final int[] start = new int[2];
        final boolean[] moved = new boolean[1];
        ball.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        down[0] = e.getRawX();
                        down[1] = e.getRawY();
                        start[0] = ballParams.x;
                        start[1] = ballParams.y;
                        moved[0] = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (e.getRawX() - down[0]);
                        int dy = (int) (e.getRawY() - down[1]);
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) {
                            moved[0] = true;
                        }
                        // 四向钳制：距屏四边恒留 BALL_EDGE_MARGIN_DP（官方 clampBallPos）
                        int maxX = getResources().getDisplayMetrics().widthPixels
                                - dp(BALL_SIZE_DP) - dp(BALL_EDGE_MARGIN_DP);
                        int maxY = getResources().getDisplayMetrics().heightPixels
                                - dp(BALL_SIZE_DP) - dp(BALL_EDGE_MARGIN_DP);
                        ballParams.x = Math.max(dp(BALL_EDGE_MARGIN_DP), Math.min(start[0] + dx, Math.max(0, maxX)));
                        ballParams.y = Math.max(dp(BALL_EDGE_MARGIN_DP), Math.min(start[1] + dy, Math.max(0, maxY)));
                        try {
                            wm.updateViewLayout(ballView, ballParams);
                            syncHalo();
                        } catch (Throwable ignored) {
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!moved[0]) {
                            togglePanel();
                        }
                        return true;
                }
                return false;
            }
        });
    }

    /**
     * 打开/关闭汇报抽屉（照官方 OverlayReport：独立顶层窗口，不复用 unit 面板）。
     * <p>官方理由是锚定关系不同：unit 贴球定位且承载输入框与 IME，
     * 而抽屉是「底部抽屉」语义、需要可约束高度。
     */
    private void toggleReport() {
        try {
            if (reportView != null) {
                closeReport();
                return;
            }
            if (report == null) {
                report = new DshOverlayReport(this, new DshOverlayReport.Fetcher() {
                    @Override
                    public void fetchSessionList(DshOverlayReport.Callback cb) {
                        // 复用面板的 RPC 通道（同一条 cookie 与 postRpc）
                        panel.fetchSessionListForReport("", cb);
                    }
                });
            }
            report.setActiveSessionId(panel.currentSessionId());
            report.setOnClose(new Runnable() {
                @Override
                public void run() {
                    closeReport();
                }
            });
            View content = report.build();

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    Math.min(getResources().getDisplayMetrics().widthPixels - dp(24), dp(360)),
                    WindowManager.LayoutParams.WRAP_CONTENT, type,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,   // 可聚焦（抽屉内可滚动）
                    PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            p.y = dp(24);
            wm.addView(content, p);
            reportView = content;
            ACTIVE_WINDOWS.add(content);
            DshLog.line("[overlay] report drawer shown");
        } catch (Throwable t) {
            DshLog.throwable("[overlay] toggleReport", t);
        }
    }

    /**
     * 打开/关闭会话选择器窗口（照官方 OverlayPanel.togglePickerWindow）。
     * <p>官方理由：选择器做成独立顶层 overlay 窗口，而不是 Spinner 的子窗口——
     * 后者的几何受父 frame 支配，列表会被面板裁切。
     */
    private void togglePicker() {
        try {
            if (pickerView != null) {
                closePicker();
                return;
            }
            View content = panel.buildPickerList();
            if (content == null) {
                return;
            }
            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    Math.min(getResources().getDisplayMetrics().widthPixels - dp(24), dp(320)),
                    WindowManager.LayoutParams.WRAP_CONTENT, type,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,  // 点窗外即关（官方三条关闭路之一）
                    PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            p.y = dp(160);
            wm.addView(content, p);
            pickerView = content;
            ACTIVE_WINDOWS.add(content);
            DshLog.line("[overlay] picker shown");
        } catch (Throwable t) {
            DshLog.throwable("[overlay] togglePicker", t);
        }
    }

    /** 关闭会话选择器（幂等：重复调用不重复打日志）。 */
    private void closePicker() {
        if (pickerView == null) {
            return;   // 幂等：避免重复关闭日志
        }
        try {
            wm.removeView(pickerView);
        } catch (Throwable ignored) {
        }
        ACTIVE_WINDOWS.remove(pickerView);   // 已摘掉的窗不该再留在兜底清单里
        pickerView = null;
        DshLog.line("[overlay] picker closed");
    }

    /** 关闭抽屉（官方三条关闭路之一：显式关闭 / 面板收起联动 / onDestroy 收口）。 */
    private void closeReport() {
        // 幂等：抽屉可由「✕」「面板收起联动」「onDestroy」三处触发，
        // 重复调用不应重复打日志（实测日志里出现过连续两条 closed）。
        if (reportView == null) {
            return;
        }
        try {
            wm.removeView(reportView);
        } catch (Throwable ignored) {
        }
        ACTIVE_WINDOWS.remove(reportView);   // 已摘掉的窗不该再留在兜底清单里
        reportView = null;
        DshLog.line("[overlay] report drawer closed");
    }

    /** 光环窗与球窗中心同步（官方 syncHalo：只 updateViewLayout，不改 z 序）。 */
    private void syncHalo() {
        try {
            if (haloView == null || haloParams == null || ballParams == null) {
                return;
            }
            int ballSize = dp(BALL_SIZE_DP);
            int haloSize = ballSize + 2 * dp(BALL_EDGE_MARGIN_DP);
            haloParams.x = ballParams.x + ballSize / 2 - haloSize / 2;
            haloParams.y = ballParams.y + ballSize / 2 - haloSize / 2;
            wm.updateViewLayout(haloView, haloParams);
        } catch (Throwable ignored) {
        }
    }

    /** 切换四态（官方 F8：只换 drawable / updateViewLayout，不 remove-re-add）。 */
    private void setHalo(Halo next) {
        try {
            if (next == null || next == halo || haloView == null) {
                return;
            }
            halo = next;
            haloView.setBackground(haloBackground(next,
                    dp(BALL_SIZE_DP) + 2 * dp(BALL_EDGE_MARGIN_DP)));
            DshLog.line("[overlay] halo -> " + next.name());
        } catch (Throwable t) {
            DshLog.throwable("[overlay] setHalo", t);
        }
    }


    /**
     * 展开/收起任务面板（2026-10-15 改为真实面板）。
     *
     * <p>上一版这里只是个显示"虚拟屏状态"的小面板——而官方悬浮球点开是
     * <b>任务面板</b>：实时工具调用、待处理提问/审批、输入回复、一键停止。
     * 数据源是 {@link DshOverlayPanel}（连引擎 remote.mux 事件流）。
     */
    private void togglePanel() {
        try {
            if (panelShown) {
                if (panelView != null) {
                    wm.removeView(panelView);
                    ACTIVE_WINDOWS.remove(panelView);
                }
                panelView = null;
                panelShown = false;
                // 面板收起时联动收口子窗口（官方纪律：防「面板视图缺失但子窗口仍在屏上」的残窗）
                closeReport();
                closePicker();
                return;
            }
            if (panel == null) {
                panel = new DshOverlayPanel(this);
                panel.start();
            }
            // 面板上的 ✕ 收起（官方同款入口）
            panel.setOnCollapse(new Runnable() {
                @Override
                public void run() {
                    togglePanel();
                }
            });
            // 「查看汇报」→ 打开独立抽屉窗口
            panel.setOnShowReport(new Runnable() {
                @Override
                public void run() {
                    toggleReport();
                }
            });
            // 会话行 → 打开独立选择器窗口（官方 pickerWindow：Spinner 子窗口会被面板裁切）
            panel.setOnShowPicker(new Runnable() {
                @Override
                public void run() {
                    togglePicker();
                }
            });
            panel.setOnPickerClose(new Runnable() {
                @Override
                public void run() {
                    closePicker();
                }
            });
            panel.setOnPickerRefresh(new Runnable() {
                @Override
                public void run() {
                    closePicker();
                }
            });
            View content = panel.view();

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            // ⚠️ 面板窗口**不能**带 FLAG_NOT_FOCUSABLE（2026-10-15 修）：
            // 该 flag 的语义是"窗口不接受输入焦点"，而面板里有 EditText——
            // 带上它输入框永远拿不到焦点，点输入框不弹键盘（用户实测反馈）。
            // 官方口径（OverlayService.showPanel 注释）：
            //   · 球窗口恒 NOT_FOCUSABLE（不抢焦点）；
            //   · 面板窗口只有 NOT_TOUCH_MODAL（矩形外触摸穿透）+ 可聚焦（才能弹输入法）；
            //   · 键盘顶起用系统原生 SOFT_INPUT_ADJUST_PAN。
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    dp(300), WindowManager.LayoutParams.WRAP_CONTENT, type,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.START;
            p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
            // 刻意【不加】FLAG_ALT_FOCUSABLE_IM：该 flag 的语义是"备选焦点窗口"，
            // 会阻止输入法把本窗口当作目标 → 反而弹不出键盘。
            // 官方 showPanel 只给 FLAG_NOT_TOUCH_MODAL 一个 flag，此处照做。
            // 贴右边缘、位于球下方（球初值在右上角）
            p.x = Math.max(0, getResources().getDisplayMetrics().widthPixels - dp(300) - dp(12));
            p.y = ballParams != null ? (ballParams.y + dp(BALL_SIZE_DP) + dp(10)) : dp(200);

            wm.addView(content, p);
            panelView = content;
            ACTIVE_WINDOWS.add(content);
            panelShown = true;
            DshLog.line("[overlay] panel shown");
        } catch (Throwable t) {
            DshLog.throwable("[overlay] togglePanel", t);
        }
    }


    /** 一行虚拟屏状态（读 3070 的真实状态；读不到就如实说）。 */
    private String vdisplaySummary() {
        try {
            java.net.URL u = new java.net.URL("http://127.0.0.1:3070/api/status");
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) u.openConnection(java.net.Proxy.NO_PROXY);
            c.setConnectTimeout(600);
            c.setReadTimeout(600);
            if (c.getResponseCode() == 200) {
                java.io.InputStream in = c.getInputStream();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[2048];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                in.close();
                org.json.JSONObject o = new org.json.JSONObject(new String(bos.toByteArray(), "UTF-8"));
                String st = o.optString("status", "?");
                int id = o.optInt("display_id", -1);
                return "虚拟屏: " + st + (id >= 0 ? " (Display " + id + ")" : "");
            }
        } catch (Throwable ignored) {
        }
        return "虚拟屏: 服务未响应";
    }
}
