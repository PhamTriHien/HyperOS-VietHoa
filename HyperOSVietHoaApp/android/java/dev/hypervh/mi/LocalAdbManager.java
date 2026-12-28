package dev.hypervh.mi;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import java.io.File;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

public final class LocalAdbManager {
    public static final String SERVICE_CONNECT = "_adb-tls-connect._tcp.";
    public static final String SERVICE_PAIRING = "_adb-tls-pairing._tcp.";
    private static final String LEGACY_PREFS = "local_adb_prefs";
    private static final String KEY_LAST_TLS_PORT = "last_tls_port";

    public enum State {
        DISCONNECTED,
        NEEDS_PAIRING,
        NEEDS_USB_AUTH,
        READY_TLS,
        READY_TCP
    }

    public interface Listener {
        void onStateChanged(State state);
    }

    public interface AuthCallback {
        void onResult(boolean authorized, String message);
    }

    public static final class PairResult {
        public final boolean ok;
        public final String error;

        public PairResult(boolean ok, String error) {
            this.ok = ok;
            this.error = error;
        }
    }

    private static final LocalAdbManager INSTANCE = new LocalAdbManager();

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final CopyOnWriteArraySet<Listener> listeners = new CopyOnWriteArraySet<>();
    private final AtomicBoolean uiDiscoveryActive = new AtomicBoolean(false);
    private volatile State state = State.DISCONNECTED;
    private volatile int activePort = -1;
    private volatile CountDownLatch discoveryLatch;

    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener discoveryListener;
    private boolean discovering = false;
    private Object activeServiceInfoCallback;
    private NsdServiceInfo trackedServiceInfo;

    private LocalAdbManager() {}

    public static LocalAdbManager getInstance() {
        return INSTANCE;
    }

