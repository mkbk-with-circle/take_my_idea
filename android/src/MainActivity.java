package net.thoughttodo.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    // Minimalist Ins Palette (Alabaster / Cream / Stone / Espresso / Morandi Earth)
    private static final int CANVAS = 0xfffaf8f5;
    private static final int CARD = 0xffffffff;
    private static final int CARD_DONE = 0xfff6f4f0;
    private static final int STONE = 0xfff2efea;
    private static final int STONE_DISABLED = 0xffe9e4dc;
    private static final int HAIRLINE = 0xffebe6df;
    private static final int RING_CHECK = 0xffc9c2b8;
    private static final int INK = 0xff1c1b1a;
    private static final int INK_SECONDARY = 0xff7a736a;
    private static final int INK_MUTED = 0xffa69f96;
    private static final int REC_ACTIVE = 0xffc85a4b;
    private static final int REC_HALO = 0xfff8e7e4;
    private static final int TAG_Q_BG = 0xfff5ece7;
    private static final int TAG_Q_INK = 0xff8f5a42;
    private static final int TAG_I_BG = 0xffeef2ec;
    private static final int TAG_I_INK = 0xff566b54;
    private static final int WARN_BG = 0xfffbf5ee;
    private static final int WARN_BORDER = 0xffeadac7;
    private static final int WARN_INK = 0xff9a6b3f;
    private static final int DANGER_INK = 0xffb24c3e;

    private static final String VOICE_HINT = "轻点录音，本机离线转写";
    private static final int MIC_PERMISSION = 41;
    private static final int EXPORT_TRANSCRIPT = 42;
    private static final int EXPORT_AMBIENT = 43;
    private static final int MIC_PERMISSION_AMBIENT = 44;
    private static final int PICK_CALL_REC_DIR = 45;
    private static final int IMPORT_AUDIO_FILE = 46;
    private static final int PHONE_STATE_PERMISSION = 47;
    private static final int REQUEST_MEDIA_PROJECTION = 48;
    private static final int BLUETOOTH_PERMISSION = 49;
    private static final int MAX_DRAFT = 4000;
    private static final int TAB_CAPTURE = 0;
    private static final int TAB_AMBIENT = 1;
    private static final int TAB_LIST = 2;
    private static final int AMBIENT_SUB_LIVE = 0;
    private static final int AMBIENT_SUB_NOTES = 1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final Runnable polling = this::checkLatest;
    private final Runnable voiceRefresh = this::refreshVoice;
    private final Runnable pendingSyncRefresh = () -> syncLatest(true);
    private final Runnable pendingNotesRefresh = () -> syncNotes(true);

    private SharedPreferences saved;
    private LocalTodoStore localStore;

    // Navigation & shared header
    private TextView dateCaption;
    private Button tabCapture, tabAmbient, tabList;
    private ScrollView capturePage, ambientPage, todoPage;
    private int activeTab = TAB_CAPTURE;

    // Ambient real-time transcription & separate organized notes tab views
    private Button ambientSubLiveBtn, ambientSubNotesBtn;
    private LinearLayout ambientLivePane, ambientNotesPane;
    private Button ambientToggleBtn, ambientInternalBtn, ambientBtMicBtn, ambientExcludeNeteaseBtn, ambientDayBtn, ambientExportBtn, ambientNewSegBtn;
    private Button callRecFolderBtn, callAutoNoteBtn, callRecImportFileBtn;
    private TextView ambientStatus, callRecStatusView, ambientFileMeta, ambientLivePartialView;
    private LinearLayout ambientSessionsContainer;
    private TextView notesMetaView;
    private Button notesRefreshBtn;
    private LinearLayout pendingNotesSection, pendingNotesContainer, notesCardsContainer;
    private int ambientSubTab = AMBIENT_SUB_LIVE;
    private String selectedAmbientDay = "ALL";
    private long lastRenderedAmbientVersion = -1;
    private long lastRenderedSessionsDigest = -1;
    private long lastRenderedNotesDigest = -1;
    private final java.util.Set<Long> expandedSessionIds = new java.util.HashSet<>();
    private final java.util.Set<Long> expandedNoteIds = new java.util.HashSet<>();
    private final java.util.Map<Long, Integer> sessionScrollProgress = new java.util.HashMap<>();
    private final java.util.Map<Long, Integer> noteScrollProgress = new java.util.HashMap<>();
    private final java.util.Map<Long, String> unsavedSessionDrafts = new java.util.HashMap<>();
    private long activeEditingSessionId = -1L;
    private boolean syncingNotes, sendingNote, pendingAmbientStartAfterBt, pendingLiveAttachProjection;

    // Capture tab views
    private FrameLayout micHalo;
    private EditText draft;
    private Button send, transcriptButton, jumpListButton;
    private ImageButton mic;
    private TextView micCaption, voiceStatus, sendStatus, draftCount;

    // Todo list tab views
    private TextView listMetaView;
    private Button refreshButton, addItemButton;
    private EditText searchInput;
    private Button statusAllBtn, statusOpenBtn, statusDoneBtn;
    private Button kindAllBtn, kindQuestionBtn, kindIdeaBtn;
    private LinearLayout pendingSection, pendingListContainer, todoCardsContainer;

    // Local filters
    private int filterResolved = -1; // -1 = all, 0 = open, 1 = done
    private String filterKind = "";  // "" = all, "question", "idea"
    private String filterQuery = "";

    // Runtime state
    private File latestVoice;
    private boolean listening, ending, sending, visible, checking, stopPressed, syncing;
    private long voiceLaunchDeadline;
    private String lastSyncNotice = "";

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        saved = getSharedPreferences("thought_todo", MODE_PRIVATE);
        ensureEndpoint();
        localStore = LocalTodoStore.getInstance(this);
        getWindow().setStatusBarColor(CANVAS);
        getWindow().setNavigationBarColor(CANVAS);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        buildShell();
    }

    private void ensureEndpoint() {
        if (!AppConfig.DEFAULT_ORIGIN.isEmpty() && !AppConfig.DEFAULT_API_KEY.isEmpty()) {
            saved.edit()
                    .putString("origin", AppConfig.DEFAULT_ORIGIN)
                    .putString("token", AppConfig.DEFAULT_API_KEY)
                    .apply();
        }
    }

    private String endpointOrigin() {
        String value = saved.getString("origin", AppConfig.DEFAULT_ORIGIN);
        return value.isEmpty() ? AppConfig.DEFAULT_ORIGIN : value;
    }

    private String endpointToken() {
        String value = saved.getString("token", AppConfig.DEFAULT_API_KEY);
        return value.isEmpty() ? AppConfig.DEFAULT_API_KEY : value;
    }

    private void buildShell() {
        LinearLayout root = column();
        root.setBackgroundColor(CANVAS);
        root.setFocusableInTouchMode(true);

        int maxWidth = Math.min(dp(540), getResources().getDisplayMetrics().widthPixels);

        // Minimalist Editorial Header + Segmented Pill Switcher
        FrameLayout topHost = new FrameLayout(this);
        LinearLayout topFrame = column();
        topFrame.setPadding(dp(22), dp(16), dp(22), dp(10));
        topHost.addView(topFrame, new FrameLayout.LayoutParams(maxWidth, -2, Gravity.CENTER_HORIZONTAL));
        root.addView(topHost, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView mark = label("✓", 14, INK);
        mark.setGravity(Gravity.CENTER);
        mark.setTypeface(null, Typeface.BOLD);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        mark.setBackground(surface(STONE, 10, 0));
        header.addView(mark, new LinearLayout.LayoutParams(dp(28), dp(28)));

        TextView brand = label("随手待办", 17, INK);
        brand.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        brand.setLetterSpacing(0.05f);
        LinearLayout.LayoutParams brandLayout = new LinearLayout.LayoutParams(0, -2, 1);
        brandLayout.setMarginStart(dp(10));
        header.addView(brand, brandLayout);

        dateCaption = label(formatTodayHeader(), 12, INK_MUTED);
        dateCaption.setLetterSpacing(0.04f);
        header.addView(dateCaption, new LinearLayout.LayoutParams(-2, -2));
        topFrame.addView(header);

        // Soft stone capsule segmented tabs
        LinearLayout tabs = new LinearLayout(this);
        tabs.setBackground(surface(STONE, 20, 0));
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabCapture = tabButton("记录");
        tabAmbient = tabButton("听写");
        tabList = tabButton("待办");
        tabCapture.setOnClickListener(v -> switchTab(TAB_CAPTURE));
        tabAmbient.setOnClickListener(v -> switchTab(TAB_AMBIENT));
        tabList.setOnClickListener(v -> switchTab(TAB_LIST));
        tabs.addView(tabCapture, new LinearLayout.LayoutParams(0, dp(36), 1));
        tabs.addView(tabAmbient, new LinearLayout.LayoutParams(0, dp(36), 1));
        tabs.addView(tabList, new LinearLayout.LayoutParams(0, dp(36), 1));
        add(topFrame, tabs, -2, 16);

        // Swappable content area
        FrameLayout pages = new FrameLayout(this);
        root.addView(pages, new LinearLayout.LayoutParams(-1, 0, 1));

        capturePage = buildCapturePage(maxWidth);
        ambientPage = buildAmbientPage(maxWidth);
        todoPage = buildTodoPage(maxWidth);
        pages.addView(capturePage, new FrameLayout.LayoutParams(-1, -1));
        pages.addView(ambientPage, new FrameLayout.LayoutParams(-1, -1));
        pages.addView(todoPage, new FrameLayout.LayoutParams(-1, -1));

        setContentView(root);
        selectedAmbientDay = VoiceFiles.todayDateKey();
        int initialTab = getIntent() != null ? getIntent().getIntExtra("open_tab", TAB_CAPTURE) : TAB_CAPTURE;
        switchTab(initialTab == TAB_AMBIENT || initialTab == TAB_LIST ? initialTab : TAB_CAPTURE);
        renderLocalTodoList();
        renderAmbientTranscript(true);
        renderNotesList();
        updateControls();
        CallWatchService.startIfEnabled(this);
        CallTranscribeJobService.schedulePeriodic(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null) {
            int target = intent.getIntExtra("open_tab", -1);
            if (target == TAB_CAPTURE || target == TAB_AMBIENT || target == TAB_LIST) {
                switchTab(target);
            }
        }
    }

    private ScrollView buildCapturePage(int maxWidth) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(CANVAS);
        scroll.setVerticalScrollBarEnabled(false);

        FrameLayout canvas = new FrameLayout(this);
        scroll.addView(canvas);
        LinearLayout frame = column();
        frame.setPadding(dp(22), dp(8), dp(22), dp(32));
        canvas.addView(frame, new FrameLayout.LayoutParams(maxWidth, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        // Clean pure-white voice capture card
        LinearLayout recording = column();
        recording.setGravity(Gravity.CENTER_HORIZONTAL);
        recording.setBackground(surface(CARD, 24, HAIRLINE));
        recording.setPadding(dp(20), dp(26), dp(20), dp(22));
        add(frame, recording, -2, 4);

        micHalo = new FrameLayout(this);
        micHalo.setBackground(surface(STONE, 45, 0));
        micHalo.setPadding(dp(8), dp(8), dp(8), dp(8));

        mic = new ImageButton(this);
        mic.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        mic.setPadding(dp(21), dp(21), dp(21), dp(21));
        mic.setOnClickListener(view -> toggleVoice());
        micHalo.addView(mic, new FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER));
        recording.addView(micHalo, new LinearLayout.LayoutParams(dp(88), dp(88)));

        micCaption = label("", 15, INK);
        micCaption.setGravity(Gravity.CENTER);
        micCaption.setLetterSpacing(0.03f);
        micCaption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        micCaption.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        add(recording, micCaption, -2, 14);

        voiceStatus = label(VOICE_HINT, 12, INK_MUTED);
        voiceStatus.setGravity(Gravity.CENTER);
        voiceStatus.setMaxLines(3);
        voiceStatus.setEllipsize(TextUtils.TruncateAt.END);
        voiceStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(recording, voiceStatus, -2, 5);

        transcriptButton = pillButton("查看最近转写", false);
        transcriptButton.setVisibility(View.GONE);
        transcriptButton.setOnClickListener(view -> showTranscript());
        LinearLayout.LayoutParams transParams = new LinearLayout.LayoutParams(-2, -2);
        transParams.topMargin = dp(12);
        recording.addView(transcriptButton, transParams);

        // Airy pure-white journal draft card
        LinearLayout draftCard = column();
        draftCard.setBackground(surface(CARD, 22, HAIRLINE));
        draftCard.setPadding(dp(18), dp(16), dp(18), dp(14));
        add(frame, draftCard, -2, 14);

        LinearLayout draftHead = new LinearLayout(this);
        draftHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView draftLabel = label("随手记", 13, INK_SECONDARY);
        draftLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        draftLabel.setLetterSpacing(0.04f);
        draftHead.addView(draftLabel, new LinearLayout.LayoutParams(0, -2, 1));
        draftCount = label("", 11, INK_MUTED);
        draftCount.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        draftHead.addView(draftCount, new LinearLayout.LayoutParams(-2, -2));
        draftCard.addView(draftHead);

        draft = new EditText(this);
        draft.setId(View.generateViewId());
        draftLabel.setLabelFor(draft.getId());
        draft.setGravity(Gravity.TOP | Gravity.START);
        draft.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        draft.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        draft.setTextSize(15.5f);
        draft.setLineSpacing(dp(5), 1.0f);
        draft.setTextColor(INK);
        draft.setHintTextColor(INK_MUTED);
        draft.setHint("写下一个想法，或一个想弄清的问题…");
        draft.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_DRAFT)});
        draft.setPadding(0, dp(10), 0, dp(4));
        draft.setBackgroundColor(Color.TRANSPARENT);
        draft.setMinLines(4);
        draft.setMaxLines(8);
        draft.setText(saved.getString("draft", ""));
        add(draftCard, draft, -2, 2);

        send = primaryButton("确认发送");
        add(frame, send, -2, 16);
        send.setOnClickListener(view -> sendDraft());

        sendStatus = label("", 13, INK_SECONDARY);
        sendStatus.setGravity(Gravity.CENTER);
        if (!saved.getString("request", "").isEmpty()) {
            sendStatus.setText(pendingDraftMatches(draft.getText().toString().trim())
                    ? "上次记录尚未发出，可点击重试。"
                    : "上次记录仍在整理中，可在待办中查看。");
        }
        sendStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(frame, sendStatus, -2, 10);

        jumpListButton = outlineButton("前往待办清单 →");
        jumpListButton.setVisibility(View.GONE);
        jumpListButton.setOnClickListener(v -> switchTab(TAB_LIST));
        add(frame, jumpListButton, -2, 10);

        draft.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                saved.edit().putString("draft", s.toString()).apply();
                updateControls();
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        return scroll;
    }

    private ScrollView buildAmbientPage(int maxWidth) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(CANVAS);
        scroll.setVerticalScrollBarEnabled(false);

        FrameLayout canvas = new FrameLayout(this);
        scroll.addView(canvas);
        LinearLayout frame = column();
        frame.setPadding(dp(22), dp(6), dp(22), dp(32));
        canvas.addView(frame, new FrameLayout.LayoutParams(maxWidth, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        // Sub-switcher: Live Transcription vs Organized Notes (completely separate from Todo List)
        LinearLayout subRow = new LinearLayout(this);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        ambientSubLiveBtn = chipButton("实时转写");
        ambientSubNotesBtn = chipButton("整理纪要");
        ambientSubLiveBtn.setOnClickListener(v -> switchAmbientSub(AMBIENT_SUB_LIVE));
        ambientSubNotesBtn.setOnClickListener(v -> switchAmbientSub(AMBIENT_SUB_NOTES));
        addChip(subRow, ambientSubLiveBtn, false);
        addChip(subRow, ambientSubNotesBtn, true);
        add(frame, subRow, -2, 2);

        // --- Sub-pane 1: Real-time ambient voice transcription ---
        ambientLivePane = column();
        add(frame, ambientLivePane, -2, 10);

        LinearLayout controlCard = column();
        controlCard.setBackground(surface(CARD, 24, HAIRLINE));
        controlCard.setPadding(dp(20), dp(20), dp(20), dp(18));
        ambientLivePane.addView(controlCard);

        TextView heading = label("常驻实时听写", 16, INK);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setLetterSpacing(0.03f);
        controlCard.addView(heading);

        TextView subtitle = label("开启后无弹窗静默常驻，不打断蓝牙耳机听歌或正常使用；来电与微信通话挂断自动转写；仅需录制手机视频/网课原声时再点「手机内录」。", 12.5f, INK_MUTED);
        subtitle.setLineSpacing(dp(3), 1.0f);
        add(controlCard, subtitle, -2, 6);

        LinearLayout routeRow = new LinearLayout(this);
        routeRow.setGravity(Gravity.CENTER_VERTICAL);
        ambientInternalBtn = chipButton("内录：按需");
        ambientInternalBtn.setOnClickListener(v -> toggleInternalAudioCapture());
        ambientBtMicBtn = chipButton("蓝牙保音乐");
        ambientBtMicBtn.setOnClickListener(v -> toggleBtMicPreference());
        ambientExcludeNeteaseBtn = chipButton("屏蔽网易云");
        ambientExcludeNeteaseBtn.setOnClickListener(v -> toggleExcludeNeteaseMusic());
        addChip(routeRow, ambientInternalBtn, false);
        addChip(routeRow, ambientBtMicBtn, true);
        addChip(routeRow, ambientExcludeNeteaseBtn, true);
        add(controlCard, routeRow, -2, 10);
        updateAudioRouteChips();

        ambientToggleBtn = primaryButton("开启常驻听写");
        ambientToggleBtn.setOnClickListener(v -> toggleAmbientVoice());
        add(controlCard, ambientToggleBtn, -2, 14);

        ambientStatus = label("当前未开启", 12.5f, INK_SECONDARY);
        ambientStatus.setGravity(Gravity.CENTER);
        add(controlCard, ambientStatus, -2, 9);

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        ambientDayBtn = pillButton("今日", false);
        ambientDayBtn.setOnClickListener(v -> pickAmbientDay());
        ambientExportBtn = pillButton("导出 TXT", false);
        ambientExportBtn.setOnClickListener(v -> exportAmbientDay());
        ambientNewSegBtn = pillButton("+ 新分段", false);
        ambientNewSegBtn.setOnClickListener(v -> startNewAmbientSegment());

        actions.addView(ambientDayBtn, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams expParams = new LinearLayout.LayoutParams(-2, -2);
        expParams.setMarginStart(dp(8));
        actions.addView(ambientExportBtn, expParams);
        View spacer = new View(this);
        actions.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
        LinearLayout.LayoutParams newSegParams = new LinearLayout.LayoutParams(-2, -2);
        newSegParams.setMarginStart(dp(8));
        actions.addView(ambientNewSegBtn, newSegParams);
        add(controlCard, actions, -2, 14);

        // Dual-party call recording integration card (auto-triggered on incoming/outgoing phone & WeChat calls)
        LinearLayout callCard = column();
        callCard.setBackground(surface(STONE, 18, HAIRLINE));
        callCard.setPadding(dp(16), dp(13), dp(16), dp(13));
        add(ambientLivePane, callCard, -2, 12);

        TextView callTitle = label("来电 / 微信通话自动录音转写", 13, INK);
        callTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        callCard.addView(callTitle);

        callRecStatusView = label("", 12, INK_SECONDARY);
        callRecStatusView.setLineSpacing(dp(3), 1.0f);
        add(callCard, callRecStatusView, -2, 4);

        LinearLayout callActions = new LinearLayout(this);
        callActions.setGravity(Gravity.CENTER_VERTICAL);
        callRecFolderBtn = pillButton("开启自动触发", true);
        callRecFolderBtn.setOnClickListener(v -> handleCallFolderButton());
        callRecFolderBtn.setOnLongClickListener(v -> { promptAuthorizeCallFolder(); return true; });
        callAutoNoteBtn = pillButton("自动纪要：开", false);
        callAutoNoteBtn.setOnClickListener(v -> toggleCallAutoOrganize());
        callRecImportFileBtn = pillButton("导入", false);
        callRecImportFileBtn.setOnClickListener(v -> pickAudioFileToTranscribe());

        callActions.addView(callRecFolderBtn, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams autoLp = new LinearLayout.LayoutParams(-2, -2);
        autoLp.setMarginStart(dp(7));
        callActions.addView(callAutoNoteBtn, autoLp);
        View callSp = new View(this);
        callActions.addView(callSp, new LinearLayout.LayoutParams(0, 1, 1));
        LinearLayout.LayoutParams impLp = new LinearLayout.LayoutParams(-2, -2);
        impLp.setMarginStart(dp(7));
        callActions.addView(callRecImportFileBtn, impLp);
        add(callCard, callActions, -2, 10);

        // Live transcript stream card (per-session collapsible cards)
        LinearLayout logCard = column();
        logCard.setBackground(surface(CARD, 22, HAIRLINE));
        logCard.setPadding(dp(16), dp(16), dp(16), dp(16));
        add(ambientLivePane, logCard, -2, 14);

        LinearLayout logHead = new LinearLayout(this);
        logHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView logTitle = label("分段文字记录", 13, INK_SECONDARY);
        logTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        logHead.addView(logTitle, new LinearLayout.LayoutParams(0, -2, 1));
        ambientFileMeta = label("", 11.5f, INK_MUTED);
        logHead.addView(ambientFileMeta, new LinearLayout.LayoutParams(-2, -2));
        logCard.addView(logHead);

        // Live interim text box (updates ~every second while speaking!)
        ambientLivePartialView = label("", 14.5f, REC_ACTIVE);
        ambientLivePartialView.setBackground(surface(REC_HALO, 12, 0));
        ambientLivePartialView.setPadding(dp(12), dp(9), dp(12), dp(9));
        ambientLivePartialView.setLineSpacing(dp(4), 1.0f);
        ambientLivePartialView.setVisibility(View.GONE);
        add(logCard, ambientLivePartialView, -2, 10);

        ambientSessionsContainer = column();
        add(logCard, ambientSessionsContainer, -2, 10);

        // --- Sub-pane 2: Separate Organized Transcript Notes (NOT Todo List) ---
        ambientNotesPane = column();
        ambientNotesPane.setVisibility(View.GONE);
        add(frame, ambientNotesPane, -2, 10);

        LinearLayout notesBar = new LinearLayout(this);
        notesBar.setGravity(Gravity.CENTER_VERTICAL);
        notesMetaView = label("听写整理纪要", 13, INK_SECONDARY);
        notesBar.addView(notesMetaView, new LinearLayout.LayoutParams(0, -2, 1));
        notesRefreshBtn = pillButton("刷新", false);
        notesRefreshBtn.setOnClickListener(v -> syncNotes(false));
        notesBar.addView(notesRefreshBtn, new LinearLayout.LayoutParams(-2, -2));
        ambientNotesPane.addView(notesBar);

        pendingNotesSection = column();
        pendingNotesSection.setBackground(surface(WARN_BG, 18, WARN_BORDER));
        pendingNotesSection.setPadding(dp(15), dp(13), dp(15), dp(13));
        pendingNotesSection.setVisibility(View.GONE);
        TextView pendingNotesHeading = label("纪要整理中", 13, WARN_INK);
        pendingNotesHeading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pendingNotesSection.addView(pendingNotesHeading);
        pendingNotesContainer = column();
        add(pendingNotesSection, pendingNotesContainer, -2, 8);
        add(ambientNotesPane, pendingNotesSection, -2, 12);

        notesCardsContainer = column();
        add(ambientNotesPane, notesCardsContainer, -2, 12);

        return scroll;
    }

    private void switchAmbientSub(int sub) {
        ambientSubTab = sub;
        if (ambientLivePane != null) ambientLivePane.setVisibility(sub == AMBIENT_SUB_LIVE ? View.VISIBLE : View.GONE);
        if (ambientNotesPane != null) ambientNotesPane.setVisibility(sub == AMBIENT_SUB_NOTES ? View.VISIBLE : View.GONE);
        styleChip(ambientSubLiveBtn, sub == AMBIENT_SUB_LIVE);
        styleChip(ambientSubNotesBtn, sub == AMBIENT_SUB_NOTES);
        if (sub == AMBIENT_SUB_NOTES) {
            renderNotesList();
            syncNotes(true);
        } else {
            main.removeCallbacks(pendingNotesRefresh);
            renderAmbientTranscript(true);
            triggerQuietCallScan();
        }
    }

    private void triggerQuietCallScan() {
        if (!CallRecordingScanner.hasAuthorizedFolder(this) || VoiceRecordingService.IMPORTING_CALL.get()) return;
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> {
            if (VoiceRecordingService.scanAndTranscribeNewCalls(appCtx) > 0) {
                main.post(() -> {
                    if (!isDestroyed()) renderAmbientTranscript(true);
                });
            }
        }, "tab-call-scan").start();
    }

    private ScrollView buildTodoPage(int maxWidth) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(CANVAS);
        scroll.setVerticalScrollBarEnabled(false);

        FrameLayout canvas = new FrameLayout(this);
        scroll.addView(canvas);
        LinearLayout frame = column();
        frame.setPadding(dp(22), dp(6), dp(22), dp(32));
        canvas.addView(frame, new FrameLayout.LayoutParams(maxWidth, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        // Editorial summary & minimal action buttons
        LinearLayout topBar = new LinearLayout(this);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        listMetaView = label("", 13, INK_SECONDARY);
        listMetaView.setMaxLines(2);
        topBar.addView(listMetaView, new LinearLayout.LayoutParams(0, -2, 1));

        refreshButton = pillButton("刷新", false);
        refreshButton.setOnClickListener(v -> syncLatest(false));
        LinearLayout.LayoutParams refParams = new LinearLayout.LayoutParams(-2, -2);
        refParams.setMarginStart(dp(6));
        topBar.addView(refreshButton, refParams);

        addItemButton = pillButton("+ 新建", true);
        addItemButton.setOnClickListener(v -> openCreateItemDialog());
        LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(-2, -2);
        addParams.setMarginStart(dp(6));
        topBar.addView(addItemButton, addParams);
        add(frame, topBar, -2, 4);

        // Minimalist search capsule
        searchInput = new EditText(this);
        searchInput.setSingleLine(true);
        searchInput.setHint("搜索待办…");
        searchInput.setTextSize(14);
        searchInput.setTextColor(INK);
        searchInput.setHintTextColor(INK_MUTED);
        searchInput.setBackground(surface(CARD, 22, HAIRLINE));
        searchInput.setPadding(dp(16), dp(11), dp(16), dp(11));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                filterQuery = s.toString();
                renderLocalTodoList();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        add(frame, searchInput, -2, 12);

        // Minimalist chip rows
        LinearLayout statusChips = new LinearLayout(this);
        statusAllBtn = chipButton("全部");
        statusOpenBtn = chipButton("未完成");
        statusDoneBtn = chipButton("已完成");
        statusAllBtn.setOnClickListener(v -> { filterResolved = -1; renderLocalTodoList(); });
        statusOpenBtn.setOnClickListener(v -> { filterResolved = 0; renderLocalTodoList(); });
        statusDoneBtn.setOnClickListener(v -> { filterResolved = 1; renderLocalTodoList(); });
        addChip(statusChips, statusAllBtn, false);
        addChip(statusChips, statusOpenBtn, true);
        addChip(statusChips, statusDoneBtn, true);
        add(frame, statusChips, -2, 10);

        LinearLayout kindChips = new LinearLayout(this);
        kindAllBtn = chipButton("全部类型");
        kindQuestionBtn = chipButton("问题");
        kindIdeaBtn = chipButton("想法");
        kindAllBtn.setOnClickListener(v -> { filterKind = ""; renderLocalTodoList(); });
        kindQuestionBtn.setOnClickListener(v -> { filterKind = "question"; renderLocalTodoList(); });
        kindIdeaBtn.setOnClickListener(v -> { filterKind = "idea"; renderLocalTodoList(); });
        addChip(kindChips, kindAllBtn, false);
        addChip(kindChips, kindQuestionBtn, true);
        addChip(kindChips, kindIdeaBtn, true);
        add(frame, kindChips, -2, 7);

        // Pending / failed captures banner
        pendingSection = column();
        pendingSection.setBackground(surface(WARN_BG, 18, WARN_BORDER));
        pendingSection.setPadding(dp(15), dp(13), dp(15), dp(13));
        pendingSection.setVisibility(View.GONE);
        TextView pendingHeading = label("待整理", 13, WARN_INK);
        pendingHeading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pendingHeading.setLetterSpacing(0.04f);
        pendingSection.addView(pendingHeading);
        pendingListContainer = column();
        add(pendingSection, pendingListContainer, -2, 8);
        add(frame, pendingSection, -2, 14);

        // Todo cards container
        todoCardsContainer = column();
        add(frame, todoCardsContainer, -2, 14);

        return scroll;
    }

    private void switchTab(int tab) {
        activeTab = tab;
        capturePage.setVisibility(tab == TAB_CAPTURE ? View.VISIBLE : View.GONE);
        ambientPage.setVisibility(tab == TAB_AMBIENT ? View.VISIBLE : View.GONE);
        todoPage.setVisibility(tab == TAB_LIST ? View.VISIBLE : View.GONE);
        if (tab == TAB_LIST) {
            hideKeyboard();
            jumpListButton.setVisibility(View.GONE);
            main.removeCallbacks(pendingNotesRefresh);
            renderLocalTodoList();
            syncLatest(true);
        } else if (tab == TAB_AMBIENT) {
            hideKeyboard();
            main.removeCallbacks(pendingSyncRefresh);
            switchAmbientSub(ambientSubTab);
        } else {
            main.removeCallbacks(pendingSyncRefresh);
            main.removeCallbacks(pendingNotesRefresh);
        }
        updateTabStyles();
    }

    private void updateTabStyles() {
        LocalTodoStore.Counts counts = localStore.counts();
        boolean ambientOn = VoiceRecordingService.active && VoiceRecordingService.ambientMode;
        tabCapture.setText("记录");
        tabAmbient.setText(ambientOn ? "听写 · 开" : "听写");
        tabList.setText(counts.open > 0 ? "待办 · " + counts.open : "待办");
        styleTabButton(tabCapture, activeTab == TAB_CAPTURE);
        styleTabButton(tabAmbient, activeTab == TAB_AMBIENT);
        styleTabButton(tabList, activeTab == TAB_LIST);
    }

    private void styleTabButton(Button btn, boolean selected) {
        btn.setBackground(selected ? surface(CARD, 16, HAIRLINE) : null);
        btn.setTextColor(selected ? INK : INK_SECONDARY);
        btn.setTypeface(Typeface.create(selected ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
    }

    private void syncLatest(boolean quiet) {
        main.removeCallbacks(pendingSyncRefresh);
        String origin = endpointOrigin();
        String token = endpointToken();
        if (origin.isEmpty() || token.isEmpty() || syncing) return;
        syncing = true;
        if (!quiet) lastSyncNotice = "";
        updateListHeader();

        long since = localStore.getSyncVersion();
        network.execute(() -> {
            try {
                JSONObject response = Api.get(origin, "/api/sync?since=" + since, token);
                localStore.applySync(response);
                main.post(() -> {
                    if (isDestroyed()) return;
                    syncing = false;
                    lastSyncNotice = "";
                    renderLocalTodoList();
                    schedulePendingRefreshIfNeeded();
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    syncing = false;
                    lastSyncNotice = "网络暂不可用，当前显示离线内容";
                    updateListHeader();
                });
            }
        });
    }

    private void schedulePendingRefreshIfNeeded() {
        main.removeCallbacks(pendingSyncRefresh);
        if (!visible || activeTab != TAB_LIST) return;
        for (LocalTodoStore.PendingCapture cap : localStore.listPendingCaptures()) {
            if ("queued".equals(cap.state) || "processing".equals(cap.state)) {
                main.postDelayed(pendingSyncRefresh, 3000);
                return;
            }
        }
    }

    private void updateListHeader() {
        LocalTodoStore.Counts counts = localStore.counts();
        if (syncing) {
            listMetaView.setText("更新中…");
            listMetaView.setTextColor(INK_SECONDARY);
        } else if (!lastSyncNotice.isEmpty()) {
            listMetaView.setText(lastSyncNotice);
            listMetaView.setTextColor(WARN_INK);
        } else {
            long syncedAt = localStore.getLastSyncedAt();
            String clock = syncedAt > 0 ? " · " + formatClock(syncedAt) + " 更新" : "";
            String summary = counts.total == 0 ? "暂无待办" : counts.open + " 项未完成";
            listMetaView.setText(summary + clock);
            listMetaView.setTextColor(INK_SECONDARY);
        }
        refreshButton.setEnabled(!syncing);
        addItemButton.setEnabled(!syncing);
        updateTabStyles();
    }

    private void renderLocalTodoList() {
        updateListHeader();
        styleChip(statusAllBtn, filterResolved == -1);
        styleChip(statusOpenBtn, filterResolved == 0);
        styleChip(statusDoneBtn, filterResolved == 1);
        styleChip(kindAllBtn, filterKind.isEmpty());
        styleChip(kindQuestionBtn, "question".equals(filterKind));
        styleChip(kindIdeaBtn, "idea".equals(filterKind));

        List<LocalTodoStore.PendingCapture> pending = localStore.listPendingCaptures();
        pendingListContainer.removeAllViews();
        if (pending.isEmpty()) {
            pendingSection.setVisibility(View.GONE);
        } else {
            pendingSection.setVisibility(View.VISIBLE);
            for (int i = 0; i < pending.size(); i++) {
                pendingListContainer.addView(buildPendingCard(pending.get(i), i > 0));
            }
        }

        List<LocalTodoStore.TodoItem> items = localStore.queryItems(filterKind, filterResolved, filterQuery);
        todoCardsContainer.removeAllViews();
        if (items.isEmpty()) {
            todoCardsContainer.addView(buildEmptyCard());
            return;
        }
        for (int i = 0; i < items.size(); i++) {
            todoCardsContainer.addView(buildTodoCard(items.get(i), i > 0));
        }
    }

    private View buildPendingCard(LocalTodoStore.PendingCapture cap, boolean topGap) {
        LinearLayout card = column();
        card.setBackground(surface(CARD, 14, WARN_BORDER));
        card.setPadding(dp(13), dp(11), dp(13), dp(11));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        if (topGap) params.topMargin = dp(8);
        card.setLayoutParams(params);

        String stateLabel = "failed".equals(cap.state) ? "整理暂未完成" : "正在整理…";
        TextView meta = label(stateLabel + " · " + formatBeijing(cap.receivedAt), 11, WARN_INK);
        meta.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        card.addView(meta);

        TextView body = label(cap.text, 14, INK);
        body.setLineSpacing(dp(3), 1.0f);
        body.setMaxLines(3);
        body.setEllipsize(TextUtils.TruncateAt.END);
        add(card, body, -2, 5);

        if ("failed".equals(cap.state)) {
            LinearLayout actRow = new LinearLayout(this);
            actRow.setGravity(Gravity.CENTER_VERTICAL);
            Button retry = pillButton("重试整理", true);
            retry.setOnClickListener(v -> retryCapture(cap.id, retry));
            Button del = pillButton("删除", false);
            del.setTextColor(DANGER_INK);
            del.setOnClickListener(v -> confirmDeleteFailedCapture(cap.id, false));
            actRow.addView(retry, new LinearLayout.LayoutParams(-2, -2));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-2, -2);
            dlp.setMarginStart(dp(8));
            actRow.addView(del, dlp);
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-2, -2);
            rp.topMargin = dp(10);
            card.addView(actRow, rp);
        }
        return card;
    }

    private View buildTodoCard(LocalTodoStore.TodoItem item, boolean topGap) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.TOP);
        card.setBackground(ripple(item.resolved ? CARD_DONE : CARD, 18, HAIRLINE));
        card.setPadding(dp(14), dp(15), dp(16), dp(15));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        if (topGap) params.topMargin = dp(10);
        card.setLayoutParams(params);

        // Minimalist circular check button
        FrameLayout checkHit = new FrameLayout(this);
        checkHit.setPadding(dp(0), dp(2), dp(12), dp(8));
        TextView check = label(item.resolved ? "✓" : "", 12, Color.WHITE);
        check.setGravity(Gravity.CENTER);
        check.setTypeface(null, Typeface.BOLD);
        check.setBackground(circleCheck(item.resolved));
        checkHit.addView(check, new FrameLayout.LayoutParams(dp(22), dp(22)));
        checkHit.setContentDescription(item.resolved ? "标为未完成" : "标为已完成");
        checkHit.setOnClickListener(v -> toggleItemResolved(item));
        card.addView(checkHit, new LinearLayout.LayoutParams(-2, -2));

        // Clean editorial content block
        LinearLayout body = column();
        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);

        boolean isQuestion = "question".equals(item.kind);
        TextView kindTag = label(isQuestion ? "问题" : "想法", 10.5f, isQuestion ? TAG_Q_INK : TAG_I_INK);
        kindTag.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        kindTag.setBackground(surface(isQuestion ? TAG_Q_BG : TAG_I_BG, 8, 0));
        kindTag.setPadding(dp(7), dp(2), dp(7), dp(2));
        metaRow.addView(kindTag, new LinearLayout.LayoutParams(-2, -2));

        TextView timeView = label(formatBeijing(item.receivedAt), 11, INK_MUTED);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-2, -2);
        tp.setMarginStart(dp(8));
        metaRow.addView(timeView, tp);

        if (item.sourceCount > 1) {
            TextView merges = label("补充 " + (item.sourceCount - 1), 10.5f, INK_SECONDARY);
            merges.setBackground(surface(STONE, 8, 0));
            merges.setPadding(dp(6), dp(2), dp(6), dp(2));
            LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-2, -2);
            mp.setMarginStart(dp(6));
            metaRow.addView(merges, mp);
        }
        body.addView(metaRow);

        TextView title = label(item.title, 15.5f, item.resolved ? INK_MUTED : INK);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setLineSpacing(dp(3), 1.0f);
        if (item.resolved) {
            title.setPaintFlags(title.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        }
        add(body, title, -2, 7);

        if (!item.details.isEmpty()) {
            TextView details = label(item.details, 13.5f, item.resolved ? INK_MUTED : INK_SECONDARY);
            details.setLineSpacing(dp(3), 1.0f);
            details.setMaxLines(3);
            details.setEllipsize(TextUtils.TruncateAt.END);
            add(body, details, -2, 5);
        }

        card.addView(body, new LinearLayout.LayoutParams(0, -2, 1));
        card.setOnClickListener(v -> openItemDetailDialog(item));
        return card;
    }

    private View buildEmptyCard() {
        LinearLayout card = column();
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(surface(CARD, 22, HAIRLINE));
        card.setPadding(dp(24), dp(34), dp(24), dp(34));

        boolean hasFilter = filterResolved != -1 || !filterKind.isEmpty() || !filterQuery.trim().isEmpty();
        TextView text = label(
                hasFilter ? "没有符合筛选条件的待办" : "还没有待办，去「记录」说一段想法，或点上方「+ 新建」",
                13.5f, INK_MUTED);
        text.setGravity(Gravity.CENTER);
        text.setLineSpacing(dp(4), 1.0f);
        card.addView(text);

        if (hasFilter) {
            Button btn = pillButton("清除筛选", false);
            btn.setOnClickListener(v -> {
                filterResolved = -1;
                filterKind = "";
                filterQuery = "";
                searchInput.setText("");
                renderLocalTodoList();
            });
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-2, -2);
            bp.topMargin = dp(14);
            card.addView(btn, bp);
        }
        return card;
    }

    private void toggleItemResolved(LocalTodoStore.TodoItem item) {
        boolean nextResolved = !item.resolved;
        network.execute(() -> {
            try {
                JSONObject body = new JSONObject().put("resolved", nextResolved);
                JSONObject resp = Api.post(endpointOrigin(), "/api/items/" + item.id + "/update", endpointToken(), body);
                localStore.upsertItem(resp.getJSONObject("item"), resp.optLong("sync_version", 0L));
                main.post(() -> {
                    if (isDestroyed()) return;
                    lastSyncNotice = "";
                    renderLocalTodoList();
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    lastSyncNotice = "网络暂不可用，状态未保存";
                    updateListHeader();
                });
            }
        });
    }

    private void retryCapture(long captureId, Button trigger) {
        trigger.setEnabled(false);
        trigger.setText("重试中…");
        network.execute(() -> {
            try {
                Api.post(endpointOrigin(), "/api/captures/" + captureId + "/retry", endpointToken(), new JSONObject());
                main.post(() -> {
                    if (isDestroyed()) return;
                    syncLatest(true);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    trigger.setEnabled(true);
                    trigger.setText("重试整理");
                    lastSyncNotice = "网络暂不可用，请稍后重试";
                    updateListHeader();
                });
            }
        });
    }

    private void openItemDetailDialog(LocalTodoStore.TodoItem item) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = column();
        content.setPadding(dp(22), dp(14), dp(22), dp(10));
        scroll.addView(content);

        String kindText = "question".equals(item.kind) ? "问题" : "想法";
        String stateText = item.resolved ? "已完成" : "未完成";
        String meta = kindText + " · " + stateText + " · " + formatBeijingFull(item.receivedAt);
        if (item.sourceCount > 1) {
            meta += " · 合并 " + item.sourceCount + " 次";
        }
        TextView metaView = label(meta, 12, INK_MUTED);
        content.addView(metaView);

        TextView titleView = label(item.title, 17, INK);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setLineSpacing(dp(4), 1.0f);
        titleView.setTextIsSelectable(true);
        add(content, titleView, -2, 12);

        TextView detailsView = label(item.details.isEmpty() ? "暂无补充说明" : item.details, 14.5f,
                item.details.isEmpty() ? INK_MUTED : INK_SECONDARY);
        detailsView.setLineSpacing(dp(4), 1.0f);
        detailsView.setTextIsSelectable(true);
        add(content, detailsView, -2, 8);

        LinearLayout actions = new LinearLayout(this);
        Button sourcesBtn = pillButton("原始记录", false);
        Button deleteBtn = pillButton("删除", false);
        deleteBtn.setTextColor(DANGER_INK);
        actions.addView(sourcesBtn, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams delParams = new LinearLayout.LayoutParams(0, -2, 1);
        delParams.setMarginStart(dp(8));
        actions.addView(deleteBtn, delParams);
        add(content, actions, -2, 18);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("详情")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .setNeutralButton(item.resolved ? "标为未完成" : "标为已完成", (d, w) -> toggleItemResolved(item))
                .setPositiveButton("编辑", (d, w) -> openEditItemDialog(item))
                .create();

        sourcesBtn.setOnClickListener(v -> openSourcesDialog(item));
        deleteBtn.setOnClickListener(v -> confirmDeleteItem(item, dialog));
        dialog.show();
    }

    private void openEditItemDialog(LocalTodoStore.TodoItem item) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = column();
        form.setPadding(dp(22), dp(12), dp(22), dp(6));
        scroll.addView(form);

        final String[] selectedKind = {item.kind};
        LinearLayout kindRow = new LinearLayout(this);
        Button qBtn = chipButton("问题");
        Button iBtn = chipButton("想法");
        Runnable refreshKinds = () -> {
            styleChip(qBtn, "question".equals(selectedKind[0]));
            styleChip(iBtn, "idea".equals(selectedKind[0]));
        };
        qBtn.setOnClickListener(v -> { selectedKind[0] = "question"; refreshKinds.run(); });
        iBtn.setOnClickListener(v -> { selectedKind[0] = "idea"; refreshKinds.run(); });
        addChip(kindRow, qBtn, false);
        addChip(kindRow, iBtn, true);
        refreshKinds.run();
        form.addView(kindRow);

        TextView titleLabel = label("标题", 12, INK_MUTED);
        add(form, titleLabel, -2, 14);
        EditText titleEdit = new EditText(this);
        titleEdit.setText(item.title);
        titleEdit.setTextSize(15);
        titleEdit.setTextColor(INK);
        titleEdit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
        add(form, titleEdit, -2, 2);

        TextView detailsLabel = label("说明", 12, INK_MUTED);
        add(form, detailsLabel, -2, 10);
        EditText detailsEdit = new EditText(this);
        detailsEdit.setText(item.details);
        detailsEdit.setTextSize(15);
        detailsEdit.setTextColor(INK);
        detailsEdit.setGravity(Gravity.TOP | Gravity.START);
        detailsEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        detailsEdit.setMinLines(4);
        detailsEdit.setMaxLines(8);
        detailsEdit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(3000)});
        add(form, detailsEdit, -2, 2);

        TextView feedback = label("", 13, DANGER_INK);
        add(form, feedback, -2, 8);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("编辑待办")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create();
        dialog.show();
        Button saveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        saveBtn.setOnClickListener(v -> {
            String newTitle = titleEdit.getText().toString().trim();
            String newDetails = detailsEdit.getText().toString().trim();
            if (newTitle.isEmpty()) {
                feedback.setText("标题不能为空。");
                return;
            }
            saveBtn.setEnabled(false);
            feedback.setTextColor(INK_MUTED);
            feedback.setText("保存中…");
            network.execute(() -> {
                try {
                    JSONObject body = new JSONObject()
                            .put("title", newTitle)
                            .put("details", newDetails)
                            .put("kind", selectedKind[0]);
                    JSONObject resp = Api.post(endpointOrigin(), "/api/items/" + item.id + "/update", endpointToken(), body);
                    localStore.upsertItem(resp.getJSONObject("item"), resp.optLong("sync_version", 0L));
                    main.post(() -> {
                        if (isDestroyed()) return;
                        lastSyncNotice = "";
                        renderLocalTodoList();
                        if (dialog.isShowing()) dialog.dismiss();
                    });
                } catch (Exception error) {
                    main.post(() -> {
                        if (isDestroyed() || !dialog.isShowing()) return;
                        feedback.setTextColor(DANGER_INK);
                        feedback.setText("网络暂不可用，未能保存。");
                        saveBtn.setEnabled(true);
                    });
                }
            });
        });
    }

    private void openCreateItemDialog() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = column();
        form.setPadding(dp(22), dp(12), dp(22), dp(6));
        scroll.addView(form);

        final String[] selectedKind = {"idea"};
        LinearLayout kindRow = new LinearLayout(this);
        Button qBtn = chipButton("问题");
        Button iBtn = chipButton("想法");
        Runnable refreshKinds = () -> {
            styleChip(qBtn, "question".equals(selectedKind[0]));
            styleChip(iBtn, "idea".equals(selectedKind[0]));
        };
        qBtn.setOnClickListener(v -> { selectedKind[0] = "question"; refreshKinds.run(); });
        iBtn.setOnClickListener(v -> { selectedKind[0] = "idea"; refreshKinds.run(); });
        addChip(kindRow, qBtn, false);
        addChip(kindRow, iBtn, true);
        refreshKinds.run();
        form.addView(kindRow);

        TextView titleLabel = label("标题", 12, INK_MUTED);
        add(form, titleLabel, -2, 14);
        EditText titleEdit = new EditText(this);
        titleEdit.setHint("写下待办标题");
        titleEdit.setTextSize(15);
        titleEdit.setTextColor(INK);
        titleEdit.setHintTextColor(INK_MUTED);
        titleEdit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
        add(form, titleEdit, -2, 2);

        TextView detailsLabel = label("说明（可选）", 12, INK_MUTED);
        add(form, detailsLabel, -2, 10);
        EditText detailsEdit = new EditText(this);
        detailsEdit.setHint("补充背景或细节");
        detailsEdit.setTextSize(15);
        detailsEdit.setTextColor(INK);
        detailsEdit.setHintTextColor(INK_MUTED);
        detailsEdit.setGravity(Gravity.TOP | Gravity.START);
        detailsEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        detailsEdit.setMinLines(3);
        detailsEdit.setMaxLines(7);
        detailsEdit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(3000)});
        add(form, detailsEdit, -2, 2);

        TextView feedback = label("", 13, DANGER_INK);
        add(form, feedback, -2, 8);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("新建待办")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("添加", null)
                .create();
        dialog.show();
        Button createBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        createBtn.setOnClickListener(v -> {
            String title = titleEdit.getText().toString().trim();
            String details = detailsEdit.getText().toString().trim();
            if (title.isEmpty()) {
                feedback.setText("标题不能为空。");
                return;
            }
            createBtn.setEnabled(false);
            feedback.setTextColor(INK_MUTED);
            feedback.setText("保存中…");
            network.execute(() -> {
                try {
                    JSONObject body = new JSONObject()
                            .put("kind", selectedKind[0])
                            .put("title", title)
                            .put("details", details);
                    JSONObject resp = Api.post(endpointOrigin(), "/api/items", endpointToken(), body);
                    localStore.upsertItem(resp.getJSONObject("item"), resp.optLong("sync_version", 0L));
                    main.post(() -> {
                        if (isDestroyed()) return;
                        lastSyncNotice = "";
                        renderLocalTodoList();
                        if (dialog.isShowing()) dialog.dismiss();
                    });
                } catch (Exception error) {
                    main.post(() -> {
                        if (isDestroyed() || !dialog.isShowing()) return;
                        feedback.setTextColor(DANGER_INK);
                        feedback.setText("网络暂不可用，请稍后重试。");
                        createBtn.setEnabled(true);
                    });
                }
            });
        });
    }

    private void confirmDeleteItem(LocalTodoStore.TodoItem item, AlertDialog parentDialog) {
        new AlertDialog.Builder(this)
                .setTitle("删除待办")
                .setMessage("确定删除「" + item.title + "」？删除后无法恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> network.execute(() -> {
                    try {
                        JSONObject resp = Api.post(endpointOrigin(), "/api/items/" + item.id + "/delete",
                                endpointToken(), new JSONObject());
                        localStore.deleteItem(item.id, resp.optLong("sync_version", 0L));
                        main.post(() -> {
                            if (isDestroyed()) return;
                            lastSyncNotice = "";
                            renderLocalTodoList();
                            if (parentDialog.isShowing()) parentDialog.dismiss();
                        });
                    } catch (Exception error) {
                        main.post(() -> {
                            if (isDestroyed()) return;
                            lastSyncNotice = "网络暂不可用，未能删除";
                            updateListHeader();
                        });
                    }
                }))
                .show();
    }

    private void openSourcesDialog(LocalTodoStore.TodoItem item) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = column();
        box.setPadding(dp(20), dp(12), dp(20), dp(12));
        scroll.addView(box);
        TextView status = label("读取原始记录…", 13, INK_MUTED);
        box.addView(status);

        final long[] nextBefore = {0L};
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("原始记录")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .setPositiveButton("加载更早", null)
                .create();
        dialog.show();
        Button moreBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        moreBtn.setVisibility(View.GONE);

        Runnable loadPage = () -> {
            moreBtn.setEnabled(false);
            String path = "/api/items/" + item.id + "/sources"
                    + (nextBefore[0] > 0 ? "?before=" + nextBefore[0] : "");
            network.execute(() -> {
                try {
                    JSONObject resp = Api.get(endpointOrigin(), path, endpointToken());
                    JSONArray sources = resp.optJSONArray("sources");
                    long next = resp.isNull("next") ? 0L : resp.optLong("next", 0L);
                    main.post(() -> {
                        if (isDestroyed() || !dialog.isShowing()) return;
                        status.setVisibility(View.GONE);
                        if (sources != null) {
                            for (int i = 0; i < sources.length(); i++) {
                                JSONObject entry = sources.optJSONObject(i);
                                if (entry == null) continue;
                                LinearLayout card = column();
                                card.setBackground(surface(CANVAS, 14, HAIRLINE));
                                card.setPadding(dp(13), dp(11), dp(13), dp(11));
                                TextView ts = label(formatBeijingFull(entry.optDouble("received_at", 0.0)), 11, INK_MUTED);
                                card.addView(ts);
                                TextView raw = label(entry.optString("text", ""), 14, INK);
                                raw.setLineSpacing(dp(3), 1.0f);
                                raw.setTextIsSelectable(true);
                                add(card, raw, -2, 5);
                                String extractedTitle = entry.optString("title", "");
                                String extractedDetails = entry.optString("details", "");
                                if (!extractedTitle.isEmpty()) {
                                    String note = "整理：" + extractedTitle
                                            + (extractedDetails.isEmpty() ? "" : " — " + extractedDetails);
                                    add(card, label(note, 12, INK_SECONDARY), -2, 5);
                                }
                                add(box, card, -2, 8);
                            }
                        }
                        nextBefore[0] = next;
                        moreBtn.setVisibility(next > 0 ? View.VISIBLE : View.GONE);
                        moreBtn.setEnabled(true);
                    });
                } catch (Exception error) {
                    main.post(() -> {
                        if (isDestroyed() || !dialog.isShowing()) return;
                        status.setVisibility(View.VISIBLE);
                        status.setTextColor(DANGER_INK);
                        status.setText("网络暂不可用，无法读取原始记录。");
                        moreBtn.setEnabled(true);
                    });
                }
            });
        };
        moreBtn.setOnClickListener(v -> loadPage.run());
        loadPage.run();
    }

    private void toggleVoice() {
        if (VoiceRecordingService.active && VoiceRecordingService.ambientMode) {
            voiceStatus.setText("常驻听写开启中，请在「听写」页关闭后再单次录音。");
            return;
        }
        if (VoiceRecordingService.active) {
            stopPressed = true;
            updateControls();
            startService(new Intent(this, VoiceRecordingService.class).setAction(VoiceRecordingService.STOP));
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION);
        } else {
            startVoice();
        }
    }

    private void startVoice() {
        if (!visible || VoiceRecordingService.active) return;
        hideKeyboard();
        VoiceRecordingService.error = null;
        voiceLaunchDeadline = SystemClock.elapsedRealtime() + 3000;
        ending = true;
        try {
            startForegroundService(new Intent(this, VoiceRecordingService.class));
        } catch (RuntimeException error) {
            voiceLaunchDeadline = 0;
            VoiceRecordingService.error = "无法启动录音，请检查麦克风权限。";
        }
        refreshVoice();
    }

    private void toggleAmbientVoice() {
        if (VoiceRecordingService.active && VoiceRecordingService.ambientMode) {
            stopPressed = true;
            updateControls();
            startService(new Intent(this, VoiceRecordingService.class).setAction(VoiceRecordingService.STOP));
        } else if (VoiceRecordingService.active) {
            ambientStatus.setText("单次录音正在进行中，请先结束单次录音。");
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION_AMBIENT);
        } else {
            startAmbientVoice();
        }
    }

    private boolean isInternalCaptureEnabled() {
        return Build.VERSION.SDK_INT >= 29 && saved.getBoolean(VoiceRecordingService.PREF_CAPTURE_INTERNAL, false);
    }

    private boolean isBtMicEnabled() {
        return saved.getBoolean(VoiceRecordingService.PREF_FORCE_BT_MIC, false);
    }

    private boolean isExcludeNeteaseEnabled() {
        return saved.getBoolean(VoiceRecordingService.PREF_EXCLUDE_NETEASE, true);
    }

    private Intent buildProjectionConsentIntent(MediaProjectionManager mpm) {
        if (Build.VERSION.SDK_INT >= 34) {
            return mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay());
        }
        return mpm.createScreenCaptureIntent();
    }

    private void updateAudioRouteChips() {
        if (ambientInternalBtn != null) {
            if (Build.VERSION.SDK_INT < 29) {
                ambientInternalBtn.setVisibility(View.GONE);
            } else {
                ambientInternalBtn.setVisibility(View.VISIBLE);
                boolean runningWithInternal = VoiceRecordingService.active
                        && VoiceRecordingService.ambientMode
                        && VoiceRecordingService.internalAudioActive;
                boolean on = runningWithInternal || isInternalCaptureEnabled();
                ambientInternalBtn.setText(on ? "内录：开" : "内录：按需");
                styleChip(ambientInternalBtn, on);
            }
        }
        if (ambientBtMicBtn != null) {
            boolean forceBt = isBtMicEnabled();
            ambientBtMicBtn.setText(forceBt ? "强制蓝牙麦" : "蓝牙保音乐");
            styleChip(ambientBtMicBtn, forceBt);
        }
        if (ambientExcludeNeteaseBtn != null) {
            if (Build.VERSION.SDK_INT < 29) {
                ambientExcludeNeteaseBtn.setVisibility(View.GONE);
            } else {
                ambientExcludeNeteaseBtn.setVisibility(View.VISIBLE);
                boolean excl = isExcludeNeteaseEnabled();
                ambientExcludeNeteaseBtn.setText(excl ? "屏蔽网易云" : "录网易云");
                styleChip(ambientExcludeNeteaseBtn, excl);
            }
        }
    }

    private void toggleExcludeNeteaseMusic() {
        boolean next = !isExcludeNeteaseEnabled();
        saved.edit().putBoolean(VoiceRecordingService.PREF_EXCLUDE_NETEASE, next).apply();
        updateAudioRouteChips();
        if (VoiceRecordingService.active && VoiceRecordingService.ambientMode && VoiceRecordingService.internalAudioActive) {
            Toast.makeText(this, next
                    ? "已开启屏蔽网易云内录（重新点开一次「手机内录」后立即生效）"
                    : "已取消屏蔽网易云内录（重新点开一次「手机内录」后立即生效）", Toast.LENGTH_SHORT).show();
        }
    }

    private void toggleInternalAudioCapture() {
        if (Build.VERSION.SDK_INT < 29) return;
        boolean ambientRunning = VoiceRecordingService.active && VoiceRecordingService.ambientMode;
        boolean currentlyOn = (ambientRunning && VoiceRecordingService.internalAudioActive) || isInternalCaptureEnabled();
        boolean next = !currentlyOn;
        saved.edit().putBoolean(VoiceRecordingService.PREF_CAPTURE_INTERNAL, next).apply();
        updateAudioRouteChips();
        if (ambientRunning && next && !VoiceRecordingService.internalAudioActive) {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            if (mpm != null) {
                try {
                    pendingLiveAttachProjection = true;
                    startActivityForResult(buildProjectionConsentIntent(mpm), REQUEST_MEDIA_PROJECTION);
                    return;
                } catch (RuntimeException ignored) {
                    pendingLiveAttachProjection = false;
                }
            }
        } else if (ambientRunning && !next) {
            Toast.makeText(this, "已关闭手机内录，继续无感后台监听麦克风", Toast.LENGTH_SHORT).show();
        }
    }

    private void toggleBtMicPreference() {
        boolean next = !isBtMicEnabled();
        saved.edit().putBoolean(VoiceRecordingService.PREF_FORCE_BT_MIC, next).apply();
        updateAudioRouteChips();
        if (next) {
            Toast.makeText(this, "已强制启用蓝牙耳机麦（蓝牙协议切通话模式会暂停耳机音乐）", Toast.LENGTH_SHORT).show();
            if (Build.VERSION.SDK_INT >= 31
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                pendingAmbientStartAfterBt = false;
                saved.edit().putBoolean("bt_perm_asked", true).apply();
                requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, BLUETOOTH_PERMISSION);
            }
        } else {
            Toast.makeText(this, "已恢复蓝牙音乐优先（不打断耳机听歌，有线耳机与机身麦自动收音）", Toast.LENGTH_SHORT).show();
        }
    }

    private void startAmbientVoice() {
        if (isDestroyed() || VoiceRecordingService.active) return;
        pendingLiveAttachProjection = false;
        if (Build.VERSION.SDK_INT >= 31 && isBtMicEnabled()
                && !saved.getBoolean("bt_perm_asked", false)
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            pendingAmbientStartAfterBt = true;
            saved.edit().putBoolean("bt_perm_asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, BLUETOOTH_PERMISSION);
            return;
        }
        if (isInternalCaptureEnabled()) {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            if (mpm != null) {
                try {
                    startActivityForResult(buildProjectionConsentIntent(mpm), REQUEST_MEDIA_PROJECTION);
                    return;
                } catch (RuntimeException ignored) {
                }
            }
        }
        launchAmbientService(0, null);
    }

    private void launchAmbientService(int projResultCode, Intent projData) {
        if (isDestroyed() || VoiceRecordingService.active) return;
        hideKeyboard();
        VoiceRecordingService.error = null;
        if (!"ALL".equals(selectedAmbientDay)) {
            selectedAmbientDay = VoiceFiles.todayDateKey();
        }
        voiceLaunchDeadline = SystemClock.elapsedRealtime() + 3000;
        ending = true;
        try {
            Intent intent = new Intent(this, VoiceRecordingService.class).setAction(VoiceRecordingService.START_AMBIENT);
            if (projResultCode == RESULT_OK && projData != null) {
                intent.putExtra(VoiceRecordingService.EXTRA_PROJECTION_CODE, projResultCode);
                intent.putExtra(VoiceRecordingService.EXTRA_PROJECTION_DATA, projData);
            }
            startForegroundService(intent);
        } catch (RuntimeException error) {
            voiceLaunchDeadline = 0;
            VoiceRecordingService.error = "无法启动常驻听写，请检查麦克风权限。";
        }
        refreshVoice();
    }

    private void startNewAmbientSegment() {
        VoiceRecordingService.activeAmbientSessionId = -1L;
        VoiceRecordingService.activeAmbientSessionDay = "";
        if (VoiceRecordingService.active && VoiceRecordingService.ambientMode) {
            startService(new Intent(this, VoiceRecordingService.class).setAction(VoiceRecordingService.NEW_SEGMENT));
            Toast.makeText(this, "已切分新段落，接下来的说话将记入新一段", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "下次开启常驻听写将自动记入新一段", Toast.LENGTH_SHORT).show();
        }
        renderAmbientTranscript(true);
    }

    private void pickAmbientDay() {
        String today = VoiceFiles.todayDateKey();
        java.util.ArrayList<String> days = new java.util.ArrayList<>();
        days.add(today);
        for (String d : localStore.listAmbientDays()) {
            if (!days.contains(d)) days.add(d);
        }
        for (File f : VoiceFiles.listAmbientFiles(this)) {
            String key = f.getName().replace(".txt", "");
            if (!days.contains(key)) days.add(key);
        }
        java.util.Collections.sort(days, java.util.Collections.reverseOrder());
        java.util.ArrayList<String> options = new java.util.ArrayList<>();
        options.add("ALL");
        options.addAll(days);
        String[] labels = new String[options.size()];
        for (int i = 0; i < options.size(); i++) {
            String key = options.get(i);
            if ("ALL".equals(key)) labels[i] = "全部日期（所有未整理置顶）";
            else labels[i] = key.equals(today) ? (key + "（今日）") : key;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择听写日期")
                .setItems(labels, (d, which) -> {
                    selectedAmbientDay = options.get(which);
                    expandedSessionIds.clear();
                    activeEditingSessionId = -1L;
                    renderAmbientTranscript(true);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void renderAmbientTranscript(boolean force) {
        if (ambientSessionsContainer == null) return;
        if (selectedAmbientDay == null || selectedAmbientDay.isEmpty()) {
            selectedAmbientDay = VoiceFiles.todayDateKey();
        }
        String today = VoiceFiles.todayDateKey();
        boolean allDays = "ALL".equals(selectedAmbientDay);
        ambientDayBtn.setText(allDays ? "全部" : (selectedAmbientDay.equals(today) ? "今日" : selectedAmbientDay.substring(5)));

        // Update real-time interim speech preview immediately
        boolean ambientOn = VoiceRecordingService.active && VoiceRecordingService.ambientMode;
        String partial = VoiceRecordingService.livePartialText;
        if (ambientLivePartialView != null) {
            if (ambientOn && (allDays || selectedAmbientDay.equals(today)) && partial != null && !partial.isEmpty()) {
                ambientLivePartialView.setText("正在识别 · " + partial);
                ambientLivePartialView.setVisibility(View.VISIBLE);
            } else {
                ambientLivePartialView.setVisibility(View.GONE);
            }
        }

        updateCallRecordingCardUi();
        if (allDays) {
            localStore.importLegacyDayIfNeeded(this, today);
            for (File f : VoiceFiles.listAmbientFiles(this)) {
                localStore.importLegacyDayIfNeeded(this, f.getName().replace(".txt", ""));
            }
        } else {
            localStore.importLegacyDayIfNeeded(this, selectedAmbientDay);
        }
        List<LocalTodoStore.AmbientSession> sessions = localStore.listAmbientSessions(selectedAmbientDay);

        // Do not tear down the EditText while the user is actively typing inside a session card
        if (!force && activeEditingSessionId > 0) {
            return;
        }

        long digest = 17L;
        for (LocalTodoStore.AmbientSession s : sessions) {
            digest = digest * 31L + s.id;
            digest = digest * 31L + s.updatedAt;
            digest = digest * 31L + (s.organized ? 1L : 0L);
            digest = digest * 31L + s.content.length();
            digest = digest * 31L + (expandedSessionIds.contains(s.id) ? 7L : 3L);
        }
        digest = digest * 31L + VoiceRecordingService.activeAmbientSessionId;
        if (!force && digest == lastRenderedSessionsDigest) {
            lastRenderedAmbientVersion = VoiceRecordingService.ambientVersion;
            return;
        }
        lastRenderedSessionsDigest = digest;
        lastRenderedAmbientVersion = VoiceRecordingService.ambientVersion;

        ambientSessionsContainer.removeAllViews();
        if (sessions.isEmpty()) {
            ambientFileMeta.setText("0 段");
            TextView empty = label("暂无分段听写记录。\n开启常驻听写后，说话时会实时显示文字并按段折叠保存。", 14, INK_MUTED);
            empty.setLineSpacing(dp(5), 1.0f);
            empty.setPadding(dp(2), dp(6), dp(2), dp(6));
            ambientSessionsContainer.addView(empty);
            return;
        }

        int unorganizedCount = 0;
        int organizedCount = 0;
        for (LocalTodoStore.AmbientSession s : sessions) {
            if (s.organized) organizedCount++;
            else unorganizedCount++;
        }
        ambientFileMeta.setText("待整理 " + unorganizedCount + " · 已整理 " + organizedCount);

        boolean showedOrganizedHeader = false;
        for (int i = 0; i < sessions.size(); i++) {
            LocalTodoStore.AmbientSession s = sessions.get(i);
            if (s.organized && !showedOrganizedHeader) {
                showedOrganizedHeader = true;
                TextView divider = label("已整理记录（已锁定只读）", 11.5f, INK_MUTED);
                divider.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                add(ambientSessionsContainer, divider, -2, i == 0 ? 2 : 14);
            }
            View card = buildAmbientSessionCard(s);
            add(ambientSessionsContainer, card, -2, i == 0 ? 0 : 10);
        }
    }

    private View buildAmbientSessionCard(final LocalTodoStore.AmbientSession s) {
        final boolean expanded = expandedSessionIds.contains(s.id);
        final boolean isLive = VoiceRecordingService.active && VoiceRecordingService.ambientMode
                && !s.organized && s.id == VoiceRecordingService.activeAmbientSessionId;

        LinearLayout card = column();
        card.setBackground(surface(s.organized ? CARD_DONE : STONE, 16, HAIRLINE));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));

        // Header row (always visible; tap to expand / collapse)
        LinearLayout headerWrap = column();
        LinearLayout topRow = new LinearLayout(this);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = label(s.organized ? "已整理" : (isLive ? "记录中" : "未整理"), 10.5f,
                s.organized ? TAG_I_INK : (isLive ? REC_ACTIVE : TAG_Q_INK));
        badge.setBackground(surface(s.organized ? TAG_I_BG : (isLive ? REC_HALO : TAG_Q_BG), 8, 0));
        badge.setPadding(dp(7), dp(2), dp(7), dp(2));
        badge.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        topRow.addView(badge, new LinearLayout.LayoutParams(-2, -2));

        String shortRange = extractShortTimeRange(s.content, s.startedAt);
        String dayPrefix = ("ALL".equals(selectedAmbientDay) && s.dayKey != null && s.dayKey.length() >= 10)
                ? (s.dayKey.substring(5) + " ") : "";
        String headerTitleText = shortRange.isEmpty()
                ? (dayPrefix + s.title)
                : (dayPrefix + shortRange + " · " + cleanSessionTitle(s.title));
        TextView titleView = label(headerTitleText, 13, s.organized ? INK_SECONDARY : INK);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, -2, 1);
        titleLp.setMarginStart(dp(8));
        titleLp.setMarginEnd(dp(6));
        topRow.addView(titleView, titleLp);

        final String displayContent = unsavedSessionDrafts.containsKey(s.id)
                ? unsavedSessionDrafts.get(s.id) : s.content;
        int lineCount = countNonEmptyLines(displayContent);
        int charCount = displayContent == null ? 0 : displayContent.length();

        Button quickCopyTop = pillButton("复制", false);
        quickCopyTop.setMinHeight(dp(24));
        quickCopyTop.setMinimumHeight(dp(24));
        quickCopyTop.setTextSize(11f);
        quickCopyTop.setPadding(dp(8), dp(2), dp(8), dp(2));
        quickCopyTop.setOnClickListener(v -> copyBodyTextToClipboard("听写正文", displayContent));
        LinearLayout.LayoutParams qcLp = new LinearLayout.LayoutParams(-2, -2);
        qcLp.setMarginEnd(dp(6));
        topRow.addView(quickCopyTop, qcLp);

        TextView chevron = label(expanded ? "收起 ▴" : "展开 ▾", 11.5f, INK_MUTED);
        topRow.addView(chevron, new LinearLayout.LayoutParams(-2, -2));
        headerWrap.addView(topRow);

        if (!expanded) {
            LinearLayout previewRow = new LinearLayout(this);
            previewRow.setGravity(Gravity.CENTER_VERTICAL);
            String preview = buildCollapsedPreview(displayContent);
            TextView sub = label("共 " + lineCount + " 条 · " + charCount + " 字"
                    + (preview.isEmpty() ? "" : (" · " + preview)), 12, INK_SECONDARY);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            previewRow.addView(sub, new LinearLayout.LayoutParams(0, -2, 1));
            if (!s.organized) {
                Button quickOrgBtn = pillButton("整理", true);
                quickOrgBtn.setMinHeight(dp(26));
                quickOrgBtn.setMinimumHeight(dp(26));
                quickOrgBtn.setTextSize(11.5f);
                quickOrgBtn.setPadding(dp(10), dp(3), dp(10), dp(3));
                quickOrgBtn.setOnClickListener(v -> confirmOrganizeSessionNote(s, displayContent == null ? "" : displayContent.trim()));
                LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(-2, -2);
                qLp.setMarginStart(dp(8));
                previewRow.addView(quickOrgBtn, qLp);
            }
            add(headerWrap, previewRow, -2, 6);
        }

        headerWrap.setOnClickListener(v -> {
            if (expandedSessionIds.contains(s.id)) {
                // Auto-save any unsaved edits before collapsing so nothing is ever lost
                if (!s.organized && unsavedSessionDrafts.containsKey(s.id)) {
                    String draftText = unsavedSessionDrafts.remove(s.id);
                    if (draftText != null) {
                        localStore.updateAmbientSessionContent(s.id, draftText);
                    }
                }
                if (activeEditingSessionId == s.id) {
                    activeEditingSessionId = -1L;
                    hideKeyboard();
                }
                expandedSessionIds.remove(s.id);
            } else {
                expandedSessionIds.add(s.id);
            }
            renderAmbientTranscript(true);
        });
        card.addView(headerWrap);

        if (!expanded) {
            return card;
        }

        // Expanded content
        if (s.organized) {
            // Status bar + delete button on top (locked read-only, still deletable)
            LinearLayout lockedBar = new LinearLayout(this);
            lockedBar.setGravity(Gravity.CENTER_VERTICAL);
            String orgTime = s.organizedAt > 0 ? ("（" + formatBeijing(s.organizedAt / 1000.0) + "）") : "";
            TextView lockedNote = label("已整理" + orgTime + " · 不可编辑", 11.5f, TAG_I_INK);
            lockedBar.addView(lockedNote, new LinearLayout.LayoutParams(0, -2, 1));
            Button delLockedBtn = pillButton("删除", false);
            delLockedBtn.setTextColor(DANGER_INK);
            delLockedBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle("删除这段已整理的文字记录？")
                    .setMessage("仅删除手机本地的原始文字记录，不会影响已生成的纪要。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除", (d, w) -> {
                        localStore.deleteAmbientSession(s.id);
                        expandedSessionIds.remove(s.id);
                        renderAmbientTranscript(true);
                    })
                    .show());
            LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(-2, -2);
            delLp.setMarginStart(dp(8));
            lockedBar.addView(delLockedBtn, delLp);
            add(card, lockedBar, -2, 8);

            // Strictly read-only bounded scrollable view for organized sessions
            TextView readOnlyText = label(displayContent == null || displayContent.isEmpty()
                    ? "（无文字内容）" : displayContent, 13.5f, INK_SECONDARY);
            readOnlyText.setBackground(surface(CARD, 12, HAIRLINE));
            readOnlyText.setPadding(dp(12), dp(10), dp(12), dp(10));
            readOnlyText.setLineSpacing(dp(4), 1.0f);
            readOnlyText.setTextIsSelectable(true);
            readOnlyText.setMaxHeight(dp(300));
            readOnlyText.setVerticalScrollBarEnabled(true);
            readOnlyText.setMovementMethod(android.text.method.ScrollingMovementMethod.getInstance());
            enableNestedScroll(readOnlyText);
            if (lineCount >= 2) {
                add(card, buildTextScrubBar(readOnlyText, sessionScrollProgress, s.id), -2, 8);
            }
            add(card, readOnlyText, -2, 6);
            return card;
        }

        // Editable body for unorganized sessions: action toolbar pinned at TOP, bounded scrollable editor below
        final EditText editor = new EditText(this);
        editor.setText(displayContent == null ? "" : displayContent);
        editor.setTextSize(13.5f);
        editor.setTextColor(INK);
        editor.setHint("可直接点击编辑这段录音文字…");
        editor.setHintTextColor(INK_MUTED);
        editor.setBackground(surface(CARD, 12, HAIRLINE));
        editor.setPadding(dp(12), dp(10), dp(12), dp(10));
        editor.setLineSpacing(dp(4), 1.0f);
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setMinLines(4);
        editor.setMaxHeight(dp(300));
        editor.setVerticalScrollBarEnabled(true);
        enableNestedScroll(editor);
        editor.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                activeEditingSessionId = s.id;
            } else if (activeEditingSessionId == s.id) {
                activeEditingSessionId = -1L;
            }
        });

        final Button saveBtn = pillButton("保存", false);
        final Button delRangeBtn = pillButton("删时间段", false);
        final Button delAllBtn = pillButton("删整段", false);
        delAllBtn.setTextColor(DANGER_INK);
        final Button organizeBtn = pillButton("整理纪要", true);

        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence cs, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence cs, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                String cur = e.toString();
                unsavedSessionDrafts.put(s.id, cur);
                boolean dirty = !cur.trim().equals(s.content == null ? "" : s.content.trim());
                saveBtn.setText(dirty ? "保存*" : "保存");
            }
        });

        saveBtn.setOnClickListener(v -> {
            String edited = editor.getText().toString().trim();
            localStore.updateAmbientSessionContent(s.id, edited);
            unsavedSessionDrafts.remove(s.id);
            activeEditingSessionId = -1L;
            editor.clearFocus();
            hideKeyboard();
            Toast.makeText(this, "已保存修改", Toast.LENGTH_SHORT).show();
            renderAmbientTranscript(true);
        });

        delRangeBtn.setOnClickListener(v -> {
            String curText = editor.getText().toString().trim();
            localStore.updateAmbientSessionContent(s.id, curText);
            unsavedSessionDrafts.remove(s.id);
            activeEditingSessionId = -1L;
            editor.clearFocus();
            hideKeyboard();
            openDeleteTimeRangeDialog(s.id, curText);
        });

        delAllBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("删除这段录音文字？")
                .setMessage("删除后不可恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    if (VoiceRecordingService.activeAmbientSessionId == s.id) {
                        VoiceRecordingService.activeAmbientSessionId = -1L;
                    }
                    localStore.deleteAmbientSession(s.id);
                    expandedSessionIds.remove(s.id);
                    unsavedSessionDrafts.remove(s.id);
                    if (activeEditingSessionId == s.id) activeEditingSessionId = -1L;
                    renderAmbientTranscript(true);
                })
                .show());

        organizeBtn.setOnClickListener(v -> {
            String curText = editor.getText().toString().trim();
            localStore.updateAmbientSessionContent(s.id, curText);
            unsavedSessionDrafts.remove(s.id);
            activeEditingSessionId = -1L;
            editor.clearFocus();
            hideKeyboard();
            confirmOrganizeSessionNote(s, curText);
        });

        LinearLayout actionRow1 = new LinearLayout(this);
        actionRow1.setGravity(Gravity.CENTER_VERTICAL);
        actionRow1.addView(saveBtn, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(-2, -2);
        lp2.setMarginStart(dp(6));
        actionRow1.addView(delRangeBtn, lp2);
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(-2, -2);
        lp3.setMarginStart(dp(6));
        actionRow1.addView(delAllBtn, lp3);
        actionRow1.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        LinearLayout.LayoutParams lp4 = new LinearLayout.LayoutParams(-2, -2);
        lp4.setMarginStart(dp(6));
        actionRow1.addView(organizeBtn, lp4);

        // Place action toolbar ABOVE the editor so buttons are always immediately reachable
        add(card, actionRow1, -2, 10);
        if (lineCount >= 2) {
            add(card, buildTextScrubBar(editor, sessionScrollProgress, s.id), -2, 8);
        }
        add(card, editor, -2, 6);

        return card;
    }

    private View buildTextScrubBar(final TextView targetView,
                                   final java.util.Map<Long, Integer> scrollStore,
                                   final long itemId) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(surface(CARD, 12, HAIRLINE));
        row.setPadding(dp(10), dp(4), dp(10), dp(4));

        final Integer savedObj = scrollStore.get(itemId);
        final int initialProgress = savedObj == null ? 0 : Math.max(0, Math.min(1000, savedObj));

        final SeekBar bar = new SeekBar(this);
        bar.setMax(1000);
        bar.setProgress(initialProgress);
        bar.setProgressTintList(ColorStateList.valueOf(INK));
        bar.setThumbTintList(ColorStateList.valueOf(INK));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(RING_CHECK));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(0, -2, 1);
        barLp.setMarginEnd(dp(6));
        row.addView(bar, barLp);

        final TextView posLabel = label(Math.round(initialProgress / 10f) + "%", 11f, INK_SECONDARY);
        posLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        posLabel.setSingleLine(true);
        row.addView(posLabel, new LinearLayout.LayoutParams(-2, -2));

        final boolean[] isScrubbing = {false};

        final Runnable refreshLabel = () -> {
            android.text.Layout layout = targetView.getLayout();
            CharSequence cs = targetView.getText();
            String fullText = cs == null ? "" : cs.toString();
            int pct = Math.round(bar.getProgress() / 10f);
            String stamp = "";
            if (layout != null && layout.getLineCount() > 0) {
                int visibleH = Math.max(1, targetView.getHeight() - targetView.getTotalPaddingTop() - targetView.getTotalPaddingBottom());
                int maxScroll = Math.max(0, layout.getHeight() - visibleH);
                int lineIdx = maxScroll > 0
                        ? layout.getLineForVertical(Math.max(0, targetView.getScrollY()))
                        : Math.min(layout.getLineCount() - 1, Math.round((bar.getProgress() / 1000f) * (layout.getLineCount() - 1)));
                int charStart = layout.getLineStart(Math.max(0, Math.min(lineIdx, layout.getLineCount() - 1)));
                stamp = findNearestTimestamp(fullText, charStart);
            }
            posLabel.setText(stamp.isEmpty() ? (pct + "%") : (stamp + " · " + pct + "%"));
        };

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                isScrubbing[0] = true;
                android.view.ViewParent p = seekBar.getParent();
                if (p != null) p.requestDisallowInterceptTouchEvent(true);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                isScrubbing[0] = false;
                scrollStore.put(itemId, seekBar.getProgress());
                android.view.ViewParent p = seekBar.getParent();
                if (p != null) p.requestDisallowInterceptTouchEvent(false);
            }

            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    scrollStore.put(itemId, progress);
                    android.text.Layout layout = targetView.getLayout();
                    if (layout != null) {
                        int visibleH = Math.max(1, targetView.getHeight() - targetView.getTotalPaddingTop() - targetView.getTotalPaddingBottom());
                        int maxScroll = Math.max(0, layout.getHeight() - visibleH);
                        if (maxScroll > 0) {
                            int targetY = Math.round((progress / 1000f) * maxScroll);
                            targetView.scrollTo(0, targetY);
                        }
                    }
                }
                refreshLabel.run();
            }
        });

        targetView.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
            if (isScrubbing[0]) return;
            android.text.Layout layout = targetView.getLayout();
            if (layout == null) return;
            int visibleH = Math.max(1, targetView.getHeight() - targetView.getTotalPaddingTop() - targetView.getTotalPaddingBottom());
            int maxScroll = Math.max(0, layout.getHeight() - visibleH);
            if (maxScroll > 0) {
                int progress = Math.max(0, Math.min(1000, Math.round((scrollY * 1000f) / maxScroll)));
                scrollStore.put(itemId, progress);
                if (bar.getProgress() != progress) {
                    bar.setProgress(progress);
                } else {
                    refreshLabel.run();
                }
            }
        });

        targetView.post(() -> {
            if (initialProgress > 0) {
                android.text.Layout layout = targetView.getLayout();
                if (layout != null) {
                    int visibleH = Math.max(1, targetView.getHeight() - targetView.getTotalPaddingTop() - targetView.getTotalPaddingBottom());
                    int maxScroll = Math.max(0, layout.getHeight() - visibleH);
                    if (maxScroll > 0) {
                        targetView.scrollTo(0, Math.round((initialProgress / 1000f) * maxScroll));
                    }
                }
            }
            refreshLabel.run();
        });
        return row;
    }

    private static String findNearestTimestamp(String text, int charOffset) {
        if (text == null || text.isEmpty()) return "";
        int safeOffset = Math.max(0, Math.min(charOffset, text.length()));
        // Look at current line first, then search backwards for nearest [HH:mm:ss] or [HH:mm]
        int lineEnd = text.indexOf('\n', safeOffset);
        int searchEnd = lineEnd < 0 ? text.length() : lineEnd;
        String prefix = text.substring(0, searchEnd);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[([0-9]{2}:[0-9]{2}(?::[0-9]{2})?)\\]").matcher(prefix);
        String last = "";
        while (m.find()) {
            last = m.group(1);
        }
        return last;
    }

    private static void enableNestedScroll(View view) {
        view.setOnTouchListener((v, event) -> {
            if (v.canScrollVertically(1) || v.canScrollVertically(-1)) {
                android.view.ViewParent parent = v.getParent();
                if (parent != null) {
                    int action = event.getAction() & android.view.MotionEvent.ACTION_MASK;
                    parent.requestDisallowInterceptTouchEvent(
                            action != android.view.MotionEvent.ACTION_UP
                                    && action != android.view.MotionEvent.ACTION_CANCEL);
                }
            }
            return false;
        });
    }

    private static final class TimedLine {
        final int lineIndex;
        final String timeLabel;
        final String preview;

        TimedLine(int lineIndex, String timeLabel, String preview) {
            this.lineIndex = lineIndex;
            this.timeLabel = timeLabel;
            this.preview = preview;
        }
    }

    private void openDeleteTimeRangeDialog(final long sessionId, final String content) {
        if (content == null || content.trim().isEmpty()) {
            Toast.makeText(this, "当前记录为空", Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] lines = content.split("\\r?\\n");
        final java.util.ArrayList<TimedLine> timed = new java.util.ArrayList<>();
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("^\\[([0-9]{2}:[0-9]{2}(?::[0-9]{2})?)\\]\\s*(.*)$");
        for (int i = 0; i < lines.length; i++) {
            java.util.regex.Matcher m = p.matcher(lines[i].trim());
            if (m.matches()) {
                String t = m.group(1);
                String body = m.group(2) == null ? "" : m.group(2).trim();
                String shortBody = body.length() > 18 ? (body.substring(0, 18) + "…") : body;
                timed.add(new TimedLine(i, t, shortBody));
            }
        }
        if (timed.isEmpty()) {
            Toast.makeText(this, "这段记录中没有带时间戳的行，请直接编辑删除", Toast.LENGTH_SHORT).show();
            return;
        }

        final int[] startIdx = {0};
        final int[] endIdx = {timed.size() - 1};
        final String[] allOptions = new String[timed.size()];
        for (int i = 0; i < timed.size(); i++) {
            TimedLine tl = timed.get(i);
            allOptions[i] = tl.timeLabel + (tl.preview.isEmpty() ? "" : ("  " + tl.preview));
        }

        LinearLayout box = column();
        box.setPadding(dp(20), dp(12), dp(20), dp(8));

        TextView guide = label("选择起始与结束两个时间点，将删除该连续时间段内的全部转写文字：", 12.5f, INK_SECONDARY);
        guide.setLineSpacing(dp(3), 1.0f);
        box.addView(guide);

        final Button startBtn = outlineButton("");
        startBtn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        startBtn.setSingleLine(true);
        startBtn.setEllipsize(TextUtils.TruncateAt.END);
        add(box, startBtn, -2, 12);

        final Button endBtn = outlineButton("");
        endBtn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        endBtn.setSingleLine(true);
        endBtn.setEllipsize(TextUtils.TruncateAt.END);
        add(box, endBtn, -2, 8);

        final TextView summaryView = label("", 12.5f, DANGER_INK);
        summaryView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        add(box, summaryView, -2, 12);

        ScrollView previewScroll = new ScrollView(this);
        previewScroll.setBackground(surface(STONE, 12, HAIRLINE));
        final TextView previewView = label("", 12, INK_SECONDARY);
        previewView.setPadding(dp(12), dp(8), dp(12), dp(8));
        previewView.setLineSpacing(dp(3), 1.0f);
        previewScroll.addView(previewView);
        add(box, previewScroll, 130, 6);

        final Runnable refreshPreview = () -> {
            int sIdx = startIdx[0];
            int eIdx = Math.max(sIdx, endIdx[0]);
            endIdx[0] = eIdx;
            TimedLine st = timed.get(sIdx);
            TimedLine ed = timed.get(eIdx);
            startBtn.setText("起始时间：" + st.timeLabel + (st.preview.isEmpty() ? "" : (" · " + st.preview)));
            endBtn.setText("结束时间：" + ed.timeLabel + (ed.preview.isEmpty() ? "" : (" · " + ed.preview)));
            int count = eIdx - sIdx + 1;
            summaryView.setText("将删除 " + st.timeLabel + " 至 " + ed.timeLabel + " 共 " + count + " 条记录");

            int delStartLine = st.lineIndex;
            int delEndLineExclusive = (eIdx + 1 < timed.size()) ? timed.get(eIdx + 1).lineIndex : lines.length;
            StringBuilder sb = new StringBuilder();
            for (int k = delStartLine; k < delEndLineExclusive; k++) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(lines[k]);
                if (sb.length() > 1200) {
                    sb.append("\n…");
                    break;
                }
            }
            previewView.setText(sb.toString());
        };

        startBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("选择起始时间点")
                .setSingleChoiceItems(allOptions, startIdx[0], (d, which) -> {
                    startIdx[0] = which;
                    if (endIdx[0] < which) endIdx[0] = which;
                    refreshPreview.run();
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .show());

        endBtn.setOnClickListener(v -> {
            int offset = startIdx[0];
            int len = timed.size() - offset;
            String[] endOptions = new String[len];
            for (int i = 0; i < len; i++) endOptions[i] = allOptions[offset + i];
            new AlertDialog.Builder(this)
                    .setTitle("选择结束时间点")
                    .setSingleChoiceItems(endOptions, Math.max(0, endIdx[0] - offset), (d, which) -> {
                        endIdx[0] = offset + which;
                        refreshPreview.run();
                        d.dismiss();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });

        refreshPreview.run();

        new AlertDialog.Builder(this)
                .setTitle("按时间段删除")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认删除", (d, w) -> {
                    int sIdx = startIdx[0];
                    int eIdx = Math.max(sIdx, endIdx[0]);
                    int delStartLine = timed.get(sIdx).lineIndex;
                    int delEndLineExclusive = (eIdx + 1 < timed.size()) ? timed.get(eIdx + 1).lineIndex : lines.length;
                    StringBuilder kept = new StringBuilder();
                    for (int k = 0; k < lines.length; k++) {
                        if (k >= delStartLine && k < delEndLineExclusive) continue;
                        if (kept.length() > 0) kept.append("\n");
                        kept.append(lines[k]);
                    }
                    String remaining = kept.toString().trim();
                    localStore.updateAmbientSessionContent(sessionId, remaining);
                    unsavedSessionDrafts.remove(sessionId);
                    Toast.makeText(this, "已删除所选时间段内的 " + (eIdx - sIdx + 1) + " 条记录", Toast.LENGTH_SHORT).show();
                    renderAmbientTranscript(true);
                })
                .show();
    }

    private static String cleanSessionTitle(String title) {
        if (title == null) return "听写记录";
        return title.replaceFirst("\\s*·\\s*[0-9]{2}:[0-9]{2}$", "").trim();
    }

    private static int countNonEmptyLines(String text) {
        if (text == null || text.trim().isEmpty()) return 0;
        int count = 0;
        for (String line : text.split("\\r?\\n")) {
            if (!line.trim().isEmpty()) count++;
        }
        return count;
    }

    private static String buildCollapsedPreview(String text) {
        if (text == null || text.trim().isEmpty()) return "";
        for (String line : text.split("\\r?\\n")) {
            String clean = line.trim().replaceFirst("^\\[[0-9:]+\\]\\s*", "");
            if (!clean.isEmpty()) return clean;
        }
        return "";
    }

    private static String extractShortTimeRange(String snippet, long fallbackMs) {
        if (snippet != null && !snippet.isEmpty()) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[([0-9]{2}:[0-9]{2})(?::[0-9]{2})?\\]").matcher(snippet);
            String first = null, last = null;
            while (m.find()) {
                if (first == null) first = m.group(1);
                last = m.group(1);
            }
            if (first != null && last != null) {
                return first.equals(last) ? first : (first + "–" + last);
            }
        }
        return fallbackMs > 0 ? formatClock(fallbackMs) : "";
    }

    private String extractTimeRange(String dayKey, String snippet) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[([0-9]{2}:[0-9]{2})(?::[0-9]{2})?\\]").matcher(snippet);
        String first = null, last = null;
        while (m.find()) {
            if (first == null) first = m.group(1);
            last = m.group(1);
        }
        if (first != null && last != null) {
            return first.equals(last) ? (dayKey + " " + first) : (dayKey + " " + first + "–" + last);
        }
        return dayKey + " " + formatClock(System.currentTimeMillis());
    }

    private void confirmOrganizeSessionNote(final LocalTodoStore.AmbientSession session, final String text) {
        if (sendingNote) return;
        if (session.organized) {
            Toast.makeText(this, "该段记录已整理过，不可重复编辑或提交", Toast.LENGTH_SHORT).show();
            return;
        }
        if (text == null || text.trim().isEmpty()) {
            Toast.makeText(this, "这段记录没有可整理的文字内容", Toast.LENGTH_SHORT).show();
            return;
        }
        final String fullText = text.trim();
        final String timeRange = extractTimeRange(session.dayKey, fullText);

        new AlertDialog.Builder(this)
                .setTitle("上传整理为独立纪要")
                .setMessage("时间：" + timeRange + "（共 " + fullText.length() + " 字）\n\n上传后将生成独立纪要，并将该段文字标记为「已整理」移至底部（不可再编辑）。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认上传", (d, w) -> submitSessionNoteForOrganize(session.id, fullText, timeRange))
                .show();
    }

    private void submitSessionNoteForOrganize(final long sessionId, final String text, final String timeRange) {
        sendingNote = true;
        ambientStatus.setText("正在上传该段文字整理纪要…");
        String requestId = "note-" + UUID.randomUUID().toString();
        network.execute(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("text", text)
                        .put("request_id", requestId)
                        .put("time_range", timeRange);
                Api.post(endpointOrigin(), "/api/notes/organize", endpointToken(), body);
                localStore.markAmbientSessionOrganized(sessionId);
                if (VoiceRecordingService.activeAmbientSessionId == sessionId) {
                    VoiceRecordingService.activeAmbientSessionId = -1L;
                }
                main.post(() -> {
                    if (isDestroyed()) return;
                    sendingNote = false;
                    expandedSessionIds.remove(sessionId);
                    unsavedSessionDrafts.remove(sessionId);
                    if (activeEditingSessionId == sessionId) activeEditingSessionId = -1L;
                    Toast.makeText(this, "已上传整理纪要，该段已标记为已整理并移至底部", Toast.LENGTH_SHORT).show();
                    renderAmbientTranscript(true);
                    syncNotes(true);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    sendingNote = false;
                    Toast.makeText(this, "上传失败，请检查网络后重试", Toast.LENGTH_SHORT).show();
                    ambientStatus.setText("提交失败，请检查网络后重试。");
                });
            }
        });
    }

    private void syncNotes(boolean quiet) {
        main.removeCallbacks(pendingNotesRefresh);
        String origin = endpointOrigin();
        String token = endpointToken();
        if (origin.isEmpty() || token.isEmpty() || syncingNotes) return;
        syncingNotes = true;
        if (notesMetaView != null && !quiet) notesMetaView.setText("更新中…");
        network.execute(() -> {
            try {
                JSONObject response = Api.get(origin, "/api/notes", token);
                localStore.applyNotes(response);
                main.post(() -> {
                    if (isDestroyed()) return;
                    syncingNotes = false;
                    renderNotesList();
                    if (activeTab == TAB_AMBIENT && ambientSubTab == AMBIENT_SUB_NOTES
                            && !localStore.listPendingNotes().isEmpty()) {
                        main.postDelayed(pendingNotesRefresh, 3000);
                    }
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    syncingNotes = false;
                    renderNotesList();
                });
            }
        });
    }

    private void renderNotesList() {
        if (notesCardsContainer == null) return;
        List<LocalTodoStore.TranscriptNote> notes = localStore.listNotes();
        List<LocalTodoStore.PendingCapture> pending = localStore.listPendingNotes();
        if (ambientSubNotesBtn != null) {
            ambientSubNotesBtn.setText(notes.isEmpty() ? "整理纪要" : "整理纪要 · " + notes.size());
        }
        if (notesMetaView != null) {
            notesMetaView.setText(notes.isEmpty() ? "独立听写纪要（与待办分开）" : "共 " + notes.size() + " 篇整理纪要 · 与待办分开");
        }
        pendingNotesContainer.removeAllViews();
        if (pending.isEmpty()) {
            pendingNotesSection.setVisibility(View.GONE);
        } else {
            pendingNotesSection.setVisibility(View.VISIBLE);
            for (int i = 0; i < pending.size(); i++) {
                LocalTodoStore.PendingCapture cap = pending.get(i);
                LinearLayout row = column();
                if (i > 0) {
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                    lp.topMargin = dp(8);
                    row.setLayoutParams(lp);
                }
                String preview = cap.text.replace('\n', ' ');
                if (preview.length() > 64) preview = preview.substring(0, 64) + "…";
                row.addView(label(preview, 13, INK));
                String statusStr = "failed".equals(cap.state)
                        ? ("整理未完成：" + (cap.error.isEmpty() ? "可点击重试" : cap.error))
                        : ("processing".equals(cap.state) ? "Gemini 正在提炼关键点…" : "已排队，等待整理…");
                LinearLayout metaRow = new LinearLayout(this);
                metaRow.setGravity(Gravity.CENTER_VERTICAL);
                metaRow.addView(label(statusStr, 11.5f, "failed".equals(cap.state) ? DANGER_INK : WARN_INK),
                        new LinearLayout.LayoutParams(0, -2, 1));
                if ("failed".equals(cap.state)) {
                    LinearLayout btns = new LinearLayout(this);
                    btns.setGravity(Gravity.CENTER_VERTICAL);
                    Button retry = pillButton("重试", false);
                    retry.setOnClickListener(v -> retryPendingNote(cap.id));
                    Button del = pillButton("删除", false);
                    del.setTextColor(DANGER_INK);
                    del.setOnClickListener(v -> confirmDeleteFailedCapture(cap.id, true));
                    btns.addView(retry, new LinearLayout.LayoutParams(-2, -2));
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-2, -2);
                    dlp.setMarginStart(dp(6));
                    btns.addView(del, dlp);
                    metaRow.addView(btns, new LinearLayout.LayoutParams(-2, -2));
                }
                add(row, metaRow, -2, 4);
                pendingNotesContainer.addView(row);
            }
        }

        long notesDigest = 17L;
        for (LocalTodoStore.TranscriptNote n : notes) {
            notesDigest = notesDigest * 31L + n.id;
            notesDigest = notesDigest * 31L + (n.title == null ? 0 : n.title.hashCode());
            notesDigest = notesDigest * 31L + (n.summary == null ? 0 : n.summary.length());
            notesDigest = notesDigest * 31L + n.keyPoints.size();
            notesDigest = notesDigest * 31L + (expandedNoteIds.contains(n.id) ? 7L : 3L);
        }
        if (notesDigest == lastRenderedNotesDigest && notesCardsContainer.getChildCount() > 0) {
            return;
        }
        lastRenderedNotesDigest = notesDigest;

        notesCardsContainer.removeAllViews();
        if (notes.isEmpty()) {
            TextView empty = label("暂无整理纪要。\n在「实时转写」录制完成后，点击「整理纪要」即可生成带时间与详尽关键点的独立纪要。", 13.5f, INK_MUTED);
            empty.setGravity(Gravity.CENTER);
            empty.setLineSpacing(dp(4), 1.0f);
            empty.setPadding(dp(12), dp(36), dp(12), dp(36));
            notesCardsContainer.addView(empty);
            return;
        }
        for (int i = 0; i < notes.size(); i++) {
            LocalTodoStore.TranscriptNote note = notes.get(i);
            View card = buildNoteCard(note);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            if (i > 0) lp.topMargin = dp(12);
            notesCardsContainer.addView(card, lp);
        }
    }

    private View buildNoteCard(final LocalTodoStore.TranscriptNote note) {
        final boolean expanded = expandedNoteIds.contains(note.id);
        LinearLayout card = column();
        card.setBackground(surface(CARD, 22, HAIRLINE));
        card.setPadding(dp(18), dp(15), dp(18), dp(15));

        // Tappable header (always visible; collapsed by default)
        LinearLayout headerWrap = column();

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        String timeStr = (note.timeRange != null && !note.timeRange.isEmpty())
                ? note.timeRange : formatBeijingFull(note.createdAt);
        // Shorten cross-midnight same-year ranges (e.g. "2026-12-21 23:42–2026-12-22 00:16" -> "12-21 23:42–12-22 00:16")
        if (timeStr.matches("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}[–-][0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}")) {
            timeStr = timeStr.replaceAll("([0-9]{4})-([0-9]{2}-[0-9]{2})", "$2");
        }
        FrameLayout pillWrap = new FrameLayout(this);
        TextView timePill = label(timeStr, 11f, TAG_I_INK);
        timePill.setBackground(surface(TAG_I_BG, 10, 0));
        timePill.setPadding(dp(8), dp(3), dp(8), dp(3));
        timePill.setSingleLine(true);
        timePill.setEllipsize(TextUtils.TruncateAt.END);
        pillWrap.addView(timePill, new FrameLayout.LayoutParams(-2, -2, Gravity.START | Gravity.CENTER_VERTICAL));
        LinearLayout.LayoutParams pillWrapLp = new LinearLayout.LayoutParams(0, -2, 1);
        pillWrapLp.setMarginEnd(dp(8));
        top.addView(pillWrap, pillWrapLp);

        TextView kpCount = label(note.keyPoints.size() + " 条要点", 11.5f, INK_MUTED);
        kpCount.setSingleLine(true);
        top.addView(kpCount, new LinearLayout.LayoutParams(-2, -2));

        TextView chevron = label(expanded ? "收起 ▴" : "展开 ▾", 11.5f, INK_MUTED);
        chevron.setSingleLine(true);
        LinearLayout.LayoutParams chevLp = new LinearLayout.LayoutParams(-2, -2);
        chevLp.setMarginStart(dp(6));
        top.addView(chevron, chevLp);
        headerWrap.addView(top);

        // Title
        TextView titleView = label(note.title, 15.5f, INK);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setLineSpacing(dp(3), 1.0f);
        if (!expanded) {
            titleView.setMaxLines(2);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
        }
        add(headerWrap, titleView, -2, 8);

        if (!expanded) {
            LinearLayout previewRow = new LinearLayout(this);
            previewRow.setGravity(Gravity.CENTER_VERTICAL);
            String preview = (note.summary != null && !note.summary.isEmpty())
                    ? note.summary
                    : (!note.keyPoints.isEmpty() ? note.keyPoints.get(0) : "");
            TextView prevView = label(preview.isEmpty() ? "" : preview.replace('\n', ' '), 12.5f, INK_SECONDARY);
            prevView.setSingleLine(true);
            prevView.setEllipsize(TextUtils.TruncateAt.END);
            previewRow.addView(prevView, new LinearLayout.LayoutParams(0, -2, 1));
            Button quickCopyNote = pillButton("复制", false);
            quickCopyNote.setMinHeight(dp(25));
            quickCopyNote.setMinimumHeight(dp(25));
            quickCopyNote.setTextSize(11f);
            quickCopyNote.setPadding(dp(9), dp(2), dp(9), dp(2));
            quickCopyNote.setOnClickListener(v -> copyNoteToClipboard(note));
            LinearLayout.LayoutParams qcnLp = new LinearLayout.LayoutParams(-2, -2);
            qcnLp.setMarginStart(dp(8));
            previewRow.addView(quickCopyNote, qcnLp);
            add(headerWrap, previewRow, -2, 6);
        }

        headerWrap.setOnClickListener(v -> {
            if (expandedNoteIds.contains(note.id)) expandedNoteIds.remove(note.id);
            else expandedNoteIds.add(note.id);
            renderNotesList();
        });
        card.addView(headerWrap);

        if (!expanded) {
            return card;
        }

        // Top action bar (always immediately reachable without scrolling)
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        Button srcBtn = pillButton("查看原文", false);
        srcBtn.setOnClickListener(v -> openNoteSourceDialog(note));
        Button copyBtn = pillButton("复制", false);
        copyBtn.setOnClickListener(v -> copyNoteToClipboard(note));
        Button delBtn = pillButton("删除", false);
        delBtn.setTextColor(DANGER_INK);
        delBtn.setOnClickListener(v -> deleteNoteConfirm(note));

        actions.addView(srcBtn, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(-2, -2);
        cpLp.setMarginStart(dp(8));
        actions.addView(copyBtn, cpLp);
        actions.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        actions.addView(delBtn, new LinearLayout.LayoutParams(-2, -2));
        add(card, actions, -2, 10);

        // Combine summary + key points into one clean bounded scrollable body with scrub bar
        StringBuilder bodySb = new StringBuilder();
        if (note.summary != null && !note.summary.isEmpty()) {
            bodySb.append(note.summary.trim());
        }
        if (!note.keyPoints.isEmpty()) {
            if (bodySb.length() > 0) bodySb.append("\n\n");
            for (int i = 0; i < note.keyPoints.size(); i++) {
                if (i > 0) bodySb.append("\n\n");
                bodySb.append("•  ").append(note.keyPoints.get(i));
            }
        }
        String fullBody = bodySb.toString();
        if (!fullBody.isEmpty()) {
            TextView bodyView = label(fullBody, 13.5f, INK);
            bodyView.setBackground(surface(CANVAS, 14, HAIRLINE));
            bodyView.setPadding(dp(13), dp(11), dp(13), dp(11));
            bodyView.setLineSpacing(dp(4), 1.0f);
            bodyView.setTextIsSelectable(true);
            bodyView.setMaxHeight(dp(320));
            bodyView.setVerticalScrollBarEnabled(true);
            bodyView.setMovementMethod(android.text.method.ScrollingMovementMethod.getInstance());
            enableNestedScroll(bodyView);

            if (countNonEmptyLines(fullBody) >= 2) {
                add(card, buildTextScrubBar(bodyView, noteScrollProgress, note.id), -2, 8);
            }
            add(card, bodyView, -2, 6);
        }

        return card;
    }

    private void retryPendingNote(long captureId) {
        network.execute(() -> {
            try {
                Api.post(endpointOrigin(), "/api/captures/" + captureId + "/retry", endpointToken(), new JSONObject());
                main.post(() -> syncNotes(true));
            } catch (Exception ignored) {
            }
        });
    }

    private void confirmDeleteFailedCapture(long captureId, boolean isNote) {
        new AlertDialog.Builder(this)
                .setTitle("删除这条失败记录？")
                .setMessage("删除后将放弃云端整理，且不会影响手机本地已保存的原始听写文字。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> network.execute(() -> {
                    try {
                        Api.post(endpointOrigin(), "/api/captures/" + captureId + "/delete", endpointToken(), new JSONObject());
                        if (isNote) localStore.deletePendingNote(captureId);
                        else localStore.deletePendingCapture(captureId);
                        main.post(() -> {
                            if (isDestroyed()) return;
                            Toast.makeText(this, "已删除该失败记录", Toast.LENGTH_SHORT).show();
                            if (isNote) {
                                lastRenderedNotesDigest = -1L;
                                renderNotesList();
                                syncNotes(true);
                            } else {
                                renderLocalTodoList();
                                syncLatest(true);
                            }
                        });
                    } catch (Exception e) {
                        main.post(() -> {
                            if (!isDestroyed()) {
                                Toast.makeText(this, "删除失败，请检查网络后重试", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                }))
                .show();
    }

    private void copyBodyTextToClipboard(String labelName, String text) {
        String clean = text == null ? "" : text.trim();
        if (clean.isEmpty()) {
            Toast.makeText(this, "当前没有可复制的正文内容", Toast.LENGTH_SHORT).show();
            return;
        }
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText(labelName, clean));
            Toast.makeText(this, "已复制正文（" + clean.length() + " 字）", Toast.LENGTH_SHORT).show();
        }
    }

    private void copyNoteToClipboard(LocalTodoStore.TranscriptNote note) {
        StringBuilder sb = new StringBuilder();
        sb.append(note.title).append("\n时间：").append(note.timeRange).append("\n\n");
        if (!note.summary.isEmpty()) sb.append(note.summary).append("\n\n");
        for (String kp : note.keyPoints) sb.append("- ").append(kp).append("\n");
        copyBodyTextToClipboard("听写纪要", sb.toString());
    }

    private void openNoteSourceDialog(LocalTodoStore.TranscriptNote note) {
        network.execute(() -> {
            try {
                JSONObject src = Api.get(endpointOrigin(), "/api/notes/" + note.id + "/source", endpointToken());
                String raw = src.optString("text", "");
                main.post(() -> {
                    if (isDestroyed()) return;
                    ScrollView sc = new ScrollView(this);
                    TextView tv = label(raw.isEmpty() ? "无原始转写内容" : raw, 14, INK);
                    tv.setLineSpacing(dp(4), 1.0f);
                    tv.setPadding(dp(20), dp(14), dp(20), dp(14));
                    tv.setTextIsSelectable(true);
                    sc.addView(tv);
                    new AlertDialog.Builder(this)
                            .setTitle("原始转写 · " + note.timeRange)
                            .setView(sc)
                            .setNegativeButton("关闭", null)
                            .show();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (notesMetaView != null) notesMetaView.setText("暂无法拉取原始转写");
                });
            }
        });
    }

    private void deleteNoteConfirm(LocalTodoStore.TranscriptNote note) {
        new AlertDialog.Builder(this)
                .setTitle("删除这条纪要？")
                .setMessage(note.title)
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> network.execute(() -> {
                    try {
                        Api.post(endpointOrigin(), "/api/notes/" + note.id + "/delete", endpointToken(), new JSONObject());
                        localStore.deleteNote(note.id);
                        main.post(this::renderNotesList);
                    } catch (Exception ignored) {
                    }
                }))
                .show();
    }

    private void exportAmbientDay() {
        updateCallRecordingCardUi();
        boolean allDays = "ALL".equals(selectedAmbientDay);
        if (!allDays) {
            localStore.importLegacyDayIfNeeded(this, selectedAmbientDay);
        }
        List<LocalTodoStore.AmbientSession> sessions = localStore.listAmbientSessions(selectedAmbientDay);
        if (sessions.isEmpty()) {
            ambientStatus.setText("当前没有可导出的听写记录。");
            return;
        }
        saved.edit().putString("ambient_export_day", selectedAmbientDay).apply();
        String fileTag = allDays ? "全部" : selectedAmbientDay;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_TITLE, "随手待办-听写-" + fileTag + ".txt");
        try {
            startActivityForResult(intent, EXPORT_AMBIENT);
        } catch (android.content.ActivityNotFoundException error) {
            ambientStatus.setText("这台设备暂时无法打开文件保存界面。");
        }
    }

    private void updateCallRecordingCardUi() {
        if (callRecStatusView == null || callRecFolderBtn == null) return;
        boolean authorized = CallRecordingScanner.hasAuthorizedFolder(this);
        boolean autoWatch = CallWatchService.isEnabled(this);
        boolean autoNote = saved.getBoolean("call_auto_organize", true);
        String progress = VoiceRecordingService.callImportStatus;
        if (!authorized) {
            callRecStatusView.setText("平时无需开着常驻听写。完成一次设置后，每次打电话或微信语音都会自动开启双端录音并在挂断后自动转写。");
            callRecFolderBtn.setText("开启自动触发");
            callRecFolderBtn.setBackground(ripple(INK, 16, 0));
            callRecFolderBtn.setTextColor(Color.WHITE);
            if (callAutoNoteBtn != null) callAutoNoteBtn.setVisibility(View.GONE);
        } else {
            if (callAutoNoteBtn != null) {
                callAutoNoteBtn.setVisibility(View.VISIBLE);
                callAutoNoteBtn.setText(autoNote ? "自动纪要：开" : "自动纪要：关");
            }
            String defaultHint = autoWatch
                    ? "通话自动触发运行中（平时不占麦克风，来电/微信通话自动录音并在挂断后转写 · 长按可重配）"
                    : "通话自动触发已暂停（点击下方开启后，打电话/微信语音会自动触发转写）";
            String msg = (progress != null && !progress.isEmpty()) ? progress : defaultHint;
            callRecStatusView.setText(msg);
            callRecFolderBtn.setText(VoiceRecordingService.IMPORTING_CALL.get() ? "转写中…"
                    : (autoWatch ? "自动触发：开" : "自动触发：关"));
            callRecFolderBtn.setBackground(ripple(autoWatch ? INK : CARD, 16, autoWatch ? 0 : HAIRLINE));
            callRecFolderBtn.setTextColor(autoWatch ? Color.WHITE : INK_SECONDARY);
        }
    }

    private void toggleCallAutoOrganize() {
        boolean next = !saved.getBoolean("call_auto_organize", true);
        saved.edit().putBoolean("call_auto_organize", next).apply();
        updateCallRecordingCardUi();
    }

    private void handleCallFolderButton() {
        if (!CallRecordingScanner.hasAuthorizedFolder(this)) {
            promptAuthorizeCallFolder();
            return;
        }
        if (VoiceRecordingService.IMPORTING_CALL.get()) return;
        boolean currentlyOn = CallWatchService.isEnabled(this);
        if (currentlyOn) {
            saved.edit().putBoolean(CallWatchService.PREF_CALL_AUTO_WATCH, false).apply();
            startService(new Intent(this, CallWatchService.class).setAction(CallWatchService.ACTION_STOP));
            VoiceRecordingService.callImportStatus = "";
            updateCallRecordingCardUi();
        } else {
            saved.edit().putBoolean(CallWatchService.PREF_CALL_AUTO_WATCH, true).apply();
            requestPhoneStateIfNeeded();
            CallWatchService.startIfEnabled(this);
            CallTranscribeJobService.schedulePeriodic(this);
            VoiceRecordingService.callImportStatus = "";
            updateCallRecordingCardUi();
            triggerQuietCallScan();
        }
    }

    private void requestPhoneStateIfNeeded() {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_PHONE_STATE}, PHONE_STATE_PERMISSION);
        }
    }

    private void openXiaomiPhoneCallRecordSettings() {
        String[][] candidates = new String[][]{
                {"com.android.phone", "com.android.phone.settings.CallRecordSetting"},
                {"com.android.phone", "com.android.phone.MiuiCallFeaturesSetting"},
                {"com.android.incallui", "com.android.incallui.settings.CallRecordSetting"},
        };
        for (String[] pair : candidates) {
            try {
                Intent it = new Intent().setClassName(pair[0], pair[1]);
                startActivity(it);
                return;
            } catch (Exception ignored) {
            }
        }
        try {
            startActivity(new Intent(Intent.ACTION_DIAL));
        } catch (Exception ignored) {
        }
    }

    private void openXiaomiAppCallRecordSettings() {
        String[][] candidates = new String[][]{
                {"com.android.soundrecorder", "com.android.soundrecorder.SettingActivity"},
                {"com.android.soundrecorder", "com.android.soundrecorder.SoundRecorderPreferenceActivity"},
        };
        for (String[] pair : candidates) {
            try {
                Intent it = new Intent().setClassName(pair[0], pair[1]);
                startActivity(it);
                return;
            } catch (Exception ignored) {
            }
        }
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage("com.android.soundrecorder");
            if (launch != null) {
                startActivity(launch);
                return;
            }
        } catch (Exception ignored) {
        }
        if (callRecStatusView != null) callRecStatusView.setText("请手动打开系统「录音机 → 右上角设置 → 应用通话录音」。");
    }

    private void promptAuthorizeCallFolder() {
        LinearLayout box = column();
        box.setPadding(dp(22), dp(12), dp(22), dp(6));

        TextView step1 = label("① 开启系统自动录音（打任何电话/微信语音都会自动录下双方声音）：", 13, INK);
        step1.setLineSpacing(dp(3), 1.0f);
        box.addView(step1);

        LinearLayout jumpRow = new LinearLayout(this);
        jumpRow.setGravity(Gravity.CENTER_VERTICAL);
        Button jumpPhone = pillButton("去开电话自动录音", false);
        jumpPhone.setOnClickListener(v -> openXiaomiPhoneCallRecordSettings());
        Button jumpWechat = pillButton("去开微信通话录音", false);
        jumpWechat.setOnClickListener(v -> openXiaomiAppCallRecordSettings());
        jumpRow.addView(jumpPhone, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams jwLp = new LinearLayout.LayoutParams(-2, -2);
        jwLp.setMarginStart(dp(8));
        jumpRow.addView(jumpWechat, jwLp);
        add(box, jumpRow, -2, 8);

        TextView step2 = label("② 点下方「授权录音目录」，在自动打开的 MIUI/sound_recorder 底部点「使用此文件夹 → 允许」。\n\n完成后平时无需开启常驻听写，每次通话都会自动监听并在挂断后离线转写 + 生成纪要。", 12.5f, INK_SECONDARY);
        step2.setLineSpacing(dp(3.5f), 1.0f);
        add(box, step2, -2, 14);

        new AlertDialog.Builder(this)
                .setTitle("通话自动开启录音与转写")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("授权录音目录", (d, w) -> launchCallFolderPicker())
                .show();
    }

    private void launchCallFolderPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            Uri initial = Uri.parse("content://com.android.externalstorage.documents/document/primary%3AMIUI%2Fsound_recorder");
            intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, initial);
        } catch (Exception ignored) {
        }
        try {
            startActivityForResult(intent, PICK_CALL_REC_DIR);
        } catch (android.content.ActivityNotFoundException e) {
            if (callRecStatusView != null) callRecStatusView.setText("无法打开系统文件夹选择器。");
        }
    }

    private void pickAudioFileToTranscribe() {
        if (VoiceRecordingService.IMPORTING_CALL.get()) {
            Toast.makeText(this, "当前正在转写音频，请稍候完成", Toast.LENGTH_SHORT).show();
            return;
        }
        if (CallRecordingScanner.hasAuthorizedFolder(this)) {
            openQuickImportDialog();
        } else {
            openSystemAudioFilePicker();
        }
    }

    private void openQuickImportDialog() {
        Toast.makeText(this, "正在读取通话与系统录音列表…", Toast.LENGTH_SHORT).show();
        final android.content.Context appCtx = getApplicationContext();
        network.execute(() -> {
            final List<CallRecordingScanner.AudioEntry> entries = CallRecordingScanner.listRecentRecordings(appCtx, 40);
            main.post(() -> {
                if (isDestroyed()) return;
                if (entries.isEmpty()) {
                    new AlertDialog.Builder(this)
                            .setTitle("快捷导入通话 / 系统录音")
                            .setMessage("在已授权的 MIUI/sound_recorder 目录中暂未找到录音文件。\n\n你可以直接从其他目录手动选择音频文件。")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("从其他目录选择…", (d, w) -> openSystemAudioFilePicker())
                            .show();
                    return;
                }
                String[] labels = new String[entries.size()];
                for (int i = 0; i < entries.size(); i++) {
                    CallRecordingScanner.AudioEntry e = entries.get(i);
                    String when = e.lastModified > 0 ? formatBeijing(e.lastModified / 1000.0) : "";
                    String sizeStr = formatFileSize(e.sizeBytes);
                    labels[i] = when + " · " + sizeStr + "\n" + e.sourceLabel + " · " + e.name;
                }
                new AlertDialog.Builder(this)
                        .setTitle("快捷导入通话 / 系统录音（最新在前）")
                        .setItems(labels, (d, which) -> transcribePickedAudioUri(entries.get(which).uri))
                        .setNeutralButton("从其他目录选择…", (d, w) -> openSystemAudioFilePicker())
                        .setNegativeButton("取消", null)
                        .show();
            });
        });
    }

    private static String formatFileSize(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return Math.max(1L, (bytes + 1023L) / 1024L) + " KB";
    }

    private void openSystemAudioFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        try {
            Uri initial = Uri.parse("content://com.android.externalstorage.documents/document/primary%3AMIUI%2Fsound_recorder%2Fcall_rec");
            intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, initial);
        } catch (Exception ignored) {
        }
        try {
            startActivityForResult(intent, IMPORT_AUDIO_FILE);
        } catch (android.content.ActivityNotFoundException e) {
            if (callRecStatusView != null) callRecStatusView.setText("无法打开音频文件选择器。");
        }
    }

    private void transcribePickedAudioUri(final Uri uri) {
        if (!VoiceRecordingService.IMPORTING_CALL.compareAndSet(false, true)) return;
        VoiceRecordingService.callImportStatus = "正在准备离线转写所选音频…";
        updateCallRecordingCardUi();
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> {
            String displayName = "导入音频";
            long lastMod = System.currentTimeMillis();
            try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int nameIdx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) displayName = c.getString(nameIdx);
                    int modIdx = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                    if (modIdx >= 0 && !c.isNull(modIdx)) lastMod = c.getLong(modIdx);
                }
            } catch (Exception ignored) {
            }
            final String labelName = "音频转写 · " + displayName;
            try {
                AudioFileTranscriber.Result res = AudioFileTranscriber.transcribeToAmbientDetailed(
                        appCtx, uri, labelName, lastMod,
                        (pct, count) -> {
                            VoiceRecordingService.callImportStatus = "正在离线转写音频（" + pct + "% · " + count + "段）…";
                            VoiceRecordingService.ambientVersion++;
                        });
                String sessionContent = res.transcriptText.isEmpty()
                        ? "（该音频未识别出有效人声）" : res.transcriptText;
                LocalTodoStore.getInstance(appCtx).createAmbientSession(
                        res.dayKey, labelName, "import", lastMod, sessionContent, false);
                VoiceRecordingService.callImportStatus = "已完成音频离线转写（共 " + res.segmentsCount + " 段）";
                VoiceRecordingService.ambientVersion++;
            } catch (Exception e) {
                VoiceRecordingService.callImportStatus = "音频转写失败：" + (e.getMessage() == null ? "格式不支持" : e.getMessage());
                VoiceRecordingService.ambientVersion++;
            } finally {
                VoiceRecordingService.IMPORTING_CALL.set(false);
                main.post(() -> {
                    if (!isDestroyed()) {
                        renderAmbientTranscript(true);
                    }
                });
            }
        }, "manual-audio-transcribe").start();
    }

    private void hideKeyboard() {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && getWindow().getDecorView().getWindowToken() != null) {
            imm.hideSoftInputFromWindow(getWindow().getDecorView().getWindowToken(), 0);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == MIC_PERMISSION) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startVoice();
            else voiceStatus.setText("请在系统设置中允许麦克风权限，也可以直接打字。");
        } else if (code == MIC_PERMISSION_AMBIENT) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startAmbientVoice();
            else ambientStatus.setText("请在系统设置中允许麦克风权限后开启常驻听写。");
        } else if (code == PHONE_STATE_PERMISSION) {
            CallWatchService.startIfEnabled(this);
            updateCallRecordingCardUi();
        } else if (code == BLUETOOTH_PERMISSION) {
            if (pendingAmbientStartAfterBt) {
                pendingAmbientStartAfterBt = false;
                startAmbientVoice();
            }
        }
    }

    private void refreshVoice() {
        main.removeCallbacks(voiceRefresh);
        if (!visible) return;
        boolean serviceActive = VoiceRecordingService.active;
        boolean ambientOn = serviceActive && VoiceRecordingService.ambientMode;
        listening = serviceActive && !ambientOn;
        long now = SystemClock.elapsedRealtime();
        if (serviceActive || VoiceRecordingService.error != null) voiceLaunchDeadline = 0;
        if (!serviceActive) {
            stopPressed = false;
            latestVoice = VoiceFiles.latestTranscript(this);
        }
        ending = VoiceRecordingService.finishing || (voiceLaunchDeadline > now);
        transcriptButton.setVisibility(!listening && latestVoice != null ? View.VISIBLE : View.GONE);
        if (ambientOn) {
            voiceStatus.setText("常驻听写运行中，可继续打字或前往「听写」页查看");
        } else if (VoiceRecordingService.finishing || stopPressed) {
            voiceStatus.setText("正在完成转写…");
        } else if (listening && VoiceRecordingService.startedAt > 0) {
            long second = Math.max(0, (now - VoiceRecordingService.startedAt) / 1000);
            String live = VoiceRecordingService.livePartialText;
            String route = VoiceRecordingService.activeRouteLabel.isEmpty()
                    ? "" : (" · " + VoiceRecordingService.activeRouteLabel);
            String timer = String.format(Locale.ROOT, "%02d:%02d:%02d%s · 已转写 %d 段",
                    second / 3600, second / 60 % 60, second % 60, route, VoiceRecordingService.writtenSegments);
            voiceStatus.setText(live != null && !live.isEmpty() ? (timer + "\n" + live) : timer);
        } else if (listening || ending) {
            voiceStatus.setText("正在准备录音…");
        } else {
            if (latestVoice != null && !sending) importTranscript();
            if (VoiceRecordingService.error != null) voiceStatus.setText(VoiceRecordingService.error);
            else if (latestVoice != null) voiceStatus.setText(latestVoice.length() == 0
                    ? "未识别出语音" : "转写已完成，可直接编辑");
            else voiceStatus.setText(VOICE_HINT);
        }

        // Update ambient page status and live transcript view
        if (ambientStatus != null) {
            updateAudioRouteChips();
            if (ambientOn && (VoiceRecordingService.finishing || stopPressed)) {
                ambientStatus.setText("正在收尾并保存最后一段文字…");
            } else if (ambientOn && VoiceRecordingService.startedAt > 0) {
                long sec = Math.max(0, (now - VoiceRecordingService.startedAt) / 1000);
                String stateLabel = VoiceRecordingService.ambientStatusText.isEmpty() ? "持续监听中" : VoiceRecordingService.ambientStatusText;
                String route = (!VoiceRecordingService.inVoiceCall && !VoiceRecordingService.activeRouteLabel.isEmpty())
                        ? ("（" + VoiceRecordingService.activeRouteLabel + "）") : "";
                ambientStatus.setText(String.format(Locale.ROOT, "%s%s · %02d:%02d:%02d · 已实时记录 %d 段",
                        stateLabel, route, sec / 3600, sec / 60 % 60, sec % 60, VoiceRecordingService.writtenSegments));
            } else if (ambientOn || (ending && activeTab == TAB_AMBIENT)) {
                ambientStatus.setText("正在启动常驻听写…");
            } else if (VoiceRecordingService.error != null && activeTab == TAB_AMBIENT) {
                ambientStatus.setText(VoiceRecordingService.error);
            } else {
                ambientStatus.setText("当前未开启 · 一键无弹窗静默开启，不打断蓝牙耳机音乐");
            }
            if (activeTab == TAB_AMBIENT && ambientSubTab == AMBIENT_SUB_LIVE) {
                updateCallRecordingCardUi();
                renderAmbientTranscript(false);
            }
        }
        updateTabStyles();
        updateControls();
        main.postDelayed(voiceRefresh, serviceActive ? 300 : 750);
    }

    private void importTranscript() {
        String session = latestVoice.getParentFile().getName();
        if (session.equals(saved.getString("voice_import", ""))) return;
        try (BufferedReader reader = VoiceFiles.read(latestVoice)) {
            String text = VoiceFiles.page(reader, MAX_DRAFT + 1);
            String existing = draft.getText().toString();
            String separator = existing.isEmpty() || existing.endsWith("\n") ? "" : "\n";
            SharedPreferences.Editor edit = saved.edit().putString("voice_import", session);
            if (!text.isEmpty() && existing.length() + separator.length() + text.length() <= MAX_DRAFT) {
                String combined = existing + separator + text;
                edit.putString("draft", combined).apply();
                draft.setText(combined);
            } else {
                edit.apply();
            }
        } catch (IOException ignored) {
        }
    }

    private void showTranscript() {
        File file = latestVoice;
        if (file == null) return;
        BufferedReader reader;
        try {
            reader = VoiceFiles.read(file);
        } catch (IOException error) {
            voiceStatus.setText("暂时无法读取转写全文");
            return;
        }
        ScrollView scroll = new ScrollView(this);
        TextView page = label("", 15.5f, INK);
        page.setLineSpacing(dp(4), 1.0f);
        page.setPadding(dp(24), dp(12), dp(24), dp(16));
        page.setTextIsSelectable(true);
        scroll.addView(page);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("录音转写")
                .setView(scroll).setNegativeButton("关闭", null)
                .setNeutralButton("导出全文", (view, value) -> exportTranscript(file))
                .setPositiveButton("下一页", null).create();
        dialog.setOnDismissListener(view -> {
            try { reader.close(); } catch (IOException ignored) {}
        });
        dialog.show();
        Button next = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Runnable advance = () -> {
            try {
                String text = VoiceFiles.page(reader, 3500);
                page.setText(text.isEmpty() ? "这段录音未识别出文字。" : text);
                reader.mark(1);
                next.setVisibility(reader.read() < 0 ? View.GONE : View.VISIBLE);
                reader.reset();
                scroll.scrollTo(0, 0);
            } catch (IOException error) {
                next.setVisibility(View.GONE);
                page.setText("无法读取转写文字。");
            }
        };
        next.setOnClickListener(view -> advance.run());
        advance.run();
    }

    private void exportTranscript(File file) {
        if (!saved.edit().putString("voice_export", file.getParentFile().getName()).commit()) {
            voiceStatus.setText("无法开始导出转写全文");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, "随手待办-录音转写.txt");
        try {
            startActivityForResult(intent, EXPORT_TRANSCRIPT);
        } catch (android.content.ActivityNotFoundException error) {
            voiceStatus.setText("这台设备暂时无法打开文件保存界面");
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQUEST_MEDIA_PROJECTION) {
            boolean liveAttach = pendingLiveAttachProjection;
            pendingLiveAttachProjection = false;
            if (result == RESULT_OK && data != null) {
                if (liveAttach && VoiceRecordingService.active && VoiceRecordingService.ambientMode) {
                    Intent attach = new Intent(this, VoiceRecordingService.class)
                            .setAction(VoiceRecordingService.ATTACH_PROJECTION)
                            .putExtra(VoiceRecordingService.EXTRA_PROJECTION_CODE, result)
                            .putExtra(VoiceRecordingService.EXTRA_PROJECTION_DATA, data);
                    startForegroundService(attach);
                } else {
                    launchAmbientService(result, data);
                }
            } else {
                saved.edit().putBoolean(VoiceRecordingService.PREF_CAPTURE_INTERNAL, false).apply();
                updateAudioRouteChips();
                if (!liveAttach) {
                    launchAmbientService(0, null);
                }
            }
            return;
        }
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        if (code == PICK_CALL_REC_DIR) {
            Uri treeUri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
            }
            CallRecordingScanner.saveAuthorizedFolder(this, treeUri);
            saved.edit().putBoolean(CallWatchService.PREF_CALL_AUTO_WATCH, true).apply();
            requestPhoneStateIfNeeded();
            CallWatchService.startIfEnabled(this);
            CallTranscribeJobService.schedulePeriodic(this);
            VoiceRecordingService.callImportStatus = "通话自动触发已开启！后续来电与微信语音将自动转写并生成纪要。";
            updateCallRecordingCardUi();
            triggerQuietCallScan();
            return;
        }
        if (code == IMPORT_AUDIO_FILE) {
            transcribePickedAudioUri(data.getData());
            return;
        }
        if (code == EXPORT_AMBIENT) {
            final String day = saved.getString("ambient_export_day", "");
            if (!"ALL".equals(day) && !day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return;
            final Uri destination = data.getData();
            network.execute(() -> {
                String feedback = "已导出当天分段听写全文。";
                try (OutputStream output = getContentResolver().openOutputStream(destination, "w")) {
                    if (output == null) throw new IOException("无法写入目标文件");
                    List<LocalTodoStore.AmbientSession> list = localStore.listAmbientSessions(day);
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < list.size(); i++) {
                        LocalTodoStore.AmbientSession s = list.get(i);
                        if (i > 0) sb.append("\n\n");
                        sb.append("=== ").append(s.title)
                                .append(s.organized ? " [已整理]" : " [未整理]").append(" ===\n")
                                .append(s.content);
                    }
                    output.write(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (IOException | SecurityException error) {
                    feedback = "导出失败，转写全文仍保留在手机。";
                }
                String message = feedback;
                main.post(() -> {
                    if (!isDestroyed() && ambientStatus != null) ambientStatus.setText(message);
                });
            });
            return;
        }
        File sourceFile;
        boolean isAmbient = false;
        if (code == EXPORT_TRANSCRIPT) {
            String session = saved.getString("voice_export", "");
            if (!session.matches("[0-9]+-[0-9a-f-]{36}")) return;
            sourceFile = new File(new File(new File(getFilesDir(), "voice"), session), "transcript.txt");
        } else {
            return;
        }
        File file = sourceFile;
        Uri destination = data.getData();
        network.execute(() -> {
            String feedback = isAmbient ? "已导出当天听写全文。" : "已导出完整转写。";
            try (FileInputStream input = new FileInputStream(file);
                 OutputStream output = getContentResolver().openOutputStream(destination, "w")) {
                if (output == null) throw new IOException("无法写入目标文件");
                byte[] bytes = new byte[8192];
                for (int count; (count = input.read(bytes)) != -1; ) output.write(bytes, 0, count);
            } catch (IOException | SecurityException error) {
                feedback = "导出失败，转写全文仍保留在手机。";
            }
            String message = feedback;
            main.post(() -> {
                if (!isDestroyed()) {
                    if (isAmbient && ambientStatus != null) ambientStatus.setText(message);
                    else sendStatus.setText(message);
                }
            });
        });
    }

    private void sendDraft() {
        String text = draft.getText().toString().trim();
        if (text.isEmpty()) return;
        String requestId = pendingDraftMatches(text)
                ? saved.getString("request", "") : UUID.randomUUID().toString();
        main.removeCallbacks(polling);
        sending = true;
        sendStatus.setText("");
        jumpListButton.setVisibility(View.GONE);
        updateControls();
        network.execute(() -> {
            try {
                if (!saved.edit().putString("request", requestId).putString("pending_text", text).commit()) {
                    throw new Api.Failure(0, "暂无法保存草稿状态，请稍后重试。");
                }
                JSONObject body = new JSONObject().put("text", text).put("request_id", requestId);
                JSONObject response = Api.post(endpointOrigin(), "/api/captures", endpointToken(), body);
                long captureId = response.optLong("id", 0);
                String state = response.optString("state");
                if (captureId <= 0 || !("queued".equals(state) || "processing".equals(state)
                        || "done".equals(state) || "failed".equals(state))) {
                    throw new Api.Failure(0, "发送未确认，草稿已保留，可重试。");
                }
                main.post(() -> {
                    if (isDestroyed()) return;
                    sending = false;
                    saved.edit().remove("pending_text").remove("request")
                            .putLong("latest", captureId).putString("draft", "").apply();
                    draft.setText("");
                    voiceStatus.setText(VOICE_HINT);
                    showState(response);
                    updateControls();
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    sending = false;
                    sendStatus.setText("网络暂不可用，草稿已保留，可重试。");
                    updateControls();
                });
            }
        });
    }

    private boolean pendingDraftMatches(String text) {
        return !saved.getString("request", "").isEmpty()
                && text.equals(saved.getString("pending_text", ""));
    }

    private void checkLatest() {
        if (!visible || checking || sending || !saved.getString("request", "").isEmpty()) return;
        long id = saved.getLong("latest", 0);
        if (id == 0) return;
        checking = true;
        network.execute(() -> {
            try {
                JSONObject result = Api.get(endpointOrigin(), "/api/captures/" + id, endpointToken());
                main.post(() -> {
                    checking = false;
                    if (canShowProgress(id)) showState(result);
                });
            } catch (Exception error) {
                main.post(() -> {
                    checking = false;
                    if (canShowProgress(id)) {
                        sendStatus.setText("已提交，稍后可在待办中查看结果。");
                        if (!(error instanceof Api.Failure) || ((Api.Failure) error).status != 404) {
                            main.postDelayed(polling, 8000);
                        }
                    }
                });
            }
        });
    }

    private boolean canShowProgress(long id) {
        return visible && !sending && saved.getString("request", "").isEmpty()
                && id == saved.getLong("latest", 0);
    }

    private void showState(JSONObject value) {
        main.removeCallbacks(polling);
        switch (value.optString("state")) {
            case "done":
                int created = value.optInt("created_count", value.optInt("count"));
                int reused = value.optInt("reused_count");
                String progress = created > 0 ? "新增 " + created + " 条待办" : "";
                if (reused > 0) progress += (created > 0 ? "，" : "") + "补充 " + reused + " 条已有待办";
                sendStatus.setText(progress.isEmpty() ? "已整理完成" : progress);
                jumpListButton.setVisibility(View.VISIBLE);
                syncLatest(true);
                break;
            case "failed":
                sendStatus.setText("已记录，整理暂未完成，可在待办中重试");
                jumpListButton.setVisibility(View.VISIBLE);
                syncLatest(true);
                break;
            default:
                sendStatus.setText("已提交，正在整理…");
                if (visible) main.postDelayed(polling, 1800);
        }
    }

    private void updateControls() {
        boolean ambientOn = VoiceRecordingService.active && VoiceRecordingService.ambientMode;
        mic.setEnabled(!ending && !sending && !stopPressed && !ambientOn);
        String recordingAction = ambientOn ? "听写运行中"
                : (stopPressed || VoiceRecordingService.finishing) ? "完成转写"
                : listening ? "结束录音" : ending ? "准备中" : "开始录音";
        mic.setContentDescription(recordingAction);
        micCaption.setText(recordingAction);
        if (mic.getDrawable() == null || mic.isActivated() != listening) {
            mic.setActivated(listening);
            mic.setImageResource(listening ? R.drawable.ic_stop : R.drawable.ic_mic);
            mic.setBackground(ripple(listening ? REC_ACTIVE : INK, 36, 0));
            mic.setImageTintList(ColorStateList.valueOf(Color.WHITE));
            micHalo.setBackground(surface(listening ? REC_HALO : STONE, 45, 0));
        }
        if (ambientToggleBtn != null) {
            ambientToggleBtn.setEnabled(!ending && !stopPressed && !listening);
            ambientToggleBtn.setText(ambientOn ? "关闭常驻听写" : "开启常驻听写");
            ambientToggleBtn.setBackground(ripple(ambientOn ? REC_ACTIVE : INK, 25, 0));
            ambientToggleBtn.setTextColor(Color.WHITE);
        }
        draftCount.setText(draft.length() + " / " + MAX_DRAFT);
        String text = draft.getText().toString().trim();
        send.setText(sending ? "发送中…" : pendingDraftMatches(text) ? "重试发送" : "确认发送");
        send.setEnabled(!sending && !listening && !text.isEmpty());
        draft.setEnabled(!sending && !listening);
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        dateCaption.setText(formatTodayHeader());
        if (saved.getBoolean("ambient_listening_on", false)
                && !VoiceRecordingService.active
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            launchAmbientService(0, null);
        }
        refreshVoice();
        checkLatest();
        renderLocalTodoList();
        syncLatest(true);
    }

    @Override
    protected void onStop() {
        visible = false;
        main.removeCallbacks(polling);
        main.removeCallbacks(voiceRefresh);
        main.removeCallbacks(pendingSyncRefresh);
        main.removeCallbacks(pendingNotesRefresh);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        network.shutdownNow();
        super.onDestroy();
    }

    private static String formatTodayHeader() {
        TimeZone tz = TimeZone.getTimeZone("Asia/Shanghai");
        Calendar cal = Calendar.getInstance(tz);
        String[] weekdays = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
        return (cal.get(Calendar.MONTH) + 1) + "月" + cal.get(Calendar.DAY_OF_MONTH) + "日 · "
                + weekdays[cal.get(Calendar.DAY_OF_WEEK) - 1];
    }

    private static String formatBeijing(double epochSeconds) {
        long ms = Math.round(epochSeconds * 1000.0);
        TimeZone tz = TimeZone.getTimeZone("Asia/Shanghai");
        Calendar now = Calendar.getInstance(tz);
        Calendar then = Calendar.getInstance(tz);
        then.setTimeInMillis(ms);
        String pattern = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) ? "MM-dd HH:mm" : "yyyy-MM-dd HH:mm";
        SimpleDateFormat fmt = new SimpleDateFormat(pattern, Locale.ROOT);
        fmt.setTimeZone(tz);
        return fmt.format(new Date(ms));
    }

    private static String formatBeijingFull(double epochSeconds) {
        long ms = Math.round(epochSeconds * 1000.0);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return fmt.format(new Date(ms));
    }

    private static String formatClock(long epochMillis) {
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return fmt.format(new Date(epochMillis));
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView label(String value, float size, int color) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        return label;
    }

    private Button primaryButton(String text) {
        Button button = new Button(this);
        button.setMinHeight(dp(50));
        button.setMinimumHeight(dp(50));
        button.setStateListAnimator(null);
        button.setText(text);
        button.setTextSize(15);
        button.setLetterSpacing(0.04f);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setAllCaps(false);
        button.setPadding(dp(18), dp(10), dp(18), dp(10));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled}, surface(STONE_DISABLED, 25, 0));
        states.addState(new int[]{}, ripple(INK, 25, 0));
        button.setBackground(states);
        button.setTextColor(new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{INK_MUTED, Color.WHITE}));
        return button;
    }

    private Button outlineButton(String text) {
        Button button = new Button(this);
        button.setMinHeight(dp(44));
        button.setMinimumHeight(dp(44));
        button.setStateListAnimator(null);
        button.setText(text);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setPadding(dp(16), dp(8), dp(16), dp(8));
        button.setBackground(ripple(CARD, 22, HAIRLINE));
        button.setTextColor(INK);
        return button;
    }

    private Button pillButton(String text, boolean solid) {
        Button button = new Button(this);
        button.setMinHeight(dp(32));
        button.setMinimumHeight(dp(32));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setSingleLine(true);
        button.setStateListAnimator(null);
        button.setText(text);
        button.setTextSize(12f);
        button.setTypeface(Typeface.create(solid ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        button.setAllCaps(false);
        button.setPadding(dp(11), dp(5), dp(11), dp(5));
        button.setBackground(ripple(solid ? INK : CARD, 16, solid ? 0 : HAIRLINE));
        button.setTextColor(solid ? Color.WHITE : INK_SECONDARY);
        return button;
    }

    private Button tabButton(String text) {
        Button button = new Button(this);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setStateListAnimator(null);
        button.setText(text);
        button.setTextSize(13.5f);
        button.setLetterSpacing(0.03f);
        button.setAllCaps(false);
        button.setPadding(dp(8), dp(4), dp(8), dp(4));
        return button;
    }

    private Button chipButton(String text) {
        Button button = new Button(this);
        button.setMinHeight(dp(29));
        button.setMinimumHeight(dp(29));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setSingleLine(true);
        button.setStateListAnimator(null);
        button.setText(text);
        button.setTextSize(12);
        button.setAllCaps(false);
        button.setPadding(dp(12), dp(4), dp(12), dp(4));
        return button;
    }

    private void addChip(LinearLayout row, Button chip, boolean marginStart) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        if (marginStart) params.setMarginStart(dp(6));
        row.addView(chip, params);
    }

    private void styleChip(Button chip, boolean selected) {
        chip.setBackground(ripple(selected ? INK : STONE, 15, 0));
        chip.setTextColor(selected ? Color.WHITE : INK_SECONDARY);
        chip.setTypeface(Typeface.create(selected ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
    }

    private GradientDrawable circleCheck(boolean checked) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        if (checked) {
            drawable.setColor(INK);
        } else {
            drawable.setColor(CARD);
            drawable.setStroke(Math.max(2, dp(1.5f)), RING_CHECK);
        }
        return drawable;
    }

    private RippleDrawable ripple(int fill, int radius, int border) {
        return new RippleDrawable(ColorStateList.valueOf(0x161c1b1a), surface(fill, radius, border), null);
    }

    private GradientDrawable surface(int fill, int radius, int border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (border != 0) drawable.setStroke(dp(1), border);
        return drawable;
    }

    private void add(LinearLayout host, View view, int height, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, height < 0 ? height : dp(height));
        params.topMargin = dp(gap);
        host.addView(view, params);
    }

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
