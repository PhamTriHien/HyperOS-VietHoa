package dev.hypervh.mi;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.view.accessibility.AccessibilityEvent;

public final class ThemeGuardService extends AccessibilityService {
    private static final String ACTION_CHECK_TIME_UP = "miui.intent.action.CHECK_TIME_UP";
    private boolean receiverRegistered = false;

    private final BroadcastReceiver checkTimeUpReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && ACTION_CHECK_TIME_UP.equals(intent.getAction()) && isOrderedBroadcast()) {
                abortBroadcast();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        IntentFilter filter = new IntentFilter(ACTION_CHECK_TIME_UP);
        filter.setPriority(1000);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(checkTimeUpReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerLegacyReceiver(filter);
        }
        receiverRegistered = true;
    }

    @SuppressWarnings("deprecation")
    private void registerLegacyReceiver(IntentFilter filter) {
        registerReceiver(checkTimeUpReceiver, filter);
    }

    @Override
    public void onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(checkTimeUpReceiver);
            } catch (Throwable ignored) {
            }
            receiverRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }
}
