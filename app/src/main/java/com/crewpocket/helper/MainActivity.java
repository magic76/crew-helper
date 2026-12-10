package com.crewpocket.helper;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity
        implements NativeLiveService.RuntimeStateListener {
    static final String EXTRA_OPEN_GEMINI_KEY_SETTINGS = "crew.open_gemini_key_settings";
    static final String EXTRA_OPEN_SCREEN_ACTIONS_SETTINGS = "crew.open_screen_actions_settings";
    private TextView statusDot;
    private TextView statusText;
    private TextView statusDetail;
    private LinearLayout statusCard;
    private LinearLayout pageContent;
    private FluidBubbleView homeOrb;
    private String homeRuntimeSignature = "";
    private final Button[] navButtons = new Button[3];
    private static final int[] NAV_ICONS = new int[]{
            CrewIcons.VOICE, CrewIcons.PRESENTATION, CrewIcons.SETTINGS};
    private int activeTab = 0;
    private boolean advancedSettingsExpanded = false;

    private int dp(float val) {
        return CrewTheme.dp(this, val);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DeckRepository.initialize(this);
        DeckWorkspaceRepository.initialize(this);

        // 🌌 Immersive Dark Status & Navigation Bar
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setStatusBarColor(CrewTheme.BG_PRIMARY);
            getWindow().setNavigationBarColor(CrewTheme.BG_PRIMARY);
        }
        getWindow().getDecorView().setBackgroundColor(CrewTheme.BG_PRIMARY);

        LinearLayout appRoot = new LinearLayout(this);
        appRoot.setOrientation(LinearLayout.VERTICAL);
        appRoot.setBackgroundColor(CrewTheme.BG_PRIMARY);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(CrewTheme.BG_PRIMARY);
        pageContent = new LinearLayout(this);
        pageContent.setOrientation(LinearLayout.VERTICAL);
        pageContent.setPadding(dp(20), dp(24), dp(20), dp(16));
        scroll.addView(pageContent);
        appRoot.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        appRoot.addView(buildBottomNavigation());
        setContentView(appRoot);

        boolean openGeminiKeySettings = getIntent() != null
                && getIntent().getBooleanExtra(
                        EXTRA_OPEN_GEMINI_KEY_SETTINGS, false);
        renderTab(openGeminiKeySettings ? 2 : 0);

        boolean openScreenActions = getIntent() != null
                && getIntent().getBooleanExtra(
                        EXTRA_OPEN_SCREEN_ACTIONS_SETTINGS, false);
        if (openScreenActions) {
            getIntent().removeExtra(EXTRA_OPEN_SCREEN_ACTIONS_SETTINGS);
            pageContent.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!isFinishing()
                            && !CrewAccessibilityService.isServiceRunning()) {
                        showAccessibilityDisclosureDialog();
                    }
                }
            }, 180L);
        }

        if (openGeminiKeySettings) {
            // Consume the one-shot deep link so Activity recreation does not
            // reopen the dialog forever.
            getIntent().removeExtra(EXTRA_OPEN_GEMINI_KEY_SETTINGS);
            pageContent.postDelayed(new Runnable() {
                @Override public void run() {
                    if (isFinishing()) return;
                    activeTab = 2;
                    renderSettingsPage();
                    refreshNavigation();
                    showSettingsDialog();
                }
            }, 180L);
        }

        // Request only runtime permissions when needed
        checkAndRequestPermissions();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra(
                EXTRA_OPEN_SCREEN_ACTIONS_SETTINGS, false)) {
            intent.removeExtra(EXTRA_OPEN_SCREEN_ACTIONS_SETTINGS);
            if (CrewAccessibilityService.isServiceRunning()) {
                ScreenActionCapabilityNotice.clear(this);
            } else {
                showAccessibilityDisclosureDialog();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (CrewAccessibilityService.isServiceRunning()) {
            ScreenActionCapabilityNotice.clear(this);
        }
        NativeLiveService.reconcileAlwaysOn(this);
        if (activeTab == 0) renderHomePage();
        else refreshServiceStatus();

        if (pageContent != null) {
            pageContent.postDelayed(new Runnable() {
                @Override public void run() {
                    if (isFinishing()) return;
                    if (activeTab == 2) {
                        renderSettingsPage();
                        refreshNavigation();
                    } else {
                        refreshServiceStatus();
                    }
                }
            }, 900L);
        }

        NativeLiveService.setRuntimeStateListener(this);
    }


    @Override
    protected void onPause() {
        NativeLiveService.clearRuntimeStateListener(this);
        super.onPause();
    }

    @Override
    public void onRuntimeStateChanged() {
        if (isFinishing() || pageContent == null || activeTab != 0) return;

        String signature = buildHomeRuntimeSignature();
        if (signature.equals(homeRuntimeSignature)) return;

        homeRuntimeSignature = signature;
        renderHomePage();
    }

    private String buildHomeRuntimeSignature() {
        return NativeLiveService.getRuntimeState()
                + "|" + NativeLiveService.isActive()
                + "|" + NativeLiveService.isAiSpeaking()
                + "|" + NativeLiveService.hasActiveAgentTask()
                + "|" + AppConfig.isAlwaysOnEnabled(this);
    }

    private void renderTab(int tab) {
        activeTab = tab;
        if (tab == 0) renderHomePage();
        else if (tab == 1) renderDecksPage();
        else renderSettingsPage();
        refreshNavigation();
        refreshServiceStatus();
    }

    private void renderHomePage() {
        LinearLayout root = pageContent;
        root.removeAllViews();

        TextView title = new TextView(this);
        title.setText("Crew Helper");
        title.setTextSize(24);
        title.setTextColor(CrewTheme.TEXT_PRIMARY);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText(I18n.get(
                this,
                "語音、畫面理解與手機操作",
                "Voice, screen understanding, and phone actions"));
        subtitle.setTextSize(12);
        subtitle.setTextColor(CrewTheme.TEXT_SECONDARY);
        subtitle.setPadding(0, dp(3), 0, 0);
        root.addView(subtitle);

        statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setGravity(Gravity.CENTER_HORIZONTAL);
        statusCard.setPadding(dp(18), dp(18), dp(18), dp(18));

        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.setMargins(0, dp(18), 0, dp(14));
        statusCard.setLayoutParams(statusLp);

        homeOrb = new FluidBubbleView(this);
        statusCard.addView(homeOrb, new LinearLayout.LayoutParams(dp(92), dp(92)));

        LinearLayout stateRow = new LinearLayout(this);
        stateRow.setOrientation(LinearLayout.HORIZONTAL);
        stateRow.setGravity(Gravity.CENTER);
        stateRow.setPadding(0, dp(10), 0, 0);

        statusDot = new TextView(this);
        statusDot.setText("●");
        statusDot.setTextSize(11);
        statusDot.setPadding(0, 0, dp(7), 0);
        stateRow.addView(statusDot);

        statusText = new TextView(this);
        statusText.setTextSize(15);
        statusText.setTypeface(Typeface.DEFAULT_BOLD);
        stateRow.addView(statusText);
        statusCard.addView(stateRow);

        statusDetail = new TextView(this);
        statusDetail.setTextSize(11);
        statusDetail.setGravity(Gravity.CENTER);
        statusDetail.setTextColor(CrewTheme.TEXT_SECONDARY);
        statusDetail.setPadding(dp(8), dp(5), dp(8), 0);
        statusCard.addView(statusDetail);

        statusCard.setOnClickListener(v -> openFirstReadinessFix());
        root.addView(statusCard);

        boolean liveActive = NativeLiveService.isActive();
        Button liveButton = new Button(this);
        liveButton.setText(
                liveActive
                        ? I18n.get(this, "通話中 · 開啟控制", "Live · Open controls")
                        : I18n.get(this, "開始對話", "Start conversation"));
        liveButton.setCompoundDrawables(
                CrewIcons.drawable(this, CrewIcons.VOICE, Color.WHITE, dp(20)),
                null, null, null);
        liveButton.setCompoundDrawablePadding(dp(8));
        liveButton.setTextSize(15);
        liveButton.setTypeface(Typeface.DEFAULT_BOLD);
        liveButton.setTextColor(Color.WHITE);
        liveButton.setAllCaps(false);
        liveButton.setGravity(Gravity.CENTER);
        liveButton.setBackground(CrewTheme.createGradientButton(
                this, CrewTheme.TEAL_500, CrewTheme.INDIGO_500, 16));
        liveButton.setOnClickListener(v -> startActivity(
                new Intent(MainActivity.this, NativeLiveActivity.class)));

        LinearLayout.LayoutParams liveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
        liveLp.setMargins(0, 0, 0, dp(6));
        root.addView(liveButton, liveLp);

        NoteStore notebookStore = new NoteStore(this);
        root.addView(makeSettingsRow(
                CrewIcons.NOTEBOOK,
                I18n.get(this, "記事本", "Notebook"),
                notebookStore.count() + " " + I18n.get(this, "篇", "notes"),
                CrewTheme.TEAL_300,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        startActivity(new Intent(
                                MainActivity.this,
                                NotebookActivity.class));
                    }
                }));

        addSectionTitle(root, I18n.get(this, "隨身助理", "ASSISTANT"));

        final boolean wakeOn = AppConfig.isAlwaysOnEnabled(this);
        String runtime = NativeLiveService.getRuntimeState();
        String wakeDetail = wakeOn
                ? wakeRuntimeSummary(runtime)
                : I18n.get(
                        this,
                        "關閉時仍可手動開始通話",
                        "You can still start Live manually");

        root.addView(makeHomeControlRow(
                I18n.get(this, "喚醒詞", "Wake phrase"),
                wakeDetail,
                wakeOn,
                v -> {
                    if (AppConfig.isAlwaysOnEnabled(MainActivity.this)) {
                        NativeLiveService.disableAlwaysOn(MainActivity.this);
                    } else {
                        if (!hasMicrophonePermission()) {
                            requestPermissions(
                                    new String[]{android.Manifest.permission.RECORD_AUDIO},
                                    991);
                            return;
                        }
                        NativeLiveService.enableAlwaysOn(MainActivity.this);
                    }
                    pageContent.postDelayed(() -> {
                        if (activeTab == 0) {
                            renderHomePage();
                            refreshServiceStatus();
                        }
                    }, 180L);
                }));

        FloatingBubbleManager bubbleManager = FloatingBubbleManager.getInstance(this);
        boolean bubbleOn = bubbleManager.isBubbleShowing();
        root.addView(makeHomeControlRow(
                I18n.get(this, "懸浮球", "Floating bubble"),
                bubbleOn
                        ? I18n.get(this, "顯示於其他 App 上方", "Visible above other apps")
                        : I18n.get(this, "點擊開啟", "Tap to enable"),
                bubbleOn,
                v -> {
                    FloatingBubbleManager manager =
                            FloatingBubbleManager.getInstance(MainActivity.this);
                    if (manager.isBubbleShowing()) manager.hideBubble();
                    else enableBubble();

                    pageContent.postDelayed(() -> {
                        if (activeTab == 0) {
                            renderHomePage();
                            refreshServiceStatus();
                        }
                    }, 120L);
                }));

        addSectionTitle(root, I18n.get(this, "裝置能力", "DEVICE CAPABILITIES"));

        addCapabilityRow(
                root,
                "Gemini",
                hasGeminiKey(),
                hasGeminiKey()
                        ? I18n.get(this, "已連線", "Ready")
                        : I18n.get(this, "需要 API Key", "API key required"),
                true,
                v -> openGeminiKeySettingsFromHome());

        boolean accessibility = CrewAccessibilityService.isServiceRunning();
        addCapabilityRow(
                root,
                I18n.get(this, "螢幕操作", "Screen actions"),
                accessibility,
                accessibility
                        ? I18n.get(this, "已授權", "Ready")
                        : I18n.get(
                                this,
                                "未啟用（選用）",
                                "Not enabled (optional)"),
                false,
                v -> showAccessibilityDisclosureDialog());

        addCapabilityRow(
                root,
                I18n.get(this, "麥克風", "Microphone"),
                hasMicrophonePermission(),
                hasMicrophonePermission()
                        ? I18n.get(this, "已授權", "Ready")
                        : I18n.get(this, "需要權限", "Permission required"),
                true,
                v -> requestPermissions(
                        new String[]{android.Manifest.permission.RECORD_AUDIO},
                        991));

        addCapabilityRow(
                root,
                I18n.get(this, "位置（約略）", "Approximate location"),
                hasApproximateLocationPermission(),
                hasApproximateLocationPermission()
                        ? I18n.get(this, "提供給 Live 基本位置上下文", "Available to Live session context")
                        : I18n.get(this, "未啟用（選用）", "Not enabled (optional)"),
                false,
                v -> requestPermissions(
                        new String[]{android.Manifest.permission.ACCESS_COARSE_LOCATION},
                        993));

        addCapabilityRow(
                root,
                I18n.get(this, "懸浮視窗", "Overlay"),
                hasOverlayPermission(),
                hasOverlayPermission()
                        ? I18n.get(this, "已授權", "Ready")
                        : I18n.get(
                                this,
                                "未啟用（選用）",
                                "Not enabled (optional)"),
                false,
                v -> openOverlaySettings());

        if (wakeOn) {
            addCapabilityRow(
                    root,
                    I18n.get(this, "背景喚醒", "Background wake"),
                    isWakeCapabilityReady(),
                    wakeCapabilityDetail(),
                    true,
                    v -> fixWakeCapability());
        }

        homeRuntimeSignature = buildHomeRuntimeSignature();

        addFooter(root, false);
        refreshServiceStatus();
    }

    private View makeHomeControlRow(
            String title,
            String detail,
            boolean enabled,
            View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(12), dp(10));
        row.setBackground(CrewTheme.createCard(
                this, CrewTheme.BG_SURFACE, CrewTheme.BORDER_SUBTLE, 14));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView name = new TextView(this);
        name.setText(title);
        name.setTextSize(13);
        name.setTextColor(CrewTheme.TEXT_PRIMARY);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        textCol.addView(name);

        TextView desc = new TextView(this);
        desc.setText(detail);
        desc.setTextSize(10.5f);
        desc.setTextColor(CrewTheme.TEXT_SECONDARY);
        desc.setPadding(0, dp(2), 0, 0);
        textCol.addView(desc);

        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView state = new TextView(this);
        state.setText(enabled ? "ON" : "OFF");
        state.setTextSize(10);
        state.setTypeface(Typeface.DEFAULT_BOLD);
        state.setGravity(Gravity.CENTER);
        state.setTextColor(enabled ? CrewTheme.TEAL_300 : CrewTheme.TEXT_MUTED);
        state.setPadding(dp(9), dp(4), dp(9), dp(4));
        state.setBackground(CrewTheme.createCard(
                this,
                enabled ? Color.argb(45, 20, 184, 166) : Color.parseColor("#242426"),
                enabled ? CrewTheme.BORDER_TEAL : CrewTheme.BORDER_SUBTLE,
                12));
        row.addView(state);
        row.setOnClickListener(listener);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        outer.addView(row, lp);
        return outer;
    }

    private void addCapabilityRow(
            LinearLayout root,
            String title,
            boolean ready,
            String detail,
            boolean attentionWhenMissing,
            View.OnClickListener fix) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(9), dp(12), dp(9));

        TextView icon = new TextView(this);
        icon.setText(ready ? "✓" : (attentionWhenMissing ? "!" : "○"));
        icon.setTextSize(14);
        icon.setTypeface(Typeface.DEFAULT_BOLD);
        icon.setTextColor(
                ready
                        ? CrewTheme.EMERALD_400
                        : (attentionWhenMissing
                                ? CrewTheme.AMBER_400
                                : CrewTheme.TEXT_MUTED));
        icon.setGravity(Gravity.CENTER);
        row.addView(icon, new LinearLayout.LayoutParams(dp(28), dp(34)));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView name = new TextView(this);
        name.setText(title);
        name.setTextSize(12.5f);
        name.setTextColor(CrewTheme.TEXT_PRIMARY);
        textCol.addView(name);

        TextView desc = new TextView(this);
        desc.setText(detail);
        desc.setTextSize(10);
        desc.setTextColor(CrewTheme.TEXT_SECONDARY);
        textCol.addView(desc);

        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!ready) {
            TextView action = new TextView(this);
            action.setText(I18n.get(
                    this,
                    attentionWhenMissing ? "修復 ›" : "啟用 ›",
                    attentionWhenMissing ? "Fix ›" : "Enable ›"));
            action.setTextSize(10.5f);
            action.setTextColor(
                    attentionWhenMissing
                            ? CrewTheme.AMBER_400
                            : CrewTheme.TEAL_300);
            row.addView(action);
            row.setOnClickListener(fix);
        }

        root.addView(row);
    }

    private boolean hasGeminiKey() {
        String key = AppConfig.getGeminiApiKey(this);
        return key != null && key.trim().length() >= 20;
    }

    private boolean hasMicrophonePermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasApproximateLocationPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || checkSelfPermission(
                        android.Manifest.permission.ACCESS_COARSE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasOverlayPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Settings.canDrawOverlays(this);
    }

    private boolean isCoreAssistantReady() {
        return hasGeminiKey() && hasMicrophonePermission();
    }

    private String firstCoreReadinessIssue() {
        if (!hasGeminiKey()) {
            return I18n.get(
                    this,
                    "需要設定 Gemini API Key",
                    "Gemini API key is required");
        }
        if (!hasMicrophonePermission()) {
            return I18n.get(
                    this,
                    "需要麥克風權限",
                    "Microphone permission is required");
        }
        return "";
    }

    private void openFirstReadinessFix() {
        if (!isCoreAssistantReady()) {
            if (!hasGeminiKey()) {
                openGeminiKeySettingsFromHome();
                return;
            }
            if (!hasMicrophonePermission()) {
                requestPermissions(
                        new String[]{android.Manifest.permission.RECORD_AUDIO},
                        991);
                return;
            }
        }

        if (AppConfig.isAlwaysOnEnabled(this) && !isWakeCapabilityReady()) {
            fixWakeCapability();
        }
    }


    private boolean hasNotificationPermission() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        == PackageManager.PERMISSION_GRANTED;
    }

    private boolean areAppNotificationsEnabled() {
        try {
            android.app.NotificationManager manager =
                    (android.app.NotificationManager)
                            getSystemService(NOTIFICATION_SERVICE);
            return manager == null || manager.areNotificationsEnabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private boolean isWakeCapabilityReady() {
        if (!AppConfig.isAlwaysOnEnabled(this)) return true;
        if (!hasNotificationPermission() || !areAppNotificationsEnabled()) {
            return false;
        }

        String runtime = NativeLiveService.getRuntimeState();
        return !"STOPPED".equals(runtime)
                && !"BLOCKED".equals(runtime)
                && !"DEGRADED".equals(runtime);
    }

    private String wakeCapabilityDetail() {
        if (!hasNotificationPermission()) {
            return I18n.get(
                    this,
                    "需要通知權限",
                    "Notification permission required");
        }
        if (!areAppNotificationsEnabled()) {
            return I18n.get(
                    this,
                    "系統通知已關閉",
                    "App notifications are disabled");
        }

        String runtime = NativeLiveService.getRuntimeState();
        if ("BLOCKED".equals(runtime)) {
            return I18n.get(this, "喚醒服務被阻擋", "Wake service is blocked");
        }
        if ("DEGRADED".equals(runtime)) {
            return I18n.get(this, "喚醒服務不穩定", "Wake service is degraded");
        }
        if ("STOPPED".equals(runtime)) {
            return I18n.get(
                    this,
                    "背景服務尚未啟動",
                    "Background service is not running");
        }
        if ("IDLE_MIC_YIELDED".equals(runtime)) {
            return I18n.get(
                    this,
                    "暫停：其他 App 正在使用麥克風",
                    "Paused: another app is using the microphone");
        }
        if ("ACTIVE".equals(runtime)) {
            return I18n.get(this, "目前通話中", "Live is active");
        }
        if ("IDLE_LISTENING".equals(runtime)) {
            return "「" + AppConfig.getWakePhrase(this) + "」· "
                    + I18n.get(this, "正在待命", "Listening");
        }
        return I18n.get(this, "正在準備", "Starting");
    }

    private String wakeRuntimeSummary(String runtime) {
        if (!hasNotificationPermission()) {
            return I18n.get(
                    this,
                    "需要通知權限",
                    "Notification permission required");
        }
        if (!areAppNotificationsEnabled()) {
            return I18n.get(
                    this,
                    "系統通知已關閉",
                    "App notifications are disabled");
        }
        if ("IDLE_LISTENING".equals(runtime)) {
            return "「" + AppConfig.getWakePhrase(this) + "」· "
                    + I18n.get(this, "正在待命", "Listening");
        }
        if ("ACTIVE".equals(runtime)) {
            return I18n.get(this, "目前通話中", "Live is active");
        }
        if ("IDLE_MIC_YIELDED".equals(runtime)) {
            return I18n.get(
                    this,
                    "暫停：其他 App 正在使用麥克風",
                    "Paused: another app is using the microphone");
        }
        if ("BLOCKED".equals(runtime) || "DEGRADED".equals(runtime)) {
            return I18n.get(
                    this,
                    "需要檢查喚醒服務",
                    "Wake service needs attention");
        }
        if ("STOPPED".equals(runtime)) {
            return I18n.get(
                    this,
                    "背景服務尚未啟動",
                    "Background service is not running");
        }
        return I18n.get(this, "正在準備", "Starting");
    }

    private void fixWakeCapability() {
        if (!hasNotificationPermission()) {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(
                        new String[]{"android.permission.POST_NOTIFICATIONS"},
                        992);
            }
            return;
        }

        if (!areAppNotificationsEnabled()) {
            openNotificationSettings();
            return;
        }

        renderTab(2);
        Toast.makeText(
                this,
                I18n.get(
                        this,
                        "請查看喚醒診斷資訊",
                        "Check wake diagnostics"),
                Toast.LENGTH_SHORT).show();
    }

    private void openNotificationSettings() {
        try {
            Intent intent =
                    new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(intent);
        } catch (Exception error) {
            try {
                startActivity(new Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
        }
    }

    private void openGeminiKeySettingsFromHome() {
        activeTab = 2;
        renderSettingsPage();
        refreshNavigation();
        pageContent.postDelayed(
                () -> {
                    if (!isFinishing()) showSettingsDialog();
                },
                120L);
    }

    private void openOverlaySettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        try {
            startActivity(new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception error) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private void renderDecksPage() {
        pageContent.removeAllViews();

        addPageHeading(CrewIcons.PRESENTATION,
            I18n.get(this, "AI 簡報", "AI Presentations"),
            I18n.get(this,
                "說一個主題，或指定資料夾讓 Gemini 依你的資料建立並主講簡報。",
                "Give Gemini a topic, or select a source folder to create and present from your own material."));

        Button createDeckBtn = new Button(this);
        createDeckBtn.setText(I18n.get(this, "AI 建立新簡報", "Create with AI"));
        createDeckBtn.setCompoundDrawables(
                CrewIcons.drawable(this, CrewIcons.SPARKLE, Color.WHITE, dp(20)),
                null, null, null);
        createDeckBtn.setCompoundDrawablePadding(dp(8));
        createDeckBtn.setTextSize(16);
        createDeckBtn.setTypeface(Typeface.DEFAULT_BOLD);
        createDeckBtn.setTextColor(Color.WHITE);
        createDeckBtn.setAllCaps(false);
        createDeckBtn.setGravity(Gravity.CENTER);
        createDeckBtn.setBackground(CrewTheme.createGradientButton(
                this, CrewTheme.INDIGO_500, CrewTheme.TEAL_500, 16));
        createDeckBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent intent = new Intent(MainActivity.this, NativeLiveActivity.class);
                intent.putExtra(
                        NativeLiveActivity.EXTRA_DECK_ENTRY_MODE,
                        NativeLiveActivity.DECK_ENTRY_CREATE);
                intent.putExtra(NativeLiveActivity.EXTRA_DECK_AUTO_START, true);
                startActivity(intent);
            }
        });
        LinearLayout.LayoutParams createLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58));
        createLp.setMargins(0, dp(12), 0, dp(18));
        pageContent.addView(createDeckBtn, createLp);

        TextView createHint = new TextView(this);
        createHint.setText(I18n.get(this,
                "點下去後直接跟 Gemini 說主題，例如：「幫我做一份 5 分鐘介紹 AI Agent 的簡報」。不需要 deck.json。",
                "Then simply tell Gemini the topic, e.g. “Make a 5-minute presentation about AI agents.” No deck.json required."));
        createHint.setTextSize(11);
        createHint.setTextColor(CrewTheme.TEXT_SECONDARY);
        createHint.setPadding(dp(4), 0, dp(4), dp(16));
        pageContent.addView(createHint);

        addSectionTitle(pageContent, I18n.get(this, "簡報資料來源", "DECK WORKSPACE"));

        final org.json.JSONObject workspace = DeckWorkspaceRepository.getWorkspaceSummary();
        if (workspace.optBoolean("success", false)) {
            final String workspaceId = workspace.optString("workspaceId");
            String detail = workspace.optString("title", I18n.get(this, "已選資料夾", "Selected folder"))
                    + " · " + workspace.optInt("files", 0) + " "
                    + I18n.get(this, "個檔案", "files")
                    + " · " + workspace.optInt("readableSources", 0) + " "
                    + I18n.get(this, "個可讀內容", "readable");

            pageContent.addView(makeDeckActionCard(
                    CrewIcons.PRESENTATION,
                    I18n.get(this, "用目前資料來源建立簡報", "Create from current Workspace"),
                    detail,
                    CrewTheme.EMERALD_400,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            startWorkspaceDeckCreation(workspaceId);
                        }
                    }));

            pageContent.addView(makeDeckActionCard(
                    CrewIcons.PLUS,
                    I18n.get(this, "更換／重新整理資料夾", "Change / refresh source folder"),
                    I18n.get(this,
                            "重新選擇資料夾會重建索引；原始檔案不會被修改。",
                            "Selecting a folder rebuilds the private index; original files are never modified."),
                    CrewTheme.INDIGO_400,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            openDeckWorkspacePicker();
                        }
                    }));
        } else {
            pageContent.addView(makeDeckActionCard(
                    CrewIcons.PLUS,
                    I18n.get(this, "選擇資料夾生成簡報", "Choose a folder to create a presentation"),
                    I18n.get(this,
                            "Crew 先建立輕量索引，再由 Gemini 按需讀取相關檔案、提出大綱，確認後才生成簡報。",
                            "Crew builds a lightweight index first. Gemini reads only relevant sources, proposes an outline, then creates the deck after you confirm."),
                    CrewTheme.TEAL_400,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            openDeckWorkspacePicker();
                        }
                    }));
        }

        addSectionTitle(pageContent, I18n.get(this, "我的簡報", "MY PRESENTATIONS"));

        try {
            org.json.JSONObject res = DeckRepository.listDecks();
            org.json.JSONArray decks = res.optJSONArray("decks");
            if (decks != null && decks.length() > 0) {
                for (int i = 0; i < decks.length(); i++) {
                    final org.json.JSONObject deck = decks.getJSONObject(i);
                    final String deckId = deck.optString("deckId");
                    String deckTitle = deck.optString("title", deckId);
                    int cardCount = deck.optInt("cards", 0);

                    pageContent.addView(makeDeckActionCard(
                        CrewIcons.PRESENTATION,
                        deckTitle,
                        cardCount + " " + I18n.get(
                                MainActivity.this,
                                "張 · 點擊讓 Gemini 開始主講",
                                "cards · Tap to let Gemini present"),
                        CrewTheme.TEAL_400,
                        new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                Intent intent = new Intent(
                                        MainActivity.this, NativeLiveActivity.class);
                                intent.putExtra(
                                        NativeLiveActivity.EXTRA_DECK_ENTRY_MODE,
                                        NativeLiveActivity.DECK_ENTRY_PRESENT);
                                intent.putExtra(
                                        NativeLiveActivity.EXTRA_DECK_ID, deckId);
                                intent.putExtra(
                                        NativeLiveActivity.EXTRA_DECK_AUTO_START, true);
                                startActivity(intent);
                            }
                        }));
                }
            } else {
                TextView empty = new TextView(this);
                empty.setText(I18n.get(this,
                        "目前沒有已安裝簡報。可以先用 AI 建立一份。",
                        "No installed presentations yet. Create one with AI."));
                empty.setTextSize(12);
                empty.setTextColor(CrewTheme.TEXT_SECONDARY);
                empty.setPadding(dp(4), dp(4), dp(4), dp(14));
                pageContent.addView(empty);
            }
        } catch (Exception ignored) {}

        addSectionTitle(pageContent, I18n.get(this, "更多", "MORE"));

        pageContent.addView(makeDeckActionCard(
            CrewIcons.PLUS,
            I18n.get(this, "進階：匯入既有 deck.json", "Advanced: Import existing deck.json"),
            I18n.get(this,
                "只給已經準備好 deck.json 與圖片的舊式 Deck 使用；資料來源資料夾請用上面的 Deck Workspace。",
                "Only for legacy folders already containing deck.json and images. Use Deck Workspace above for source material."),
            CrewTheme.INDIGO_400,
            new View.OnClickListener() {
                @Override public void onClick(View v) {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(intent, 741);
                }
            }));

        addFooter(pageContent, false);
    }

    private void openDeckWorkspacePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, 742);
    }

    private void startWorkspaceDeckCreation(String workspaceId) {
        if (workspaceId == null || workspaceId.trim().isEmpty()) return;
        Intent intent = new Intent(MainActivity.this, NativeLiveActivity.class);
        intent.putExtra(
                NativeLiveActivity.EXTRA_DECK_ENTRY_MODE,
                NativeLiveActivity.DECK_ENTRY_CREATE);
        intent.putExtra(
                NativeLiveActivity.EXTRA_DECK_WORKSPACE_ID,
                workspaceId);
        intent.putExtra(NativeLiveActivity.EXTRA_DECK_AUTO_START, true);
        startActivity(intent);
    }

    private void renderSettingsPage() {
        pageContent.removeAllViews();

        addPageHeading(
                CrewIcons.SETTINGS,
                I18n.get(this, "設定", "Settings"),
                I18n.get(
                        this,
                        "只保留常用入口；細項集中在各分類裡。",
                        "Common settings first; detailed controls are grouped by category."));

        addSettingsAttentionCardIfNeeded();

        addSectionTitle(
                pageContent,
                I18n.get(this, "Crew", "CREW"));

        String personalityShort = personalityLabel(
                AppConfig.getPersonalityExpression(this),
                "direct", "直接",
                "lively", "活潑",
                "自然");
        pageContent.addView(makeSettingsOverviewRow(
                CrewIcons.VOICE,
                I18n.get(this, "語音與個性", "Voice & Personality"),
                AppConfig.getVoiceName(this) + " · " + personalityShort,
                CrewTheme.TEAL_300,
                v -> showVoiceAndPersonalitySettings()));

        String conversationSummary =
                interruptionSummary(AppConfig.getInterruptionSensitivity(this))
                        + " · " + audioOutputSummary()
                        + " · " + (AppConfig.isMessageSendNoConfirmationEnabled(this)
                                ? I18n.get(this, "送訊息免確認 ON", "Message no-confirm ON")
                                : I18n.get(this, "送訊息免確認 OFF", "Message no-confirm OFF"));
        pageContent.addView(makeSettingsOverviewRow(
                CrewIcons.AUDIO,
                I18n.get(this, "對話體驗", "Conversation Experience"),
                conversationSummary,
                CrewTheme.CYAN_400,
                v -> showConversationExperienceSettings()));

        pageContent.addView(makeSettingsOverviewRow(
                CrewIcons.BRAIN,
                I18n.get(this, "Gemini Live 模型", "Gemini Live Model"),
                LiveModelSelection.resolve(
                        AppConfig.getLiveModelId(this)).label,
                CrewTheme.INDIGO_400,
                v -> showLiveModelDialog()));

        boolean alwaysOn = AppConfig.isAlwaysOnEnabled(this);
        boolean notificationReady =
                notificationPermissionGranted() && notificationsEnabled();
        String wakeSummary = "「" + AppConfig.getWakePhrase(this) + "」 · "
                + (alwaysOn
                        ? I18n.get(this, "待命 ON", "Standby ON")
                        : I18n.get(this, "待命 OFF", "Standby OFF"));
        if (alwaysOn && !notificationReady) {
            wakeSummary += " · " + I18n.get(this, "通知需處理", "Notifications need attention");
        }
        pageContent.addView(makeSettingsOverviewRow(
                CrewIcons.WAKE,
                I18n.get(this, "喚醒與待命", "Wake & Standby"),
                wakeSummary,
                alwaysOn ? CrewTheme.EMERALD_400 : CrewTheme.TEAL_300,
                v -> showWakeStandbySettings()));

        addSectionTitle(
                pageContent,
                I18n.get(this, "手機", "PHONE"));

        pageContent.addView(makeSettingsOverviewRow(
                CrewIcons.PHONE_ACTIONS,
                I18n.get(this, "手機能力", "Phone Capabilities"),
                phoneCapabilitiesSummary(),
                CrewTheme.INDIGO_400,
                v -> showPhoneCapabilitiesSettings()));

        addSectionTitle(
                pageContent,
                I18n.get(this, "學習與記憶", "LEARNING & MEMORY"));

        AppPlaybookStore appPlaybooks = new AppPlaybookStore(this);
        int learnedActions =
                new LearnedUiMappingStore(this).dumpForDebug("").length();
        int learnedExperience =
                new ReflectionLessonStore(this).count();
        String learnedSummary = learnedActions + " "
                + I18n.get(this, "動作", "actions")
                + " · " + learnedExperience + " Experience"
                + " · " + appPlaybooks.learnedRuleCount() + " "
                + I18n.get(this, "規則", "rules");
        pageContent.addView(makeSettingsOverviewRow(
                CrewIcons.BRAIN,
                I18n.get(this, "Crew 已學會", "Crew Learned"),
                learnedSummary,
                CrewTheme.TEAL_300,
                v -> startActivity(new Intent(
                        MainActivity.this,
                        CrewLearnedActivity.class))));

        addSectionTitle(
                pageContent,
                I18n.get(this, "App", "APP"));

        pageContent.addView(makeSettingsOverviewRow(
                CrewIcons.KEY,
                "Gemini",
                hasGeminiKey()
                        ? I18n.get(this, "API Key 已設定", "API key configured")
                        : I18n.get(this, "需要 API Key", "API key required"),
                hasGeminiKey()
                        ? CrewTheme.EMERALD_400
                        : CrewTheme.AMBER_400,
                v -> showSettingsDialog()));

        pageContent.addView(makeSettingsOverviewRow(
                CrewIcons.GLOBE,
                I18n.get(this, "語言", "Language"),
                languageSummary(),
                CrewTheme.INDIGO_400,
                v -> showLanguageDialog()));

        addSectionTitle(
                pageContent,
                I18n.get(this, "更多", "MORE"));

        pageContent.addView(makeSettingsOverviewRow(
                CrewIcons.DIAGNOSTICS,
                I18n.get(this, "進階", "Advanced"),
                advancedSettingsExpanded
                        ? I18n.get(this, "點擊收合", "Tap to collapse")
                        : I18n.get(this,
                                "自訂指令 · Inspector · 診斷",
                                "Custom instructions · Inspector · diagnostics"),
                CrewTheme.TEXT_SECONDARY,
                v -> {
                    advancedSettingsExpanded = !advancedSettingsExpanded;
                    renderSettingsPage();
                }));

        if (advancedSettingsExpanded) {
            String customPrompt = AppConfig.getCustomSystemPrompt(this);
            pageContent.addView(makeSettingsRow(
                    CrewIcons.BRAIN,
                    I18n.get(this, "進階自訂指令", "Advanced Custom Instructions"),
                    customPrompt == null || customPrompt.trim().isEmpty()
                            ? I18n.get(this, "未設定", "Not configured")
                            : I18n.get(this, "已設定", "Configured"),
                    customPrompt == null || customPrompt.trim().isEmpty()
                            ? CrewTheme.TEXT_MUTED
                            : CrewTheme.AMBER_400,
                    v -> showCustomPromptDialog()));

            pageContent.addView(makeSettingsRow(
                    CrewIcons.INSPECTOR,
                    "Agent Inspector",
                    I18n.get(this, "Runtime 診斷", "Runtime diagnostics"),
                    CrewTheme.TEXT_SECONDARY,
                    v -> startActivity(new Intent(
                            MainActivity.this,
                            AgentInspectorActivity.class))));

            pageContent.addView(makeSettingsRow(
                    CrewIcons.DIAGNOSTICS,
                    I18n.get(this, "診斷資訊", "Diagnostics"),
                    I18n.get(this, "服務與 Runtime 狀態", "Services & runtime state"),
                    CrewTheme.TEXT_SECONDARY,
                    v -> showDiagnosticsDialog()));
        }

        TextView version = new TextView(this);
        version.setText("Crew Helper " + appVersionSummary());
        version.setTextSize(9.5f);
        version.setTextColor(CrewTheme.TEXT_DISABLED);
        version.setTypeface(Typeface.MONOSPACE);
        version.setGravity(Gravity.CENTER);
        version.setPadding(0, dp(18), 0, 0);
        pageContent.addView(version);

        addFooter(pageContent, false);
    }

    private void addFooter(LinearLayout root, boolean showBridge) {
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(24), 0, dp(8));

        TextView footerBrand = new TextView(this);
        footerBrand.setText("CREW HELPER · TACTICAL COMPANION");
        footerBrand.setTextSize(10);
        footerBrand.setTypeface(Typeface.MONOSPACE);
        footerBrand.setTextColor(CrewTheme.TEXT_MUTED);
        footer.addView(footerBrand);

        if (showBridge) {
            TextView footerHost = new TextView(this);
            footerHost.setText("Local Bridge Server: 127.0.0.1:8766");
            footerHost.setTextSize(9);
            footerHost.setTypeface(Typeface.MONOSPACE);
            footerHost.setTextColor(CrewTheme.TEXT_DISABLED);
            footerHost.setPadding(0, dp(2), 0, 0);
            footer.addView(footerHost);
        }

        root.addView(footer);
    }

    private View buildBottomNavigation() {
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(Gravity.CENTER);
        nav.setPadding(dp(8), dp(6), dp(8), dp(8));
        // The navigation rail is a full-width surface, not a card: its old
        // outline drew unwanted borders along both screen edges. Individual
        // tabs retain their own selected-state outline below.
        nav.setBackgroundColor(CrewTheme.BG_SURFACE);

        String[] labels = new String[]{
            I18n.get(this, "助理", "Assistant"),
            I18n.get(this, "簡報", "Decks"),
            I18n.get(this, "設定", "Settings")
        };
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            Button button = new Button(this);
            button.setText(labels[i]);
            button.setTextSize(13);
            button.setTypeface(Typeface.DEFAULT_BOLD);
            button.setGravity(Gravity.CENTER);
            button.setAllCaps(false);
            button.setPadding(0, dp(2), 0, 0);
            button.setMinHeight(dp(44));
            button.setCompoundDrawables(
                    null,
                    CrewIcons.drawable(this, NAV_ICONS[i], CrewTheme.TEXT_MUTED, dp(18)),
                    null,
                    null);
            button.setCompoundDrawablePadding(dp(1));
            button.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { renderTab(index); }
            });
            navButtons[i] = button;
            nav.addView(button, new LinearLayout.LayoutParams(0, dp(48), 1f));
        }
        return nav;
    }

    private void refreshNavigation() {
        for (int i = 0; i < navButtons.length; i++) {
            Button button = navButtons[i];
            if (button == null) continue;
            boolean selected = i == activeTab;
            int navColor = selected ? CrewTheme.TEAL_300 : CrewTheme.TEXT_MUTED;
            button.setTextColor(navColor);
            button.setCompoundDrawables(
                    null,
                    CrewIcons.drawable(this, NAV_ICONS[i], navColor, dp(18)),
                    null,
                    null);
            button.setBackground(CrewTheme.createCard(this,
                selected ? Color.argb(35, 45, 212, 191) : Color.TRANSPARENT,
                selected ? CrewTheme.BORDER_TEAL : Color.TRANSPARENT, 12));
        }
    }

    private void addPageHeading(int iconId, String title, String description) {
        CrewIconView iconView = new CrewIconView(this);
        iconView.setIcon(iconId, CrewTheme.TEAL_300);
        iconView.setIconScale(0.72f);
        pageContent.addView(iconView, new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(23);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(CrewTheme.TEXT_PRIMARY);
        titleView.setPadding(0, dp(5), 0, 0);
        pageContent.addView(titleView);
        TextView descView = new TextView(this);
        descView.setText(description);
        descView.setTextSize(12);
        descView.setTextColor(CrewTheme.TEXT_SECONDARY);
        descView.setPadding(0, dp(4), 0, dp(18));
        pageContent.addView(descView);
    }

    private void addSectionTitle(LinearLayout root, String title) {
        TextView label = new TextView(this);
        label.setText(title);
        label.setTextSize(12);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setTextColor(CrewTheme.INDIGO_400);
        label.setPadding(dp(4), dp(4), 0, dp(8));
        root.addView(label);
    }

    private View makePrimaryButton(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(15);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(Color.WHITE);
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER);
        button.setBackground(CrewTheme.createGradientButton(this, CrewTheme.TEAL_500, CrewTheme.INDIGO_500, 16));
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        lp.setMargins(0, 0, 0, dp(12));
        button.setLayoutParams(lp);
        return button;
    }

    private boolean enableBubble() {
        return enableBubble(null);
    }

    private boolean enableBubble(final Runnable onShown) {
        FloatingBubbleManager manager = FloatingBubbleManager.getInstance(this);
        if (!manager.canDrawOverlays()) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            return false;
        }
        manager.showBubble(onShown);
        Toast.makeText(this, I18n.get(this, "浮動泡泡已啟用！短按開啟控制台，長按開始／結束 Live 通話", "Floating Bubble enabled! Tap for controls; long-press to start or end a Live call"), Toast.LENGTH_SHORT).show();
        return true;
    }

    private boolean notificationPermissionGranted() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                   == PackageManager.PERMISSION_GRANTED;
    }

    private boolean notificationsEnabled() {
        try {
            android.app.NotificationManager manager =
                    (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            return manager == null || manager.areNotificationsEnabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 306) {
            NativeLiveService.refreshAlwaysOnNotification();
            if (activeTab == 2) renderSettingsPage();
        }
        if (requestCode == 993 && activeTab == 0) {
            renderHomePage();
        }
    }

    private void requestCameraPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, I18n.get(this, "相機權限已就緒！", "Camera permission ready!"), Toast.LENGTH_SHORT).show();
        } else {
            requestPermissions(new String[]{android.Manifest.permission.CAMERA}, 101);
        }
    }

    private void showDiagnosticsDialog() {
        String state = CrewAccessibilityService.isServiceRunning()
            ? I18n.get(this, "已啟用", "Running") : I18n.get(this, "未啟用", "Stopped");
        new android.app.AlertDialog.Builder(this)
            .setTitle(I18n.get(this, "診斷資訊", "Diagnostics"))
            .setMessage("Crew Helper v2.0\n\n" + I18n.get(this, "無障礙服務：", "Accessibility: ") + state
                + "\nLive Service: " + (NativeLiveService.isActive() ? "Active" : "Idle")
                + "\nAlways-On: " + (AppConfig.isAlwaysOnEnabled(this) ? NativeLiveService.getRuntimeState() : "Disabled")
                + "\nWake Phrase: " + AppConfig.getWakePhrase(this)
                + "\nBridge: 127.0.0.1:8766")
            .setPositiveButton(I18n.get(this, "關閉", "Close"), null)
            .show();
    }

    private View makeDeckActionCard(int iconId, String titleText, String descText, int accentColor, View.OnClickListener onClick) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));

        GradientDrawable bg = CrewTheme.createCard(this, CrewTheme.BG_SURFACE, CrewTheme.BORDER_SUBTLE, 16);
        card.setBackground(bg);
        card.setClickable(true);
        card.setFocusable(true);
        card.setOnClickListener(onClick);

        // Icon Badge Container
        CrewIconView iconView = new CrewIconView(this);
        iconView.setIcon(iconId, accentColor);
        iconView.setIconScale(0.58f);
        iconView.setBackground(CrewTheme.createIconBadge(this, accentColor, 12));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        iconLp.setMargins(0, 0, dp(14), 0);
        card.addView(iconView, iconLp);

        // Text Info Container
        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextSize(13);
        title.setTextColor(CrewTheme.TEXT_PRIMARY);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        textCol.addView(title);

        TextView desc = new TextView(this);
        desc.setText(descText);
        desc.setTextSize(11);
        desc.setTextColor(CrewTheme.TEXT_SECONDARY);
        desc.setPadding(0, dp(2), 0, 0);
        textCol.addView(desc);

        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        card.addView(textCol, textLp);

        // Right Arrow Indicator
        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(20);
        arrow.setTextColor(CrewTheme.TEXT_MUTED);
        arrow.setPadding(dp(6), 0, dp(2), 0);
        card.addView(arrow);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(cardLp);
        return card;
    }

    private void checkAndRequestPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, 301);
            }
            if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.CAMERA}, 101);
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.READ_MEDIA_IMAGES") != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.READ_MEDIA_IMAGES"}, 102);
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE}, 102);
            }
        }
    }

    private void showAccessibilityDisclosureDialog() {
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(18), dp(20), dp(12));
        layout.setBackgroundColor(CrewTheme.BG_PRIMARY);

        TextView titleView = new TextView(this);
        titleView.setText(I18n.get(this, "無障礙服務使用說明 (Prominent Disclosure)", "Accessibility Service Prominent Disclosure"));
        titleView.setTextSize(15);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(CrewTheme.TEXT_PRIMARY);
        titleView.setPadding(0, 0, 0, dp(10));
        layout.addView(titleView);

        TextView bodyView = new TextView(this);
        String bodyText = I18n.isEn(this)
            ? "This App uses the Android AccessibilityService API to provide AI assistant automation and screen perception:\n\n"
              + "• Screen Awareness: Reads on-screen button labels and text so the AI can understand what you see and answer questions.\n"
              + "• Assisted Tapping & Scrolling: Performs taps, typing, or scrolling on your behalf based ONLY on your explicit voice commands.\n"
              + "• Privacy Assurance: This App NEVER collects, logs, or transmits sensitive financial data, passwords, or OTP codes.\n"
              + "• Full Control: You can revoke or disable this permission at any time in Android Settings > Accessibility."
            : "本 App 使用 Android AccessibilityService API 提供語音助理操作與螢幕感知輔助：\n\n"
              + "• 螢幕感知：讀取畫面上的按鈕標籤與文字，讓 AI 能理解畫面內容並回答您的提問。\n"
              + "• 輔助點擊與滑動：依據您的明確語音指令（如『點擊送出』、『往下滑』），代替您執行點擊與滑動操作。\n"
              + "• 隱私保證：本 App 絕不會記錄、儲存或傳輸任何密碼、信用卡號等機密金融資料與個人機密。\n"
              + "• 隨時撤銷：您可以隨時在系統『設定 > 無障礙』中停用此服務。";
        bodyView.setText(bodyText);
        bodyView.setTextSize(12);
        bodyView.setTextColor(CrewTheme.TEXT_SECONDARY);
        bodyView.setLineSpacing(dp(2), 1.15f);
        layout.addView(bodyView);

        builder.setView(layout);
        builder.setPositiveButton(I18n.get(this, "同意並前往設定", "Agree & Open Settings"), new android.content.DialogInterface.OnClickListener() {
            @Override
            public void onClick(android.content.DialogInterface dialog, int which) {
                Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                startActivity(intent);
            }
        });
        builder.setNegativeButton(I18n.get(this, "取消", "Cancel"), null);
        builder.show();
    }

    private void showAlwaysOnDialog() {
        final boolean enabled = AppConfig.isAlwaysOnEnabled(this);

        final android.widget.SeekBar sensitivity = new android.widget.SeekBar(this);
        sensitivity.setMax(90);
        sensitivity.setProgress(AppConfig.getWakeSensitivity(this) - 5);

        final TextView sensitivityValue = new TextView(this);
        sensitivityValue.setText(String.valueOf(AppConfig.getWakeSensitivity(this)));
        sensitivityValue.setTextColor(CrewTheme.TEAL_300);
        sensitivityValue.setTextSize(11);
        sensitivity.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(
                    android.widget.SeekBar seekBar, int progress, boolean fromUser) {
                sensitivityValue.setText(String.valueOf(progress + 5));
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(android.widget.SeekBar seekBar) {}
        });

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(8), dp(20), dp(4));

        TextView desc = new TextView(this);
        desc.setText(I18n.get(this,
            "IDLE 使用 sherpa-onnx 在手機本機只偵測「小酷小酷」，命中後才切換 Gemini Live。不需要帳號、AccessKey，也不會把待命音訊送到雲端。",
            "IDLE uses sherpa-onnx fully on-device to detect only the wake phrase. Gemini Live starts only after detection. No account or AccessKey is required."));
        desc.setTextSize(11);
        desc.setTextColor(CrewTheme.TEXT_SECONDARY);
        desc.setPadding(0, 0, 0, dp(12));
        layout.addView(desc);

        TextView phrase = new TextView(this);
        phrase.setText(I18n.get(this, "喚醒詞：小酷小酷", "Wake phrase: 小酷小酷"));
        phrase.setTextSize(12);
        phrase.setTypeface(Typeface.DEFAULT_BOLD);
        phrase.setTextColor(CrewTheme.TEAL_300);
        phrase.setPadding(0, 0, 0, dp(5));
        layout.addView(phrase);

        TextView engine = new TextView(this);
        engine.setText(I18n.get(this,
            "引擎：sherpa-onnx KWS · 完全本機",
            "Engine: sherpa-onnx KWS · fully on-device"));
        engine.setTextSize(10);
        engine.setTextColor(CrewTheme.TEXT_MUTED);
        engine.setPadding(0, 0, 0, dp(10));
        layout.addView(engine);

        TextView debugTitle = new TextView(this);
        debugTitle.setText(I18n.get(this, "Wake Runtime 診斷", "Wake Runtime Diagnostics"));
        debugTitle.setTextSize(11);
        debugTitle.setTypeface(Typeface.DEFAULT_BOLD);
        debugTitle.setTextColor(CrewTheme.AMBER_400);
        debugTitle.setPadding(0, dp(4), 0, dp(4));
        layout.addView(debugTitle);

        final TextView wakeDebug = new TextView(this);
        wakeDebug.setText(NativeLiveService.getWakeDiagnostics(this));
        wakeDebug.setTextSize(10);
        wakeDebug.setTypeface(Typeface.MONOSPACE);
        wakeDebug.setTextColor(CrewTheme.TEXT_SECONDARY);
        wakeDebug.setTextIsSelectable(true);
        wakeDebug.setPadding(dp(8), dp(8), dp(8), dp(8));
        wakeDebug.setBackground(CrewTheme.createCard(
            this, CrewTheme.BG_SURFACE, CrewTheme.BORDER_SUBTLE, 8));
        layout.addView(wakeDebug, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button refreshWakeDebug = new Button(this);
        refreshWakeDebug.setText(I18n.get(this, "重新整理診斷", "Refresh diagnostics"));
        refreshWakeDebug.setAllCaps(false);
        refreshWakeDebug.setTextSize(11);
        refreshWakeDebug.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                wakeDebug.setText(NativeLiveService.getWakeDiagnostics(MainActivity.this));
            }
        });
        LinearLayout.LayoutParams refreshLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        refreshLp.setMargins(0, dp(6), 0, dp(4));
        layout.addView(refreshWakeDebug, refreshLp);

        TextView sensitivityLabel = new TextView(this);
        sensitivityLabel.setText(I18n.get(this,
            "偵測靈敏度（越高越容易喚醒，也較容易誤觸）",
            "Sensitivity (higher wakes easier but may false-trigger)"));
        sensitivityLabel.setTextSize(11);
        sensitivityLabel.setTextColor(CrewTheme.TEXT_SECONDARY);
        sensitivityLabel.setPadding(0, dp(8), 0, dp(2));
        layout.addView(sensitivityLabel);

        LinearLayout sensitivityRow = new LinearLayout(this);
        sensitivityRow.setOrientation(LinearLayout.HORIZONTAL);
        sensitivityRow.setGravity(Gravity.CENTER_VERTICAL);
        sensitivityRow.addView(sensitivity, new LinearLayout.LayoutParams(0, dp(40), 1f));
        sensitivityRow.addView(sensitivityValue, new LinearLayout.LayoutParams(dp(36), dp(40)));
        layout.addView(sensitivityRow);

        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this)
            .setTitle(I18n.get(this, "全天語音喚醒", "Always-On Wake Word"))
            .setView(layout)
            .setPositiveButton(
                I18n.get(this,
                    enabled ? "儲存並重新啟動" : "儲存並啟用",
                    enabled ? "Save & restart" : "Save & enable"),
                new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface dialog, int which) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                                   != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(
                                new String[]{android.Manifest.permission.RECORD_AUDIO}, 301);
                            Toast.makeText(
                                MainActivity.this,
                                "允許麥克風後，再點一次啟用全天待命",
                                Toast.LENGTH_LONG).show();
                            return;
                        }

                        if (Build.VERSION.SDK_INT >= 33
                                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                                   != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(
                                new String[]{"android.permission.POST_NOTIFICATIONS"}, 306);
                            // Notification denial must not disable wake-word operation.
                        }

                        AppConfig.setWakePhrase(
                            MainActivity.this, AppConfig.DEFAULT_WAKE_PHRASE);
                        AppConfig.setWakeSensitivity(
                            MainActivity.this, sensitivity.getProgress() + 5);
                        NativeLiveService.enableAlwaysOn(MainActivity.this);
                        Toast.makeText(
                            MainActivity.this,
                            "已送出全天待命啟動要求，請查看 Wake Runtime 診斷",
                            Toast.LENGTH_LONG).show();
                        renderSettingsPage();
                    }
                })
            .setNegativeButton(I18n.get(this, "取消", "Cancel"), null);

        if (enabled) {
            builder.setNeutralButton(
                I18n.get(this, "停用全天待命", "Disable always-on"),
                new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface dialog, int which) {
                        NativeLiveService.disableAlwaysOn(MainActivity.this);
                        Toast.makeText(
                            MainActivity.this,
                            "全天待命已關閉",
                            Toast.LENGTH_SHORT).show();
                        renderSettingsPage();
                    }
                });
        }
        builder.show();
    }

    private void showLiveModelDialog() {
        final String[] ids = {
                LiveModelSelection.STANDARD,
                LiveModelSelection.EXTENDED_LOW,
                LiveModelSelection.EXTENDED_MEDIUM,
                LiveModelSelection.EXTENDED_HIGH,
                LiveModelSelection.LEGACY_38,
                LiveModelSelection.DUAL_ENGINE
        };
        final String[] options = {
                I18n.get(this, "Gemini 4 Live · 快速（建議）",
                        "Gemini 4 Live · Fast (recommended)"),
                I18n.get(this, "Gemini 4 Live Thinking · Low",
                        "Gemini 4 Live Thinking · Low"),
                I18n.get(this, "Gemini 4 Live Thinking · Medium",
                        "Gemini 4 Live Thinking · Medium"),
                I18n.get(this, "Gemini 4 Live Thinking · High",
                        "Gemini 4 Live Thinking · High"),
                I18n.get(this, "Gemini 3.8 Live · 相容模式",
                        "Gemini 3.8 Live · Compatibility"),
                I18n.get(this, "雙引擎 · 4 Live＋3.8 Thinking（實驗）",
                        "Dual Engine · 4 Live + 3.8 Thinking (experimental)")
        };
        String saved = AppConfig.getLiveModelId(this);
        int selected = 0;
        for (int i = 0; i < ids.length; i++) {
            if (ids[i].equals(saved)) selected = i;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle(I18n.get(this, "Gemini Live 模型",
                        "Gemini Live Model"))
                .setSingleChoiceItems(options, selected, (dialog, which) -> {
                    AppConfig.setLiveModelId(MainActivity.this, ids[which]);
                    dialog.dismiss();
                    renderSettingsPage();
                    Toast.makeText(MainActivity.this,
                            I18n.get(MainActivity.this,
                                    "已儲存，下一次建立 Live 通話時生效。進行中的通話不會切換。",
                                    "Saved. Applies to the next Live session; current calls are unchanged."),
                            Toast.LENGTH_LONG).show();
                })
                .setNegativeButton(I18n.get(this, "取消", "Cancel"), null)
                .show();
    }

    private void showSettingsDialog() {
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(16), dp(20), dp(10));
        layout.setBackgroundColor(CrewTheme.BG_PRIMARY);

        TextView titleView = new TextView(this);
        titleView.setText(I18n.get(this, "Gemini API 設定", "Gemini API Settings"));
        titleView.setTextSize(16);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(CrewTheme.TEXT_PRIMARY);
        titleView.setPadding(0, 0, 0, dp(12));
        layout.addView(titleView);

        TextView keyLabel = new TextView(this);
        keyLabel.setText(I18n.get(this, "Gemini API Key (BYOK)", "Gemini API Key (BYOK)"));
        keyLabel.setTextSize(12);
        keyLabel.setTypeface(Typeface.DEFAULT_BOLD);
        keyLabel.setTextColor(CrewTheme.TEAL_400);
        layout.addView(keyLabel);

        TextView keyHintLink = new TextView(this);
        keyHintLink.setText(I18n.get(this,
            "免費申請 Gemini API Key (aistudio.google.com) ↗",
            "Get Free Gemini API Key (aistudio.google.com) ↗"));
        keyHintLink.setTextSize(11);
        keyHintLink.setTextColor(CrewTheme.CYAN_400);
        keyHintLink.setPadding(0, dp(2), 0, dp(4));
        keyHintLink.setClickable(true);
        keyHintLink.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://aistudio.google.com/apikey")));
                } catch (Exception ignored) {}
            }
        });
        layout.addView(keyHintLink);

        final android.widget.EditText keyInput = new android.widget.EditText(this);
        keyInput.setHint(I18n.get(this,
            "請輸入 AIzaSy 開頭的 Gemini API Key",
            "Enter AIzaSy... Gemini API Key"));
        keyInput.setHintTextColor(CrewTheme.TEXT_MUTED);
        keyInput.setText(AppConfig.getGeminiApiKey(this));
        keyInput.setTextSize(12);
        keyInput.setTextColor(CrewTheme.TEXT_PRIMARY);
        keyInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyInput.setBackground(CrewTheme.createCard(
                this, CrewTheme.BG_SURFACE, CrewTheme.BORDER_SUBTLE, 8));
        keyInput.setPadding(dp(10), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams keyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        keyLp.setMargins(0, dp(4), 0, dp(8));
        layout.addView(keyInput, keyLp);

        TextView directHint = new TextView(this);
        directHint.setText(I18n.get(this,
            "Gemini API Key 使用 Android Keystore 加密保存。",
            "Your Gemini API key is encrypted using Android Keystore."));
        directHint.setTextSize(10);
        directHint.setTextColor(CrewTheme.TEXT_MUTED);
        directHint.setPadding(0, dp(4), 0, 0);
        layout.addView(directHint);

        builder.setView(layout);
        builder.setPositiveButton(I18n.get(this, "儲存設定", "Save Settings"),
            new android.content.DialogInterface.OnClickListener() {
                @Override public void onClick(android.content.DialogInterface dialog, int which) {
                    boolean secured = AppConfig.setGeminiApiKey(
                            MainActivity.this,
                            keyInput.getText().toString().trim());
                    Toast.makeText(MainActivity.this,
                            secured
                                    ? I18n.get(MainActivity.this,
                                            "Gemini Key 已安全儲存",
                                            "Gemini API key saved securely")
                                    : I18n.get(MainActivity.this,
                                            "無法安全儲存 Gemini API Key，請重試",
                                            "Could not securely save Gemini API key; please retry."),
                            secured ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
                    if (activeTab == 2) {
                        renderSettingsPage();
                        refreshNavigation();
                    } else {
                        recreate();
                    }
                }
            });
        builder.setNegativeButton(I18n.get(this, "取消", "Cancel"), null);
        builder.show();
    }

    private void showLanguageDialog() {
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);
        String[] languages = new String[]{
            "跟隨系統 (System Default)",
            "繁體中文 (Traditional Chinese)",
            "English"
        };
        String current = AppConfig.getLanguage(this);
        int checkedItem = "zh".equalsIgnoreCase(current) ? 1 : ("en".equalsIgnoreCase(current) ? 2 : 0);

        builder.setTitle(I18n.get(this, "選擇介面語言", "Select App Language"));
        builder.setSingleChoiceItems(languages, checkedItem, new android.content.DialogInterface.OnClickListener() {
            @Override
            public void onClick(android.content.DialogInterface dialog, int which) {
                if (which == 1) {
                    AppConfig.setLanguage(MainActivity.this, "zh");
                } else if (which == 2) {
                    AppConfig.setLanguage(MainActivity.this, "en");
                } else {
                    AppConfig.setLanguage(MainActivity.this, "auto");
                }
                dialog.dismiss();
                recreate();
            }
        });
        builder.setNegativeButton(I18n.get(this, "取消", "Cancel"), null);
        builder.show();
    }


    /** Gemini Live's current prebuilt voices. Preview and the next call use the same name. */


    private void playAudition(VoiceInfo voice) {
        if (voice != null) GeminiVoicePreviewClient.play(this, voice.name);
    }

    private void showCustomPromptDialog() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setText(AppConfig.getCustomSystemPrompt(this));
        input.setHint(I18n.get(this, "例如：「你是一位幽默熱情的隨身助理，說話風趣精簡，稱呼我為指揮官...」", "e.g. 'You are a witty, concise tactical AI assistant. Address me as Commander...'"));
        input.setHintTextColor(CrewTheme.TEXT_MUTED);
        input.setTextColor(CrewTheme.TEXT_PRIMARY);
        input.setTextSize(13);
        input.setMinLines(5);
        input.setMaxLines(10);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setBackground(CrewTheme.createCard(this, CrewTheme.BG_PRIMARY, CrewTheme.BORDER_SUBTLE, 12));
        input.setPadding(dp(14), dp(12), dp(14), dp(12));

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(10), dp(20), dp(10));
        container.addView(input);

        new android.app.AlertDialog.Builder(this)
            .setTitle(I18n.get(this, "自訂語音模型 Prompt", "Custom Voice Prompt"))
            .setMessage(I18n.get(this, "在此設定專屬於您的 AI 角色、稱呼與說話風格。此設定具最高優先權，將於下次通話生效。", "Define your AI persona, tone, and preferences. Takes top priority in live sessions."))
            .setView(container)
            .setPositiveButton(I18n.get(this, "儲存", "Save"), new android.content.DialogInterface.OnClickListener() {
                @Override public void onClick(android.content.DialogInterface d, int which) {
                    AppConfig.setCustomSystemPrompt(MainActivity.this, input.getText().toString());
                    Toast.makeText(MainActivity.this, I18n.get(MainActivity.this, "已儲存自訂 Prompt！", "Custom Prompt saved!"), Toast.LENGTH_SHORT).show();
                    if (activeTab == 3) renderTab(3);
                }
            })
            .setNeutralButton(I18n.get(this, "清空/恢復預設", "Reset Default"), new android.content.DialogInterface.OnClickListener() {
                @Override public void onClick(android.content.DialogInterface d, int which) {
                    AppConfig.setCustomSystemPrompt(MainActivity.this, "");
                    Toast.makeText(MainActivity.this, I18n.get(MainActivity.this, "已恢復預設 Prompt", "Reset to default prompt"), Toast.LENGTH_SHORT).show();
                    if (activeTab == 3) renderTab(3);
                }
            })
            .setNegativeButton(I18n.get(this, "取消", "Cancel"), null)
            .show();
    }


    private View makeSettingsOverviewRow(
            int iconId,
            String titleText,
            String detailText,
            int accentColor,
            View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(11), dp(10), dp(11));
        row.setBackground(CrewTheme.createCard(
                this,
                CrewTheme.BG_SURFACE,
                CrewTheme.BORDER_SUBTLE,
                15));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(listener);

        CrewIconView icon = new CrewIconView(this);
        icon.setIcon(iconId, accentColor);
        icon.setIconScale(0.58f);
        icon.setBackground(CrewTheme.createIconBadge(
                this, accentColor, 11));
        LinearLayout.LayoutParams iconLp =
                new LinearLayout.LayoutParams(dp(38), dp(38));
        iconLp.setMargins(0, 0, dp(12), 0);
        row.addView(icon, iconLp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextSize(13);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(CrewTheme.TEXT_PRIMARY);
        textCol.addView(title);

        TextView detail = new TextView(this);
        detail.setText(detailText == null ? "" : detailText);
        detail.setTextSize(10.5f);
        detail.setTextColor(CrewTheme.TEXT_SECONDARY);
        detail.setPadding(0, dp(2), 0, 0);
        detail.setSingleLine(true);
        detail.setEllipsize(android.text.TextUtils.TruncateAt.END);
        textCol.addView(detail);

        row.addView(
                textCol,
                new LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f));

        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextSize(20);
        chevron.setTextColor(CrewTheme.TEXT_MUTED);
        chevron.setGravity(Gravity.CENTER);
        row.addView(
                chevron,
                new LinearLayout.LayoutParams(dp(22), dp(42)));

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(7));
        outer.addView(row, lp);
        return outer;
    }

    private void addSettingsAttentionCardIfNeeded() {
        int count = 0;
        StringBuilder detail = new StringBuilder();

        if (!hasGeminiKey()) {
            count++;
            appendIssue(detail, I18n.get(this, "Gemini API Key", "Gemini API key"));
        }
        if (!hasMicrophonePermission()) {
            count++;
            appendIssue(detail, I18n.get(this, "麥克風權限", "Microphone permission"));
        }
        boolean notificationReady =
                notificationPermissionGranted() && notificationsEnabled();
        if (AppConfig.isAlwaysOnEnabled(this) && !notificationReady) {
            count++;
            appendIssue(detail, I18n.get(this, "通知", "Notifications"));
        }

        if (count <= 0) return;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(11), dp(12), dp(11));
        card.setBackground(CrewTheme.createCard(
                this,
                Color.argb(26, 245, 158, 11),
                CrewTheme.AMBER_400,
                14));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(I18n.get(
                this,
                "需要處理 " + count,
                count + " need attention"));
        title.setTextSize(12.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(CrewTheme.AMBER_400);
        textCol.addView(title);

        TextView desc = new TextView(this);
        desc.setText(detail.toString());
        desc.setTextSize(10.5f);
        desc.setTextColor(CrewTheme.TEXT_SECONDARY);
        desc.setPadding(0, dp(2), 0, 0);
        textCol.addView(desc);

        card.addView(
                textCol,
                new LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f));

        TextView action = new TextView(this);
        action.setText(I18n.get(this, "修正", "Fix"));
        action.setTextSize(11);
        action.setTypeface(Typeface.DEFAULT_BOLD);
        action.setTextColor(CrewTheme.AMBER_400);
        action.setPadding(dp(8), dp(5), dp(8), dp(5));
        card.addView(action);

        card.setOnClickListener(v -> openFirstSettingsIssue());

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        pageContent.addView(card, lp);
    }

    private void appendIssue(StringBuilder out, String value) {
        if (value == null || value.trim().isEmpty()) return;
        if (out.length() > 0) out.append(" · ");
        out.append(value.trim());
    }

    private void openFirstSettingsIssue() {
        if (!hasGeminiKey()) {
            showSettingsDialog();
            return;
        }
        if (!hasMicrophonePermission()) {
            requestPermissions(
                    new String[]{android.Manifest.permission.RECORD_AUDIO},
                    991);
            return;
        }
        if (AppConfig.isAlwaysOnEnabled(this)
                && (!notificationPermissionGranted()
                    || !notificationsEnabled())) {
            openNotificationSettings();
        }
    }

    private String phoneCapabilitiesSummary() {
        int ready = 0;
        int total = 4;

        if (CrewAccessibilityService.isServiceRunning()) ready++;
        if (hasOverlayPermission()) ready++;
        if (hasMicrophonePermission()) ready++;

        boolean cameraReady =
                Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                        || checkSelfPermission(android.Manifest.permission.CAMERA)
                                == PackageManager.PERMISSION_GRANTED;
        if (cameraReady) ready++;

        String summary = ready + "/" + total + " "
                + I18n.get(this, "已就緒", "ready");
        if (FloatingBubbleManager.isKeepAwakeActive()) {
            summary += " · " + I18n.get(
                    this,
                    "螢幕常亮 ON",
                    "Keep awake ON");
        }
        return summary;
    }

    private String languageSummary() {
        String language = AppConfig.getLanguage(this);
        if ("en".equals(language)) return "English";
        if ("zh".equals(language)) return "中文";
        return I18n.get(this, "跟隨系統", "System default");
    }

    private void showVoiceAndPersonalitySettings() {
        showSettingsGroupDialog(
                I18n.get(this, "語音與個性", "Voice & Personality"),
                new int[]{CrewIcons.VOICE, CrewIcons.PERSONALITY},
                new String[]{
                        I18n.get(this, "音色", "Voice"),
                        I18n.get(this, "說話個性", "Speaking Personality")
                },
                new String[]{
                        AppConfig.getVoiceName(this),
                        personalitySummary()
                },
                new int[]{CrewTheme.TEAL_300, CrewTheme.INDIGO_400},
                new Runnable[]{
                        () -> showVoicePersonaDialog(),
                        () -> startActivity(new Intent(
                                MainActivity.this,
                                PersonalitySettingsActivity.class))
                });
    }

    private void showConversationExperienceSettings() {
        boolean messageNoConfirm =
                AppConfig.isMessageSendNoConfirmationEnabled(this);
        showSettingsGroupDialog(
                I18n.get(this, "對話體驗", "Conversation Experience"),
                new int[]{
                        CrewIcons.INTERRUPT,
                        CrewIcons.AUDIO,
                        CrewIcons.PHONE_ACTIONS
                },
                new String[]{
                        I18n.get(this, "插話靈敏度", "Interruption Sensitivity"),
                        I18n.get(this, "音訊輸出", "Audio Output"),
                        I18n.get(this, "訊息送出免確認", "Message Send No Confirmation")
                },
                new String[]{
                        interruptionSummary(
                                AppConfig.getInterruptionSensitivity(this)),
                        audioOutputSummary(),
                        messageNoConfirm
                                ? I18n.get(this,
                                        "ON · 明確送出時直接執行",
                                        "ON · Commit explicit sends directly")
                                : I18n.get(this,
                                        "OFF · 保留語音確認門檻",
                                        "OFF · Keep voice confirmation gate")
                },
                new int[]{
                        CrewTheme.EMERALD_400,
                        CrewTheme.CYAN_400,
                        messageNoConfirm
                                ? CrewTheme.EMERALD_400
                                : CrewTheme.TEXT_MUTED
                },
                new Runnable[]{
                        () -> showInterruptionSensitivityDialog(),
                        () -> showAudioOutputDialog(),
                        () -> {
                            boolean next = !AppConfig
                                    .isMessageSendNoConfirmationEnabled(
                                            MainActivity.this);
                            AppConfig.setMessageSendNoConfirmationEnabled(
                                    MainActivity.this, next);
                            Toast.makeText(
                                    MainActivity.this,
                                    next
                                            ? I18n.get(
                                                    MainActivity.this,
                                                    "訊息送出免確認已開啟",
                                                    "Message no-confirm enabled")
                                            : I18n.get(
                                                    MainActivity.this,
                                                    "訊息送出免確認已關閉",
                                                    "Message no-confirm disabled"),
                                    Toast.LENGTH_SHORT).show();
                            renderSettingsPage();
                        }
                });
    }

    private void showWakeStandbySettings() {
        boolean alwaysOn = AppConfig.isAlwaysOnEnabled(this);
        boolean notificationReady =
                notificationPermissionGranted() && notificationsEnabled();

        showSettingsGroupDialog(
                I18n.get(this, "喚醒與待命", "Wake & Standby"),
                new int[]{CrewIcons.WAKE, CrewIcons.BELL},
                new String[]{
                        I18n.get(this, "喚醒設定", "Wake Settings"),
                        I18n.get(this, "通知", "Notifications")
                },
                new String[]{
                        "「" + AppConfig.getWakePhrase(this) + "」 · "
                                + wakeSensitivitySummary(
                                        AppConfig.getWakeSensitivity(this))
                                + " · "
                                + (alwaysOn ? "ON" : "OFF"),
                        notificationReady
                                ? I18n.get(this, "已允許", "Allowed")
                                : I18n.get(this, "需要處理", "Needs attention")
                },
                new int[]{
                        alwaysOn ? CrewTheme.EMERALD_400 : CrewTheme.TEAL_300,
                        notificationReady
                                ? CrewTheme.EMERALD_400
                                : CrewTheme.AMBER_400
                },
                new Runnable[]{
                        () -> showAlwaysOnDialog(),
                        () -> openNotificationSettings()
                });
    }

    private void showPhoneCapabilitiesSettings() {
        boolean accessibility = CrewAccessibilityService.isServiceRunning();
        boolean overlay = hasOverlayPermission();
        boolean microphone = hasMicrophonePermission();
        boolean cameraReady =
                Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                        || checkSelfPermission(android.Manifest.permission.CAMERA)
                                == PackageManager.PERMISSION_GRANTED;
        boolean keepAwake = FloatingBubbleManager.isKeepAwakeActive();

        showSettingsGroupDialog(
                I18n.get(this, "手機能力", "Phone Capabilities"),
                new int[]{
                        CrewIcons.PHONE_ACTIONS,
                        CrewIcons.BUBBLE,
                        CrewIcons.AUDIO,
                        CrewIcons.CAMERA,
                        CrewIcons.SUN
                },
                new String[]{
                        I18n.get(this, "螢幕操作", "Screen Actions"),
                        I18n.get(this, "懸浮球權限", "Floating Bubble Permission"),
                        I18n.get(this, "麥克風", "Microphone"),
                        I18n.get(this, "相機", "Camera"),
                        I18n.get(this, "螢幕常亮", "Keep Screen Awake")
                },
                new String[]{
                        accessibility
                                ? I18n.get(this, "已啟用", "Enabled")
                                : I18n.get(this, "未啟用", "Not enabled"),
                        overlay
                                ? I18n.get(this, "已允許", "Allowed")
                                : I18n.get(this, "未允許", "Not allowed"),
                        microphone
                                ? I18n.get(this, "已允許", "Allowed")
                                : I18n.get(this, "需要權限", "Permission required"),
                        cameraReady
                                ? I18n.get(this, "已允許", "Allowed")
                                : I18n.get(this, "未允許", "Not allowed"),
                        keepAwake
                                ? I18n.get(this, "開啟", "On")
                                : I18n.get(this, "關閉", "Off")
                },
                new int[]{
                        accessibility ? CrewTheme.EMERALD_400 : CrewTheme.TEXT_MUTED,
                        overlay ? CrewTheme.EMERALD_400 : CrewTheme.TEXT_MUTED,
                        microphone ? CrewTheme.EMERALD_400 : CrewTheme.AMBER_400,
                        cameraReady ? CrewTheme.EMERALD_400 : CrewTheme.TEXT_MUTED,
                        keepAwake ? CrewTheme.AMBER_400 : CrewTheme.TEXT_MUTED
                },
                new Runnable[]{
                        () -> showAccessibilityDisclosureDialog(),
                        () -> openOverlaySettings(),
                        () -> requestPermissions(
                                new String[]{android.Manifest.permission.RECORD_AUDIO},
                                991),
                        () -> requestCameraPermission(),
                        () -> {
                            boolean active =
                                    FloatingBubbleManager.toggleKeepAwake(
                                            MainActivity.this);
                            Toast.makeText(
                                    MainActivity.this,
                                    active
                                            ? I18n.get(
                                                    MainActivity.this,
                                                    "螢幕常亮已開啟",
                                                    "Keep Screen Awake ON")
                                            : I18n.get(
                                                    MainActivity.this,
                                                    "螢幕常亮已關閉",
                                                    "Keep Screen Awake OFF"),
                                    Toast.LENGTH_SHORT).show();
                            renderSettingsPage();
                        }
                });
    }

    private void showSettingsGroupDialog(
            String title,
            int[] icons,
            String[] labels,
            String[] values,
            int[] colors,
            Runnable[] actions) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(6), dp(16), dp(4));
        scroll.addView(root);

        final android.app.AlertDialog[] dialogRef =
                new android.app.AlertDialog[1];

        int count = Math.min(
                Math.min(icons.length, labels.length),
                Math.min(
                        Math.min(values.length, colors.length),
                        actions.length));
        for (int i = 0; i < count; i++) {
            final int index = i;
            root.addView(makeSettingsRow(
                    icons[i],
                    labels[i],
                    values[i],
                    colors[i],
                    v -> {
                        if (dialogRef[0] != null) dialogRef[0].dismiss();
                        actions[index].run();
                    }));
        }

        dialogRef[0] = new android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setView(scroll)
                .setNegativeButton(I18n.get(this, "關閉", "Close"), null)
                .create();
        dialogRef[0].show();
    }

    private View makeSettingsRow(
            int iconId,
            String titleText,
            String valueText,
            int valueColor,
            View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(10), dp(8));
        row.setBackground(CrewTheme.createCard(
                this,
                CrewTheme.BG_SURFACE,
                CrewTheme.BORDER_SUBTLE,
                14));
        row.setOnClickListener(listener);

        CrewIconView icon = new CrewIconView(this);
        icon.setIcon(iconId, CrewTheme.TEXT_SECONDARY);
        icon.setIconScale(0.58f);
        row.addView(
                icon,
                new LinearLayout.LayoutParams(dp(34), dp(42)));

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextSize(13);
        title.setTextColor(CrewTheme.TEXT_PRIMARY);
        title.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(
                title,
                new LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f));

        TextView value = new TextView(this);
        value.setText(valueText == null ? "" : valueText);
        value.setTextSize(11.5f);
        value.setTextColor(valueColor);
        value.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        value.setSingleLine(true);
        value.setEllipsize(
                android.text.TextUtils.TruncateAt.END);
        row.addView(
                value,
                new LinearLayout.LayoutParams(
                        dp(136),
                        ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextSize(20);
        chevron.setTextColor(CrewTheme.TEXT_MUTED);
        chevron.setGravity(Gravity.CENTER);
        row.addView(
                chevron,
                new LinearLayout.LayoutParams(dp(20), dp(42)));

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(6));
        outer.addView(row, lp);
        return outer;
    }

    private String personalitySummary() {
        return personalityLabel(
                        AppConfig.getPersonalityVerbosity(this),
                        "short", "精簡",
                        "detailed", "詳細",
                        "一般")
                + " · "
                + personalityLabel(
                        AppConfig.getPersonalityInitiative(this),
                        "quiet", "少打擾",
                        "proactive", "主動",
                        "平衡")
                + " · "
                + personalityLabel(
                        AppConfig.getPersonalityExpression(this),
                        "direct", "直接",
                        "lively", "活潑",
                        "自然")
                + " · "
                + personalityLabel(
                        AppConfig.getPersonalityExplanation(this),
                        "answer", "只給答案",
                        "teach", "教學",
                        "說明原因");
    }

    private String personalityLabel(
            String value,
            String firstValue,
            String firstLabel,
            String secondValue,
            String secondLabel,
            String fallbackLabel) {
        if (firstValue.equals(value)) return firstLabel;
        if (secondValue.equals(value)) return secondLabel;
        return fallbackLabel;
    }

    private String interruptionSummary(int value) {
        String label;
        if (value <= 35) {
            label = I18n.get(this, "低", "Low");
        } else if (value >= 71) {
            label = I18n.get(this, "高", "High");
        } else {
            label = I18n.get(this, "中", "Medium");
        }
        return label + " · " + value;
    }

    private String wakeSensitivitySummary(int value) {
        String label;
        if (value <= 40) {
            label = I18n.get(this, "低", "Low");
        } else if (value >= 76) {
            label = I18n.get(this, "高", "High");
        } else {
            label = I18n.get(this, "中", "Medium");
        }
        return label + " · " + value;
    }

    private String audioOutputSummary() {
        return "media".equals(AppConfig.getAudioOutput(this))
                ? I18n.get(this, "媒體模式", "Media")
                : I18n.get(this, "通話模式", "Call");
    }

    private String appVersionSummary() {
        try {
            android.content.pm.PackageInfo info =
                    getPackageManager().getPackageInfo(
                            getPackageName(), 0);
            String version = info.versionName;
            return version == null || version.trim().isEmpty()
                    ? ""
                    : "v" + version.trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private void showInterruptionSensitivityDialog() {
        final int current =
                AppConfig.getInterruptionSensitivity(this);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(10), dp(20), 0);

        final TextView value = new TextView(this);
        value.setText(interruptionSummary(current));
        value.setTextSize(14);
        value.setTextColor(CrewTheme.TEXT_PRIMARY);
        value.setGravity(Gravity.CENTER);
        layout.addView(value);

        final android.widget.SeekBar seek =
                new android.widget.SeekBar(this);
        seek.setMax(100);
        seek.setProgress(current);
        layout.addView(seek);

        TextView hint = new TextView(this);
        hint.setText(I18n.get(
                this,
                "越高越容易在 Gemini 說話時插話打斷。設定於下一次通話套用。",
                "Higher values make barge-in easier while Gemini is speaking. Applies next session."));
        hint.setTextSize(11);
        hint.setTextColor(CrewTheme.TEXT_SECONDARY);
        hint.setPadding(0, dp(8), 0, 0);
        layout.addView(hint);

        seek.setOnSeekBarChangeListener(
                new android.widget.SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(
                            android.widget.SeekBar bar,
                            int progress,
                            boolean fromUser) {
                        value.setText(interruptionSummary(progress));
                    }

                    @Override public void onStartTrackingTouch(
                            android.widget.SeekBar bar) {}

                    @Override public void onStopTrackingTouch(
                            android.widget.SeekBar bar) {}
                });

        final android.app.AlertDialog dialog =
                new android.app.AlertDialog.Builder(this)
                        .setTitle(I18n.get(
                                this,
                                "插話靈敏度",
                                "Interruption Sensitivity"))
                        .setView(layout)
                        .setPositiveButton(
                                I18n.get(this, "儲存", "Save"),
                                null)
                        .setNegativeButton(
                                I18n.get(this, "取消", "Cancel"),
                                null)
                        .create();

        dialog.setOnShowListener(d -> {
            dialog.getButton(
                    android.app.AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(v -> {
                        AppConfig.setInterruptionSensitivity(
                                MainActivity.this,
                                seek.getProgress());
                        dialog.dismiss();
                        renderSettingsPage();
                    });
        });

        dialog.show();
    }

    private void showAudioOutputDialog() {
        final String current =
                AppConfig.getAudioOutput(this);
        final String[] values = {"call", "media"};
        final String[] labels = {
                I18n.get(
                        this,
                        "通話模式 · 適合語音對話與回音消除",
                        "Call mode · optimized for voice/AEC"),
                I18n.get(
                        this,
                        "媒體模式 · 跟隨媒體音量與裝置",
                        "Media mode · follows media volume/devices")
        };

        final int[] selected = {
                "media".equals(current) ? 1 : 0
        };

        new android.app.AlertDialog.Builder(this)
                .setTitle(I18n.get(
                        this,
                        "音訊輸出",
                        "Audio Output"))
                .setSingleChoiceItems(
                        labels,
                        selected[0],
                        (dialog, which) -> selected[0] = which)
                .setPositiveButton(
                        I18n.get(this, "儲存", "Save"),
                        (dialog, which) -> {
                            AppConfig.setAudioOutput(
                                    MainActivity.this,
                                    values[selected[0]]);
                            Toast.makeText(
                                    MainActivity.this,
                                    I18n.get(
                                            MainActivity.this,
                                            "音訊輸出將於下一次通話套用",
                                            "Audio output applies next session"),
                                    Toast.LENGTH_SHORT).show();
                            renderSettingsPage();
                        })
                .setNegativeButton(
                        I18n.get(this, "取消", "Cancel"),
                        null)
                .show();
    }

    private int currentFilterTab = 0; // 0: All, 1: Female, 2: Male

    private void showVoicePersonaDialog() {
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(10));
        root.setBackgroundColor(CrewTheme.BG_PRIMARY);

        TextView titleView = new TextView(this);
        titleView.setText(I18n.get(this, "語音助理音色選擇 (全 30 款)", "Select Voice Persona (30 Voices)"));
        titleView.setTextSize(16);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(CrewTheme.TEXT_PRIMARY);
        titleView.setPadding(0, 0, 0, dp(4));
        root.addView(titleView);

        TextView subtitleView = new TextView(this);
        subtitleView.setText(I18n.get(this, "點擊「試聽」可播放聲音，點擊卡片直接選用。", "Tap 'Preview' to listen, tap card to select."));
        subtitleView.setTextSize(11);
        subtitleView.setTextColor(CrewTheme.TEXT_SECONDARY);
        subtitleView.setPadding(0, 0, 0, dp(12));
        root.addView(subtitleView);

        // Filter Tabs Row
        final LinearLayout tabsRow = new LinearLayout(this);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        tabsRow.setPadding(0, 0, 0, dp(10));

        final String currentVoice = AppConfig.getVoiceName(this);
        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);

        final android.app.AlertDialog dialogRef[] = new android.app.AlertDialog[1];

        final Runnable refreshList = new Runnable() {
            @Override public void run() {
                listContainer.removeAllViews();
                for (int i = 0; i < VoiceCatalog.ALL_VOICES.length; i++) {
                    final VoiceInfo voice = VoiceCatalog.ALL_VOICES[i];
                    if (currentFilterTab == 1 && !voice.isFemale) continue;
                    if (currentFilterTab == 2 && voice.isFemale) continue;

                    final boolean isSelected = voice.name.equalsIgnoreCase(currentVoice);

                    LinearLayout itemCard = new LinearLayout(MainActivity.this);
                    itemCard.setOrientation(LinearLayout.HORIZONTAL);
                    itemCard.setGravity(Gravity.CENTER_VERTICAL);
                    itemCard.setPadding(dp(12), dp(10), dp(10), dp(10));
                    int cardBg = isSelected ? Color.parseColor("#140D9488") : CrewTheme.BG_SURFACE;
                    int borderCol = isSelected ? CrewTheme.TEAL_400 : CrewTheme.BORDER_SUBTLE;
                    itemCard.setBackground(CrewTheme.createCard(MainActivity.this, cardBg, borderCol, 12));

                    LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    cardLp.setMargins(0, 0, 0, dp(8));
                    itemCard.setLayoutParams(cardLp);

                    // Indicator
                    TextView indicator = new TextView(MainActivity.this);
                    indicator.setText(isSelected ? "●" : "○");
                    indicator.setTextSize(14);
                    indicator.setTextColor(isSelected ? CrewTheme.TEAL_400 : CrewTheme.TEXT_MUTED);
                    indicator.setPadding(0, 0, dp(10), 0);
                    itemCard.addView(indicator);

                    // Text Info
                    LinearLayout infoCol = new LinearLayout(MainActivity.this);
                    infoCol.setOrientation(LinearLayout.VERTICAL);
                    LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
                    infoCol.setLayoutParams(infoLp);

                    LinearLayout nameBadgeRow = new LinearLayout(MainActivity.this);
                    nameBadgeRow.setOrientation(LinearLayout.HORIZONTAL);
                    nameBadgeRow.setGravity(Gravity.CENTER_VERTICAL);

                    TextView nameView = new TextView(MainActivity.this);
                    nameView.setText(voice.name);
                    nameView.setTextSize(13);
                    nameView.setTypeface(Typeface.DEFAULT_BOLD);
                    nameView.setTextColor(isSelected ? CrewTheme.TEAL_300 : CrewTheme.TEXT_PRIMARY);
                    nameBadgeRow.addView(nameView);

                    infoCol.addView(nameBadgeRow);

                    TextView descView = new TextView(MainActivity.this);
                    descView.setText(I18n.get(MainActivity.this, voice.zhDesc, voice.enDesc));
                    descView.setTextSize(10);
                    descView.setTextColor(CrewTheme.TEXT_SECONDARY);
                    descView.setPadding(0, dp(2), 0, 0);
                    infoCol.addView(descView);

                    itemCard.addView(infoCol);

                    // Audition Button
                    Button previewBtn = new Button(MainActivity.this);
                    previewBtn.setText(I18n.get(MainActivity.this, "試聽", "Play"));
                    previewBtn.setTextSize(11);
                    previewBtn.setTextColor(CrewTheme.CYAN_400);
                    previewBtn.setTypeface(Typeface.DEFAULT_BOLD);
                    previewBtn.setAllCaps(false);
                    previewBtn.setBackground(CrewTheme.createCard(MainActivity.this, CrewTheme.BG_PRIMARY, CrewTheme.BORDER_SUBTLE, 8));
                    previewBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
                    previewBtn.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            playAudition(voice);
                        }
                    });

                    LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
                    itemCard.addView(previewBtn, btnLp);

                    // Click item to select
                    itemCard.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            AppConfig.setVoiceName(MainActivity.this, voice.name);
                            Toast.makeText(MainActivity.this, I18n.get(MainActivity.this, "已選用音色：" + voice.name, "Switched to " + voice.name), Toast.LENGTH_SHORT).show();
                            if (dialogRef[0] != null) dialogRef[0].dismiss();
                            recreate();
                        }
                    });

                    listContainer.addView(itemCard);
                }
            }
        };

        // Tab Buttons
        String[] tabLabels = new String[]{
            I18n.get(this, "全部 (30)", "All (30)"),
            I18n.get(this, "女性 (15)", "Female (15)"),
            I18n.get(this, "男性 (15)", "Male (15)")
        };

        final Button[] tabButtons = new Button[3];
        for (int i = 0; i < 3; i++) {
            final int tabIdx = i;
            Button tab = new Button(this);
            tab.setText(tabLabels[i]);
            tab.setTextSize(11);
            tab.setAllCaps(false);
            tabButtons[i] = tab;

            tab.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    currentFilterTab = tabIdx;
                    for (int j = 0; j < 3; j++) {
                        boolean active = (j == currentFilterTab);
                        tabButtons[j].setTextColor(active ? Color.WHITE : CrewTheme.TEXT_MUTED);
                        tabButtons[j].setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                        tabButtons[j].setBackground(CrewTheme.createCard(MainActivity.this, active ? CrewTheme.TEAL_500 : CrewTheme.BG_SURFACE, CrewTheme.BORDER_SUBTLE, 10));
                    }
                    refreshList.run();
                }
            });

            LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(0, dp(34), 1.0f);
            if (i > 0) tabLp.setMargins(dp(6), 0, 0, 0);
            tabsRow.addView(tab, tabLp);
        }

        // Initialize Tab Styles
        for (int j = 0; j < 3; j++) {
            boolean active = (j == currentFilterTab);
            tabButtons[j].setTextColor(active ? Color.WHITE : CrewTheme.TEXT_MUTED);
            tabButtons[j].setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tabButtons[j].setBackground(CrewTheme.createCard(this, active ? CrewTheme.TEAL_500 : CrewTheme.BG_SURFACE, CrewTheme.BORDER_SUBTLE, 10));
        }

        root.addView(tabsRow);

        ScrollView listScroll = new ScrollView(this);
        listScroll.setFillViewport(true);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(340));
        listScroll.setLayoutParams(scrollLp);
        listScroll.addView(listContainer);
        root.addView(listScroll);

        refreshList.run();

        builder.setView(root);
        builder.setNegativeButton(I18n.get(this, "關閉", "Close"), new android.content.DialogInterface.OnClickListener() {
            @Override public void onClick(android.content.DialogInterface dialog, int which) {
                GeminiVoicePreviewClient.stop();
            }
        });

        android.app.AlertDialog dialog = builder.create();
        dialogRef[0] = dialog;
        dialog.show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 742 && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final Uri workspaceUri = data.getData();
            Toast.makeText(
                    this,
                    I18n.get(this, "正在建立簡報資料索引…", "Indexing presentation sources..."),
                    Toast.LENGTH_SHORT).show();
            new Thread(new Runnable() {
                @Override public void run() {
                    final org.json.JSONObject res =
                            DeckWorkspaceRepository.importWorkspaceTree(
                                    MainActivity.this,
                                    workspaceUri);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (isFinishing()) return;
                            if (res.optBoolean("success", false)) {
                                Toast.makeText(
                                        MainActivity.this,
                                        I18n.get(
                                                MainActivity.this,
                                                "已索引 " + res.optInt("files", 0) + " 個檔案，開始規劃簡報",
                                                "Indexed " + res.optInt("files", 0) + " files. Starting deck planning."),
                                        Toast.LENGTH_LONG).show();
                                startWorkspaceDeckCreation(
                                        res.optString("workspaceId"));
                            } else {
                                Toast.makeText(
                                        MainActivity.this,
                                        "❌ " + res.optString("error"),
                                        Toast.LENGTH_LONG).show();
                                if (activeTab == 1) renderDecksPage();
                            }
                        }
                    });
                }
            }, "crew-deck-workspace-index").start();
            return;
        }

        if (requestCode == 741 && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Toast.makeText(this, I18n.get(this, "正在匯入 Deck…", "Importing Deck..."), Toast.LENGTH_SHORT).show();
            org.json.JSONObject res = DeckRepository.importDeckTree(this, data.getData());
            if (res.optBoolean("success", false)) {
                Toast.makeText(this, res.optString("message"), Toast.LENGTH_LONG).show();
                if (activeTab == 1) renderDecksPage();
            } else {
                Toast.makeText(this, "❌ " + res.optString("error"), Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        GeminiVoicePreviewClient.stop();
    }

    private void refreshServiceStatus() {
        if (statusDot == null
                || statusText == null
                || statusDetail == null
                || statusCard == null
                || activeTab != 0) {
            return;
        }

        boolean coreReady = isCoreAssistantReady();
        String runtime = NativeLiveService.getRuntimeState();
        boolean agentWorking = NativeLiveService.hasActiveAgentTask();
        boolean speaking = NativeLiveService.isAiSpeaking();
        boolean live = NativeLiveService.isActive();
        boolean wakeAttention =
                AppConfig.isAlwaysOnEnabled(this)
                        && !isWakeCapabilityReady();

        if (homeOrb != null) {
            homeOrb.setAgentWorking(false);
            homeOrb.setAgentNeedsAttention(false);

            if (!coreReady) {
                homeOrb.setNativeVoiceState(3);
            } else if (agentWorking) {
                homeOrb.setNativeVoiceState(1);
                homeOrb.setAgentWorking(true);
            } else if (speaking) {
                homeOrb.setNativeVoiceState(2);
            } else if (live) {
                homeOrb.setNativeVoiceState(1);
            } else if (wakeAttention) {
                homeOrb.setNativeVoiceState(0);
                homeOrb.setAgentNeedsAttention(true);
            } else {
                homeOrb.setNativeVoiceState(0);
            }
        }

        if (!coreReady) {
            statusDot.setTextColor(CrewTheme.AMBER_400);
            statusText.setText(I18n.get(
                    this,
                    "需要完成核心設定",
                    "Core setup required"));
            statusText.setTextColor(CrewTheme.AMBER_400);
            statusDetail.setText(firstCoreReadinessIssue());
            statusCard.setBackground(CrewTheme.createCard(
                    this,
                    Color.parseColor("#1A78350F"),
                    Color.parseColor("#4DF59E0B"),
                    18));
            return;
        }

        statusDot.setTextColor(CrewTheme.EMERALD_400);
        statusText.setTextColor(CrewTheme.TEXT_PRIMARY);

        if (agentWorking) {
            statusText.setText(I18n.get(this, "正在執行任務", "Working on a task"));
            statusDetail.setText(I18n.get(
                    this,
                    "詳細步驟只保留在 Agent Inspector",
                    "Detailed steps stay in Agent Inspector"));
        } else if (speaking) {
            statusText.setText(I18n.get(this, "Gemini 正在回覆", "Gemini is speaking"));
            statusDetail.setText(I18n.get(
                    this,
                    "可以直接插話打斷",
                    "You can interrupt naturally"));
        } else if (live) {
            statusText.setText(I18n.get(this, "正在聆聽", "Listening"));
            statusDetail.setText(I18n.get(
                    this,
                    "直接說出你要做的事",
                    "Say what you want to do"));
        } else if (wakeAttention) {
            statusDot.setTextColor(CrewTheme.AMBER_400);
            statusText.setTextColor(CrewTheme.AMBER_400);
            statusText.setText(I18n.get(
                    this,
                    "助理可用 · 喚醒詞需要處理",
                    "Assistant ready · Wake needs attention"));
            statusDetail.setText(wakeCapabilityDetail());
            statusCard.setBackground(CrewTheme.createCard(
                    this,
                    Color.parseColor("#1A78350F"),
                    Color.parseColor("#4DF59E0B"),
                    18));
            return;
        } else if (AppConfig.isAlwaysOnEnabled(this)
                && "IDLE_LISTENING".equals(runtime)) {
            statusText.setText(I18n.get(
                    this,
                    "助理正在待命",
                    "Assistant is standing by"));
            statusDetail.setText(
                    "說「" + AppConfig.getWakePhrase(this) + "」"
                            + I18n.get(this, "即可開始", " to start"));
        } else {
            statusText.setText(I18n.get(this, "準備就緒", "Ready"));

            boolean phoneControl = CrewAccessibilityService.isServiceRunning();
            boolean overlay = hasOverlayPermission();

            if (phoneControl && overlay) {
                statusDetail.setText(I18n.get(
                        this,
                        "語音與手機操作均可使用",
                        "Voice and phone actions are ready"));
            } else if (!phoneControl && !overlay) {
                statusDetail.setText(I18n.get(
                        this,
                        "語音已可用 · 手機操作與懸浮球尚未啟用",
                        "Voice ready · Phone actions and bubble are optional"));
            } else if (!phoneControl) {
                statusDetail.setText(I18n.get(
                        this,
                        "語音已可用 · 手機操作尚未啟用",
                        "Voice ready · Phone actions are optional"));
            } else {
                statusDetail.setText(I18n.get(
                        this,
                        "語音與手機操作可用 · 懸浮球尚未啟用",
                        "Voice and phone actions ready · Bubble is optional"));
            }
        }

        statusCard.setBackground(CrewTheme.createCard(
                this,
                Color.parseColor("#111F2937"),
                Color.parseColor("#334155"),
                18));
    }
}
