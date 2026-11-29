package ai.deepseek.dsh;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide state shared between the UI (MainActivity) and the bootstrap
 * service (DshService). Both live in the same process, so a simple singleton
 * with a listener list is enough to keep the UI in sync.
 */
public final class DshRuntime {

    public interface Listener {
        void onChanged();
    }

    public static final int STATE_IDLE = 0;
    public static final int STATE_EXTRACTING = 1;
    public static final int STATE_STARTING = 2;
    public static final int STATE_RUNNING = 3;
    public static final int STATE_STOPPED = 4;
    public static final int STATE_ERROR = 5;

    private static final DshRuntime INSTANCE = new DshRuntime();

    public static DshRuntime get() {
        return INSTANCE;
    }

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final StringBuilder log = new StringBuilder();

    private volatile int state = STATE_IDLE;
    private volatile String message = "准备中…";
    private volatile String url = null;
    private volatile int progress = -1;

    private DshRuntime() {
    }

    public void addListener(Listener l) {
        if (!listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public int getState() {
        return state;
    }

    public String getMessage() {
        return message;
    }

    public String getUrl() {
        return url;
    }

    public int getProgress() {
        return progress;
    }

    public String getLog() {
        return log.toString();
    }

    /** Re-emit the buffered in-memory log to the file sinks (after a sink appears). */
    public synchronized void flushToLogFile() {
        String content = log.toString();
        if (content.length() == 0) {
            return;
        }
        DshLog.line("[buffered log follows]");
        for (String l : content.split("\n")) {
            DshLog.line(l);
        }
    }

    synchronized void setState(int s, String msg) {
        state = s;
        message = msg;
        if (s != STATE_EXTRACTING) {
            progress = -1;
        }
        DshLog.line("[state] " + stateName(s) + " - " + msg);
        fire();
    }

    synchronized void setProgress(int p) {
        progress = p;
        fire();
    }

    synchronized void setUrl(String u) {
        url = u;
        fire();
    }

    synchronized void appendLog(String line) {
        log.append(line).append('\n');
        if (log.length() > 60000) {
            log.delete(0, log.length() - 40000);
        }
        DshLog.line(line);
        fire();
    }

    synchronized void reset() {
        state = STATE_IDLE;
        message = "准备中…";
        url = null;
        progress = -1;
        log.setLength(0);
        fire();
    }

    private void fire() {
        for (Listener l : listeners) {
            try {
                l.onChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String stateName(int s) {
        switch (s) {
            case STATE_IDLE:
                return "IDLE";
            case STATE_EXTRACTING:
                return "EXTRACTING";
            case STATE_STARTING:
                return "STARTING";
            case STATE_RUNNING:
                return "RUNNING";
            case STATE_STOPPED:
                return "STOPPED";
            case STATE_ERROR:
                return "ERROR";
            default:
                return "UNKNOWN";
        }
    }
}
