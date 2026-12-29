import dev.gymnow.ark.AppPolicy;
import dev.gymnow.ark.ArkApiClient;
import dev.gymnow.ark.FastBookingOrchestrator;
import dev.gymnow.ark.MiniJson;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class FastBookingOrchestratorTest {
    private static final String OUTLET = "AGRBIS01";
    private static final long NOW_MS = AppPolicy.parseArkTimestamp("2026-12-29T10:25:00+08:00");
    private static final String SLOT_START = "2026-12-29T10:00:00+08:00";
    private static final String SLOT_END = "2026-12-29T11:30:00+08:00";

    private static void check(boolean condition, String msg) {
        if (!condition) throw new AssertionError("FAILED: " + msg);
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static String slotsJson() {
        return "{\"selections\":[{\"selection_date_time_start\":\"" + SLOT_START + "\","
            + "\"selection_date_time_end\":\"" + SLOT_END + "\","
            + "\"slot\":{\"id\":\"slot-bis-1000\",\"outlet_id\":\"" + OUTLET + "\",\"type\":\"gym-time\",\"requires\":\"gym-access\"}}]}";
    }

    private static String bookingItemJson(String id) {
        return "{\"id\":\"" + id + "\",\"purpose_type\":\"gym-time\",\"time_start\":\"" + SLOT_START + "\","
            + "\"time_end\":\"" + SLOT_END + "\",\"booking_slot\":{\"outlet_id\":\"" + OUTLET + "\"}}";
    }

    private static String bookingDetailsJson(String id) {
        return "{\"booking\":" + bookingItemJson(id) + ","
            + "\"doors\":[{\"id\":\"door-side\",\"name\":\"Side Gate\"},{\"id\":\"door-main\",\"name\":\"Main Door\"}]}";
    }

    private static String subsJson(String subId) {
        return "{\"active_subscriptions\":[{\"subscription\":{\"id\":\"" + subId + "\"},"
            + "\"pass\":{\"name\":\"All Access Monthly\",\"access_type\":\"gym-access\",\"allowed_bookings_at\":\"AGRGYL01, " + OUTLET + "\"}}]}";
    }

    private static String singlePassesJson(String invoiceItemId) {
        return "{\"active_passes\":[{\"invoice_item_id\":\"" + invoiceItemId + "\",\"usage_quantity_left\":5,"
            + "\"pass\":{\"name\":\"10-Session Pack\",\"access_type\":\"gym-access\",\"allowed_bookings_at\":\"" + OUTLET + "\"}}]}";
    }

    private static FastBookingOrchestrator.RunRequest req(String passId, boolean entryOnly,
                                                          FastBookingOrchestrator.CredentialProvider creds,
                                                          ArkApiClient.DoorInfo cachedDoor) {
        return new FastBookingOrchestrator.RunRequest(OUTLET, "Bishan", passId, "id-member", entryOnly, creds, cachedDoor);
    }

    public static void main(String[] args) {
        testMiniJsonAndPolicyHardening();
        testCachedPassAndCachedDoorTwoStageBooking();
        testSinglePassParallelBooking();
        testSubsFailureDoesNotAutoConsumeSinglePass();
        testStaleCachedPassAutoFallback();
        testAlreadyBookedFastPath();
        testExpiredSessionAutoReloginAndLazyCreds();
        testLoginMismatchDoesNotCommitCookies();
        testCsrfCookieAloneIsNotAuthenticatedSession();
        testLostPostTimeoutRecoveryWithoutDoublePost();
        testUnlockDoorAndAuthRetry();
        testEntryOnlyStaysReadOnly();
        testStrictMainDoorSelection();
        testShutdownCancelsCleanlyWithoutCrash();
        testSecurityHostAndActionPinning();
        System.out.println("FastBookingOrchestratorTest: ALL 15 TESTS PASSED");
    }

    private static void testMiniJsonAndPolicyHardening() {
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("door_id", "door-1");
        obj.put("count", 3);
        obj.put("ok", true);
        obj.put("note", "Keat \"Hong\"\nLine2");
        String json = MiniJson.stringify(obj);
        Map<String, Object> parsed = MiniJson.parseObject(json);
        check("door-1".equals(parsed.get("door_id")), "door_id roundtrip");
        check(Long.valueOf(3L).equals(parsed.get("count")), "int roundtrip");
        check(Boolean.TRUE.equals(parsed.get("ok")), "bool roundtrip");
        check("Keat \"Hong\"\nLine2".equals(parsed.get("note")), "escaped string roundtrip");

        // Reject raw control char in JSON string
        boolean rejectedCtrl = false;
        try { MiniJson.parse("{\"a\":\"bad\u0007char\"}"); } catch (IllegalArgumentException e) { rejectedCtrl = true; }
        check(rejectedCtrl, "rejects raw control char in JSON");

        // Reject excessive recursion depth
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 40; i++) deep.append('[');
        for (int i = 0; i < 40; i++) deep.append(']');
        boolean rejectedDepth = false;
        try { MiniJson.parse(deep.toString()); } catch (IllegalArgumentException e) { rejectedDepth = true; }
        check(rejectedDepth, "rejects deeply nested JSON");

        check(AppPolicy.slotContains("2026-12-29 10:00:00", "2026-12-29 11:30:00", NOW_MS), "naive SGT timestamp contains");
        check(!AppPolicy.slotContains(SLOT_START, SLOT_END, AppPolicy.parseArkTimestamp(SLOT_END)), "slot end exclusive");
        check(!AppPolicy.formatArkErrorCode("EC_EXCEEDED_CUSTOMER_BOOKING_QUOTA").isEmpty(), "error code formatted");
    }

    private static void testCachedPassAndCachedDoorTwoStageBooking() {
        final AtomicInteger postCount = new AtomicInteger();
        final AtomicInteger credsLoaded = new AtomicInteger();
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            sleep(120);
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking")) {
                return new ArkApiClient.HttpResponse(200, "{\"bookings\":[]}", null);
            }
            if ("GET".equals(method) && url.contains("/slot/destination/")) {
                return new ArkApiClient.HttpResponse(200, slotsJson(), null);
            }
            if ("POST".equals(method) && url.endsWith("/brand/outlet/booking")) {
                postCount.incrementAndGet();
                check(body.contains("\"sub-cached-1\""), "uses cached pass id");
                return new ArkApiClient.HttpResponse(200, "{\"booking\":{\"id\":\"bk-fast-2\"}}", null);
            }
            throw new AssertionError("Unexpected call on 2-stage fast path: " + method + " " + url);
        });
        api.loadCookies(Collections.singletonMap("ory_kratos_session", "valid"));
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        try {
            ArkApiClient.DoorInfo cachedMain = new ArkApiClient.DoorInfo("door-main", "Main Door");
            FastBookingOrchestrator.Outcome out = orch.run(req("sub-cached-1", false, () -> {
                credsLoaded.incrementAndGet();
                return new FastBookingOrchestrator.Credentials("member@example.com", "pw", "id-member");
            }, cachedMain), null);
            check(out.type == FastBookingOrchestrator.Outcome.Type.READY, "expected READY");
            check(out.usedCachedDoor, "used cached Main Door to skip 3rd RTT");
            check(credsLoaded.get() == 0, "lazy credentials MUST NOT decrypt when session is valid");
            check(postCount.get() == 1, "exactly 1 POST");
            // 2 sequential stages at 120ms = ~240ms!
            check(out.elapsedMs < 600, "2-stage cached-door booking should be <600ms, got " + out.elapsedMs + "ms");
            System.out.println("  [bench] 2-stage cached-pass + cached-door booking (120ms RTT): " + out.elapsedMs + "ms");
        } finally {
            orch.shutdown();
        }
    }

    private static void testSinglePassParallelBooking() {
        final AtomicInteger postCount = new AtomicInteger();
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            sleep(120);
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking")) {
                return new ArkApiClient.HttpResponse(200, "{\"bookings\":null}", null);
            }
            if ("GET".equals(method) && url.contains("/slot/destination/")) {
                return new ArkApiClient.HttpResponse(200, slotsJson(), null);
            }
            if ("GET".equals(method) && url.endsWith("/customer/subscription/active")) {
                return new ArkApiClient.HttpResponse(200, "{\"active_subscriptions\":null}", null);
            }
            if ("GET".equals(method) && url.endsWith("/customer/pass/active")) {
                return new ArkApiClient.HttpResponse(200, singlePassesJson("inv-pack-99"), null);
            }
            if ("POST".equals(method) && url.endsWith("/brand/outlet/booking")) {
                postCount.incrementAndGet();
                check(body.contains("\"inv-pack-99\""), "uses single-pass invoice_item_id");
                return new ArkApiClient.HttpResponse(200, "{\"booking\":{\"id\":\"bk-pack-1\"}}", null);
            }
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking/bk-pack-1")) {
                return new ArkApiClient.HttpResponse(200, bookingDetailsJson("bk-pack-1"), null);
            }
            throw new AssertionError("Unexpected URL: " + url);
        });
        api.loadCookies(Collections.singletonMap("ory_kratos_session", "valid"));
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        try {
            FastBookingOrchestrator.Outcome out = orch.run(req("", false, null, null), null);
            check(out.type == FastBookingOrchestrator.Outcome.Type.READY, "single-pass READY");
            check("inv-pack-99".equals(out.selectedPassId), "remembers selected single pass ID");
            check(postCount.get() == 1, "1 POST");
            check(out.elapsedMs < 900, "parallel single-pass booking <900ms, got " + out.elapsedMs + "ms");
            System.out.println("  [bench] First-time single-pass parallel booking (120ms RTT): " + out.elapsedMs + "ms");
        } finally {
            orch.shutdown();
        }
    }

    private static void testSubsFailureDoesNotAutoConsumeSinglePass() {
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking")) {
                return new ArkApiClient.HttpResponse(200, "{\"bookings\":[]}", null);
            }
            if ("GET".equals(method) && url.contains("/slot/destination/")) {
                return new ArkApiClient.HttpResponse(200, slotsJson(), null);
            }
            if ("GET".equals(method) && url.endsWith("/customer/subscription/active")) {
                return new ArkApiClient.HttpResponse(500, "{}", null);
            }
            if ("GET".equals(method) && url.endsWith("/customer/pass/active")) {
                return new ArkApiClient.HttpResponse(200, singlePassesJson("inv-pack-1"), null);
            }
            throw new AssertionError("Must NOT auto-POST single pass when subscription lookup failed!");
        });
        api.loadCookies(Collections.singletonMap("ory_kratos_session", "valid"));
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        try {
            FastBookingOrchestrator.Outcome out = orch.run(req("", false, null, null), null);
            check(out.type == FastBookingOrchestrator.Outcome.Type.NEED_PASS_SELECTION,
                "must require explicit confirmation before consuming single pass when subs failed");
        } finally {
            orch.shutdown();
        }
    }

    private static void testStaleCachedPassAutoFallback() {
        final AtomicInteger postCount = new AtomicInteger();
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking")) {
                return new ArkApiClient.HttpResponse(200, "{\"bookings\":[]}", null);
            }
            if ("GET".equals(method) && url.contains("/slot/destination/")) {
                return new ArkApiClient.HttpResponse(200, slotsJson(), null);
            }
            if ("GET".equals(method) && url.endsWith("/customer/subscription/active")) {
                return new ArkApiClient.HttpResponse(200, subsJson("sub-new-2"), null);
            }
            if ("GET".equals(method) && url.endsWith("/customer/pass/active")) {
                return new ArkApiClient.HttpResponse(200, "{\"active_passes\":[]}", null);
            }
            if ("POST".equals(method) && url.endsWith("/brand/outlet/booking")) {
                int n = postCount.incrementAndGet();
                if (n == 1) {
                    return new ArkApiClient.HttpResponse(400, "{\"error_code\":\"EC_INVALID_CORRESPONDING_ITEM_ID\"}", null);
                }
                check(body.contains("\"sub-new-2\""), "retries with refreshed subscription");
                return new ArkApiClient.HttpResponse(200, "{\"id\":\"bk-fresh\"}", null);
            }
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking/bk-fresh")) {
                return new ArkApiClient.HttpResponse(200, bookingDetailsJson("bk-fresh"), null);
            }
            throw new AssertionError("Unexpected URL: " + url);
        });
        api.loadCookies(Collections.singletonMap("ory_kratos_session", "valid"));
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        try {
            FastBookingOrchestrator.Outcome out = orch.run(req("sub-old-expired", false, null, null), null);
            check(out.type == FastBookingOrchestrator.Outcome.Type.READY, "fallback succeeded");
            check("sub-new-2".equals(out.selectedPassId), "updated to new pass ID");
        } finally {
            orch.shutdown();
        }
    }

    private static void testAlreadyBookedFastPath() {
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            sleep(100);
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking")) {
                return new ArkApiClient.HttpResponse(200, "{\"bookings\":[" + bookingItemJson("bk-existing") + "]}", null);
            }
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking/bk-existing")) {
                return new ArkApiClient.HttpResponse(200, bookingDetailsJson("bk-existing"), null);
            }
            if ("GET".equals(method)) {
                sleep(300);
                return new ArkApiClient.HttpResponse(200, "{\"selections\":[]}", null);
            }
            throw new AssertionError("Must never POST when already booked");
        });
        api.loadCookies(Collections.singletonMap("ory_kratos_session", "valid"));
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        try {
            FastBookingOrchestrator.Outcome out = orch.run(req("sub-1", false, null, null), null);
            check(out.type == FastBookingOrchestrator.Outcome.Type.READY && out.reusedBooking, "reused existing booking");
            check(out.elapsedMs < 500, "already-booked short-circuit <500ms, got " + out.elapsedMs + "ms");
            System.out.println("  [bench] Already-booked short-circuit (100ms RTT): " + out.elapsedMs + "ms");
        } finally {
            orch.shutdown();
        }
    }

    private static void testExpiredSessionAutoReloginAndLazyCreds() {
        final AtomicInteger loggedIn = new AtomicInteger(0);
        final AtomicInteger credLoads = new AtomicInteger(0);
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            if (url.contains("/self-service/login/browser")) {
                return new ArkApiClient.HttpResponse(200,
                    "{\"ui\":{\"action\":\"https://api.arkkies.com/v2/auth/provider/public/self-service/login?flow=12345678-1234-1234-1234-1234567890ab\",\"method\":\"POST\","
                    + "\"nodes\":[{\"group\":\"default\",\"attributes\":{\"name\":\"csrf_token\",\"value\":\"tok123\"}},"
                    + "{\"group\":\"default\",\"attributes\":{\"name\":\"identifier\"}},"
                    + "{\"group\":\"password\",\"attributes\":{\"name\":\"password\"}}]}}",
                    Collections.singletonList("csrf_token_abc=xyz; Path=/; HttpOnly"));
            }
            if ("POST".equals(method) && url.contains("/self-service/login?flow=")) {
                loggedIn.set(1);
                return new ArkApiClient.HttpResponse(200,
                    "{\"session\":{\"identity\":{\"id\":\"id-member\",\"traits\":{\"email\":\"member@example.com\"}}}}",
                    Collections.singletonList("ory_kratos_session=fresh_cookie; Path=/; HttpOnly"));
            }
            if (loggedIn.get() == 0) {
                return new ArkApiClient.HttpResponse(401, "{}", null);
            }
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking")) {
                return new ArkApiClient.HttpResponse(200, "{\"bookings\":[" + bookingItemJson("bk-reauth") + "]}", null);
            }
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking/bk-reauth")) {
                return new ArkApiClient.HttpResponse(200, bookingDetailsJson("bk-reauth"), null);
            }
            return new ArkApiClient.HttpResponse(200, "{\"selections\":[],\"active_subscriptions\":[],\"active_passes\":[]}", null);
        });
        api.loadCookies(Collections.singletonMap("ory_kratos_session", "expired_cookie"));
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        try {
            FastBookingOrchestrator.Outcome out = orch.run(req("sub-1", false, () -> {
                credLoads.incrementAndGet();
                return new FastBookingOrchestrator.Credentials("member@example.com", "secret", "id-member");
            }, null), null);
            check(out.type == FastBookingOrchestrator.Outcome.Type.READY, "auto re-login succeeded");
            check(credLoads.get() == 1, "loaded creds once on 401");
            check("fresh_cookie".equals(api.snapshotCookies().get("ory_kratos_session")), "session cookie persisted");
            check(!api.snapshotCookies().containsKey("csrf_token_abc"), "CSRF cookie not persisted");
        } finally {
            orch.shutdown();
        }
    }

    private static void testLoginMismatchDoesNotCommitCookies() {
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            if (url.contains("/self-service/login/browser")) {
                return new ArkApiClient.HttpResponse(200,
                    "{\"ui\":{\"action\":\"https://api.arkkies.com/v2/auth/provider/public/self-service/login?flow=12345678-1234-1234-1234-1234567890ab\",\"method\":\"POST\","
                    + "\"nodes\":[{\"group\":\"default\",\"attributes\":{\"name\":\"csrf_token\",\"value\":\"tok123\"}},"
                    + "{\"group\":\"default\",\"attributes\":{\"name\":\"identifier\"}},"
                    + "{\"group\":\"password\",\"attributes\":{\"name\":\"password\"}}]}}",
                    Collections.singletonList("csrf_token_abc=xyz; Path=/"));
            }
            if ("POST".equals(method) && url.contains("/self-service/login?flow=")) {
                return new ArkApiClient.HttpResponse(200,
                    "{\"session\":{\"identity\":{\"id\":\"id-WRONG-USER\",\"traits\":{\"email\":\"other@example.com\"}}}}",
                    Collections.singletonList("ory_kratos_session=wrong_user_session; Path=/"));
            }
            throw new AssertionError("Unexpected URL: " + url);
        });
        ArkApiClient.AuthResult res = api.signIn("member@example.com", "pw", "id-member");
        check(res.type == ArkApiClient.AuthResult.Type.MISMATCH, "mismatch detected");
        check(!api.hasSessionCookie(), "mismatched account cookies MUST NOT be committed");
        check(api.snapshotCookies().isEmpty(), "cookie jar remains empty");
    }

    private static void testCsrfCookieAloneIsNotAuthenticatedSession() {
        ArkApiClient api = new ArkApiClient((m, u, h, b) -> new ArkApiClient.HttpResponse(200, "{}", null));
        api.loadCookies(Collections.singletonMap("csrf_token_abc", "xyz"));
        check(!api.hasSessionCookie(), "CSRF cookie alone must NOT count as authenticated session");
    }

    private static void testLostPostTimeoutRecoveryWithoutDoublePost() {
        final AtomicInteger posts = new AtomicInteger();
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking")) {
                return new ArkApiClient.HttpResponse(200, posts.get() > 0
                    ? "{\"bookings\":[" + bookingItemJson("bk-recovered") + "]}" : "{\"bookings\":[]}", null);
            }
            if ("GET".equals(method) && url.contains("/slot/destination/")) {
                return new ArkApiClient.HttpResponse(200, slotsJson(), null);
            }
            if ("POST".equals(method) && url.endsWith("/brand/outlet/booking")) {
                posts.incrementAndGet();
                throw new IOException("Simulated socket timeout after server booked");
            }
            if ("GET".equals(method) && url.endsWith("/brand/outlet/booking/bk-recovered")) {
                return new ArkApiClient.HttpResponse(200, bookingDetailsJson("bk-recovered"), null);
            }
            throw new AssertionError("Unexpected call: " + url);
        });
        api.loadCookies(Collections.singletonMap("ory_kratos_session", "valid"));
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        try {
            FastBookingOrchestrator.Outcome out = orch.run(req("sub-1", false, null, null), null);
            check(out.type == FastBookingOrchestrator.Outcome.Type.READY, "recovered lost POST");
            check("bk-recovered".equals(out.booking.id), "recovered booking ID");
            check(posts.get() == 1, "must NOT double-POST");
        } finally {
            orch.shutdown();
        }
    }

    private static void testUnlockDoorAndAuthRetry() {
        final AtomicInteger attempts = new AtomicInteger();
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            if ("PUT".equals(method) && url.endsWith("/brand/outlet/door/unlock")) {
                check(body.contains("\"door-main\""), "sends door_id");
                if (attempts.incrementAndGet() == 1) {
                    return new ArkApiClient.HttpResponse(401, "{}", null);
                }
                return new ArkApiClient.HttpResponse(200, "{}", null);
            }
            if (url.contains("/self-service/login/browser")) {
                return new ArkApiClient.HttpResponse(200,
                    "{\"ui\":{\"action\":\"https://api.arkkies.com/v2/auth/provider/public/self-service/login?flow=12345678-1234-1234-1234-1234567890ab\",\"method\":\"POST\","
                    + "\"nodes\":[{\"group\":\"default\",\"attributes\":{\"name\":\"csrf_token\",\"value\":\"tok\"}},"
                    + "{\"group\":\"password\",\"attributes\":{\"name\":\"password\"}}]}}", null);
            }
            if ("POST".equals(method) && url.contains("/self-service/login?flow=")) {
                return new ArkApiClient.HttpResponse(200, "{\"session\":{\"identity\":{\"id\":\"id-member\"}}}",
                    Collections.singletonList("ory_kratos_session=ok_cookie; Path=/"));
            }
            throw new AssertionError("Unexpected unlock URL: " + url);
        });
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        try {
            FastBookingOrchestrator.UnlockOutcome res = orch.unlockDoor(
                OUTLET, "door-main", () -> new FastBookingOrchestrator.Credentials("member@example.com", "pw", "id-member"));
            check(res.ok, "unlock succeeded after auto re-login");
            check(attempts.get() == 2, "retried unlock once after 401");
        } finally {
            orch.shutdown();
        }
    }

    private static void testEntryOnlyStaysReadOnly() {
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            check("GET".equals(method) && url.endsWith("/brand/outlet/booking"), "Entry-only must ONLY GET /booking");
            return new ArkApiClient.HttpResponse(200, "{\"bookings\":[]}", null);
        });
        api.loadCookies(Collections.singletonMap("ory_kratos_session", "valid"));
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        try {
            FastBookingOrchestrator.Outcome out = orch.run(req("sub-1", true, null, null), null);
            check(out.type == FastBookingOrchestrator.Outcome.Type.NO_BOOKING, "entry-only returns NO_BOOKING");
        } finally {
            orch.shutdown();
        }
    }

    private static void testStrictMainDoorSelection() {
        List<ArkApiClient.DoorInfo> ambiguous = Arrays.asList(
            new ArkApiClient.DoorInfo("d1", "Main Entrance East"),
            new ArkApiClient.DoorInfo("d2", "Side Door"));
        check(ArkApiClient.pickMainDoor(ambiguous) == null, "must NOT guess arbitrary door when exact Main Door missing");

        List<ArkApiClient.DoorInfo> exact = Arrays.asList(
            new ArkApiClient.DoorInfo("d1", "Side Door"),
            new ArkApiClient.DoorInfo("d2", "Main Door"));
        ArkApiClient.DoorInfo picked = ArkApiClient.pickMainDoor(exact);
        check(picked != null && "d2".equals(picked.id), "picks exact unique Main Door");

        List<ArkApiClient.DoorInfo> sole = Collections.singletonList(new ArkApiClient.DoorInfo("d9", "Front Gate"));
        check("d9".equals(ArkApiClient.pickMainDoor(sole).id), "picks sole door when only 1 exists");
    }

    private static void testShutdownCancelsCleanlyWithoutCrash() {
        ArkApiClient api = new ArkApiClient((m, u, h, b) -> new ArkApiClient.HttpResponse(200, "{\"bookings\":[]}", null));
        api.loadCookies(Collections.singletonMap("ory_kratos_session", "valid"));
        FastBookingOrchestrator orch = new FastBookingOrchestrator(api, () -> NOW_MS);
        orch.shutdown();
        FastBookingOrchestrator.Outcome out = orch.run(req("sub-1", false, null, null), null);
        check(out.type == FastBookingOrchestrator.Outcome.Type.CANCELLED, "shutdown returns CANCELLED cleanly");
    }

    private static void testSecurityHostAndActionPinning() {
        check(AppPolicy.officialApiUrl("https://api.arkkies.com/v2/brand/outlet/booking"), "allows official API");
        check(!AppPolicy.officialApiUrl("https://evil.arkkies.com/v2/brand/outlet/booking"), "blocks lookalike host");
        check(!AppPolicy.officialApiUrl("http://api.arkkies.com/v2/brand/outlet/booking"), "blocks HTTP");
        ArkApiClient api = new ArkApiClient((method, url, headers, body) -> {
            if (url.contains("/self-service/login/browser")) {
                return new ArkApiClient.HttpResponse(200,
                    "{\"ui\":{\"action\":\"https://evil.example/steal?flow=12345678-1234-1234-1234-1234567890ab\",\"method\":\"POST\","
                    + "\"nodes\":[{\"group\":\"default\",\"attributes\":{\"name\":\"csrf_token\",\"value\":\"tok\"}},"
                    + "{\"group\":\"password\",\"attributes\":{\"name\":\"password\"}}]}}", null);
            }
            throw new AssertionError("Must NEVER post password to evil action!");
        });
        ArkApiClient.AuthResult res = api.signIn("member@example.com", "pw", "");
        check(res.type == ArkApiClient.AuthResult.Type.BLOCKED, "blocked evil login action");
    }
}
