package ai.deepseek.dsh;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;

/**
 * 虚拟屏只读浮窗（2026-10-15，照官方 VdisplayFloat.kt 的语义实现）。
 *
 * <p><b>它与悬浮球（{@link DshOverlayService}）是两个不同的东西</b>——上游注释里
 * 明确写过「与『手机控制』页的『虚拟屏浮窗』不是同一个东西」：
 *
 * <table border="1">
 *   <tr><th></th><th>悬浮球 OverlayService</th><th>虚拟屏浮窗 VdisplayFloat</th></tr>
 *   <tr><td>内容</td><td>任务面板入口（状态 + 一键停止）</td><td><b>虚拟屏画面小窗</b></td></tr>
 *   <tr><td>触发</td><td>任意界面常驻</td><td><b>仅应用退到后台时</b>出现，回前台立即隐藏</td></tr>
 *   <tr><td>交互</td><td>点击展开面板</td><td>只读：拖动 / 收起 / 点按恢复，<b>不做触控注入</b></td></tr>
 *   <tr><td>默认尺寸</td><td>44dp 圆球</td><td><b>屏幕短边 30%</b>，上限 50%，保持宽高比</td></tr>
 * </table>
 *
 * <p>上游用 SurfaceView 直投虚拟屏 Surface；本机的虚拟屏由 agent_mobile_use 模块的
 * vd_server 独立进程持有，画面以 JPEG 帧落在 {@code /data/local/tmp/vd_latest.jpg}
 * （本壳是 root/chroot 模式，可直接读）。因此这里用 ImageView 轮询该帧来呈现画面，
 * 语义仍是「只读小窗」。
 *
 * <p>纪律（照官方）：
 * <ul>
 *   <li>只读——窗口只接收自身手势，不向虚拟屏注入任何触控；</li>
 *   <li>收起（叉 / 内滑）只变小把手，<b>绝不销毁虚拟屏</b>（销毁会打断正在进行的操作）；</li>
 *   <li>权限缺失 / 开关关闭 / 无虚拟屏：fail-closed 返回 false，不抛错、不假装显示。</li>
 * </ul>
 */
public class DshVdisplayFloat extends Service {

    public static final String ACTION_SHOW = "ai.deepseek.dsh.vfloat.SHOW";
    public static final String ACTION_HIDE = "ai.deepseek.dsh.vfloat.HIDE";

    /** 官方常量（VdisplayFloat.kt companion object）。 */
    private static final float MIN_RATIO = 0.30f;
    private static final float MAX_RATIO = 0.50f;
    private static final int CLOSE_SIZE_DP = 34;
    private static final int GRIP_SIZE_DP = 30;
    private static final int HANDLE_WIDTH_DP = 22;
    private static final int HANDLE_HEIGHT_DP = 64;
    private static final int COLLAPSE_SWIPE_DP = 28;
    private static final int SURFACE_COLOR = 0x66202024;
    private static final int HANDLE_COLOR = 0xCC202024;
    private static final int GRIP_COLOR = 0x59FFFFFF;

    /** 虚拟屏帧文件（vd_server 持续覆写）。 */
    private static final String FRAME_PATH = "/data/local/tmp/vd_latest.jpg";

    private static volatile DshVdisplayFloat INSTANCE;

    /**
     * 本进程挂过的<b>全部</b> overlay 窗口。
     *
     * <p>为什么需要它：{@code container} 字段只持有最后一个窗。任何一次误重入
     *（实测就发生过：收起 → 恢复 → 又建一个）都会让前一个窗失去唯一引用，
     * 而窗口本身仍挂在 WindowManager 上 —— 成为孤儿窗，代码再也够不着它，
     * 用户只能杀进程（现象：「原地留了一个弄不掉」）。
     * 本清单是进程级（static）的兜底：任何一个服务实例摘窗时都按清单逐个摘，
     * 即使 container 被覆盖、即使服务实例换了一个，也清得干净。
     */
    private static final java.util.List<View> ACTIVE_WINDOWS =
            new java.util.concurrent.CopyOnWriteArrayList<View>();

