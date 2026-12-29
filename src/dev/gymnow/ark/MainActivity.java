package dev.gymnow.ark;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public final class MainActivity extends Activity {
    private static final int COLOR_DARK = Color.rgb(15, 61, 58);
    private static final int COLOR_DARK_CHIP = Color.rgb(25, 84, 79);
    private static final int COLOR_BG = Color.rgb(245, 248, 247);
    private static final int COLOR_CARD = Color.WHITE;
    private static final int COLOR_EMERALD = Color.rgb(16, 152, 102);
    private static final int COLOR_EMERALD_DONE = Color.rgb(13, 122, 82);
    private static final int COLOR_EMERALD_SOFT = Color.rgb(230, 247, 240);
    private static final int COLOR_TEXT = Color.rgb(22, 36, 35);
    private static final int COLOR_MUTED = Color.rgb(92, 110, 108);
    private static final int COLOR_ERR_TEXT = Color.rgb(165, 34, 34);
    private static final int COLOR_BORDER = Color.rgb(218, 228, 226);

    private static final String ACTION_ENTRY_ONLY = "dev.gymnow.ark.ENTRY_ONLY";
    private static final String PREF_INSTANT_BOOK = "instantBookOnOpen";
    private static final String PREF_OUTLET = "outlet";
    private static final String PREF_ACCOUNT_ID = "accountIdentity";
    private static final String PREF_PASS_ID = "passId";
    private static final String PREF_PASS_OUTLET = "passOutlet";
    private static final String PREF_PASS_ACCOUNT = "passAccount";
    private static final String PREF_CACHED_BOOKING = "cachedBookingJson";
    private static final String PREF_CACHED_DOORS = "cachedDoorsJson";
    private static final String PREF_PENDING_LOCKS = "pendingBookingLocks";

    private final Map<String, String> outlets = new LinkedHashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gymtime-worker");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService bgRefreshPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gymtime-bg");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger runSeq = new AtomicInteger(0);

    private SharedPreferences prefs, schedules;
    private CredentialVault vault;
    private ArkApiClient api;
    private FastBookingOrchestrator orchestrator;

    private TextView gymPill, speedPill, headerMeta;
    private ProgressBar topProgress;

    private LinearLayout loadingPanel, readyPanel, loginPanel, errorPanel;
    private TextView loadingTitle, loadingDetail;
    private TextView readyBadge, readyEndText, readyRemaining, unlockFeedback;
    private Button unlockButton, openEntryWebButton;
    private LinearLayout doorChipsRow;

    private TextView loginMessage, loginError;
    private EditText loginEmail, loginPassword;
    private Button loginSubmitButton;

    private TextView errorTitle, errorDetail;
    private Button retryButton, errorWebButton;

    private Button navRefresh, navGym, navAccount, navWeb;
    private AlertDialog gymDialog;

    private volatile boolean cookiesLoaded;
    private boolean destroyed, busy, unlocking, entryOnly;
    private boolean pendingIntentHandled;
    private ArkApiClient.BookingInfo activeBooking;
    private long activeBookingEndsAt;
    private List<ArkApiClient.DoorInfo> activeDoors = Collections.emptyList();
    private ArkApiClient.DoorInfo selectedDoor;

    private final class PrefsPendingLockStore implements FastBookingOrchestrator.PendingLockStore {
        @Override
        public synchronized boolean tryAcquire(String key, long nowMs, long ttlMs) {
            Map<String, Object> map = readMap();
            Object prevObj = map.get(key);
            if (prevObj instanceof Number && nowMs - ((Number) prevObj).longValue() <= ttlMs) {
                return false;
            }
            map.put(key, nowMs);
            return pruneAndWrite(map, nowMs, ttlMs);
        }

        @Override
        public synchronized void release(String key) {
            Map<String, Object> map = readMap();
            if (map.remove(key) != null) {
                prefs.edit().putString(PREF_PENDING_LOCKS, MiniJson.stringify(map)).apply();
            }
        }

        @Override
        public synchronized void clearAll() {
            prefs.edit().remove(PREF_PENDING_LOCKS).apply();
        }

        private Map<String, Object> readMap() {
            String raw = prefs.getString(PREF_PENDING_LOCKS, null);
            if (raw == null || raw.isEmpty()) return new LinkedHashMap<>();
            try {
                return new LinkedHashMap<>(MiniJson.parseObject(raw));
            } catch (Exception ignored) {
                return new LinkedHashMap<>();
            }
        }

        private boolean pruneAndWrite(Map<String, Object> map, long nowMs, long ttlMs) {
            Map<String, Object> clean = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : map.entrySet()) {
                if (e.getValue() instanceof Number && nowMs - ((Number) e.getValue()).longValue() <= ttlMs) {
                    clean.put(e.getKey(), e.getValue());
                }
            }
            return prefs.edit().putString(PREF_PENDING_LOCKS, MiniJson.stringify(clean)).commit();
        }
    }

    @Override
    protected void onCreate(Bundle saved) {
        final long launchStartNano = System.nanoTime();
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        prefs = getSharedPreferences("gym_now", MODE_PRIVATE);
        schedules = getSharedPreferences("slot_schedules", MODE_PRIVATE);
        vault = new CredentialVault(this);
        api = new ArkApiClient(new ArkApiClient.LiveHttpsTransport());
        api.setCookiePersister(cookies -> vault.saveCookies(cookies));
        orchestrator = new FastBookingOrchestrator(api, System::currentTimeMillis, new PrefsPendingLockStore());

        try {
            loadOutlets();
        } catch (Exception error) {
            new AlertDialog.Builder(this)
                .setMessage("App files could not be loaded. Reinstall GymTime.")
                .setPositiveButton("Close", (d, w) -> finish())
                .setCancelable(false).show();
            return;
        }

        restoreCachedActiveBooking();
        final boolean requestedEntry = ACTION_ENTRY_ONLY.equals(getIntent().getAction());
        pendingIntentHandled = true;
        entryOnly = requestedEntry;
        if (!outlet().isEmpty() && (requestedEntry
                || (saved == null && isInstantBookEnabled() && !hasActiveLocalBooking()))) {
            startFlow(requestedEntry, true, launchStartNano);
        } else {
            worker.execute(this::ensureCookiesLoadedOnWorker);
        }

        buildScreen();
        handler.postDelayed(ticker, 15_000L);
        if (busy) {
            showFlowLoading();
        } else if (outlet().isEmpty()) {
            showErrorState("Choose your Ark Grit gym", "Tap Choose Gym below to pick your outlet.");
            selectGym();
        } else if (hasActiveLocalBooking()) {
            startFlow(false, false, launchStartNano);
        } else {
            worker.execute(() -> {
                boolean hasSession = api.hasSessionCookie();
                handler.post(() -> {
                    if (destroyed || busy || activeBooking != null) return;
                    if (!vault.hasLogin() && !hasSession) {
                        showLoginState("Sign in once to enable sub-second instant booking for " + gymName() + ".");
                    } else {
                        showErrorState("Ready for " + gymName(), "Tap Book Now to reserve the current slot.");
                        retryButton.setText("Book Now for " + gymName());
                    }
                });
            });
        }
    }

    private void showFlowLoading() {
        updateHeader();
        showLoadingState(entryOnly ? "Checking booking…" : "Booking " + gymName() + "…", "Connecting to Ark…");
    }

    private void ensureCookiesLoadedOnWorker() {
        if (cookiesLoaded) return;
        synchronized (this) {
            if (cookiesLoaded) return;
            api.loadCookies(vault.readCookies());
            cookiesLoaded = true;
        }
    }

    private boolean isInstantBookEnabled() {
        return prefs.getBoolean(PREF_INSTANT_BOOK, true);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable pillBg(int fillColor, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) d.setStroke(dp(strokeDp), strokeColor);
        return d;
    }

    private Button styledButton(String text, int bgColor, int textColor, int heightDp, int textSp) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(textSp);
        b.setTypeface(null, Typeface.BOLD);
        b.setBackground(pillBg(bgColor, 14, 0, 0));
        b.setMinHeight(dp(heightDp));
        b.setMinimumHeight(dp(heightDp));
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        return b;
    }

    private Button navButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTextColor(COLOR_TEXT);
        b.setTypeface(null, Typeface.BOLD);
        b.setBackground(pillBg(Color.WHITE, 12, COLOR_BORDER, 1));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(6), dp(8), dp(6), dp(8));
        return b;
    }

    private void buildScreen() {
        getWindow().setStatusBarColor(COLOR_DARK);
        getWindow().setNavigationBarColor(COLOR_BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setFitsSystemWindows(true);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(COLOR_DARK);
        header.setPadding(dp(18), dp(14), dp(18), dp(14));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView brand = new TextView(this);
        brand.setText("GymTime");
        brand.setTextColor(Color.WHITE);
        brand.setTextSize(22);
        brand.setTypeface(null, Typeface.BOLD);
        titleRow.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));

        speedPill = new TextView(this);
        speedPill.setTextSize(11);
        speedPill.setTextColor(Color.rgb(176, 236, 212));
        speedPill.setTypeface(null, Typeface.BOLD);
        speedPill.setBackground(pillBg(COLOR_DARK_CHIP, 12, 0, 0));
        speedPill.setPadding(dp(10), dp(4), dp(10), dp(4));
        speedPill.setVisibility(View.GONE);
        titleRow.addView(speedPill);
        header.addView(titleRow);

        LinearLayout outletRow = new LinearLayout(this);
        outletRow.setOrientation(LinearLayout.HORIZONTAL);
        outletRow.setGravity(Gravity.CENTER_VERTICAL);
        outletRow.setPadding(0, dp(10), 0, 0);

        gymPill = new TextView(this);
        gymPill.setTextSize(14);
        gymPill.setTextColor(Color.WHITE);
        gymPill.setTypeface(null, Typeface.BOLD);
        gymPill.setBackground(pillBg(COLOR_DARK_CHIP, 18, 0, 0));
        gymPill.setPadding(dp(14), dp(6), dp(14), dp(6));
        gymPill.setOnClickListener(v -> selectGym());
        outletRow.addView(gymPill);

        headerMeta = new TextView(this);
        headerMeta.setTextSize(12);
        headerMeta.setTextColor(Color.rgb(190, 220, 214));
        headerMeta.setPadding(dp(10), 0, 0, 0);
        outletRow.addView(headerMeta);
        header.addView(outletRow);

        root.addView(header);

        topProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        topProgress.setIndeterminate(true);
        topProgress.setVisibility(View.GONE);
        root.addView(topProgress, new LinearLayout.LayoutParams(-1, dp(4)));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(18), dp(16), dp(16));
        scroll.addView(body, new LinearLayout.LayoutParams(-1, -2));

        // 1. Loading Panel
        loadingPanel = createCard();
        loadingPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        ProgressBar spinner = new ProgressBar(this);
        loadingPanel.addView(spinner, new LinearLayout.LayoutParams(dp(44), dp(44)));
        loadingTitle = new TextView(this);
        loadingTitle.setTextSize(19);
        loadingTitle.setTypeface(null, Typeface.BOLD);
        loadingTitle.setTextColor(COLOR_TEXT);
        loadingTitle.setGravity(Gravity.CENTER);
        loadingTitle.setPadding(0, dp(14), 0, dp(4));
        loadingPanel.addView(loadingTitle);
        loadingDetail = new TextView(this);
        loadingDetail.setTextSize(13);
        loadingDetail.setTextColor(COLOR_MUTED);
        loadingDetail.setGravity(Gravity.CENTER);
        loadingPanel.addView(loadingDetail);
        body.addView(loadingPanel);

        // 2. Ready / Unlock Panel
        readyPanel = createCard();
        readyBadge = new TextView(this);
        readyBadge.setTextSize(12);
        readyBadge.setTypeface(null, Typeface.BOLD);
        readyBadge.setTextColor(COLOR_EMERALD_DONE);
        readyBadge.setBackground(pillBg(COLOR_EMERALD_SOFT, 14, 0, 0));
        readyBadge.setPadding(dp(12), dp(5), dp(12), dp(5));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(-2, -2);
        badgeLp.gravity = Gravity.CENTER_HORIZONTAL;
        readyPanel.addView(readyBadge, badgeLp);

        readyEndText = new TextView(this);
        readyEndText.setTextSize(22);
        readyEndText.setTypeface(null, Typeface.BOLD);
        readyEndText.setTextColor(COLOR_TEXT);
        readyEndText.setGravity(Gravity.CENTER);
        readyEndText.setPadding(0, dp(12), 0, dp(2));
        readyPanel.addView(readyEndText);

        readyRemaining = new TextView(this);
        readyRemaining.setTextSize(14);
        readyRemaining.setTextColor(COLOR_MUTED);
        readyRemaining.setGravity(Gravity.CENTER);
        readyRemaining.setPadding(0, 0, 0, dp(20));
        readyPanel.addView(readyRemaining);

        unlockButton = styledButton("UNLOCK MAIN DOOR", COLOR_EMERALD, Color.WHITE, 78, 19);
        unlockButton.setOnClickListener(v -> triggerUnlock());
        readyPanel.addView(unlockButton, new LinearLayout.LayoutParams(-1, dp(78)));

        unlockFeedback = new TextView(this);
        unlockFeedback.setTextSize(14);
        unlockFeedback.setTypeface(null, Typeface.BOLD);
        unlockFeedback.setGravity(Gravity.CENTER);
        unlockFeedback.setPadding(0, dp(12), 0, 0);
        unlockFeedback.setVisibility(View.GONE);
        readyPanel.addView(unlockFeedback);

        doorChipsRow = new LinearLayout(this);
        doorChipsRow.setOrientation(LinearLayout.VERTICAL);
        doorChipsRow.setPadding(0, dp(14), 0, 0);
        readyPanel.addView(doorChipsRow);

        openEntryWebButton = styledButton("Open Ark Entry Page", Color.rgb(236, 242, 240), COLOR_TEXT, 46, 13);
        openEntryWebButton.setOnClickListener(v -> openEntryInBrowser());
        LinearLayout.LayoutParams entryWebLp = new LinearLayout.LayoutParams(-1, dp(46));
        entryWebLp.topMargin = dp(12);
        readyPanel.addView(openEntryWebButton, entryWebLp);
        body.addView(readyPanel);

        // 3. Inline Sign-In Panel
        loginPanel = createCard();
        TextView loginHead = new TextView(this);
        loginHead.setText("Sign in to Ark");
        loginHead.setTextSize(20);
        loginHead.setTypeface(null, Typeface.BOLD);
        loginHead.setTextColor(COLOR_TEXT);
        loginPanel.addView(loginHead);

        loginMessage = new TextView(this);
        loginMessage.setTextSize(13);
        loginMessage.setTextColor(COLOR_MUTED);
        loginMessage.setPadding(0, dp(6), 0, dp(14));
        loginPanel.addView(loginMessage);

        loginEmail = new EditText(this);
        loginEmail.setHint("Ark email address");
        loginEmail.setSingleLine(true);
        loginEmail.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        loginEmail.setBackground(pillBg(COLOR_BG, 12, COLOR_BORDER, 1));
        loginEmail.setPadding(dp(14), dp(12), dp(14), dp(12));
        loginEmail.setSaveEnabled(false);
        loginPanel.addView(loginEmail, new LinearLayout.LayoutParams(-1, -2));

        loginPassword = new EditText(this);
        loginPassword.setHint("Ark password");
        loginPassword.setSingleLine(true);
        loginPassword.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        loginPassword.setBackground(pillBg(COLOR_BG, 12, COLOR_BORDER, 1));
        loginPassword.setPadding(dp(14), dp(12), dp(14), dp(12));
        loginPassword.setSaveEnabled(false);
        LinearLayout.LayoutParams pwLp = new LinearLayout.LayoutParams(-1, -2);
        pwLp.topMargin = dp(10);
        loginPanel.addView(loginPassword, pwLp);

        CheckBox showPw = new CheckBox(this);
        showPw.setText("Show password");
        showPw.setTextSize(13);
        showPw.setTextColor(COLOR_MUTED);
        showPw.setOnCheckedChangeListener((btn, checked) -> {
            int pos = loginPassword.getSelectionEnd();
            loginPassword.setInputType(InputType.TYPE_CLASS_TEXT | (checked
                ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            if (pos >= 0) loginPassword.setSelection(pos);
        });
        LinearLayout.LayoutParams showLp = new LinearLayout.LayoutParams(-2, -2);
        showLp.topMargin = dp(6);
        loginPanel.addView(showPw, showLp);

        loginError = new TextView(this);
        loginError.setTextColor(COLOR_ERR_TEXT);
        loginError.setTextSize(13);
        loginError.setPadding(0, dp(6), 0, dp(6));
        loginError.setVisibility(View.GONE);
        loginPanel.addView(loginError);

        loginSubmitButton = styledButton("Sign In & Instant Book", COLOR_DARK, Color.WHITE, 54, 15);
        loginSubmitButton.setOnClickListener(v -> submitInlineLogin());
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, dp(54));
        subLp.topMargin = dp(10);
        loginPanel.addView(loginSubmitButton, subLp);

        TextView privacyNote = new TextView(this);
        privacyNote.setText("Sent directly to api.arkkies.com over HTTPS and encrypted on this phone using Android Keystore.");
        privacyNote.setTextSize(11);
        privacyNote.setTextColor(COLOR_MUTED);
        privacyNote.setPadding(0, dp(10), 0, 0);
        loginPanel.addView(privacyNote);
        body.addView(loginPanel);

        // 4. Error / Empty Panel
        errorPanel = createCard();
        errorPanel.setBackground(pillBg(COLOR_CARD, 18, COLOR_BORDER, 1));
        errorTitle = new TextView(this);
        errorTitle.setTextSize(18);
        errorTitle.setTypeface(null, Typeface.BOLD);
        errorTitle.setTextColor(COLOR_TEXT);
        errorPanel.addView(errorTitle);

        errorDetail = new TextView(this);
        errorDetail.setTextSize(14);
        errorDetail.setTextColor(COLOR_MUTED);
        errorDetail.setPadding(0, dp(8), 0, dp(18));
        errorPanel.addView(errorDetail);

        retryButton = styledButton("Book Now / Retry", COLOR_EMERALD, Color.WHITE, 56, 16);
        retryButton.setOnClickListener(v -> {
            if (outlet().isEmpty()) selectGym();
            else startFlow(false, true, System.nanoTime());
        });
        errorPanel.addView(retryButton, new LinearLayout.LayoutParams(-1, dp(56)));

        errorWebButton = styledButton("Open Ark Website", Color.rgb(236, 242, 240), COLOR_TEXT, 48, 14);
        errorWebButton.setOnClickListener(v -> openArkWebsite());
        LinearLayout.LayoutParams webLp = new LinearLayout.LayoutParams(-1, dp(48));
        webLp.topMargin = dp(10);
        errorPanel.addView(errorWebButton, webLp);
        body.addView(errorPanel);

        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        // Bottom 4-button Navigation Bar
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setPadding(dp(12), dp(8), dp(12), dp(12));
        nav.setBackgroundColor(COLOR_BG);

        navRefresh = navButton("Book Now");
        navGym = navButton("Gym");
        navAccount = navButton("Account");
        navWeb = navButton("Ark Web");

        Button[] navButtons = new Button[]{navRefresh, navGym, navAccount, navWeb};
        for (int i = 0; i < navButtons.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1);
            if (i > 0) lp.leftMargin = dp(6);
            nav.addView(navButtons[i], lp);
        }
        navRefresh.setOnClickListener(v -> {
            if (outlet().isEmpty()) selectGym();
            else startFlow(false, true, System.nanoTime());
        });
        navGym.setOnClickListener(v -> selectGym());
        navAccount.setOnClickListener(v -> showAccountMenu());
        navWeb.setOnClickListener(v -> openArkWebsite());

        root.addView(nav);
        setContentView(root);
        updateHeader();
        showOnly(loadingPanel);
    }

    private LinearLayout createCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(pillBg(COLOR_CARD, 20, COLOR_BORDER, 1));
        card.setPadding(dp(20), dp(22), dp(20), dp(22));
        card.setVisibility(View.GONE);
        return card;
    }

    private void showOnly(View target) {
        loadingPanel.setVisibility(target == loadingPanel ? View.VISIBLE : View.GONE);
        readyPanel.setVisibility(target == readyPanel ? View.VISIBLE : View.GONE);
        loginPanel.setVisibility(target == loginPanel ? View.VISIBLE : View.GONE);
        errorPanel.setVisibility(target == errorPanel ? View.VISIBLE : View.GONE);
    }

    private void loadOutlets() throws Exception {
        String raw = asset("outlets.json");
        List<Object> directory = MiniJson.parseArray(raw);
        for (Object item : directory) {
            Map<String, Object> obj = MiniJson.asObject(item);
            if (obj == null) throw new IllegalStateException("Invalid gym directory");
            String id = MiniJson.asString(obj.get("id"));
            String name = MiniJson.asString(obj.get("name"));
            if (!AppPolicy.validOutlet(id) || name == null || name.isEmpty() || outlets.containsKey(id)) {
                throw new IllegalStateException("Invalid gym directory");
            }
            outlets.put(id, name);
        }
        if (outlets.isEmpty()) throw new IllegalStateException("Empty gym directory");
    }

    private String outlet() {
        String selected = prefs.getString(PREF_OUTLET, "");
        return outlets.containsKey(selected) ? selected : "";
    }

    private String gymName() {
        String id = outlet();
        return outlets.containsKey(id) ? outlets.get(id) : "Choose gym";
    }

    private String accountIdentity() {
        return prefs.getString(PREF_ACCOUNT_ID, "");
    }

    private String cachedPassIdForCurrentOutlet() {
        if (!outlet().equals(prefs.getString(PREF_PASS_OUTLET, ""))) return "";
        if (!accountIdentity().equals(prefs.getString(PREF_PASS_ACCOUNT, ""))) return "";
        return prefs.getString(PREF_PASS_ID, "");
    }

    private void updateHeader() {
        String name = gymName();
        gymPill.setText(name + " ▾");
        headerMeta.setText(entryOnly ? "Entry only" : (isInstantBookEnabled() ? "Instant book ON" : "Manual book"));
        boolean hasOutlet = !outlet().isEmpty();
        boolean interactive = !busy && !unlocking;
        gymPill.setEnabled(interactive);
        navRefresh.setEnabled(interactive && hasOutlet);
        navGym.setEnabled(interactive);
        navAccount.setEnabled(interactive && hasOutlet);
        navWeb.setEnabled(hasOutlet);
        topProgress.setVisibility(busy || unlocking ? View.VISIBLE : View.GONE);
    }

    private boolean hasActiveLocalBooking() {
        return activeBooking != null
            && outlet().equals(activeBooking.outletId)
            && activeBookingEndsAt > System.currentTimeMillis() + 15_000L
            && !activeDoors.isEmpty();
    }

    private void startFlow(boolean isEntryOnly, boolean forceNetwork, long startNano) {
        if (destroyed || outlet().isEmpty() || unlocking) return;
        this.entryOnly = isEntryOnly;
        if (!forceNetwork && hasActiveLocalBooking()) {
            speedPill.setText("⚡ Instant");
            speedPill.setVisibility(View.VISIBLE);
            renderReadyState(true);
            refreshAfterReady(true, true, true);
            return;
        }
        final int seq = runSeq.incrementAndGet();
        busy = true;
        if (loadingPanel != null) showFlowLoading();

        final String currentOutlet = outlet();
        final String currentGymName = gymName();
        final String preferredPass = cachedPassIdForCurrentOutlet();
        final String currentAccount = accountIdentity();
        final String key = SlotScheduleLedger.key(currentAccount, currentOutlet);

        worker.execute(() -> {
            ensureCookiesLoadedOnWorker();
            if (!vault.hasLogin() && !api.hasSessionCookie()) {
                handler.post(() -> {
                    if (destroyed || seq != runSeq.get()) return;
                    busy = false;
                    showLoginState("Sign in once to enable sub-second instant booking for " + currentGymName + ".");
                });
                return;
            }
            ArkApiClient.DoorInfo cachedMainDoor = readCachedMainDoor(currentAccount, currentOutlet);
            ArkApiClient.SlotInfo slot = isEntryOnly || cachedMainDoor == null || preferredPass.isEmpty() ? null
                : SlotScheduleLedger.decode(currentOutlet, schedules.getString(key, null)).current(System.currentTimeMillis());
            FastBookingOrchestrator.RunRequest req = new FastBookingOrchestrator.RunRequest(
                currentOutlet,
                currentGymName,
                preferredPass,
                currentAccount.isEmpty() ? "session" : currentAccount,
                isEntryOnly,
                this::loadCredentialsLazilyOnWorker,
                cachedMainDoor, slot);
            FastBookingOrchestrator.Outcome outcome = orchestrator.run(req, new FastBookingOrchestrator.StatusListener() {
                @Override public void onStatus(String msg) {
                    handler.post(() -> {
                        if (!destroyed && seq == runSeq.get()) loadingDetail.setText(msg);
                    });
                }

                @Override public void onSlots(List<ArkApiClient.SlotInfo> slots) {
                    if (seq == runSeq.get()) {
                        bgRefreshPool.execute(() -> saveSchedule(seq, currentAccount, currentOutlet, slots));
                    }
                }

                @Override public void onCacheRejected() {
                    if (seq != runSeq.get()) return;
                    schedules.edit().remove(key).apply();
                    prefs.edit().remove(PREF_PASS_ID).remove(PREF_PASS_ACCOUNT).remove(PREF_PASS_OUTLET).apply();
                }
            }, startNano);
            handler.post(() -> {
                if (destroyed || seq != runSeq.get()) return;
                busy = false;
                if (outcome.type == FastBookingOrchestrator.Outcome.Type.CANCELLED) {
                    updateHeader();
                    return;
                }
                handleOutcome(currentOutlet, currentAccount, outcome, startNano);
            });
        });
    }

    private void handleOutcome(String expectedOutlet, String expectedAccount, FastBookingOrchestrator.Outcome outcome, long startNano) {
        if (!expectedOutlet.equals(outlet()) || !expectedAccount.equals(accountIdentity())) {
            updateHeader();
            return;
        }
        long elapsedMs = (System.nanoTime() - startNano) / 1_000_000L;
        if (elapsedMs > 0) {
            speedPill.setText("⚡ " + AppPolicy.formatElapsedMs(elapsedMs));
            speedPill.setVisibility(View.VISIBLE);
        }
        switch (outcome.type) {
            case READY:
                activeBooking = outcome.booking;
                activeBookingEndsAt = outcome.bookingEndsAt;
                activeDoors = outcome.doors;
                selectedDoor = outcome.preferredDoor;
                if (!outcome.selectedPassId.isEmpty()) {
                    prefs.edit()
                        .putString(PREF_PASS_ID, outcome.selectedPassId)
                        .putString(PREF_PASS_OUTLET, expectedOutlet)
                        .putString(PREF_PASS_ACCOUNT, expectedAccount)
                        .apply();
                }
                if (!outcome.usedCachedDoor) {
                    saveCachedMainDoor(expectedAccount, expectedOutlet, outcome.preferredDoor);
                }
                persistCachedActiveBooking();
                renderReadyState(outcome.reusedBooking);
                refreshAfterReady(outcome.needsBookingReconcile, outcome.usedCachedDoor, outcome.reusedBooking);
                break;

            case NO_BOOKING:
                clearActiveBooking();
                showErrorState("No active booking at " + gymName(), outcome.message);
                retryButton.setText("Book Now for " + gymName());
                break;

            case NEED_LOGIN:
                clearActiveBooking();
                showLoginState(outcome.message.isEmpty() ? "Sign in to Ark to continue." : outcome.message);
                break;

            case NEED_PASS_SELECTION:
                showPassPickerDialog(expectedOutlet, expectedAccount, outcome.passChoices);
                break;

            case ERROR:
            default:
                showErrorState("Could not complete booking",
                    outcome.message.isEmpty() ? "Check your connection and try again." : outcome.message);
                retryButton.setText("Try Again");
                break;
        }
        updateHeader();
    }

    private void saveSchedule(int seq, String account, String outletId, List<ArkApiClient.SlotInfo> slots) {
        if (account.isEmpty() || seq != runSeq.get()) return;
        String json = SlotScheduleLedger.encode(outletId, slots, System.currentTimeMillis());
        if (seq == runSeq.get()) schedules.edit().putString(SlotScheduleLedger.key(account, outletId), json).apply();
    }

    private void refreshAfterReady(boolean lookup, boolean refreshDoors, boolean reused) {
        final String gym = outlet();
        final String account = accountIdentity();
        final int seq = runSeq.get();
        final ArkApiClient.BookingInfo original = activeBooking;
        bgRefreshPool.execute(() -> {
            ensureCookiesLoadedOnWorker();
            if (!api.hasSessionCookie() || seq != runSeq.get()) return;
            try {
                ArkApiClient.BookingInfo live = lookup ? orchestrator.revalidateCurrentBooking(gym) : original;
                if (live == null) {
                    bookingEnded(seq);
                    return;
                }
                if (lookup) {
                    handler.post(() -> {
                        if (seq != runSeq.get() || activeBooking != original) return;
                        activeBooking = live;
                        activeBookingEndsAt = AppPolicy.parseArkTimestamp(live.timeEnd);
                        persistCachedActiveBooking();
                        if (!unlocking) updateRemainingText();
                    });
                }
                if (refreshDoors && seq == runSeq.get()) {
                    ArkApiClient.BookingDetails details = orchestrator.refreshBookingDetails(gym, live.id);
                    handler.post(() -> {
                        if (seq != runSeq.get() || activeBooking != live) return;
                        activeDoors = details.doors;
                        selectedDoor = ArkApiClient.pickMainDoor(activeDoors);
                        saveCachedMainDoor(account, gym, selectedDoor);
                        persistCachedActiveBooking();
                        if (!unlocking) renderReadyState(reused);
                    });
                }
            } catch (ArkApiClient.ApiException e) {
                if (e.status == 404) {
                    bookingEnded(seq);
                    return;
                }
            } catch (IllegalStateException ambiguous) {
                bookingEnded(seq);
                return;
            }
            if (seq != runSeq.get() || account.isEmpty()) return;
            String raw = schedules.getString(SlotScheduleLedger.key(account, gym), null);
            if (SlotScheduleLedger.decode(gym, raw).needsRefresh(System.currentTimeMillis())) {
                try {
                    saveSchedule(seq, account, gym, api.getSlots(gym));
                } catch (ArkApiClient.ApiException ignored) {}
            }
        });
    }

    private void bookingEnded(int seq) {
        handler.post(() -> {
            if (seq != runSeq.get() || activeBooking == null) return;
            clearActiveBooking();
            showErrorState("Booking no longer active", "Tap Book Now to check your booking at " + gymName() + ".");
            retryButton.setText("Book Now for " + gymName());
        });
    }

    private void renderReadyState(boolean reused) {
        showOnly(readyPanel);
        readyBadge.setText(reused ? "ACTIVE BOOKING · READY" : "BOOKED NOW · READY");
        String endLabel = AppPolicy.bookingEndLabel(activeBookingEndsAt, System.currentTimeMillis());
        readyEndText.setText(endLabel.isEmpty() ? "Active booking at " + gymName() : endLabel);
        updateRemainingText();

        doorChipsRow.removeAllViews();
        unlockFeedback.setVisibility(View.GONE);

        if (activeDoors.isEmpty()) {
            unlockButton.setText("RELOAD DOOR CONTROLS");
            unlockButton.setBackground(pillBg(COLOR_DARK, 16, 0, 0));
            unlockButton.setEnabled(true);
            openEntryWebButton.setVisibility(View.VISIBLE);
        } else if (selectedDoor == null) {
            unlockButton.setText("SELECT A DOOR BELOW");
            unlockButton.setBackground(pillBg(COLOR_MUTED, 16, 0, 0));
            unlockButton.setEnabled(false);
            openEntryWebButton.setVisibility(View.GONE);
            renderDoorPicker(reused);
        } else {
            unlockButton.setText("UNLOCK " + selectedDoor.name.toUpperCase(Locale.ROOT));
            unlockButton.setBackground(pillBg(COLOR_EMERALD, 16, 0, 0));
            unlockButton.setEnabled(true);
            openEntryWebButton.setVisibility(View.GONE);
            if (activeDoors.size() > 1) renderDoorPicker(reused);
        }
        updateHeader();
    }

    private void renderDoorPicker(boolean reused) {
        TextView pickLabel = new TextView(this);
        pickLabel.setText("Choose door:");
        pickLabel.setTextSize(12);
        pickLabel.setTextColor(COLOR_MUTED);
        pickLabel.setPadding(0, 0, 0, dp(6));
        doorChipsRow.addView(pickLabel);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < activeDoors.size(); i++) {
            final ArkApiClient.DoorInfo door = activeDoors.get(i);
            boolean isSelected = selectedDoor != null && door.id.equals(selectedDoor.id);
            Button chip = new Button(this);
            chip.setText(door.name);
            chip.setAllCaps(false);
            chip.setTextSize(12);
            chip.setTypeface(null, isSelected ? Typeface.BOLD : Typeface.NORMAL);
            chip.setTextColor(isSelected ? Color.WHITE : COLOR_TEXT);
            chip.setBackground(pillBg(isSelected ? COLOR_DARK : COLOR_BG, 18, COLOR_BORDER, isSelected ? 0 : 1));
            chip.setPadding(dp(12), dp(6), dp(12), dp(6));
            chip.setOnClickListener(v -> {
                selectedDoor = door;
                renderReadyState(reused);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1);
            if (i > 0) lp.leftMargin = dp(8);
            row.addView(chip, lp);
        }
        doorChipsRow.addView(row);
    }

    private void updateRemainingText() {
        if (activeBookingEndsAt <= 0) {
            readyRemaining.setText(gymName());
            return;
        }
        String rem = AppPolicy.remainingLabel(activeBookingEndsAt, System.currentTimeMillis());
        readyRemaining.setText(rem.isEmpty() ? "Slot ended — tap Book Now for next slot" : (gymName() + " · " + rem));
    }

    private void triggerUnlock() {
        if (unlocking || busy || destroyed) return;
        if (activeDoors.isEmpty()) {
            startFlow(true, true, System.nanoTime());
            return;
        }
        if (selectedDoor == null) {
            Toast.makeText(this, "Choose a door first.", Toast.LENGTH_SHORT).show();
            return;
        }
        // Never silently convert an expired unlock tap into a new booking!
        if (activeBookingEndsAt > 0 && System.currentTimeMillis() >= activeBookingEndsAt) {
            clearActiveBooking();
            showErrorState("Booking ended", "Your slot at " + gymName() + " has ended. Tap Book Now to reserve the next slot.");
            retryButton.setText("Book Now for " + gymName());
            return;
        }
        unlockButton.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        unlocking = true;
        final int seq = runSeq.get();
        final String doorId = selectedDoor.id;
        final String doorName = selectedDoor.name;
        final String currentOutlet = outlet();
        final String currentAccount = accountIdentity();

        unlockButton.setEnabled(false);
        unlockButton.setText("UNLOCKING…");
        unlockFeedback.setVisibility(View.GONE);
        updateHeader();

        worker.execute(() -> {
            ensureCookiesLoadedOnWorker();
            FastBookingOrchestrator.UnlockOutcome res = orchestrator.unlockDoor(
                currentOutlet, doorId, this::loadCredentialsLazilyOnWorker);
            runOnUiThread(() -> {
                if (destroyed || seq != runSeq.get() || !currentOutlet.equals(outlet())
                        || !currentAccount.equals(accountIdentity())) {
                    unlocking = false;
                    updateHeader();
                    return;
                }
                unlocking = false;
                updateHeader();
                if (activeBooking == null) return;
                if (selectedDoor == null || !doorId.equals(selectedDoor.id)) {
                    renderReadyState(true);
                    unlockFeedback.setText(res.ok ? doorName + " unlocked." : res.message);
                    unlockFeedback.setVisibility(View.VISIBLE);
                    return;
                }
                if (res.ok) {
                    speedPill.setText("⚡ " + AppPolicy.formatElapsedMs(res.elapsedMs));
                    speedPill.setVisibility(View.VISIBLE);
                    unlockButton.setText(doorName.toUpperCase(Locale.ROOT) + " UNLOCKED ✓");
                    unlockButton.setBackground(pillBg(COLOR_EMERALD_DONE, 16, 0, 0));
                    unlockFeedback.setText("Door unlocked! Push open now.");
                    unlockFeedback.setTextColor(COLOR_EMERALD_DONE);
                    unlockFeedback.setVisibility(View.VISIBLE);
                    handler.postDelayed(() -> {
                        if (!destroyed && !unlocking && seq == runSeq.get() && selectedDoor != null) {
                            unlockButton.setEnabled(true);
                            unlockButton.setText("UNLOCK " + selectedDoor.name.toUpperCase(Locale.ROOT));
                            unlockButton.setBackground(pillBg(COLOR_EMERALD, 16, 0, 0));
                        }
                    }, 2200L);
                } else if (res.needLogin) {
                    showLoginState(res.message.isEmpty() ? "Session expired. Sign in to unlock." : res.message);
                } else {
                    unlockButton.setEnabled(true);
                    unlockButton.setText("TRY UNLOCK AGAIN");
                    unlockFeedback.setText(res.message.isEmpty() ? "Unlock failed — tap again or open Ark Entry." : res.message);
                    unlockFeedback.setTextColor(COLOR_ERR_TEXT);
                    unlockFeedback.setVisibility(View.VISIBLE);
                    openEntryWebButton.setVisibility(View.VISIBLE);
                }
            });
        });
    }

    private void showLoadingState(String title, String detail) {
        loadingTitle.setText(title);
        loadingDetail.setText(detail);
        showOnly(loadingPanel);
    }

    private void showLoginState(String message) {
        loginMessage.setText(message);
        loginError.setVisibility(View.GONE);
        loginSubmitButton.setEnabled(true);
        loginSubmitButton.setText("Sign In & Instant Book");
        if (loginEmail.getText().toString().trim().isEmpty() && vault.hasLogin()) {
            worker.execute(() -> {
                FastBookingOrchestrator.Credentials saved = loadCredentialsLazilyOnWorker();
                if (saved != null) {
                    runOnUiThread(() -> {
                        if (!destroyed && loginEmail.getText().toString().trim().isEmpty()) {
                            loginEmail.setText(saved.identifier);
                        }
                    });
                }
            });
        }
        showOnly(loginPanel);
        updateHeader();
    }

    private void showErrorState(String title, String detail) {
        errorTitle.setText(title);
        errorDetail.setText(detail);
        showOnly(errorPanel);
        updateHeader();
    }

    private void submitInlineLogin() {
        if (busy || unlocking || destroyed) return;
        String email = loginEmail.getText().toString().trim();
        String pw = loginPassword.getText().toString();
        if (email.isEmpty() || pw.isEmpty()) {
            loginError.setText("Enter both your Ark email and password.");
            loginError.setVisibility(View.VISIBLE);
            return;
        }
        if (email.length() > 320 || pw.length() > 4096) {
            loginError.setText("Check your login details.");
            loginError.setVisibility(View.VISIBLE);
            return;
        }
        final int seq = runSeq.incrementAndGet();
        final long startNano = System.nanoTime();
        busy = true;
        loginError.setVisibility(View.GONE);
        loginSubmitButton.setEnabled(false);
        loginSubmitButton.setText("Signing in…");
        updateHeader();

        worker.execute(() -> {
            ensureCookiesLoadedOnWorker();
            ArkApiClient.AuthResult result = api.signIn(email, pw, "");
            boolean saveFailed = false;
            if (result.type == ArkApiClient.AuthResult.Type.SUCCESS) {
                try {
                    vault.save(new CredentialVault.Login(email, pw, result.identity));
                } catch (Exception ignored) {
                    saveFailed = true;
                }
            }
            final boolean finalSaveFailed = saveFailed;
            long ms = Math.max(0L, (System.nanoTime() - startNano) / 1_000_000L);
            runOnUiThread(() -> {
                if (destroyed || seq != runSeq.get()) return;
                busy = false;
                if (result.type == ArkApiClient.AuthResult.Type.SUCCESS) {
                    String prevAccount = accountIdentity();
                    if (!prevAccount.equals(result.identity)) {
                        clearActiveBooking();
                        prefs.edit()
                            .putString(PREF_ACCOUNT_ID, result.identity)
                            .remove(PREF_PASS_ID)
                            .remove(PREF_PASS_OUTLET)
                            .remove(PREF_PASS_ACCOUNT)
                            .apply();
                    }
                    loginPassword.setText("");
                    if (finalSaveFailed) {
                        Toast.makeText(this, "Signed in, but password could not be saved in Keystore.", Toast.LENGTH_LONG).show();
                    }
                    speedPill.setText("⚡ " + AppPolicy.formatElapsedMs(ms));
                    speedPill.setVisibility(View.VISIBLE);
                    if (outlet().isEmpty()) {
                        updateHeader();
                        selectGym();
                    } else {
                        startFlow(entryOnly, true, startNano);
                    }
                } else {
                    loginSubmitButton.setEnabled(true);
                    loginSubmitButton.setText("Sign In & Instant Book");
                    loginError.setText(result.message.isEmpty() ? "Could not sign in to Ark." : result.message);
                    loginError.setVisibility(View.VISIBLE);
                    updateHeader();
                }
            });
        });
    }

    private void showPassPickerDialog(String outletId, String accountId, List<ArkApiClient.PassInfo> passes) {
        String[] labels = new String[passes.size()];
        for (int i = 0; i < passes.size(); i++) {
            ArkApiClient.PassInfo p = passes.get(i);
            labels[i] = p.name + (p.isSubscription ? " (Subscription)" : " (Single/Pack Pass)");
        }
        new AlertDialog.Builder(this)
            .setTitle("Choose pass for " + gymName())
            .setItems(labels, (d, which) -> {
                ArkApiClient.PassInfo chosen = passes.get(which);
                prefs.edit()
                    .putString(PREF_PASS_ID, chosen.id)
                    .putString(PREF_PASS_OUTLET, outletId)
                    .putString(PREF_PASS_ACCOUNT, accountId)
                    .apply();
                startFlow(false, true, System.nanoTime());
            })
            .setNegativeButton("Cancel", (d, w) -> showErrorState("Pass selection cancelled", "Tap Book Now when ready."))
            .show();
    }

    private void selectGym() {
        if (busy || unlocking || gymDialog != null || destroyed) return;
        LinearLayout picker = new LinearLayout(this);
        picker.setOrientation(LinearLayout.VERTICAL);
        picker.setFocusableInTouchMode(true);

        EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("Search gyms");
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(-1, -2);
        searchLp.setMargins(dp(20), dp(8), dp(20), dp(4));
        picker.addView(search, searchLp);

        ListView list = new ListView(this);
        ArrayAdapter<String> names = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
        list.setAdapter(names);
        picker.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));

        TextView empty = new TextView(this);
        empty.setText("No matching gyms");
        empty.setPadding(dp(20), dp(12), dp(20), 0);
        picker.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setEmptyView(empty);

        ArrayList<String> matchingIds = new ArrayList<>();
        filterGyms("", matchingIds, names);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                filterGyms(s.toString(), matchingIds, names);
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("Choose Ark Grit gym")
            .setView(picker)
            .setNegativeButton("Cancel", null)
            .create();
        list.setOnItemClickListener((parent, row, position, id) -> {
            String selected = matchingIds.get(position);
            dialog.dismiss();
            setGym(selected);
        });
        gymDialog = dialog;
        dialog.setOnDismissListener(d -> { if (gymDialog == dialog) gymDialog = null; });
        picker.requestFocus();
        dialog.show();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void filterGyms(String query, ArrayList<String> matchingIds, ArrayAdapter<String> names) {
        String term = query.trim().toLowerCase(Locale.ROOT);
        matchingIds.clear();
        names.setNotifyOnChange(false);
        names.clear();
        for (Map.Entry<String, String> entry : outlets.entrySet()) {
            if (!entry.getValue().toLowerCase(Locale.ROOT).contains(term)) continue;
            matchingIds.add(entry.getKey());
            names.add(entry.getValue());
        }
        names.notifyDataSetChanged();
    }

    private void setGym(String value) {
        if (!outlets.containsKey(value)) return;
        boolean changed = !value.equals(outlet());
        prefs.edit()
            .putString(PREF_OUTLET, value)
            .remove(PREF_PASS_ID)
            .remove(PREF_PASS_OUTLET)
            .remove(PREF_PASS_ACCOUNT)
            .apply();
        if (changed) {
            runSeq.incrementAndGet();
            clearActiveBooking();
        }
        updateHeader();
        if (!vault.hasLogin() && !api.hasSessionCookie()) {
            showLoginState("Sign in once to enable instant booking at " + gymName() + ".");
        } else if (entryOnly || isInstantBookEnabled()) {
            startFlow(entryOnly, true, System.nanoTime());
        } else {
            showErrorState("Gym set to " + gymName(), "Tap Book Now when you are ready.");
            retryButton.setText("Book Now for " + gymName());
        }
    }

    private void showAccountMenu() {
        if (busy || unlocking || destroyed) return;
        String autoLabel = isInstantBookEnabled()
            ? "Instant book on open: ON (tap to turn OFF)"
            : "Instant book on open: OFF (tap to turn ON)";
        String[] actions = {
            autoLabel,
            "Update Ark login / password",
            "Check entry only (don't book)",
            "Choose pass / subscription again",
            "Add Entry Only home shortcut",
            "Reset stuck booking lock & door cache",
            "Sign out & forget login",
            "About & privacy"
        };
        new AlertDialog.Builder(this).setTitle("Account & Settings").setItems(actions, (d, which) -> {
            if (which == 0) {
                boolean next = !isInstantBookEnabled();
                prefs.edit().putBoolean(PREF_INSTANT_BOOK, next).apply();
                updateHeader();
                Toast.makeText(this, next ? "Instant book on open enabled" : "Instant book on open disabled", Toast.LENGTH_SHORT).show();
            } else if (which == 1) {
                showLoginState("Enter your Ark email and password to update your saved login.");
            } else if (which == 2) {
                startFlow(true, true, System.nanoTime());
            } else if (which == 3) {
                prefs.edit().remove(PREF_PASS_ID).remove(PREF_PASS_OUTLET).remove(PREF_PASS_ACCOUNT).apply();
                Toast.makeText(this, "You will be asked to choose a pass if multiple match.", Toast.LENGTH_SHORT).show();
            } else if (which == 4) {
                pinEntryShortcut();
            } else if (which == 5) {
                orchestrator.clearPendingLocks();
            schedules.edit().clear().apply();
                clearActiveBooking();
                prefs.edit().remove(PREF_CACHED_DOORS).apply();
                Toast.makeText(this, "Booking cache, door cache & lock cleared.", Toast.LENGTH_SHORT).show();
                startFlow(false, true, System.nanoTime());
            } else if (which == 6) {
                new AlertDialog.Builder(this)
                    .setTitle("Sign out?")
                    .setMessage("Removes your encrypted login and session from this phone.")
                    .setPositiveButton("Sign out", (dialog, w) -> signOut())
                    .setNegativeButton("Cancel", null).show();
            } else {
                new AlertDialog.Builder(this)
                    .setTitle("About GymTime v2.1.0")
                    .setMessage("Fast native booking & door unlock helper for Ark Grit (all 19 outlets).\n\n"
                        + "• Connects directly to https://api.arkkies.com over HTTPS (no middleman server, no analytics).\n"
                        + "• Saved login and session cookies are encrypted on-device with Android Keystore AES-256-GCM.\n"
                        + "• Unofficial app, not affiliated with Ark Grit.")
                    .setPositiveButton("OK", null).show();
            }
        }).show();
    }

    private void signOut() {
        final int seq = runSeq.incrementAndGet();
        busy = true;
        updateHeader();
        showLoadingState("Signing out…", "Clearing saved credentials…");
        worker.execute(() -> {
            boolean vaultClearFailed = false;
            try {
                vault.clear();
            } catch (Exception ignored) {
                vaultClearFailed = true;
            }
            api.clearCookies();
            orchestrator.clearPendingLocks();
            schedules.edit().clear().apply();
            final boolean finalFailed = vaultClearFailed;
            runOnUiThread(() -> {
                if (destroyed || seq != runSeq.get()) return;
                busy = false;
                clearActiveBooking();
                prefs.edit()
                    .remove(PREF_ACCOUNT_ID)
                    .remove(PREF_PASS_ID)
                    .remove(PREF_PASS_OUTLET)
                    .remove(PREF_PASS_ACCOUNT)
                    .remove(PREF_CACHED_DOORS)
                    .apply();
                loginEmail.setText("");
                loginPassword.setText("");
                speedPill.setVisibility(View.GONE);
                if (finalFailed) {
                    showErrorState("Could not fully remove saved login",
                        "Clear GymTime's app storage in Android Settings before switching accounts.");
                } else {
                    showLoginState("Signed out. Sign in below when ready.");
                }
            });
        });
    }

    private void pinEntryShortcut() {
        bgRefreshPool.execute(() -> {
            try {
                ShortcutManager manager = getSystemService(ShortcutManager.class);
                if (manager != null && manager.isRequestPinShortcutSupported()) {
                    Intent intent = new Intent(this, MainActivity.class).setAction(ACTION_ENTRY_ONLY);
                    ShortcutInfo shortcut = new ShortcutInfo.Builder(this, "entry-only")
                        .setShortLabel("Entry only")
                        .setIcon(Icon.createWithResource(this, R.drawable.ic_entry_shortcut))
                        .setIntent(intent)
                        .build();
                    if (manager.requestPinShortcut(shortcut, null)) return;
                }
            } catch (Exception ignored) {}
            runOnUiThread(() -> {
                if (!destroyed) Toast.makeText(this, "Couldn't add shortcut. Use Account → Check entry only.", Toast.LENGTH_LONG).show();
            });
        });
    }

    private void openArkWebsite() {
        String url = AppPolicy.bookingStartUrl(outlet());
        if (url == null) url = "https://arkkies.com/login";
        openBrowser(url);
    }

    private void openEntryInBrowser() {
        if (activeBooking != null && AppPolicy.validBookingId(activeBooking.id)) {
            openBrowser(AppPolicy.entryUrl(activeBooking.id));
        } else {
            openArkWebsite();
        }
    }

    private void openBrowser(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception ignored) {
            Toast.makeText(this, "Open arkkies.com in your browser.", Toast.LENGTH_LONG).show();
        }
    }

    private FastBookingOrchestrator.Credentials loadCredentialsLazilyOnWorker() {
        try {
            CredentialVault.Login saved = vault.read();
            if (saved != null) {
                return new FastBookingOrchestrator.Credentials(saved.identifier, saved.password, saved.identity);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private ArkApiClient.DoorInfo readCachedMainDoor(String accountId, String outletId) {
        if (accountId == null || accountId.isEmpty() || outletId == null || outletId.isEmpty()) return null;
        String raw = prefs.getString(PREF_CACHED_DOORS, null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            Map<String, Object> root = MiniJson.parseObject(raw);
            Map<String, Object> entry = MiniJson.asObject(root.get(accountId + "|" + outletId));
            if (entry == null) return null;
            String id = MiniJson.asString(entry.get("id"));
            String name = MiniJson.asString(entry.get("name"));
            if (id != null && !id.isEmpty() && name != null && !name.isEmpty()) {
                return new ArkApiClient.DoorInfo(id, name);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void saveCachedMainDoor(String accountId, String outletId, ArkApiClient.DoorInfo door) {
        if (accountId == null || accountId.isEmpty() || outletId == null || outletId.isEmpty()) return;
        try {
            Map<String, Object> root;
            String raw = prefs.getString(PREF_CACHED_DOORS, null);
            root = (raw != null && !raw.isEmpty()) ? new LinkedHashMap<>(MiniJson.parseObject(raw)) : new LinkedHashMap<>();
            String key = accountId + "|" + outletId;
            if (door == null || !"Main Door".equalsIgnoreCase(door.name.trim())) {
                root.remove(key);
            } else {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", door.id);
                entry.put("name", door.name);
                root.put(key, entry);
            }
            prefs.edit().putString(PREF_CACHED_DOORS, MiniJson.stringify(root)).apply();
        } catch (Exception ignored) {}
    }

    private void persistCachedActiveBooking() {
        if (activeBooking == null || !AppPolicy.validBookingId(activeBooking.id) || activeBookingEndsAt <= System.currentTimeMillis() || accountIdentity().isEmpty()) {
            prefs.edit().remove(PREF_CACHED_BOOKING).apply();
            return;
        }
        try {
            Map<String, Object> obj = new LinkedHashMap<>();
            obj.put("accountId", accountIdentity());
            obj.put("id", activeBooking.id);
            obj.put("outletId", activeBooking.outletId);
            obj.put("purposeType", activeBooking.purposeType);
            obj.put("timeStart", activeBooking.timeStart);
            obj.put("timeEnd", activeBooking.timeEnd);
            obj.put("endsAt", activeBookingEndsAt);
            List<Object> doors = new ArrayList<>();
            for (ArkApiClient.DoorInfo d : activeDoors) {
                Map<String, Object> dm = new LinkedHashMap<>();
                dm.put("id", d.id);
                dm.put("name", d.name);
                doors.add(dm);
            }
            obj.put("doors", doors);
            prefs.edit().putString(PREF_CACHED_BOOKING, MiniJson.stringify(obj)).apply();
        } catch (Exception ignored) {}
    }

    private void restoreCachedActiveBooking() {
        String raw = prefs.getString(PREF_CACHED_BOOKING, null);
        if (raw == null || raw.isEmpty()) return;
        try {
            Map<String, Object> obj = MiniJson.parseObject(raw);
            String savedAccount = MiniJson.asString(obj.get("accountId"));
            String outletId = MiniJson.asString(obj.get("outletId"));
            String id = MiniJson.asString(obj.get("id"));
            Number endsAtNum = obj.get("endsAt") instanceof Number ? (Number) obj.get("endsAt") : null;
            long endsAt = endsAtNum != null ? endsAtNum.longValue() : 0L;
            if (accountIdentity().isEmpty() || !accountIdentity().equals(savedAccount)
                    || !outlet().equals(outletId) || !AppPolicy.validBookingId(id)
                    || endsAt <= System.currentTimeMillis() + 15_000L) {
                prefs.edit().remove(PREF_CACHED_BOOKING).apply();
                return;
            }
            List<ArkApiClient.DoorInfo> doors = new ArrayList<>();
            List<Object> rawDoors = MiniJson.asArray(obj.get("doors"));
            if (rawDoors != null) {
                for (Object item : rawDoors) {
                    Map<String, Object> dm = MiniJson.asObject(item);
                    if (dm == null) continue;
                    String did = MiniJson.asString(dm.get("id"));
                    String dname = MiniJson.asString(dm.get("name"));
                    if (did != null && !did.isEmpty()) doors.add(new ArkApiClient.DoorInfo(did, dname == null ? "Door" : dname));
                }
            }
            activeBooking = new ArkApiClient.BookingInfo(
                id, outletId,
                MiniJson.asString(obj.get("purposeType")),
                MiniJson.asString(obj.get("timeStart")),
                MiniJson.asString(obj.get("timeEnd")));
            activeBookingEndsAt = endsAt;
            activeDoors = doors;
            selectedDoor = ArkApiClient.pickMainDoor(doors);
        } catch (Exception ignored) {
            prefs.edit().remove(PREF_CACHED_BOOKING).apply();
        }
    }

    private void clearActiveBooking() {
        activeBooking = null;
        activeBookingEndsAt = 0L;
        activeDoors = Collections.emptyList();
        selectedDoor = null;
        prefs.edit().remove(PREF_CACHED_BOOKING).apply();
    }

    // Ticker ONLY updates countdown or clears expired UI — NEVER silently creates bookings!
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            if (activeBooking != null && activeBookingEndsAt > 0) {
                if (System.currentTimeMillis() >= activeBookingEndsAt) {
                    clearActiveBooking();
                    if (!busy && !unlocking && readyPanel.getVisibility() == View.VISIBLE) {
                        showErrorState("Slot ended", "Your booking at " + gymName() + " ended. Tap Book Now for the next slot.");
                        retryButton.setText("Book Now for " + gymName());
                    }
                } else if (readyPanel.getVisibility() == View.VISIBLE) {
                    updateRemainingText();
                }
            }
            handler.postDelayed(this, 15_000L);
        }
    };

    private String asset(String name) throws Exception {
        try (InputStream input = getAssets().open(name); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = input.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        pendingIntentHandled = false;
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        if (destroyed || outlets.isEmpty()) return;

        if (!pendingIntentHandled) {
            pendingIntentHandled = true;
            boolean requestedEntry = ACTION_ENTRY_ONLY.equals(getIntent().getAction());
            if (outlet().isEmpty()) {
                selectGym();
                return;
            }
            if (requestedEntry) {
                startFlow(true, true, System.nanoTime());
                return;
            }
            if (hasActiveLocalBooking()) {
                speedPill.setText("⚡ Instant");
                speedPill.setVisibility(View.VISIBLE);
                renderReadyState(true);
                refreshAfterReady(true, true, true);
                return;
            }
            if (isInstantBookEnabled() && (vault.hasLogin() || api.hasSessionCookie())) {
                startFlow(false, false, System.nanoTime());
                return;
            }
        } else if (!busy && !unlocking && hasActiveLocalBooking() && readyPanel.getVisibility() == View.VISIBLE) {
            updateRemainingText();
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        runSeq.incrementAndGet();
        handler.removeCallbacksAndMessages(null);
        if (gymDialog != null) gymDialog.dismiss();
        orchestrator.shutdown();
        worker.shutdownNow();
        bgRefreshPool.shutdownNow();
        super.onDestroy();
    }
}
