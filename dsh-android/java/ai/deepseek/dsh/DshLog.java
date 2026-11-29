package ai.deepseek.dsh;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Best-effort logger that mirrors the in-app log to one or more files. The app
 * always records to its private directory, and additionally to Android shared
 * storage when the storage permission has been granted, so the log can be
 * inspected without logcat.
 */
public final class DshLog {

    private static final Object LOCK = new Object();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private static final List<String> PATHS = new ArrayList<>();
    private static final List<FileWriter> WRITERS = new ArrayList<>();

    private static final String DEV_LOG_DIR = "/storage/emulated/0/Documents/dshdata/log";
    private static final SimpleDateFormat DAY = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
    private static volatile boolean devLogEnabled = false;

    private DshLog() {
    }

    /** D5: 开发者选项里的“调试日志”开关。开启后按天写入 Documents/dshdata/log。 */
    public static void setDevLog(boolean enabled) {
        devLogEnabled = enabled;
        if (enabled) {
            ensureDevSink();
        }
    }

    public static boolean isDevLogEnabled() {
        return devLogEnabled;
    }

    private static void ensureDevSink() {
        try {
            File dir = new File(DEV_LOG_DIR);
            dir.mkdirs();
            addSink(new File(dir, "dsh-" + DAY.format(new Date()) + ".log"));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 兜底 sink：{@code <filesDir>/dsh-log.txt}。
     *
     * <p>为什么需要（2026-10-16 实测发现）：sink 只由 {@code DshService.initLog()}
     * 注册，而<b>无障碍服务可能先于 DshService 被系统拉起</b>（系统绑定 a11y 服务时
     * 会把进程拉起来，这不以本壳的意愿为转移）。此时日志没有 sink，
     * {@code [a11y] service connected} 这类关键行会被直接丢掉 ——
     * 于是「服务连过几次」在日志里被系统性低估（实测全日志只有 3 次 connected，
     * 而进程重启了 253 次），给诊断埋了假象。
     */
    public static void ensureDefaultSink(android.content.Context ctx) {
        try {
            addSink(new File(ctx.getFilesDir(), "dsh-log.txt"));
        } catch (Throwable ignored) {
        }
    }

    public static void addSink(File target) {
        if (target == null) {
            return;
        }
        synchronized (LOCK) {
            String path = target.getAbsolutePath();
            if (PATHS.contains(path)) {
                return;
            }
            try {
                File parent = target.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                WRITERS.add(new FileWriter(target, true));
                PATHS.add(path);
            } catch (Throwable ignored) {
            }
        }
    }

    public static List<String> getPaths() {
        synchronized (LOCK) {
            return new ArrayList<>(PATHS);
        }
    }

    public static void line(String message) {
        if (devLogEnabled) {
            ensureDevSink();
        }
        String entry = TIME.format(new Date()) + "  " + message;
        synchronized (LOCK) {
            for (FileWriter w : WRITERS) {
                try {
                    w.write(entry);
                    w.write('\n');
                    w.flush();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static void throwable(String prefix, Throwable t) {
        if (t == null) {
            return;
        }
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        line(prefix + ": " + t + "\n" + sw.toString());
    }
}
