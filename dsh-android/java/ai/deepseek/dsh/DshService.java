package ai.deepseek.dsh;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class DshService extends Service {

    private static final String CHANNEL_ID = "dsh-runtime";
    private static final int NOTIFICATION_ID = 1;
    private static final String ROOTFS_MARKER = ".dsh-rootfs-version";
    private static final String ROOTFS_VERSION = "46";
    /** 本轮引擎 pid 落盘文件。跨 App 进程死亡（LMK / 被 SIGKILL）也能认出上一任引擎。 */
    private static final String ENGINE_PID_FILE = "dsh-engine.pid";
    /**
     * 引擎自身 stdout/stderr 的落点（官方同名：CURRENT_ENGINE_LOG = "engine.log"）。
     * <p>
     * 2026-10-16 起引擎不再接 App 的匿名管道，而是把输出写进这个文件 —— App 进程
     * 一死，管道读端消失，引擎下一次写 stdout 就收 EPIPE 并退出（本机 node 实测
     * exit=1）。历史日志里引擎能在 App 死后继续活几小时，纯属那段时间恰好没写
     * stdout 的侥幸。改成文件后这条致死通路被彻底切断，壳侧再从文件尾部解析
     * launch token（官方壳同样从 filesDir/engine.log 解析，见 runtime-cache 注释）。
     */
    private static final String ENGINE_LOG_FILE = "engine.log";
    /** root/chroot 路径下真正 exec 引擎的脚本（由 dsh-root.sh 经 setsid 拉起）。 */
    private static final String ENGINE_SCRIPT = "dsh-engine.sh";
    /** proot 路径下 exec 引擎的脚本（由包装命令经 setsid 拉起）。 */
    private static final String ENGINE_SCRIPT_PROOT = "dsh-proot.sh";
    /** 固定用同一个 Charset 实例，避免每次解码都做一次查表。 */
    private static final java.nio.charset.Charset UTF8 = java.nio.charset.Charset.forName("UTF-8");

    private volatile Process process;
    private volatile Thread worker;
    private volatile boolean stopping = false;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();
        if (intent != null && "restart".equals(intent.getAction())) {
            Thread restart = new Thread(new Runnable() {
                @Override
                public void run() {
                    stopping = true;
                    // 引擎已与 App 解耦（setsid + 输出落文件），p.destroy() 只能收掉那个早已
                    // 退出的 launcher，收不掉真正的引擎 —— 必须按 pid 显式 kill。
                    killEngineByPidFile();
                    // 保活 v2（2026-11-29）：杀完必须确认真的死了。「重启按钮无效」历史上
                    // 出过两种成因（见 killEngineByPidFile 注释）：pid 探测失败不 kill、
                    // 兜底 pkill 也可能被竞态抢空。这里最多确认 3 轮，每轮 pkill 兜底，
                    // 全程 pgrep 只回一行，不会拖慢重启。
                    for (int i = 0; i < 3; i++) {
                        String rem = runSu("pgrep -f 'dsh/lib/bin[.]js' 2>/dev/null | tr '\\n' ' '", 10);
                        if (rem == null || rem.trim().length() == 0) {
                            DshLog.line("[restart] engine confirmed dead (round " + (i + 1) + ")");
                            break;
                        }
                        DshLog.line("[restart] 引擎仍存活（" + rem.trim() + "），pkill 兜底第 "
                                + (i + 1) + " 轮");
                        killEngineByPattern();
                    }
                    EngineProbe.clearLaunchUrl(DshService.this);
                    Process p = process;
                    if (p != null) {
                        p.destroy();
                    }
                    Thread w = worker;
                    if (w != null) {
                        try {
                            w.join(5000);
                        } catch (InterruptedException ignored) {
                        }
                    }
                    synchronized (DshService.this) {
                        stopping = false;
                        worker = newBootstrapThread();
                        worker.start();
                    }
                    // 保活 v2：显式重启 = 用户要引擎跑，写回自启偏好并恢复自愈线程。
                    getSharedPreferences("dsh-shell", MODE_PRIVATE).edit()
                            .putBoolean("engineAutoStart", true).apply();
                    startKeeperIfDead();
                }
            }, "dsh-restart");
            restart.start();
            return START_STICKY;
        }
        if (intent != null && "stop".equals(intent.getAction())) {
            // 用户显式关闭引擎（引导页的「关闭引擎」）：这是唯一该真正杀掉引擎的路径。
            Thread stopper = new Thread(new Runnable() {
                @Override
                public void run() {
                    stopping = true;
                    killEngineByPidFile();
                    // 保活 v2（2026-11-29）：显式关机要「关得住」—— 写下偏好，
                    // 开机自启与死亡自愈看到 false 都不再拉起，直到用户再次打开 App
                    // （默认分支会写回 true）。这就是「换一种保活」与用户意图不打架的关键。
                    getSharedPreferences("dsh-shell", MODE_PRIVATE).edit()
                            .putBoolean("engineAutoStart", false).apply();
                    stopSelf();
                }
            }, "dsh-stop");
            stopper.start();
            return START_NOT_STICKY;
        }
        synchronized (this) {
            if (worker == null || !worker.isAlive()) {
                stopping = false;
                worker = newBootstrapThread();
                worker.start();
            }
        }
        // 保活 v2：走到默认分支 = 有人明确要引擎跑（打开 App / 开机自启 / 系统重建），
        // 写回自启偏好并确保自愈线程在场。
        getSharedPreferences("dsh-shell", MODE_PRIVATE).edit()
                .putBoolean("engineAutoStart", true).apply();
        startKeeperIfDead();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        // ⚠️ 这里【故意】不再 p.destroy() 引擎（2026-10-16 改）。
        //
        // 旧行为是 App 一退出就把引擎带走，于是「复用活引擎」永远不成立：每次打开都是
        // 17 秒冷启动。而引擎本可以跨 App 存活（实测活过数小时），前提是它与 App 解耦：
        //   · setsid 新会话 —— 不再是 App 的子进程/进程组；
        //   · stdout/stderr 落 engine.log 文件 —— 不再接 App 的匿名管道（管道读端一消失，
        //     引擎下次写 stdout 就 EPIPE 退出，本机复刻实验确认 exit 1）。
        // 真正需要停引擎的两条路径（引导页「关闭引擎」、面板「重启」）改走
        // killEngineByPidFile() 显式杀，不再依赖「服务销毁 = 引擎结束」这个副作用。
        stopping = true;
        DshLog.line("[service] onDestroy: engine kept alive (detached, pid file kept)");
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // Bootstrap
    // ------------------------------------------------------------------

    private Thread newBootstrapThread() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                bootstrap();
            }
        }, "dsh-bootstrap");
        t.setDaemon(false);
        return t;
    }

    // ------------------------------------------------------------------
    // 保活 v2 · 死亡自愈（2026-11-29）
    // ------------------------------------------------------------------

    /** 自愈线程；onStartCommand 的默认分支与 restart 分支确保它在场。 */
    private volatile Thread keeper;

    /**
     * 保活 v2 的「自愈」半边：引擎跑起来之后由它看守，死了就按有界策略拉回来。
     *
     * <p><b>与旧保活的关系</b>：旧机制（setsid 解耦 + START_STICKY + 复用活引擎）
     * 只保证引擎<b>跨 App 存活</b>；引擎进程本身崩了没人管，用户只能打开 App 手动点
     * 重启。keeper 补的就是这段空白 —— 不改旧机制的任何行为，只看护。
     *
     * <p><b>为什么是有界的</b>：无限重拉会在「引擎起不来」的真实故障下变成重启风暴
     * （每次冷启动还要跑 repair-profile，实测 6~90 秒不等），把日志刷成灾难现场。
     * 3 次退避（15s/45s/90s）用尽后停手等用户，引擎恢复（probe 重新应答）即复位。
     *
     * <p><b>与用户意图不打架</b>：只看护「已经成功跑起来过」的引擎
     * （{@code state==STATE_RUNNING} 才动作）—— bootstrap 在途（STARTING/EXTRACTING）
     * 绝不插手，失败态（ERROR）盲目重拉只会掩盖根因。用户显式关闭
     * （stop action 写 {@code engineAutoStart=false}）后自愈同样停手。
     *
     * <p>探测用 {@link EngineProbe#check}（纯 Java loopback HTTP，毫秒级、零 su 开销），
     * 连续 2 次 DOWN 才动手 —— 单次抖动（引擎 GC / 瞬时负载）不值得一次冷启动。
     */
    private void startKeeperIfDead() {
        synchronized (this) {
            if (keeper != null && keeper.isAlive()) {
                return;
            }
            keeper = new Thread(new Runnable() {
                @Override
                public void run() {
                    keepEngineAlive();
                }
            }, "dsh-keeper");
            keeper.setDaemon(true);
            keeper.start();
        }
    }

    private void keepEngineAlive() {
        final DshRuntime rt = DshRuntime.get();
        int downStreak = 0;   // 连续 DOWN 次数（防抖）
        int respawns = 0;     // 本轮 episode 已自愈次数（有界）
        while (!stopping) {
            try {
                Thread.sleep(60000L);
            } catch (InterruptedException e) {
                return;
            }
            if (stopping) {
                return;
            }
            int st = rt.getState();
            if (st != DshRuntime.STATE_RUNNING) {
                downStreak = 0;
                continue;
            }
            EngineProbe.Health h = EngineProbe.check(1500);
            boolean up = h.listening && h.code >= 200 && h.code < 500;
            if (up) {
                if (downStreak > 0 || respawns > 0) {
                    DshLog.line("[keeper] engine back up (code=" + h.code
                            + " latency=" + h.latencyMs + "ms)，自愈计数复位");
                }
                downStreak = 0;
                respawns = 0;
                continue;
            }
            downStreak++;
            DshLog.line("[keeper] engine probe DOWN " + downStreak
                    + " (code=" + h.code + " err=" + h.error + ")");
            if (downStreak < 2) {
                continue;
            }
            android.content.SharedPreferences sp =
                    getSharedPreferences("dsh-shell", MODE_PRIVATE);
            if (!sp.getBoolean("engineAutoStart", true)) {
                DshLog.line("[keeper] engineAutoStart=false（用户显式关闭过），不自愈");
                continue;
            }
            if (respawns >= 3) {
                // 次数用尽后保持看守但不重拉：probe 恢复应答（用户手动修好）会复位 respawns。
                continue;
            }
            respawns++;
            long backoff = respawns == 1 ? 15000L : (respawns == 2 ? 45000L : 90000L);
            DshLog.line("[keeper] 引擎死亡（连续 " + downStreak + " 次 DOWN），"
                    + "第 " + respawns + "/3 次自愈，退避 " + backoff + "ms");
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                return;
            }
            if (stopping) {
                return;
            }
            // 回收旧进程（killPersistedEngine 语义见其注释），再走与冷启动完全相同的
            // bootstrap：复用判据会发现引擎已死，自然落到冷启动分支。
            killPersistedEngine();
            synchronized (this) {
                if (worker == null || !worker.isAlive()) {
                    stopping = false;
                    worker = newBootstrapThread();
                    worker.start();
                }
            }
            downStreak = 0;
        }
        DshLog.line("[keeper] 服务进入 stopping，自愈线程退出");
    }

    private void bootstrap() {
        DshRuntime rt = DshRuntime.get();
        initLog();
        logDeviceInfo();
        // 回填上次落盘的 cookie / launchToken。必须早于任何壳侧请求：
        // 面板的 remote.mux、浮窗轮询都靠它，否则冷启动第一波全是 401。
        EngineAuth.init(this);
        try {
            File filesDir = getFilesDir();
            boolean root = rootAvailable();
            // 共享存储 rootfs（Shizuku 通道）/ 私有目录 rootfs（root 与 proot）二选一
            File rootfs = resolveRootfsDir(filesDir, root);
            File marker = new File(rootfs, ROOTFS_MARKER);
            boolean upToDate = marker.isFile() && ROOTFS_VERSION.equals(readText(marker).trim());

            // 悬浮球 / 虚拟屏浮窗与引擎无关，先拉起：用户一进 App 就能看到球。
            restoreOverlayServices();

            // ---- 复用还活着的引擎（2026-10-15 新增）----
            //
            // 旧实现无条件 killPersistedEngine()：不管那颗引擎多健康、多久前才起来，
            // 一律先杀掉再冷启动。真机实测 8/8 次启动都走这条路，而它杀掉的那颗
            // 2 小时前才起来、一直在 3080 上正常服务 —— 于是每次打开 App 都要
            // 重付 8~20 秒冷启动（逐阶段计时见 AGENTS/日志）。
            //
            // 现在照官方 EngineProbe 的纪律先判「归属 + 健康」，两条都满足才复用：
            //   · 归属：pid 文件里的 pid 仍在跑 bin.js（OUR_PROCESS），或日志有本代
            //     token 行且 HTTP 应答可信（OUR_HTTP）—— 绝不复用别人占着的 3080；
            //   · 健康：HTTP 200/303，即连我们的 cookie 都认。
            // 不满足才走原来的冷启动（并回收旧进程）。
            if (upToDate && !hasPendingPluginRequest() && tryReuseRunningEngine(rt)) {
                return;
            }
            // 版本对不上（要解压新 rootfs）或复用不成立：回收旧进程，走冷启动。
            killPersistedEngine();

            if (!upToDate) {
                long usable = rootfs.getParentFile() != null ? rootfs.getParentFile().getUsableSpace() : 0;
                if (usable > 0 && usable < 900L * 1024 * 1024) {
                    throw new IOException("存储空间不足，需要约 1GB 可用空间（当前可用 "
                            + (usable / 1024 / 1024) + " MB）");
                }
                rt.setState(DshRuntime.STATE_EXTRACTING, "正在解压运行环境…");
                rt.appendLog("extracting rootfs to " + rootfs + " (overlay; user data in /root is kept)");
                if (rootfs.exists()) {
                    if (root) {
                        // 0) 先杀掉上一次残留的 dsh/node 进程：否则 /usr/local/bin/node 正被占用，
                        //    覆盖解压会 ETXTBSY 被跳过（遗留清单 问题 1 的变体）。
                        //    主回收已由 bootstrap 开头的 killPersistedEngine() 完成（按 pid）；
                        //    这里保留 pkill 兜底，只为清掉「本 pid 文件机制出现之前」留下的旧引擎。
                        killStaleGuest(rootfs);
                        // 1) 大版本升级：先删掉旧安装树再解压，孤儿归零（tarball 只提供 /opt/dsh）。
                        //    删除不受 SELinux 上下文影响（unlink 只需父目录可写）。
                        purgeInstallDir(rootfs);
                        // 2) chroot(root) 写过的文件属主与 SELinux 上下文都要改回 App，
                        //    否则覆盖解压 EACCES 被静默跳过、留下旧版本文件。
                        rootChown(rootfs);
                    } else {
                        // proot 设备：文件本就是 App 写的，直接以 App 身份删除即可（无需 su）。
                        // 孤儿累积与软链穿透问题与 root 设备相同，不能只在 root 分支清。
                        purgeInstallDirAsApp(rootfs);
                    }
                }
                if (!rootfs.mkdirs() && !rootfs.isDirectory()) {
                    throw new IOException("cannot create " + rootfs);
                }
                long total = assetLength("rootfs.tar.gz");
                InputStream in = getAssets().open("rootfs.tar.gz");
                final DshRuntime progressRuntime = rt;
                try {
                    TarGzExtractor.extract(in, total, rootfs, new TarGzExtractor.Progress() {
                        @Override
                        public void onProgress(long read, long totalBytes) {
                            progressRuntime.setProgress(totalBytes > 0 ? (int) (read * 100 / totalBytes) : -1);
                        }
                    });
                } finally {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
                writeText(marker, ROOTFS_VERSION);
                rt.appendLog("rootfs extracted (version " + ROOTFS_VERSION + ")");
                long installCount = countTree(new File(rootfs, "opt/dsh"));
                rt.appendLog("[extract] /opt/dsh now has " + installCount + " entries");
            }

            copyPluginRequest(rootfs);
            runUpgradeIfRequested(rootfs, root);
            // 请求已消费：记下内容指纹，下次启动才不会因为同一份文件再冷启动一次。
            markPluginRequestConsumed();


            // EngineAuth 自测（2026-10-15）：引擎起来后主动兑换一次 cookie 并记日志，
            // 这样「壳能不能拿到 cookie」这件事在日志里可见（而不是等面板空着才发现）。
            Thread authProbe = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        // 等引擎真正开监听（上面的 start 是异步的）
                        for (int i = 0; i < 30 && !EngineAuth.hasToken(); i++) {
                            Thread.sleep(500);
                        }
                        if (!EngineAuth.hasToken()) {
                            DshLog.line("[auth] no launch token yet (engine not up?)");
                            return;
                        }
                        String hdr = EngineAuth.cookieHeader();
                        if (hdr == null || hdr.length() == 0) {
                            DshLog.line("[auth] SELFTEST FAILED: cookie not obtained");
                        } else {
                            int eq = hdr.indexOf('=');
                            DshLog.line("[auth] SELFTEST OK: " + (eq > 0 ? hdr.substring(0, eq) : hdr)
                                    + " (len=" + hdr.length() + ")");
                        }
                    } catch (Throwable t) {
                        DshLog.throwable("[auth] selftest", t);
                    }
                }
            }, "dsh-auth-selftest");
            authProbe.setDaemon(true);
            authProbe.start();

            if (root) {
                startDshRoot(rootfs);
            } else if (false && tryStartViaShizuku(rootfs)) {
                // ⚠️ 2026-10-15 暂时禁用：Shizuku newProcess 通道本身已验证可用
                //   （真机日志：readyDetail=ok、selfTest uid=2000(shell)），
                //   但引擎位于 app 私有目录，shell 身份【读不到】（每层 Permission denied）
                //   → 启动必然 code=127。而 App 私有目录是唯一支持软链+可执行位的位置。
                //   要真正跑通需实现 Shizuku.UserService + binder 分块传输（上游做法），
                //   工作量显著，另行推进。此处保留实现与配置，仅关闭开关。
            } else {
                DshRuntime.get().appendLog(
                        "未检测到 root：回退 proot。若本机已 root，请在 KernelSU/Magisk 中授予本应用 root 权限，然后重新打开本应用。");
                if (ShizukuShell.installed(this)) {
                    DshRuntime.get().appendLog("检测到 Shizuku 但通道不可用（未授权或 binder 未就绪）→ 仍走 proot。"
                            + "如需 Shizuku 通道，请在 Shizuku 中给本应用授权后重开。");
                }
                startDsh(rootfs);
            }
        } catch (Throwable t) {
            DshLog.throwable("FATAL", t);
            rt.appendLog("ERROR: " + t);
            rt.setState(DshRuntime.STATE_ERROR, "启动失败：" + t);
        }
    }

    // ------------------------------------------------------------------
    // 启动复用（2026-10-15）：引擎还健康就别杀，直接接上
    // ------------------------------------------------------------------

    /**
     * 恢复用户上次开启的悬浮球 / 虚拟屏浮窗。
     *
     * <p><b>为什么要恢复</b>（用户原话：「每进一次重进 app 都得去勾一次悬浮球」）：
     * 桥方法 {@code getOverlayEnabled} 的判据是插件口径的
     * 「偏好 && 悬浮窗权限 && <b>服务实例在场</b>」，而全工程原先没有任何地方
     * 在启动时拉起 {@link DshOverlayService} —— 它只在 {@code setOverlayEnabled}
     * 被调用那一刻才启动。于是重启 App 后实例不在场 → 回读 false → 开关画成
     * 未勾选，用户必须再勾一次（再勾时才真正拉起服务）。
     *
     * <p>设备实测偏好一直是存着的：{@code dsh-shell.xml} 里 {@code overlay=true}、
     * {@code vdisplayFloat=true} —— <b>偏好没丢，只是没人恢复</b>。
     *
     * <p>官方语义是「恢复用户上次同意的运行状态」（见其 {@code BootReceiver} 注释），
     * 本壳做的是应用启动时恢复（更贴合「重进 App」这个真实场景）。
     *
     * <p>独立线程：恢复悬浮窗要碰 WindowManager 和权限查询，不该拖慢引擎启动。
     */
    private void restoreOverlayServices() {
        try {
            final android.content.SharedPreferences sp =
                    getSharedPreferences("dsh-shell", MODE_PRIVATE);
            final boolean wantOverlay = sp.getBoolean("overlay", false);
            final boolean wantVfloat = sp.getBoolean("vdisplayFloat", false);
            if (!wantOverlay && !wantVfloat) {
                return;
            }
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (wantOverlay && DshOverlayService.canDraw(DshService.this)) {
                            Intent show = new Intent(DshService.this, DshOverlayService.class);
                            show.setAction(DshOverlayService.ACTION_SHOW);
                            startService(show);
                            DshLog.line("[overlay] restored from preference (overlay=true)");
                        } else if (wantOverlay) {
                            DshLog.line("[overlay] preference on but overlay permission missing");
                        }
                        if (wantVfloat && DshVdisplayFloat.canDraw(DshService.this)) {
                            Intent vf = new Intent(DshService.this, DshVdisplayFloat.class);
                            vf.setAction(DshVdisplayFloat.ACTION_SHOW);
                            startService(vf);
                            DshLog.line("[vfloat] restored from preference (vdisplayFloat=true)");
                        }
                    } catch (Throwable t) {
                        DshLog.throwable("[overlay] restore", t);
                    }
                }
            }, "dsh-overlay-restore");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            DshLog.throwable("[overlay] restoreOverlayServices", t);
        }
    }

    /**
     * 是否有一份「比当前引擎更新的」插件请求 / 升级脚本等着生效。
     *
     * <p>{@link #tryReuseRunningEngine} 命中时会跳过 {@link #copyPluginRequest} 与
     * {@link #runUpgradeIfRequested}（引擎已经在跑了，没必要重来）。但那样一来，
     * 用户在共享存储里投放新的 {@code plugins.txt} 或 {@code upgrade.mjs} 之后重开
     * App 就<b>永远不会生效</b>了 —— 这是复用会引入的真实回归。
     *
     * <p>判据：请求文件的 mtime 晚于 pid 文件（即引擎起来之后才投放的）→ 说明这份
     * 请求是新的、还没被这颗引擎吃进去 → 不复用，走冷启动把它应用掉。
     */
    /**
     * 共享存储里是否有「还没被这颗引擎消费过」的请求文件。
     *
     * <p><b>⚠️ 2026-11-11 修复「时钟回拨导致请求被忽略」</b>：原实现拿
     * {@code f.lastModified() > pid.lastModified()} 判新旧。设备时钟一旦回拨
     * （NTP 校正、用户手动改时间、跨时区切换），用户刚改好的 plugins.txt
     * 的 mtime 会小于 pid 文件，于是被判成「旧请求」→ 复用旧引擎 → 改动不生效。
     * 用户视角：明明改了 plugins.txt 并重启，插件却没装上，反复重启只能碰运气。
     *
     * <p>现在改用<b>内容指纹</b>：把两个请求文件的「路径+大小+内容 SHA-256」
     * 拼成一个指纹存进 prefs；与上次消费时记录的值不同即视为有待处理请求。
     * 完全不受文件系统时间戳影响。
     *
     * <p>同时保留「文件比 pid 新」作为补充判据（任一成立即认为有请求）——
     * 它覆盖「内容相同但用户确实想再装一遍」的场景，代价是时钟正常时可能多重启一次，
     * 比漏掉请求安全。
     *
     * @return true = 需要冷启动（重新走 repair-profile）。
     */
    private boolean hasPendingPluginRequest() {
        try {
            File pid = new File(getFilesDir(), ENGINE_PID_FILE);
            if (!pid.isFile()) {
                return false;
            }
            long engineAt = pid.lastModified();
            String[] reqs = {
                    "/storage/emulated/0/dsh-android/plugins.txt",
                    "/storage/emulated/0/dsh-android/upgrade.mjs"
            };
            // ---- 1) 内容指纹（主判据，不受时钟影响）----
            StringBuilder sig = new StringBuilder();
            boolean anyFile = false;
            for (String r : reqs) {
                File f = new File(r);
                if (!f.isFile()) {
                    sig.append(r).append("=absent;");
                    continue;
                }
                anyFile = true;
                sig.append(r).append('=').append(f.length()).append(':')
                        .append(sha256Of(f)).append(';');
            }
            String cur = sig.toString();
            if (anyFile) {
                android.content.SharedPreferences sp =
                        getSharedPreferences("dsh-shell", MODE_PRIVATE);
                String last = sp.getString("pluginRequestSig", null);
                if (last == null || !last.equals(cur)) {
                    DshLog.line("[reuse] pending request: content signature changed");
                    return true;
                }
            }
            // ---- 2) 时间戳（补充判据：内容没变但用户想再跑一遍）----
            for (String r : reqs) {
                File f = new File(r);
                if (f.isFile() && f.lastModified() > engineAt) {
                    DshLog.line("[reuse] pending request: " + r + " (newer than engine)");
                    return true;
                }
            }
        } catch (Throwable t) {
            DshLog.throwable("[reuse] hasPendingPluginRequest", t);
        }
        return false;
    }

    /** 记下本次已消费的请求指纹（冷启动成功后调用，避免重复触发）。 */
    private void markPluginRequestConsumed() {
        try {
            String[] reqs = {
                    "/storage/emulated/0/dsh-android/plugins.txt",
                    "/storage/emulated/0/dsh-android/upgrade.mjs"
            };
            StringBuilder sig = new StringBuilder();
            for (String r : reqs) {
                File f = new File(r);
                if (!f.isFile()) {
                    sig.append(r).append("=absent;");
                    continue;
                }
                sig.append(r).append('=').append(f.length()).append(':')
                        .append(sha256Of(f)).append(';');
            }
            getSharedPreferences("dsh-shell", MODE_PRIVATE).edit()
                    .putString("pluginRequestSig", sig.toString()).apply();
        } catch (Throwable t) {
            DshLog.throwable("[reuse] markPluginRequestConsumed", t);
        }
    }

    /** 文件内容 SHA-256（读失败返回 "err"，此时指纹必然变化 → 保守判定为有待处理）。 */
    private static String sha256Of(File f) {
        java.io.InputStream in = null;
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "err";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 读 pid 文件；非法返回 -1。
     *
     * <p>pid 文件由 root 身份写出（引擎脚本第一行），权限靠脚本里的 {@code chmod 666} 放开。
     * 万一放开失败（SELinux/umask 变体），App 就看不到内容，复用会退化成冷启动 ——
     * 所以这里补一条 su 兜底读取，与 {@code tailEngineLog} 读 engine.log 的兜底同一思路。
     */
    private long readEnginePid() {
        File f = new File(getFilesDir(), ENGINE_PID_FILE);
        if (!f.isFile()) {
            return -1;
        }
        long pid = parsePid(readText(f));
        if (pid > 1) {
            return pid;
        }
        // 读不到/内容非法：走 su 再试一次（root 无视文件权限）。
        String viaSu = runSu("cat " + shellQuote(f.getAbsolutePath()) + " 2>/dev/null", 6);
        pid = parsePid(viaSu);
        if (pid > 1) {
            DshLog.line("[reuse] pid file read via su fallback: " + pid);
        }
        return pid;
    }

    /** pid 文本 → pid；非法或 &lt;=1 返回 -1。 */
    private static long parsePid(String s) {
        try {
            if (s == null) {
                return -1;
            }
            String v = s.trim();
            if (!v.matches("[0-9]{1,9}")) {
                return -1;
            }
            long pid = Long.parseLong(v);
            return pid > 1 ? pid : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 「本进程托管的引擎」在本壳的等价物。
     *
     * <p>官方 {@code managedAlive} 来自 Process 句柄（它自己 spawn 了引擎）。
     * 本壳在 root/chroot 路径下引擎是 {@code su -c …} 的孩子，App 拿不到句柄、
     * 也读不到 root 进程的 {@code /proc/&lt;pid&gt;/cmdline}。等价物 = pid 文件里的
     * pid <b>现在仍然是</b> dsh 引擎，且用 su 亲眼确认（防 pid 复用误杀）。
     */
    private boolean suPidIsEngine(long pid) {
        if (pid <= 1) {
            return false;
        }
        // ⚠️ 必须是 "\\0"（反斜杠 + 0 两个字符），不能写成 "\0"。
        // Java 里 "\0" 是【八进制转义 = 真正的 NUL 字符】，塞进 su 命令行会让
        // ProcessBuilder 抛 "java.io.IOException: invalid null character in command"；
        // 探测因此恒为 null → 复用判定永远失败（日志里表现为 pid=-1 / managedAlive=false）。
        String probe = runSu("cat /proc/" + pid + "/cmdline 2>/dev/null | tr '\\0' ' '", 6);
        return probe != null && probe.indexOf("bin.js") >= 0;
    }

    /**
     * 引擎还活着就直接复用，跳过冷启动。
     *
     * <p><b>旧行为</b>：{@code bootstrap()} 开头无条件 {@code killPersistedEngine()}，
     * 于是每次开 App 都是冷启动。真机日志八次启动八次先杀：
     * <pre>
     *   16:50:26 killPersistedEngine pid=8776  -&gt; killed-8776
     *   19:56:35 killPersistedEngine pid=18258 -&gt; killed-18258
     *   23:27:03 killPersistedEngine pid=3773  -&gt; killed-3773
     *   00:01:14 killPersistedEngine pid=8672  -&gt; killed-8672
     *   00:31:51 killPersistedEngine pid=26079 -&gt; killed-26079
     *   01:05:19 killPersistedEngine pid=16641 -&gt; killed-16641
     *   01:08:31 killPersistedEngine pid=15497 -&gt; killed-15497
     * </pre>
     * 而两次杀的间隔长达数小时 —— 引擎一直健康地活在 3080 上、并未自行退出。
     * 冷启动实测 11.2s~21.4s（逐阶段：su 探测 1.6s + pnpm 2.6s + 插件 4.1s +
     * 1.7s + 1.2s + MCP 拉起 8.4s + WebView 首帧 1.8s）。复用则只剩探活。
     *
     * <p><b>判据照官方 EngineProbe 的纪律</b>（{@link EngineProbe#classify}）：
     * 归属（OUR_PROCESS / OUR_HTTP）与健康（HTTP 200/303/401/403）两条都要满足。
     * 归属证据本壳有两把，任一把成立即可：
     * <ol>
     *   <li>pid 文件 + su 确认 cmdline 含 {@code bin.js}（OUR_PROCESS）；</li>
     *   <li><b>存储的 launch token 仍被这台引擎接受</b>（OUR_HTTP）——
     *       token 是引擎进程内存里的随机值、不落盘，只有当初打印它的那颗进程认得，
     *       所以 {@code GET /?token=…} 回 303 就是「这是我们家那颗」的强证据。
     *       （实测：同一枚 token 连用三次全部 303，token 不是一次性的。）</li>
     * </ol>
     * {@code PORT_FOREIGN}（端口有人但都不是上面两把）一律不复用 ——
     * 那是别人的进程，绝不能拿来当我们的引擎，更不能杀。
     *
     * <p>401 不算不健康：它只说明要鉴权，而我们手上有 cookie 可以补
     * （官方 decision D3/W2：健康位与鉴权位正交，不得因 401 杀引擎）。
     *
     * @return true 表示已复用、调用方应直接 return（跳过冷启动）
     */
    private boolean tryReuseRunningEngine(DshRuntime rt) {
        try {
            // 回填上次落盘的启动 URL / cookie。这一步会顺带触发一次兑换
            // （用落盘的那枚 token），所以复用路径上 cookie 是现成的。
            String storedUrl = EngineProbe.loadLaunchUrl(this);
            if (storedUrl != null) {
                EngineAuth.setLaunchUrl(storedUrl);
                rt.setUrl(storedUrl);
            }
            // 升级后的首次启动：prefs 里还没有 URL/token（旧版壳没有落盘机制），
            // 但日志尾部躺着现役引擎启动时打印的那一行。把它取出来<b>只用来喂 token</b>，
            // 绝不当成 URL 直接放行 —— 日志跨启动累积，那行可能是更早那颗引擎留下的。
            // URL 一律等下面的 token 验证通过后、用已验证的 token 现场推导（见 ④）。
            if (storedUrl == null) {
                // 首选 engine.log（2026-10-16 起引擎输出落这里）；dsh-log.txt 是旧版壳的
                // 遗留位置，留着兼容「升级后第一次启动」——那颗引擎是旧代码拉起的。
                String candidate = EngineProbe.lastLaunchUrl(new File(getFilesDir(), ENGINE_LOG_FILE));
                if (candidate == null) {
                    candidate = EngineProbe.lastLaunchUrl(new File(getFilesDir(), "dsh-log.txt"));
                }
                if (candidate == null) {
                    candidate = EngineProbe.lastLaunchUrl(
                            new File("/storage/emulated/0/dsh-android/dsh-log.txt"));
                }
                if (candidate != null) {
                    EngineAuth.setLaunchUrl(candidate);   // 仅供下面 tokenAccepted 取 token
                    DshLog.line("[reuse] token candidate recovered from log tail (unverified)");
                }
            }
            String token = EngineAuth.launchToken();
            long pid = readEnginePid();

            // ---- 判据顺序：先做便宜且强的证据，再做贵的 ----
            //
            // ① HTTP 健康（loopback，毫秒级）
            EngineProbe.Health h = EngineProbe.check(1500);

            // ② token 归属（loopback，毫秒级）：launch token 是引擎进程内存里的随机值、
            //    不落盘，只有当初把它打印到日志的那颗进程认得它。所以「带老 token 去问、
            //    对方回 303」就等于对方自证身份。这比 su 探测快三个数量级，且一样硬。
            boolean tokenAccepted = EngineProbe.tokenAccepted(token, 1500);

            // ③ pid 归属（su 探测）—— 兜底证据，只在前两把不足以放行时才花。
            //
            // 实测更正：`su -c id` 往返只有 25ms，这里并不贵；当初注释写成「约 1.6s」
            // 是把 killPersistedEngine 里 `kill -9` + `sleep 1` + 读回的开销记错了。
            // 但仍保留这个门，因为冷启动时它毫无信息量（端口没人应答 → 无从复用）。
            boolean managedAlive = false;
            // 只在端口真的有人应答时才值得探：
            // 没有 HTTP 应答就无从复用，su 探到「pid 活着」也改变不了结论。
            if (h.listening && !(tokenAccepted && h.running())) {
                managedAlive = suPidIsEngine(pid);
            }

            // ④ 「有归属、但手上没有 URL」的补救。
            //
            // 升级后的首次启动必然撞上这个状态：pid 文件指向的那颗引擎是**旧版壳**
            // 拉起的，当时还没有 URL 落盘机制，于是 storedUrl==null；可它确实是我们
            // 的引擎（pid + su 双重确认），token 也仍被它接受。
            // 这时若直接判定「复用成功」，rt 里 state=RUNNING 而 url=null，
            // MainActivity.render() 会落进 else 分支把转圈遮罩永久留在屏幕上（卡死）。
            // token 既然被接受，就说明这颗引擎认得它 —— 用 token 现场拼一个等价 URL，
            // WebView 拿它会走 303 + Set-Cookie，与原始 URL 完全等效。
            if (storedUrl == null && tokenAccepted && token != null && token.length() > 0) {
                storedUrl = EngineProbe.ENGINE_URL + "/?token=" + token;
                EngineAuth.setLaunchUrl(storedUrl);
                EngineProbe.saveLaunchUrl(this, storedUrl);
                rt.setUrl(storedUrl);
                DshLog.line("[reuse] launch url derived from accepted token");
            }

            // 官方那条「日志里有 token 行」在本壳会失真：日志跨启动累积
            // （实测已 209 行历史 token 行），它几乎恒为 true —— 单靠它，任何占了
            // 3080 的进程都会被认成自家的。所以只把它传给 classify 记录判据，
            // 真正的放行条件是 owned（token 被接受 / pid 仍是我们那颗）。
            boolean logToken = EngineProbe.logHasTokenLine(new File(getFilesDir(), ENGINE_LOG_FILE))
                    || EngineProbe.logHasTokenLine(new File(getFilesDir(), "dsh-log.txt"))
                    || EngineProbe.logHasTokenLine(
                            new File("/storage/emulated/0/dsh-android/dsh-log.txt"));
            int availability = EngineProbe.classify(h.code, managedAlive,
                    tokenAccepted || logToken, h.listening);
            boolean owned = tokenAccepted || managedAlive;

            DshLog.line("[reuse] probe pid=" + pid
                    + " tokenAccepted=" + tokenAccepted
                    + " managedAlive=" + managedAlive
                    + " code=" + h.code
                    + " listening=" + h.listening
                    + " latency=" + h.latencyMs + "ms"
                    + (h.error != null ? " error=" + h.error : "")
                    + " -> " + EngineProbe.nameOf(availability));

            if (!owned) {
                DshLog.line("[reuse] not ours (tokenAccepted=" + tokenAccepted
                        + " managedAlive=" + managedAlive + ") -> cold start");
                return false;
            }
            if (!EngineProbe.canReuse(availability, h.running())) {
                DshLog.line("[reuse] not reusable (" + EngineProbe.nameOf(availability)
                        + (h.error != null ? ", " + h.error : "") + ") -> cold start");
                return false;
            }

            // 兜底：仍然没有 URL 就不能宣布复用成功 —— 那会把 UI 卡在转圈遮罩上。
            // 退回冷启动，这一次会拿到新 URL 并落盘，之后每次启动都走复用。
            if (storedUrl == null) {
                DshLog.line("[reuse] owned engine but no usable launch url -> cold start");
                return false;
            }

            // 命中：引擎就是我们的、而且健康。补上鉴权后直接进 UI。
            String cookie = EngineAuth.cookieHeader();
            rt.setState(DshRuntime.STATE_RUNNING, "运行中（复用）");
            rt.appendLog("engine reused (" + EngineProbe.nameOf(availability)
                    + ", pid=" + pid
                    + ", cookie=" + (cookie != null && cookie.length() > 0 ? "ok" : "none")
                    + ")");
            DshLog.line("[reuse] reusing live engine (" + EngineProbe.nameOf(availability)
                    + "), cold start skipped");
            return true;
        } catch (Throwable t) {
            DshLog.throwable("[reuse]", t);
            return false;
        }
    }

    private void initLog() {
        DshLog.addSink(new File(getFilesDir(), "dsh-log.txt"));
        DshLog.addSink(new File(new File("/storage/emulated/0/dsh-android"), "dsh-log.txt"));
        DshLog.line("");
        DshLog.line("========== launch " + new java.util.Date() + " ==========");
        DshLog.line("log sinks: " + DshLog.getPaths());
    }

    private void logDeviceInfo() {
        try {
            DshLog.line("device: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                    + " | android " + android.os.Build.VERSION.RELEASE
                    + " (sdk " + android.os.Build.VERSION.SDK_INT + ")"
                    + " | abi " + java.util.Arrays.toString(android.os.Build.SUPPORTED_ABIS));
            DshLog.line("nativeLibraryDir=" + getApplicationInfo().nativeLibraryDir);
            DshLog.line("filesDir=" + getFilesDir());
            DshLog.line("sharedStorage writable=" + new File("/storage/emulated/0").canWrite());
        } catch (Throwable t) {
            DshLog.throwable("logDeviceInfo", t);
        }
    }

    // ------------------------------------------------------------------
    // Diagnostics
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Root / chroot path (preferred when a su binary is available)
    // ------------------------------------------------------------------

    private String findSu() {
        String[] candidates = {
                "su", "/system/bin/su", "/system/xbin/su", "/sbin/su",
                "/debug_ramdisk/su", "/su/bin/su", "/product/bin/su",
                "/data/adb/ksu/bin/su", "/data/adb/magisk/su"
        };
        for (String c : candidates) {
            if ("su".equals(c)) {
                continue;
            }
            if (new File(c).exists()) {
                return c;
            }
        }
        return "su";
    }

    private boolean rootAvailable() {
        String su = findSu();
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Process p = new ProcessBuilder(su, "-c", "id").redirectErrorStream(true).start();
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String l;
                while ((l = r.readLine()) != null) {
                    sb.append(l).append('\n');
                }
                p.waitFor();
                String out = sb.toString().trim();
                DshLog.line("[root] attempt " + attempt + ": " + su + " -c id => " + out);
                if (out.contains("uid=0")) {
                    return true;
                }
            } catch (java.io.IOException e) {
                String m = String.valueOf(e.getMessage());
                if (m.contains("error=2") || m.contains("No such file")) {
                    // 确定性结果：su 二进制不存在，重试无意义
                    DshLog.line("[root] su 不存在（" + m + "），直接回退 proot");
                    return false;
                }
                DshLog.line("[root] attempt " + attempt + " failed: " + m);
            } catch (Throwable t) {
                DshLog.line("[root] attempt " + attempt + " failed: " + t);
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
            }
        }
        DshLog.line("[root] 未拿到 root：若设备已 root，请在 KernelSU/Magisk 中授权后重新打开；未 root 则走 proot");
        return false;
    }

    /** 覆盖解压前，用 root 把 rootfs 属主改回 App，否则 App 覆盖不了 root 文件。 */
    private void rootChown(File rootfs) {
        try {
            int uid = android.os.Process.myUid();
            String cmd = "chown -R " + uid + ":" + uid + " '" + rootfs.getAbsolutePath() + "'";
            Process p = new ProcessBuilder(findSu(), "-c", cmd).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = r.readLine()) != null) {
                sb.append(l).append('\n');
            }
            p.waitFor();
            DshLog.line("[root] chown -R exit=" + p.exitValue() + " " + sb.toString().trim());
        } catch (Throwable t) {
            DshLog.throwable("[root] chown", t);
        }
        rootRelabel(rootfs);
        rootCleanStaleSystemdLinks(rootfs);
    }

    /**
     * 用 root 删除 {@code /etc} 下 systemd 遗留的软链（覆盖解压前）。
     *
     * <p><b>为什么必须在 root 阶段做</b>（2026-11-19 定位）：
     * <ul>
     *   <li>tar 里 {@code etc/resolv.conf}、{@code etc/default/locale} 是<b>普通文件</b>；</li>
     *   <li>但磁盘上同名的是 chroot 里<b>由 root 创建</b>的软链
     *       （{@code -> ../run/systemd/resolve/stub-resolv.conf}、{@code -> ../locale.conf}），
     *       SELinux 上下文是裸 {@code app_data_file:s0}（缺 categories）；</li>
     *   <li>于是 App 进程 {@code File.delete()} 对这个软链<b>静默失败</b>
     *       （返回 false、不抛异常），随后 {@code FileOutputStream} 穿透软链写入 EACCES
     *       → {@code skip (cannot write)}，旧软链永久留下。</li>
     * </ul>
     * 真机实证（v43 启动日志，正是本方法要消掉的三行）：
     * <pre>
     *   WARN cannot remove symlink: .../etc/resolv.conf
     *   WARN cannot unlink symlink before write: .../etc/resolv.conf
     *   skip (cannot write) ...: open failed: EACCES (Permission denied)
     * </pre>
     *
     * <p>App 侧那两道自检（{@code removeSymlinkAt} 与 {@code writeStreamToFile} 里的 lstat）
     * 只能覆盖「App 有权删」的情况；root 创建的软链删不动，必须由 root 先清。
     * 两者互补：root 负责清 chroot 遗留，App 自检负责清自己能清的。
     *
     * <p>只清 {@code /etc} 下指向 {@code /run} 或同目录相对路径的系统软链——
     * 范围刻意收窄：{@code /opt/dsh/node_modules} 里的 pnpm 软链绝不能碰。
     *
     * @param rootfs rootfs 根目录。
     */
    private void rootCleanStaleSystemdLinks(File rootfs) {
        try {
            String etc = new File(rootfs, "etc").getAbsolutePath();
            // -maxdepth 2 覆盖 /etc/* 与 /etc/default/*；
            // 只删指向 /run/*、../run/*、../locale.conf 或 /etc/localtime 的软链。
            String cmd = "find '" + etc + "' -maxdepth 2 -type l 2>/dev/null | while read -r l; do "
                    + "t=$(readlink \"$l\" 2>/dev/null); "
                    + "case \"$t\" in "
                    + "/run/*|../run/*|/var/run/*|../locale.conf|/etc/localtime|../usr/share/zoneinfo/*) "
                    + "rm -f \"$l\" && echo \"removed $l -> $t\";; "
                    + "esac; done";
            Process p = new ProcessBuilder(findSu(), "-c", cmd).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = r.readLine()) != null) {
                sb.append(l).append('\n');
            }
            p.waitFor();
            String out = sb.toString().trim();
            if (out.length() == 0) {
                DshLog.line("[root] stale systemd links: none");
            } else {
                DshLog.line("[root] stale systemd links cleaned:\n" + out);
            }
        } catch (Throwable t) {
            DshLog.throwable("[root] cleanStaleSystemdLinks", t);
        }
    }

    /**
     * 用 root 把 rootfs 的 SELinux 上下文重置为 App 自己的上下文（chcon -R -L）。
     * <p>
     * 只 chown 不够：chroot(root) 创建的文件上下文是裸 {@code app_data_file:s0}（缺 categories），
     * App 进程写不进去 → 覆盖解压时 EACCES 被静默跳过、留下旧版本文件（遗留清单 问题 1）。
     * categories 每个安装实例不同，必须从 App 自身文件读取，不能写死。
     * {@code -L} 必需：node_modules 下大量条目是软链，不加则只改软链自身、漏掉真实目标。
     */
    private void rootRelabel(File rootfs) {
        try {
            String ctx = appSelinuxContext();
            if (ctx == null || ctx.isEmpty()) {
                DshLog.line("[root] chcon skipped: cannot determine app context");
                return;
            }
            String rf = rootfs.getAbsolutePath();
            // ⚠️ 只能对 rootfs 内的普通子树 chcon：/proc /sys /dev 是宿主绑定挂载，
            //    /root/android 绑定到共享存储 —— 对这些树 relabel 会改到手机自身的文件！
            // 先探测 chcon 是否存在（Android/toybox 常常没有），避免"看起来成功实际没跑"。
            StringBuilder sh = new StringBuilder();
            sh.append("if ! command -v chcon >/dev/null 2>&1; then echo NO-CHCON; exit 0; fi; ");
            sh.append("for d in usr etc var opt tmp home srv; do [ -e '").append(rf).append("/'$d ] && ")
              .append("chcon -R -L '").append(ctx).append("' '").append(rf).append("/'$d; done; ");
            sh.append("if [ -d '").append(rf).append("/root/android' ]; then ")
              .append("find '").append(rf).append("/root' -xdev -mindepth 1 -maxdepth 1 ! -name android ")
              .append("-exec chcon -R -L '").append(ctx).append("' {} +; ")
              .append("else chcon -R -L '").append(ctx).append("' '").append(rf).append("/root'; fi; ")
              .append("echo relabel-done");
            Process p = new ProcessBuilder(findSu(), "-c", sh.toString()).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = r.readLine()) != null) {
                sb.append(l).append(' ');
            }
            p.waitFor();
            String out = sb.toString().trim();
            DshLog.line("[root] chcon -R -L " + ctx + " exit=" + p.exitValue() + " " + out);
            if (out.contains("NO-CHCON")) {
                DshLog.line("[root] chcon unavailable; extractor delete+recreate fallback will handle EACCES");
            } else if (out.contains("Unknown option")) {
                DshLog.line("[root] chcon lacks -L (toybox); purge is the primary defense, chcon skipped");
            }
        } catch (Throwable t) {
            DshLog.throwable("[root] chcon", t);
        }
    }

    /** 读取 App 自身某个文件的 SELinux 上下文（含 categories），供 chcon 复用。 */
    private String appSelinuxContext() {
        File probe = new File(getFilesDir(), "dsh-selinux-probe");
        try {
            writeText(probe, "x");
        } catch (IOException ignored) {
        }
        try {
            byte[] raw = Os.getxattr(probe.getAbsolutePath(), "security.selinux");
            if (raw != null) {
                String ctx = new String(raw, "UTF-8").replace("\0", "").trim();
                if (ctx.length() > 0) {
                    return ctx;
                }
            }
        } catch (Throwable t) {
            DshLog.line("[root] selinux probe via xattr failed: " + t);
        }
        // 回退：读 stat 的完整上下文（Android 10+ 的 StructStat 无此字段，故走 getprop 兜底）
        try {
            Process p = new ProcessBuilder("sh", "-c", "stat -c '%C' '" + probe.getAbsolutePath() + "' 2>/dev/null").redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line = r.readLine();
            p.waitFor();
            if (line != null && line.startsWith("u:")) {
                return line.trim();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 非 root（proot）设备的大版本清理：以 App 身份删掉旧安装树。
     * <p>
     * proot 的写入都由 App 进程完成，文件属主即 App，不需要 su；但孤儿累积、
     * 软链穿透（profile 里指向旧安装位的软链）与 root 设备完全一样，必须一并清。
     */
    private void purgeInstallDirAsApp(File rootfs) {
        try {
            File stale = new File(rootfs, "opt/dsh");
            if (stale.isDirectory()) {
                deleteRecursive(stale);
                DshLog.line("[extract] purge (no-root) /opt/dsh done, existsAfter=" + stale.exists());
            }
            // tarball 会完整重建的 profile scope 目录一并清掉：若它是"指向别处"的软链，
            // 不清就会把文件写进链接目标而不是本目录（软链穿透）。proot 下这些都是 App 自己的文件。
            File webScope = new File(rootfs, "root/.dsh/profiles/web/node_modules/@dsh-android");
            try {
                Os.lstat(webScope.getAbsolutePath());
                deleteRecursive(webScope);
                DshLog.line("[extract] purge (no-root) @dsh-android done, existsAfter=" + webScope.exists());
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            DshLog.throwable("[extract] purge (no-root)", t);
        }
    }

    /**
     * 覆盖解压前杀掉残留的 guest 进程（dsh / node）。
     * <p>
     * 不杀的话 /usr/local/bin/node 正被 exec 占用，写它会 ETXTBSY 被跳过 —— 提取完
     * 二进制的旧版本还在，而日志照样报成功。注意只杀 rootfs 内的进程，不要误伤 App 自身。
     */
    private void killStaleGuest(File rootfs) {
        try {
            // 不能用 host rootfs 路径匹配：guest 进程的 argv 是 chroot 内路径（/opt/dsh/...），
            // 不含 /data/user/0/... 前缀。用 dsh 入口名匹配即可（与 dsh-root.sh 的清理同一模式）。
            // bin[.]js 写法可避免 pkill 匹配到自己的命令行。
            // 只匹配 dsh 入口（bin[.]js 的点号转义避免匹配到自己的命令行）。
            // 不要再加宽泛模式（如 'dsh-app-boot'）——它会匹配到本 shell 自己，把自己 kill 掉。
            String cmd = "pkill -9 -f 'dsh/lib/bin[.]js' 2>/dev/null; sleep 1; echo kill-done";
            Process p = new ProcessBuilder(findSu(), "-c", cmd).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = r.readLine()) != null) {
                sb.append(l).append(' ');
            }
            p.waitFor();
            DshLog.line("[root] killStaleGuest exit=" + p.exitValue() + " " + sb.toString().trim());
        } catch (Throwable t) {
            DshLog.throwable("[root] killStaleGuest", t);
        }
    }

    /**
     * 回收上一任引擎：读 pid → 确认那个 pid 现在仍然是 dsh 引擎（防 pid 复用误杀）
     * → kill -9。校验与 kill 都放进 su 里做：App 自己读不到 root 进程的
     * /proc/PID/cmdline。
     */
    private void killPersistedEngine() {
        File f = new File(getFilesDir(), ENGINE_PID_FILE);
        try {
            if (!f.isFile()) {
                return;
            }
            String s = readText(f).trim();
            if (!s.matches("[0-9]{1,9}")) {
                DshLog.line("[root] pid 文件内容异常，忽略: " + s);
                f.delete();
                return;
            }
            long pid = Long.parseLong(s);
            if (pid <= 1 || pid == android.os.Process.myPid()) {
                f.delete();
                return;
            }
            String probe = runSu("cat /proc/" + pid + "/cmdline 2>/dev/null | tr '\\0' ' '", 10);
            if (probe == null || probe.indexOf("bin.js") < 0) {
                DshLog.line("[root] 上一任 pid=" + pid + " 已不是 dsh 引擎，跳过");
                f.delete();
                return;
            }
            String out = runSu("kill -9 " + pid + " 2>/dev/null; sleep 1; echo killed-" + pid, 15);
            DshLog.line("[root] killPersistedEngine pid=" + pid + " -> "
                    + (out == null ? "(无输出/超时)" : out.trim()));
            f.delete();
        } catch (Throwable t) {
            DshLog.throwable("[root] killPersistedEngine", t);
        }
    }

    /**
     * 按 pid 文件真杀掉引擎，并清掉 pid 文件与落盘 URL。
     *
     * <p>只给<b>用户显式要求停机</b>的两条路径用：引导页「关闭引擎」（{@code stop} action）与
     * 面板/桥的「重启」。App 自身的销毁（划后台、被系统回收）一律不走这里 —— 引擎要与 App
     * 解耦才能在下次打开时被复用（见 {@code onDestroy} 的说明）。
     *
     * <p>与 {@link #killPersistedEngine()} 的区别只在语义：这个方法不看调用上下文，
     * 一律以「用户要求停机」为前提执行与记录。
     */
    private void killEngineByPidFile() {
        File f = new File(getFilesDir(), ENGINE_PID_FILE);
        if (!f.isFile()) {
            // pid 文件可能因上一轮异常/竞态丢失（实测发生过：日志里连续几次
            // 「没有 pid 文件，无需杀引擎」，重启因此全是空操作）。
            // 不再直接放弃，改按命令行特征兜底杀。
            DshLog.line("[stop] 没有 pid 文件，改按命令行特征兜底");
            killEngineByPattern();
            EngineProbe.clearLaunchUrl(this);
            return;
        }
        String s = readText(f).trim();
        if (!s.matches("[0-9]{1,9}")) {
            DshLog.line("[stop] pid 文件内容异常，忽略: " + s);
            f.delete();
            killEngineByPattern();
            EngineProbe.clearLaunchUrl(this);
            return;
        }
        long pid = Long.parseLong(s);
        if (pid <= 1 || pid == android.os.Process.myPid()) {
            f.delete();
            killEngineByPattern();
            EngineProbe.clearLaunchUrl(this);
            return;
        }
        // pid 文件里记的是引擎自己的 pid（engine 脚本第一行就把它写下来），所以这里
        // 不必再靠 cmdline 猜；但仍校验一次，避免 pid 被复用后误杀无辜进程。
        // ⚠️ 必须是 "\\0"（反斜杠 + 0），不能写成 "\0" —— 后者是 Java 八进制转义、
        // 会变成真正的 NUL 字符，导致 ProcessBuilder 抛
        // "java.io.IOException: invalid null character in command"，探测恒为 null。
        // 这正是「重启按钮永远无效」的根因：探测失败 → 判定不是引擎 → 删 pid 文件
        // 却不 kill → 引擎原封不动，界面表现就是「点了没反应」。
        String probe = runSu("cat /proc/" + pid + "/cmdline 2>/dev/null | tr '\\0' ' '", 10);
        if (probe == null || probe.indexOf("bin.js") < 0) {
            DshLog.line("[stop] pid=" + pid + " 已不是 dsh 引擎，改按命令行特征兜底（cmdline="
                    + (probe == null ? "null" : probe.trim()) + "）");
            f.delete();
            killEngineByPattern();
            EngineProbe.clearLaunchUrl(this);
            return;
        }
        String out = runSu("kill -9 " + pid + " 2>/dev/null; sleep 1; echo killed-" + pid, 15);
        DshLog.line("[stop] engine killed pid=" + pid + " -> "
                + (out == null ? "(无输出/超时)" : out.trim()));
        f.delete();
        EngineProbe.clearLaunchUrl(this);
    }

    /**
     * 兜底：pid 文件丢了/失效时，按命令行特征找到本壳的 dsh 引擎并杀掉。
     *
     * <p>为什么需要：{@link #killEngineByPidFile()} 一旦拿不到可信 pid 就直接 return，
     * 「重启」会静默退化成空操作 —— 用户看到的就是「点了没反应」。
     *
     * <p>匹配串用 {@code dsh/lib/bin[.]js}（方括号转义）：pkill 自身命令行里是
     * {@code bin[.]js}，不会被自己的正则命中，避免把执行这条命令的 su 包装进程一起杀掉。
     * 本壳引擎 cmdline 固定含 {@code dsh/lib/bin.js}；用户目录那套
     * {@code /home/Gold/.local/bin/dsh web} 不含该子串，不会被误伤。
     */
    private void killEngineByPattern() {
        String out = runSu("pkill -9 -f 'dsh/lib/bin[.]js' 2>/dev/null; sleep 1; "
                + "echo remaining:$(pgrep -f 'dsh/lib/bin[.]js' 2>/dev/null | tr '\\n' ' ')", 15);
        DshLog.line("[stop] fallback pkill by pattern -> "
                + (out == null ? "(无输出/超时)" : out.trim()));
    }

    /**
     * 以 root 跑一条命令并返回合并后的输出；超时或异常返回 null。
     * <p>
     * 单独起线程排空 stdout 再 waitFor(超时)：su 卡在授权框时不能让 bootstrap 线程陪葬。
     */
    private String runSu(String cmd, int timeoutSec) {
        try {
            final Process p = new ProcessBuilder(findSu(), "-c", cmd).redirectErrorStream(true).start();
            final StringBuilder sb = new StringBuilder();
            Thread drain = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                        String l;
                        while ((l = r.readLine()) != null) {
                            sb.append(l).append(' ');
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            drain.setDaemon(true);
            drain.start();
            if (!p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroy();
                DshLog.line("[root] runSu 超时(" + timeoutSec + "s): " + cmd);
                return null;
            }
            drain.join(1000);
            return sb.toString();
        } catch (Throwable t) {
            DshLog.throwable("[root] runSu", t);
            return null;
        }
    }

    /**
     * 大版本升级前清掉旧安装树，避免「只增不减」的孤儿累积（遗留清单 问题 4）。
     * 只清 /opt/dsh：tarball 只提供它；/root 是用户数据，绝不能动。
     * 删除不受 SELinux 上下文影响（unlink 只要求父目录可写），但走 root 更稳。
     */
    private void purgeInstallDir(File rootfs) {
        try {
            // 1) 清 /opt/dsh（tarball 完整提供，可安全重建）
            // 2) 清 /root/.dsh/profiles/web/node_modules 下 tarball 会重建的子树（@dsh-android 等）。
            //    这些目录由 root/chroot 创建（含指向 /root/dsh-alpha 的软链），App 连删都删不掉；
            //    不清就会出现"写不进去的软链目录"导致 EACCES（2026-09-24 实测 48 个 skip）。
            File stale = new File(rootfs, "opt/dsh");
            File webNm = new File(rootfs, "root/.dsh/profiles/web/node_modules");
            StringBuilder cmd = new StringBuilder("rm -rf '").append(stale.getAbsolutePath()).append("'");
            if (webNm.isDirectory()) {
                // 只删 tarball 里确实提供的顶层 scope 目录（@dsh-android），不碰 pnpm 自己管理的其它包
                cmd.append(" '").append(new File(webNm, "@dsh-android").getAbsolutePath()).append("'");
            }
            Process p = new ProcessBuilder(findSu(), "-c", cmd.toString()).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = r.readLine()) != null) {
                sb.append(l).append('\n');
            }
            p.waitFor();
            DshLog.line("[root] purge exit=" + p.exitValue()
                    + (sb.length() > 0 ? " " + sb.toString().trim() : "")
                    + " optExistsAfter=" + stale.exists()
                    + " webNmExistsAfter=" + webNm.exists());
        } catch (Throwable t) {
            DshLog.throwable("[root] purge", t);
        }
    }

    /** dsh 安装目录（guest 路径）。默认 /opt/dsh；可用共享存储 dsh-path.txt 指向 /root/... 以跨 rootfs 更新保留。 */
    private String resolveDshDir(File rootfs) {
        try {
            File cfg = new File("/storage/emulated/0/dsh-android/dsh-path.txt");
            if (cfg.isFile()) {
                String p = readText(cfg).trim();
                if (p.startsWith("/")) {
                    while (p.endsWith("/")) {
                        p = p.substring(0, p.length() - 1);
                    }
                    File host = new File(rootfs, p.substring(1));
                    if (new File(host, "node_modules/@deepseek-ai/dsh/lib/bin.js").isFile()) {
                        DshLog.line("[dsh] install dir = " + p + " (from dsh-path.txt)");
                        return p;
                    }
                    DshLog.line("[dsh] dsh-path.txt=" + p + " invalid, fallback /opt/dsh");
                }
            }
        } catch (Throwable t) {
            DshLog.throwable("[dsh] resolveDshDir", t);
        }
        return "/opt/dsh";
    }
    /** 冷启动前轮转：当前代改名成 engine.log.1（只留一代），旧代丢弃。 */
    private static void rotateEngineLog(File engineLog) {
        try {
            if (engineLog.isFile()) {
                File old = new File(engineLog.getParentFile(), ENGINE_LOG_FILE + ".1");
                if (old.exists()) {
                    old.delete();
                }
                engineLog.renameTo(old);
            }
        } catch (Throwable t) {
            DshLog.throwable("[engine-log] rotate", t);
        }
    }

    /**
     * 让 engine.log 对 App 可读。
     *
     * <p>引擎以 root 运行、由 shell 的重定向创建这个文件，属主与权限都取决于 root 的 umask：
     * 若落成 {@code 0600 root}，App 就永远读不到里面的 token 行，界面会卡在转圈遮罩上。
     * 所以冷启动前由 App 自己先建好文件并放开权限（root 追加写不受属主限制），脚本里再
     * {@code chmod} 一次兜底；万一两层都失效，{@code tailEngineLog} 还有 su 兜底读取。
     */
    private static void prepareEngineLog(File engineLog) {
        try {
            if (!engineLog.exists()) {
                engineLog.createNewFile();
            }
            engineLog.setReadable(true, false);
            engineLog.setWritable(true, false);
        } catch (Throwable t) {
            DshLog.throwable("[engine-log] prepare", t);
        }
    }

    /** 单引号包裹，内部单引号按 POSIX 的 '\'' 转义。脚本里所有路径都经它。 */
    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /**
     * 写出真正 exec 引擎的脚本，由 setsid 以新会话拉起，输出由外层重定向到 engine.log。
     *
     * <p>为什么要独立成文件：chroot 前的 mount 准备必须在 App 的 su 通道里做（那一层才有
     * 权限），而引擎本体要脱离该通道；setsid 需要一个可执行目标，故把引擎部分单独成脚本。
     */
    private void writeEngineScript(File inner, File rootfs, String dshDir, File engineLog)
            throws IOException {
        String rootfsPath = shellQuote(rootfs.getAbsolutePath());
        String repair = new File(new File(rootfs, dshDir.substring(1)), "repair-profile.mjs").isFile()
                ? dshDir + "/repair-profile.mjs"
                : "/opt/dsh/repair-profile.mjs";
        String s = "#!/system/bin/sh\n"
                // 0.2.2-rc.1 的 credentials-local 会检查 /root/.dsh/.credentials.yaml 是否
                // 「仅属主可读」（assertOwnerOnly），而壳的解包器 applyMode 用的是
                // setReadable(x, false) —— 第二个参数 ownerOnly=false 等于给所有人可读，
                // 于是解出来的凭据文件是 666，引擎直接拒绝启动：
                //   credentials-local: ... is readable beyond its owner (mode 666)
                // 这里先用 umask 077 兜住「引擎自己新建的文件」，已存在的那个由外层脚本 chmod。
                + "umask 077\n"
                // 先落 pid：setsid 会 fork，只有被 setsid 起来的这个 sh 自己知道最终 pid；
                // 紧接着 exec 让 node 顶替它，pid 不变 —— 所以这就是引擎 pid。
                + "echo $$ > " + shellQuote(new File(getFilesDir(), ENGINE_PID_FILE).getAbsolutePath()) + "\n"
                // pid 文件现在是 root 身份写的（旧实现由 App 写），umask 若是 077 会落成 0600 root，
                // App 就再也读不到 —— 而 readEnginePid() 正是复用判定的输入。这里显式放开。
                + "chmod 666 " + shellQuote(new File(getFilesDir(), ENGINE_PID_FILE).getAbsolutePath()) + " 2>/dev/null\n"
                // 启动前修复 profile：删掉解析不到的插件条目（dsh 对缺失插件硬失败）
                + "chroot " + rootfsPath
                + " /usr/bin/env -i HOME=/root PATH=/usr/local/bin:/usr/bin:/bin"
                + " DSH_HOME=/root/.dsh DSH_INSTALL_DIR=" + shellQuote(dshDir)
                + " /usr/local/bin/node " + shellQuote(repair) + "\n"
                + "cd " + rootfsPath + "\n"
                + "exec chroot " + rootfsPath + " /usr/bin/env -i \\\n"
                + "  HOME=/root USER=root LOGNAME=root SHELL=/bin/bash \\\n"
                + "  PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin \\\n"
                + "  TERM=xterm-256color LANG=C.UTF-8 LC_ALL=C.UTF-8 \\\n"
                + "  DSH_HOME=/root/.dsh NODE_OPTIONS=--max-old-space-size=2048 \\\n"
                // V8 编译缓存：node 22.8+ 支持 NODE_COMPILE_CACHE，把 ESM/CJS 的字节码缓存落盘，
                // 二次启动直接复用，省掉重复编译。实测冷启动里 node 加载引擎+插件占 6.9s（13.2s 里的大头），
                // 这条是收益最大的一项。目录由 node 自己创建，引擎以 root 跑，rootfs 可写。
                + "  NODE_COMPILE_CACHE=" + shellQuote(dshDir + "/.node-compile-cache") + " \\\n"
                + "  DSH_PERMISSION_MODE=danger-full-access \\\n"
                + "  NARB_DISABLE_NATIVE_CACHE=1 \\\n"
                + "  /usr/local/bin/node --expose-internals "
                + shellQuote(dshDir + "/node_modules/@deepseek-ai/dsh/lib/bin.js")
                + " web --no-open --host 127.0.0.1 --port 3080\n";
        FileOutputStream fos = new FileOutputStream(inner);
        try {
            fos.write(s.getBytes("UTF-8"));
        } finally {
            fos.close();
        }
    }

    /**
     * 写出 proot 路径的引擎脚本：与 root/chroot 路径的 {@link #writeEngineScript} 同构，
     * 只是把 {@code chroot} 换成 {@code proot}（argv 与环境都在 {@code startDsh} 里算好）。
     *
     * <p>单独成脚本的原因相同：{@code setsid} 需要一个可执行目标，且外层包装要能立刻返回。
     */
    private void writeProotScript(File inner, File cwd, List<String> argv, List<String[]> envPairs)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("#!/system/bin/sh\n");
        // 与 chroot 路径一致：先落 pid（setsid 会 fork，只有被起来的这个 sh 知道最终 pid），
        // 再 exec 让 proot 顶替它。
        sb.append("echo $$ > ").append(shellQuote(new File(getFilesDir(), ENGINE_PID_FILE).getAbsolutePath())).append("\n");
        // 同 chroot 路径：pid 由 root 写，必须放开权限，否则 App 的 readEnginePid() 读不到。
        sb.append("chmod 666 ").append(shellQuote(new File(getFilesDir(), ENGINE_PID_FILE).getAbsolutePath())).append(" 2>/dev/null\n");
        // 同 chroot 路径：解包器把 0600 解成 0666，rc.1 的 credentials-local 会拒绝启动。
        sb.append("chmod 600 ").append(shellQuote(cwd.getAbsolutePath() + "/root/.dsh/.credentials.yaml")).append(" 2>/dev/null\n");
        sb.append("chmod 700 ").append(shellQuote(cwd.getAbsolutePath() + "/root/.dsh")).append(" 2>/dev/null\n");
        sb.append("umask 077\n");
        // 原先靠 ProcessBuilder.directory(rootfs) 设定工作目录，改脚本后必须自己 cd。
        sb.append("cd ").append(shellQuote(cwd.getAbsolutePath())).append(" || exit 1\n");
        for (String[] kv : envPairs) {
            sb.append("export ").append(kv[0]).append('=').append(shellQuote(kv[1])).append("\n");
        }
        sb.append("exec");
        for (String a : argv) {
            sb.append(' ').append(shellQuote(a));
        }
        sb.append("\n");
        FileOutputStream fos = new FileOutputStream(inner);
        try {
            fos.write(sb.toString().getBytes("UTF-8"));
        } finally {
            fos.close();
        }
    }

    private void writeRootScript(File script, File rootfs, String dshDir) throws IOException {
        File engineLog = new File(getFilesDir(), ENGINE_LOG_FILE);
        File inner = new File(getFilesDir(), ENGINE_SCRIPT);
        // 冷启动前轮转一次日志：当前代要留着（壳侧从它解析 token），旧代可弃。
        rotateEngineLog(engineLog);
        prepareEngineLog(engineLog);
        writeEngineScript(inner, rootfs, dshDir, engineLog);
        String logPath = engineLog.getAbsolutePath();
        String s = "#!/system/bin/sh\n"
                + "ROOTFS='" + rootfs.getAbsolutePath() + "'\n"
                + "for d in proc sys dev root/android tmp; do mkdir -p \"$ROOTFS/$d\"; done\n"
                + "mount -o bind /proc \"$ROOTFS/proc\" 2>/dev/null\n"
                + "mount -o bind /sys \"$ROOTFS/sys\" 2>/dev/null\n"
                // rbind 才会带上 /dev/pts、/dev/shm 等子挂载（PTY/终端的硬前提）
                + "mount -o rbind /dev \"$ROOTFS/dev\" 2>/dev/null\n"
                + "mkdir -p \"$ROOTFS/dev/pts\" \"$ROOTFS/dev/shm\"\n"
                + "if [ -z \"$(ls -A \"$ROOTFS/dev/pts\" 2>/dev/null)\" ]; then "
                + "mount -t devpts devpts \"$ROOTFS/dev/pts\" 2>/dev/null; fi\n"
                + "if [ -z \"$(ls -A \"$ROOTFS/dev/shm\" 2>/dev/null)\" ]; then "
                + "mount -t tmpfs tmpfs \"$ROOTFS/dev/shm\" 2>/dev/null; fi\n"
                + "mount -o bind /storage/emulated/0 \"$ROOTFS/root/android\" 2>/dev/null\n"
                // 清掉上一次残留的 dsh 进程，释放 3080 端口。这里只可能在冷启动路径上被执行到：
                // 复用命中会提前 return，不会走到 startDshRoot。
                // 只有真的杀掉了上一任引擎才需要等端口释放；冷启动时 pkill 通常一个都没匹配到，
                // 原来无条件 sleep 1 等于每次白等 1 秒（13.2s 里实测占 1.0s）。
                // 模式用 bin[.]js：避免 pkill 把自己的命令行也匹配进去。
                + "if pkill -f 'dsh/lib/bin[.]js' 2>/dev/null; then sleep 1; fi\n"
                // 引擎必须与 App 解耦：setsid 建新会话（不再是 App 的子进程/进程组），
                // 输出重定向到 engine.log 文件（不再接 App 的匿名管道）。两条缺一不可：
                //   · 管道 —— App 一死读端消失，引擎下次写 stdout 即 EPIPE 退出（实测 exit 1）；
                //   · 子进程身份 —— App 被划掉后台 / onDestroy 会顺着句柄把它收走。
                // 只 setsid 不重定向，或只重定向不 setsid，都还会死（真机实测过）。
                // 末尾的 & 让外层脚本立刻退出，不留一个握着 App 管道的 su 在后台等着。
                // chmod 兜底：文件是 root 建的，不放开权限 App 读不到（见 prepareEngineLog）。
                + "chmod 666 " + shellQuote(logPath) + " 2>/dev/null\n"
                // 解包器把 tar 里的 0600 写成了 0666（见 writeEngineScript 的注释），
                // rc.1 的 credentials-local 会在启动时硬失败，所以这里先收紧。
                + "chmod 600 \"$ROOTFS/root/.dsh/.credentials.yaml\" 2>/dev/null\n"
                + "chmod 700 \"$ROOTFS/root/.dsh\" 2>/dev/null\n"
                + "setsid /system/bin/sh " + shellQuote(inner.getAbsolutePath())
                + " >> " + shellQuote(logPath) + " 2>&1 &\n"
                + "echo launcher-exit-0\n";
        FileOutputStream fos = new FileOutputStream(script);
        try {
            fos.write(s.getBytes("UTF-8"));
        } finally {
            fos.close();
        }
    }

    private void startDshRoot(File rootfs) throws IOException, InterruptedException {
        DshRuntime rt = DshRuntime.get();
        rt.setState(DshRuntime.STATE_STARTING, "正在以 root(chroot) 模式启动…");

        File script = new File(getFilesDir(), "dsh-root.sh");
        writeRootScript(script, rootfs, resolveDshDir(rootfs));
        String su = findSu();

        List<String> cmd = new ArrayList<>();
        cmd.add(su);
        cmd.add("-c");
        cmd.add("sh " + script.getAbsolutePath());

        rt.appendLog("root cmd: " + join(cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pump(pb.start());
    }

    /**
     * 等 launcher 退出，同时起一个 tail 线程从 engine.log 里找 URL。
     *
     * <p><b>为什么不再读管道</b>（2026-10-16 真机实测）：引擎的 stdout 若接在 App 持有的匿名
     * 管道上，App 一死读端就消失，引擎下次写 stdout 收到 EPIPE 直接 exit 1（本机复刻实验：
     * 关掉读端后 1 秒内子进程已死）。所以引擎输出现在重定向进 {@code engine.log} 文件，
     * 由本方法轮询文件尾部取 URL —— 文件不会因为 App 死亡而失效，这正是「引擎能活过 App」的前提。
     *
     * <p>launcher 的退出码<b>不代表引擎退出</b>（setsid 之后两者已是独立会话），故这里不再
     * 据此判死；引擎存活与否交给 pid 文件与端口探测判定。
     */
    private void pump(Process p) throws IOException, InterruptedException {
        final DshRuntime rt = DshRuntime.get();
        process = p;
        rt.appendLog("launcher pid=" + pidOf(p));

        final boolean[] sawUrlFlag = {false};
        final File engineLog = new File(getFilesDir(), ENGINE_LOG_FILE);
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(90000);
                } catch (InterruptedException ignored) {
                }
                if (!sawUrlFlag[0]) {
                    DshLog.line("[warn] 90s 内未收到 dsh 的 URL 输出（engine.log 尾部未出现 token 行）");
                    if (!stopping) {
                        DshRuntime.get().setState(DshRuntime.STATE_ERROR, "引擎 90 秒内没有输出启动地址");
                    }
                }
            }
        });
        watchdog.setDaemon(true);
        watchdog.start();

        final DshService self = this;
        Thread tail = new Thread(new Runnable() {
            @Override
            public void run() {
                self.tailEngineLog(rt, engineLog, sawUrlFlag, 120000L);
            }
        }, "dsh-engine-log-tail");
        tail.setDaemon(true);
        tail.start();

        int code = p.waitFor();
        process = null;
        DshLog.line("launcher exited with code " + code + " (stopping=" + stopping + ")");
    }

    /**
     * 轮询 {@code engine.log} 新增内容：把新行喂给运行日志，并在首次出现 token 行时上报运行中。
     *
     * <p>只增量读取（记录已消费的字节偏移），因此日志再大也不会重复搬运。文件被轮转或截断时
     * 偏移会回退到 0 重新读，不会漏掉新引擎写下的 URL。
     */
    private void tailEngineLog(DshRuntime rt, File engineLog, boolean[] sawUrlFlag, long timeoutMs) {
        long offset = 0L;
        boolean sawUrl = false;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!sawUrl && System.currentTimeMillis() < deadline && !stopping) {
            long len = engineLog.isFile() ? engineLog.length() : 0L;
            if (len < offset) {
                offset = 0L; // 被轮转/截断：从头再来
            }
            if (len > offset) {
                byte[] buf = readEngineLogBytes(engineLog, offset, 1 << 16);
                if (buf.length == 0) {
                    // App 读不到（属主/权限/SELinux 任一环节拦住）：退回 su 兜底。
                    // engine.log 是根侧产出的关键文件，读不到就等于拿不到 token，
                    // 界面会一直卡在转圈遮罩 —— 这条兜底不能省。
                    String out = runSu("tail -c +" + (offset + 1) + " "
                            + shellQuote(engineLog.getAbsolutePath()) + " 2>/dev/null | head -c 65536", 10);
                    if (out != null && out.trim().length() > 0) {
                        // su 分支只按完整行推进（拿不到精确字节偏移，宁可下轮重读一点）
                        int cut = out.lastIndexOf('\n');
                        if (cut >= 0) {
                            String complete = out.substring(0, cut + 1);
                            offset += complete.getBytes(UTF8).length;
                            sawUrl = consumeEngineLogLines(rt, complete, sawUrl, sawUrlFlag);
                        }
                    }
                } else {
                    // ⚠️ 只处理「以换行结尾」的完整行：文件是流式追加的，读到一半的行可能
                    // 把 token 截断（如 ...?toke），一旦据此上报运行中就会永久存下坏 URL。
                    int cut = -1;
                    for (int i = buf.length - 1; i >= 0; i--) {
                        if (buf[i] == '\n') {
                            cut = i;
                            break;
                        }
                    }
                    if (cut < 0) {
                        // 这一轮没有任何完整行；文件超过缓冲区说明单行异常长，丢弃以免死循环
                        if (buf.length >= (1 << 16)) {
                            offset += buf.length;
                        }
                    } else {
                        offset += cut + 1;
                        String complete = new String(buf, 0, cut + 1, UTF8);
                        sawUrl = consumeEngineLogLines(rt, complete, sawUrl, sawUrlFlag);
                    }
                }
            }
            try {
                Thread.sleep(300L);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * 把 engine.log 的完整行喂给运行日志；首次出现 token 行时上报运行中并落盘凭据。
     *
     * @return 是否已经拿到 URL（拿到后调用方停止轮询）
     */
    private boolean consumeEngineLogLines(DshRuntime rt, String text, boolean sawUrl, boolean[] sawUrlFlag) {
        for (String line : text.split("\n")) {
            if (line.length() == 0 || sawUrl) {
                continue;
            }
            rt.appendLog(line);
            int idx = line.indexOf("http://127.0.0.1:");
            if (idx >= 0 && line.contains("token=")) {
                String url = line.substring(idx).trim();
                rt.setUrl(url);
                rt.setState(DshRuntime.STATE_RUNNING, "运行中");
                sawUrl = true;
                sawUrlFlag[0] = true;
                // launchToken 是壳侧兑换 cookie 的唯一输入（HMAC 签名，客户端造不出来），
                // 面板/mux 这些直连 3080 的通道全靠它拿凭据。
                EngineAuth.setLaunchUrl(url);
                // 落盘：token 原先只活在本进程内存，App 一重启就没了 —— 这正是
                // 「不杀旧引擎」还得配持久化的原因。
                EngineProbe.saveLaunchUrl(this, url);
                DshLog.line("[engine-log] launch url captured from engine.log");
            }
        }
        return sawUrl;
    }

    /** 从 offset 开始读最多 maxBytes 字节；读不到（权限/不存在）返回长度为 0 的数组。 */
    private static byte[] readEngineLogBytes(File f, long offset, int maxBytes) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            long skipped = 0L;
            while (skipped < offset) {
                long stepped = in.skip(offset - skipped);
                if (stepped <= 0) {
                    break;
                }
                skipped += stepped;
            }
            byte[] buf = new byte[maxBytes];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) {
                    break;
                }
                off += n;
            }
            if (off == buf.length) {
                return buf;
            }
            byte[] exact = new byte[off];
            System.arraycopy(buf, 0, exact, 0, off);
            return exact;
        } catch (Throwable t) {
            return new byte[0];
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
    /**
     * 选择 rootfs 位置。
     *
     * <p><b>为什么需要两条路径</b>（2026-10-15 真机实测）：
     * <ul>
     *   <li><b>root/chroot</b>：chroot 后 app 私有目录就是 guest 的 {@code /}，
     *       原方案可用，<b>保持不变</b>；</li>
     *   <li><b>Shizuku(shell)</b>：引擎以 <b>shell(uid 2000)</b> 身份运行在
     *       <b>真实 Android 文件系统</b>上，而 app 私有目录对 shell
     *       <b>完全不可读</b>（实测每一层都 {@code Permission denied}）。
     *       因此 rootfs 必须放在 shell 读得到的地方——共享存储。</li>
     * </ul>
     * 判定顺序与启动一致（root 优先），确保两条路径互不干扰。
     * 上游同样把引擎放共享存储（{@code dshroot/}），这是它能在无 root 设备上跑通的前提。
     */
    // ------------------------------------------------------------------
    // 共享存储 rootfs（2026-10-15 新增；Shizuku 通道专用）
    // ------------------------------------------------------------------

    /** Shizuku 通道下 rootfs 的落地目录（照上游的 dshroot 思路，放 shell 可读的共享存储）。 */
    private static final String SHARED_ROOT = "/storage/emulated/0/dsh-android/dshroot";

    /** 共享存储下的 HOME（DSH_HOME 指向它；shell 身份读得了）。 */
    private static final String SHARED_HOME = "/storage/emulated/0/dsh-android/dshhome";
    private File resolveRootfsDir(File filesDir, boolean root) {
        // ⚠️ 2026-10-15：共享存储方案【已验证不可行，暂缓】。
        //
        // 原设想（照上游 dshroot 的推测）：把 rootfs 解压到 /sdcard，让 shell 身份读得到。
        // 真机实测否掉了这条路：
        //   · /sdcard 不支持创建符号链接（ln -s 报 Permission denied），而 rootfs 内有 673 个软链；
        //   · /sdcard 上 chmod 不生效（755 仍是 rw-rw----），node 等二进制无法获得可执行位。
        // 且对上游 dex 的复查表明：上游的 dshroot 主要在 App 私有目录（internal），
        // 真正让它跑通的是 Shizuku.UserService + binder 分块传输（见其自定义 AIDL 的
        // execCapture/readChunk/writeChunk），而不是把 rootfs 搬到共享存储。
        //
        // 本壳目前只实现了 newProcess（shell 直接执行），它要求引擎位于 shell 可读且
        // 支持软链/可执行位的文件系统上——两者在无 root 下不可兼得。
        // 因此这里【统一返回私有目录】，不再尝试共享存储；待将来实现 UserService 通道再启用。
        // 保守起见保留 root 分支判断，语义与改动前完全一致。
        return new File(filesDir, "rootfs");
    }

    // ------------------------------------------------------------------
    // Shizuku 通道（2026-10-15 新增；照上游 shellViaShizuku）
    // ------------------------------------------------------------------

    /**
     * 先以 shell 身份自检，再决定是否用 Shizuku 启动引擎。
     *
     * <p>为什么优先于 proot：proot 在本场景有两个治不好的问题（详见 {@link ShizukuShell} 类注释）——
     * SELinux 不允许硬链接导致会话保存 {@code EACCES}，以及 {@code --link2symlink} 依赖
     * {@code readlink("/proc/self/cwd")} 失败导致 {@code uv_cwd: ENOSYS} 使引擎起不来。
     * shell 身份在真实文件系统上运行没有这两个问题，上游正是这么做的。
     *
     * <p>本版是<b>最小可验证版</b>：只做「自检 + 用 Shizuku 启动引擎进程」，
     * <b>不改</b> rootfs 位置。shell 身份读 app 私有目录可能受限，
     * 因此这里把自检结果如实记入日志——若确认可行，再按上游把引擎移到共享存储。
     *
     * @return true 表示已由 Shizuku 接管（调用方不再走 proot）。
     */
    private boolean tryStartViaShizuku(File rootfs) {
        try {
            if (!ShizukuShell.installed(this)) {
                DshLog.line("[shizuku] 未安装，跳过通道");
                return false;
            }
            String why = ShizukuShell.readyDetail();
            DshLog.line("[shizuku] readyDetail=" + why);
            if (!why.startsWith("ok")) {
                DshLog.line("[shizuku] 通道不可用（" + why + "），跳过");
                return false;
            }
            // 自检：以 shell 身份拿 uid，确认通道真的可用
            String id = ShizukuShell.selfTest();
            DshLog.line("[shizuku] selfTest id -> " + (id == null ? "null" : id.replace('\n', ' ')));
            if (id == null || !(id.contains("uid=2000") || id.contains("uid=0"))) {
                DshLog.line("[shizuku] 自检未通过（期望 uid=2000/0），不接管启动");
                return false;
            }
            DshRuntime.get().appendLog("已通过 Shizuku 以 shell 身份启动引擎（绕开 proot 的硬链接/路径翻译问题）");
            launchEngineViaShizuku(rootfs);
            return true;
        } catch (Throwable t) {
            DshLog.throwable("[shizuku] tryStartViaShizuku", t);
            return false;
        }
    }

    /**
     * 用 Shizuku 启动引擎（照上游 shellViaShizuku），把远端 stdout/stderr 泵进日志。
     *
     * <p>⚠️ 2026-10-15 修 {@code code=127}：上一版直接照搬 chroot 的 guest 路径
     * （{@code /usr/local/bin/node}、{@code /opt/dsh/...}、{@code /root}），
     * 但 shell 身份跑在<b>真实 Android 文件系统</b>上，这些 guest 路径根本不存在
     * → shell 报 "command not found"（退出码 127）。
     * 现在改为在<b>共享存储 rootfs</b>（{@code SHARED_ROOT}）下用真实路径启动，
     * 并把 HOME/DSH_HOME 也指到共享存储——那是 shell 唯一读得到的地方（已实测）。
     */
    private void launchEngineViaShizuku(final File rootfs) {
        final String base = rootfs.getAbsolutePath();
        final String node = base + "/usr/local/bin/node";
        final String bin = base + "/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js";
        // HOME 必须指向共享存储：shell 身份写不了 app 私有目录
        new File(SHARED_HOME).mkdirs();
        String[] cmd = new String[]{
                "/system/bin/sh", "-c",
                "cd " + base + " 2>/dev/null; "
                        + "HOME=" + SHARED_HOME
                        + " DSH_HOME=" + SHARED_HOME + "/.dsh"
                        + " DSH_INSTALL_DIR=" + base + "/opt/dsh"
                        + " DSH_PERMISSION_MODE=danger-full-access"
                        + " PATH=" + base + "/usr/local/bin:" + base + "/usr/bin:/system/bin"
                        + " " + node + " " + bin
                        + " web --no-open --host 127.0.0.1 --port 3080 2>&1"
        };
        DshLog.line("[shizuku] cmd: " + String.join(" ", cmd));
        DshRuntime.get().setState(DshRuntime.STATE_STARTING, "正在以 Shizuku(shell) 模式启动…");
        final Process p = ShizukuShell.newProcess(cmd, null, "/");
        if (p == null) {
            throw new IllegalStateException("Shizuku newProcess 返回 null");
        }
        process = p;   // 复用同一个字段，killPersistedEngine/看门狗都能感知
        DshLog.line("[shizuku] engine pid(shizuku)=" + safePid(p));
        Thread pump = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    java.io.BufferedReader r = new java.io.BufferedReader(
                            new java.io.InputStreamReader(p.getInputStream()));
                    String l;
                    while ((l = r.readLine()) != null) {
                        DshLog.line(l);
                        if (l.contains("dsh web: http")) {
                            DshRuntime.get().appendLog(l);
                            DshRuntime.get().setState(DshRuntime.STATE_RUNNING, "运行中");
                        }
                    }
                    int code = p.waitFor();
                    DshLog.line("dsh(shizuku) exited with code " + code);
                    DshRuntime.get().setState(DshRuntime.STATE_ERROR, "dsh 已退出（code=" + code + "）");
                } catch (Throwable t) {
                    DshLog.throwable("[shizuku] pump", t);
                }
            }
        }, "dsh-shizuku-pump");
        pump.setDaemon(true);
        pump.start();
    }

    private static String safePid(Process p) {
        try {
            return String.valueOf(p.hashCode());
        } catch (Throwable t) {
            return "?";
        }
    }

    // ------------------------------------------------------------------
    // proot fallback (used only when no root is available)
    // ------------------------------------------------------------------

    private void runDiagnostics(File rootfs) {
        String nativeLib = getApplicationInfo().nativeLibraryDir;
        String proot = new File(nativeLib, "libproot.so").getAbsolutePath();
        String rf = rootfs.getAbsolutePath();

        DshLog.line("[diag] ---- probes start ----");
        probe("sh-forkexec", new String[]{
                proot, "-r", rf, "-0", "/bin/sh", "-c", "/bin/echo C"}, 15000);
        probe("node-basic", new String[]{
                proot, "-r", rf, "-0", "/usr/local/bin/node", "-e", "console.log('NODE_OK')"}, 20000);
        probe("node-child", new String[]{
                proot, "-r", rf, "-0", "/usr/local/bin/node", "-e",
                "require('child_process').execFileSync('/bin/echo',['CHILD_OK'])"}, 25000);
        DshLog.line("[diag] ---- probes end ----");
    }

    private int probe(String label, String[] argv, int timeoutMs) {
        String nativeLib = getApplicationInfo().nativeLibraryDir;
        File tmp = new File(getFilesDir(), "rootfs/tmp");
        tmp.mkdirs();
        DshLog.line("[diag] " + label + "> " + join(java.util.Arrays.asList(argv)));
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.clear();
            env.put("PROOT_TMP_DIR", tmp.getAbsolutePath());
            env.put("PROOT_NO_SECCOMP", "1");
            env.put("PROOT_LOADER", new File(nativeLib, "libproot_loader.so").getAbsolutePath());
            env.put("LD_LIBRARY_PATH", nativeLib);
            p = pb.start();
            final Process fp = p;
            final boolean[] finished = {false};
            Thread watchdog = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(timeoutMs);
                    } catch (InterruptedException ignored) {
                    }
                    if (!finished[0]) {
                        DshLog.line("[diag] " + label + " TIMEOUT after " + timeoutMs + "ms -> killing");
                        fp.destroy();
                    }
                }
            });
            watchdog.setDaemon(true);
            watchdog.start();

            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            int count = 0;
            while ((line = r.readLine()) != null) {
                DshLog.line("[diag:" + label + "] " + line);
                if (++count >= 200) {
                    break;
                }
            }
            int code = p.waitFor();
            finished[0] = true;
            DshLog.line("[diag] " + label + " exit=" + code);
            return code;
        } catch (Throwable t) {
            DshLog.throwable("[diag] " + label, t);
            return -999;
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    private void startDsh(File rootfs) throws IOException, InterruptedException {
        DshRuntime rt = DshRuntime.get();
        rt.setState(DshRuntime.STATE_STARTING, "正在启动 DeepSeek Harness…");

        String nativeLib = getApplicationInfo().nativeLibraryDir;
        File proot = new File(nativeLib, "libproot.so");
        if (!proot.exists()) {
            throw new IOException("proot missing at " + proot);
        }

        File tmp = new File(rootfs, "tmp");
        tmp.mkdirs();
        new File(rootfs, "proc").mkdirs();
        new File(rootfs, "sys").mkdirs();
        new File(rootfs, "root").mkdirs();

        // 启动前修复 profile（删掉解析不到的插件条目），否则一个缺失插件会拖垮整个启动
        runRepairProot(rootfs);

        List<String> cmd = new ArrayList<>();
        cmd.add(proot.getAbsolutePath());
        cmd.add("-r");
        cmd.add(rootfs.getAbsolutePath());
        cmd.add("-0");
        cmd.add("-w");
        cmd.add("/root");
        // 不再使用 --link2symlink：它在不支持硬链接的 fuseblk（共享存储）上
        // 会先改名再链接失败，导致源文件“消失”（数据丢失），并在 f2fs 上留下
        // 重复的 .l2s.* 文件。去掉后 /root(f2fs) 走真实硬链接，共享存储上
        // link() 干净失败（EPERM）而不是丢文件名。
        cmd.add("--kill-on-exit");
        cmd.add("--kernel-release=5.15.0");
        cmd.add("-b");
        cmd.add("/dev");
        cmd.add("-b");
        cmd.add("/proc");
        cmd.add("-b");
        cmd.add("/sys");
        File shared = new File("/storage/emulated/0");
        if (shared.canRead()) {
            cmd.add("-b");
            cmd.add("/storage/emulated/0:/root/android");
        }
        cmd.add("/usr/local/bin/node");
        cmd.add("--expose-internals");
        cmd.add(resolveDshDir(rootfs) + "/node_modules/@deepseek-ai/dsh/lib/bin.js");
        cmd.add("web");
        cmd.add("--no-open");
        cmd.add("--host");
        cmd.add("127.0.0.1");
        cmd.add("--port");
        cmd.add("3080");

        // 环境不再交给 ProcessBuilder：引擎由 setsid 起来的独立脚本执行，环境必须在脚本里 export。
        List<String[]> envPairs = new ArrayList<>();
        envPairs.add(new String[]{"PROOT_TMP_DIR", tmp.getAbsolutePath()});
        envPairs.add(new String[]{"PROOT_NO_SECCOMP", "1"});
        envPairs.add(new String[]{"PROOT_LOADER", new File(nativeLib, "libproot_loader.so").getAbsolutePath()});
        envPairs.add(new String[]{"LD_LIBRARY_PATH", nativeLib});
        envPairs.add(new String[]{"HOME", "/root"});
        envPairs.add(new String[]{"USER", "root"});
        envPairs.add(new String[]{"LOGNAME", "root"});
        envPairs.add(new String[]{"SHELL", "/bin/sh"});
        envPairs.add(new String[]{"PATH", "/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"});
        envPairs.add(new String[]{"TERM", "xterm-256color"});
        envPairs.add(new String[]{"LANG", "C.UTF-8"});
        envPairs.add(new String[]{"LC_ALL", "C.UTF-8"});
        envPairs.add(new String[]{"DSH_HOME", "/root/.dsh"});
        envPairs.add(new String[]{"NODE_OPTIONS", "--max-old-space-size=2048"});
        envPairs.add(new String[]{"NARB_DISABLE_NATIVE_CACHE", "1"});

        rt.appendLog("cmd: " + join(cmd));
        rt.appendLog("env: PROOT_TMP_DIR=" + tmp.getAbsolutePath() + " nativeLib=" + nativeLib);

        // 与 root/chroot 路径同构：把引擎写成脚本，交给 setsid 以新会话拉起，stdout/stderr
        // 落到 engine.log 文件。理由见 writeRootScript / pump 的注释（EPIPE + 子进程身份两条致死通路）。
        File engineLog = new File(getFilesDir(), ENGINE_LOG_FILE);
        File inner = new File(getFilesDir(), ENGINE_SCRIPT_PROOT);
        rotateEngineLog(engineLog);
        prepareEngineLog(engineLog);
        writeProotScript(inner, rootfs, cmd, envPairs);
        String logPath = engineLog.getAbsolutePath();

        List<String> launcher = new ArrayList<>();
        launcher.add("/system/bin/sh");
        launcher.add("-c");
        // chmod 兜底（文件由 app 自己建，一般已够读）；末尾 & 让 launcher 立刻退出，
        // 引擎已在新会话里，不会随 launcher 结束而结束。
        launcher.add("chmod 666 " + shellQuote(logPath) + " 2>/dev/null; setsid /system/bin/sh "
                + shellQuote(inner.getAbsolutePath()) + " >> " + shellQuote(logPath)
                + " 2>&1 & echo launcher-exit-0");
        ProcessBuilder pb = new ProcessBuilder(launcher);
        pb.redirectErrorStream(true);
        rt.appendLog("proot launcher: setsid sh " + inner.getAbsolutePath());
        pump(pb.start());
    }

    /** 若共享存储里有 upgrade.mjs，则在 rootfs 内执行一次（成功后改名为 .done）。 */
    private void runUpgradeIfRequested(File rootfs, boolean root) {
        try {
            File src = new File("/storage/emulated/0/dsh-android/upgrade.mjs");
            if (!src.isFile()) {
                return;
            }
            File tmp = new File(rootfs, "tmp");
            tmp.mkdirs();
            copyFileTo(src, new File(tmp, "upgrade.mjs"));
            DshLog.line("[upgrade] running /tmp/upgrade.mjs (root=" + root + ")");
            int code = runGuestNode(rootfs, "/tmp/upgrade.mjs", root, "upgrade");
            DshLog.line("[upgrade] exit=" + code);
            if (code == 0) {
                src.renameTo(new File("/storage/emulated/0/dsh-android/upgrade.mjs.done"));
            }
        } catch (Throwable t) {
            DshLog.throwable("[upgrade]", t);
        }
    }

    /** 在 rootfs 内执行一个 node 脚本（root 用 chroot，否则 proot），输出进日志。 */
    private int runGuestNode(File rootfs, String guestScript, boolean root, String label) {
        try {
            String nativeLib = getApplicationInfo().nativeLibraryDir;
            ProcessBuilder pb;
            if (root) {
                String rf = rootfs.getAbsolutePath();
                String inner = "for d in proc sys dev root/android tmp; do mkdir -p '" + rf + "/$d'; done; "
                        + "mount -o rbind /dev '" + rf + "/dev' 2>/dev/null; "
                        + "mount -o bind /proc '" + rf + "/proc' 2>/dev/null; "
                        + "mount -o bind /sys '" + rf + "/sys' 2>/dev/null; "
                        + "mount -o bind /storage/emulated/0 '" + rf + "/root/android' 2>/dev/null; "
                        + "chroot '" + rf + "' "
                        + "/usr/bin/env -i HOME=/root PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin "
                        + "DSH_HOME=/root/.dsh NARB_DISABLE_NATIVE_CACHE=1 /usr/local/bin/node " + guestScript;
                List<String> cmd = new ArrayList<>();
                cmd.add(findSu());
                cmd.add("-c");
                cmd.add(inner);
                pb = new ProcessBuilder(cmd);
            } else {
                File proot = new File(nativeLib, "libproot.so");
                File tmp = new File(rootfs, "tmp");
                tmp.mkdirs();
                List<String> cmd = new ArrayList<>();
                cmd.add(proot.getAbsolutePath());
                cmd.add("-r");
                cmd.add(rootfs.getAbsolutePath());
                cmd.add("-0");
                cmd.add("-w");
                cmd.add("/root");
                cmd.add("-b");
                cmd.add("/storage/emulated/0:/root/android");
                cmd.add("-b");
                cmd.add("/dev");
                cmd.add("-b");
                cmd.add("/proc");
                cmd.add("-b");
                cmd.add("/sys");
                cmd.add("/usr/local/bin/node");
                cmd.add(guestScript);
                pb = new ProcessBuilder(cmd);
                Map<String, String> env = pb.environment();
                env.clear();
                env.put("PROOT_TMP_DIR", tmp.getAbsolutePath());
                env.put("PROOT_NO_SECCOMP", "1");
                env.put("PROOT_LOADER", new File(nativeLib, "libproot_loader.so").getAbsolutePath());
                env.put("LD_LIBRARY_PATH", nativeLib);
                env.put("HOME", "/root");
                env.put("DSH_HOME", "/root/.dsh");
                env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
                env.put("NARB_DISABLE_NATIVE_CACHE", "1");
            }
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) {
                DshLog.line("[" + label + "] " + line);
            }
            p.waitFor();
            return p.exitValue();
        } catch (Throwable t) {
            DshLog.throwable("[" + label + "]", t);
            return -1;
        }
    }

    private static void copyFileTo(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        FileInputStream in = new FileInputStream(src);
        try {
            FileOutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    /** 把共享存储里的 plugins.txt 拷进 rootfs 的 /tmp，供修复脚本读取。 */
    private void copyPluginRequest(File rootfs) {
        try {
            File src = new File("/storage/emulated/0/dsh-android/plugins.txt");
            if (!src.isFile()) {
                return;
            }
            File tmp = new File(rootfs, "tmp");
            tmp.mkdirs();
            File dst = new File(tmp, "plugins.txt");
            FileInputStream in = new FileInputStream(src);
            try {
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            DshLog.line("[repair] plugin request copied to " + dst);
        } catch (Throwable t) {
            DshLog.throwable("[repair] copyPluginRequest", t);
        }
    }

    /** proot 模式下先跑一次 profile 修复（单进程 exec，不涉及 shell fork）。 */
    private void runRepairProot(File rootfs) {
        try {
            String nativeLib = getApplicationInfo().nativeLibraryDir;
            File proot = new File(nativeLib, "libproot.so");
            File tmp = new File(rootfs, "tmp");
            tmp.mkdirs();
            List<String> cmd = new ArrayList<>();
            cmd.add(proot.getAbsolutePath());
            cmd.add("-r");
            cmd.add(rootfs.getAbsolutePath());
            cmd.add("-0");
            cmd.add("-w");
            cmd.add("/root");
            cmd.add("-b");
            cmd.add("/storage/emulated/0:/root/android");
            // git / pnpm 需要 /dev/null 等设备节点
            cmd.add("-b");
            cmd.add("/dev");
            cmd.add("-b");
            cmd.add("/proc");
            cmd.add("-b");
            cmd.add("/sys");
            String dshDir = resolveDshDir(rootfs);
            String repair = new File(new File(rootfs, dshDir.substring(1)), "repair-profile.mjs").isFile()
                    ? dshDir + "/repair-profile.mjs"
                    : "/opt/dsh/repair-profile.mjs";
            cmd.add("/usr/local/bin/node");
            cmd.add(repair);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.clear();
            env.put("PROOT_TMP_DIR", tmp.getAbsolutePath());
            env.put("PROOT_NO_SECCOMP", "1");
            env.put("PROOT_LOADER", new File(nativeLib, "libproot_loader.so").getAbsolutePath());
            env.put("LD_LIBRARY_PATH", nativeLib);
            env.put("HOME", "/root");
            env.put("DSH_HOME", "/root/.dsh");
            env.put("DSH_INSTALL_DIR", dshDir);
            env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
            Process p = pb.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String l;
            while ((l = r.readLine()) != null) {
                DshLog.line("[repair] " + l);
            }
            p.waitFor();
            DshLog.line("[repair] exit=" + p.exitValue());
        } catch (Throwable t) {
            DshLog.throwable("[repair] proot", t);
        }
    }


    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(p);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static String readText(File f) {
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            try {
                int n = in.read(buf);
                return n > 0 ? new String(buf, 0, n, "UTF-8") : "";
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return "";
        }
    }

    private static void writeText(File f, String s) throws IOException {
        File parent = f.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(s.getBytes("UTF-8"));
        } finally {
            out.close();
        }
    }

    private long assetLength(String name) {
        try {
            return getAssets().openFd(name).getLength();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static long pidOf(Process p) {
        try {
            java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return (Integer) f.get(p);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 统计目录树条目数（仅计数；软链不跟随），用于升级后核对安装目录规模。 */
    private static long countTree(File f) {
        long n = 0;
        java.util.ArrayDeque<File> q = new java.util.ArrayDeque<File>();
        q.add(f);
        while (!q.isEmpty()) {
            File cur = q.poll();
            n++;
            File[] kids = cur.listFiles();
            if (kids == null) {
                continue;
            }
            for (File k : kids) {
                n++;
                try {
                    StructStat st = Os.lstat(k.getAbsolutePath());
                    if (OsConstants.S_ISDIR(st.st_mode)) {
                        q.add(k);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return n;
    }

    private static void deleteRecursive(File f) {
        try {
            StructStat st = Os.lstat(f.getAbsolutePath());
            if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                f.delete();
                return;
            }
        } catch (Throwable t) {
            f.delete();
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursive(c);
            }
        }
        f.delete();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, "DeepSeek Harness", NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("Keeps the local DeepSeek Harness runtime alive.");
                nm.createNotificationChannel(channel);
            }
        }
    }

    private void startForegroundCompat() {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent, piFlags);

        builder.setContentTitle("DeepSeek Harness")
                .setContentText("本地运行环境正在后台运行")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setContentIntent(pi);

        Notification notification = builder.build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }
}