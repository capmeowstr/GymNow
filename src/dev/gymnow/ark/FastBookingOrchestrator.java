package dev.gymnow.ark;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Speculative-parallel native booking engine hardened against duplicate bookings,
 * stale passes, shutdown races, and unintended pass consumption.
 */
public final class FastBookingOrchestrator {
    private static final long PENDING_LOCK_TTL_MS = 60_000L;

    public interface Clock {
        long nowMs();
    }

    public interface StatusListener {
        void onStatus(String message);
        default void onSlots(List<ArkApiClient.SlotInfo> slots) {}
        default void onCacheRejected() {}
    }

    /** Lazy credential provider so Keystore password decryption never runs unless auth is actually needed. */
    public interface CredentialProvider {
        Credentials load();
    }

    /** Persists unresolved in-flight POST signatures across process death. */
    public interface PendingLockStore {
        boolean tryAcquire(String key, long nowMs, long ttlMs);
        void release(String key);
        void clearAll();
    }

    public static final class MemoryPendingLockStore implements PendingLockStore {
        private final ConcurrentHashMap<String, Long> locks = new ConcurrentHashMap<>();

        @Override
        public synchronized boolean tryAcquire(String key, long nowMs, long ttlMs) {
            Long prev = locks.get(key);
            if (prev != null && nowMs - prev <= ttlMs) return false;
            locks.put(key, nowMs);
            return true;
        }

        @Override
        public synchronized void release(String key) {
            locks.remove(key);
        }

        @Override
        public synchronized void clearAll() {
            locks.clear();
        }
    }

    public static final class Credentials {
        public final String identifier;
        public final String password;
        public final String expectedIdentity;

        public Credentials(String identifier, String password, String expectedIdentity) {
            this.identifier = identifier;
            this.password = password;
            this.expectedIdentity = expectedIdentity == null ? "" : expectedIdentity;
        }
    }

    public static final class RunRequest {
        public final String outlet;
        public final String gymName;
        public final String preferredPassId;
        public final String accountScope;
        public final boolean entryOnly;
        public final CredentialProvider credentialProvider;
        public final ArkApiClient.DoorInfo cachedMainDoor;
        public final ArkApiClient.SlotInfo cachedSlot;

        public RunRequest(String outlet, String gymName, String preferredPassId, String accountScope,
                          boolean entryOnly, CredentialProvider credentialProvider,
                          ArkApiClient.DoorInfo cachedMainDoor) {
            this(outlet, gymName, preferredPassId, accountScope, entryOnly, credentialProvider, cachedMainDoor, null);
        }

        public RunRequest(String outlet, String gymName, String preferredPassId, String accountScope,
                          boolean entryOnly, CredentialProvider credentialProvider,
                          ArkApiClient.DoorInfo cachedMainDoor, ArkApiClient.SlotInfo cachedSlot) {
            this.outlet = outlet;
            this.gymName = gymName == null || gymName.isEmpty() ? outlet : gymName;
            this.preferredPassId = preferredPassId == null ? "" : preferredPassId;
            this.accountScope = accountScope == null || accountScope.isEmpty() ? "session" : accountScope;
            this.entryOnly = entryOnly;
            this.credentialProvider = credentialProvider;
            this.cachedMainDoor = cachedMainDoor != null && cachedMainDoor.id != null
                && !cachedMainDoor.id.trim().isEmpty() && cachedMainDoor.name != null
                && "Main Door".equalsIgnoreCase(cachedMainDoor.name.trim()) ? cachedMainDoor : null;
            this.cachedSlot = cachedSlot;
        }
    }

    public static final class Outcome {
        public enum Type {
            READY,
            NO_BOOKING,
            NEED_LOGIN,
            NEED_PASS_SELECTION,
            CANCELLED,
            ERROR
        }

        public final Type type;
        public final boolean reusedBooking;
        public final boolean usedCachedDoor;
        public final boolean needsBookingReconcile;
        public final ArkApiClient.BookingInfo booking;
        public final long bookingEndsAt;
        public final List<ArkApiClient.DoorInfo> doors;
        public final ArkApiClient.DoorInfo preferredDoor;
        public final List<ArkApiClient.PassInfo> passChoices;
        public final String selectedPassId;
        public final String message;
        public final long elapsedMs;

