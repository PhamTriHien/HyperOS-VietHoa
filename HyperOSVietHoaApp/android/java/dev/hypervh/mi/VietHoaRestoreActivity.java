package dev.hypervh.mi;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

public final class VietHoaRestoreActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        VietHoaGuard.dismissAlertNotification(this);

        if (VietHoaGuard.isAutoKeepEnabled(this)) {
            VietHoaGuard.scheduleWatchdogJob(this);
            VietHoaGuard.startServiceSafely(this, VietHoaGuardService.ACTION_START);
        }

        String themeId = VietHoaGuard.resolveTargetThemeId(this);
        boolean launched = false;
        if (ThemeBridge.isSafeThemeId(themeId)) {
            VietHoaGuard.recordApplyTriggered(this);
            try {
                launched = ThemeBridge.autoApplyTheme(this, themeId);
            } catch (Throwable ignored) {
            }
        }

        if (!launched) {
            Intent main = new Intent(this, MainActivity.class);
            main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(main);
        }
        finish();
    }
}
