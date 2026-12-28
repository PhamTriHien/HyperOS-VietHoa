package dev.hypervh.mi;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class VietHoaRestoreActivity extends Activity {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final Context appCtx = getApplicationContext();
        VietHoaGuard.dismissAlertNotification(appCtx);

        if (VietHoaGuard.isAutoKeepEnabled(appCtx)) {
            VietHoaGuard.scheduleWatchdogJob(appCtx);
            VietHoaGuard.startServiceSafely(appCtx, VietHoaGuardService.ACTION_START);
        }

        final String themeId = VietHoaGuard.resolveTargetThemeId(appCtx);
        if (!ThemeBridge.isSafeThemeId(themeId)) {
            Intent main = new Intent(appCtx, MainActivity.class);
            main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(main);
            finish();
            return;
        }

        if (ThemeBridge.isReadyStatus(ThemeBridge.getStatus())) {
            EXECUTOR.execute(() -> {
                VietHoaGuard.ImmediateRestoreOutcome outcome =
                    VietHoaGuard.prepareImmediateRestore(appCtx, themeId);
                VietHoaGuard.notifyStateChanged(appCtx);
                if (!outcome.appliedSilently) {
                    try {
                        ThemeBridge.autoApplyTheme(appCtx, outcome.themeId);
                    } catch (Throwable ignored) {
                    }
                }
            });
            finish();
            return;
        }

        VietHoaGuard.recordApplyTriggered(appCtx);
        boolean launched = false;
        try {
            launched = ThemeBridge.autoApplyTheme(appCtx, themeId);
        } catch (Throwable ignored) {
        }
        if (!launched) {
            Intent main = new Intent(appCtx, MainActivity.class);
            main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(main);
        }
        finish();
    }
}
