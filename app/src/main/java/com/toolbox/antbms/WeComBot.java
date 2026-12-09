package com.toolbox.antbms;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Posts a markdown card to a 企业微信群机器人 webhook.
 *
 * The robot endpoint is https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=KEY and accepts
 * {"msgtype":"markdown","markdown":{"content":"..."}}; a successful call answers {"errcode":0}.
 * Requests leave on a single background thread so the UI thread never touches the socket.
 *
 * 针对企业微信限制的三重保护：
 *  1. 进程级 60 秒滑动窗口限流（上限 16 条/60s，最小间隔 3s），主动避免触碰企微 20 条/分钟红线；
 *  2. Markdown 内容按 UTF-8 字符边界安全截断至 4096 字节上限以内，杜绝 errcode=45002；
 *  3. 结构化解析 httpCode 与 errcode，捕获一切 Throwable 并保证回调必达，杜绝 inFlight 死锁。
 */
public final class WeComBot {

    public interface Callback {
        void onResult(boolean ok, String detail);
    }

    public interface ResultCallback {
        void onResult(Result result);
    }

    public static final int ERR_OK = 0;
    public static final int ERR_LOCAL_RATE_LIMIT = -429;
    public static final int ERR_NETWORK = -2;
    public static final int ERR_INVALID_KEY = -3;
    public static final int ERR_UNKNOWN = -999;

    /** 企业微信 Markdown content 官方上限 4096 UTF-8 字节，预留少量余量。 */
    public static final int MAX_MARKDOWN_BYTES = 3960;
    /** 企业微信单机器人 20 条/60 秒滑动窗口，本地控制在 16 条/60 秒留出安全缓冲。 */
    public static final long RATE_WINDOW_MS = 60_000L;
    public static final int MAX_SENDS_PER_WINDOW = 16;
    /** 连续两次实际网络请求最小间隔（60s / 20 = 3s），抑制瞬时突发连击。 */
    public static final long MIN_SEND_GAP_MS = 3_000L;

    private static final String ENDPOINT = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=";
    private static final int TIMEOUT_MS = 12000;
    private static final String TRUNCATE_SUFFIX = "\n> ...(内容超长已截断)";

    private static final Deque<Long> SEND_TIMESTAMPS = new ArrayDeque<>();

    /** 结构化推送结果，便于调用方精确区分限流、永久配置错误与普通网络波动。 */
    public static final class Result {
        public final boolean ok;
        public final int httpCode;
        public final int errcode;
        public final String detail;

        public Result(boolean ok, int httpCode, int errcode, String detail) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.errcode = errcode;
            this.detail = detail == null ? "" : detail;
        }

        /** 是否命中企业微信服务端限流（45009/45011/-1/HTTP 429）或本地滑动窗口保护。 */
        public boolean isRateLimited() {
            return httpCode == 429
                    || errcode == 45009
                    || errcode == 45011
                    || errcode == -1
                    || errcode == ERR_LOCAL_RATE_LIMIT;
        }

        /** 是否为服务端返回的限流（需触发 65 秒以上跨窗口冷却）。 */
        public boolean isServerRateLimited() {
            return httpCode == 429
                    || errcode == 45009
                    || errcode == 45011
                    || errcode == -1;
        }