        private Outcome(Type type, boolean reusedBooking, boolean usedCachedDoor, ArkApiClient.BookingInfo booking,
                        long bookingEndsAt, List<ArkApiClient.DoorInfo> doors,
                        ArkApiClient.DoorInfo preferredDoor, List<ArkApiClient.PassInfo> passChoices,
                        String selectedPassId, String message, long elapsedMs) {
            this.type = type;
            this.reusedBooking = reusedBooking;
            this.usedCachedDoor = usedCachedDoor;
            this.booking = booking;
            this.needsBookingReconcile = booking != null && !AppPolicy.validBookingId(booking.id);
            this.bookingEndsAt = bookingEndsAt;
            this.doors = doors == null ? Collections.<ArkApiClient.DoorInfo>emptyList() : doors;
            this.preferredDoor = preferredDoor;
            this.passChoices = passChoices == null ? Collections.<ArkApiClient.PassInfo>emptyList() : passChoices;
            this.selectedPassId = selectedPassId == null ? "" : selectedPassId;
            this.message = message == null ? "" : message;
            this.elapsedMs = elapsedMs;
        }

        public static Outcome ready(boolean reused, boolean usedCachedDoor, ArkApiClient.BookingInfo booking,
                                    List<ArkApiClient.DoorInfo> doors, ArkApiClient.DoorInfo preferredDoor,
                                    String selectedPassId, long elapsedMs) {
            long endsAt = booking != null ? AppPolicy.parseArkTimestamp(booking.timeEnd) : 0L;
            return new Outcome(Type.READY, reused, usedCachedDoor, booking, endsAt, doors,
                preferredDoor, null, selectedPassId, "", elapsedMs);
        }

        public static Outcome noBooking(String message, long elapsedMs) {
            return new Outcome(Type.NO_BOOKING, false, false, null, 0L, null, null, null, "", message, elapsedMs);
        }

        public static Outcome needLogin(String message, long elapsedMs) {
            return new Outcome(Type.NEED_LOGIN, false, false, null, 0L, null, null, null, "", message, elapsedMs);
        }

        public static Outcome needPassSelection(List<ArkApiClient.PassInfo> choices, long elapsedMs) {
            return new Outcome(Type.NEED_PASS_SELECTION, false, false, null, 0L, null, null, choices, "", "", elapsedMs);
        }

        public static Outcome cancelled(long elapsedMs) {
            return new Outcome(Type.CANCELLED, false, false, null, 0L, null, null, null, "", "", elapsedMs);
        }

        public static Outcome error(String message, long elapsedMs) {
            return new Outcome(Type.ERROR, false, false, null, 0L, null, null, null, "", message, elapsedMs);
        }
    }

    public static final class UnlockOutcome {
        public final boolean ok;
        public final boolean needLogin;
        public final String message;
        public final long elapsedMs;

        public UnlockOutcome(boolean ok, boolean needLogin, String message, long elapsedMs) {
            this.ok = ok;
            this.needLogin = needLogin;
            this.message = message;
            this.elapsedMs = elapsedMs;
        }
    }

    private final ArkApiClient api;
    private final Clock clock;
    private final PendingLockStore lockStore;
    private final ExecutorService pool;
    private volatile boolean closed;

    public FastBookingOrchestrator(ArkApiClient api) {
        this(api, System::currentTimeMillis, new MemoryPendingLockStore());
    }

    public FastBookingOrchestrator(ArkApiClient api, Clock clock) {
        this(api, clock, new MemoryPendingLockStore());
    }