    public static File getKeyDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "adb_key");
    }

    public static int getLegacyCachedTlsPort(Context ctx) {
        try {
            return ctx.getApplicationContext()
                .getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_LAST_TLS_PORT, -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public State getState() {
        return state;
    }

    public int getActivePort() {
        return activePort;
    }

    private static State parseState(String raw) {
        if ("READY_TLS".equals(raw)) {
            return State.READY_TLS;
        }
        if ("READY_TCP".equals(raw)) {
            return State.READY_TCP;
        }
        if ("NEEDS_USB_AUTH".equals(raw)) {
            return State.NEEDS_USB_AUTH;
        }
        if ("NEEDS_PAIRING".equals(raw)) {
            return State.NEEDS_PAIRING;
        }
        return State.DISCONNECTED;
    }

    private State syncState(State newState, int port) {
        boolean changed = (this.state != newState) || (this.activePort != port);
        this.state = newState;
        this.activePort = port;
        if (changed) {
            for (Listener cb : listeners) {
                try {
                    cb.onStateChanged(newState);
                } catch (Throwable ignored) {
                }
            }
        }
        return newState;
    }

    private State syncFromJson(JSONObject obj) {
        return syncState(
            parseState(obj.optString("state", "DISCONNECTED")),
            obj.optInt("active_port", -1)
        );
    }

    public void syncFromRust() {
        try {
            syncFromJson(new JSONObject(NativeThemeEngine.nativeAdbGetState()));
        } catch (Throwable ignored) {
        }
    }

    public static Set<String> collectLocalAddresses() {
        Set<String> out = new HashSet<>();
        out.add("127.0.0.1");
        out.add("::1");
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) {
                return out;
            }
            for (NetworkInterface nif : Collections.list(ifaces)) {
                if (!nif.isUp()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    String host = addr.getHostAddress();
                    if (host != null) {
                        int zone = host.indexOf('%');
                        out.add(zone > 0 ? host.substring(0, zone) : host);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static boolean isLocalAddress(List<InetAddress> addrs) {
        if (addrs == null || addrs.isEmpty()) {
            return false;
        }
        Set<String> locals = collectLocalAddresses();
        for (InetAddress addr : addrs) {
            if (addr == null) {
                continue;
            }
            if (addr.isLoopbackAddress()) {
                return true;
            }
            String host = addr.getHostAddress();
            if (host != null) {
                int zone = host.indexOf('%');
                String clean = zone > 0 ? host.substring(0, zone) : host;
                if (locals.contains(clean)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean isLocalAddress(InetAddress addr) {
        if (addr == null) {
            return false;
        }
        return isLocalAddress(Collections.singletonList(addr));
    }

    public void start(Context ctx, Listener cb) {
        final Context appCtx = ctx.getApplicationContext();
        if (cb != null) {
            listeners.add(cb);
        }
        uiDiscoveryActive.set(true);
        startNsdDiscovery(appCtx);
        probeAsync(appCtx);
    }

    public void stop(Listener cb) {
        if (cb != null) {
            listeners.remove(cb);
        }
        uiDiscoveryActive.set(false);
        if (discoveryLatch == null) {
            stopNsdDiscovery();
        }
    }

    public void addObserver(Listener cb) {
        if (cb != null) {
            listeners.add(cb);
        }
    }

    public void removeObserver(Listener cb) {
        if (cb != null) {
            listeners.remove(cb);
        }
    }

    public void probeAsync(Context ctx) {
        final Context appCtx = ctx.getApplicationContext();
        executor.execute(() -> probeBlocking(appCtx));
    }

    public State probeNow(Context ctx) {
        return probeBlocking(ctx.getApplicationContext());
    }

    public State probeWithDiscovery(Context ctx, long discoveryWaitMs) {
        Context appCtx = ctx.getApplicationContext();
        State immediate = probeBlocking(appCtx);
        if (immediate == State.READY_TLS || immediate == State.READY_TCP) {
            return immediate;
        }
        long waitMs = Math.max(500L, Math.min(discoveryWaitMs, 6000L));
        boolean startedBurst = false;
        CountDownLatch latch = new CountDownLatch(1);
        discoveryLatch = latch;
        try {
            if (!discovering) {
                startNsdDiscovery(appCtx);
                startedBurst = true;
            }
            latch.await(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            discoveryLatch = null;
            if (startedBurst && !uiDiscoveryActive.get()) {
                stopNsdDiscovery();
            }
        }
        return probeBlocking(appCtx);
    }

    private State probeBlocking(Context appCtx) {
        try {
            String raw = NativeThemeEngine.nativeAdbProbeSession(
                getKeyDir(appCtx).getAbsolutePath(),
                getLegacyCachedTlsPort(appCtx)
            );
            return syncFromJson(new JSONObject(raw));
        } catch (Throwable ignored) {
            return syncState(State.DISCONNECTED, -1);
        }
    }

    public void requestUsbAuth(Context ctx, AuthCallback callback) {
        final Context appCtx = ctx.getApplicationContext();
        executor.execute(() -> {
            try {
                String raw = NativeThemeEngine.nativeAdbRequestUsbAuth(
                    getKeyDir(appCtx).getAbsolutePath()
                );
                JSONObject obj = new JSONObject(raw);
                syncFromJson(obj);
                callback.onResult(
                    obj.optBoolean("ok", false),
                    obj.optString("message", "Chưa nhận được xác nhận từ hệ thống.")
                );
            } catch (Throwable t) {
                callback.onResult(false, t.getMessage() != null ? t.getMessage() : "Lỗi xác thực USB.");
            }
        });
    }

    public ThemeBridge.ExecResult exec(Context ctx, String command) throws Exception {
        String raw = NativeThemeEngine.nativeAdbExecSession(
            getKeyDir(ctx.getApplicationContext()).getAbsolutePath(),
            command
        );
        JSONObject obj = new JSONObject(raw);
        if (!obj.optBoolean("ok", false)) {
            syncFromRust();
            throw new IllegalStateException(obj.optString("error", "Thực thi lệnh thất bại."));
        }
        syncFromJson(obj);
        return new ThemeBridge.ExecResult(
            obj.optInt("exit_code", 0),
            obj.optString("stdout", ""),
            obj.optString("stderr", "")
        );
    }

    public static PairResult pair(Context ctx, int port, String pairingCode) {
        Context appCtx = ctx.getApplicationContext();
        try {
            String raw = NativeThemeEngine.nativeAdbPairSession(
                getKeyDir(appCtx).getAbsolutePath(),
                port,
                pairingCode
            );
            JSONObject obj = new JSONObject(raw);
            if (obj.optBoolean("ok", false)) {
                getInstance().probeAsync(appCtx);
                return new PairResult(true, "");
            }
            return new PairResult(false, obj.optString("error", "Ghép nối thất bại."));
        } catch (Throwable t) {
            return new PairResult(false, t.getMessage() != null ? t.getMessage() : "Lỗi ghép nối.");
        }
    }

    private void onDiscoveredPort(Context appCtx, NsdServiceInfo serviceInfo, int port) {
        trackedServiceInfo = serviceInfo;
        NativeThemeEngine.nativeAdbSetDiscoveredPort(port);
        CountDownLatch latch = discoveryLatch;
        if (latch != null) {
            latch.countDown();
        }
        if (uiDiscoveryActive.get()) {
            probeAsync(appCtx);
        }
    }

    private synchronized void startNsdDiscovery(Context appCtx) {
        if (discovering) {
            return;
        }
        NsdManager mgr = (NsdManager) appCtx.getSystemService(Context.NSD_SERVICE);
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
                resolveConnectService(appCtx, mgr, serviceInfo);
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                if (trackedServiceInfo != null
                    && serviceInfo.getServiceName() != null
                    && serviceInfo.getServiceName().equals(trackedServiceInfo.getServiceName())) {
                    NativeThemeEngine.nativeAdbSetDiscoveredPort(-1);
                    probeAsync(appCtx);
                }
            }
        };
        try {
            mgr.discoverServices(SERVICE_CONNECT, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (Throwable ignored) {
            discovering = false;
        }
    }

    private void resolveConnectService(Context appCtx, NsdManager mgr, NsdServiceInfo serviceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            unregisterServiceInfoCallbackQuietly();
            NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
                @Override
                public void onServiceInfoCallbackRegistrationFailed(int errorCode) {}

                @Override
                public void onServiceUpdated(NsdServiceInfo updated) {
                    if (isLocalAddress(updated.getHostAddresses()) && updated.getPort() > 0) {
                        onDiscoveredPort(appCtx, updated, updated.getPort());
                    }
                }

                @Override
                public void onServiceLost() {
                    NativeThemeEngine.nativeAdbSetDiscoveredPort(-1);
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
            resolveConnectServiceLegacy(appCtx, mgr, serviceInfo);
        }
    }

    @SuppressWarnings("deprecation")
    private void resolveConnectServiceLegacy(Context appCtx, NsdManager mgr, NsdServiceInfo serviceInfo) {
        try {
            mgr.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo info, int errorCode) {}

                @Override
                public void onServiceResolved(NsdServiceInfo resolved) {
                    if (isLocalAddress(resolved.getHost()) && resolved.getPort() > 0) {
                        onDiscoveredPort(appCtx, resolved, resolved.getPort());
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void unregisterServiceInfoCallbackQuietly() {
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

    private synchronized void stopNsdDiscovery() {
        unregisterServiceInfoCallbackQuietly();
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
