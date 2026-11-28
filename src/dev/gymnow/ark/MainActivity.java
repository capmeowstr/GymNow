package dev.gymnow.ark;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class MainActivity extends Activity {
    private static final int DARK = Color.rgb(19, 60, 57);
    private static final String ACTION_ENTRY_ONLY = "dev.gymnow.ark.ENTRY_ONLY";
    private static final String STATE_ENTRY_ONLY = "entryOnly";
    private final Map<String, String> outlets = new LinkedHashMap<>();
    private WebView web;
    private SharedPreferences prefs;
    private CredentialVault vault;
    private TextView status;
    private TextView subtitle;
    private TextView bookingEnd;
    private Button go, gymButton, accountButton, entryButton, signInButton, arkButton;
    private ProgressBar progress;
    private AlertDialog gymDialog;
    private boolean busy, wantRun, pageReady, destroyed, selectingDoor, doorCheckInFlight;
    private boolean entryOnly, launchPending, clearOutletHistory, websiteSignIn, signOutPending;
    private boolean signingIn, loginStarted, automaticLoginTried, manualLogin, loginDialogVisible;
    private String runToken = "", lastEntry = "", script, entryScript, loginScript;
    private String loginToken = "", loginIdentifier = "", loginPassword = "", expectedIdentity = "";
    private long runStarted, entryStarted, pageGeneration, loginStartedAt, bookingEndsAt;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        prefs = getSharedPreferences("gym_now", MODE_PRIVATE);
        vault = new CredentialVault(this);
        entryOnly = saved != null && saved.getBoolean(STATE_ENTRY_ONLY);
        // Keep the upgraded entry flow in the WebView, where its door can be selected.
        if (!prefs.getBoolean("mainDoorUpdate", false)) {
            prefs.edit().putBoolean("chrome", false).putBoolean("mainDoorUpdate", true).apply();
        }
        try {
            loadOutlets();
            script = asset("booking-engine.js") + "\n" + asset("runner.js");
            entryScript = asset("entry-selector.js");
            loginScript = asset("login.js");
        }
        catch (Exception error) {
            new AlertDialog.Builder(this).setMessage("App files could not be loaded. Reinstall GymTime.")
                .setPositiveButton("Close", (dialog, which) -> finish()).setCancelable(false).show();
            return;
        }
        buildScreen();
        configureWebView();
        // A restored task may still carry the original launcher intent. Wait for a
        // fresh intent or a button press before running a flow in that task.
        launchPending = saved == null;
        setBusy(false);
        showReady();
        handler.postDelayed(poll, 1000);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private Button button(String label) {
        Button b = new Button(this);
        b.setText(label); b.setTextSize(12); b.setAllCaps(false); b.setMinWidth(0); b.setMinimumWidth(0);
        b.setPadding(dp(4), 0, dp(4), 0);
        return b;
    }

    private void buildScreen() {
        getWindow().setStatusBarColor(DARK);
        getWindow().setNavigationBarColor(Color.WHITE);
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE); root.setFitsSystemWindows(true);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        LinearLayout top = new LinearLayout(this); top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(16), dp(12), dp(16), dp(10)); top.setBackgroundColor(DARK);
        TextView title = new TextView(this); title.setText("GymTime"); title.setTextSize(23);
        title.setTextColor(Color.WHITE); title.setTypeface(null, 1); top.addView(title);
        subtitle = new TextView(this); subtitle.setTextSize(12); subtitle.setTextColor(Color.rgb(200, 227, 217)); top.addView(subtitle);
        bookingEnd = new TextView(this);
        bookingEnd.setTextSize(13);
        bookingEnd.setTextColor(Color.rgb(200, 227, 217));
        bookingEnd.setTypeface(null, Typeface.BOLD);
        bookingEnd.setPadding(0, dp(6), 0, 0);
        bookingEnd.setVisibility(View.GONE);
        top.addView(bookingEnd);
        status = new TextView(this); status.setTextSize(14); status.setTextColor(Color.WHITE);
        status.setPadding(0, dp(8), 0, 0); top.addView(status); root.addView(top);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true); root.addView(progress, new LinearLayout.LayoutParams(-1, dp(3)));
        LinearLayout controls = new LinearLayout(this); controls.setPadding(dp(4), 0, dp(4), 0);
        go = button("Book now"); gymButton = button("Gym"); accountButton = button("Account"); entryButton = button("Chrome");
        for (Button b : new Button[]{go, gymButton, accountButton, entryButton}) controls.addView(b, new LinearLayout.LayoutParams(0, dp(49), 1));
        root.addView(controls);
        LinearLayout arkControls = new LinearLayout(this);
        arkControls.setPadding(dp(4), 0, dp(4), 0);
        signInButton = button("Sign in to Ark");
        arkButton = button("Open Ark website");
        for (Button b : new Button[]{signInButton, arkButton}) {
            arkControls.addView(b, new LinearLayout.LayoutParams(0, dp(48), 1));
        }
        root.addView(arkControls);
        web = new WebView(this);
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        go.setOnClickListener(v -> begin(false)); gymButton.setOnClickListener(v -> selectGym());
        accountButton.setOnClickListener(v -> accountMenu()); entryButton.setOnClickListener(v -> { if (!lastEntry.isEmpty()) openChrome(); });
        signInButton.setOnClickListener(v -> openWebsiteSignIn());
        arkButton.setOnClickListener(v -> openArkWebsite());
        entryButton.setEnabled(false); updateSubtitle();
    }

    private void configureWebView() {
        WebView.setWebContentsDebuggingEnabled(false);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true); settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false); settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSafeBrowsingEnabled(true); settings.setSupportMultipleWindows(false);
        settings.setSaveFormData(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) return false;
                Uri uri = request.getUrl();
                if ("gymnow".equals(uri.getScheme())) {
                    if (AppPolicy.officialPage(view.getUrl())) {
                        if ("login".equals(uri.getHost())) loginResult(uri);
                        else event(uri);
                    }
                    return true;
                }
                if (AppPolicy.officialNavigation(uri.toString())) return false;
                if (request.hasGesture() && "https".equals(uri.getScheme())) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (Exception ignored) {}
                }
                return true;
            }
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                pageReady = false; pageGeneration++; doorCheckInFlight = false;
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (clearOutletHistory && url != null && url.equals(view.getUrl()) &&
                        (url.equals("about:blank") || url.equals(AppPolicy.bookingStartUrl(outlet())) || isLoginPage(url))) {
                    clearOutletHistory = false;
                    view.clearHistory();
                }
                if (!url.equals(view.getUrl())) return;
                pageReady = true;
                CookieManager.getInstance().flush();
                maybeLogin(); maybeRun(); maybeSelectDoor();
                updateWebsiteSignIn(url);
            }
            @Override public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
                updateWebsiteSignIn(url);
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    boolean wasWebsiteSignIn = websiteSignIn;
                    websiteSignIn = false;
                    resetLogin(); wantRun = false; selectingDoor = false; runToken = ""; setBusy(false);
                    String retry = wasWebsiteSignIn ? "tap Sign in to Ark" : retryAction();
                    status.setText("The Ark page could not load. Check your connection, then " + retry + ".");
                }
            }
        });
    }

    private void loadOutlets() throws Exception {
        JSONArray directory = new JSONArray(asset("outlets.json"));
        for (int i = 0; i < directory.length(); i++) {
            JSONObject outlet = directory.getJSONObject(i);
            String id = outlet.getString("id"), name = outlet.getString("name");
            if (!AppPolicy.validOutlet(id) || name.isEmpty() || outlets.containsKey(id)) {
                throw new IllegalStateException("Invalid gym directory");
            }
            outlets.put(id, name);
        }
        if (outlets.isEmpty()) throw new IllegalStateException("Empty gym directory");
    }
    private String outlet() {
        String selected = prefs.getString("outlet", "");
        return outlets.containsKey(selected) ? selected : "";
    }
    private String gymName() {
        return outlets.getOrDefault(outlet(), "Choose gym");
    }
    private void updateSubtitle() {
        subtitle.setText(gymName() + (entryOnly ? " · Entry only · arkkies.com" : " · Official sign-in: arkkies.com · Unofficial helper"));
    }
    private String retryAction() { return entryOnly ? "use Account → Check entry only" : "tap Book now"; }
    private void showReady() {
        status.setText(outlet().isEmpty() ? "Choose your gym to continue." :
            "Tap Book now for " + gymName() + ". Sign in to Ark if needed.");
    }
    private void setBusy(boolean value) {
        busy = value;
        boolean ready = !value && !wantRun && !signingIn && !signOutPending;
        boolean selected = !outlet().isEmpty();
        go.setEnabled(ready && selected);
        gymButton.setEnabled(ready);
        gymButton.setText(selected ? "Gym" : "Choose gym");
        accountButton.setEnabled(ready && selected);
        signInButton.setEnabled(ready && selected);
        arkButton.setEnabled(ready && selected);
        progress.setVisibility(!ready || selectingDoor ? View.VISIBLE : View.GONE);
    }
    private void openWebsiteSignIn() {
        if (outlet().isEmpty() || busy || wantRun || signingIn || signOutPending) return;
        websiteSignIn = true;
        selectingDoor = false;
        clearEntry(); setBusy(false);
        status.setText("Sign in on Ark’s website below. When you’re ready, " + retryAction() + ".");
        pageReady = false;
        web.loadUrl("https://arkkies.com/login");
    }
    private void updateWebsiteSignIn(String url) {
        if (!websiteSignIn || !AppPolicy.officialPage(url)) return;
        String path = Uri.parse(url).getPath();
        if (path != null && (path.equals("/portal") || path.startsWith("/portal/"))) {
            websiteSignIn = false;
            status.setText("Ark portal opened for " + gymName() + ". To continue, " + retryAction() + ".");
        }
    }
    private void openArkWebsite() {
        String url = AppPolicy.bookingStartUrl(outlet());
        if (url == null) return;
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
        catch (Exception ignored) { showError("Open arkkies.com in your browser to check your booking."); }
    }
    private void begin(boolean entryOnly) {
        if (busy || wantRun || signingIn || signOutPending || loginDialogVisible || gymDialog != null || destroyed) return;
        this.entryOnly = entryOnly;
        updateSubtitle();
        automaticLoginTried = false;
        resumeFlow();
    }
    private void resumeFlow() {
        String url = AppPolicy.bookingStartUrl(outlet());
        if (url == null) {
            wantRun = false;
            setBusy(false);
            status.setText(entryOnly ? "Choose your gym to check for a booking." : "Choose your gym before booking.");
            selectGym();
            return;
        }
        websiteSignIn = false;
        selectingDoor = false; entryStarted = 0;
        clearEntry(); wantRun = true; pageReady = false;
        runStarted = System.currentTimeMillis();
        runToken = UUID.randomUUID().toString();
        status.setText("Opening Ark for " + gymName() + "…"); setBusy(false);
        web.loadUrl(url);
    }
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            maybeLogin(); maybeRun(); maybeSelectDoor();
            if (bookingEndsAt != 0 && System.currentTimeMillis() >= bookingEndsAt) {
                hideBookingEnd();
            }
            if (signingIn && System.currentTimeMillis() - loginStartedAt > 55000) {
                resetLogin(); wantRun = false; setBusy(false);
                status.setText("Sign-in timed out. Check your connection, then " + retryAction() + ".");
            }
            // Interrupting a booking can leave an unknown result; never automatically retry it.
            if ((busy || wantRun) && System.currentTimeMillis() - runStarted > 180000) {
                wantRun = false; setBusy(false); runToken = "";
                web.stopLoading(); pageReady = false;
                status.setText("This attempt took too long. Check Bookings in Ark before trying again.");
            }
            handler.postDelayed(this, 1000);
        }
    };
    private void maybeRun() {
        if (!wantRun || busy || signingIn || loginDialogVisible || gymDialog != null ||
                !pageReady || destroyed || !AppPolicy.validOutlet(outlet())) return;
        String url = web.getUrl();
        if (!AppPolicy.officialPage(url) || Uri.parse(url).getPath() == null || !Uri.parse(url).getPath().startsWith("/portal")) return;
        wantRun = false; runStarted = System.currentTimeMillis(); setBusy(true);
        try {
            JSONObject config = new JSONObject(); config.put("outlet", outlet()); config.put("gymName", gymName());
            config.put("passId", prefs.getString("passId", "")); config.put("token", runToken);
            config.put("entryOnly", entryOnly);
            if (vault.hasLogin()) {
                CredentialVault.Login saved = vault.read();
                if (saved != null) config.put("expectedIdentity", saved.identity);
            }
            String call = "(function(){const GYM_NOW_CONFIG=" + config.toString() + ";\n" + script + "\n})();";
            web.evaluateJavascript(call, null);
        } catch (Exception error) { setBusy(false); showError("The shortcut could not start. Try again."); }
    }
    private void maybeSelectDoor() {
        if (!selectingDoor || busy || wantRun || !pageReady || destroyed || doorCheckInFlight ||
                !AppPolicy.verifiedEntry(web.getUrl(), lastEntry)) return;
        if (entryStarted == 0) entryStarted = System.currentTimeMillis();
        if (System.currentTimeMillis() - entryStarted > 25000) {
            finishDoorSelection("Remote Entry is ready. Choose Main Door on the page if it is not selected.");
            return;
        }
        final String token = runToken, expectedEntry = lastEntry;
        final long generation = pageGeneration;
        try {
            JSONObject config = new JSONObject(); config.put("entryUrl", expectedEntry); config.put("token", token);
            doorCheckInFlight = true;
            web.evaluateJavascript("(function(){\n" + entryScript + "\nreturn selectArkMainDoor(" + config.toString() + ");})()", result -> {
                if (destroyed || generation != pageGeneration || !token.equals(runToken)) return;
                doorCheckInFlight = false;
                if (!selectingDoor || !AppPolicy.verifiedEntry(web.getUrl(), expectedEntry)) return;
                try {
                    Object parsed = new JSONTokener(result).nextValue();
                    if ("selected".equals(parsed)) finishDoorSelection("Main Door selected. Tap Unlock when you are at the door.");
                    else if ("ambiguous".equals(parsed) || "unavailable".equals(parsed)) {
                        finishDoorSelection("Remote Entry is ready. Choose the door on Ark’s page.");
                    }
                } catch (Exception ignored) {}
            });
        } catch (Exception error) {
            doorCheckInFlight = false;
            finishDoorSelection("Remote Entry is ready. Choose Main Door on Ark’s page.");
        }
    }
    private void finishDoorSelection(String message) {
        selectingDoor = false; setBusy(false); status.setText(message);
    }
    private void event(Uri uri) {
        if (!"event".equals(uri.getHost()) || !busy || !runToken.equals(uri.getQueryParameter("token"))) return;
        String kind = uri.getQueryParameter("type"), value = uri.getQueryParameter("value");
        if (value == null) value = "";
        if ("status".equals(kind)) { status.setText(value.substring(0, Math.min(240, value.length()))); }
        else if ("auth".equals(kind)) {
            wantRun = vault.hasLogin() && !automaticLoginTried;
            setBusy(false);
            if (wantRun) {
                pageReady = false;
                status.setText("Opening Ark sign-in…");
                web.loadUrl("https://arkkies.com/login");
            } else openWebsiteSignIn();
        } else if ("error".equals(kind)) { wantRun = false; setBusy(false); showError(value); }
        else if ("no-booking".equals(kind) && entryOnly) {
            setBusy(false);
            status.setText("No current booking at " + gymName() + ". Tap Book now to reserve a slot.");
        }
        else if ("passes".equals(kind)) { choosePass(value); }
        else if ("done".equals(kind) && AppPolicy.validBookingId(value)) {
            wantRun = false; selectingDoor = true; entryStarted = 0;
            lastEntry = AppPolicy.entryUrl(value); entryButton.setEnabled(true); setBusy(false);
            showBookingEnd(uri.getQueryParameter("ends-at"));
            status.setText("Opening Remote Entry and selecting Main Door…");
            web.loadUrl(lastEntry);
            if (prefs.getBoolean("chrome", false)) openChrome();
        }
    }
    private void choosePass(String json) {
        try {
            JSONArray array = new JSONArray(json); if (array.length() < 1 || array.length() > 30) throw new Exception();
            String[] labels = new String[array.length()];
            for (int i=0; i<labels.length; i++) labels[i] = array.getJSONObject(i).getString("name");
            String choiceToken = runToken;
            new AlertDialog.Builder(this).setTitle("Use subscription for this booking")
                .setItems(labels, (d, selected) -> {
                    try {
                        if (!busy || !choiceToken.equals(runToken)) return;
                        String id = array.getJSONObject(selected).getString("id");
                        prefs.edit().putString("passId", id).apply();
                        JSONObject result = new JSONObject(); result.put("token", runToken); result.put("id", id);
                        web.evaluateJavascript("window.dispatchEvent(new CustomEvent('gym-now-pass',{detail:" + result.toString() + "}));", null);
                    } catch (Exception error) { cancelChoice(choiceToken); }
                }).setNegativeButton("Cancel", (d, w) -> cancelChoice(choiceToken))
                .setOnCancelListener(d -> cancelChoice(choiceToken)).show();
        } catch (Exception error) { wantRun = false; setBusy(false); showError("Subscription choices could not be loaded. Use the Ark portal."); }
    }
    private void cancelChoice(String token) {
        if (!busy || !token.equals(runToken)) return;
        web.evaluateJavascript("window.dispatchEvent(new CustomEvent('gym-now-pass',{detail:{token:" + JSONObject.quote(token) + ",id:null}}));", null);
    }
    private void showBookingEnd(String value) {
        try { bookingEndsAt = value == null ? 0 : Long.parseLong(value); }
        catch (NumberFormatException ignored) { bookingEndsAt = 0; }
        String label = AppPolicy.bookingEndLabel(bookingEndsAt, System.currentTimeMillis());
        bookingEnd.setText(label);
        bookingEnd.setVisibility(label.isEmpty() ? View.GONE : View.VISIBLE);
    }
    private void hideBookingEnd() {
        bookingEndsAt = 0;
        bookingEnd.setText("");
        bookingEnd.setVisibility(View.GONE);
    }
    private void clearEntry() {
        lastEntry = "";
        entryButton.setEnabled(false);
        hideBookingEnd();
    }
    private void openChrome() {
        if (lastEntry.isEmpty()) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(lastEntry)); intent.setPackage("com.android.chrome"); startActivity(intent);
        } catch (Exception error) { status.setText("Chrome is unavailable. Remote Entry remains open below."); }
    }
    private void pinEntryShortcut() {
        new Thread(() -> {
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
            } catch (IllegalArgumentException | IllegalStateException ignored) {}
            runOnUiThread(() -> {
                if (!destroyed) Toast.makeText(this,
                    "Couldn’t add the shortcut. Use Account → Check entry only.", Toast.LENGTH_LONG).show();
            });
        }, "gym-now-pin-entry").start();
    }
    private void selectGym() {
        if (busy || signingIn || loginDialogVisible || gymDialog != null || destroyed) return;
        LinearLayout picker = new LinearLayout(this);
        picker.setOrientation(LinearLayout.VERTICAL);
        picker.setFocusableInTouchMode(true);
        EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("Search gyms");
        LinearLayout.LayoutParams searchLayout = new LinearLayout.LayoutParams(-1, -2);
        searchLayout.setMargins(dp(20), 0, dp(20), 0);
        picker.addView(search, searchLayout);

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

        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Choose gym").setView(picker)
            .setNegativeButton("Cancel", null).create();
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
        for (Map.Entry<String, String> outlet : outlets.entrySet()) {
            if (!outlet.getValue().toLowerCase(Locale.ROOT).contains(term)) continue;
            matchingIds.add(outlet.getKey());
            names.add(outlet.getValue());
        }
        names.notifyDataSetChanged();
    }
    private void setGym(String value) {
        if (!outlets.containsKey(value)) return;
        if (value.equals(outlet())) return;

        // Keep the old entry page from remaining actionable after an outlet switch.
        websiteSignIn = false; entryOnly = false;
        wantRun = false; selectingDoor = false; runToken = "";
        web.stopLoading(); pageReady = false; clearOutletHistory = true;
        web.loadUrl("about:blank");
        prefs.edit().putString("outlet", value).remove("passId").apply();
        updateSubtitle();
        clearEntry();
        setBusy(false);
        status.setText("Gym set to " + gymName() + ". Sign in to Ark if needed, then tap Book now.");
    }
    private boolean isLoginPage(String url) {
        return AppPolicy.officialPage(url) && "/login".equals(Uri.parse(url).getPath());
    }
    private void resetLogin() {
        signingIn = false; loginStarted = false; loginToken = "";
        loginIdentifier = ""; loginPassword = ""; expectedIdentity = ""; manualLogin = false;
    }
    private void startLogin(String identifier, String password, String identity, boolean manual) {
        runToken = ""; wantRun = false; selectingDoor = false; websiteSignIn = false; clearEntry();
        automaticLoginTried = true; manualLogin = manual; signingIn = true; loginStarted = false;
        loginIdentifier = identifier; loginPassword = password; expectedIdentity = identity;
        loginToken = UUID.randomUUID().toString(); loginStartedAt = System.currentTimeMillis();
        pageReady = false; setBusy(false); status.setText(manual ? "Verifying your Ark login…" : "Signing you back in to Ark…");
        web.loadUrl("https://arkkies.com/login");
    }
    private void maybeLogin() {
        if (destroyed || !pageReady || loginDialogVisible || gymDialog != null || !isLoginPage(web.getUrl())) return;
        if (!signingIn) {
            if (!wantRun || busy) return;
            if (automaticLoginTried || !vault.hasLogin()) {
                wantRun = false; runToken = ""; setBusy(false);
                websiteSignIn = true;
                status.setText("Sign in on Ark’s website below. When you’re ready, " + retryAction() + ".");
                return;
            }
            automaticLoginTried = true;
            try {
                CredentialVault.Login saved = vault.read();
                if (saved != null) startLogin(saved.identifier, saved.password, saved.identity, false);
            } catch (Exception error) {
                wantRun = false; setBusy(false);
                status.setText("Saved login could not be unlocked. Use Account → Save Ark login to enter it again.");
            }
            return;
        }
        if (loginStarted) return;
        loginStarted = true;
        try {
            JSONObject config = new JSONObject(); config.put("identifier", loginIdentifier);
            config.put("password", loginPassword); config.put("expectedIdentity", expectedIdentity);
            String prefix = "gymnow://login?token=" + Uri.encode(loginToken);
            web.evaluateJavascript("(function(){\n" + loginScript + "\nconst configuration=" + config.toString() + ";" +
                "signInArk(configuration).then(function(result){location.href=" + JSONObject.quote(prefix) +
                "+'&type='+encodeURIComponent(result.type)+'&identity='+encodeURIComponent(result.identity||'');});})();", null);
            // Automatic attempts do not need to retain the plaintext in native state.
            if (!manualLogin) loginPassword = "";
        } catch (Exception error) {
            resetLogin(); wantRun = false; setBusy(false); status.setText("Automatic sign-in could not start. Use the Ark login below.");
        }
    }
    private void loginResult(Uri uri) {
        if (!signingIn || !isLoginPage(web.getUrl()) || !loginToken.equals(uri.getQueryParameter("token"))) return;
        String type = uri.getQueryParameter("type"), identity = uri.getQueryParameter("identity");
        if ("success".equals(type) && !manualLogin && !expectedIdentity.equals(identity)) type = "mismatch";
        if ("success".equals(type) && identity != null && !identity.isEmpty() && identity.length() <= 256) {
            boolean continueAttempt = !manualLogin;
            boolean saved = true;
            if (manualLogin) {
                try {
                    vault.save(new CredentialVault.Login(loginIdentifier, loginPassword, identity));
                    prefs.edit().remove("passId").apply();
                } catch (Exception error) { saved = false; }
            }
            resetLogin(); CookieManager.getInstance().flush();
            if (!saved) {
                wantRun = false; setBusy(false);
                status.setText("Signed in. To continue, " + retryAction() + ". Try Account → Save Ark login again to save your password.");
            } else if (continueAttempt) resumeFlow();
            else {
                entryOnly = false;
                updateSubtitle();
                pageReady = false; clearOutletHistory = true;
                web.loadUrl("about:blank");
                setBusy(false);
                status.setText("Ark login saved. Tap Book now when you’re ready.");
            }
        } else {
            resetLogin(); wantRun = false; setBusy(false);
            if ("invalid".equals(type)) status.setText("Ark did not accept the login. Use Account → Save Ark login to update it. No automatic retry was made.");
            else if ("limited".equals(type)) status.setText("Ark has limited sign-in attempts. Wait before trying again.");
            else if ("network".equals(type)) status.setText("Sign-in could not connect. Check your connection, then " + retryAction() + ".");
            else if ("mismatch".equals(type)) status.setText("Ark returned a different account. Use Account → Switch Ark account before continuing.");
            else status.setText("Sign in on Ark’s website below, then " + retryAction() + ".");
        }
    }
    private void showSavedLoginDialog(String identifier) {
        if (outlet().isEmpty() || loginDialogVisible || busy || wantRun || signingIn || signOutPending) return;
        loginDialogVisible = true;
        LinearLayout form = new LinearLayout(this); form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(22), dp(8), dp(22), dp(8));
        TextView explanation = new TextView(this);
        explanation.setText("Optional. GymTime sends your login to Ark and, once verified, stores it encrypted on this phone. GymTime can use it when Ark signs you out. For website sign-in only, cancel and tap Sign in to Ark.");
        form.addView(explanation);
        EditText email = new EditText(this); email.setSingleLine(true); email.setHint("Ark email address");
        email.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        email.setText(identifier); email.setSaveEnabled(false); form.addView(email);
        EditText password = new EditText(this); password.setSingleLine(true); password.setHint("Ark password");
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false); form.addView(password);
        TextView error = new TextView(this); error.setTextColor(Color.rgb(160, 35, 35)); form.addView(error);
        ScrollView scroll = new ScrollView(this); scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Remember Ark login")
            .setView(scroll).setPositiveButton("Save & sign in", null)
            .setNegativeButton("Cancel", null).create();
        dialog.setOnDismissListener(d -> { password.setText(""); loginDialogVisible = false; });
        dialog.setOnShowListener(d -> {
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String id = email.getText().toString().trim(), secret = password.getText().toString();
                if (id.isEmpty() || secret.isEmpty()) { error.setText("Enter your email address and password."); return; }
                if (id.length() > 320 || secret.length() > 4096) { error.setText("Check your login details."); return; }
                dialog.dismiss(); startLogin(id, secret, "", true);
            });
        });
        dialog.show();
    }
    private void accountMenu() {
        if (outlet().isEmpty() || busy || wantRun || signingIn || signOutPending) return;
        String destination = prefs.getBoolean("chrome", false) ? "Keep entry inside GymTime (auto Main Door)" : "Open entry in Chrome (choose door there)";
        String[] actions = {"Save Ark login / change password", "Forget saved password",
            "Switch Ark account / sign out", "Choose subscription again", destination,
            "Check entry only", "Add Entry only to home screen", "About & privacy"};
        new AlertDialog.Builder(this).setTitle("Account & entry").setItems(actions, (dialog, which) -> {
            if (which == 0) {
                String identifier = "";
                try { CredentialVault.Login login = vault.read(); if (login != null) identifier = login.identifier; } catch (Exception ignored) {}
                showSavedLoginDialog(identifier);
            } else if (which == 1) {
                new AlertDialog.Builder(this).setTitle("Forget saved password?")
                    .setMessage("Automatic sign-in will stop. Your current Ark session stays signed in until it expires.")
                    .setPositiveButton("Forget", (d,w) -> {
                        try { vault.clear(); status.setText("Saved password removed from this phone."); }
                        catch (Exception error) { status.setText("Saved password could not be fully removed. Clear GymTime’s app storage in Android Settings."); }
                    }).setNegativeButton("Cancel", null).show();
            } else if (which == 2) new AlertDialog.Builder(this).setTitle("Sign out and forget login?")
                .setMessage("This removes the saved password and Ark sign-in from GymTime on this phone.")
                .setPositiveButton("Sign out", (d,w) -> signOut()).setNegativeButton("Cancel", null).show();
            else if (which == 3) { prefs.edit().remove("passId").apply(); status.setText("You can choose a subscription on the next new booking."); }
            else if (which == 4) {
                boolean chrome = !prefs.getBoolean("chrome", false); prefs.edit().putBoolean("chrome", chrome).apply();
                status.setText(chrome ? "Chrome entry needs its own sign-in and door choice. Automatic Main Door selection stays inside GymTime." : "Entry stays in GymTime and Main Door is selected automatically.");
            } else if (which == 5) begin(true);
            else if (which == 6) pinEntryShortcut();
            else new AlertDialog.Builder(this).setTitle("About GymTime")
                .setMessage("Saved login is optional. Your email and password are encrypted on this phone with an Android Keystore key after Ark verifies them. Login requests go directly to api.arkkies.com over HTTPS. No helper server, analytics or cloud credential backup is used. Account lets you forget the password or sign out. Existing Ark sessions are reused; an explicit booking or entry check gets one automatic login attempt if the session expires. GymTime is unofficial and is not affiliated with Ark Grit. Unlock remains on Ark’s page.")
                .setPositiveButton("OK", null).show();
        }).show();
    }
    private void signOut() {
        try { vault.clear(); }
        catch (Exception error) { showError("Saved login could not be removed. Clear GymTime’s app storage in Android Settings before switching accounts."); return; }
        resetLogin(); runToken = ""; wantRun = false; selectingDoor = false; automaticLoginTried = true;
        websiteSignIn = false; signOutPending = true;
        prefs.edit().remove("passId").apply(); clearEntry(); setBusy(false);
        web.stopLoading(); pageReady = false;
        CookieManager.getInstance().removeAllCookies(cleared -> {
            if (destroyed) return;
            CookieManager.getInstance().flush(); WebStorage.getInstance().deleteAllData();
            web.clearCache(true); web.clearFormData(); web.clearHistory();
            web.loadUrl("about:blank");
            clearOutletHistory = true;
            signOutPending = false; setBusy(false);
            status.setText("Signed out. Tap Sign in to Ark when you’re ready.");
        });
    }
    private void showError(String value) {
        status.setText(value == null || value.isEmpty() ? "Check the official Ark page below." : value);
    }
    private String asset(String name) throws Exception {
        try (InputStream input = getAssets().open(name); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int n;
            while ((n = input.read(buffer)) != -1) output.write(buffer,0,n);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }
    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        launchPending = true;
    }
    @Override protected void onPostResume() {
        super.onPostResume();
        if (!launchPending || script == null) return;
        launchPending = false;
        boolean requestedEntryOnly = ACTION_ENTRY_ONLY.equals(getIntent().getAction());
        if (gymDialog != null && requestedEntryOnly != entryOnly) {
            AlertDialog previousPicker = gymDialog;
            gymDialog = null;
            previousPicker.dismiss();
        }
        if (requestedEntryOnly) begin(true);
        else if (outlet().isEmpty()) selectGym();
        else if (!busy && !wantRun && !signingIn && !websiteSignIn && !selectingDoor && lastEntry.isEmpty()) {
            entryOnly = false;
            updateSubtitle();
            showReady();
        }
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean(STATE_ENTRY_ONLY, entryOnly);
    }
    @Override public void onBackPressed() {
        if (signingIn || wantRun) {
            boolean cancelledSignIn = signingIn;
            resetLogin(); wantRun = false; runToken = "";
            web.stopLoading();
            pageReady = false; clearOutletHistory = true;
            web.loadUrl("about:blank");
            setBusy(false);
            status.setText((cancelledSignIn ? "Sign-in cancelled. To continue, " : "Check cancelled. To continue, ")
                + retryAction() + ".");
        } else if (web != null && !clearOutletHistory && web.canGoBack() && !busy) web.goBack();
        else super.onBackPressed();
    }
    @Override protected void onPause() { super.onPause(); CookieManager.getInstance().flush(); }
    @Override protected void onDestroy() {
        destroyed = true; resetLogin(); handler.removeCallbacksAndMessages(null);
        if (gymDialog != null) gymDialog.dismiss();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