    public FastBookingOrchestrator(ArkApiClient api, Clock clock, PendingLockStore lockStore) {
        this.api = api;
        this.clock = clock;
        this.lockStore = lockStore != null ? lockStore : new MemoryPendingLockStore();
        final AtomicInteger seq = new AtomicInteger(1);
        this.pool = Executors.newFixedThreadPool(4, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "gymtime-net-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        });
    }

    public void clearPendingLocks() {
        lockStore.clearAll();
    }

    public void shutdown() {
        closed = true;
        pool.shutdownNow();
    }

    public Outcome run(RunRequest req, StatusListener listener) {
        return run(req, listener, System.nanoTime());
    }

    public Outcome run(RunRequest req, StatusListener listener, long startNano) {
        StatusListener notify = listener != null ? listener : msg -> {};
        if (closed || Thread.currentThread().isInterrupted()) return Outcome.cancelled(elapsed(startNano));
        if (!AppPolicy.validOutlet(req.outlet)) {
            return Outcome.error("Choose a gym first.", elapsed(startNano));
        }

        boolean reloggedIn = false;
        if (!api.hasSessionCookie()) {
            Credentials creds = loadCredentials(req.credentialProvider);
            if (creds == null) {
                return Outcome.needLogin("Sign in to Ark to book " + req.gymName + ".", elapsed(startNano));
            }
            notify.onStatus("Signing in to Ark…");
            ArkApiClient.AuthResult auth = api.signIn(creds.identifier, creds.password, creds.expectedIdentity);
            reloggedIn = true;
            if (auth.type != ArkApiClient.AuthResult.Type.SUCCESS) {
                return handleAuthFailure(auth, startNano);
            }
        }

        boolean usingCachedPass = !req.preferredPassId.trim().isEmpty();
        for (int attempt = 0; attempt < 2; attempt++) {
            if (closed || Thread.currentThread().isInterrupted()) return Outcome.cancelled(elapsed(startNano));
            notify.onStatus(req.entryOnly
                ? "Checking your booking at " + req.gymName + "…"
                : "Checking " + req.gymName + "…");

            if (req.entryOnly) {
                try {
                    List<ArkApiClient.BookingInfo> bookings = api.getBookings(req.outlet);
                    ArkApiClient.BookingInfo current = findCurrentBooking(bookings, req.outlet, clock.nowMs());
                    if (current == null) {
                        return Outcome.noBooking("No active booking at " + req.gymName + ". Tap Book Now to reserve.", elapsed(startNano));
                    }
                    return finishConfirmedBooking(req, current, true, "", reloggedIn, notify, startNano);
                } catch (ArkApiClient.ApiException e) {
                    if (e.isAuth() && !reloggedIn) {
                        Outcome authFail = tryAutoRelogin(req, notify, startNano);
                        reloggedIn = true;
                        if (authFail != null) return authFail;
                        continue;
                    }
                    if (e.isAuth()) return Outcome.needLogin("Sign in to Ark to check your booking.", elapsed(startNano));
                    if (e.network && attempt == 0 && !closed) {
                        if (!sleepQuietly(150)) return Outcome.cancelled(elapsed(startNano));
                        continue;
                    }
                    return Outcome.error(e.getMessage(), elapsed(startNano));
                } catch (IllegalStateException ambiguous) {
                    return Outcome.error(ambiguous.getMessage(), elapsed(startNano));
                }
            }

            Future<List<ArkApiClient.BookingInfo>> bookingsFuture;
            Future<List<ArkApiClient.SlotInfo>> slotsFuture = null;
            Future<List<ArkApiClient.PassInfo>> subsFuture = null;
            Future<List<ArkApiClient.PassInfo>> singlePassFuture = null;
            try {
                if (usingCachedPass && req.cachedMainDoor != null
                        && SlotScheduleLedger.eligible(req.cachedSlot, req.outlet)
                        && AppPolicy.slotContains(req.cachedSlot.start, req.cachedSlot.end, clock.nowMs())) {
                    Outcome result = submitBookingAndFinish(req, req.cachedSlot, req.preferredPassId,
                        BookingMode.OPTIMISTIC, reloggedIn, notify, startNano);
                    if (result != null) return result;
                    notify.onCacheRejected();
                    usingCachedPass = false;
                }
                bookingsFuture = pool.submit(() -> api.getBookings(req.outlet));
                slotsFuture = pool.submit(() -> {
                    List<ArkApiClient.SlotInfo> slots = api.getSlots(req.outlet);
                    notify.onSlots(slots);
                    return slots;
                });
                if (!usingCachedPass) {
                    subsFuture = pool.submit(() -> api.getActiveSubscriptions(req.outlet));
                    singlePassFuture = pool.submit(() -> api.getActiveSinglePasses(req.outlet));
                }

                List<ArkApiClient.BookingInfo> bookings = await(bookingsFuture);
                ArkApiClient.BookingInfo current = findCurrentBooking(bookings, req.outlet, clock.nowMs());
                if (current != null) {
                    cancelAll(slotsFuture, subsFuture, singlePassFuture);
                    return finishConfirmedBooking(req, current, true, "", reloggedIn, notify, startNano);
                }

                List<ArkApiClient.SlotInfo> slots = await(slotsFuture);
                ArkApiClient.SlotInfo slot = findCurrentSlot(slots, req.outlet, clock.nowMs());
                if (slot == null) {
                    cancelAll(subsFuture, singlePassFuture);
                    return Outcome.error("No open gym slot covers right now at " + req.gymName
                        + ". Check Ark Website for schedule.", elapsed(startNano));
                }
                if (!isSingleGymAccessRequirement(slot.requires)) {
                    cancelAll(subsFuture, singlePassFuture);
                    return Outcome.error("This slot requires a special pass. Complete booking on Ark Website.", elapsed(startNano));
                }

                String passIdToUse;
                if (usingCachedPass) {
                    passIdToUse = req.preferredPassId;
                } else {
                    PassDiscovery discovery = collectPassesStrict(subsFuture, singlePassFuture);
                    if (discovery.passes.isEmpty()) {
                        return Outcome.error("No active gym pass or subscription covers " + req.gymName
                            + ". Check your membership in Ark.", elapsed(startNano));
                    }
                    // Safety: never auto-burn a single-use pass if subscription lookup failed!
                    if (discovery.subsFailed && discovery.passes.size() == 1 && !discovery.passes.get(0).isSubscription) {
                        return Outcome.needPassSelection(discovery.passes, elapsed(startNano));
                    }
                    ArkApiClient.PassInfo chosen = pickPass(discovery.passes);
                    if (chosen == null) {
                        return Outcome.needPassSelection(discovery.passes, elapsed(startNano));
                    }
                    passIdToUse = chosen.id;
                }

                return submitBookingAndFinish(req, slot, passIdToUse,
                    usingCachedPass ? BookingMode.CACHED_PASS : BookingMode.DISCOVERED, reloggedIn, notify, startNano);

            } catch (RejectedExecutionException shuttingDown) {
                return Outcome.cancelled(elapsed(startNano));
            } catch (InterruptedRequestException cancelled) {
                cancelAll(slotsFuture, subsFuture, singlePassFuture);
                return Outcome.cancelled(elapsed(startNano));
            } catch (ArkApiClient.ApiException e) {
                cancelAll(slotsFuture, subsFuture, singlePassFuture);
                if (closed) return Outcome.cancelled(elapsed(startNano));
                if (e.isAuth() && !reloggedIn) {
                    Outcome authFail = tryAutoRelogin(req, notify, startNano);
                    reloggedIn = true;
                    if (authFail != null) return authFail;
                    continue;
                }
                if (e.isAuth()) {
                    return Outcome.needLogin("Sign in to Ark to book " + req.gymName + ".", elapsed(startNano));
                }
                if (e.network && attempt == 0) {
                    notify.onStatus("Connection blip — retrying…");
                    if (!sleepQuietly(150)) return Outcome.cancelled(elapsed(startNano));
                    continue;
                }
                return Outcome.error(e.getMessage(), elapsed(startNano));
            } catch (IllegalStateException ambiguous) {
                cancelAll(slotsFuture, subsFuture, singlePassFuture);
                return Outcome.error(ambiguous.getMessage(), elapsed(startNano));
            }
        }
        return Outcome.error("Could not complete booking. Tap Book Now to try again.", elapsed(startNano));
    }

    private enum BookingMode { OPTIMISTIC, CACHED_PASS, DISCOVERED }

    private Outcome submitBookingAndFinish(RunRequest req, ArkApiClient.SlotInfo slot, String passId,
                                           BookingMode mode, boolean reloggedIn,
                                           StatusListener notify, long startNano)
            throws ArkApiClient.ApiException, InterruptedRequestException {
        if (closed || Thread.currentThread().isInterrupted()) return Outcome.cancelled(elapsed(startNano));
        if (!AppPolicy.slotContains(slot.start, slot.end, clock.nowMs())) {
            return Outcome.error("The time slot just changed. Tap Book Now again.", elapsed(startNano));
        }

        String lockKey = req.accountScope + "|" + req.outlet + "|" + slot.slotId + "|" + slot.start + "|" + slot.end;
        if (!lockStore.tryAcquire(lockKey, clock.nowMs(), PENDING_LOCK_TTL_MS)) {
            ArkApiClient.BookingInfo recovered = findCurrentBooking(api.getBookings(req.outlet), req.outlet, clock.nowMs());
            if (recovered != null) {
                lockStore.release(lockKey);
                return finishConfirmedBooking(req, recovered, true, passId, reloggedIn, notify, startNano);
            }
            return Outcome.error("A previous booking attempt is still settling. Tap Book Now again in a moment or check Ark Website.", elapsed(startNano));
        }

        notify.onStatus("Booking " + req.gymName + "…");
        ArkApiClient.ApiException postError = null;
        String createdId = "";
        try {
            createdId = api.createBooking(req.outlet, slot, passId);
        } catch (ArkApiClient.ApiException e) {
            postError = e;
        }

        if (closed || Thread.currentThread().isInterrupted()) return Outcome.cancelled(elapsed(startNano));
        if (mode == BookingMode.OPTIMISTIC) {
            boolean exists = postError != null && "EC_BOOKING_EXISTS_ON_BOOKING_SLOT".equals(postError.errorCode);
            if (postError == null || exists) {
                lockStore.release(lockKey);
                ArkApiClient.BookingInfo booking = new ArkApiClient.BookingInfo(
                    createdId, req.outlet, slot.type, slot.start, slot.end);
                return finishConfirmedBooking(req, booking, exists, passId, reloggedIn, notify, startNano);
            }
            if (postError.status >= 400 && postError.status < 500 && postError.status != 408) {
                lockStore.release(lockKey);
                if (postError.isAuth()) throw postError;
                return null;
            }
        }

        // Handle 401 on POST with bounded re-login + reconciliation before ever retrying!
        if (postError != null && postError.isAuth() && !reloggedIn) {
            lockStore.release(lockKey);
            Outcome authFail = tryAutoRelogin(req, notify, startNano);
            if (authFail != null) return authFail;
            ArkApiClient.BookingInfo existing = findCurrentBooking(api.getBookings(req.outlet), req.outlet, clock.nowMs());
            if (existing != null) {
                return finishConfirmedBooking(req, existing, true, passId, true, notify, startNano);
            }
            return submitBookingAndFinish(req, slot, passId, mode, true, notify, startNano);
        }

        // Fast path: POST returned booking ID directly!
        if (postError == null && AppPolicy.validBookingId(createdId)) {
            lockStore.release(lockKey);
            ArkApiClient.BookingInfo created = new ArkApiClient.BookingInfo(
                createdId, req.outlet, slot.type, slot.start, slot.end);
            return finishConfirmedBooking(req, created, false, passId, reloggedIn, notify, startNano);
        }

        // Stale cached pass fallback: refresh subscriptions + single passes and retry cleanly!
        if (postError != null && mode == BookingMode.CACHED_PASS && isStalePassError(postError)) {
            lockStore.release(lockKey);
            notify.onStatus("Refreshing active passes…");
            Future<List<ArkApiClient.PassInfo>> subsF;
            Future<List<ArkApiClient.PassInfo>> singleF;
            try {
                subsF = pool.submit(() -> api.getActiveSubscriptions(req.outlet));
                singleF = pool.submit(() -> api.getActiveSinglePasses(req.outlet));
            } catch (RejectedExecutionException shuttingDown) {
                return Outcome.cancelled(elapsed(startNano));
            }
            PassDiscovery fresh = collectPassesStrict(subsF, singleF);
            if (fresh.passes.isEmpty()) {
                return Outcome.error("No active gym pass or subscription covers " + req.gymName
                    + ". Check your membership in Ark.", elapsed(startNano));
            }
            if (fresh.subsFailed && fresh.passes.size() == 1 && !fresh.passes.get(0).isSubscription) {
                return Outcome.needPassSelection(fresh.passes, elapsed(startNano));
            }
            ArkApiClient.PassInfo freshChoice = pickPass(fresh.passes);
            if (freshChoice == null) {
                return Outcome.needPassSelection(fresh.passes, elapsed(startNano));
            }
            if (!freshChoice.id.equals(passId)) {
                return submitBookingAndFinish(req, slot, freshChoice.id, BookingMode.DISCOVERED, reloggedIn, notify, startNano);
            }
            return Outcome.error(postError.getMessage(), elapsed(startNano));
        }

        if (postError != null && postError.status >= 400 && postError.status < 500
                && postError.status != 408 && postError.status != 409
                && !"EC_BOOKING_EXISTS_ON_BOOKING_SLOT".equals(postError.errorCode)) {
            lockStore.release(lockKey);
            if (postError.isAuth()) {
                return Outcome.needLogin("Your Ark session expired. Sign in again.", elapsed(startNano));
            }
            return Outcome.error(postError.getMessage(), elapsed(startNano));
        }

        // Verify booking via GET /booking (handles empty 200 POST body, timeout recovery, and EC_BOOKING_EXISTS)
        ArkApiClient.BookingInfo verified;
        try {
            verified = findCurrentBooking(api.getBookings(req.outlet), req.outlet, clock.nowMs());
        } catch (ArkApiClient.ApiException verifyErr) {
            return Outcome.error("Booking status could not be confirmed. Tap Book Now or check Ark Website.", elapsed(startNano));
        }
        if (verified != null) {
            lockStore.release(lockKey);
            return finishConfirmedBooking(req, verified, postError != null, passId, reloggedIn, notify, startNano);
        }
        if (postError != null) {
            return Outcome.error(postError.getMessage(), elapsed(startNano));
        }
        return Outcome.error("Booking could not be verified yet. Tap Book Now or check Ark Website.", elapsed(startNano));
    }

    /**
     * Completes a confirmed booking.
     * Speed optimization: if a verified cached Main Door exists for this (account, outlet), return READY
     * immediately without waiting for a sequential GET /booking/{id} RTT (UI refreshes doors asynchronously).
     * Otherwise fetch GET /booking/{id} (with 401 retry) and verify the booking truly exists on 404.
     */
    private Outcome finishConfirmedBooking(RunRequest req, ArkApiClient.BookingInfo booking, boolean reused,
                                           String selectedPassId, boolean reloggedIn,
                                           StatusListener notify, long startNano) {
        if (req.cachedMainDoor != null && !req.cachedMainDoor.id.isEmpty()) {
            return Outcome.ready(reused, true, booking,
                Collections.singletonList(req.cachedMainDoor), req.cachedMainDoor, selectedPassId, elapsed(startNano));
        }
        notify.onStatus("Loading door controls…");
        try {
            ArkApiClient.BookingDetails details = api.getBookingDetails(req.outlet, booking.id);
            ArkApiClient.BookingInfo fullBooking = details.booking != null && AppPolicy.validBookingId(details.booking.id)
                ? details.booking : booking;
            return Outcome.ready(reused, false, fullBooking, details.doors,
                ArkApiClient.pickMainDoor(details.doors), selectedPassId, elapsed(startNano));
        } catch (ArkApiClient.ApiException e) {
            if (e.isAuth() && !reloggedIn) {
                Outcome authFail = tryAutoRelogin(req, notify, startNano);
                if (authFail != null) return authFail;
                try {
                    ArkApiClient.BookingDetails details = api.getBookingDetails(req.outlet, booking.id);
                    ArkApiClient.BookingInfo fullBooking = details.booking != null && AppPolicy.validBookingId(details.booking.id)
                        ? details.booking : booking;
                    return Outcome.ready(reused, false, fullBooking, details.doors,
                        ArkApiClient.pickMainDoor(details.doors), selectedPassId, elapsed(startNano));
                } catch (ArkApiClient.ApiException retryErr) {
                    if (retryErr.isAuth()) return Outcome.needLogin("Your Ark session expired. Sign in again.", elapsed(startNano));
                }
            } else if (e.isAuth()) {
                return Outcome.needLogin("Your Ark session expired. Sign in again.", elapsed(startNano));
            } else if (e.status == 404) {
                return Outcome.error("Ark could not find that booking (404). Tap Book Now to check again.", elapsed(startNano));
            }
            // Booking was verified on GET /booking or POST 200; allow user to reload doors or open Ark Entry.
            return Outcome.ready(reused, false, booking, Collections.<ArkApiClient.DoorInfo>emptyList(),
                null, selectedPassId, elapsed(startNano));
        }
    }

    /** Background refresh of door list after fast cached-door presentation. */
    public ArkApiClient.BookingDetails refreshBookingDetails(String outlet, String bookingId) throws ArkApiClient.ApiException {
        return api.getBookingDetails(outlet, bookingId);
    }

    /** Background revalidation of a locally cached active booking. */
    public ArkApiClient.BookingInfo revalidateCurrentBooking(String outlet) throws ArkApiClient.ApiException {
        return findCurrentBooking(api.getBookings(outlet), outlet, clock.nowMs());
    }

    public UnlockOutcome unlockDoor(String outlet, String doorId, CredentialProvider credentialProvider) {
        long t0 = System.nanoTime();
        try {
            api.unlockDoor(outlet, doorId);
            return new UnlockOutcome(true, false, "Door unlocked!", elapsed(t0));
        } catch (ArkApiClient.ApiException e) {
            if (e.isAuth()) {
                Credentials creds = loadCredentials(credentialProvider);
                if (creds != null) {
                    ArkApiClient.AuthResult auth = api.signIn(creds.identifier, creds.password, creds.expectedIdentity);
                    if (auth.type == ArkApiClient.AuthResult.Type.SUCCESS) {
                        try {
                            api.unlockDoor(outlet, doorId);
                            return new UnlockOutcome(true, false, "Door unlocked!", elapsed(t0));
                        } catch (ArkApiClient.ApiException retryErr) {
                            return new UnlockOutcome(false, retryErr.isAuth(), retryErr.getMessage(), elapsed(t0));
                        }
                    }
                    return new UnlockOutcome(false, true, auth.message, elapsed(t0));
                }
            }
            return new UnlockOutcome(false, e.isAuth(), e.getMessage(), elapsed(t0));
        }
    }

    private Outcome tryAutoRelogin(RunRequest req, StatusListener notify, long startNano) {
        Credentials creds = loadCredentials(req.credentialProvider);
        if (creds == null) {
            return Outcome.needLogin("Sign in to Ark to continue.", elapsed(startNano));
        }
        notify.onStatus("Refreshing Ark sign-in…");
        ArkApiClient.AuthResult auth = api.signIn(creds.identifier, creds.password, creds.expectedIdentity);
        if (auth.type != ArkApiClient.AuthResult.Type.SUCCESS) {
            return handleAuthFailure(auth, startNano);
        }
        return null;
    }

    private static Credentials loadCredentials(CredentialProvider provider) {
        return provider == null ? null : provider.load();
    }

    private static boolean isStalePassError(ArkApiClient.ApiException e) {
        return "EC_INVALID_CORRESPONDING_ITEM_ID".equals(e.errorCode)
            || "EC_FAILED_TO_DEDUCT_USAGE_QUANTITY".equals(e.errorCode)
            || "EC_INSUFFICIENT_CREDITS_FOR_BOOKING".equals(e.errorCode)
            || "EC_SUBSCRIPTION_IS_ALREADY_FROZEN".equals(e.errorCode);
    }

    private Outcome handleAuthFailure(ArkApiClient.AuthResult auth, long startNano) {
        if (auth.type == ArkApiClient.AuthResult.Type.INVALID
                || auth.type == ArkApiClient.AuthResult.Type.MISMATCH
                || auth.type == ArkApiClient.AuthResult.Type.VERIFICATION) {
            return Outcome.needLogin(auth.message, elapsed(startNano));
        }
        return Outcome.error(auth.message.isEmpty() ? "Could not sign in to Ark." : auth.message, elapsed(startNano));
    }

    private static final class PassDiscovery {
        final List<ArkApiClient.PassInfo> passes;
        final boolean subsFailed;

        PassDiscovery(List<ArkApiClient.PassInfo> passes, boolean subsFailed) {
            this.passes = passes;
            this.subsFailed = subsFailed;
        }
    }

    private PassDiscovery collectPassesStrict(
            Future<List<ArkApiClient.PassInfo>> subsFuture,
            Future<List<ArkApiClient.PassInfo>> singlePassFuture)
            throws ArkApiClient.ApiException, InterruptedRequestException {
        List<ArkApiClient.PassInfo> combined = new ArrayList<>();
        ArkApiClient.ApiException subErr = null;
        ArkApiClient.ApiException singleErr = null;
        if (subsFuture != null) {
            try { combined.addAll(await(subsFuture)); } catch (ArkApiClient.ApiException e) { subErr = e; }
        }
        if (singlePassFuture != null) {
            try { combined.addAll(await(singlePassFuture)); } catch (ArkApiClient.ApiException e) { singleErr = e; }
        }
        Map<String, ArkApiClient.PassInfo> unique = new LinkedHashMap<>();
        for (ArkApiClient.PassInfo p : combined) {
            if (!unique.containsKey(p.id)) unique.put(p.id, p);
        }
        if (unique.isEmpty()) {
            if (subErr != null && subErr.isAuth()) throw subErr;
            if (singleErr != null && singleErr.isAuth()) throw singleErr;
            if (subErr != null && singleErr != null) throw subErr;
        }
        return new PassDiscovery(new ArrayList<>(unique.values()), subErr != null);
    }

    private static ArkApiClient.PassInfo pickPass(List<ArkApiClient.PassInfo> passes) {
        if (passes.size() == 1) return passes.get(0);
        return null;
    }

    private static ArkApiClient.BookingInfo findCurrentBooking(List<ArkApiClient.BookingInfo> bookings,
                                                               String outlet, long nowMs) {
        List<ArkApiClient.BookingInfo> matches = new ArrayList<>();
        for (ArkApiClient.BookingInfo b : bookings) {
            if (b != null && outlet.equals(b.outletId) && "gym-time".equals(b.purposeType)
                    && AppPolicy.slotContains(b.timeStart, b.timeEnd, nowMs)) {
                matches.add(b);
            }
        }
        if (matches.size() > 1) {
            throw new IllegalStateException("Multiple active bookings found. Open Ark Website to choose one.");
        }
        if (matches.size() == 1) {
            if (!AppPolicy.validBookingId(matches.get(0).id)) {
                throw new IllegalStateException("Active booking has no valid reference. Check Ark Website.");
            }
            return matches.get(0);
        }
        return null;
    }

    private static ArkApiClient.SlotInfo findCurrentSlot(List<ArkApiClient.SlotInfo> slots,
                                                         String outlet, long nowMs) {
        List<ArkApiClient.SlotInfo> matches = new ArrayList<>();
        for (ArkApiClient.SlotInfo s : slots) {
            if (s != null && !s.slotId.isEmpty() && outlet.equals(s.outletId) && "gym-time".equals(s.type)
                    && AppPolicy.slotContains(s.start, s.end, nowMs)) {
                matches.add(s);
            }
        }
        if (matches.size() > 1) {
            throw new IllegalStateException("Multiple current slots overlap. Open Ark Website to pick one.");
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private static boolean isSingleGymAccessRequirement(String requires) {
        if (requires == null) return false;
        List<String> reqs = new ArrayList<>();
        for (String part : requires.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) reqs.add(trimmed);
        }
        return reqs.size() == 1 && "gym-access".equals(reqs.get(0));
    }

    private static final class InterruptedRequestException extends Exception {}

    private static <T> T await(Future<T> future) throws ArkApiClient.ApiException, InterruptedRequestException {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedRequestException();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ArkApiClient.ApiException) throw (ArkApiClient.ApiException) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new ArkApiClient.ApiException(0, "", "Unexpected request error.", false);
        }
    }

    private static void cancelAll(Future<?>... futures) {
        for (Future<?> f : futures) {
            if (f != null) f.cancel(true);
        }
    }

    private static boolean sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static long elapsed(long startNano) {
        return Math.max(0L, (System.nanoTime() - startNano) / 1_000_000L);
    }
}
