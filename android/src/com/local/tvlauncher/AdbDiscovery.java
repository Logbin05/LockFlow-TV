package com.local.tvlauncher;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Беспроводная отладка Android 11+ слушает случайные порты и объявляет их
 * в сети (NSD/mDNS): «_adb-tls-connect» — подключение, «_adb-tls-pairing» —
 * сопряжение по коду, пока на ТВ открыто окно с кодом. Ядро подключается к
 * 127.0.0.1, поэтому порты чужих устройств в сети просто не откроются.
 */
final class AdbDiscovery {
    static final String CONNECT = "_adb-tls-connect._tcp";
    static final String PAIRING = "_adb-tls-pairing._tcp";

    private AdbDiscovery() {
    }

    /** Порты службы; ждём не дольше timeoutMs. Вызывать не на главном потоке. */
    static JSONObject ports(Context c, String type, long timeoutMs) throws Exception {
        JSONArray out = new JSONArray();
        if (Compat.SDK >= 30) {
            for (int p : discover(c, type, timeoutMs)) {
                out.put(p);
            }
        }
        return new JSONObject().put("ports", out);
    }

    private static Set<Integer> discover(Context c, String type, long timeoutMs) throws InterruptedException {
        final NsdManager nsd = (NsdManager) c.getApplicationContext().getSystemService(Context.NSD_SERVICE);
        final Set<Integer> ports = new LinkedHashSet<>();
        final ArrayDeque<NsdServiceInfo> queue = new ArrayDeque<>();
        final boolean[] resolving = {false};
        final CountDownLatch found = new CountDownLatch(1);

        // NsdManager разрешает одно разрешение имени за раз — идём по очереди
        final Runnable[] next = new Runnable[1];
        final NsdManager.ResolveListener[] resolver = new NsdManager.ResolveListener[1];
        next[0] = () -> {
            synchronized (queue) {
                if (resolving[0] || queue.isEmpty()) {
                    return;
                }
                resolving[0] = true;
                try {
                    nsd.resolveService(queue.poll(), resolver[0]);
                } catch (RuntimeException e) {
                    resolving[0] = false;
                }
            }
        };
        resolver[0] = new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo info, int error) {
                synchronized (queue) {
                    resolving[0] = false;
                }
                next[0].run();
            }

            @Override
            public void onServiceResolved(NsdServiceInfo info) {
                synchronized (queue) {
                    resolving[0] = false;
                    ports.add(info.getPort());
                }
                found.countDown();
                next[0].run();
            }
        };
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String t, int error) {
            }

            @Override
            public void onStopDiscoveryFailed(String t, int error) {
            }

            @Override
            public void onDiscoveryStarted(String t) {
            }

            @Override
            public void onDiscoveryStopped(String t) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                synchronized (queue) {
                    queue.add(info);
                }
                next[0].run();
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {
            }
        };
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException e) {
            return ports;
        }
        // Первый найденный порт — ещё немного ждём остальные (несколько сетей)
        if (found.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            Thread.sleep(300);
        }
        try {
            nsd.stopServiceDiscovery(listener);
        } catch (RuntimeException ignored) {
            // поиск уже остановлен
        }
        synchronized (queue) {
            return new LinkedHashSet<>(ports);
        }
    }

    /** Состояние беспроводной отладки (Settings.Global "adb_wifi_enabled"). */
    static JSONObject wifiState(Context c) throws Exception {
        JSONObject o = new JSONObject().put("supported", Compat.SDK >= 30);
        if (Compat.SDK >= 30) {
            o.put("enabled", Settings.Global.getInt(c.getContentResolver(), "adb_wifi_enabled", 0) == 1);
        }
        return o;
    }

    /**
     * Беспроводная отладка выключается после перезагрузки. Если LockFlow-TV уже
     * получил WRITE_SECURE_SETTINGS (при первом подключении), включаем её сами.
     * Возвращает true, если только что включили.
     */
    static boolean ensureWifiDebugging(Context c) {
        if (Compat.SDK < 30 || !Compat.hasPermission(c, "android.permission.WRITE_SECURE_SETTINGS")) {
            return false;
        }
        try {
            if (Settings.Global.getInt(c.getContentResolver(), "adb_wifi_enabled", 0) == 1) {
                return false;
            }
            return Settings.Global.putInt(c.getContentResolver(), "adb_wifi_enabled", 1);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
