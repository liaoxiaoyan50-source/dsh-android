package ai.deepseek.dsh;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

/**
 * 开机自启（2026-11-29 新增，保活 v2 的「自启」半边）。
 *
 * <p><b>为什么需要</b>：2026-11-29 真机审计确认，本壳 AndroidManifest 没有
 * BOOT_COMPLETED receiver —— 手机重启后引擎没人拉起，直到用户手动打开 App。
 * 旧「保活」（引擎 setsid 解耦 + START_STICKY + 复用活引擎）只保证引擎
 * <b>跨 App 存活</b>，跨<b>重启</b>是空的。
 *
 * <p><b>用户诉求</b>（原话）：旧保活「导致我想重启引擎都重启不了」，要求换一种。
 * v2 的拆法：
 *   · 引擎跨 App 存活 —— 原样保留（setsid 解耦、onDestroy 不杀引擎）；
 *   · 开机自启 —— 本 receiver 补上；
 *   · 死亡自愈 —— DshService 的 keeper 线程（有界重试）；
 *   · 手动重启 —— restart 链加「杀后确认」，保证点了就是真的重启。
 *
 * <p><b>与用户意图不打架</b>：引导页「关闭引擎」（stop action）会写偏好
 * {@code engineAutoStart=false}，本 receiver 看到该偏好就不拉起 ——
 * 用户明确关掉的引擎，重启手机后保持关闭；下次打开 App（默认分支）再拉起并写回 true。
 *
 * <p><b>系统约定（非 bug，写清楚免得被当故障排查）</b>：Android 对新安装且
 * 从未启动过的应用置 stopped state，收不到 BOOT_COMPLETED —— 装完至少手动
 * 打开一次 App，开机自启才会生效。
 */
public class DshBootReceiver extends BroadcastReceiver {
    private static final String TAG = "dsh-boot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        SharedPreferences sp = context.getSharedPreferences("dsh-shell", Context.MODE_PRIVATE);
        if (!sp.getBoolean("engineAutoStart", true)) {
            Log.i(TAG, "boot: engineAutoStart=false（用户显式关闭过引擎），不拉起");
            return;
        }
        Log.i(TAG, "boot: BOOT_COMPLETED -> 拉起 DshService（开机自启）");
        Intent svc = new Intent(context, DshService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            // 后台启动前台服务必须走 startForegroundService（O+ 强制）；
            // DshService.onStartCommand 第一行就 startForegroundCompat()，不会超时。
            context.startForegroundService(svc);
        } else {
            context.startService(svc);
        }
    }
}
