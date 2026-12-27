package dev.hypervh.mi;

import android.content.Context;
import android.content.SharedPreferences;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

public final class LocalAdbManager {
    public static final String SERVICE_CONNECT = "_adb-tls-connect._tcp.";
    public static final String SERVICE_PAIRING = "_adb-tls-pairing._tcp.";
    public static final int DEFAULT_TCP_PORT = 5555;
    private static final String LOOPBACK = "127.0.0.1";
    private static final String PREFS = "local_adb_prefs";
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
    private volatile State state = State.DISCONNECTED;
    private volatile int activePort = -1;
    private volatile int discoveredTlsPort = -1;
    private volatile Listener listener;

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

    public State getState() {
        return state;
    }

    public int getActivePort() {
        return activePort;
    }

    public int getDiscoveredTlsPort() {
        return discoveredTlsPort;
    }

    private void setState(State newState, int port) {
        boolean changed = (this.state != newState) || (this.activePort != port);
        this.state = newState;
        this.activePort = port;
        if (changed) {
            Listener cb = this.listener;
            if (cb != null) {
                cb.onStateChanged(newState);
            }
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
        this.listener = cb;
        startNsdDiscovery(appCtx);
        probeAsync(appCtx);
    }

    public void stop() {
        this.listener = null;
        stopNsdDiscovery();
    }

    public void probeAsync(Context ctx) {
        final Context appCtx = ctx.getApplicationContext();
        executor.execute(() -> probeBlocking(appCtx));
    }

    private State probeBlocking(Context appCtx) {
        String keyDir = getKeyDir(appCtx).getAbsolutePath();
        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int cachedTlsPort = prefs.getInt(KEY_LAST_TLS_PORT, -1);

        boolean sawNeedsPairing = false;
        int candidateTls = discoveredTlsPort > 0 ? discoveredTlsPort : cachedTlsPort;
        if (candidateTls > 0) {
            String status = probePort(keyDir, candidateTls, false);
            if ("READY_TLS".equals(status)) {
                prefs.edit().putInt(KEY_LAST_TLS_PORT, candidateTls).apply();
                setState(State.READY_TLS, candidateTls);
                return State.READY_TLS;
            }
            if ("NEED_PAIRING".equals(status)) {
                sawNeedsPairing = true;
            }
            if (discoveredTlsPort > 0 && cachedTlsPort > 0 && discoveredTlsPort != cachedTlsPort) {
                String status2 = probePort(keyDir, cachedTlsPort, false);
                if ("READY_TLS".equals(status2)) {
                    setState(State.READY_TLS, cachedTlsPort);
                    return State.READY_TLS;
                }
                if ("NEED_PAIRING".equals(status2)) {
                    sawNeedsPairing = true;
                }
            }
        }

        String tcpStatus = probePort(keyDir, DEFAULT_TCP_PORT, false);
        if ("READY_TCP".equals(tcpStatus)) {
            setState(State.READY_TCP, DEFAULT_TCP_PORT);
            return State.READY_TCP;
        }
        if ("NEED_USB_AUTH".equals(tcpStatus)) {
            setState(State.NEEDS_USB_AUTH, DEFAULT_TCP_PORT);
            return State.NEEDS_USB_AUTH;
        }

        if (sawNeedsPairing) {
            setState(State.NEEDS_PAIRING, candidateTls);
            return State.NEEDS_PAIRING;
        }

        setState(State.DISCONNECTED, -1);
        return State.DISCONNECTED;
    }

    private String probePort(String keyDir, int port, boolean allowPrompt) {
        try {
            String raw = NativeThemeEngine.nativeAdbProbe(keyDir, LOOPBACK, port, allowPrompt);
            JSONObject obj = new JSONObject(raw);
            return obj.optString("status", "UNREACHABLE");
        } catch (Throwable ignored) {
            return "ERROR";
        }
    }

    public void requestUsbAuth(Context ctx, AuthCallback callback) {
        final Context appCtx = ctx.getApplicationContext();
        executor.execute(() -> {
            String keyDir = getKeyDir(appCtx).getAbsolutePath();
            try {
                String raw = NativeThemeEngine.nativeAdbProbe(keyDir, LOOPBACK, DEFAULT_TCP_PORT, true);
                JSONObject obj = new JSONObject(raw);
                String status = obj.optString("status", "UNREACHABLE");
                if ("READY_TCP".equals(status)) {
                    setState(State.READY_TCP, DEFAULT_TCP_PORT);
                    callback.onResult(true, "Đã kết nối Gỡ lỗi USB thành công.");
                    return;
                }
                if ("READY_TLS".equals(status)) {
                    setState(State.READY_TLS, DEFAULT_TCP_PORT);
                    callback.onResult(true, "Đã kết nối Gỡ lỗi không dây thành công.");
                    return;
                }
                String err = obj.optString("error", "Chưa nhận được xác nhận từ hệ thống.");
                callback.onResult(false, err);
            } catch (Throwable t) {
                callback.onResult(false, t.getMessage() != null ? t.getMessage() : "Lỗi xác thực USB.");
            }
        });
    }

    public ThemeBridge.ExecResult exec(Context ctx, String command) throws Exception {
        Context appCtx = ctx.getApplicationContext();
        String keyDir = getKeyDir(appCtx).getAbsolutePath();
        int port = activePort;
        if (port <= 0 || (state != State.READY_TLS && state != State.READY_TCP)) {
            State refreshed = probeBlocking(appCtx);
            port = activePort;
            if (refreshed != State.READY_TLS && refreshed != State.READY_TCP) {
                throw new IllegalStateException("Chưa kết nối được Gỡ lỗi nội bộ.");
            }
        }

        String raw = NativeThemeEngine.nativeAdbExec(keyDir, LOOPBACK, port, command);
        JSONObject obj = new JSONObject(raw);
        if (!obj.optBoolean("ok", false)) {
            // Port may have rotated; re-probe once before failing.
            State refreshed = probeBlocking(appCtx);
            int retryPort = activePort;
            if ((refreshed == State.READY_TLS || refreshed == State.READY_TCP) && retryPort > 0) {
                raw = NativeThemeEngine.nativeAdbExec(keyDir, LOOPBACK, retryPort, command);
                obj = new JSONObject(raw);
            }
            if (!obj.optBoolean("ok", false)) {
                throw new IllegalStateException(obj.optString("error", "Thực thi lệnh thất bại."));
            }
        }
        return new ThemeBridge.ExecResult(
            obj.optInt("exit_code", 0),
            obj.optString("stdout", ""),
            obj.optString("stderr", "")
        );
    }

    public static PairResult pair(Context ctx, int port, String pairingCode) {
        String keyDir = getKeyDir(ctx.getApplicationContext()).getAbsolutePath();
        try {
            String raw = NativeThemeEngine.nativeAdbPair(keyDir, LOOPBACK, port, pairingCode);
            JSONObject obj = new JSONObject(raw);
            if (obj.optBoolean("ok", false)) {
                getInstance().probeAsync(ctx.getApplicationContext());
                return new PairResult(true, "");
            }
            return new PairResult(false, obj.optString("error", "Ghép nối thất bại."));
        } catch (Throwable t) {
            return new PairResult(false, t.getMessage() != null ? t.getMessage() : "Lỗi ghép nối.");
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
                    discoveredTlsPort = -1;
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
                        trackedServiceInfo = updated;
                        discoveredTlsPort = updated.getPort();
                        probeAsync(appCtx);
                    }
                }

                @Override
                public void onServiceLost() {
                    discoveredTlsPort = -1;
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
                        trackedServiceInfo = resolved;
                        discoveredTlsPort = resolved.getPort();
                        probeAsync(appCtx);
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
