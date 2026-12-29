package dev.gymnow.ark;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Direct HTTPS client for api.arkkies.com/v2 with staged login cookies, epoch-guarded
 * serialized cookie persistence, gzip compression, bounded buffers, and strict host pinning.
 */
public final class ArkApiClient {
    public static final String API_ORIGIN = "https://api.arkkies.com";
    public static final String API_BASE = API_ORIGIN + "/v2";
    public static final String AUTH_BASE = API_BASE + "/auth/provider/public";

    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final Pattern FLOW_PATTERN = Pattern.compile("[a-fA-F0-9-]{16,80}");

    public interface Transport {
        HttpResponse execute(String method, String url, Map<String, String> headers, String bodyJson) throws IOException;
    }

    public interface CookiePersister {
        void save(Map<String, String> cookies);
    }

    public static final class HttpResponse {
        public final int status;
        public final String body;
        public final List<String> setCookies;

        public HttpResponse(int status, String body, List<String> setCookies) {
            this.status = status;
            this.body = body == null ? "" : body;
            this.setCookies = setCookies == null ? Collections.<String>emptyList() : setCookies;
        }
    }

    public static final class ApiException extends Exception {
        public final int status;
        public final String errorCode;
        public final boolean network;

        public ApiException(int status, String errorCode, String message, boolean network) {
            super(message);
            this.status = status;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.network = network;
        }

        public boolean isAuth() {
            return status == 401;
        }
    }

    public static final class AuthResult {
        public enum Type { SUCCESS, INVALID, LIMITED, VERIFICATION, MISMATCH, NETWORK, UNAVAILABLE, BLOCKED }
        public final Type type;
        public final String identity;
        public final String message;

        public AuthResult(Type type, String identity, String message) {
            this.type = type;
            this.identity = identity == null ? "" : identity;
            this.message = message == null ? "" : message;
        }
    }

    public static final class PassInfo {
        public final String id;
        public final String name;
        public final boolean isSubscription;

        public PassInfo(String id, String name, boolean isSubscription) {
            this.id = id;
            this.name = name;
            this.isSubscription = isSubscription;
        }
    }

    public static final class SlotInfo {
        public final String slotId;
        public final String outletId;
        public final String type;
        public final String requires;
        public final String start;
        public final String end;

        public SlotInfo(String slotId, String outletId, String type, String requires, String start, String end) {
            this.slotId = slotId;
            this.outletId = outletId;
            this.type = type;
            this.requires = requires;
            this.start = start;
            this.end = end;
        }
    }

    public static final class BookingInfo {
        public final String id;
        public final String outletId;
        public final String purposeType;
        public final String timeStart;
        public final String timeEnd;

        public BookingInfo(String id, String outletId, String purposeType, String timeStart, String timeEnd) {
            this.id = id;
            this.outletId = outletId;
            this.purposeType = purposeType;
            this.timeStart = timeStart;
            this.timeEnd = timeEnd;
        }
    }

    public static final class DoorInfo {
        public final String id;
        public final String name;

