package dev.hypervh.mi;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentCallbacks2;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final String ASSET_MTZ_NAME = VietHoaGuard.ASSET_MTZ_NAME;
    private static final int REQ_STORAGE_LEGACY = 2001;
    private static final int REQ_POST_NOTIFICATIONS = 2002;
    private static final int REQ_GUARD_NOTIFICATIONS = 2003;

    private static final ExecutorService executor = VietHoaGuard.sharedExecutor();
    private static final ExecutorService updateExecutor = VietHoaGuard.sharedExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static volatile WeakReference<MainActivity> activeActivity;
    private static volatile boolean globalBusy = false;
    private static volatile String lastBannerMessage = "";
    private static volatile boolean lastBannerError = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private File bundledMtzFile;
    private File stagingDir;
    private String expectedSha256 = "";
    private String bundledThemeId = "";
    private String bundledMtzSha1 = "";
    private boolean themeReady = false;
    private boolean busy = false;
    private boolean updating = false;
    private String lastInstalledThemeId = "";
    private AppUpdater.UpdateInfo pendingUpdate;
    private AppUpdater.VerifiedUpdate verifiedUpdate;
    private String promptedUpdateTag = "";
    private boolean waitingInstallPermission = false;
    private boolean receiverRegistered = false;
    private boolean guardReceiverRegistered = false;
    private boolean updatingGuardSwitch = false;
    private VietHoaGuard.LiveStatus latestGuardStatus;

    private ScrollView rootScrollView;
    private LinearLayout updateCard;
    private TextView updateTitleView;
    private TextView updateNotesView;
    private ProgressBar updateProgressBar;
    private Button updateActionBtn;

    private TextView themeTitleView;
    private TextView themeMetaView;
    private TextView statusPillView;
    private TextView statusHintView;
    private TextView guardStatusPillView;
    private TextView guardHintView;
    private Button guardActionBtn;
    private Switch autoKeepSwitch;
    private TextView resultView;
    private ProgressBar progressBar;
    private Button connActionBtn;
    private Button installBtn;
    private Button saveMtzBtn;
    private Button openThemeBtn;
    private Button localeBtn;
    private Button resetBtn;
    private Button checkUpdateBtn;

    private int colorBg;
    private int colorCard;
    private int colorBorder;
    private int colorText;
    private int colorMuted;
    private int colorAccent;
    private int colorOkBg;
    private int colorOkText;
    private int colorWarnBg;
    private int colorWarnText;
    private int colorErrBg;
    private int colorErrText;

    private final LocalAdbManager.Listener localAdbListener = state -> runOnUiThread(() -> {
        if (!isFinishing() && !isDestroyed()) {
            refreshConnectionStatus();
        }
    });

    private static void postToActiveUi(Consumer<MainActivity> action) {
        MAIN_HANDLER.post(() -> {
            WeakReference<MainActivity> ref = activeActivity;
            MainActivity act = ref != null ? ref.get() : null;
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                action.accept(act);
            }
        });
    }

    private final BroadcastReceiver installResultReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handleInstallResult(intent);
        }
    };

    private final BroadcastReceiver guardStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshGuardCardAsync();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initPalette();

        bundledMtzFile = VietHoaGuard.getBundledMtzFile(this);
        stagingDir = VietHoaGuard.getStagingDir(this);
        lastInstalledThemeId = VietHoaGuard.getLastInstalledThemeId(this);

        activeActivity = new WeakReference<>(this);
        setContentView(buildContentView());
        if (globalBusy) {
            setBusy(true);
        }
        if (!lastBannerMessage.isEmpty()) {
            showMessage(lastBannerMessage, lastBannerError);
        }

        IntentFilter installFilter = new IntentFilter(AppUpdater.ACTION_INSTALL_RESULT);
        IntentFilter guardFilter = new IntentFilter(VietHoaGuard.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(installResultReceiver, installFilter, Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(guardStateReceiver, guardFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiverLegacy(installResultReceiver, installFilter);
            registerReceiverLegacy(guardStateReceiver, guardFilter);
        }
        receiverRegistered = true;
        guardReceiverRegistered = true;

        VietHoaGuard.syncRuntime(this);

        refreshConnectionStatus();
        refreshGuardCardAsync();
        prepareBundledAsset();
        updateExecutor.execute(() -> AppUpdater.cleanUpdateCache(MainActivity.this));
        mainHandler.postDelayed(() -> runUpdateCheck(false), 500);
    }

    @Override
    protected void onStart() {
        super.onStart();
        LocalAdbManager.getInstance().start(this, localAdbListener);
    }

    @Override
    protected void onStop() {
        LocalAdbManager.getInstance().stop(localAdbListener);
        if (!busy && !updating) {
            VietHoaGuard.trimMemoryAsync();
        }
        super.onStop();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && !busy && !updating) {
            VietHoaGuard.trimMemoryAsync();
        }
    }

    private void registerReceiverLegacy(BroadcastReceiver receiver, IntentFilter filter) {
        registerReceiver(receiver, filter);
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeActivity = new WeakReference<>(this);
        if (busy != globalBusy) {
            setBusy(globalBusy);
        }
        if (!lastBannerMessage.isEmpty()) {
            showMessage(lastBannerMessage, lastBannerError);
        }
        LocalAdbManager.getInstance().probeAsync(this);
        VietHoaGuard.syncRuntime(this);
        refreshConnectionStatus();
        refreshGuardCardAsync();
        if (waitingInstallPermission
            && !updating
            && verifiedUpdate != null
            && verifiedUpdate.apkFile.isFile()) {
            waitingInstallPermission = false;
            if (getPackageManager().canRequestPackageInstalls()) {
                startInAppInstall(verifiedUpdate);
            } else {
                updateActionBtn.setEnabled(true);
                updateActionBtn.setText("Cấp quyền & Cài đặt");
                updateNotesView.setText(
                    "Chưa bật quyền cài đặt từ nguồn này. Nhấn lại để cấp quyền và cài trong app."
                );
                showMessage(
                    "Chưa bật quyền cài đặt từ nguồn này. Nhấn lại để cấp quyền và cài trong app.",
                    true
                );
            }
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            receiverRegistered = false;
            try {
                unregisterReceiver(installResultReceiver);
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (guardReceiverRegistered) {
            guardReceiverRegistered = false;
            try {
                unregisterReceiver(guardStateReceiver);
            } catch (IllegalArgumentException ignored) {
            }
        }
        LocalAdbManager.getInstance().stop(localAdbListener);
        WeakReference<MainActivity> ref = activeActivity;
        if (ref != null && ref.get() == this) {
            activeActivity = null;
        }
        super.onDestroy();
    }

    private void initPalette() {
        int nightMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        boolean dark = nightMode == Configuration.UI_MODE_NIGHT_YES;
        if (dark) {
            colorBg = Color.parseColor("#0D1218");
            colorCard = Color.parseColor("#161E27");
            colorBorder = Color.parseColor("#25303E");
            colorText = Color.parseColor("#F1F5F9");
            colorMuted = Color.parseColor("#94A3B8");
            colorAccent = Color.parseColor("#3B82F6");
            colorOkBg = Color.parseColor("#0F2E22");
            colorOkText = Color.parseColor("#4ADE80");
            colorWarnBg = Color.parseColor("#2E2410");
            colorWarnText = Color.parseColor("#FACC15");
            colorErrBg = Color.parseColor("#2F1418");
            colorErrText = Color.parseColor("#F87171");
        } else {
            colorBg = Color.parseColor("#F3F5F8");
            colorCard = Color.parseColor("#FFFFFF");
            colorBorder = Color.parseColor("#E2E8F0");
            colorText = Color.parseColor("#0F172A");
            colorMuted = Color.parseColor("#64748B");
            colorAccent = Color.parseColor("#1D4ED8");
            colorOkBg = Color.parseColor("#DCFCE7");
            colorOkText = Color.parseColor("#166534");
            colorWarnBg = Color.parseColor("#FEF9C3");
            colorWarnText = Color.parseColor("#854D0E");
            colorErrBg = Color.parseColor("#FEE2E2");
            colorErrText = Color.parseColor("#991B1B");
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()
        ));
    }

    private GradientDrawable roundedBox(int fill, int stroke, int strokeDp, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(radiusDp));
        d.setColor(fill);
        if (strokeDp > 0) {
            d.setStroke(dp(strokeDp), stroke);
        }
        return d;
    }

    private View buildContentView() {
        ScrollView scroll = new ScrollView(this);
        rootScrollView = scroll;
        scroll.setBackgroundColor(colorBg);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(22), dp(18), dp(28));
        scroll.addView(root);

        applySystemBarInsets(root);

        // Header
        TextView title = new TextView(this);
        title.setText("HyperOS Việt Hoá");
        title.setTextColor(colorText);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        String deviceLine = "Tác giả: @phamtrihien  •  "
            + Build.MANUFACTURER + " " + Build.MODEL
            + "  •  Android " + Build.VERSION.RELEASE;
        TextView sub = new TextView(this);
        sub.setText(deviceLine);
        sub.setTextColor(colorMuted);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams subLp = matchWrap();
        subLp.topMargin = dp(4);
        subLp.bottomMargin = dp(16);
        root.addView(sub, subLp);

        // Update banner card (visible when a newer version is available)
        updateCard = new LinearLayout(this);
        updateCard.setOrientation(LinearLayout.VERTICAL);
        updateCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        updateCard.setBackground(roundedBox(colorOkBg, colorOkText, 1, 16));
        updateCard.setVisibility(View.GONE);

        updateTitleView = new TextView(this);
        updateTitleView.setTextColor(colorOkText);
        updateTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        updateTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        updateCard.addView(updateTitleView);

        updateNotesView = new TextView(this);
        updateNotesView.setTextColor(colorText);
        updateNotesView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams unLp = matchWrap();
        unLp.topMargin = dp(4);
        updateCard.addView(updateNotesView, unLp);

        updateProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        updateProgressBar.setMax(100);
        updateProgressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams upLp = matchWrap();
        upLp.topMargin = dp(8);
        updateCard.addView(updateProgressBar, upLp);

        updateActionBtn = new Button(this);
        updateActionBtn.setAllCaps(false);
        updateActionBtn.setText("Cập nhật trong app");
        updateActionBtn.setTextColor(Color.WHITE);
        updateActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        updateActionBtn.setTypeface(Typeface.DEFAULT_BOLD);
        updateActionBtn.setBackground(roundedBox(colorAccent, 0, 0, 10));
        updateActionBtn.setOnClickListener(v -> onUpdateActionClicked());
        LinearLayout.LayoutParams uaLp = matchWrap();
        uaLp.topMargin = dp(10);
        updateCard.addView(updateActionBtn, uaLp);

        root.addView(updateCard, cardParams());

        // Card 1: Bundled theme info
        LinearLayout themeCard = createCard();
        themeCard.addView(sectionLabel("Gói giao diện tích hợp"));
        themeTitleView = new TextView(this);
        themeTitleView.setText("Đang kiểm tra gói giao diện...");
        themeTitleView.setTextColor(colorText);
        themeTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        themeTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams ttLp = matchWrap();
        ttLp.topMargin = dp(6);
        themeCard.addView(themeTitleView, ttLp);

        themeMetaView = new TextView(this);
        themeMetaView.setText("Giữ nguyên giao diện, biểu tượng và phông chữ mặc định Xiaomi");
        themeMetaView.setTextColor(colorMuted);
        themeMetaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams tmLp = matchWrap();
        tmLp.topMargin = dp(4);
        themeCard.addView(themeMetaView, tmLp);
        root.addView(themeCard, cardParams());

        // Card 2: Connection status
        LinearLayout connCard = createCard();
        connCard.addView(sectionLabel("Kết nối cài đặt"));

        LinearLayout pillRow = new LinearLayout(this);
        pillRow.setOrientation(LinearLayout.HORIZONTAL);
        pillRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams prLp = matchWrap();
        prLp.topMargin = dp(8);
        connCard.addView(pillRow, prLp);

        statusPillView = new TextView(this);
        statusPillView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusPillView.setTypeface(Typeface.DEFAULT_BOLD);
        statusPillView.setPadding(dp(12), dp(6), dp(12), dp(6));
        pillRow.addView(statusPillView);

        View spacer = new View(this);
        pillRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        connActionBtn = createOutlineButton("Ghép nối");
        connActionBtn.setPadding(dp(14), dp(6), dp(14), dp(6));
        connActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        connActionBtn.setOnClickListener(v -> onConnectionActionClicked());
        pillRow.addView(connActionBtn);

        statusHintView = new TextView(this);
        statusHintView.setTextColor(colorMuted);
        statusHintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams shLp = matchWrap();
        shLp.topMargin = dp(8);
        connCard.addView(statusHintView, shLp);

        root.addView(connCard, cardParams());

        // Card 3: Background Vietnamese localization guard
        LinearLayout guardCard = createCard();
        guardCard.addView(sectionLabel("Tự động giữ Việt hoá"));

        LinearLayout guardStatusRow = new LinearLayout(this);
        guardStatusRow.setOrientation(LinearLayout.HORIZONTAL);
        guardStatusRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams gsrLp = matchWrap();
        gsrLp.topMargin = dp(8);
        guardCard.addView(guardStatusRow, gsrLp);

        guardStatusPillView = new TextView(this);
        guardStatusPillView.setText("Đang kiểm tra trạng thái...");
        guardStatusPillView.setTextColor(colorMuted);
        guardStatusPillView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        guardStatusPillView.setTypeface(Typeface.DEFAULT_BOLD);
        guardStatusPillView.setPadding(dp(12), dp(6), dp(12), dp(6));
        guardStatusPillView.setBackground(roundedBox(colorBg, colorBorder, 1, 10));
        guardStatusRow.addView(guardStatusPillView);

        View guardSpacer = new View(this);
        guardStatusRow.addView(guardSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        guardActionBtn = createOutlineButton("Áp dụng lại");
        guardActionBtn.setPadding(dp(14), dp(6), dp(14), dp(6));
        guardActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        guardActionBtn.setVisibility(View.GONE);
        guardActionBtn.setOnClickListener(v -> onGuardActionClicked());
        guardStatusRow.addView(guardActionBtn);

        LinearLayout switchRow = new LinearLayout(this);
        switchRow.setOrientation(LinearLayout.HORIZONTAL);
        switchRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams swRowLp = matchWrap();
        swRowLp.topMargin = dp(10);
        guardCard.addView(switchRow, swRowLp);

        TextView switchLabel = new TextView(this);
        switchLabel.setText("Chạy ngầm tự động Việt hoá lại");
        switchLabel.setTextColor(colorText);
        switchLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        switchLabel.setTypeface(Typeface.DEFAULT_BOLD);
        switchRow.addView(
            switchLabel,
            new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        );

        autoKeepSwitch = new Switch(this);
        autoKeepSwitch.setChecked(VietHoaGuard.isAutoKeepEnabled(this));
        autoKeepSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            if (!updatingGuardSwitch) {
                onAutoKeepToggled(isChecked);
            }
        });
        switchRow.addView(autoKeepSwitch);

        guardHintView = new TextView(this);
        guardHintView.setText("Tự theo dõi và áp dụng lại Tiếng Việt khi hệ thống đặt về mặc định.");
        guardHintView.setTextColor(colorMuted);
        guardHintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams ghLp = matchWrap();
        ghLp.topMargin = dp(6);
        guardCard.addView(guardHintView, ghLp);

        root.addView(guardCard, cardParams());

        // Primary Install Button
        installBtn = new Button(this);
        installBtn.setAllCaps(false);
        installBtn.setText("Cài đặt & Áp dụng Việt hoá");
        installBtn.setTextColor(Color.WHITE);
        installBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        installBtn.setTypeface(Typeface.DEFAULT_BOLD);
        installBtn.setBackground(roundedBox(colorAccent, 0, 0, 14));
        installBtn.setMinimumHeight(dp(52));
        installBtn.setEnabled(false);
        installBtn.setAlpha(0.55f);
        installBtn.setOnClickListener(v -> onInstallClicked());
        LinearLayout.LayoutParams ibLp = matchWrap();
        ibLp.topMargin = dp(6);
        root.addView(installBtn, ibLp);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbLp = matchWrap();
        pbLp.topMargin = dp(10);
        root.addView(progressBar, pbLp);

        resultView = new TextView(this);
        resultView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        resultView.setPadding(dp(14), dp(10), dp(14), dp(10));
        resultView.setVisibility(View.GONE);
        LinearLayout.LayoutParams rvLp = matchWrap();
        rvLp.topMargin = dp(10);
        root.addView(resultView, rvLp);

        // Secondary actions row
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arLp = matchWrap();
        arLp.topMargin = dp(12);
        root.addView(actionRow, arLp);

        saveMtzBtn = createOutlineButton("Lưu file .mtz");
        saveMtzBtn.setOnClickListener(v -> onSaveMtzClicked());
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        b1.rightMargin = dp(6);
        actionRow.addView(saveMtzBtn, b1);

        openThemeBtn = createOutlineButton("Mở Chủ đề");
        openThemeBtn.setOnClickListener(v -> onOpenThemeClicked());
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        b2.leftMargin = dp(6);
        actionRow.addView(openThemeBtn, b2);

        localeBtn = createOutlineButton("Đặt Tiếng Việt (vi-VN)");
        localeBtn.setOnClickListener(v -> onSetLocaleClicked());
        LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44)
        );
        lbLp.topMargin = dp(10);
        root.addView(localeBtn, lbLp);

        resetBtn = createOutlineButton("Khôi phục cấu hình gốc");
        resetBtn.setTextColor(colorErrText);
        resetBtn.setBackground(roundedBox(colorCard, colorErrText, 1, 12));
        resetBtn.setOnClickListener(v -> onResetClicked());
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44)
        );
        rbLp.topMargin = dp(10);
        root.addView(resetBtn, rbLp);

        // Compact 3-step guide
        LinearLayout guideCard = createCard();
        guideCard.addView(sectionLabel("Cách áp dụng nhanh"));
        String[] steps = {
            "1. Bật Tùy chọn nhà phát triển → Gỡ lỗi không dây (hoặc Gỡ lỗi USB) rồi nhấn Ghép nối 1 lần duy nhất.",
            "2. Nhấn Cài đặt & Áp dụng Việt hoá — giữ nguyên hình nền, biểu tượng và phông chữ mặc định Xiaomi.",
            "3. Sau khi áp dụng xong, bạn có thể tắt Gỡ lỗi USB / Gỡ lỗi không dây khi dùng ứng dụng ngân hàng."
        };
        for (String s : steps) {
            TextView tv = new TextView(this);
            tv.setText(s);
            tv.setTextColor(colorMuted);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams slp = matchWrap();
            slp.topMargin = dp(6);
            guideCard.addView(tv, slp);
        }
        LinearLayout.LayoutParams gcLp = cardParams();
        gcLp.topMargin = dp(16);
        root.addView(guideCard, gcLp);

        // Compact footer with version, author & manual update check
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams fLp = matchWrap();
        fLp.topMargin = dp(6);
        root.addView(footer, fLp);

        TextView verText = new TextView(this);
        verText.setText("Phiên bản " + AppUpdater.getCurrentVersion(this) + "  •  @phamtrihien");
        verText.setTextColor(colorMuted);
        verText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        footer.addView(verText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        checkUpdateBtn = createOutlineButton("Kiểm tra cập nhật");
        checkUpdateBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        checkUpdateBtn.setPadding(dp(14), dp(6), dp(14), dp(6));
        checkUpdateBtn.setOnClickListener(v -> runUpdateCheck(true));
        footer.addView(checkUpdateBtn);

        return scroll;
    }

    private void applySystemBarInsets(View target) {
        final int baseLeft = target.getPaddingLeft();
        final int baseTop = target.getPaddingTop();
        final int baseRight = target.getPaddingRight();
        final int baseBottom = target.getPaddingBottom();
        target.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                top = legacyTopInset(insets);
                bottom = legacyBottomInset(insets);
            }
            v.setPadding(baseLeft, baseTop + top, baseRight, baseBottom + bottom);
            return insets;
        });
    }

    @SuppressWarnings("deprecation")
    private int legacyTopInset(WindowInsets insets) {
        return insets.getSystemWindowInsetTop();
    }

    @SuppressWarnings("deprecation")
    private int legacyBottomInset(WindowInsets insets) {
        return insets.getSystemWindowInsetBottom();
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        );
    }

    private LinearLayout.LayoutParams cardParams() {
        LinearLayout.LayoutParams lp = matchWrap();
        lp.bottomMargin = dp(12);
        return lp;
    }

    private LinearLayout createCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(roundedBox(colorCard, colorBorder, 1, 16));
        return card;
    }

    private TextView sectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(colorMuted);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private Button createOutlineButton(String label) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextColor(colorText);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundedBox(colorCard, colorBorder, 1, 12));
        return b;
    }

    private void prepareBundledAsset() {
        executor.execute(() -> {
            try {
                bundledMtzFile = VietHoaGuard.ensureBundledMtzExtracted(MainActivity.this);

                String json = NativeThemeEngine.nativeInspectMtz(bundledMtzFile.getAbsolutePath());
                JSONObject obj = new JSONObject(json);
                if (!obj.optBoolean("ok", false)) {
                    throw new IllegalStateException(obj.optString("error", "Gói giao diện không hợp lệ"));
                }
                String title = obj.optString("title", "HyperOS Mặc Định Việt Hoá");
                String version = obj.optString("version", "1.0");
                String uiVersion = obj.optString("ui_version", "17");
                int modules = obj.optInt("module_count", 0);
                double mb = obj.optLong("size_bytes", 0) / (1024.0 * 1024.0);
                expectedSha256 = obj.optString("sha256", "");
                bundledThemeId = obj.optString("theme_id", "");
                bundledMtzSha1 = obj.optString("sha1", "");
                themeReady = true;

                String meta = String.format(
                    Locale.US,
                    "Phiên bản %s • Giao diện %s • %d thành phần • %.1f MB",
                    version, uiVersion, modules, mb
                );
                runOnUiThread(() -> {
                    themeTitleView.setText(title);
                    themeMetaView.setText(meta);
                    updateInstallButtonState();
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    themeTitleView.setText("Không đọc được gói giao diện");
                    themeMetaView.setText(t.getMessage() != null ? t.getMessage() : "Lỗi không xác định");
                    showMessage("Không nạp được gói giao diện tích hợp.", true);
                });
            }
        });
    }

    private void runUpdateCheck(boolean manual) {
        if (updating) {
            return;
        }
        if (manual) {
            checkUpdateBtn.setEnabled(false);
            showMessage("Đang kiểm tra bản cập nhật...", false);
        }
        updateExecutor.execute(() -> {
            try {
                AppUpdater.UpdateInfo info = AppUpdater.checkForUpdate(MainActivity.this);
                runOnUiThread(() -> {
                    checkUpdateBtn.setEnabled(true);
                    if (info.hasUpdate) {
                        if (pendingUpdate == null || !info.latestTag.equals(pendingUpdate.latestTag)) {
                            verifiedUpdate = null;
                        }
                        pendingUpdate = info;
                        updateTitleView.setText("Có bản cập nhật mới " + info.latestTag);
                        String noteText = info.notes.isEmpty()
                            ? "Nhấn nút bên dưới để tải và cập nhật trực tiếp trong app."
                            : info.notes.length() > 160
                                ? info.notes.substring(0, 160) + "..."
                                : info.notes;
                        updateNotesView.setText(noteText);
                        updateProgressBar.setVisibility(View.GONE);
                        updateActionBtn.setText("Cập nhật trong app");
                        updateActionBtn.setEnabled(true);
                        updateCard.setVisibility(View.VISIBLE);
                        if (!isFinishing()
                            && !isDestroyed()
                            && (manual || !info.latestTag.equals(promptedUpdateTag))) {
                            promptedUpdateTag = info.latestTag;
                            showUpdateAvailableDialog(info);
                        }
                    } else if (manual) {
                        showMessage("Bạn đang dùng phiên bản mới nhất (" + info.currentVersion + ").", false);
                    }
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    checkUpdateBtn.setEnabled(true);
                    if (manual) {
                        String msg = t.getMessage() != null ? t.getMessage() : "Không kiểm tra được cập nhật.";
                        showMessage(msg, true);
                    }
                });
            }
        });
    }

    private void showUpdateAvailableDialog(AppUpdater.UpdateInfo info) {
        StringBuilder body = new StringBuilder();
        body.append("Phiên bản hiện tại: ").append(info.currentVersion).append('\n');
        body.append("Phiên bản mới: ").append(info.latestTag).append("\n\n");
        if (!info.notes.isEmpty()) {
            String trimmed = info.notes.length() > 320
                ? info.notes.substring(0, 320) + "..."
                : info.notes;
            body.append(trimmed).append("\n\n");
        }
        body.append("Ứng dụng sẽ tải và cài đặt trực tiếp ngay trong app.");

        new AlertDialog.Builder(this)
            .setTitle("Có bản cập nhật mới " + info.latestTag)
            .setMessage(body.toString())
            .setNegativeButton("Để sau", null)
            .setPositiveButton("Cập nhật ngay", (dialog, which) -> {
                if (rootScrollView != null) {
                    rootScrollView.smoothScrollTo(0, 0);
                }
                onUpdateActionClicked();
            })
            .show();
    }

    private void onUpdateActionClicked() {
        if (updating || pendingUpdate == null) {
            return;
        }
        if (verifiedUpdate != null
            && verifiedUpdate.apkFile.isFile()
            && verifiedUpdate.tagName.equals(pendingUpdate.latestTag)) {
            if (getPackageManager().canRequestPackageInstalls()) {
                startInAppInstall(verifiedUpdate);
            } else {
                waitingInstallPermission = true;
                updateActionBtn.setText("Cấp quyền & Cài đặt");
                String msg = "Hãy bật \"Cho phép từ nguồn này\" rồi quay lại app để tự động cài đặt.";
                updateNotesView.setText(msg);
                showMessage(msg, false);
                AppUpdater.openUnknownSourcesSettings(this);
            }
            return;
        }

        updating = true;
        updateActionBtn.setEnabled(false);
        updateActionBtn.setText("Đang tải...");
        updateProgressBar.setProgress(0);
        updateProgressBar.setVisibility(View.VISIBLE);
        final AppUpdater.UpdateInfo info = pendingUpdate;
        updateExecutor.execute(() -> {
            try {
                AppUpdater.VerifiedUpdate dl = AppUpdater.downloadAndVerifyInCache(
                    MainActivity.this,
                    info,
                    (percent, label) -> runOnUiThread(() -> {
                        updateProgressBar.setProgress(percent);
                        updateNotesView.setText(label);
                    })
                );
                runOnUiThread(() -> {
                    verifiedUpdate = dl;
                    if (isFinishing() || isDestroyed()) {
                        updating = false;
                        return;
                    }
                    if (getPackageManager().canRequestPackageInstalls()) {
                        startInAppInstall(dl);
                    } else {
                        updating = false;
                        waitingInstallPermission = true;
                        updateProgressBar.setVisibility(View.GONE);
                        updateActionBtn.setEnabled(true);
                        updateActionBtn.setText("Cấp quyền & Cài đặt");
                        String msg = "Đã tải & xác minh bản mới trong app. Bật \"Cho phép từ nguồn này\" rồi quay lại để tự động cài đặt.";
                        updateNotesView.setText(msg);
                        showMessage(msg, false);
                        AppUpdater.openUnknownSourcesSettings(MainActivity.this);
                    }
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Tải bản cập nhật thất bại.";
                runOnUiThread(() -> {
                    updating = false;
                    updateActionBtn.setEnabled(true);
                    updateActionBtn.setText("Thử cập nhật lại");
                    updateProgressBar.setVisibility(View.GONE);
                    updateNotesView.setText(msg);
                    showMessage(msg, true);
                });
            }
        });
    }

    private void startInAppInstall(AppUpdater.VerifiedUpdate ready) {
        updating = true;
        updateActionBtn.setEnabled(false);
        updateActionBtn.setText("Đang cài đặt...");
        updateProgressBar.setProgress(99);
        updateProgressBar.setVisibility(View.VISIBLE);
        updateNotesView.setText("Đang nạp gói cập nhật vào hệ thống...");
        updateExecutor.execute(() -> {
            try {
                if (!NativeThemeEngine.nativeVerifySha256(ready.apkFile.getAbsolutePath(), ready.sha256)) {
                    throw new IllegalStateException("Tệp cập nhật tạm không còn hợp lệ, vui lòng tải lại.");
                }
                AppUpdater.commitPackageInstallerSession(MainActivity.this, ready.apkFile);
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Không thể khởi chạy cài đặt trong app.";
                runOnUiThread(() -> {
                    updating = false;
                    if (!ready.apkFile.isFile()) {
                        verifiedUpdate = null;
                    }
                    updateProgressBar.setVisibility(View.GONE);
                    updateActionBtn.setEnabled(true);
                    updateActionBtn.setText("Thử cập nhật lại");
                    updateNotesView.setText(msg);
                    showMessage(msg, true);
                });
            }
        });
    }

    private void handleInstallResult(Intent intent) {
        if (intent == null) {
            return;
        }
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                Intent confirm = AppUpdater.extractConfirmationIntent(intent);
                if (confirm != null && !isFinishing() && !isDestroyed()) {
                    try {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        updateNotesView.setText("Xác nhận cập nhật trong hộp thoại hệ thống...");
                        startActivity(confirm);
                    } catch (Throwable t) {
                        updating = false;
                        updateProgressBar.setVisibility(View.GONE);
                        updateActionBtn.setEnabled(true);
                        updateActionBtn.setText("Cài đặt bản cập nhật");
                        String msg = t.getMessage() != null ? t.getMessage() : "Không mở được hộp thoại xác nhận cập nhật.";
                        updateNotesView.setText(msg);
                        showMessage(msg, true);
                    }
                }
                break;
            }
            case PackageInstaller.STATUS_SUCCESS:
                updating = false;
                verifiedUpdate = null;
                updateProgressBar.setVisibility(View.GONE);
                updateActionBtn.setEnabled(false);
                updateActionBtn.setText("Đã cập nhật");
                updateNotesView.setText("Đã cập nhật thành công!");
                showMessage("Đã cập nhật thành công!", false);
                updateExecutor.execute(() -> AppUpdater.cleanUpdateCache(MainActivity.this));
                break;
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                updating = false;
                updateProgressBar.setVisibility(View.GONE);
                updateActionBtn.setEnabled(true);
                updateActionBtn.setText("Cài đặt bản cập nhật");
                updateNotesView.setText("Đã huỷ cài đặt bản cập nhật. Nhấn lại để cài trong app.");
                showMessage("Đã huỷ cài đặt bản cập nhật. Nhấn lại để cài trong app.", false);
                break;
            default: {
                String msg;
                if (status == PackageInstaller.STATUS_FAILURE_CONFLICT) {
                    msg = "Cập nhật thất bại: chữ ký ứng dụng không khớp.";
                } else if (status == PackageInstaller.STATUS_FAILURE_STORAGE) {
                    msg = "Cập nhật thất bại: không đủ dung lượng trống.";
                } else if (status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE) {
                    msg = "Cập nhật thất bại: bản này không tương thích thiết bị.";
                } else if (detail != null && !detail.trim().isEmpty()) {
                    msg = "Cập nhật thất bại: " + detail.trim();
                } else {
                    msg = "Cập nhật thất bại (mã " + status + ").";
                }
                updating = false;
                updateProgressBar.setVisibility(View.GONE);
                updateActionBtn.setEnabled(true);
                updateActionBtn.setText("Thử cập nhật lại");
                updateNotesView.setText(msg);
                showMessage(msg, true);
                break;
            }
        }
    }

    private void refreshConnectionStatus() {
        ThemeBridge.Status st = ThemeBridge.getStatus();
        switch (st) {
            case READY_ADB_TLS:
                statusPillView.setText("Đã kết nối Gỡ lỗi không dây");
                statusPillView.setTextColor(colorOkText);
                statusPillView.setBackground(roundedBox(colorOkBg, 0, 0, 10));
                statusHintView.setText("Sẵn sàng nạp và áp dụng Việt hoá.");
                connActionBtn.setVisibility(View.GONE);
                break;
            case READY_ADB_TCP:
                statusPillView.setText("Đã kết nối Gỡ lỗi USB");
                statusPillView.setTextColor(colorOkText);
                statusPillView.setBackground(roundedBox(colorOkBg, 0, 0, 10));
                statusHintView.setText("Sẵn sàng nạp và áp dụng Việt hoá.");
                connActionBtn.setVisibility(View.GONE);
                break;
            case ADB_NEEDS_USB_AUTH:
                statusPillView.setText("Chờ xác nhận Gỡ lỗi USB");
                statusPillView.setTextColor(colorWarnText);
                statusPillView.setBackground(roundedBox(colorWarnBg, 0, 0, 10));
                statusHintView.setText("Nhấn Cho phép kết nối rồi chọn \"Luôn cho phép\" trên hộp thoại hệ thống.");
                styleActionButtonAccent(connActionBtn, "Cho phép kết nối");
                connActionBtn.setEnabled(true);
                connActionBtn.setVisibility(View.VISIBLE);
                break;
            case ADB_NEEDS_PAIRING:
            case DISCONNECTED:
            default:
                statusPillView.setText("Chưa kết nối Gỡ lỗi");
                statusPillView.setTextColor(colorErrText);
                statusPillView.setBackground(roundedBox(colorErrBg, 0, 0, 10));
                statusHintView.setText(
                    "Bật Gỡ lỗi không dây (hoặc Gỡ lỗi USB) trong Tùy chọn nhà phát triển rồi ghép nối 1 lần duy nhất."
                );
                styleActionButtonAccent(connActionBtn, "Ghép nối không dây");
                connActionBtn.setEnabled(true);
                connActionBtn.setVisibility(View.VISIBLE);
                break;
        }
        updateInstallButtonState();
        refreshGuardCardAsync();
    }

    private void refreshGuardCardAsync() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final Context appCtx = getApplicationContext();
        executor.execute(() -> {
            boolean adbReady = ThemeBridge.isReadyStatus(ThemeBridge.getStatus());
            VietHoaGuard.LiveStatus st = VietHoaGuard.inspectLiveState(appCtx, adbReady);
            postToActiveUi(act -> act.renderGuardCard(st));
        });
    }

    private void renderGuardCard(VietHoaGuard.LiveStatus st) {
        latestGuardStatus = st;
        updatingGuardSwitch = true;
        autoKeepSwitch.setChecked(st.autoKeepEnabled);
        updatingGuardSwitch = false;

        if (!st.hasInstalledTheme()) {
            guardStatusPillView.setText("Chưa kích hoạt");
            guardStatusPillView.setTextColor(colorMuted);
            guardStatusPillView.setBackground(roundedBox(colorBg, colorBorder, 1, 10));
            guardActionBtn.setVisibility(View.GONE);
            guardHintView.setText(
                "Sau khi cài đặt & áp dụng Việt hoá, tính năng chạy ngầm sẽ tự bật để giữ hiệu lực Tiếng Việt."
            );
            return;
        }

        if (st.needsThemeRestore()) {
            guardStatusPillView.setText("Việt hoá bị mất hiệu lực");
            guardStatusPillView.setTextColor(colorErrText);
            guardStatusPillView.setBackground(roundedBox(colorErrBg, 0, 0, 10));
            styleActionButtonAccent(guardActionBtn, "Áp dụng lại");
            guardActionBtn.setEnabled(!busy);
            guardActionBtn.setVisibility(View.VISIBLE);
            guardHintView.setText(
                st.autoKeepEnabled
                    ? "Hệ thống vừa đặt lại giao diện. Nhấn Áp dụng lại ngay hoặc chờ tự động khôi phục."
                    : "Hệ thống vừa đặt lại giao diện. Nhấn Áp dụng lại để khôi phục ngay."
            );
            return;
        }

        if (st.needsLocaleRestore()) {
            guardStatusPillView.setText("Ngôn ngữ đã đổi khỏi Tiếng Việt");
            guardStatusPillView.setTextColor(colorWarnText);
            guardStatusPillView.setBackground(roundedBox(colorWarnBg, 0, 0, 10));
            styleActionButtonAccent(guardActionBtn, "Đặt vi-VN");
            guardActionBtn.setEnabled(!busy);
            guardActionBtn.setVisibility(View.VISIBLE);
            guardHintView.setText(
                "Ngôn ngữ hiện tại là " + st.currentLocaleLabel + "."
            );
            return;
        }

        if (st.overlayState == VietHoaGuard.OverlayState.ACTIVE) {
            guardStatusPillView.setText("Việt hoá đang hoạt động");
            guardStatusPillView.setTextColor(colorOkText);
            guardStatusPillView.setBackground(roundedBox(colorOkBg, 0, 0, 10));
        } else {
            guardStatusPillView.setText(st.autoKeepEnabled ? "Đang theo dõi chạy ngầm" : "Đã tắt chạy ngầm");
            guardStatusPillView.setTextColor(st.autoKeepEnabled ? colorOkText : colorMuted);
            guardStatusPillView.setBackground(
                roundedBox(st.autoKeepEnabled ? colorOkBg : colorBg, st.autoKeepEnabled ? 0 : colorBorder, st.autoKeepEnabled ? 0 : 1, 10)
            );
        }

        if (st.autoKeepEnabled && !st.batteryUnrestricted) {
            guardActionBtn.setText("Cài đặt pin");
            guardActionBtn.setTextColor(colorText);
            guardActionBtn.setBackground(roundedBox(colorCard, colorBorder, 1, 10));
            guardActionBtn.setEnabled(!busy);
            guardActionBtn.setVisibility(View.VISIBLE);
            guardHintView.setText(
                "Chọn Không hạn chế pin và khóa app ở Đa nhiệm để máy không đóng băng khi chạy ngầm."
            );
        } else {
            guardActionBtn.setVisibility(View.GONE);
            if (!st.autoKeepEnabled) {
                guardHintView.setText("Bật để ứng dụng chạy ngầm tự động áp dụng lại khi mất hiệu lực Tiếng Việt.");
            } else if (st.smartPowerKnown && !st.smartPowerLocked) {
                if (st.lastAutoRestoreMs > 0L) {
                    guardHintView.setText(
                        "Đã tự động khôi phục gần nhất lúc "
                            + VietHoaGuard.formatClockTime(st.lastAutoRestoreMs)
                            + ". Nên khóa app ở Đa nhiệm để tránh bị dọn khi vuốt đóng."
                    );
                } else {
                    guardHintView.setText(
                        "Đang chạy ngầm giữ Việt hoá. Nên khóa app ở Đa nhiệm để tránh bị dọn khi vuốt đóng."
                    );
                }
            } else if (st.lastAutoRestoreMs > 0L) {
                guardHintView.setText(
                    "Đã tự động khôi phục gần nhất lúc " + VietHoaGuard.formatClockTime(st.lastAutoRestoreMs) + "."
                );
            } else {
                guardHintView.setText("Đang chạy ngầm theo dõi và tự động áp dụng lại nếu HyperOS đặt về mặc định.");
            }
        }
    }

    private void onAutoKeepToggled(boolean enabled) {
        if (enabled && !ThemeBridge.isSafeThemeId(VietHoaGuard.getLastInstalledThemeId(this))) {
            updatingGuardSwitch = true;
            autoKeepSwitch.setChecked(false);
            updatingGuardSwitch = false;
            showMessage("Hãy nhấn Cài đặt & Áp dụng Việt hoá lần đầu trước khi bật chạy ngầm.", true);
            return;
        }
        VietHoaGuard.setAutoKeepEnabled(this, enabled);
        if (!enabled) {
            showMessage("Đã tắt chế độ chạy ngầm tự động giữ Việt hoá.", false);
            refreshGuardCardAsync();
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                new String[]{Manifest.permission.POST_NOTIFICATIONS},
                REQ_GUARD_NOTIFICATIONS
            );
        }
        executor.execute(() -> {
            boolean granted = false;
            if (ThemeBridge.isReadyStatus(ThemeBridge.getStatus())) {
                granted = ThemeBridge.grantBackgroundGuardExemptions(MainActivity.this);
            }
            VietHoaGuard.LiveStatus live = VietHoaGuard.inspectLiveState(MainActivity.this, false);
            final boolean exemptOk = granted;
            runOnUiThread(() -> {
                refreshGuardCardAsync();
                if (live.needsThemeRestore()) {
                    showMessage("Đã bật chạy ngầm tự động giữ Việt hoá. Nhấn Áp dụng lại để khôi phục ngay.", false);
                } else if (exemptOk) {
                    showMessage("Đã bật chạy ngầm tự động giữ Việt hoá và cấp quyền nền.", false);
                } else {
                    showMessage("Đã bật chạy ngầm tự động giữ Việt hoá.", false);
                }
            });
        });
    }

    private void onGuardActionClicked() {
        if (busy || latestGuardStatus == null) {
            return;
        }
        if (latestGuardStatus.needsThemeRestore()) {
            triggerImmediateThemeRestore();
            return;
        }
        if (latestGuardStatus.needsLocaleRestore()) {
            onSetLocaleClicked();
            return;
        }
        if (ThemeBridge.isReadyStatus(ThemeBridge.getStatus())) {
            final Context appCtx = getApplicationContext();
            executor.execute(() -> ThemeBridge.grantBackgroundGuardExemptions(appCtx));
        }
        ThemeBridge.openBatteryNoRestrictSettings(this);
    }

    private void triggerImmediateThemeRestore() {
        String themeId = VietHoaGuard.resolveTargetThemeId(this);
        if (!ThemeBridge.isSafeThemeId(themeId)) {
            onInstallClicked();
            return;
        }
        if (ThemeBridge.isReadyStatus(ThemeBridge.getStatus())) {
            setBusy(true);
            showMessage("Đang áp dụng lại giao diện Tiếng Việt chạy ngầm...", false);
            final Context appCtx = getApplicationContext();
            executor.execute(() -> {
                VietHoaGuard.ImmediateRestoreOutcome outcome =
                    VietHoaGuard.prepareImmediateRestore(appCtx, themeId);
                globalBusy = false;
                if (outcome.appliedSilently) {
                    lastBannerMessage = "Đã áp dụng lại giao diện Tiếng Việt chạy ngầm thành công.";
                    lastBannerError = false;
                }
                postToActiveUi(act -> {
                    act.setBusy(false);
                    act.refreshGuardCardAsync();
                    if (outcome.appliedSilently) {
                        act.showMessage(lastBannerMessage, false);
                        return;
                    }
                    boolean launched = ThemeBridge.autoApplyTheme(act, outcome.themeId);
                    if (launched) {
                        act.showMessage("Đang áp dụng lại giao diện Tiếng Việt...", false);
                    } else {
                        act.showMessage("Không mở được ứng dụng Chủ đề để áp dụng lại.", true);
                    }
                });
            });
            return;
        }
        VietHoaGuard.recordApplyTriggered(this);
        boolean launched = ThemeBridge.autoApplyTheme(this, themeId);
        if (launched) {
            showMessage("Đang tự động áp dụng lại giao diện Tiếng Việt...", false);
        } else {
            showMessage("Không mở được ứng dụng Chủ đề để áp dụng lại.", true);
        }
    }

    private void styleActionButtonAccent(Button btn, String label) {
        btn.setText(label);
        btn.setTextColor(Color.WHITE);
        btn.setBackground(roundedBox(colorAccent, 0, 0, 10));
    }

    private void updateInstallButtonState() {
        boolean enabled = themeReady && !busy;
        installBtn.setEnabled(enabled);
        installBtn.setAlpha(enabled ? 1f : 0.55f);
        saveMtzBtn.setEnabled(themeReady && !busy);
        localeBtn.setEnabled(!busy);
        resetBtn.setEnabled(!busy);
        resetBtn.setAlpha(busy ? 0.55f : 1f);
        if (guardActionBtn != null) {
            guardActionBtn.setEnabled(!busy);
        }
        if (autoKeepSwitch != null) {
            autoKeepSwitch.setEnabled(!busy);
        }
    }

    private void setBusy(boolean value) {
        busy = value;
        globalBusy = value;
        progressBar.setVisibility(value ? View.VISIBLE : View.GONE);
        updateInstallButtonState();
    }

    private void showMessage(String message, boolean error) {
        lastBannerMessage = message != null ? message : "";
        lastBannerError = error;
        resultView.setVisibility(View.VISIBLE);
        resultView.setText(message);
        resultView.setTextColor(error ? colorErrText : colorOkText);
        resultView.setBackground(roundedBox(error ? colorErrBg : colorOkBg, 0, 0, 12));
    }

    private void onConnectionActionClicked() {
        ThemeBridge.Status st = ThemeBridge.getStatus();
        if (st == ThemeBridge.Status.ADB_NEEDS_USB_AUTH) {
            requestUsbDebuggingAuth();
        } else {
            startWirelessPairingFlow();
        }
    }

    private void requestUsbDebuggingAuth() {
        connActionBtn.setEnabled(false);
        showMessage("Hãy chọn \"Luôn cho phép\" rồi nhấn Cho phép trên hộp thoại Gỡ lỗi USB...", false);
        LocalAdbManager.getInstance().requestUsbAuth(this, (authorized, message) -> runOnUiThread(() -> {
            connActionBtn.setEnabled(true);
            refreshConnectionStatus();
            showMessage(message, !authorized);
        }));
    }

    private void startWirelessPairingFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQ_POST_NOTIFICATIONS
                );
                return;
            }
        }
        launchPairingServiceAndSettings();
    }

    private void launchPairingServiceAndSettings() {
        AdbPairingService.start(this);
        showMessage(
            "Đã bật tìm mã ghép nối. Mở Gỡ lỗi không dây → Ghép nối bằng mã ghép nối, rồi nhập mã 6 số trên thông báo.",
            false
        );
        ThemeBridge.openDeveloperOptions(this);
    }

    private void onInstallClicked() {
        if (!themeReady || busy) {
            return;
        }
        ThemeBridge.Status st = ThemeBridge.getStatus();
        if (st == ThemeBridge.Status.ADB_NEEDS_USB_AUTH) {
            requestUsbDebuggingAuth();
            return;
        }
        if (!ThemeBridge.isReadyStatus(st)) {
            startWirelessPairingFlow();
            return;
        }

        setBusy(true);
        showMessage("Đang nạp và áp dụng giao diện Việt hoá chạy ngầm...", false);
        final Context appCtx = getApplicationContext();
        final String mtzPath = bundledMtzFile.getAbsolutePath();
        final String stagePath = stagingDir.getAbsolutePath();
        final String sha256Copy = expectedSha256;
        final String resolvedAct = ThemeBridge.resolveLocalThemeActivityName(appCtx, bundledThemeId);
        executor.execute(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("state_dir", VietHoaGuard.getGuardStateDir(appCtx).getAbsolutePath());
                req.put("key_dir", LocalAdbManager.getKeyDir(appCtx).getAbsolutePath());
                req.put("package_name", appCtx.getPackageName());
                req.put("bundled_mtz_path", mtzPath);
                req.put("staging_dir", stagePath);
                req.put("expected_sha256", sha256Copy);
                req.put("sdk_int", Build.VERSION.SDK_INT);
                req.put("resolved_activity", resolvedAct);

                JSONObject res = new JSONObject(NativeThemeEngine.nativeInstallBundledTheme(req.toString()));
                if (!res.optBoolean("ok", false)) {
                    throw new IllegalStateException(res.optString("error", "Cài đặt thất bại."));
                }
                String themeId = res.getString("theme_id");
                String title = res.optString("title", "HyperOS Mặc Định Việt Hoá");
                int modules = res.optInt("module_count", 0);
                boolean appliedSilently = res.optBoolean("applied_silently", false);
                String localeStatus = res.optString("locale_status", "failed");
                String locNote;
                if ("already_set".equals(localeStatus)) {
                    locNote = "\nNgôn ngữ hệ thống đang là Tiếng Việt (vi-VN).";
                } else if ("updated".equals(localeStatus)) {
                    locNote = "\nĐã đặt ngôn ngữ hệ thống mặc định sang Tiếng Việt (vi-VN).";
                } else {
                    locNote = "\nLưu ý: chưa đổi được ngôn ngữ mặc định tự động.";
                }

                VietHoaGuard.dismissAlertNotification(appCtx);
                VietHoaGuard.syncRuntime(appCtx);
                VietHoaGuard.notifyStateChanged(appCtx);

                globalBusy = false;
                if (appliedSilently) {
                    lastBannerMessage = String.format(
                        Locale.US,
                        "Đã Việt hoá giao diện hệ thống \"%s\" (giữ nguyên hình nền và giao diện gốc).%s\nĐã bật tự động giữ Việt hoá chạy ngầm.",
                        title, locNote
                    );
                    lastBannerError = false;
                }

                postToActiveUi(act -> {
                    act.lastInstalledThemeId = themeId;
                    act.setBusy(false);
                    act.refreshGuardCardAsync();
                    if (appliedSilently) {
                        act.showMessage(lastBannerMessage, false);
                        return;
                    }
                    boolean autoStarted = false;
                    try {
                        autoStarted = ThemeBridge.autoApplyTheme(act, themeId);
                    } catch (Throwable ignored) {
                    }
                    String okMsg;
                    if (autoStarted) {
                        okMsg = String.format(
                            Locale.US,
                            "Đã nạp \"%s\" (%d thành phần).%s\nĐã bật tự động giữ Việt hoá chạy ngầm.\nĐang tự động áp dụng giao diện Việt hoá...",
                            title, modules, locNote
                        );
                    } else {
                        okMsg = String.format(
                            Locale.US,
                            "Đã nạp thành công \"%s\" (%d thành phần).%s\nĐã bật tự động giữ Việt hoá chạy ngầm.\nNhấn Mở Chủ đề để áp dụng.",
                            title, modules, locNote
                        );
                    }
                    act.showMessage(okMsg, false);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Cài đặt thất bại.";
                globalBusy = false;
                lastBannerMessage = "Không cài được: " + msg;
                lastBannerError = true;
                postToActiveUi(act -> {
                    act.setBusy(false);
                    act.showMessage(lastBannerMessage, true);
                });
            }
        });
    }

    private void onSaveMtzClicked() {
        if (!themeReady || busy) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQ_STORAGE_LEGACY
                );
                return;
            }
        }
        saveMtzToDownloads();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE_LEGACY
            && grantResults.length > 0
            && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            saveMtzToDownloads();
        } else if (requestCode == REQ_POST_NOTIFICATIONS) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchPairingServiceAndSettings();
            } else {
                showMessage("Vui lòng cấp quyền thông báo để nhập mã ghép nối 6 số.", true);
            }
        } else if (requestCode == REQ_GUARD_NOTIFICATIONS) {
            VietHoaGuard.syncRuntime(this);
            refreshGuardCardAsync();
        }
    }

    private void saveMtzToDownloads() {
        setBusy(true);
        executor.execute(() -> {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentResolver cr = getContentResolver();
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, ASSET_MTZ_NAME);
                    cv.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) {
                        throw new IllegalStateException("Không tạo được tệp trong Download");
                    }
                    try (InputStream in = new FileInputStream(bundledMtzFile);
                         OutputStream out = cr.openOutputStream(uri)) {
                        if (out == null) {
                            throw new IllegalStateException("Không mở được luồng ghi tệp");
                        }
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                        }
                    }
                } else {
                    saveMtzLegacy();
                }
                runOnUiThread(() -> {
                    setBusy(false);
                    showMessage("Đã lưu vào thư mục Download/" + ASSET_MTZ_NAME, false);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Lưu tệp thất bại.";
                runOnUiThread(() -> {
                    setBusy(false);
                    showMessage("Không lưu được: " + msg, true);
                });
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void saveMtzLegacy() throws Exception {
        File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dlDir.exists() && !dlDir.mkdirs()) {
            throw new IllegalStateException("Không tạo được thư mục Download");
        }
        File outFile = new File(dlDir, ASSET_MTZ_NAME);
        try (InputStream in = new FileInputStream(bundledMtzFile);
             OutputStream out = new FileOutputStream(outFile)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    private void onOpenThemeClicked() {
        boolean opened = !lastInstalledThemeId.isEmpty()
            ? ThemeBridge.openThemeDetail(this, lastInstalledThemeId)
            : ThemeBridge.openThemeManager(this, null);
        if (!opened) {
            showMessage("Không tìm thấy ứng dụng Chủ đề trên máy.", true);
        }
    }

    private void onSetLocaleClicked() {
        if (busy) {
            return;
        }
        ThemeBridge.Status st = ThemeBridge.getStatus();
        if (!ThemeBridge.isReadyStatus(st)) {
            showMessage("Hãy kết nối Gỡ lỗi không dây hoặc Gỡ lỗi USB trước khi đổi ngôn ngữ.", true);
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            try {
                ThemeBridge.ExecResult res = ThemeBridge.setVietnameseLocale(MainActivity.this);
                boolean ok = res.exitCode == 0;
                String msg = ok
                    ? "Đã đặt ngôn ngữ sang Tiếng Việt (vi-VN). Khởi động lại máy để áp dụng đầy đủ."
                    : "Chưa đổi được ngôn ngữ: " + (res.stderr + " " + res.stdout).trim();
                runOnUiThread(() -> {
                    setBusy(false);
                    refreshGuardCardAsync();
                    showMessage(msg, !ok);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Lỗi khi đổi ngôn ngữ.";
                runOnUiThread(() -> {
                    setBusy(false);
                    showMessage(msg, true);
                });
            }
        });
    }

    private static final class LocaleOption {
        final String label;
        final String localeTag;

        LocaleOption(String label, String localeTag) {
            this.label = label;
            this.localeTag = localeTag;
        }
    }

    private void onResetClicked() {
        if (busy) {
            return;
        }
        ThemeBridge.Status st = ThemeBridge.getStatus();
        if (st == ThemeBridge.Status.ADB_NEEDS_USB_AUTH) {
            requestUsbDebuggingAuth();
            return;
        }
        if (!ThemeBridge.isReadyStatus(st)) {
            showMessage("Hãy kết nối Gỡ lỗi không dây hoặc Gỡ lỗi USB trước khi khôi phục cấu hình gốc.", true);
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            String savedOrig = VietHoaGuard.getOriginalLocale(MainActivity.this);
            String factoryLocale = ThemeBridge.detectFactoryLocale(MainActivity.this);
            runOnUiThread(() -> {
                setBusy(false);
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                showResetConfirmDialog(savedOrig, factoryLocale);
            });
        });
    }

    private void showResetConfirmDialog(String savedOriginalLocale, String factoryLocale) {
        List<LocaleOption> options = new ArrayList<>();
        String savedNorm = ThemeBridge.normalizePrimaryLocale(savedOriginalLocale);
        String factoryNorm = ThemeBridge.normalizePrimaryLocale(factoryLocale);

        if (!savedNorm.isEmpty()) {
            options.add(new LocaleOption(
                "Ngôn ngữ trước khi cài (" + ThemeBridge.formatLocaleLabel(savedNorm) + ")",
                savedNorm
            ));
        }
        if (savedNorm.isEmpty() && factoryNorm.toLowerCase(Locale.ROOT).startsWith("zh")) {
            options.add(new LocaleOption("Tiếng Anh (en-US)", "en-US"));
            options.add(new LocaleOption(
                "Mặc định của máy (" + ThemeBridge.formatLocaleLabel(factoryNorm) + ")",
                factoryNorm
            ));
        } else if (!factoryNorm.isEmpty() && !containsLocaleOption(options, factoryNorm)) {
            options.add(new LocaleOption(
                "Mặc định của máy (" + ThemeBridge.formatLocaleLabel(factoryNorm) + ")",
                factoryNorm
            ));
        }
        if (!containsLocaleOption(options, "en-US")) {
            options.add(new LocaleOption("Tiếng Anh (en-US)", "en-US"));
        }
        options.add(new LocaleOption("Giữ nguyên ngôn ngữ hiện tại", ""));

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(12), dp(20), dp(4));

        TextView desc = new TextView(this);
        desc.setText(
            "Gỡ lớp chữ Việt hoá hệ thống (giữ nguyên hình nền, biểu tượng và giao diện gốc) "
                + "và đặt lại ngôn ngữ hệ thống:"
        );
        desc.setTextColor(colorMuted);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        desc.setLineSpacing(dp(2), 1f);
        container.addView(desc, matchWrap());

        RadioGroup group = new RadioGroup(this);
        group.setOrientation(RadioGroup.VERTICAL);
        LinearLayout.LayoutParams gp = matchWrap();
        gp.topMargin = dp(10);
        container.addView(group, gp);

        int[] buttonIds = new int[options.size()];
        for (int i = 0; i < options.size(); i++) {
            RadioButton rb = new RadioButton(this);
            int id = View.generateViewId();
            buttonIds[i] = id;
            rb.setId(id);
            rb.setText(options.get(i).label);
            rb.setTextColor(colorText);
            rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            rb.setPadding(dp(6), dp(8), dp(4), dp(8));
            group.addView(rb, matchWrap());
        }
        if (buttonIds.length > 0) {
            group.check(buttonIds[0]);
        }

        new AlertDialog.Builder(this)
            .setTitle("Khôi phục cấu hình gốc")
            .setView(container)
            .setNegativeButton("Hủy", null)
            .setPositiveButton("Khôi phục", (dialog, which) -> {
                int checkedId = group.getCheckedRadioButtonId();
                String selectedLocale = "";
                for (int i = 0; i < buttonIds.length; i++) {
                    if (buttonIds[i] == checkedId) {
                        selectedLocale = options.get(i).localeTag;
                        break;
                    }
                }
                executeReset(selectedLocale);
            })
            .show();
    }

    private boolean containsLocaleOption(List<LocaleOption> options, String tag) {
        for (LocaleOption opt : options) {
            if (opt.localeTag.equalsIgnoreCase(tag)) {
                return true;
            }
        }
        return false;
    }

    private void executeReset(String targetLocale) {
        setBusy(true);
        showMessage("Đang gỡ giao diện Việt hoá và khôi phục gốc chạy ngầm...", false);
        final Context appCtx = getApplicationContext();
        final String stagePath = stagingDir.getAbsolutePath();
        final String curId = bundledThemeId;
        final String lastId = lastInstalledThemeId;
        final String sha1Copy = bundledMtzSha1;
        final String resolvedAct = ThemeBridge.resolveLocalThemeActivityName(
            appCtx,
            ThemeBridge.DEFAULT_THEME_ID
        );
        executor.execute(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("state_dir", VietHoaGuard.getGuardStateDir(appCtx).getAbsolutePath());
                req.put("key_dir", LocalAdbManager.getKeyDir(appCtx).getAbsolutePath());
                req.put("staging_dir", stagePath);
                req.put("package_name", appCtx.getPackageName());
                req.put("sdk_int", Build.VERSION.SDK_INT);
                req.put("current_theme_id", curId);
                req.put("last_theme_id", lastId);
                req.put("mtz_sha1", sha1Copy);
                req.put("target_locale", targetLocale != null ? targetLocale : "");
                req.put("resolved_activity", resolvedAct);

                JSONObject res = new JSONObject(NativeThemeEngine.nativeResetToStock(req.toString()));
                if (!res.optBoolean("ok", false)) {
                    throw new IllegalStateException(
                        res.optString("error", "Không gỡ được tệp giao diện Việt hoá.")
                    );
                }

                boolean localeChangedOk = res.optBoolean("locale_changed_ok", false);
                boolean appliedSilently = res.optBoolean("applied_silently", false);
                String localeLabel = res.optString("locale_label", "");
                String localeNote;
                if (targetLocale != null && !targetLocale.isEmpty()) {
                    if (localeChangedOk) {
                        localeNote = "\nĐã đặt lại ngôn ngữ: " + localeLabel
                            + ". Khởi động lại máy để mọi ứng dụng cập nhật đầy đủ.";
                    } else {
                        localeNote = "\nLưu ý: chưa đổi lại được ngôn ngữ (" + localeLabel + ").";
                    }
                } else {
                    localeNote = "\nGiữ nguyên ngôn ngữ hiện tại.";
                }

                VietHoaGuard.dismissAlertNotification(appCtx);
                VietHoaGuard.stopRuntime(appCtx);
                VietHoaGuard.notifyStateChanged(appCtx);

                globalBusy = false;
                if (appliedSilently) {
                    lastBannerMessage =
                        "Đã gỡ lớp chữ Việt hoá hệ thống (giữ nguyên hình nền và giao diện gốc)."
                            + localeNote;
                    lastBannerError = false;
                }

                final String finalLocaleNote = localeNote;
                postToActiveUi(act -> {
                    act.lastInstalledThemeId = "";
                    act.setBusy(false);
                    act.refreshGuardCardAsync();
                    if (appliedSilently) {
                        act.showMessage(lastBannerMessage, false);
                        return;
                    }
                    boolean appliedDefault = false;
                    try {
                        appliedDefault = ThemeBridge.applyDefaultTheme(act);
                    } catch (Throwable ignored) {
                    }
                    if (!appliedDefault) {
                        try {
                            ThemeBridge.openThemeManager(act, null);
                        } catch (Throwable ignored) {
                        }
                    }
                    String msg = appliedDefault
                        ? "Đã gỡ tệp giao diện Việt hoá." + finalLocaleNote
                            + "\nĐang áp dụng lại chủ đề Mặc định của Xiaomi."
                        : "Đã gỡ tệp giao diện Việt hoá." + finalLocaleNote
                            + "\nHãy chọn chủ đề Mặc định trong ứng dụng Chủ đề.";
                    act.showMessage(msg, false);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Khôi phục cấu hình gốc thất bại.";
                globalBusy = false;
                lastBannerMessage = "Không khôi phục được: " + msg;
                lastBannerError = true;
                postToActiveUi(act -> {
                    act.setBusy(false);
                    act.showMessage(lastBannerMessage, true);
                });
            }
        });
    }
}