        /** 是否为永久性配置错误（Key 错误、机器人被删/停用、不在群中或受企微 IP 白名单拦截）。 */
        public boolean isPermanent() {
            return errcode == ERR_INVALID_KEY
                    || errcode == 93000
                    || errcode == 93004
                    || errcode == 93008
                    || errcode == 40101
                    || errcode == 40008;
        }
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wecom-bot");
        t.setDaemon(true);
        return t;
    });

    /** Pulls the key out of whatever the user pasted: bare key, full URL, or URL with extra params. */
    public static String extractKey(String input) {
        if (input == null) return "";
        String s = input.trim();
        if (s.isEmpty()) return "";
        int idx = s.indexOf("key=");
        if (idx >= 0) {
            String rest = s.substring(idx + 4);
            int amp = rest.indexOf('&');
            return (amp >= 0 ? rest.substring(0, amp) : rest).trim();
        }
        if (s.startsWith("http://") || s.startsWith("https://")) {
            // 完整 URL 但未带 key= 参数时，只有末段本身符合密钥格式才提取，避免把 send 当成 key
            int q = s.indexOf('?');
            String path = q >= 0 ? s.substring(0, q) : s;
            int slash = path.lastIndexOf('/');
            String tail = slash >= 0 ? path.substring(slash + 1) : path;
            return looksLikeKey(tail) ? tail : "";
        }
        int slash = s.lastIndexOf('/');
        return (slash >= 0 ? s.substring(slash + 1) : s).trim();
    }

    public static boolean looksLikeKey(String key) {
        return key != null && key.length() >= 20 && key.length() <= 64 && key.matches("[A-Za-z0-9_-]+");
    }

    /**
     * 检查进程级 60 秒滑动窗口限流。
     *
     * @param nowMs  单调时钟毫秒数
     * @param record 允许发送时是否登记本次时间戳
     * @return 0 表示允许立即发送；>0 表示建议等待的毫秒数
     */
    public static synchronized long checkLocalRateLimit(long nowMs, boolean record) {
        while (!SEND_TIMESTAMPS.isEmpty() && nowMs - SEND_TIMESTAMPS.peekFirst() >= RATE_WINDOW_MS) {
            SEND_TIMESTAMPS.pollFirst();
        }
        if (!SEND_TIMESTAMPS.isEmpty()) {
            long sinceLast = nowMs - SEND_TIMESTAMPS.peekLast();
            if (sinceLast >= 0 && sinceLast < MIN_SEND_GAP_MS) {
                return MIN_SEND_GAP_MS - sinceLast;
            }
        }
        if (SEND_TIMESTAMPS.size() >= MAX_SENDS_PER_WINDOW) {
            long oldest = SEND_TIMESTAMPS.peekFirst();
            return Math.max(1000L, RATE_WINDOW_MS - (nowMs - oldest));
        }
        if (record) {
            SEND_TIMESTAMPS.addLast(nowMs);
        }
        return 0L;
    }

    /** 仅供单元测试重置静态滑动窗口状态。 */
    static synchronized void resetRateLimiterForTest() {
        SEND_TIMESTAMPS.clear();
    }

    /**
     * 按 UTF-8 字节长度安全截断 Markdown，确保不拆断中文字符或 Emoji 代理对，满足企微 4096 字节硬限制。
     */
    public static String truncateUtf8(String text, int maxBytes) {
        if (text == null) return "";
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length <= maxBytes) return text;

        byte[] suffixBytes = TRUNCATE_SUFFIX.getBytes(StandardCharsets.UTF_8);
        int budget = Math.max(0, maxBytes - suffixBytes.length);
        if (budget == 0) return "";

        int used = 0;
        int i = 0;
        int len = text.length();
        while (i < len) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            int utf8Len = utf8ByteCount(cp);
            if (used + utf8Len > budget) {
                break;
            }
            used += utf8Len;
            i += charCount;
        }
        return text.substring(0, i) + TRUNCATE_SUFFIX;
    }

    private static int utf8ByteCount(int cp) {
        if (cp <= 0x7F) return 1;
        if (cp <= 0x7FF) return 2;
        if (cp <= 0xFFFF) return 3;
        return 4;
    }

    private static long monotonicNowMs() {
        try {
            long v = SystemClock.elapsedRealtime();
            if (v > 0) return v;
        } catch (Throwable ignored) {
        }
        return System.nanoTime() / 1_000_000L;
    }

    public void send(String rawKeyOrUrl, String markdown, Callback callback) {
        send(rawKeyOrUrl, markdown, result -> {
            if (callback != null) callback.onResult(result.ok, result.detail);
        });
    }

    public void send(String rawKeyOrUrl, String markdown, ResultCallback callback) {
        final String key = extractKey(rawKeyOrUrl);
        if (!looksLikeKey(key)) {
            deliver(callback, new Result(false, 0, ERR_INVALID_KEY,
                    "Webhook 密钥格式不对，请粘贴完整地址或 36 位 key"));
            return;
        }
        long waitMs = checkLocalRateLimit(monotonicNowMs(), true);
        if (waitMs > 0) {
            long waitSec = Math.max(1L, (waitMs + 999L) / 1000L);
            deliver(callback, new Result(false, 0, ERR_LOCAL_RATE_LIMIT,
                    "本地频率保护（防企微45009）：请等 " + waitSec + " 秒"));
            return;
        }

        final String safeMarkdown = truncateUtf8(markdown == null ? "" : markdown, MAX_MARKDOWN_BYTES);
        try {
            worker.execute(() -> {
                HttpURLConnection conn = null;
                boolean delivered = false;
                try {
                    JSONObject markdownBody = new JSONObject();
                    markdownBody.put("content", safeMarkdown);
                    JSONObject payload = new JSONObject();
                    payload.put("msgtype", "markdown");
                    payload.put("markdown", markdownBody);
                    byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);

                    conn = (HttpURLConnection) new URL(ENDPOINT + key).openConnection();
                    conn.setUseCaches(false);
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(TIMEOUT_MS);
                    conn.setReadTimeout(TIMEOUT_MS);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setRequestProperty("Connection", "close");
                    conn.setFixedLengthStreamingMode(body.length);
                    try (OutputStream out = conn.getOutputStream()) {
                        out.write(body);
                        out.flush();
                    }

                    int code = conn.getResponseCode();
                    InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
                    StringBuilder sb = new StringBuilder();
                    if (stream != null) {
                        try (BufferedReader reader = new BufferedReader(
                                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = reader.readLine()) != null) sb.append(line);
                        }
                    }
                    String text = sb.toString();
                    if (code != 200) {
                        delivered = true;
                        deliver(callback, new Result(false, code, ERR_UNKNOWN,
                                code == 429 ? "HTTP 429 企微网关限流" : ("HTTP " + code + " " + text)));
                        return;
                    }
                    JSONObject answer = new JSONObject(text);
                    int errcode = answer.optInt("errcode", ERR_UNKNOWN);
                    if (errcode == 0) {
                        delivered = true;
                        deliver(callback, new Result(true, code, ERR_OK, "已推送"));
                    } else {
                        String errmsg = answer.optString("errmsg");
                        delivered = true;
                        deliver(callback, new Result(false, code, errcode, explainError(errcode, errmsg)));
                    }
                } catch (java.net.SocketTimeoutException e) {
                    delivered = true;
                    deliver(callback, new Result(false, 0, ERR_NETWORK, "网络超时：" + e.getMessage()));
                } catch (java.net.UnknownHostException e) {
                    delivered = true;
                    deliver(callback, new Result(false, 0, ERR_NETWORK, "网络不可用（DNS解析失败，请检查息屏电池限制）"));
                } catch (java.io.IOException e) {
                    delivered = true;
                    deliver(callback, new Result(false, 0, ERR_NETWORK, "网络错误：" + e.getMessage()));
                } catch (Throwable t) {
                    delivered = true;
                    deliver(callback, new Result(false, 0, ERR_UNKNOWN, "发送异常：" + t.getClass().getSimpleName() + " " + t.getMessage()));
                } finally {
                    if (conn != null) {
                        try {
                            conn.disconnect();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!delivered) {
                        deliver(callback, new Result(false, 0, ERR_UNKNOWN, "发送中断"));
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            deliver(callback, new Result(false, 0, ERR_UNKNOWN, "发送队列已关闭"));
        } catch (Throwable t) {
            deliver(callback, new Result(false, 0, ERR_UNKNOWN, "提交发送异常：" + t.getMessage()));
        }
    }

    /** 将企业微信常见错误码翻译为直观中文说明，方便排查限流或机器人配置问题。 */
    public static String explainError(int errcode, String errmsg) {
        String base = "errcode=" + errcode;
        switch (errcode) {
            case 45009:
            case 45011:
                return base + " 触发企微频率限制(20条/分)";
            case -1:
                return base + " 企微系统繁忙，稍后重试";
            case 45002:
                return base + " 消息超过4096字节限制";
            case 93000:
                return base + " webhook无效或机器人已被移出群";
            case 93004:
                return base + " 机器人已被停用";
            case 93008:
                return base + " 不在群中或受企微IP白名单限制";
            case 40101:
                return base + " webhook凭证无效";
            default:
                return errmsg == null || errmsg.isEmpty() ? base : (base + " " + errmsg);
        }
    }

    private void deliver(ResultCallback callback, Result result) {
        if (callback == null) return;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) {
                Handler h = new Handler(looper);
                if (h.post(() -> callback.onResult(result))) {
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        callback.onResult(result);
    }

    /** 兼容旧版基于文本的限流判定。 */
    public static boolean isRateLimited(String detail) {
        return detail != null && (detail.contains("45009") || detail.contains("45011") || detail.contains("HTTP 429"));
    }

    /** 兼容旧版基于文本的永久错误判定。 */
    public static boolean isPermanent(String detail) {
        return detail != null && (detail.contains("40101")
                || detail.contains("93000")
                || detail.contains("93004")
                || detail.contains("93008"));
    }

    /** The card that lands in the group chat; the text itself lives in PushCard so it stays testable. */
    public static String buildMarkdown(BmsReading r, boolean inverted, String source) {
        return PushCard.markdown(r, inverted, source);
    }

    public void shutdown() {
        worker.shutdownNow();
    }
}
