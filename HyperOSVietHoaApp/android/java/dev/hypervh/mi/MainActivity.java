package dev.hypervh.mi;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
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
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

public final class MainActivity extends Activity {
    private static final String ASSET_MTZ_NAME = "HyperOS_Stock_Full_VH.mtz";
    private static final int REQ_STORAGE_LEGACY = 2001;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService updateExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private File bundledMtzFile;
    private File stagingDir;
    private String expectedSha256 = "";
    private boolean themeReady = false;
    private boolean busy = false;
    private boolean updating = false;
    private boolean downloadingShizuku = false;
    private String lastInstalledThemeId = "";
    private AppUpdater.UpdateInfo pendingUpdate;
    private File downloadedUpdateApk;
    private File downloadedShizukuApk;

    private LinearLayout updateCard;
    private TextView updateTitleView;
    private TextView updateNotesView;
    private ProgressBar updateProgressBar;
    private Button updateActionBtn;

    private TextView themeTitleView;
    private TextView themeMetaView;
    private TextView statusPillView;
    private TextView statusHintView;
    private ProgressBar shizukuProgressBar;
    private TextView resultView;
    private ProgressBar progressBar;
    private Button shizukuActionBtn;
    private Button installBtn;
    private Button saveMtzBtn;
    private Button openThemeBtn;
    private Button localeBtn;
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

