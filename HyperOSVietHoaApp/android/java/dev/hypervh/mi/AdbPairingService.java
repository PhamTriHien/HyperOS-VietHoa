package dev.hypervh.mi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class AdbPairingService extends Service {
    public static final String ACTION_START = "dev.hypervh.mi.action.PAIR_START";
    public static final String ACTION_REPLY = "dev.hypervh.mi.action.PAIR_REPLY";
    public static final String ACTION_STOP = "dev.hypervh.mi.action.PAIR_STOP";
    private static final String EXTRA_PAIRING_CODE = "pairing_code";
    private static final String CHANNEL_ID = "adb_pairing";
    private static final int NOTIFICATION_ID = 4101;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener discoveryListener;
    private Object activeServiceInfoCallback;
    private boolean discovering = false;
    private volatile int discoveredPort = -1;

    public static void start(Context ctx) {
        Intent intent = new Intent(ctx, AdbPairingService.class);
        intent.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(intent);
        } else {
            ctx.startService(intent);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopDiscovery();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_REPLY.equals(action)) {
            Bundle results = RemoteInput.getResultsFromIntent(intent);
            String code = results != null ? String.valueOf(results.getCharSequence(EXTRA_PAIRING_CODE, "")).trim() : "";
            handlePairingCode(code);
            return START_STICKY;
        }

        startForegroundCompat(buildSearchingNotification());
        startPairingDiscovery();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopDiscovery();
        executor.shutdownNow();
        super.onDestroy();
    }

    private void ensureChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ID,
            "Ghép nối Gỡ lỗi không dây",
            NotificationManager.IMPORTANCE_HIGH
        );
        ch.setDescription("Nhập mã 6 số để tự động kết nối Gỡ lỗi không dây");
        nm.createNotificationChannel(ch);
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    private void updateNotification(Notification notification) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, notification);
        }
    }

    private PendingIntent stopPendingIntent() {
        Intent stop = new Intent(this, AdbPairingService.class);
        stop.setAction(ACTION_STOP);
        return PendingIntent.getService(
            this,
            10,
            stop,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private PendingIntent openAppPendingIntent() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(
            this,
            11,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private Notification buildSearchingNotification() {
        return new Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Đang tìm dịch vụ ghép nối...")
            .setContentText("Mở Gỡ lỗi không dây → Ghép nối thiết bị bằng mã ghép nối.")
            .setStyle(new Notification.BigTextStyle().bigText(
                "Vào Tùy chọn nhà phát triển → Gỡ lỗi không dây → chọn \"Ghép nối thiết bị bằng mã ghép nối\"."
            ))
            .setOngoing(true)
            .addAction(new Notification.Action.Builder(null, "Hủy", stopPendingIntent()).build())
            .build();
    }

    private Notification buildInputNotification(String title, String body) {
        RemoteInput input = new RemoteInput.Builder(EXTRA_PAIRING_CODE)
            .setLabel("Mã 6 chữ số")
            .build();
        Intent replyIntent = new Intent(this, AdbPairingService.class);
        replyIntent.setAction(ACTION_REPLY);
        int mutFlag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ? PendingIntent.FLAG_MUTABLE
            : 0;
        PendingIntent replyPi = PendingIntent.getService(
            this,
            12,
            replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | mutFlag
        );
        Notification.Action replyAction = new Notification.Action.Builder(null, "Nhập mã 6 số", replyPi)
            .addRemoteInput(input)
            .build();
        return new Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(new Notification.BigTextStyle().bigText(body))
            .setOngoing(true)
            .addAction(replyAction)
            .addAction(new Notification.Action.Builder(null, "Hủy", stopPendingIntent()).build())
            .build();
    }

    private Notification buildWorkingNotification() {
        return new Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Đang ghép nối...")
            .setContentText("Vui lòng chờ giây lát.")
            .setOngoing(true)
            .build();
    }

    private Notification buildSuccessNotification() {
        return new Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Ghép nối thành công")
            .setContentText("Nhấn để quay lại HyperOS Việt Hoá và cài đặt.")
            .setContentIntent(openAppPendingIntent())
            .setAutoCancel(true)
            .build();
    }

    private void handlePairingCode(String code) {
        final int port = discoveredPort;
        if (port <= 0) {
            updateNotification(buildSearchingNotification());
            return;
        }
        if (code.length() != 6 || !code.chars().allMatch(Character::isDigit)) {
            updateNotification(buildInputNotification(
                "Mã chưa hợp lệ",
                "Vui lòng nhập đúng 6 chữ số hiển thị trên màn hình ghép nối."
            ));
            return;
        }
        updateNotification(buildWorkingNotification());
        executor.execute(() -> {
            LocalAdbManager.PairResult res = LocalAdbManager.pair(AdbPairingService.this, port, code);
            if (res.ok) {
                stopDiscovery();
                stopForeground(STOP_FOREGROUND_DETACH);
                updateNotification(buildSuccessNotification());
                stopSelf();
            } else {
                String msg = res.error.isEmpty()
                    ? "Mã không đúng hoặc đã hết hạn, vui lòng thử lại."
                    : res.error;
                updateNotification(buildInputNotification("Ghép nối chưa thành công", msg));
            }
        });
    }

    private synchronized void startPairingDiscovery() {
        if (discovering) {
            return;
        }
        NsdManager mgr = (NsdManager) getSystemService(Context.NSD_SERVICE);
        if (mgr == null) {
            return;
        }
        nsdManager = mgr;
        discoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                discovering = false;
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                discovering = false;
            }

            @Override
            public void onDiscoveryStarted(String serviceType) {
                discovering = true;
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                discovering = false;
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                resolvePairingService(mgr, serviceInfo);
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };
        try {
            mgr.discoverServices(LocalAdbManager.SERVICE_PAIRING, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (Throwable ignored) {
            discovering = false;
        }
    }

    private void resolvePairingService(NsdManager mgr, NsdServiceInfo serviceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            unregisterCallbackQuietly();
            NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
                @Override
                public void onServiceInfoCallbackRegistrationFailed(int errorCode) {}

                @Override
                public void onServiceUpdated(NsdServiceInfo updated) {
                    if (LocalAdbManager.isLocalAddress(updated.getHostAddresses()) && updated.getPort() > 0) {
                        discoveredPort = updated.getPort();
                        updateNotification(buildInputNotification(
                            "Đã tìm thấy mã ghép nối",
                            "Nhấn \"Nhập mã 6 số\" bên dưới và nhập mã đang hiển thị."
                        ));
                    }
                }

                @Override
                public void onServiceLost() {
                    discoveredPort = -1;
                }

                @Override
                public void onServiceInfoCallbackUnregistered() {}
            };
            activeServiceInfoCallback = cb;
            try {
                mgr.registerServiceInfoCallback(serviceInfo, executor, cb);
            } catch (Throwable ignored) {
            }
        } else {
            resolvePairingServiceLegacy(mgr, serviceInfo);
        }
    }

    @SuppressWarnings("deprecation")
    private void resolvePairingServiceLegacy(NsdManager mgr, NsdServiceInfo serviceInfo) {
        try {
            mgr.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo info, int errorCode) {}

                @Override
                public void onServiceResolved(NsdServiceInfo resolved) {
                    if (LocalAdbManager.isLocalAddress(resolved.getHost()) && resolved.getPort() > 0) {
                        discoveredPort = resolved.getPort();
                        updateNotification(buildInputNotification(
                            "Đã tìm thấy mã ghép nối",
                            "Nhấn \"Nhập mã 6 số\" bên dưới và nhập mã đang hiển thị."
                        ));
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void unregisterCallbackQuietly() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            && nsdManager != null
            && activeServiceInfoCallback instanceof NsdManager.ServiceInfoCallback cb) {
            try {
                nsdManager.unregisterServiceInfoCallback(cb);
            } catch (Throwable ignored) {
            }
        }
        activeServiceInfoCallback = null;
    }

    private synchronized void stopDiscovery() {
        unregisterCallbackQuietly();
        if (nsdManager != null && discoveryListener != null && discovering) {
            try {
                nsdManager.stopServiceDiscovery(discoveryListener);
            } catch (Throwable ignored) {
            }
        }
        discovering = false;
        discoveryListener = null;
    }
}