    private WindowManager wm;
    private FrameLayout container;
    private ImageView surfaceView;
    private View grip;
    private TextView closeView;
    private WindowManager.LayoutParams params;
    /** 「叉」的独立窗口参数（上游 closeParams；它不是 container 的子 View）。 */
    private WindowManager.LayoutParams closeParams;
    private boolean collapsed = false;
    /** 「叉」是否可见（上游 closeVisible）。 */
    private boolean closeVisible = false;
    /** 收起前的窗口尺寸（上游 restoredWidth/Height），恢复时原样还原。 */
    private int restoredWidth = 0;
    private int restoredHeight = 0;
    /** 收起时贴的是哪一边（上游 edge），恢复时据此回贴。 */
    private int edge = Gravity.RIGHT;
    /** 当前挂在 ImageView 上的那一帧，换帧时回收上一张（否则 700ms 一张会 OOM）。 */
    private Bitmap pendingFrame;
    private float aspect = 2780f / 1264f;   // height / width，缩放时保持

    /** 正在后台探测/建窗（防重入；探测含唤醒，可能耗时，绝不能压在主线程）。 */
    private volatile boolean showing = false;

    /**
     * 显示代次。{@link #hide()} 会自增，使在途的探测回调作废。
     *
     * <p>为什么需要：{@code showAsync()} 的探测在后台线程（最坏 ~3.6s），
     * 若用户在这期间回前台触发 {@code requestHide()}，旧的探测回调落地时
     * INSTANCE 并不为 null（只是摘了窗），就会把浮窗又建回来——「回前台后浮窗还在」。
     */
    private volatile int showGen = 0;

