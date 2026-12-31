package com.local.tvlauncher;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Вызовы из Rust-ядра в Android. Метод call() вызывается из потоков ядра. */
public final class Bridge {
    interface Listener {
        void onBridgeEvent(String type, JSONObject data);
    }

    private interface Task {
        JSONObject run() throws Exception;
    }

    static final Handler main = new Handler(Looper.getMainLooper());
    private static final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private static Context app;
    /** Наше активити на экране, если оно сейчас открыто. */
    static volatile Activity resumed;

    private Bridge() {
    }

    static void init(Context context) {
        app = context.getApplicationContext();
    }

    static void addListener(Listener l) {
        listeners.add(l);
    }

    static void removeListener(Listener l) {
        listeners.remove(l);
    }

    static void post(final String type, final JSONObject data) {
        main.post(() -> {
            for (Listener l : listeners) {
                l.onBridgeEvent(type, data);
            }
        });
    }

    /** Кадр трансляции из ядра; вызывается часто, поэтому без JSON. */
    public static void media(int kind, long ts, int a, int b, byte[] data) {
        MirrorLink.onMedia(kind, ts, a, b, data);
    }

    public static String call(String method, String args) {
        try {
            JSONObject a = new JSONObject(args == null || args.isEmpty() ? "{}" : args);
            JSONObject r = dispatch(method, a);
            return (r == null ? new JSONObject().put("ok", true) : r).toString();
        } catch (Throwable t) {
            Log.w("Bridge", method + " failed", t);
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            return "{\"error\":" + JSONObject.quote(msg) + "}";
        }
    }

    private static JSONObject dispatch(String method, final JSONObject a) throws Exception {
        switch (method) {
            case "event":
                post(a.optString("type"), a);
                return null;
            case "showPairCode":
                post("pairCode", a);
                return null;
            case "getState":
                return TvSystem.state(app);
            case "setSystem":
                TvSystem.apply(app, a);
                return TvSystem.state(app);
            case "getInfo":
                return TvSystem.info(app);
            case "launch":
                return onMain(() -> TvSystem.launch(app, a.getString("id")));
            case "appAction":
                return onMain(() -> TvSystem.appAction(app, a.getString("id"), a.getString("action")));
            case "key":
                // Инъекция событий синхронная — её нельзя делать в главном потоке
                return TvSystem.key(app, a.getString("key"));
            case "setClipboard":
                return onMain(() -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            app.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("LockFlow-TV", a.getString("text")));
                    return new JSONObject().put("ok", true);
                });
            case "text":
                return onMain(() -> TvSystem.text(app, a.getString("text"), a.optBoolean("replace")));
            case "open":
                return onMain(() -> TvSystem.open(app, a.getString("screen")));
            case "mirrorStart":
                return onMain(() -> {
                    MirrorLink.start(app, a);
                    return null;
                });
            case "mirrorStop":
                Bridge.main.post(MirrorLink::stopFromRemote);
                return null;
            case "install":
                return onMain(() -> TvSystem.install(app, a.getString("path"), a.optString("name"), a.optBoolean("update")));
            case "mouse":
                return onMain(() -> {
                    MouseMode m = MouseMode.get(app);
                    switch (a.optString("action")) {
                        case "on": m.setActive(true); break;
                        case "off": m.setActive(false); break;
                        case "click": m.click(); break;
                        case "scroll": m.scroll(a.optInt("dy") > 0 ? 1 : -1); break;
                        default: m.move(a.optInt("dx"), a.optInt("dy")); break;
                    }
                    return new JSONObject().put("ok", true).put("active", MouseMode.isActive());
                });
            case "restartAdb":
                return TvSystem.restartAdb(app);
            case "adbTlsPorts":
                return AdbDiscovery.ports(app, AdbDiscovery.CONNECT, 2500);
            case "adbPairPorts":
                return AdbDiscovery.ports(app, AdbDiscovery.PAIRING, 4000);
            case "adbWifi":
                return AdbDiscovery.wifiState(app);
            case "mirrorCaps":
                return TvSystem.mirrorCaps(app);
            case "systemFlags":
                return TvSystem.systemFlags(app);
            case "screens":
                return TvSystem.screens(app);
            case "screenshot":
                return onMain(() -> TvSystem.screenshot(app));
            case "inspectApk":
                return TvSystem.inspectApk(app, a.getString("path"));
            default:
                throw new IllegalArgumentException("Неизвестная команда: " + method);
        }
    }

    private static JSONObject onMain(final Task task) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return task.run();
        }
        final Object[] box = new Object[2];
        final CountDownLatch done = new CountDownLatch(1);
        main.post(() -> {
            try {
                box[0] = task.run();
            } catch (Throwable t) {
                box[1] = t;
            }
            done.countDown();
        });
        if (!done.await(5, TimeUnit.SECONDS)) {
            throw new Exception("Телевизор не ответил вовремя");
        }
        if (box[1] instanceof Exception) {
            throw (Exception) box[1];
        }
        if (box[1] != null) {
            throw new Exception(box[1].toString());
        }
        return (JSONObject) box[0];
    }
}
