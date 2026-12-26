package ru.miacomsoft.parorama;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import ru.miacomsoft.scrcpy.server.RelayServer;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Reverse HTTP proxy from the public signalling server to a web server inside
 * the Android device.
 *
 * <p>The URL is {@code http://device:password@server:8000/web/<device>/<port>/}.
 * The browser request is sent through the Scrcpy relay as a raw TCP tunnel to
 * {@code 127.0.0.1:<port>} on Android.  Root-relative URLs in HTML/CSS/JS/JSON
 * responses are rewritten to the proxy prefix so the Android web interface
 * behaves as if it were opened from the local network.</p>
 */
final class WebProxy {
    private static final String AUTH_COOKIE = "cv60web";
    private static final long SESSION_TTL_MS = 60L * 60L * 1000L;
    private static final int MAX_REQUEST_BODY = 64 * 1024 * 1024;
    private static final int MAX_TEXT_BODY = 32 * 1024 * 1024;

    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "proxy-connection");

    private static final Pattern QUOTED_ROOT = Pattern.compile(
            "([\"'`])(/(?!/)[^\"'`\\r\\n\\s,;]+)\\1");
    private static final Pattern QUOTED_ROOT_ESCAPED = Pattern.compile(
            "([\"'`])(\\\\/(?!/)[^\"'`\\r\\n\\s,;]+)\\1");
    private static final Pattern QUOTED_LOCAL = Pattern.compile(
            "([\"'`])https?://(?:127\\.0\\.0\\.1|localhost|\\[::1\\])(?::\\d+)?"
                    + "(/[^\"'`\\r\\n]*)?\\1",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern UNQUOTED_HTML = Pattern.compile(
            "(?i)(href|src|action|poster|data-src)\\s*=\\s*(/(?!/)[^\\s>]+)");
    private static final Pattern HTML_ROOT = Pattern.compile(
            "(?i)(href|src|action|poster)\\s*=\\s*([\"'])/(\\2)");
    private static final Pattern CSS_URL = Pattern.compile(
            "(?i)url\\(\\s*(/(?!/)[^)]*)\\)");

    private final Map<String, WebSession> sessions = new ConcurrentHashMap<>();
    private volatile RelayServer relay;

    private static final class WebSession {
        final String device;
        final int port;
        final long expiresAt;

        WebSession(String device, int port) {
            this.device = device;
            this.port = port;
            this.expiresAt = System.currentTimeMillis() + SESSION_TTL_MS;
        }
    }

    private static final class WebTarget {
        final String device;
        final String rawDevice;
        final int port;
        final String prefix;
        final String restPath;

        WebTarget(String device, String rawDevice, int port, String prefix,
                  String restPath) {
            this.device = device;
            this.rawDevice = rawDevice;
            this.port = port;
            this.prefix = prefix;
            this.restPath = restPath;
        }
    }

    private static final class Credentials {
        final String user;
        final String password;
        final boolean queryAuth;

        Credentials(String user, String password, boolean queryAuth) {
            this.user = user;
            this.password = password;
            this.queryAuth = queryAuth;
        }
    }

    private static final class ResponseHead {
        int status;
        final List<String[]> headers = new ArrayList<>();
        boolean chunked;
        long contentLength = -1;
        String contentType = "";
        String contentEncoding = "";
    }

    private static final class TooLargeException extends IOException {
        TooLargeException(String message) {
            super(message);
        }
    }

    void setRelayServer(RelayServer relay) {
        this.relay = relay;
    }

    void handle(HttpExchange exchange) throws IOException {
        try {
            handleInternal(exchange);
        } catch (Exception e) {
            if (exchange.getResponseCode() == -1) {
                sendPlain(exchange, 502, "Web proxy error: " + e.getMessage());
            } else {
                try {
                    exchange.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void handleInternal(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String rawPath = exchange.getRequestURI().getRawPath();
        String rawQuery = exchange.getRequestURI().getRawQuery();
        WebTarget target = parseTarget(rawPath);
        if (target == null) {
            sendPlain(exchange, 404, "Web target not found");
            return;
        }
        if (target.restPath == null) {
            String location = rawPath + "/" + (rawQuery == null || rawQuery.isEmpty()
                    ? "" : "?" + rawQuery);
            exchange.getResponseHeaders().set("Location", location);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }
        String upgrade = exchange.getRequestHeaders().getFirst("Upgrade");
        if (upgrade != null && !upgrade.isEmpty()) {
            sendPlain(exchange, 501, "WebSocket upgrade through the web proxy is not supported");
            return;
        }

        Map<String, String> query = parseQuery(rawQuery);
        Credentials credentials = parseCredentials(exchange, query);
        String cookieValue = cookieValue(exchange.getRequestHeaders(), AUTH_COOKIE);
        WebSession session = findSession(cookieValue, target.device, target.port);
        String authCookie = null;
        if (session == null) {
            if (credentials == null) {
                sendAuthRequired(exchange);
                return;
            }
            if (credentials.user != null && !credentials.user.isEmpty()
                    && !credentials.user.equals(target.device)) {
                sendPlain(exchange, 403, "Wrong device name");
                return;
            }
            RelayServer currentRelay = relay;
            if (currentRelay == null) {
                sendPlain(exchange, 503, "Relay is not ready");
                return;
            }
            if (!currentRelay.isAndroidRegistered(target.device)) {
                sendPlain(exchange, 404, "Android device is not connected");
                return;
            }
            if (!currentRelay.verifyAndroidPassword(target.device, credentials.password)) {
                sendPlain(exchange, 403, "Wrong device password");
                return;
            }
            String token = UUID.randomUUID().toString().replace("-", "");
            sessions.put(token, new WebSession(target.device, target.port));
            authCookie = AUTH_COOKIE + "=" + token + "; Path=" + target.prefix
                    + "/; HttpOnly; SameSite=Lax; Max-Age=3600";
        }

        byte[] requestBody = readRequestBody(exchange, method);
        String upstreamQuery = stripQueryParam(rawQuery, "auth");

        Socket tunnel = null;
        try {
            RelayServer currentRelay = relay;
            if (currentRelay == null) {
                sendPlain(exchange, 503, "Relay is not ready");
                return;
            }
            tunnel = currentRelay.openWebTunnel(target.device, target.port);
            tunnel.setSoTimeout(30000);
            String localOrigin = "http://127.0.0.1:" + target.port;
            writeUpstreamRequest(exchange, tunnel.getOutputStream(), method,
                    target, upstreamQuery, requestBody, localOrigin);

            BufferedInputStream input = new BufferedInputStream(tunnel.getInputStream());
            ResponseHead head = readResponseHead(input);
            if (head == null) {
                throw new IOException("empty web server response");
            }
            if (head.status == 101) {
                throw new IOException("WebSocket upgrade is not supported");
            }
            boolean noBody = "HEAD".equalsIgnoreCase(method)
                    || head.status == 204 || head.status == 304
                    || (head.status >= 100 && head.status < 200);
            boolean text = isText(head.contentType)
                    && (head.contentEncoding.isEmpty()
                    || "gzip".equalsIgnoreCase(head.contentEncoding)
                    || "deflate".equalsIgnoreCase(head.contentEncoding))
                    && (head.contentLength < 0 || head.contentLength <= MAX_TEXT_BODY);
            if (noBody) {
                writeResponseHeaders(exchange, head, target, authCookie, false, -1);
                exchange.sendResponseHeaders(head.status, -1);
                exchange.close();
                return;
            }
            if (text) {
                byte[] body = readBody(input, head.chunked, head.contentLength, MAX_TEXT_BODY);
                byte[] decoded = decodeBody(body, head.contentEncoding);
                Charset charset = charsetOf(head.contentType);
                String source = new String(decoded, charset);
                String rewritten = rewriteText(source, target.prefix, target.port);
                byte[] out = rewritten.getBytes(charset);
                writeResponseHeaders(exchange, head, target, authCookie, true, out.length);
                exchange.sendResponseHeaders(head.status, out.length);
                try (OutputStream response = exchange.getResponseBody()) {
                    response.write(out);
                }
                exchange.close();
                return;
            }
            writeResponseHeaders(exchange, head, target, authCookie, false, -1);
            long responseLength = head.chunked || head.contentLength < 0
                    ? 0 : head.contentLength;
            exchange.sendResponseHeaders(head.status, responseLength);
            try (OutputStream response = exchange.getResponseBody()) {
                copyBody(input, response, head.chunked, head.contentLength);
            }
            exchange.close();
        } finally {
            if (tunnel != null) {
                try {
                    tunnel.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private WebTarget parseTarget(String rawPath) {
        if (rawPath == null || !rawPath.startsWith("/web/")) {
            return null;
        }
        String after = rawPath.substring(5);
        int slash = after.indexOf('/');
        if (slash <= 0) {
            return null;
        }
        String deviceRaw = after.substring(0, slash);
        String remainder = after.substring(slash + 1);
        int second = remainder.indexOf('/');
        String portRaw;
        String restPath;
        if (second < 0) {
            portRaw = remainder;
            restPath = null;
        } else {
            portRaw = remainder.substring(0, second);
            restPath = remainder.substring(second);
        }
        int port;
        try {
            port = Integer.parseInt(portRaw);
        } catch (Exception e) {
            return null;
        }
        if (port < 1 || port > 65535) {
            return null;
        }
        String device = decode(deviceRaw);
        if (device.isEmpty()) {
            return null;
        }
        String prefix = "/web/" + deviceRaw + "/" + portRaw;
        return new WebTarget(device, deviceRaw, port, prefix, restPath);
    }

    private Credentials parseCredentials(HttpExchange exchange,
                                         Map<String, String> query) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            try {
                String decoded = new String(Base64.getDecoder().decode(
                        authorization.substring(6).trim()), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                if (colon >= 0) {
                    return new Credentials(decoded.substring(0, colon),
                            decoded.substring(colon + 1), false);
                }
            } catch (RuntimeException ignored) {
            }
        }
        String auth = query.get("auth");
        if (auth != null && !auth.isEmpty()) {
            try {
                String decoded = new String(Base64.getDecoder().decode(auth),
                        StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                if (colon >= 0) {
                    return new Credentials(decoded.substring(0, colon),
                            decoded.substring(colon + 1), true);
                }
            } catch (RuntimeException ignored) {
            }
        }
        return null;
    }

    private String cookieValue(Headers headers, String name) {
        List<String> values = headers.get("Cookie");
        if (values == null) {
            return null;
        }
        for (String value : values) {
            for (String part : value.split(";")) {
                String trimmed = part.trim();
                int equals = trimmed.indexOf('=');
                if (equals > 0 && trimmed.substring(0, equals).trim().equals(name)) {
                    return trimmed.substring(equals + 1).trim();
                }
            }
        }
        return null;
    }

    private String stripCookieValue(Headers headers, String name) {
        List<String> values = headers.get("Cookie");
        if (values == null) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (String value : values) {
            for (String part : value.split(";")) {
                String trimmed = part.trim();
                int equals = trimmed.indexOf('=');
                if (equals > 0 && trimmed.substring(0, equals).trim().equals(name)) {
                    continue;
                }
                if (!trimmed.isEmpty()) {
                    kept.add(trimmed);
                }
            }
        }
        return kept.isEmpty() ? null : String.join("; ", kept);
    }

    private WebSession findSession(String token, String device, int port) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        WebSession session = sessions.get(token);
        if (session == null) {
            return null;
        }
        if (session.expiresAt < System.currentTimeMillis()) {
            sessions.remove(token);
            return null;
        }
        if (!session.device.equals(device) || session.port != port) {
            return null;
        }
        return session;
    }

    private void writeUpstreamRequest(HttpExchange exchange, OutputStream output,
                                      String method, WebTarget target, String query,
                                      byte[] body, String localOrigin) throws IOException {
        StringBuilder head = new StringBuilder();
        String requestPath = target.restPath == null ? "/" : target.restPath;
        if (requestPath.isEmpty()) {
            requestPath = "/";
        }
        head.append(method).append(' ').append(requestPath);
        if (query != null && !query.isEmpty()) {
            head.append('?').append(query);
        }
        head.append(" HTTP/1.1\r\n");
        head.append("Host: 127.0.0.1:").append(target.port).append("\r\n");
        head.append("Connection: close\r\n");
        head.append("Accept-Encoding: identity\r\n");
        Headers headers = exchange.getRequestHeaders();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String name = entry.getKey();
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("host") || lower.equals("connection")
                    || lower.equals("accept-encoding") || lower.equals("authorization")
                    || lower.equals("content-length") || lower.equals("upgrade")
                    || lower.equals("expect") || HOP_BY_HOP.contains(lower)) {
                continue;
            }
            if (lower.equals("cookie")) {
                continue;
            }
            if (lower.equals("origin")) {
                head.append("Origin: ").append(localOrigin).append("\r\n");
                continue;
            }
            if (lower.equals("referer")) {
                String referer = entry.getValue().isEmpty() ? null : entry.getValue().get(0);
                String rewritten = rewriteReferer(referer, target, localOrigin);
                if (rewritten != null) {
                    head.append("Referer: ").append(rewritten).append("\r\n");
                }
                continue;
            }
            for (String value : entry.getValue()) {
                head.append(name).append(": ").append(value).append("\r\n");
            }
        }
        String cookies = stripCookieValue(headers, AUTH_COOKIE);
        if (cookies != null && !cookies.isEmpty()) {
            head.append("Cookie: ").append(cookies).append("\r\n");
        }
        if (body.length > 0 || "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method)) {
            head.append("Content-Length: ").append(body.length).append("\r\n");
        }
        head.append("\r\n");
        output.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body.length > 0) {
            output.write(body);
        }
        output.flush();
    }

    private String rewriteReferer(String referer, WebTarget target, String localOrigin) {
        if (referer == null || referer.isEmpty()) {
            return null;
        }
        try {
            URI uri = URI.create(referer);
            String path = uri.getRawPath();
            if (path != null && path.startsWith(target.prefix)) {
                String remainder = path.substring(target.prefix.length());
                if (remainder.isEmpty()) {
                    remainder = "/";
                }
                String result = localOrigin + remainder;
                if (uri.getRawQuery() != null) {
                    result += "?" + uri.getRawQuery();
                }
                return result;
            }
            if ("127.0.0.1".equals(uri.getHost()) || "localhost".equalsIgnoreCase(uri.getHost())) {
                return referer;
            }
        } catch (Exception ignored) {
        }
        return referer;
    }

    private byte[] readRequestBody(HttpExchange exchange, String method) throws IOException {
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            return new byte[0];
        }
        try (InputStream input = exchange.getRequestBody();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    if (output.size() + read > MAX_REQUEST_BODY) {
                        throw new TooLargeException("request body too large");
                    }
                    output.write(buffer, 0, read);
                }
            }
            return output.toByteArray();
        }
    }

    private ResponseHead readResponseHead(InputStream input) throws IOException {
        ResponseHead head = null;
        while (true) {
            String statusLine = readHttpLine(input);
            if (statusLine == null) {
                return null;
            }
            String[] parts = statusLine.split(" ", 3);
            if (parts.length < 2) {
                throw new IOException("bad web status line");
            }
            int status;
            try {
                status = Integer.parseInt(parts[1]);
            } catch (Exception e) {
                throw new IOException("bad web status code");
            }
            head = new ResponseHead();
            head.status = status;
            String line;
            while ((line = readHttpLine(input)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                head.headers.add(new String[]{name, value});
            }
            if (status >= 100 && status < 200 && status != 101) {
                continue;
            }
            break;
        }
        for (String[] header : head.headers) {
            String lower = header[0].toLowerCase(Locale.ROOT);
            if (lower.equals("transfer-encoding")
                    && header[1].toLowerCase(Locale.ROOT).contains("chunked")) {
                head.chunked = true;
            } else if (lower.equals("content-length")) {
                try {
                    head.contentLength = Long.parseLong(header[1].trim());
                } catch (Exception ignored) {
                }
            } else if (lower.equals("content-type")) {
                head.contentType = header[1];
            } else if (lower.equals("content-encoding")) {
                head.contentEncoding = header[1].trim();
            }
        }
        return head;
    }

    private void writeResponseHeaders(HttpExchange exchange, ResponseHead head,
                                      WebTarget target, String authCookie,
                                      boolean textDecompressed, long responseLength)
            throws IOException {
        Headers response = exchange.getResponseHeaders();
        for (String[] header : head.headers) {
            String name = header[0];
            String lower = name.toLowerCase(Locale.ROOT);
            if (HOP_BY_HOP.contains(lower) || lower.equals("content-length")
                    || lower.equals("upgrade")) {
                continue;
            }
            if (textDecompressed && lower.equals("content-encoding")) {
                continue;
            }
            if (lower.equals("location")) {
                response.add(name, rewriteLocation(header[1], target));
                continue;
            }
            if (lower.equals("set-cookie")) {
                response.add(name, rewriteSetCookie(header[1], target));
                continue;
            }
            response.add(name, header[1]);
        }
        if (authCookie != null) {
            response.add("Set-Cookie", authCookie);
        }
        if (responseLength >= 0) {
            response.set("Content-Length", String.valueOf(responseLength));
        }
    }

    private String rewriteLocation(String location, WebTarget target) {
        if (location == null) {
            return null;
        }
        String value = location.trim();
        if (value.startsWith("/") && !value.startsWith("//")) {
            return target.prefix + value;
        }
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            if (host != null && ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))
                    && (uri.getPort() < 0 || uri.getPort() == target.port)) {
                String result = target.prefix + (uri.getRawPath() == null
                        || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath());
                if (uri.getRawQuery() != null) {
                    result += "?" + uri.getRawQuery();
                }
                if (uri.getRawFragment() != null) {
                    result += "#" + uri.getRawFragment();
                }
                return result;
            }
        } catch (Exception ignored) {
        }
        return value;
    }

    private String rewriteSetCookie(String value, WebTarget target) {
        if (value == null) {
            return null;
        }
        String[] parts = value.split(";");
        List<String> kept = new ArrayList<>();
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (lower.startsWith("domain=")) {
                continue;
            }
            if (lower.startsWith("path=")) {
                String path = trimmed.substring(5).trim();
                if (path.isEmpty() || "/".equals(path)) {
                    kept.add("Path=" + target.prefix + "/");
                } else if (path.startsWith("/")) {
                    kept.add("Path=" + target.prefix + path);
                } else {
                    kept.add("Path=" + target.prefix + "/" + path);
                }
            } else {
                kept.add(trimmed);
            }
        }
        return String.join("; ", kept);
    }

    private String stripQueryParam(String rawQuery, String name) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (String part : rawQuery.split("&", -1)) {
            int equals = part.indexOf('=');
            String key = equals < 0 ? part : part.substring(0, equals);
            if (name.equals(decode(key))) {
                continue;
            }
            if (!part.isEmpty()) {
                kept.add(part);
            }
        }
        return kept.isEmpty() ? null : String.join("&", kept);
    }

    private byte[] readBody(InputStream input, boolean chunked, long contentLength,
                            int max) throws IOException {
        if (chunked) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            while (true) {
                String line = readHttpLine(input);
                if (line == null) {
                    throw new EOFException("chunked body ended early");
                }
                int semicolon = line.indexOf(';');
                String sizeText = (semicolon < 0 ? line : line.substring(0, semicolon)).trim();
                int size;
                try {
                    size = Integer.parseInt(sizeText, 16);
                } catch (Exception e) {
                    throw new IOException("bad chunk size");
                }
                if (size == 0) {
                    while (true) {
                        String trailer = readHttpLine(input);
                        if (trailer == null || trailer.isEmpty()) {
                            break;
                        }
                    }
                    break;
                }
                if (output.size() + size > max) {
                    throw new TooLargeException("text response too large");
                }
                byte[] buffer = new byte[size];
                readFully(input, buffer, 0, size);
                output.write(buffer);
                readHttpLine(input);
            }
            return output.toByteArray();
        }
        if (contentLength >= 0) {
            if (contentLength > max) {
                throw new TooLargeException("text response too large");
            }
            byte[] body = new byte[(int) contentLength];
            readFully(input, body, 0, body.length);
            return body;
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read > 0) {
                if (output.size() + read > max) {
                    throw new TooLargeException("text response too large");
                }
                output.write(buffer, 0, read);
            }
        }
        return output.toByteArray();
    }

    private void copyBody(InputStream input, OutputStream output, boolean chunked,
                          long contentLength) throws IOException {
        if (chunked) {
            while (true) {
                String line = readHttpLine(input);
                if (line == null) {
                    return;
                }
                int semicolon = line.indexOf(';');
                String sizeText = (semicolon < 0 ? line : line.substring(0, semicolon)).trim();
                int size;
                try {
                    size = Integer.parseInt(sizeText, 16);
                } catch (Exception e) {
                    return;
                }
                if (size == 0) {
                    while (true) {
                        String trailer = readHttpLine(input);
                        if (trailer == null || trailer.isEmpty()) {
                            break;
                        }
                    }
                    return;
                }
                byte[] buffer = new byte[Math.min(size, 8192)];
                int remaining = size;
                while (remaining > 0) {
                    int read = input.read(buffer, 0, Math.min(buffer.length, remaining));
                    if (read < 0) {
                        return;
                    }
                    output.write(buffer, 0, read);
                    remaining -= read;
                }
                readHttpLine(input);
            }
        }
        if (contentLength >= 0) {
            byte[] buffer = new byte[8192];
            long remaining = contentLength;
            while (remaining > 0) {
                int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    return;
                }
                output.write(buffer, 0, read);
                remaining -= read;
            }
            return;
        }
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read > 0) {
                output.write(buffer, 0, read);
            }
        }
    }

    private byte[] decodeBody(byte[] body, String encoding) throws IOException {
        if (encoding == null || encoding.isEmpty() || "identity".equalsIgnoreCase(encoding)) {
            return body;
        }
        InputStream input;
        if ("gzip".equalsIgnoreCase(encoding)) {
            input = new GZIPInputStream(new ByteArrayInputStream(body));
        } else if ("deflate".equalsIgnoreCase(encoding)) {
            input = new InflaterInputStream(new ByteArrayInputStream(body));
        } else {
            return body;
        }
        try (InputStream in = input;
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    out.write(buffer, 0, read);
                }
            }
            return out.toByteArray();
        }
    }

    private String rewriteText(String text, String prefix, int targetPort) {
        String result = text;
        result = replaceQuotedLocal(result, prefix);
        result = replaceQuotedRoot(result, prefix);
        result = replaceQuotedRootEscaped(result, prefix);
        result = replaceUnquotedHtml(result, prefix);
        result = replaceCssUrl(result, prefix);
        result = replaceHtmlRoot(result, prefix);
        return result;
    }

    private String replaceQuotedLocal(String text, String prefix) {
        Matcher matcher = QUOTED_LOCAL.matcher(text);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String quote = matcher.group(1);
            String path = matcher.group(2);
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    quote + prefix + path + quote));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private String replaceQuotedRoot(String text, String prefix) {
        Matcher matcher = QUOTED_ROOT.matcher(text);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String quote = matcher.group(1);
            String path = matcher.group(2);
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    quote + prefix + path + quote));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private String replaceQuotedRootEscaped(String text, String prefix) {
        Matcher matcher = QUOTED_ROOT_ESCAPED.matcher(text);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String quote = matcher.group(1);
            String path = matcher.group(2);
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    quote + prefix + path + quote));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private String replaceUnquotedHtml(String text, String prefix) {
        Matcher matcher = UNQUOTED_HTML.matcher(text);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    matcher.group(1) + "=" + prefix + matcher.group(2)));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private String replaceCssUrl(String text, String prefix) {
        Matcher matcher = CSS_URL.matcher(text);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    "url(" + prefix + matcher.group(1) + ")"));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private String replaceHtmlRoot(String text, String prefix) {
        Matcher matcher = HTML_ROOT.matcher(text);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String attr = matcher.group(1);
            String quote = matcher.group(2);
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    attr + "=" + quote + prefix + "/" + quote));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private boolean isText(String contentType) {
        if (contentType == null) {
            return false;
        }
        String type = contentType.toLowerCase(Locale.ROOT);
        int semicolon = type.indexOf(';');
        if (semicolon >= 0) {
            type = type.substring(0, semicolon).trim();
        }
        return type.startsWith("text/")
                || type.equals("application/javascript")
                || type.equals("application/x-javascript")
                || type.equals("application/json")
                || type.equals("application/xml")
                || type.equals("application/xhtml+xml")
                || type.equals("image/svg+xml")
                || type.equals("application/vnd.apple.mpegurl")
                || type.equals("audio/x-mpegurl");
    }

    private Charset charsetOf(String contentType) {
        if (contentType != null) {
            for (String part : contentType.split(";")) {
                String trimmed = part.trim();
                if (trimmed.toLowerCase(Locale.ROOT).startsWith("charset=")) {
                    String name = trimmed.substring(8).trim().replace("\"", "");
                    try {
                        return Charset.forName(name);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private void sendAuthRequired(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("WWW-Authenticate",
                "Basic realm=\"Huawei360 Web\"");
        sendPlain(exchange, 401, "Authentication required");
    }

    private void sendPlain(HttpExchange exchange, int status, String message) throws IOException {
        byte[] body = (message == null ? "" : message).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
        exchange.close();
    }

    private static void readFully(InputStream input, byte[] buffer, int offset, int length)
            throws IOException {
        int remaining = length;
        while (remaining > 0) {
            int read = input.read(buffer, offset, remaining);
            if (read < 0) {
                throw new EOFException("unexpected end of web response");
            }
            offset += read;
            remaining -= read;
        }
    }

    private static String readHttpLine(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int previous = -1;
        while (true) {
            int value = input.read();
            if (value < 0) {
                if (output.size() == 0) {
                    return null;
                }
                break;
            }
            if (value == '\n') {
                byte[] data = output.toByteArray();
                int length = data.length;
                if (length > 0 && data[length - 1] == '\r') {
                    length--;
                }
                return new String(data, 0, length, StandardCharsets.ISO_8859_1);
            }
            output.write(value);
            previous = value;
        }
        byte[] data = output.toByteArray();
        int length = data.length;
        if (length > 0 && data[length - 1] == '\r') {
            length--;
        }
        return new String(data, 0, length, StandardCharsets.ISO_8859_1);
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> result = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return result;
        }
        for (String part : rawQuery.split("&")) {
            int equals = part.indexOf('=');
            String key = equals < 0 ? part : part.substring(0, equals);
            String value = equals < 0 ? "" : part.substring(equals + 1);
            result.put(decode(key), decode(value));
        }
        return result;
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value == null ? "" : value, "UTF-8");
        } catch (Exception e) {
            return value == null ? "" : value;
        }
    }
}