        public DoorInfo(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    public static final class BookingDetails {
        public final BookingInfo booking;
        public final List<DoorInfo> doors;

        public BookingDetails(BookingInfo booking, List<DoorInfo> doors) {
            this.booking = booking;
            this.doors = doors;
        }
    }

    private static final class CookieEntry {
        final String value;
        final long expiresAtMs; // 0 means session / unspecified

        CookieEntry(String value, long expiresAtMs) {
            this.value = value;
            this.expiresAtMs = expiresAtMs;
        }

        boolean isExpired(long nowMs) {
            return expiresAtMs > 0 && nowMs >= expiresAtMs;
        }
    }

    public static final class LiveHttpsTransport implements Transport {
        private static final int CONNECT_TIMEOUT_MS = 5000;
        private static final int READ_TIMEOUT_MS = 8000;

        static {
            System.setProperty("http.keepAlive", "true");
            System.setProperty("http.maxConnections", "8");
        }

        @Override
        public HttpResponse execute(String method, String url, Map<String, String> headers, String bodyJson) throws IOException {
            if (!AppPolicy.officialApiUrl(url)) {
                throw new IOException("Blocked non-official API URL");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod(method);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("User-Agent", "GymTime/2.1.0 Android");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if (bodyJson != null) {
                byte[] payload = bodyJson.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(payload.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(payload);
                }
            }
            try {
                int code = conn.getResponseCode();
                InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String body = "";
                if (stream != null) {
                    String encoding = conn.getContentEncoding();
                    try (InputStream raw = stream;
                         InputStream wrapped = (encoding != null && encoding.toLowerCase(Locale.ROOT).contains("gzip"))
                            ? new GZIPInputStream(raw) : raw;
                         ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                        byte[] buf = new byte[4096];
                        int n;
                        int total = 0;
                        while ((n = wrapped.read(buf)) != -1) {
                            total += n;
                            if (total > MAX_BODY_BYTES) {
                                throw new IOException("Ark response exceeded size limit");
                            }
                            baos.write(buf, 0, n);
                        }
                        body = new String(baos.toByteArray(), StandardCharsets.UTF_8);
                    }
                }
                List<String> setCookies = new ArrayList<>();
                Map<String, List<String>> allHeaders = conn.getHeaderFields();
                if (allHeaders != null) {
                    for (Map.Entry<String, List<String>> entry : allHeaders.entrySet()) {
                        if (entry.getKey() != null && "set-cookie".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                            setCookies.addAll(entry.getValue());
                        }
                    }
                }
                return new HttpResponse(code, body, setCookies);
            } catch (IOException | RuntimeException failure) {
                conn.disconnect();
                throw failure;
            }
        }
    }

    private final Transport transport;
    private final Object cookieLock = new Object();
    private final Map<String, CookieEntry> cookies = new LinkedHashMap<>();
    private final AtomicLong sessionEpoch = new AtomicLong(1L);
    private volatile CookiePersister cookiePersister;

    public ArkApiClient(Transport transport) {
        this.transport = transport;
    }

    public void setCookiePersister(CookiePersister persister) {
        this.cookiePersister = persister;
    }

    public long currentSessionEpoch() {
        return sessionEpoch.get();
    }

    public void loadCookies(Map<String, String> saved) {
        synchronized (cookieLock) {
            cookies.clear();
            long now = System.currentTimeMillis();
            if (saved != null) {
                for (Map.Entry<String, String> e : saved.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) {
                        // Ignore leftover CSRF cookies from previous runs
                        if (e.getKey().toLowerCase(Locale.ROOT).startsWith("csrf_token")) continue;
                        cookies.put(e.getKey(), new CookieEntry(e.getValue(), 0L));
                    }
                }
            }
            pruneExpiredLocked(now);
            sessionEpoch.incrementAndGet();
        }
    }

    public Map<String, String> snapshotCookies() {
        synchronized (cookieLock) {
            pruneExpiredLocked(System.currentTimeMillis());
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, CookieEntry> e : cookies.entrySet()) {
                out.put(e.getKey(), e.getValue().value);
            }
            return out;
        }
    }

    /** True only when a non-expired session cookie (not merely a CSRF token) is present. */
    public boolean hasSessionCookie() {
        synchronized (cookieLock) {
            pruneExpiredLocked(System.currentTimeMillis());
            for (String name : cookies.keySet()) {
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.contains("session")) return true;
            }
            return false;
        }
    }

    public void clearCookies() {
        synchronized (cookieLock) {
            cookies.clear();
            sessionEpoch.incrementAndGet();
            persistCookiesLocked();
        }
    }

