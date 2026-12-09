package com.toolbox.antbms;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Posts a markdown card to a 企业微信群机器人 webhook.
 *
 * The robot endpoint is https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=KEY and accepts
 * {"msgtype":"markdown","markdown":{"content":"..."}}; a successful call answers {"errcode":0}.
 * Requests leave on a single background thread so the UI thread never touches the socket.
 */
public final class WeComBot {

    public interface Callback {
        void onResult(boolean ok, String detail);
    }

    private static final String ENDPOINT = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=";
    private static final int TIMEOUT_MS = 12000;

    private final Handler main = new Handler(Looper.getMainLooper());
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
            return amp >= 0 ? rest.substring(0, amp) : rest;
        }
        int slash = s.lastIndexOf('/');
        return slash >= 0 ? s.substring(slash + 1) : s;
    }

    public static boolean looksLikeKey(String key) {
        return key != null && key.length() >= 20 && key.matches("[A-Za-z0-9_-]+");
    }

    public void send(String rawKeyOrUrl, String markdown, Callback callback) {
        final String key = extractKey(rawKeyOrUrl);
        if (!looksLikeKey(key)) {
            deliver(callback, false, "Webhook 密钥格式不对，应为一串 30 位左右的字符");
            return;
        }
        worker.execute(() -> {
            HttpURLConnection conn = null;
            try {
                JSONObject markdownBody = new JSONObject();
                markdownBody.put("content", markdown);
                JSONObject payload = new JSONObject();
                payload.put("msgtype", "markdown");
                payload.put("markdown", markdownBody);
                byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);

                conn = (HttpURLConnection) new URL(ENDPOINT + key).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(TIMEOUT_MS);
                conn.setReadTimeout(TIMEOUT_MS);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Content-Length", String.valueOf(body.length));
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
                    deliver(callback, false, "HTTP " + code + " " + text);
                    return;
                }
                JSONObject answer = new JSONObject(text);
                int errcode = answer.optInt("errcode", -1);
                if (errcode == 0) {
                    deliver(callback, true, "已推送");
                } else {
                    deliver(callback, false, "errcode=" + errcode + " " + answer.optString("errmsg"));
                }
            } catch (java.net.SocketTimeoutException e) {
                deliver(callback, false, "超时：" + e.getMessage());
            } catch (java.net.UnknownHostException e) {
                deliver(callback, false, "网络不可用");
            } catch (java.io.IOException e) {
                deliver(callback, false, "网络错误：" + e.getMessage());
            } catch (Exception e) {
                deliver(callback, false, String.valueOf(e.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private void deliver(Callback callback, boolean ok, String detail) {
        if (callback == null) return;
        main.post(() -> callback.onResult(ok, detail));
    }

    /** 45009 is the robot's own rate limit; the caller should slow down rather than retry. */
    public static boolean isRateLimited(String detail) {
        return detail != null && detail.contains("45009");
    }

    /** 40101 / 93000 mean the webhook itself is wrong; retrying will never help. */
    public static boolean isPermanent(String detail) {
        return detail != null && (detail.contains("40101") || detail.contains("93000"));
    }

    /** The card that lands in the group chat; the text itself lives in PushCard so it stays testable. */
    public static String buildMarkdown(BmsReading r, boolean inverted, String source) {
        return PushCard.markdown(r, inverted, source);
    }

    public void shutdown() {
        worker.shutdownNow();
    }
}
