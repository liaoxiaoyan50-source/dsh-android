package ai.deepseek.dsh;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 引擎事件流客户端（2026-10-15 新建，照官方 MuxClient.kt 的协议实现）。
 *
 * <p><b>作用</b>：连引擎网关的多路复用 WebSocket
 * {@code ws://127.0.0.1:3080/api/remote.mux}，打开 {@code $events} 逻辑流，
 * 接收悬浮球面板需要的一切实时数据：
 * <ul>
 *   <li>{@code {type:"waterfall",event:"user-questions/request",…}} —— AI 提问待处理；</li>
 *   <li>{@code {type:"waterfall",event:"approval/request",…}} —— 权限审批待处理；</li>
 *   <li>{@code {type:"emit",event:"api-session/status",args:{…}}} —— 会话忙闲/工具调用状态。</li>
 * </ul>
 * 应答走 HTTP POST {@code /api/$events/result}（见 {@link #postEventResult}）。
 *
 * <p><b>协议事实</b>（对照官方注释，并经本机实测确认）：
 * <ul>
 *   <li>WS 升级要过引擎的 connection 鉴权栅栏 —— <b>必须带 cookie</b>（{@link EngineAuth}），
 *       否则 401（本机实测：不带 = 401，带 = 101 + ready 帧）；</li>
 *   <li>客户端唯一合法消息：{@code {type:"open",streamId,endpoint,payload}}
 *       与 {@code {type:"cancel",streamId}}；连上后必须先发 open，否则服务端不转发任何事件；</li>
 *   <li>服务端帧：{@code {type:"item",streamId,value}} / {@code {type:"end"}} / {@code {type:"error"}}；
 *       {@code $events} 的首个 item value 是 {@code {type:"ready",clientId,host}}；</li>
 *   <li>心跳：网关发 WS ping，客户端必须回 pong，否则被 terminate；</li>
 *   <li>服务端帧不掩码；客户端帧必须掩码。</li>
 * </ul>
 * 断线 1s 起指数退避（上限 10s）重连；{@link #close()} 终止。
 * 帧回调在客户端线程执行，调用方自行切主线程。
 */
public final class OverlayMux {

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 3080;
    private static final String PATH = "/api/remote.mux";
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_FRAME = 8 * 1024 * 1024;
    /** $events 流的 streamId（悬浮球专用）。 */
    public static final String STREAM_ID = "dsh-overlay-events";

    /** 帧回调。 */
    public interface FrameSink {
        void onFrame(String text);
    }

    private final FrameSink sink;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private volatile boolean authJustInvalidated;
    private volatile Socket socket;
    /** 当前连接的写通道（用于在同一条 WS 上发 RPC client-request）。 */
    private volatile OutputStream writer;
    private final ByteArrayOutputStream textBuf = new ByteArrayOutputStream();

    public OverlayMux(FrameSink sink) {
        this.sink = sink;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "dsh-overlay-mux");
        t.setDaemon(true);
        t.start();
    }

    public void close() {
        running.set(false);
        try {
            Socket s = socket;
            if (s != null) {
                s.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private void loop() {
        long backoff = 1000L;
        while (running.get()) {
            authJustInvalidated = false;
            try {
                connectAndServe();
                backoff = 1000L;
            } catch (Throwable t) {
                if (!running.get()) {
                    return;
                }
                DshLog.line("[mux] attempt failed: " + t.getMessage());
            }
            if (!running.get()) {
                return;
            }
            if (authJustInvalidated) {
                // 401/403 = cookie 过期或被拒。EngineAuth 那边已经作废缓存、下次
                // cookieHeader() 会立刻重新兑换（自适应退避 800ms 起），所以退避必须
                // 重置 —— 否则「立刻能重试」被这里的 10s 上限吃掉，面板白等 10 秒。
                // 真机日志（修前）：
                //   01:08:58.319 [auth] exchange: SocketTimeoutException: timeout
                //   01:08:59.857 [mux] handshake refused 401 -> invalidate cookie
                //   01:09:09.869 [auth] cookie obtained        ← 隔了 10 秒
                //   01:09:09.875 [mux] connected
                backoff = 1000L;
                DshLog.line("[mux] auth retry: backoff reset to 1s");
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException ie) {
                return;
            }
            backoff = Math.min(backoff * 2, 10_000L);
        }
    }

    private void connectAndServe() throws Exception {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(HOST, PORT), 3000);
        socket = s;

        byte[] keyBytes = new byte[16];
        new SecureRandom().nextBytes(keyBytes);
        // ⚠️ 必须用标准 base64（含 '==' padding）——照官方 MuxClient：
        //     Base64.encodeToString(bytes, Base64.NO_WRAP)
        // 上一版多加了 NO_PADDING（22 字符），网关校验 Sec-WebSocket-Key 时判为
        // 非法 → 握手 400 Bad Request（实测日志：handshake refused: HTTP/1.1 400）。
        String key = android.util.Base64.encodeToString(keyBytes, android.util.Base64.NO_WRAP);

        // 鉴权：带 cookie（否则 401）。不带 Origin/sec-fetch-site（多带头反而触发 Host 栅栏交叉校验失败）。
        String cookie = EngineAuth.cookieHeader();
        String cookieHeader = (cookie == null || cookie.length() == 0) ? "" : ("Cookie: " + cookie + "\r\n");

        OutputStream out = s.getOutputStream();
        out.write(("GET " + PATH + " HTTP/1.1\r\n"
                + "Host: " + HOST + ":" + PORT + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + cookieHeader
                + "\r\n").getBytes("US-ASCII"));
        out.flush();

        BufferedInputStream ins = new BufferedInputStream(s.getInputStream());
        String status = "";
        String accept = null;
        while (true) {
            String line = readLine(ins);
            if (line == null) {
                throw new Exception("handshake eof");
            }
            if (line.length() == 0) {
                break;
            }
            if (status.length() == 0) {
                status = line;
            } else {
                int ci = line.indexOf(':');
                if (ci > 0 && "sec-websocket-accept".equalsIgnoreCase(line.substring(0, ci).trim())) {
                    accept = line.substring(ci + 1).trim();
                }
            }
        }
        int code = statusCode(status);
        if (code != 101) {
            // 握手被拒：401/403 时丢弃缓存 cookie，下次重连前重新兑换
            if (code == 401 || code == 403) {
                DshLog.line("[mux] handshake refused " + code + " -> invalidate cookie");
                authJustInvalidated = true;   // 让 loop() 把退避重置为 1s（见 loop 注释）
                EngineAuth.invalidate();
            }
            throw new Exception("handshake refused: " + status);
        }
        if (accept != null && !accept.equals(expectedAccept(key))) {
            throw new Exception("bad sec-websocket-accept");
        }

        // 连上即开 $events 流（不发这句服务端不转发任何事件）
        String streamOpen = "{\"type\":\"open\",\"streamId\":\"" + STREAM_ID
                + "\",\"endpoint\":\"$events\",\"payload\":{\"args\":{}}}";
        sendFrame(out, 0x1, streamOpen.getBytes("UTF-8"));
        DshLog.line("[mux] connected (" + PATH + ", $events open)");

        writer = out;
        frameLoop(ins, out);
    }

    private static int statusCode(String statusLine) {
        try {
            String[] parts = statusLine.trim().split(" ");
            return parts.length < 2 ? 0 : Integer.parseInt(parts[1]);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String expectedAccept(String key) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-1");
        byte[] dig = d.digest((key + GUID).getBytes("US-ASCII"));
        // 同样必须是标准 base64（含 padding）——服务端返回的 Sec-WebSocket-Accept
        // 是标准形式，用 NO_PADDING 比对会永远不相等。
        return android.util.Base64.encodeToString(dig, android.util.Base64.NO_WRAP);
    }

    private static String readLine(BufferedInputStream ins) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        while (true) {
            int b = ins.read();
            if (b < 0) {
                return buf.size() == 0 ? null : buf.toString("US-ASCII");
            }
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buf.write(b);
            }
        }
        return buf.toString("US-ASCII");
    }

    private void frameLoop(BufferedInputStream ins, OutputStream out) throws Exception {
        while (running.get()) {
            int b0 = ins.read();
            if (b0 < 0) {
                throw new Exception("eof");
            }
            int b1 = ins.read();
            if (b1 < 0) {
                throw new Exception("eof");
            }
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126L) {
                int h = ins.read(), l = ins.read();
                if (h < 0 || l < 0) {
                    throw new Exception("eof");
                }
                len = ((long) (h & 0xFF) << 8) | (long) (l & 0xFF);
            } else if (len == 127L) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int b = ins.read();
                    if (b < 0) {
                        throw new Exception("eof");
                    }
                    len = (len << 8) | (long) (b & 0xFF);
                }
            }
            if (len > MAX_FRAME) {
                throw new Exception("frame too big: " + len);
            }
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                readN(ins, mask);
            }
            byte[] payload = new byte[(int) len];
            readN(ins, payload);
            if (mask != null) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] = (byte) (payload[i] ^ mask[i % 4]);
                }
            }
            if (opcode == 0x1) {
                textBuf.reset();
                textBuf.write(payload);
                if (fin) {
                    emitText();
                }
            } else if (opcode == 0x0) {
                textBuf.write(payload);
                if (fin) {
                    emitText();
                }
            } else if (opcode == 0x8) {
                sendFrame(out, 0x8, payload);
                throw new Exception("server close");
            } else if (opcode == 0x9) {
                sendFrame(out, 0xA, payload);   // ping -> pong（网关心跳）
            }
            // 0xA pong 忽略
        }
    }

    private void emitText() {
        try {
            String s = textBuf.toString("UTF-8");
            textBuf.reset();
            sink.onFrame(s);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 在同一条 WebSocket 上发一条 Remote RPC 请求（Typert client-request 信封）。
     *
     * <p>协议（dsh-client-connection 的 clientRequestSchema）：
     * <pre>{"type":"client-request","rpcId":"…","method":"…","payload":{…}}</pre>
     * 服务端回 {@code {"type":"server-response","rpcId":…,"result":…}}，同样从
     * {@link FrameSink} 出来（面板据 rpcId 关联即可）。
     *
     * @param method  形如 {@code session-controller.cancel}。
     * @param payload 参数对象。
     * @return 本次请求的 rpcId（用于关联响应）；无法发送时返回 null。
     */
    public String call(String method, org.json.JSONObject payload) {
        try {
            OutputStream out = writer;
            if (out == null) {
                DshLog.line("[mux] call skipped: 未连接 (" + method + ")");
                return null;
            }
            String rpcId = "panel-" + System.currentTimeMillis() + "-" + (int) (Math.random() * 10000);
            org.json.JSONObject env = new org.json.JSONObject();
            env.put("type", "client-request");
            env.put("rpcId", rpcId);
            env.put("method", method);
            env.put("payload", payload == null ? new org.json.JSONObject() : payload);
            sendFrame(out, 0x1, env.toString().getBytes("UTF-8"));
            DshLog.line("[mux] call " + method + " rpcId=" + rpcId);
            return rpcId;
        } catch (Throwable t) {
            DshLog.throwable("[mux] call " + method, t);
            return null;
        }
    }

    public boolean isConnected() {
        return writer != null;
    }

    private static void readN(BufferedInputStream ins, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = ins.read(buf, off, buf.length - off);
            if (n < 0) {
                throw new Exception("eof");
            }
            off += n;
        }
    }

    /** 客户端帧一律掩码（协议要求）。 */
    private static void sendFrame(OutputStream out, int opcode, byte[] payload) {
        try {
            byte[] mask = new byte[4];
            new SecureRandom().nextBytes(mask);
            ByteArrayOutputStream head = new ByteArrayOutputStream(8);
            head.write(0x80 | opcode);
            if (payload.length <= 125) {
                head.write(0x80 | payload.length);
            } else {
                head.write(0x80 | 126);
                head.write((payload.length >> 8) & 0xFF);
                head.write(payload.length & 0xFF);
            }
            head.write(mask);
            byte[] masked = new byte[payload.length];
            for (int i = 0; i < payload.length; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i % 4]);
            }
            synchronized (out) {
                out.write(head.toByteArray());
                out.write(masked);
                out.flush();
            }
        } catch (Throwable ignored) {
        }
    }
}