    private void pruneExpiredLocked(long nowMs) {
        Iterator<Map.Entry<String, CookieEntry>> it = cookies.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().isExpired(nowMs)) it.remove();
        }
    }

    private void persistCookiesLocked() {
        CookiePersister persister = cookiePersister;
        if (persister == null) return;
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (Map.Entry<String, CookieEntry> e : cookies.entrySet()) {
            if (!e.getKey().toLowerCase(Locale.ROOT).startsWith("csrf_token")) {
                snapshot.put(e.getKey(), e.getValue().value);
            }
        }
        persister.save(snapshot);
    }

    private static boolean applySetCookies(Map<String, CookieEntry> target, List<String> setCookies, long nowMs) {
        if (setCookies == null || setCookies.isEmpty()) return false;
        boolean changed = false;
        for (String header : setCookies) {
            if (header == null || header.isEmpty()) continue;
            String[] parts = header.split(";");
            if (parts.length == 0) continue;
            int eq = parts[0].indexOf('=');
            if (eq <= 0) continue;
            String name = parts[0].substring(0, eq).trim();
            String value = parts[0].substring(eq + 1).trim();
            boolean expired = value.isEmpty();
            long expiresAtMs = 0L;
            boolean domainOk = true;

            for (int i = 1; i < parts.length; i++) {
                String attr = parts[i].trim();
                String lower = attr.toLowerCase(Locale.ROOT);
                if (lower.startsWith("max-age=")) {
                    try {
                        long sec = Long.parseLong(attr.substring(8).trim());
                        if (sec <= 0) expired = true;
                        else expiresAtMs = nowMs + sec * 1000L;
                    } catch (NumberFormatException ignored) {}
                } else if (lower.startsWith("expires=") && expiresAtMs == 0L) {
                    try {
                        long parsed = ZonedDateTime.parse(attr.substring(8).trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                            .toInstant().toEpochMilli();
                        if (parsed <= nowMs) expired = true;
                        else expiresAtMs = parsed;
                    } catch (Exception ignored) {}
                } else if (lower.startsWith("domain=")) {
                    String dom = attr.substring(7).trim().toLowerCase(Locale.ROOT);
                    if (dom.startsWith(".")) dom = dom.substring(1);
                    if (!dom.equals("arkkies.com") && !dom.equals("api.arkkies.com")) {
                        domainOk = false;
                    }
                }
            }
            if (!domainOk) continue;
            if (expired) {
                if (target.remove(name) != null) changed = true;
            } else {
                CookieEntry prev = target.put(name, new CookieEntry(value, expiresAtMs));
                if (prev == null || !value.equals(prev.value) || prev.expiresAtMs != expiresAtMs) changed = true;
            }
        }
        return changed;
    }

    private static String formatCookieHeader(Map<String, CookieEntry> jar, long nowMs) {
        if (jar.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, CookieEntry> e : jar.entrySet()) {
            if (e.getValue().isExpired(nowMs)) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue().value);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private HttpResponse send(String method, String url, String outlet, String bodyJson) throws ApiException {
        if (!AppPolicy.officialApiUrl(url)) {
            throw new ApiException(0, "", "Blocked non-official API URL.", false);
        }
        long reqEpoch;
        String cookieHeader;
        synchronized (cookieLock) {
            reqEpoch = sessionEpoch.get();
            long now = System.currentTimeMillis();
            pruneExpiredLocked(now);
            cookieHeader = formatCookieHeader(cookies, now);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (outlet != null && !outlet.isEmpty()) {
            headers.put("X-Ark-Outlet", outlet);
        }
        if (cookieHeader != null) {
            headers.put("Cookie", cookieHeader);
        }
        try {
            HttpResponse resp = transport.execute(method, url, headers, bodyJson);
            if (!resp.setCookies.isEmpty()) {
                synchronized (cookieLock) {
                    // Reject late responses from a superseded/signed-out session epoch!
                    if (sessionEpoch.get() == reqEpoch) {
                        if (applySetCookies(cookies, resp.setCookies, System.currentTimeMillis())) {
                            persistCookiesLocked();
                        }
                    }
                }
            }
            return resp;
        } catch (IOException error) {
            throw new ApiException(0, "", "Could not connect to Ark. Check your mobile data or Wi-Fi.", true);
        }
    }

    private HttpResponse sendWithStagedCookies(String method, String url, String bodyJson,
                                               Map<String, CookieEntry> staged) throws ApiException {
        if (!AppPolicy.officialApiUrl(url)) {
            throw new ApiException(0, "", "Blocked non-official API URL.", false);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        String cookieHeader = formatCookieHeader(staged, now);
        if (cookieHeader != null) headers.put("Cookie", cookieHeader);
        try {
            HttpResponse resp = transport.execute(method, url, headers, bodyJson);
            applySetCookies(staged, resp.setCookies, System.currentTimeMillis());
            return resp;
        } catch (IOException error) {
            throw new ApiException(0, "", "Could not connect to Ark. Check your mobile data or Wi-Fi.", true);
        }
    }

    private Map<String, Object> parseJsonObjectOrNull(String body) {
        if (body == null || body.trim().isEmpty()) return null;
        try {
            return MiniJson.parseObject(body);
        } catch (Exception ignored) {
            return null;
        }
    }

    private ApiException buildHttpError(HttpResponse resp) {
        if (resp.status == 401) {
            return new ApiException(401, "", "Please sign in to Ark.", false);
        }
        Map<String, Object> obj = parseJsonObjectOrNull(resp.body);
        String errorCode = obj != null ? MiniJson.asString(obj.get("error_code")) : null;
        String formatted = AppPolicy.formatArkErrorCode(errorCode);
        if (!formatted.isEmpty()) {
            return new ApiException(resp.status, errorCode, formatted, false);
        }
        String msg = obj != null ? MiniJson.asString(obj.get("message")) : null;
        if (msg != null && !msg.trim().isEmpty()) {
            return new ApiException(resp.status, errorCode, msg.trim(), false);
        }
        return new ApiException(resp.status, errorCode,
            "Ark declined the request (HTTP " + resp.status + "). Check your booking on arkkies.com.", false);
    }

    /**
     * Direct native login against Ory Kratos on api.arkkies.com.
     * Uses staged cookies during login and ONLY commits them after identity + email + session verification succeed.
     */
    public AuthResult signIn(String identifier, String password, String expectedIdentity) {
        if (identifier == null || identifier.trim().isEmpty() || password == null || password.isEmpty()) {
            return new AuthResult(AuthResult.Type.INVALID, "", "Enter your Ark email and password.");
        }
        String trimmedId = identifier.trim();
        long startEpoch = sessionEpoch.get();
        Map<String, CookieEntry> staged = new LinkedHashMap<>();
        try {
            HttpResponse flowResp = sendWithStagedCookies(
                "GET", AUTH_BASE + "/self-service/login/browser?refresh=true", null, staged);
            if (flowResp.status == 429) {
                return new AuthResult(AuthResult.Type.LIMITED, "", "Ark limited sign-in attempts. Wait a moment before trying again.");
            }
            if (flowResp.status < 200 || flowResp.status >= 300) {
                return new AuthResult(AuthResult.Type.UNAVAILABLE, "", "Ark sign-in is temporarily unavailable.");
            }
            Map<String, Object> flowData = parseJsonObjectOrNull(flowResp.body);
            Map<String, Object> ui = flowData != null ? MiniJson.asObject(flowData.get("ui")) : null;
            List<Object> nodes = ui != null ? MiniJson.asArray(ui.get("nodes")) : null;
            String actionRaw = ui != null ? MiniJson.asString(ui.get("action")) : null;
            String methodRaw = ui != null ? MiniJson.asString(ui.get("method")) : null;
            if (nodes == null || actionRaw == null || !"POST".equalsIgnoreCase(methodRaw)) {
                return new AuthResult(AuthResult.Type.UNAVAILABLE, "", "Ark sign-in returned an unexpected form.");
            }
            URI actionUri;
            try {
                actionUri = URI.create(API_BASE + "/").resolve(actionRaw);
            } catch (Exception ignored) {
                return new AuthResult(AuthResult.Type.BLOCKED, "", "Blocked invalid login target.");
            }
            if (!isAllowedLoginAction(actionUri)) {
                return new AuthResult(AuthResult.Type.BLOCKED, "", "Blocked unexpected login target.");
            }
            String csrfToken = null;
            String idField = "password_identifier";
            boolean hasPasswordField = false;
            for (Object item : nodes) {
                Map<String, Object> node = MiniJson.asObject(item);
                if (node == null) continue;
                Map<String, Object> attrs = MiniJson.asObject(node.get("attributes"));
                if (attrs == null) continue;
                String name = MiniJson.asString(attrs.get("name"));
                String group = MiniJson.asString(node.get("group"));
                if ("csrf_token".equals(name)) {
                    csrfToken = MiniJson.asString(attrs.get("value"));
                } else if ("password".equals(group) && "password".equals(name)) {
                    hasPasswordField = true;
                } else if ("identifier".equals(name) || "password_identifier".equals(name)) {
                    idField = name;
                }
            }
            if (csrfToken == null || csrfToken.isEmpty() || !hasPasswordField) {
                return new AuthResult(AuthResult.Type.VERIFICATION, "", "Ark requires extra verification. Open Ark Website to sign in.");
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("csrf_token", csrfToken);
            payload.put("method", "password");
            payload.put("password", password);
            payload.put(idField, trimmedId);

            HttpResponse loginResp = sendWithStagedCookies("POST", actionUri.toString(), MiniJson.stringify(payload), staged);
            if (loginResp.status == 429) {
                return new AuthResult(AuthResult.Type.LIMITED, "", "Ark limited sign-in attempts. Wait before trying again.");
            }
            if (loginResp.status == 400 || loginResp.status == 401) {
                String kratosMsg = extractKratosMessage(parseJsonObjectOrNull(loginResp.body));
                return new AuthResult(AuthResult.Type.INVALID, "",
                    kratosMsg.isEmpty() ? "Wrong Ark email or password. Check your login details." : kratosMsg);
            }
            if (loginResp.status == 403 || loginResp.status == 422) {
                return new AuthResult(AuthResult.Type.VERIFICATION, "", "Ark requires extra verification. Open Ark Website.");
            }
            if (loginResp.status < 200 || loginResp.status >= 300) {
                return new AuthResult(AuthResult.Type.UNAVAILABLE, "", "Ark sign-in failed (HTTP " + loginResp.status + ").");
            }

            // Require an actual session cookie OR verified /sessions/whoami!
            boolean hasStagedSession = hasSessionCookieIn(staged);
            Map<String, Object> loginJson = parseJsonObjectOrNull(loginResp.body);
            Map<String, Object> sessionObj = loginJson != null ? MiniJson.asObject(loginJson.get("session")) : null;
            Map<String, Object> identity = sessionObj != null ? MiniJson.asObject(sessionObj.get("identity")) : null;
            if (!hasStagedSession || identity == null || MiniJson.asString(identity.get("id")) == null) {
                HttpResponse whoamiResp = sendWithStagedCookies("GET", AUTH_BASE + "/sessions/whoami", null, staged);
                if (whoamiResp.status < 200 || whoamiResp.status >= 300) {
                    return new AuthResult(AuthResult.Type.VERIFICATION, "", "Sign-in did not establish an active session.");
                }
                Map<String, Object> whoJson = parseJsonObjectOrNull(whoamiResp.body);
                identity = whoJson != null ? MiniJson.asObject(whoJson.get("identity")) : null;
                hasStagedSession = hasSessionCookieIn(staged);
            }
            String identityId = identity != null ? MiniJson.asString(identity.get("id")) : null;
            if (identityId == null || identityId.isEmpty() || !hasStagedSession) {
                return new AuthResult(AuthResult.Type.VERIFICATION, "", "Could not verify Ark session.");
            }
            if (expectedIdentity != null && !expectedIdentity.isEmpty() && !expectedIdentity.equals(identityId)) {
                return new AuthResult(AuthResult.Type.MISMATCH, "", "Ark returned a different account. Switch account in Account menu.");
            }
            Map<String, Object> traits = MiniJson.asObject(identity.get("traits"));
            String email = traits != null ? MiniJson.asString(traits.get("email")) : null;
            if (email != null && !email.isEmpty() && !email.equalsIgnoreCase(trimmedId)) {
                return new AuthResult(AuthResult.Type.MISMATCH, "", "Signed-in email does not match your saved login.");
            }

            // Identity verified! Atomically commit non-CSRF session cookies if not superseded by sign-out.
            synchronized (cookieLock) {
                if (sessionEpoch.get() != startEpoch) {
                    return new AuthResult(AuthResult.Type.UNAVAILABLE, "", "Sign-in superseded by sign-out.");
                }
                cookies.clear();
                for (Map.Entry<String, CookieEntry> e : staged.entrySet()) {
                    if (!e.getKey().toLowerCase(Locale.ROOT).startsWith("csrf_token")) {
                        cookies.put(e.getKey(), e.getValue());
                    }
                }
                sessionEpoch.incrementAndGet();
                persistCookiesLocked();
            }
            return new AuthResult(AuthResult.Type.SUCCESS, identityId, "");
        } catch (ApiException e) {
            if (e.network) return new AuthResult(AuthResult.Type.NETWORK, "", e.getMessage());
            return new AuthResult(AuthResult.Type.UNAVAILABLE, "", e.getMessage());
        }
    }

    private static boolean hasSessionCookieIn(Map<String, CookieEntry> jar) {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, CookieEntry> e : jar.entrySet()) {
            if (!e.getValue().isExpired(now) && e.getKey().toLowerCase(Locale.ROOT).contains("session")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAllowedLoginAction(URI uri) {
        if (!AppPolicy.officialApiUrl(uri.toString())) return false;
        if (uri.getFragment() != null) return false;
        if (!"/v2/auth/provider/public/self-service/login".equals(uri.getPath())) return false;
        String query = uri.getRawQuery();
        if (query == null || !query.startsWith("flow=") || query.contains("&")) return false;
        String flow = query.substring(5);
        return FLOW_PATTERN.matcher(flow).matches();
    }

    private static String extractKratosMessage(Map<String, Object> json) {
        if (json == null) return "";
        Map<String, Object> ui = MiniJson.asObject(json.get("ui"));
        if (ui == null) return "";
        List<Object> msgs = MiniJson.asArray(ui.get("messages"));
        if (msgs != null) {
            for (Object item : msgs) {
                Map<String, Object> m = MiniJson.asObject(item);
                String text = m != null ? MiniJson.asString(m.get("text")) : null;
                if (text != null && !text.trim().isEmpty()) return text.trim();
            }
        }
        return "";
    }

    public List<BookingInfo> getBookings(String outlet) throws ApiException {
        HttpResponse resp = send("GET", API_BASE + "/brand/outlet/booking", outlet, null);
        if (resp.status < 200 || resp.status >= 300) throw buildHttpError(resp);
        Map<String, Object> data = parseJsonObjectOrNull(resp.body);
        if (data == null || !data.containsKey("bookings")) {
            throw new ApiException(resp.status, "", "Ark returned an unfamiliar bookings response.", false);
        }
        Object raw = data.get("bookings");
        if (raw == null) return Collections.emptyList();
        List<Object> arr = MiniJson.asArray(raw);
        if (arr == null) throw new ApiException(resp.status, "", "Ark returned invalid bookings list.", false);
        List<BookingInfo> out = new ArrayList<>(arr.size());
        for (Object item : arr) {
            BookingInfo b = parseBooking(MiniJson.asObject(item));
            if (b != null) out.add(b);
        }
        return out;
    }

    private static BookingInfo parseBooking(Map<String, Object> obj) {
        if (obj == null) return null;
        String id = MiniJson.asString(obj.get("id"));
        String purpose = MiniJson.asString(obj.get("purpose_type"));
        String start = MiniJson.asString(obj.get("time_start"));
        String end = MiniJson.asString(obj.get("time_end"));
        Map<String, Object> slot = MiniJson.asObject(obj.get("booking_slot"));
        String outletId = slot != null ? MiniJson.asString(slot.get("outlet_id")) : null;
        return new BookingInfo(id == null ? "" : id, outletId == null ? "" : outletId,
            purpose == null ? "" : purpose, start == null ? "" : start, end == null ? "" : end);
    }

    public List<PassInfo> getActiveSubscriptions(String outlet) throws ApiException {
        HttpResponse resp = send("GET", API_BASE + "/customer/subscription/active", outlet, null);
        if (resp.status < 200 || resp.status >= 300) throw buildHttpError(resp);
        Map<String, Object> data = parseJsonObjectOrNull(resp.body);
        if (data == null || !data.containsKey("active_subscriptions")) {
            throw new ApiException(resp.status, "", "Ark returned an unfamiliar subscriptions response.", false);
        }
        Object raw = data.get("active_subscriptions");
        if (raw == null) return Collections.emptyList();
        List<Object> arr = MiniJson.asArray(raw);
        if (arr == null) return Collections.emptyList();
        List<PassInfo> out = new ArrayList<>();
        for (Object item : arr) {
            Map<String, Object> entry = MiniJson.asObject(item);
            if (entry == null) continue;
            Map<String, Object> sub = MiniJson.asObject(entry.get("subscription"));
            Map<String, Object> pass = MiniJson.asObject(entry.get("pass"));
            if (sub == null || pass == null) continue;
            String id = MiniJson.asString(sub.get("id"));
            String name = MiniJson.asString(pass.get("name"));
            if (id != null && !id.isEmpty() && name != null && passCoversOutlet(pass, outlet)) {
                out.add(new PassInfo(id, name, true));
            }
        }
        return out;
    }

    public List<PassInfo> getActiveSinglePasses(String outlet) throws ApiException {
        HttpResponse resp = send("GET", API_BASE + "/customer/pass/active", outlet, null);
        if (resp.status < 200 || resp.status >= 300) throw buildHttpError(resp);
        Map<String, Object> data = parseJsonObjectOrNull(resp.body);
        if (data == null || !data.containsKey("active_passes")) {
            return Collections.emptyList();
        }
        Object raw = data.get("active_passes");
        if (raw == null) return Collections.emptyList();
        List<Object> arr = MiniJson.asArray(raw);
        if (arr == null) return Collections.emptyList();
        List<PassInfo> out = new ArrayList<>();
        for (Object item : arr) {
            Map<String, Object> entry = MiniJson.asObject(item);
            if (entry == null) continue;
            Map<String, Object> pass = MiniJson.asObject(entry.get("pass"));
            String id = MiniJson.asString(entry.get("invoice_item_id"));
            if (id == null || id.isEmpty() || pass == null) continue;
            Object usageLeft = entry.get("usage_quantity_left");
            if (usageLeft instanceof Number && ((Number) usageLeft).longValue() == 0L) continue;
            String name = MiniJson.asString(pass.get("name"));
            if (name != null && passCoversOutlet(pass, outlet)) {
                out.add(new PassInfo(id, name, false));
            }
        }
        return out;
    }

    private static boolean passCoversOutlet(Map<String, Object> pass, String outlet) {
        String accessType = MiniJson.asString(pass.get("access_type"));
        if (!"gym-access".equals(accessType)) return false;
        String allowed = MiniJson.asString(pass.get("allowed_bookings_at"));
        if (allowed == null || allowed.isEmpty()) return false;
        for (String token : allowed.split(",")) {
            if (outlet.equals(token.trim())) return true;
        }
        return false;
    }

    public List<SlotInfo> getSlots(String outlet) throws ApiException {
        if (!AppPolicy.validOutlet(outlet)) throw new ApiException(0, "", "Invalid gym ID.", false);
        String url = API_BASE + "/brand/outlet/booking/slot/destination/" + outlet
            + "/filter/access-type/type/gym-access/days/7/topic/*";
        HttpResponse resp = send("GET", url, outlet, null);
        if (resp.status < 200 || resp.status >= 300) throw buildHttpError(resp);
        Map<String, Object> data = parseJsonObjectOrNull(resp.body);
        if (data == null || !data.containsKey("selections")) {
            throw new ApiException(resp.status, "", "Ark returned an unfamiliar slots response.", false);
        }
        Object raw = data.get("selections");
        if (raw == null) return Collections.emptyList();
        List<Object> arr = MiniJson.asArray(raw);
        if (arr == null) return Collections.emptyList();
        List<SlotInfo> out = new ArrayList<>(arr.size());
        for (Object item : arr) {
            Map<String, Object> sel = MiniJson.asObject(item);
            if (sel == null) continue;
            Map<String, Object> slot = MiniJson.asObject(sel.get("slot"));
            if (slot == null) continue;
            String slotId = MiniJson.asString(slot.get("id"));
            String outletId = MiniJson.asString(slot.get("outlet_id"));
            String type = MiniJson.asString(slot.get("type"));
            String requires = MiniJson.asString(slot.get("requires"));
            String start = MiniJson.asString(sel.get("selection_date_time_start"));
            String end = MiniJson.asString(sel.get("selection_date_time_end"));
            if (slotId == null || slotId.trim().isEmpty()) continue;
            out.add(new SlotInfo(
                slotId.trim(),
                outletId == null ? "" : outletId,
                type == null ? "" : type,
                requires == null ? "" : requires,
                start == null ? "" : start,
                end == null ? "" : end
            ));
        }
        return out;
    }

    /** Creates a booking and returns booking ID if Ark included it directly in the 200 payload, else empty string. */
    public String createBooking(String outlet, SlotInfo slot, String passId) throws ApiException {
        if (slot == null || slot.slotId.isEmpty()) throw new ApiException(0, "", "Missing slot ID.", false);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("time_start", slot.start);
        body.put("time_end", slot.end);
        body.put("purpose_type", slot.type);
        body.put("booking_slot_id", slot.slotId);
        List<Object> items = new ArrayList<>(1);
        items.add(passId);
        body.put("corresponding_item_ids", items);

        HttpResponse resp = send("POST", API_BASE + "/brand/outlet/booking", outlet, MiniJson.stringify(body));
        if (resp.status != 200 && resp.status != 201) throw buildHttpError(resp);
        Map<String, Object> data = parseJsonObjectOrNull(resp.body);
        if (data != null) {
            String directId = MiniJson.asString(data.get("id"));
            if (AppPolicy.validBookingId(directId)) return directId;
            Map<String, Object> booking = MiniJson.asObject(data.get("booking"));
            String nestedId = booking != null ? MiniJson.asString(booking.get("id")) : null;
            if (AppPolicy.validBookingId(nestedId)) return nestedId;
        }
        return "";
    }

    public BookingDetails getBookingDetails(String outlet, String bookingId) throws ApiException {
        if (!AppPolicy.validBookingId(bookingId)) throw new ApiException(0, "", "Invalid booking ID.", false);
        HttpResponse resp = send("GET", API_BASE + "/brand/outlet/booking/" + bookingId, outlet, null);
        if (resp.status < 200 || resp.status >= 300) throw buildHttpError(resp);
        Map<String, Object> data = parseJsonObjectOrNull(resp.body);
        if (data == null) throw new ApiException(resp.status, "", "Empty booking details.", false);
        BookingInfo booking = parseBooking(MiniJson.asObject(data.get("booking")));
        List<DoorInfo> doors = new ArrayList<>();
        List<Object> rawDoors = MiniJson.asArray(data.get("doors"));
        if (rawDoors != null) {
            for (Object item : rawDoors) {
                Map<String, Object> d = MiniJson.asObject(item);
                if (d == null) continue;
                String id = MiniJson.asString(d.get("id"));
                String name = MiniJson.asString(d.get("name"));
                if (id != null && !id.isEmpty()) {
                    doors.add(new DoorInfo(id, (name == null || name.trim().isEmpty()) ? "Door" : name.trim()));
                }
            }
        }
        return new BookingDetails(booking, doors);
    }

    public void unlockDoor(String outlet, String doorId) throws ApiException {
        if (doorId == null || doorId.trim().isEmpty()) {
            throw new ApiException(0, "", "Select a door to unlock.", false);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("door_id", doorId);
        HttpResponse resp = send("PUT", API_BASE + "/brand/outlet/door/unlock", outlet, MiniJson.stringify(body));
        if (resp.status < 200 || resp.status >= 300) throw buildHttpError(resp);
    }

    /**
     * Strictly picks Main Door only when there is an exact, unique "Main Door" match (or a sole door).
     * Returns null when multiple non-matching doors exist so the user explicitly chooses the physical door.
     */
    public static DoorInfo pickMainDoor(List<DoorInfo> doors) {
        if (doors == null || doors.isEmpty()) return null;
        List<DoorInfo> exactMatches = new ArrayList<>();
        for (DoorInfo d : doors) {
            if ("main door".equalsIgnoreCase(d.name.trim())) exactMatches.add(d);
        }
        if (exactMatches.size() == 1) return exactMatches.get(0);
        if (exactMatches.size() > 1) return null;
        return doors.size() == 1 ? doors.get(0) : null;
    }
}