    private final Shizuku.OnBinderReceivedListener binderReceivedListener =
        () -> runOnUiThread(this::refreshConnectionStatus);
    private final Shizuku.OnBinderDeadListener binderDeadListener =
        () -> runOnUiThread(this::refreshConnectionStatus);
    private final Shizuku.OnRequestPermissionResultListener permissionResultListener =
        (requestCode, grantResult) -> runOnUiThread(() -> {
            refreshConnectionStatus();
            if (requestCode == ShizukuBridge.REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    showMessage("Đã cấp quyền Shizuku. Bạn có thể nhấn Cài đặt ngay.", false);
                } else {
                    showMessage("Quyền Shizuku chưa được cấp.", true);
                }
            }
        });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initPalette();

        File extBase = getExternalFilesDir(null);
        File baseDir = extBase != null ? extBase : getFilesDir();
        bundledMtzFile = new File(baseDir, ASSET_MTZ_NAME);
        stagingDir = new File(baseDir, "staging");

        setContentView(buildContentView());

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
        Shizuku.addBinderDeadListener(binderDeadListener);
        Shizuku.addRequestPermissionResultListener(permissionResultListener);

        refreshConnectionStatus();
        prepareBundledAsset();
        mainHandler.postDelayed(() -> runUpdateCheck(false), 1500);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshConnectionStatus();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        Shizuku.removeBinderReceivedListener(binderReceivedListener);
        Shizuku.removeBinderDeadListener(binderDeadListener);
        Shizuku.removeRequestPermissionResultListener(permissionResultListener);
        executor.shutdownNow();
        updateExecutor.shutdownNow();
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

        String deviceLine = Build.MANUFACTURER + " " + Build.MODEL
            + "  •  Android " + Build.VERSION.RELEASE
            + "  •  " + Locale.getDefault().toLanguageTag();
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
        updateActionBtn.setText("Tải & Cập nhật");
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

        shizukuActionBtn = createOutlineButton("Cấp quyền");
        shizukuActionBtn.setPadding(dp(14), dp(6), dp(14), dp(6));
        shizukuActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        shizukuActionBtn.setOnClickListener(v -> onShizukuActionClicked());
        pillRow.addView(shizukuActionBtn);

        statusHintView = new TextView(this);
        statusHintView.setTextColor(colorMuted);
        statusHintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams shLp = matchWrap();
        shLp.topMargin = dp(8);
        connCard.addView(statusHintView, shLp);

        shizukuProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        shizukuProgressBar.setMax(100);
        shizukuProgressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams spbLp = matchWrap();
        spbLp.topMargin = dp(8);
        connCard.addView(shizukuProgressBar, spbLp);

        root.addView(connCard, cardParams());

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

        // Compact 3-step guide
        LinearLayout guideCard = createCard();
        guideCard.addView(sectionLabel("Cách áp dụng nhanh"));
        String[] steps = {
            "1. Nếu chưa có Shizuku-Next, nhấn Tải & Cài Shizuku-Next rồi khởi động.",
            "2. Nhấn Cấp quyền, sau đó nhấn Cài đặt & Áp dụng Việt hoá.",
            "3. Ứng dụng tự giữ nguyên hình nền, biểu tượng mặc định Xiaomi và áp dụng Tiếng Việt."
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

        // Compact footer with version & manual update check
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams fLp = matchWrap();
        fLp.topMargin = dp(6);
        root.addView(footer, fLp);

        TextView verText = new TextView(this);
        verText.setText("Phiên bản " + AppUpdater.getCurrentVersion(this));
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
                File parent = bundledMtzFile.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IllegalStateException("Không tạo được thư mục dữ liệu");
                }
                long expectedSize;
                try (InputStream assetIn = getAssets().open(ASSET_MTZ_NAME);
                     OutputStream out = new FileOutputStream(bundledMtzFile)) {
                    byte[] buf = new byte[65536];
                    long total = 0;
                    int n;
                    while ((n = assetIn.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                    expectedSize = total;
                }
                if (bundledMtzFile.length() != expectedSize) {
                    throw new IllegalStateException("Dữ liệu gói giao diện không khớp kích thước");
                }
                String json = NativeThemeEngine.nativeInspectMtz(bundledMtzFile.getAbsolutePath());
                JSONObject obj = new JSONObject(json);
                if (!obj.optBoolean("ok", false)) {
                    throw new IllegalStateException(obj.optString("error", "Gói giao diện không hợp lệ"));
                }
                String title = obj.optString("title", "HyperOS Stock Việt Hoá Full");
                String version = obj.optString("version", "1.0");
                String uiVersion = obj.optString("ui_version", "17");
                int modules = obj.optInt("module_count", 0);
                double mb = obj.optLong("size_bytes", 0) / (1024.0 * 1024.0);
                expectedSha256 = obj.optString("sha256", "");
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
                        pendingUpdate = info;
                        downloadedUpdateApk = null;
                        updateTitleView.setText("Có bản cập nhật mới " + info.latestTag);
                        String noteText = info.notes.isEmpty()
                            ? "Nhấn nút bên dưới để tải và cài đặt bản mới."
                            : info.notes.length() > 160
                                ? info.notes.substring(0, 160) + "..."
                                : info.notes;
                        updateNotesView.setText(noteText);
                        updateProgressBar.setVisibility(View.GONE);
                        updateActionBtn.setText("Tải & Cập nhật");
                        updateActionBtn.setEnabled(true);
                        updateCard.setVisibility(View.VISIBLE);
                        if (manual) {
                            showMessage("Đã tìm thấy bản cập nhật " + info.latestTag + ".", false);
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

    private void onUpdateActionClicked() {
        if (updating || pendingUpdate == null) {
            return;
        }
        if (downloadedUpdateApk != null && downloadedUpdateApk.isFile()) {
            launchUpdateInstaller(downloadedUpdateApk);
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
                File apk = AppUpdater.downloadAndVerify(
                    MainActivity.this,
                    info,
                    (percent, label) -> runOnUiThread(() -> {
                        updateProgressBar.setProgress(percent);
                        updateNotesView.setText(label);
                    })
                );
                runOnUiThread(() -> {
                    updating = false;
                    downloadedUpdateApk = apk;
                    updateActionBtn.setEnabled(true);
                    updateActionBtn.setText("Cài đặt bản " + info.latestTag);
                    updateProgressBar.setVisibility(View.GONE);
                    launchUpdateInstaller(apk);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Tải bản cập nhật thất bại.";
                runOnUiThread(() -> {
                    updating = false;
                    updateActionBtn.setEnabled(true);
                    updateActionBtn.setText("Thử tải lại");
                    updateProgressBar.setVisibility(View.GONE);
                    updateNotesView.setText(msg);
                    showMessage(msg, true);
                });
            }
        });
    }

    private void launchUpdateInstaller(File apk) {
        try {
            boolean started = AppUpdater.installApk(this, apk);
            if (!started) {
                showMessage("Hãy bật \"Cho phép từ nguồn này\" rồi quay lại nhấn Cài đặt bản mới.", true);
            }
        } catch (Throwable t) {
            showMessage("Không mở được trình cài đặt: " + (t.getMessage() != null ? t.getMessage() : ""), true);
        }
    }

    private void refreshConnectionStatus() {
        ShizukuBridge.Status st = ShizukuBridge.getStatus(this);
        switch (st) {
            case READY_SHIZUKU:
                statusPillView.setText("Sẵn sàng qua Shizuku");
                statusPillView.setTextColor(colorOkText);
                statusPillView.setBackground(roundedBox(colorOkBg, 0, 0, 10));
                statusHintView.setText("Đã kết nối. Nhấn nút bên dưới để nạp và tự động áp dụng.");
                shizukuActionBtn.setVisibility(View.GONE);
                shizukuProgressBar.setVisibility(View.GONE);
                break;
            case READY_ROOT:
                statusPillView.setText("Sẵn sàng qua Root");
                statusPillView.setTextColor(colorOkText);
                statusPillView.setBackground(roundedBox(colorOkBg, 0, 0, 10));
                statusHintView.setText("Thiết bị có quyền Root. Có thể nạp và tự động áp dụng.");
                shizukuActionBtn.setVisibility(View.GONE);
                shizukuProgressBar.setVisibility(View.GONE);
                break;
            case NEEDS_PERMISSION:
                statusPillView.setText("Chưa cấp quyền Shizuku");
                statusPillView.setTextColor(colorWarnText);
                statusPillView.setBackground(roundedBox(colorWarnBg, 0, 0, 10));
                statusHintView.setText("Nhấn Cấp quyền để ứng dụng tự nạp và áp dụng Việt hoá.");
                styleActionButtonAccent(shizukuActionBtn, "Cấp quyền");
                shizukuActionBtn.setEnabled(true);
                shizukuActionBtn.setVisibility(View.VISIBLE);
                shizukuProgressBar.setVisibility(View.GONE);
                break;
            case NOT_RUNNING:
                statusPillView.setText("Shizuku chưa chạy");
                statusPillView.setTextColor(colorWarnText);
                statusPillView.setBackground(roundedBox(colorWarnBg, 0, 0, 10));
                statusHintView.setText("Mở Shizuku-Next, bật Gỡ lỗi không dây và nhấn Khởi động, sau đó quay lại đây.");
                styleActionButtonOutline(shizukuActionBtn, "Mở Shizuku");
                shizukuActionBtn.setEnabled(true);
                shizukuActionBtn.setVisibility(View.VISIBLE);
                shizukuProgressBar.setVisibility(View.GONE);
                break;
            case NOT_INSTALLED:
            default:
                statusPillView.setText("Chưa cài Shizuku");
                statusPillView.setTextColor(colorErrText);
                statusPillView.setBackground(roundedBox(colorErrBg, 0, 0, 10));
                if (!downloadingShizuku) {
                    statusHintView.setText("Cài Shizuku-Next để ứng dụng tự nạp và áp dụng Việt hoá trong 1 chạm.");
                    String label = (downloadedShizukuApk != null && downloadedShizukuApk.isFile())
                        ? "Cài Shizuku-Next"
                        : "Tải & Cài Shizuku-Next";
                    styleActionButtonAccent(shizukuActionBtn, label);
                    shizukuActionBtn.setEnabled(true);
                    shizukuProgressBar.setVisibility(View.GONE);
                }
                shizukuActionBtn.setVisibility(View.VISIBLE);
                break;
        }
        updateInstallButtonState();
    }

    private void styleActionButtonAccent(Button btn, String label) {
        btn.setText(label);
        btn.setTextColor(Color.WHITE);
        btn.setBackground(roundedBox(colorAccent, 0, 0, 10));
    }

    private void styleActionButtonOutline(Button btn, String label) {
        btn.setText(label);
        btn.setTextColor(colorText);
        btn.setBackground(roundedBox(colorCard, colorBorder, 1, 12));
    }

    private void updateInstallButtonState() {
        boolean enabled = themeReady && !busy;
        installBtn.setEnabled(enabled);
        installBtn.setAlpha(enabled ? 1f : 0.55f);
        saveMtzBtn.setEnabled(themeReady && !busy);
        localeBtn.setEnabled(!busy);
    }

    private void setBusy(boolean value) {
        busy = value;
        progressBar.setVisibility(value ? View.VISIBLE : View.GONE);
        updateInstallButtonState();
    }

    private void showMessage(String message, boolean error) {
        resultView.setVisibility(View.VISIBLE);
        resultView.setText(message);
        resultView.setTextColor(error ? colorErrText : colorOkText);
        resultView.setBackground(roundedBox(error ? colorErrBg : colorOkBg, 0, 0, 12));
    }

    private void onShizukuActionClicked() {
        ShizukuBridge.Status st = ShizukuBridge.getStatus(this);
        if (st == ShizukuBridge.Status.NEEDS_PERMISSION) {
            Shizuku.requestPermission(ShizukuBridge.REQUEST_CODE);
        } else if (st == ShizukuBridge.Status.NOT_RUNNING) {
            if (!ShizukuBridge.openShizuku(this)) {
                showMessage("Không mở được Shizuku-Next.", true);
            }
        } else if (st == ShizukuBridge.Status.NOT_INSTALLED) {
            startShizukuInstallFlow();
        }
    }

    private void startShizukuInstallFlow() {
        if (downloadingShizuku) {
            return;
        }
        if (downloadedShizukuApk != null && downloadedShizukuApk.isFile()) {
            launchShizukuInstaller(downloadedShizukuApk);
            return;
        }
        downloadingShizuku = true;
        shizukuActionBtn.setEnabled(false);
        shizukuActionBtn.setText("Đang tải...");
        shizukuProgressBar.setProgress(0);
        shizukuProgressBar.setVisibility(View.VISIBLE);
        statusHintView.setText("Đang tìm bản Shizuku-Next mới nhất...");

        updateExecutor.execute(() -> {
            try {
                ShizukuInstaller.ReleaseInfo info = ShizukuInstaller.fetchLatestRelease(MainActivity.this);
                File apk = ShizukuInstaller.downloadAndVerify(
                    MainActivity.this,
                    info,
                    (percent, label) -> runOnUiThread(() -> {
                        shizukuProgressBar.setProgress(percent);
                        statusHintView.setText(label);
                    })
                );
                runOnUiThread(() -> {
                    downloadingShizuku = false;
                    downloadedShizukuApk = apk;
                    shizukuProgressBar.setVisibility(View.GONE);
                    refreshConnectionStatus();
                    launchShizukuInstaller(apk);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Tải Shizuku-Next thất bại.";
                runOnUiThread(() -> {
                    downloadingShizuku = false;
                    shizukuProgressBar.setVisibility(View.GONE);
                    statusHintView.setText(msg);
                    styleActionButtonAccent(shizukuActionBtn, "Thử tải lại");
                    shizukuActionBtn.setEnabled(true);
                    showMessage(msg, true);
                });
            }
        });
    }

    private void launchShizukuInstaller(File apk) {
        try {
            boolean started = AppUpdater.installApk(this, apk);
            if (!started) {
                showMessage("Hãy bật \"Cho phép từ nguồn này\" rồi quay lại nhấn Cài Shizuku-Next.", true);
            } else {
                showMessage("Đang mở trình cài đặt Shizuku-Next. Cài xong hãy mở Shizuku-Next để khởi động.", false);
            }
        } catch (Throwable t) {
            showMessage("Không mở được trình cài đặt Shizuku-Next: " + (t.getMessage() != null ? t.getMessage() : ""), true);
        }
    }

    private void onInstallClicked() {
        if (!themeReady || busy) {
            return;
        }
        ShizukuBridge.Status st = ShizukuBridge.getStatus(this);
        if (st == ShizukuBridge.Status.NOT_INSTALLED) {
            showMessage("Máy chưa có Shizuku-Next. Đang tải về để cài đặt tự động...", false);
            startShizukuInstallFlow();
            return;
        }
        if (st == ShizukuBridge.Status.NOT_RUNNING) {
            showMessage("Hãy bật Shizuku-Next và nhấn Khởi động trước, sau đó quay lại đây.", true);
            ShizukuBridge.openShizuku(this);
            return;
        }
        if (st == ShizukuBridge.Status.NEEDS_PERMISSION) {
            Shizuku.requestPermission(ShizukuBridge.REQUEST_CODE);
            return;
        }

        setBusy(true);
        showMessage("Đang chuẩn bị dữ liệu và nạp giao diện Việt hoá...", false);
        executor.execute(() -> {
            try {
                if (!expectedSha256.isEmpty()
                    && !NativeThemeEngine.nativeVerifySha256(bundledMtzFile.getAbsolutePath(), expectedSha256)) {
                    throw new IllegalStateException("Gói giao diện bị lỗi toàn vẹn.");
                }
                String prepJson = NativeThemeEngine.nativePrepareThemeData(
                    bundledMtzFile.getAbsolutePath(),
                    stagingDir.getAbsolutePath()
                );
                JSONObject prep = new JSONObject(prepJson);
                if (!prep.optBoolean("ok", false)) {
                    throw new IllegalStateException(prep.optString("error", "Không chuẩn bị được dữ liệu"));
                }
                String themeId = prep.getString("theme_id");
                String dataPath = prep.getString("staging_data_dir");
                String title = prep.optString("title", "HyperOS Mặc Định Việt Hoá");
                int modules = prep.optInt("module_count", 0);

                String script = NativeThemeEngine.nativeBuildInstallScript(
                    dataPath,
                    bundledMtzFile.getAbsolutePath()
                );
                ShizukuBridge.ExecResult res = ShizukuBridge.execPrivileged(script);
                if (res.exitCode != 0 || !res.stdout.contains("INSTALL_OK")) {
                    String detail = (res.stderr + "\n" + res.stdout).trim();
                    throw new IllegalStateException(
                        detail.isEmpty() ? "Không ghi được vào thư mục Chủ đề." : detail
                    );
                }

                ShizukuBridge.ExecResult locRes = ShizukuBridge.setVietnameseLocale();
                String locNote = locRes.exitCode == 0
                    ? "\nĐã đặt ngôn ngữ hệ thống mặc định sang Tiếng Việt (vi-VN)."
                    : "\nLưu ý: chưa đổi được ngôn ngữ mặc định tự động.";

                String guardTmp = "";
                try {
                    ShizukuBridge.ExecResult guardRes = ShizukuBridge.enableThemeGuard(MainActivity.this);
                    if (guardRes.exitCode == 0 && guardRes.stdout.contains("ThemeGuardService")) {
                        guardTmp = "\nĐã bật chế độ giữ giao diện ổn định.";
                    }
                } catch (Throwable ignored) {
                }
                final String guardNote = guardTmp;

                runOnUiThread(() -> {
                    lastInstalledThemeId = themeId;
                    setBusy(false);
                    boolean autoStarted = false;
                    try {
                        autoStarted = ShizukuBridge.autoApplyTheme(MainActivity.this, themeId);
                    } catch (Throwable ignored) {
                    }
                    String okMsg;
                    if (autoStarted) {
                        okMsg = String.format(
                            Locale.US,
                            "Đã nạp \"%s\" (%d thành phần).%s%s\nĐang tự động áp dụng giao diện Việt hoá...",
                            title, modules, locNote, guardNote
                        );
                    } else {
                        okMsg = String.format(
                            Locale.US,
                            "Đã nạp thành công \"%s\" (%d thành phần).%s%s\nNhấn Mở Chủ đề để áp dụng.",
                            title, modules, locNote, guardNote
                        );
                    }
                    showMessage(okMsg, false);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Cài đặt thất bại.";
                runOnUiThread(() -> {
                    setBusy(false);
                    showMessage("Không cài được: " + msg, true);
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
            ? ShizukuBridge.openThemeDetail(this, lastInstalledThemeId)
            : ShizukuBridge.openThemeManager(this, null);
        if (!opened) {
            showMessage("Không tìm thấy ứng dụng Chủ đề trên máy.", true);
        }
    }

    private void onSetLocaleClicked() {
        if (busy) {
            return;
        }
        ShizukuBridge.Status st = ShizukuBridge.getStatus(this);
        if (st != ShizukuBridge.Status.READY_SHIZUKU && st != ShizukuBridge.Status.READY_ROOT) {
            showMessage("Cần cấp quyền Shizuku (hoặc Root) để đổi ngôn ngữ hệ thống.", true);
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            try {
                ShizukuBridge.ExecResult res = ShizukuBridge.setVietnameseLocale();
                boolean ok = res.exitCode == 0;
                String msg = ok
                    ? "Đã đặt ngôn ngữ sang Tiếng Việt (vi-VN). Khởi động lại máy để áp dụng đầy đủ."
                    : "Chưa đổi được ngôn ngữ: " + (res.stderr + " " + res.stdout).trim();
                runOnUiThread(() -> {
                    setBusy(false);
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
}