    private final Handler ticker = new Handler(Looper.getMainLooper());
    /** 上一帧还在解码时不再派新线程：解码慢于 700ms 时否则会堆线程。 */
    private volatile boolean frameBusy = false;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            // refreshFrame 会读文件+解码位图；放到后台线程避免卡主线程
            if (!frameBusy && !collapsed && surfaceView != null) {
                frameBusy = true;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            refreshFrame();
                        } finally {
                            frameBusy = false;
                        }
                    }
                }, "dsh-vfloat-frame");
                t.setDaemon(true);
                t.start();
            }
            ticker.postDelayed(this, 700);
        }
    };

    public static boolean isShowing() {
        return INSTANCE != null && INSTANCE.container != null;
    }

    /**
     * 请求显示（供 {@code MainActivity.onStop} 使用）。
     *
     * <p>优先直接在活实例上操作——服务已跑起来时这就只是一次内存调用，
     * 完全绕开 Android 8+ 的「后台不许 startService」限制（上游也是直接调对象方法，
     * 而不是发 Intent，本方法是同一思路的等价物）。
     * 服务还没起来时才退回 startService，并把 {@code IllegalStateException} 记下来。
     */
    public static void requestShow(Context ctx) {
        DshVdisplayFloat live = INSTANCE;
        if (live != null) {
            live.showAsync();
            return;
        }
        Intent i = new Intent(ctx, DshVdisplayFloat.class);
        i.setAction(ACTION_SHOW);
        try {
            ctx.startService(i);
        } catch (Throwable t) {
            DshLog.line("[vfloat] requestShow startService refused: " + t);
        }
    }

    /** 请求隐藏（供 {@code MainActivity.onStart} 使用）。同上：有活实例就直接摘窗。 */
    public static void requestHide(Context ctx) {
        DshVdisplayFloat live = INSTANCE;
        if (live != null) {
            live.hide();
            live.stopSelf();
            return;
        }
        Intent i = new Intent(ctx, DshVdisplayFloat.class);
        i.setAction(ACTION_HIDE);
        try {
            ctx.startService(i);
        } catch (Throwable t) {
            DshLog.line("[vfloat] requestHide startService refused: " + t);
        }
    }

    public static boolean canDraw(Context ctx) {
        try {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 开关是否仍打开。等价上游 {@code VdisplayPrefs.floatEnabled(activity)}。
     *
     * <p>上游 {@code show()} 每次进来都重查这一项，本壳原先只在 {@code setVdisplayFloatEnabled}
     * 里读过一次；补上它之后，「开关已关」就能在任何一条迟到路径上把窗挡住。
     * prefs 名与 {@link DshBridge} 保持一致（{@code dsh-shell} / {@code vdisplayFloat}）。
     */
    private static boolean floatEnabled(Context ctx) {
        try {
            return ctx.getSharedPreferences("dsh-shell", Context.MODE_PRIVATE)
                    .getBoolean("vdisplayFloat", false);
        } catch (Throwable t) {
            return false;   // fail-closed：读不到偏好就当没开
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
                DshLog.line("[vfloat] no overlay permission -> fail-closed");
                stopSelf();
                return START_NOT_STICKY;
            }
            if (INSTANCE != null && INSTANCE.container != null) {
                return START_NOT_STICKY;   // 幂等
            }
            INSTANCE = this;
            showAsync();
        } catch (Throwable t) {
            DshLog.throwable("[vfloat] start", t);
            stopSelf();
        }
        // 同悬浮球：不用 START_STICKY（会被系统以 null intent 重建，造成闪烁循环）
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        ticker.removeCallbacks(tick);
        try {
            hide();
        } catch (Throwable ignored) {
        }
        INSTANCE = null;
        DshLog.line("[vfloat] destroyed");
        super.onDestroy();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * 显示浮窗（照官方 show() 的 fail-closed 顺序）：
     * 开关已开 → 有悬浮窗权限 → 能拿到虚拟屏尺寸，任一不满足返回 false。
     */
    private void showAsync() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ticker.post(new Runnable() {
                @Override
                public void run() {
                    showAsync();
                }
            });
            return;
        }
        // ── 上游 show() 的第一道门槛 ──────────────────────────────────────────
        // VdisplayFloat.kt:77  if (!VdisplayPrefs.floatEnabled(activity)) return false
        //
        // 上游每一次 show() 都重查开关，靠这一行保证「开关关了就不会有窗」。
        // 本壳少了它就会出现一条竞态旁路：开关已经关掉、但 ACTION_SHOW 的
        // Intent 已在途（或 onStop 与开关点击交错），showAsync 仍会照建不误 ——
        // 用户看到的就是「明明关了，浮窗又冒出来」。所以这里必须与上游同序：
        // 先查开关，再谈幂等，最后才探测虚拟屏。
        if (!floatEnabled(this)) {
            showing = false;
            DshLog.line("[vfloat] show() returned false (float disabled by preference)");
            hide();            // 同步摘窗，不等 onDestroy：开关关了就必须当场没有窗
            ticker.post(new Runnable() {
                @Override
                public void run() {
                    stopSelf();
                }
            });
            return;
        }
        // ── 上游 show() 的幂等分支 ────────────────────────────────────────────
        // val existing = container
        // if (existing != null) { if (collapsed) expand() else attachSurface(); return true }
        //
        // 少了这一层就会挂出第二个真窗：container 字段只持有最后一次建的那个，
        // 前一个再没有任何人持有它 —— 成为孤儿窗，任何代码都摘不掉，只能杀进程。
        // 实测复现：collapsed → expanded → 又一条 "vdisplay float shown"，
        // 屏幕上两个浮窗，而 destroyed 只摘得掉最后一个。
        if (container != null) {
            if (collapsed) {
                expand();
            } else {
                startTick();   // 等价上游 attachSurface()：恢复取帧
            }
            DshLog.line("[vfloat] show() reentrant -> existing window reused");
            return;
        }
        if (showing) {
            return;
        }
        showing = true;
        final int gen = ++showGen;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                // 官方：val size = VdisplayController.activeSize() ?: return false
                // 探测（含必要时唤醒虚拟屏）必须离开主线程：POST /api/start + 两次
                // /api/status 最坏可到 ~3.6s，压在主线程就是一次 ANR。
                int[] size = vdisplaySize();
                if (size == null) {
                    showing = false;
                    DshLog.line("[vfloat] show() returned false (no vdisplay?)");
                    ticker.post(new Runnable() {
                        @Override
                        public void run() {
                            stopSelf();
                        }
                    });
                    return;
                }
                final int[] boxed = size;
                ticker.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != showGen || INSTANCE == null) {
                            return;   // 期间已被 hide 掉（代次已变），不要自作主张建回来
                        }
                        showing = false;
                        // 双保险：探测在后台跑，落地时可能已有窗（另一条路径先建好了）
                        if (container != null) {
                            DshLog.line("[vfloat] show() reentrant at commit -> skipped");
                            startTick();
                            return;
                        }
                        if (!buildWindow(boxed)) {
                            stopSelf();
                            return;
                        }
                        DshLog.line("[vfloat] vdisplay float shown");
                    }
                });
            }
        }, "dsh-vfloat-show");
        t.setDaemon(true);
        t.start();
    }

    /** 在主线程建窗（尺寸已由 {@link #showAsync()} 探测好）。 */
    private boolean buildWindow(int[] size) {
        try {
            aspect = (float) size[1] / (float) size[0];

            wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int screenH = getResources().getDisplayMetrics().heightPixels;
            int shortSide = Math.min(screenW, screenH);
            // 官方：宽 = 短边 30%，下限 dp(120)；高 = 宽 × 宽高比，下限 dp(160)
            int width = Math.max(Math.round(shortSide * MIN_RATIO), dp(120));
            int height = Math.max(Math.round(width * aspect), dp(160));

            FrameLayout built = new FrameLayout(this);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(SURFACE_COLOR);
            bg.setCornerRadius(dp(10));
            built.setBackground(bg);

            ImageView surface = new ImageView(this);
            surface.setScaleType(ImageView.ScaleType.FIT_CENTER);
            built.addView(surface, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

            // 拖动/缩放把手：官方 grip 30×30dp 半透明白，固定右下角（可按住缩放）
            View gripView = new View(this);
            GradientDrawable gb = new GradientDrawable();
            gb.setColor(GRIP_COLOR);
            gb.setCornerRadius(dp(6));
            gripView.setBackground(gb);
            FrameLayout.LayoutParams gp = new FrameLayout.LayoutParams(dp(GRIP_SIZE_DP), dp(GRIP_SIZE_DP));
            gp.gravity = Gravity.BOTTOM | Gravity.END;
            gp.rightMargin = dp(4);
            gp.bottomMargin = dp(4);
            built.addView(gripView, gp);

            // 「叉」不在这里建：上游 buildViews() 里没有它，是 showClose() 点按时
            // 才作为独立 overlay 窗口临时挂上去的（见本类 showClose()）。

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    width, height, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.START;
            // 官方：贴右上角，右侧留 12dp，距顶 96dp
            p.x = Math.max(screenW - width - dp(12), 0);
            p.y = dp(96);

            // 字段先就位，装好手势再 addView
            container = built;
            surfaceView = surface;
            grip = gripView;
            params = p;
            installGestures();

            // 官方：addView 成功之后才认窗；失败要把状态清干净（否则「假已显示」）
            try {
                wm.addView(built, p);
            } catch (Throwable t) {
                DshLog.throwable("[vfloat] addView", t);
                container = null;
                surfaceView = null;
                grip = null;
                params = null;
                return false;
            }
            ACTIVE_WINDOWS.add(built);   // 进清单：任何路径摘窗都能兜到它

            startTick();
            return true;
        } catch (Throwable t) {
            DshLog.throwable("[vfloat] show", t);
            return false;
        }
    }

    /** 开始取帧（幂等）。等价上游 attachSurface()：把画面接回来。 */
    private void startTick() {
        // tick 自己会续期（run() 末尾 postDelayed(this, 700)），所以这里只排一次；
        // 若这里再补一条 postDelayed，就会分裂成两条取帧链，白读一倍文件。
        ticker.removeCallbacks(tick);
        ticker.post(tick);
    }

    private void hide() {
        showGen++;          // 作废在途的 showAsync 回调
        showing = false;
        hideClose();
        try {
            if (container != null && wm != null) {
                wm.removeView(container);
            }
        } catch (Throwable ignored) {
        }
        // 兜底：按进程级清单把挂过的窗全部摘掉。正常情况下清单里只有 container
        // 一个（摘完即空）；一旦曾经发生过误重入，这里就把那个孤儿窗一起清掉——
        // 这正是「原地留了一个弄不掉」那个 bug 的根治点。
        if (wm != null) {
            for (View leftover : ACTIVE_WINDOWS) {
                try {
                    wm.removeView(leftover);
                    DshLog.line("[vfloat] removed orphan window");
                } catch (Throwable ignored) {
                }
            }
        }
        ACTIVE_WINDOWS.clear();
        container = null;
        surfaceView = null;
        grip = null;
        params = null;
        if (pendingFrame != null && !pendingFrame.isRecycled()) {
            pendingFrame.recycle();
        }
        pendingFrame = null;
        collapsed = false;   // 上游 hide()：形态复位，否则下次 show 一进来就被当成收起态
    }

    /**
     * 手势（照官方 onFrameTouch / onGripTouch 逐行对齐）。
     *
     * <p>上游与网传「拖一下就往边上收」不同：只有<b>已经贴边</b>、再朝边框方向
     * 滑过 {@code COLLAPSE_SWIPE_DP} 才收起；普通拖动只是移动，并且四边夹紧，
     * 拖不出屏幕。点按（没有拖动过）切换「叉」的显隐。
     */
    private void installGestures() {
        final int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        final float[] down = new float[2];   // 上游 downRawX / downRawY
        final int[] start = new int[2];      // 上游 downX / downY
        final boolean[] dragging = new boolean[1];

        container.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                // 官方 onFrameTouch 开头：收起态整个窗就是把手，抬手即恢复
                if (collapsed) {
                    if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                        expand();
                    }
                    return true;
                }
                if (params == null) {
                    return false;
                }
                int screenW = getResources().getDisplayMetrics().widthPixels;
                int screenH = getResources().getDisplayMetrics().heightPixels;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        down[0] = e.getRawX();
                        down[1] = e.getRawY();
                        start[0] = params.x;
                        start[1] = params.y;
                        dragging[0] = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - down[0];
                        float dy = e.getRawY() - down[1];
                        if (!dragging[0] && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                            dragging[0] = true;
                        }
                        if (!dragging[0]) {
                            return true;
                        }
                        // 贴边后再向边框方向滑一下 = 收起（把手保留）
                        if (params.x <= 0 && dx < -dp(COLLAPSE_SWIPE_DP)) {
                            collapse();
                            return true;
                        }
                        if (params.x + params.width >= screenW && dx > dp(COLLAPSE_SWIPE_DP)) {
                            collapse();
                            return true;
                        }
                        params.x = clamp(Math.round(start[0] + dx), 0,
                                Math.max(screenW - params.width, 0));
                        params.y = clamp(Math.round(start[1] + dy), 0,
                                Math.max(screenH - params.height, 0));
                        try {
                            wm.updateViewLayout(v, params);
                        } catch (Throwable ignored) {
                        }
                        if (closeVisible) {
                            positionClose();
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!dragging[0]) {
                            toggleClose();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        // grip：按住缩放（宽高比恒定，宽夹在短边的 30%~50%）
        grip.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (params == null) {
                    return false;
                }
                int screenW = getResources().getDisplayMetrics().widthPixels;
                int screenH = getResources().getDisplayMetrics().heightPixels;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        down[0] = e.getRawX();
                        down[1] = e.getRawY();
                        start[0] = params.width;
                        start[1] = params.height;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dw = e.getRawX() - down[0];
                        float dh = e.getRawY() - down[1];
                        int shortSide = Math.min(screenW, screenH);
                        int minWidth = Math.round(shortSide * MIN_RATIO);
                        int maxWidth = Math.round(shortSide * MAX_RATIO);
                        int byWidth = start[0] + Math.round(dw);
                        int byHeight = Math.round((start[1] + Math.round(dh)) / aspect);
                        int target = Math.abs(dw) >= Math.abs(dh) ? byWidth : byHeight;
                        int width = clamp(target, minWidth, Math.max(maxWidth, minWidth));
                        int height = Math.max(Math.round(width * aspect), dp(120));
                        params.width = width;
                        params.height = height;
                        params.x = clamp(params.x, 0, Math.max(screenW - width, 0));
                        params.y = clamp(params.y, 0, Math.max(screenH - height, 0));
                        try {
                            wm.updateViewLayout(container, params);
                        } catch (Throwable ignored) {
                        }
                        if (closeVisible) {
                            positionClose();
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // ── 叉 / 收起 / 恢复（照官方 toggleClose/showClose/positionClose/hideClose）──────

    private void toggleClose() {
        if (closeVisible) {
            hideClose();
        } else {
            showClose();
        }
    }

    /**
     * 弹出「✕」。<b>它是一个独立的 overlay 窗口</b>（上游 {@code wm.addView(view, cp)}），
     * 不是 container 的子 View —— 做成子 View 的话摘窗那步
     * {@code wm.removeView(closeView)} 必然抛异常被吞，永远清不干净。
     */
    private void showClose() {
        if (params == null) {
            return;
        }
        int size = dp(CLOSE_SIZE_DP);
        TextView view = closeView;
        if (view == null) {
            view = new TextView(this);
            view.setText("✕");
            view.setTextColor(Color.WHITE);
            view.setTextSize(16f);
            view.setGravity(Gravity.CENTER);
            GradientDrawable cb = new GradientDrawable();
            cb.setShape(GradientDrawable.OVAL);
            cb.setColor(HANDLE_COLOR);
            view.setBackground(cb);
            view.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    hideClose();
                    collapse();   // 只收起，绝不销毁虚拟屏
                }
            });
            closeView = view;
        }
        WindowManager.LayoutParams cp = new WindowManager.LayoutParams(
                size, size,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        cp.gravity = Gravity.TOP | Gravity.START;
        closeParams = cp;
        closeVisible = true;
        positionClose();
        if (view.getParent() == null) {
            try {
                wm.addView(view, cp);
                // 与 container 同等对待：它同样是挂在 WindowManager 上的实体，
                // 任何摘窗路径都必须能兜到它（否则它自己就是下一个孤儿窗）。
                ACTIVE_WINDOWS.add(view);
            } catch (Throwable t) {
                DshLog.throwable("[vfloat] showClose", t);
            }
        }
    }

    private void positionClose() {
        if (params == null || closeParams == null) {
            return;
        }
        closeParams.x = Math.max(params.x + params.width / 2 - closeParams.width / 2, 0);
        closeParams.y = Math.max(params.y - closeParams.height - dp(6), 0);
        if (closeView != null && closeView.getParent() != null) {
            try {
                wm.updateViewLayout(closeView, closeParams);
            } catch (Throwable ignored) {
            }
        }
    }

    private void hideClose() {
        closeVisible = false;
        if (closeView != null && closeView.getParent() != null) {
            try {
                wm.removeView(closeView);
            } catch (Throwable ignored) {
            }
        }
        if (closeView != null) {
            ACTIVE_WINDOWS.remove(closeView);   // 已摘掉的窗不该再留在兜底清单里
        }
    }

    /** 收起成贴边把手（官方 collapse：不销毁虚拟屏，只是换个窗口形态）。 */
    private void collapse() {
        try {
            if (container == null || params == null || collapsed) {
                return;
            }
            hideClose();
            ticker.removeCallbacks(tick);   // 等价上游 releaseSurface()：小窗空转没意义
            collapsed = true;
            restoredWidth = params.width;
            restoredHeight = params.height;
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int screenH = getResources().getDisplayMetrics().heightPixels;
            edge = (params.x + params.width / 2 < screenW / 2) ? Gravity.LEFT : Gravity.RIGHT;
            params.width = dp(HANDLE_WIDTH_DP);
            params.height = dp(HANDLE_HEIGHT_DP);
            params.x = (edge == Gravity.LEFT) ? 0 : screenW - params.width;
            params.y = clamp(params.y, 0, Math.max(screenH - params.height, 0));
            if (surfaceView != null) {
                surfaceView.setVisibility(View.GONE);
            }
            if (grip != null) {
                grip.setVisibility(View.GONE);   // 上游把 grip 也隐藏：把手态没有缩放点
            }
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(HANDLE_COLOR);
            bg.setCornerRadius(dp(10));
            container.setBackground(bg);
            wm.updateViewLayout(container, params);
            DshLog.line("[vfloat] collapsed (vdisplay untouched)");
        } catch (Throwable t) {
            DshLog.throwable("[vfloat] collapse", t);
        }
    }

    /** 恢复原尺寸并按收起时贴的那一边回贴（官方 expand 用 restoredWidth/Height）。 */
    private void expand() {
        try {
            if (container == null || params == null || !collapsed) {
                return;
            }
            collapsed = false;
            params.width = restoredWidth;
            params.height = restoredHeight;
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int screenH = getResources().getDisplayMetrics().heightPixels;
            params.x = (edge == Gravity.LEFT) ? 0 : screenW - params.width;
            params.y = clamp(params.y, 0, Math.max(screenH - params.height, 0));
            container.setBackground(null);
            if (surfaceView != null) {
                surfaceView.setVisibility(View.VISIBLE);
            }
            if (grip != null) {
                grip.setVisibility(View.VISIBLE);
            }
            wm.updateViewLayout(container, params);
            startTick();   // 等价上游 attachSurface()：把画面接回来
            DshLog.line("[vfloat] expanded");
        } catch (Throwable t) {
            DshLog.throwable("[vfloat] expand", t);
        }
    }

    /**
     * 刷新画面：读 vd_server 的实时帧（只读，不注入任何触控）。
     *
     * <p>本方法在后台线程被调用（解码不能压主线程），因此<b>只做读文件 + 解码</b>，
     * 位图交回主线程再 setImageBitmap —— View 只能在创建它的线程上改，
     * 在后台直接 set 会抛 CalledFromWrongThreadException 被下面的 catch 吞掉，
     * 表现成「浮窗一直空白」。
     */
    private void refreshFrame() {
        try {
            if (surfaceView == null || collapsed) {
                return;
            }
            File f = new File(FRAME_PATH);
            if (!f.isFile() || !f.canRead()) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - f.lastModified() > 10000) {
                // 帧过期（虚拟屏 idle/已注销）：如实停止刷新，不显示陈旧画面冒充实时
                return;
            }
            final Bitmap bmp = BitmapFactory.decodeFile(FRAME_PATH);
            if (bmp == null) {
                return;
            }
            ticker.post(new Runnable() {
                @Override
                public void run() {
                    ImageView view = surfaceView;
                    if (view == null || collapsed) {
                        bmp.recycle();
                        return;
                    }
                    Bitmap old = pendingFrame;
                    view.setImageBitmap(bmp);
                    pendingFrame = bmp;
                    // 上一帧还挂在 ImageView 上时不能回收；换下来之后立刻回收，
                    // 否则每 700ms 漏一张全屏位图，很快就会 OOM。
                    if (old != null && old != bmp && !old.isRecycled()) {
                        old.recycle();
                    }
                }
            });
        } catch (Throwable t) {
            // 静默：单帧失败不影响浮窗本身
        }
    }

    /**
     * 读虚拟屏尺寸（fail-closed：读不到返回 null → show() 返回 false）。
     *
     * <p>2026-10-16 修正：探测前若发现虚拟屏处于 stopped，先调一次 {@code POST /api/start}
     * 把它唤醒再重探一次。原实现只被动等 status=running，而 agent_mobile_use 模块会把
     * 虚拟屏休眠（实测 {@code /api/status} 曾返回 {@code "status":"stopped"}），于是
     * 用户勾了浮窗开关也永远显示不出来（日志刷 {@code show() returned false (no vdisplay?)}）。
     *
     * <p>为什么可以放心调用：实测 {@code POST /api/start} 幂等 —— 在已 running 时再调
     * 返回同一个 {@code display_id=3}，不会重建屏、不会丢任务。且该动作<b>只是唤醒</b>，
     * 不创建新的虚拟屏（本壳从不主动 destroy 虚拟屏，保持「只读、绝不销毁」纪律）。
     */
    private int[] vdisplaySize() {
        int[] r = vdisplaySizeOnce();
        if (r != null) {
            return r;
        }
        // 唤醒一次再试（唤醒失败/模块不在，第二次仍会返回 null → fail-closed）
        wakeVdisplay();
        return vdisplaySizeOnce();
    }

    /** 单次探测，不唤醒。 */
    private int[] vdisplaySizeOnce() {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:3070/api/status").openConnection(java.net.Proxy.NO_PROXY);
            c.setConnectTimeout(700);
            c.setReadTimeout(700);
            if (c.getResponseCode() != 200) {
                return null;
            }
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            in.close();
            org.json.JSONObject o = new org.json.JSONObject(new String(bos.toByteArray(), "UTF-8"));
            if (!"running".equals(o.optString("status"))) {
                return null;
            }
            int w = o.optInt("width", 0);
            int h = o.optInt("height", 0);
            if (w <= 0 || h <= 0) {
                return null;
            }
            return new int[]{w, h};
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 唤醒虚拟屏：{@code POST http://127.0.0.1:3070/api/start}。
     * 幂等、失败即静默（只打日志）——唤醒是尽量而为，绝不因此抛错影响浮窗。
     */
    private static void wakeVdisplay() {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:3070/api/start").openConnection(java.net.Proxy.NO_PROXY);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(900);
            c.setReadTimeout(1500);
            try {
                c.getOutputStream().close();
            } catch (Throwable ignored) {
            }
            int code = c.getResponseCode();
            // 读干净，避免连接复用问题
            try {
                java.io.InputStream in = c.getInputStream();
                byte[] buf = new byte[512];
                while (in.read(buf) > 0) {
                }
                in.close();
            } catch (Throwable ignored) {
            }
            DshLog.line("[vfloat] wake vdisplay -> HTTP " + code);
        } catch (Throwable t) {
            DshLog.line("[vfloat] wake vdisplay failed: " + t);
        }
    }
}
