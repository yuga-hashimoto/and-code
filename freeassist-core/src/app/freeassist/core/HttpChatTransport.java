package app.freeassist.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** OpenAI-compatible /chat/completions over HttpURLConnection (works on Android and JVM). */
public final class HttpChatTransport implements ChatTransport {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_BODY_CHARS = 2_000_000;

    public Response send(ProviderAccount a, String apiKey, List<ChatMessage> messages) {
        HttpURLConnection c = null;
        try {
            String base = a.baseUrl.endsWith("/") ? a.baseUrl.substring(0, a.baseUrl.length() - 1) : a.baseUrl;
            c = (HttpURLConnection) new URL(base + "/chat/completions").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(15_000);
            c.setReadTimeout(120_000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Authorization", "Bearer " + apiKey);

            byte[] body = buildRequest(a.model, messages).getBytes(UTF8);
            OutputStream out = c.getOutputStream();
            try { out.write(body); } finally { out.close(); }

            int status = c.getResponseCode();
            InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream();
            String text = in == null ? "" : readAll(in);
            Long retry = parseRetryAfter(c.getHeaderField("Retry-After"));

            if (status >= 200 && status < 300) {
                String content = extractContent(text);
                if (content == null) return new Response(502, null, "", "Unreadable response from provider");
                return new Response(status, retry, content, "");
            }
            return new Response(status, retry, "", shorten(text));
        } catch (IOException e) {
            return new Response(0, null, "", "Network error: " + e.getClass().getSimpleName());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static String buildRequest(String model, List<ChatMessage> messages) {
        List<Object> msgs = new ArrayList<Object>();
        for (ChatMessage m : messages) {
            Map<String, Object> o = new LinkedHashMap<String, Object>();
            o.put("role", m.role);
            o.put("content", m.content);
            msgs.add(o);
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("model", model);
        req.put("messages", msgs);
        req.put("stream", Boolean.FALSE);
        return Json.write(req);
    }

    /** choices[0].message.content, or null if the response does not have that shape. */
    static String extractContent(String responseBody) {
        try {
            Map<String, Object> root = Json.asMap(Json.parse(responseBody));
            List<Object> choices = root == null ? null : Json.asList(root.get("choices"));
            if (choices == null || choices.isEmpty()) return null;
            Map<String, Object> first = Json.asMap(choices.get(0));
            Map<String, Object> msg = first == null ? null : Json.asMap(first.get("message"));
            return Json.str(msg, "content", null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Retry-After in whole seconds; HTTP-date form is not parsed (returns null). */
    static Long parseRetryAfter(String header) {
        if (header == null) return null;
        try {
            long v = Long.parseLong(header.trim());
            return v >= 0 ? Long.valueOf(v) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String shorten(String s) {
        String t = s.replace('\n', ' ').trim();
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    private static String readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > MAX_BODY_CHARS) break;
            }
            return new String(bos.toByteArray(), UTF8);
        } finally {
            in.close();
        }
    }
}
