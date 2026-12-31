package com.local.tvlauncher;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Instrumentation;
import android.bluetooth.BluetoothAdapter;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.KeyEvent;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Системные функции телевизора, доступные лаунчеру без root. */
final class TvSystem {
    private TvSystem() {
    }

    private static JSONObject ok() throws Exception {
        return new JSONObject().put("ok", true);
    }

    // ---------- состояние ----------

    static JSONObject state(Context c) throws Exception {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        ContentResolver cr = c.getContentResolver();
        JSONObject s = new JSONObject();
        int volume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        s.put("volume", volume);
        s.put("volume_max", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        s.put("muted", volume == 0 && prefs(c).getInt("volume_before_mute", 0) > 0);
        s.put("brightness", Math.round(Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 200) * 100f / 255f));
        s.put("timeout", Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, 0));

        JSONObject wifi = new JSONObject();
        WifiManager wm = (WifiManager) c.getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            wifi.put("enabled", wm.isWifiEnabled());
            WifiInfo info = wm.getConnectionInfo();
            if (info != null && info.getNetworkId() != -1) {
                wifi.put("ssid", cleanSsid(info.getSSID()));
                wifi.put("level", WifiManager.calculateSignalLevel(info.getRssi(), 5));
            }
        } else {
            wifi.put("enabled", false);
        }
        s.put("wifi", wifi);
        s.put("ip", ipAddress());
        s.put("url", webUrl());

        s.put("bluetooth", bluetoothState());
        s.put("foreground", foreground(c));
        s.put("accessibility", RemoteAccessibilityService.instance != null);
        s.put("unknown_sources", unknownSources(c));
        return s;
    }

    private static Object bluetoothState() {
        try {
            BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
            return bt == null ? JSONObject.NULL : (Object) bt.isEnabled();
        } catch (RuntimeException e) {
            return JSONObject.NULL;
        }
    }

    private static String cleanSsid(String ssid) {
        if (ssid == null || ssid.contains("unknown ssid")) {
            return "";
        }
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            return ssid.substring(1, ssid.length() - 1);
        }
        return ssid;
    }

    @SuppressWarnings("deprecation")
    private static Object foreground(Context c) {
        try {
            String pkg = Compat.SDK >= 22 ? foregroundByUsage(c) : null;
            if (pkg == null) {
                // До Android 5 — список задач; на новых он возвращает только свои окна
                ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
                List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
                if (tasks.isEmpty() || tasks.get(0).topActivity == null) {
                    return JSONObject.NULL;
                }
                pkg = tasks.get(0).topActivity.getPackageName();
            }
            PackageManager pm = c.getPackageManager();
            String label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            return new JSONObject().put("pkg", pkg).put("label", label);
        } catch (Exception e) {
            return JSONObject.NULL;
        }
    }

    /** Последнее приложение на переднем плане по статистике использования (Android 5.1+). */
    @SuppressWarnings("deprecation")
    private static String foregroundByUsage(Context c) {
        try {
            android.app.usage.UsageStatsManager usm =
                    (android.app.usage.UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
            long now = System.currentTimeMillis();
            android.app.usage.UsageEvents events = usm.queryEvents(now - 6 * 3600 * 1000L, now);
            android.app.usage.UsageEvents.Event e = new android.app.usage.UsageEvents.Event();
            String last = null;
            while (events.hasNextEvent()) {
                events.getNextEvent(e);
                if (e.getEventType() == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    last = e.getPackageName();
                }
            }
            return last;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String ipAddress() {
        try {
            String fallback = "";
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String name = ni.getName();
                        if (name.startsWith("wlan") || name.startsWith("eth")) {
                            return addr.getHostAddress();
                        }
                        fallback = addr.getHostAddress();
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return "";
        }
    }

    static String webUrl() {
        String ip = ipAddress();
        if (ip.isEmpty() || Core.port() <= 0) {
            return "";
        }
        return "http://" + ip + (Core.port() == 80 ? "" : ":" + Core.port());
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("system", Context.MODE_PRIVATE);
    }

    // ---------- изменение настроек ----------

    static void apply(Context c, JSONObject a) throws Exception {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        ContentResolver cr = c.getContentResolver();
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (a.has("volume")) {
            int v = Math.max(0, Math.min(max, a.getInt("volume")));
            am.setStreamVolume(AudioManager.STREAM_MUSIC, v, AudioManager.FLAG_SHOW_UI);
            if (v > 0) {
                prefs(c).edit().putInt("volume_before_mute", 0).apply();
            }
        }
        if (a.has("muted")) {
            setMuted(c, am, a.getBoolean("muted"));
        }
        if ((a.has("brightness") || a.has("timeout")) && !Compat.canWriteSettings(c)) {
            throw new Exception("Нет разрешения менять настройки экрана — включите расширенный доступ или разрешите в настройках ТВ");
        }
        if (a.has("brightness")) {
            int b = Math.max(1, Math.min(255, Math.round(a.getInt("brightness") * 255f / 100f)));
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, b);
            Activity act = Bridge.resumed;
            if (act != null) {
                final Activity target = act;
                final float level = b / 255f;
                Bridge.main.post(() -> {
                    WindowManager.LayoutParams lp = target.getWindow().getAttributes();
                    lp.screenBrightness = level;
                    target.getWindow().setAttributes(lp);
                });
            }
        }
        if (a.has("timeout")) {
            long t = a.getLong("timeout");
            int ms = t <= 0 || t > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(15000, t);
            Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, ms);
        }
        if (a.has("wifi")) {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            boolean ok;
            try {
                ok = wm != null && wm.setWifiEnabled(a.getBoolean("wifi"));
            } catch (SecurityException e) {
                ok = false;
            }
            if (!ok) {
                // Android 10+ не даёт приложениям переключать Wi-Fi — ядро сделает это через ADB
                if (Compat.SDK >= 29) {
                    throw new Exception("NEED_ADB:wifi");
                }
                throw new Exception("Не удалось переключить Wi-Fi");
            }
        }
        if (a.has("bluetooth")) {
            BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
            if (bt == null) {
                throw new Exception("На этом телевизоре нет Bluetooth");
            }
            boolean ok;
            try {
                ok = a.getBoolean("bluetooth") ? bt.enable() : bt.disable();
            } catch (SecurityException e) {
                ok = false;
            }
            if (!ok) {
                if (Compat.SDK >= 31) {
                    throw new Exception("NEED_ADB:bluetooth");
                }
                throw new Exception("Не удалось переключить Bluetooth");
            }
        }
    }

    private static void setMuted(Context c, AudioManager am, boolean muted) {
        int current = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        SharedPreferences p = prefs(c);
        if (muted && current > 0) {
            p.edit().putInt("volume_before_mute", current).apply();
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI);
        } else if (!muted && current == 0) {
            int restore = Math.max(1, p.getInt("volume_before_mute", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 3));
            p.edit().putInt("volume_before_mute", 0).apply();
            am.setStreamVolume(AudioManager.STREAM_MUSIC, restore, AudioManager.FLAG_SHOW_UI);
        }
    }

    // ---------- информация ----------

    /**
     * Возможности телевизора для трансляции: профили аппаратного декодера H.264,
     * настоящее разрешение панели и скорость сети — браузер подбирает под них качество.
     */
    @SuppressWarnings("deprecation")
    static JSONObject mirrorCaps(Context c) throws Exception {
        int profile = 1;
        int level = 0;
        String decoder = "";
        for (int i = 0; i < android.media.MediaCodecList.getCodecCount(); i++) {
            android.media.MediaCodecInfo ci = android.media.MediaCodecList.getCodecInfoAt(i);
            if (ci.isEncoder() || !Arrays.asList(ci.getSupportedTypes()).contains("video/avc")) {
                continue;
            }
            // Программные декодеры (OMX.google.*) слишком медленные для 1080p на этом ТВ
            boolean software = ci.getName().startsWith("OMX.google.") || ci.getName().startsWith("c2.android.");
            if (software && !decoder.isEmpty()) {
                continue;
            }
            int best = 1;
            int bestLevel = 0;
            try {
                for (android.media.MediaCodecInfo.CodecProfileLevel pl : ci.getCapabilitiesForType("video/avc").profileLevels) {
                    if (pl.profile == android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) {
                        best = Math.max(best, 3);
                    } else if (pl.profile == android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileMain) {
                        best = Math.max(best, 2);
                    }
                    bestLevel = Math.max(bestLevel, pl.level);
                }
            } catch (RuntimeException ignored) {
                // декодер без описания возможностей — считаем Baseline
            }
            if (decoder.isEmpty() || !software) {
                decoder = ci.getName();
                profile = best;
                level = bestLevel;
                if (!software) {
                    break;
                }
            }
        }
        if (MirrorLink.mode(c) == MirrorLink.SOFTWARE) {
            // После сбоев аппаратного декодера показываем программным, а он знает только Baseline
            profile = 1;
        }
        android.graphics.Point size = new android.graphics.Point();
        android.view.Display d = ((WindowManager) c.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        d.getRealSize(size);
        String net = "none";
        int link = 0;
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
        if (ni != null && ni.isConnected()) {
            if (ni.getType() == android.net.ConnectivityManager.TYPE_WIFI) {
                net = "wifi";
                WifiInfo wi = ((WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE)).getConnectionInfo();
                link = wi == null ? 0 : wi.getLinkSpeed();
            } else {
                net = ni.getType() == android.net.ConnectivityManager.TYPE_ETHERNET ? "ethernet" : "other";
            }
        }
        // Уровни H.264 в MediaCodecInfo — битовые флаги: 0x800 = 4.0, 0x1000 = 4.1, 0x2000 = 4.2, 0x4000 = 5.0
        int levelX10 = level >= 0x10000 ? 52 : level >= 0x8000 ? 51 : level >= 0x4000 ? 50 : level >= 0x2000 ? 42
                : level >= 0x1000 ? 41 : level >= 0x800 ? 40 : level >= 0x400 ? 32 : level > 0 ? 31 : 0;
        return new JSONObject()
                .put("decoder", decoder)
                .put("profile", profile == 3 ? "high" : profile == 2 ? "main" : "baseline")
                .put("level", levelX10)
                .put("display_w", Math.max(size.x, size.y))
                .put("display_h", Math.min(size.x, size.y))
                .put("refresh", Math.round(d.getRefreshRate()))
                .put("network", net)
                .put("link_mbps", link);
    }

    @SuppressWarnings("deprecation")
    static JSONObject info(Context c) throws Exception {
        JSONObject i = new JSONObject();
        i.put("model", Build.MODEL);
        i.put("manufacturer", Build.MANUFACTURER);
        i.put("android", Build.VERSION.RELEASE);
        i.put("sdk", Build.VERSION.SDK_INT);
        i.put("abi", Build.CPU_ABI);
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) c.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        i.put("resolution", Math.max(dm.widthPixels, dm.heightPixels) + " × " + Math.min(dm.widthPixels, dm.heightPixels)
                + ", " + dm.densityDpi + " dpi");
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        ((ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(mi);
        i.put("ram_total", mi.totalMem);
        i.put("ram_free", mi.availMem);
        StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
        i.put("storage_total", fs.getBlockCountLong() * fs.getBlockSizeLong());
        i.put("storage_free", fs.getAvailableBlocksLong() * fs.getBlockSizeLong());
        i.put("uptime_ms", SystemClock.elapsedRealtime());
        PackageInfo self = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
        i.put("launcher_version", self.versionName);
        i.put("launcher_code", self.versionCode);
        i.put("ip", ipAddress());
        i.put("url", webUrl());
        i.put("package", c.getPackageName());
        // Путь к APK — для запуска InputServer через app_process
        i.put("apk", c.getPackageCodePath());
        i.put("play_store", installed(c, "com.android.vending"));
        i.put("google_services", installed(c, "com.google.android.gms"));
        i.put("su", new File("/system/xbin/su").exists() || new File("/system/bin/su").exists()
                || new File("/sbin/su").exists());
        return i;
    }

    /** Системные флаги: читать их может любое приложение. */
    @SuppressWarnings("deprecation")
    static JSONObject systemFlags(Context c) throws Exception {
        ContentResolver cr = c.getContentResolver();
        String anim = Settings.Global.getString(cr, Settings.Global.WINDOW_ANIMATION_SCALE);
        boolean unknown = Settings.Secure.getInt(cr, Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1
                || Settings.Global.getInt(cr, "install_non_market_apps", 0) == 1;
        return new JSONObject()
                .put("window_animation_scale", anim == null ? "1.0" : anim)
                .put("stay_on_while_plugged_in", Settings.Global.getInt(cr, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0))
                .put("install_non_market_apps", unknown)
                .put("development_settings_enabled", Settings.Global.getInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1);
    }

    private static boolean installed(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    // ---------- приложения ----------

    static JSONObject launch(Context c, String id) throws Exception {
        if (AppRepository.SETTINGS_ID.equals(id)) {
            c.startActivity(new Intent(c, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return ok();
        }
        int slash = id.indexOf('/');
        if (slash <= 0) {
            throw new Exception("Некорректный id приложения");
        }
        Intent intent = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(new ComponentName(id.substring(0, slash), id.substring(slash + 1)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            c.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            // Запасной путь: штатная точка входа пакета (для ТВ-приложений — leanback)
            String pkg = id.substring(0, slash);
            Intent fallback = Compat.SDK >= 21 ? c.getPackageManager().getLeanbackLaunchIntentForPackage(pkg) : null;
            if (fallback == null) {
                fallback = c.getPackageManager().getLaunchIntentForPackage(pkg);
            }
            if (fallback == null) {
                throw new Exception("Не удалось запустить приложение");
            }
            c.startActivity(fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        return ok();
    }

    static JSONObject appAction(Context c, String id, String action) throws Exception {
        String pkg = id.contains("/") ? id.substring(0, id.indexOf('/')) : id;
        if (pkg.startsWith("launcher:")) {
            pkg = c.getPackageName();
        }
        switch (action) {
            case "info":
                start(c, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)));
                break;
            case "uninstall":
                ApplicationInfo ai = c.getPackageManager().getApplicationInfo(pkg, 0);
                if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
                    throw new Exception("Системное приложение нельзя удалить");
                }
                start(c, new Intent(Intent.ACTION_DELETE, Uri.fromParts("package", pkg, null)));
                break;
            case "stop":
                ((ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE)).killBackgroundProcesses(pkg);
                break;
            default:
                throw new Exception("Неизвестное действие");
        }
        return ok();
    }

    private static void start(Context c, Intent intent) throws Exception {
        try {
            c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException e) {
            throw new Exception("Этот раздел недоступен на телевизоре");
        }
    }

    // ---------- скрытые разделы настроек ----------

    private static final String SETTINGS_PKG = "com.android.settings";

    /** Разделы Android, которые производители ТВ часто убирают из меню. {ключ, название, описание, action или cmp:класс} */
    private static final String[][] HIDDEN = {
            {"wifi_display", "Беспроводной дисплей", "Miracast: экран телефона или ноутбука на ТВ", "android.settings.WIFI_DISPLAY_SETTINGS"},
            {"daydream", "Заставка", "Часы или фото, пока телевизор простаивает", "android.settings.DREAM_SETTINGS"},
            {"vpn", "VPN", "Подключение через VPN-сервер", "cmp:com.android.settings.Settings$VpnSettingsActivity"},
            {"tether", "Точка доступа", "Раздать интернет с телевизора", "cmp:com.android.settings.Settings$TetherSettingsActivity"},
            {"running", "Работающие приложения", "Что запущено и сколько памяти занимает", "cmp:com.android.settings.Settings$RunningServicesActivity"},
            {"accounts", "Аккаунты", "Аккаунты и синхронизация", "android.settings.SYNC_SETTINGS"},
            {"home", "Главный экран", "Выбор лаунчера по умолчанию", "android.settings.HOME_SETTINGS"},
            {"wifi_advanced", "Wi-Fi: дополнительно", "Статический IP, прокси, MAC-адрес", "android.settings.WIFI_IP_SETTINGS"},
            {"wifi_p2p", "Wi-Fi Direct", "Прямое подключение устройств без роутера", "cmp:com.android.settings.Settings$WifiP2pSettingsActivity"},
            {"data_usage", "Передача данных", "Сколько трафика тратят приложения", "cmp:com.android.settings.Settings$DataUsageSummaryActivity"},
            {"location", "Местоположение", "Доступ приложений к геопозиции", "android.settings.LOCATION_SOURCE_SETTINGS"},
            {"print", "Печать", "Службы печати", "android.settings.ACTION_PRINT_SETTINGS"},
            {"tts", "Синтез речи", "Голос для озвучивания текста", "com.android.settings.TTS_SETTINGS"},
            {"device_admin", "Администраторы устройства", "Приложения с правами администратора", "cmp:com.android.settings.Settings$DeviceAdminSettingsActivity"},
            {"notification_access", "Доступ к уведомлениям", "Какие приложения читают уведомления", "cmp:com.android.settings.Settings$NotificationAccessSettingsActivity"},
            {"users", "Пользователи", "Несколько профилей на одном ТВ", "cmp:com.android.settings.Settings$UserSettingsActivity"},
            {"battery", "Энергопотребление", "Какие приложения нагружают систему", "android.intent.action.POWER_USAGE_SUMMARY"},
            {"usage_stats", "Статистика использования", "Как часто запускаются приложения", "cmp:com.android.settings.UsageStats"},
            {"testing", "Тестирование", "Скрытое меню *#*#4636#*#*: сеть, Wi-Fi, статистика", "cmp:com.android.settings.TestingSettings"},
            {"nfc", "NFC", "Бесконтактная связь", "android.settings.NFC_SETTINGS"},
    };

    private static Intent hiddenIntent(String target) {
        if (target.startsWith("cmp:")) {
            return new Intent().setClassName(SETTINGS_PKG, target.substring(4));
        }
        return new Intent(target);
    }

    /** Можно ли открыть экран: он есть в прошивке и доступен сторонним приложениям. */
    private static boolean openable(PackageManager pm, Intent intent) {
        android.content.pm.ResolveInfo ri = pm.resolveActivity(intent, 0);
        return ri != null && ri.activityInfo != null && ri.activityInfo.exported
                && (ri.activityInfo.permission == null || ri.activityInfo.permission.isEmpty());
    }

    static JSONObject screens(Context c) throws Exception {
        PackageManager pm = c.getPackageManager();
        org.json.JSONArray hidden = new org.json.JSONArray();
        java.util.Set<String> known = new java.util.HashSet<>();
        for (String[] h : HIDDEN) {
            if (openable(pm, hiddenIntent(h[3]))) {
                hidden.put(new JSONObject().put("key", h[0]).put("title", h[1]).put("desc", h[2]));
            }
            if (h[3].startsWith("cmp:")) {
                known.add(h[3].substring(4));
            }
        }
        org.json.JSONArray all = new org.json.JSONArray();
        try {
            android.content.pm.PackageInfo pi = pm.getPackageInfo(SETTINGS_PKG, PackageManager.GET_ACTIVITIES);
            if (pi.activities != null) {
                for (android.content.pm.ActivityInfo ai : pi.activities) {
                    boolean free = ai.permission == null || ai.permission.isEmpty();
                    if (ai.exported && ai.enabled && free && !known.contains(ai.name)) {
                        all.put(new JSONObject().put("key", "cmp:" + ai.name).put("title", prettyName(ai.name)));
                    }
                }
            }
        } catch (PackageManager.NameNotFoundException ignored) {
            // нестандартная прошивка без пакета настроек
        }
        return new JSONObject().put("hidden", hidden).put("all", all);
    }

    /** com.android.settings.Settings$WifiDisplaySettingsActivity → «Wifi Display». */
    static String prettyName(String cls) {
        String n = cls.substring(Math.max(cls.lastIndexOf('.'), cls.lastIndexOf('$')) + 1);
        n = n.replace("Activity", "").replace("Settings", "").replace("Setting", "");
        if (n.isEmpty()) {
            n = cls.substring(cls.lastIndexOf('.') + 1);
        }
        return n.replaceAll("([a-z])([A-Z])", "$1 $2").trim();
    }

    static JSONObject open(Context c, String screen) throws Exception {
        for (String[] h : HIDDEN) {
            if (h[0].equals(screen)) {
                start(c, hiddenIntent(h[3]));
                return ok();
            }
        }
        if (screen.startsWith("cmp:")) {
            String cls = screen.substring(4);
            if (!cls.startsWith(SETTINGS_PKG + ".")) {
                throw new Exception("Можно открывать только экраны системных настроек");
            }
            start(c, hiddenIntent(screen));
            return ok();
        }
        String action;
        switch (screen) {
            case "wifi": action = Settings.ACTION_WIFI_SETTINGS; break;
            case "display": action = Settings.ACTION_DISPLAY_SETTINGS; break;
            case "sound": action = Settings.ACTION_SOUND_SETTINGS; break;
            case "date": action = Settings.ACTION_DATE_SETTINGS; break;
            case "language": action = Settings.ACTION_LOCALE_SETTINGS; break;
            case "apps": action = Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS; break;
            case "storage": action = Settings.ACTION_INTERNAL_STORAGE_SETTINGS; break;
            case "bluetooth": action = Settings.ACTION_BLUETOOTH_SETTINGS; break;
            case "developer": action = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS; break;
            case "accessibility": action = Settings.ACTION_ACCESSIBILITY_SETTINGS; break;
            case "security": action = Settings.ACTION_SECURITY_SETTINGS; break;
            case "about": action = Settings.ACTION_DEVICE_INFO_SETTINGS; break;
            case "reset": action = Settings.ACTION_PRIVACY_SETTINGS; break;
            case "input": action = Settings.ACTION_INPUT_METHOD_SETTINGS; break;
            default: action = Settings.ACTION_SETTINGS; break;
        }
        start(c, new Intent(action));
        return ok();
    }

    /** Что за APK загружен: пакет, версия и совпадает ли подпись с установленной LockFlow-TV. */
    static JSONObject inspectApk(Context c, String path) throws Exception {
        PackageManager pm = c.getPackageManager();
        PackageInfo apk = pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES);
        if (apk == null) {
            throw new Exception("Не удалось прочитать APK — файл повреждён");
        }
        PackageInfo current = pm.getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNATURES);
        Object sameSignature = apk.signatures == null || apk.signatures.length == 0
                ? JSONObject.NULL
                : (Object) Arrays.equals(apk.signatures, current.signatures);
        return new JSONObject()
                .put("package", apk.packageName)
                .put("version_name", apk.versionName == null ? "" : apk.versionName)
                .put("version_code", apk.versionCode)
                .put("current_name", current.versionName)
                .put("current_code", current.versionCode)
                .put("same_package", c.getPackageName().equals(apk.packageName))
                .put("same_signature", sameSignature);
    }

    static JSONObject install(Context c, String path, String name, boolean update) throws Exception {
        File f = new File(path);
        if (!f.exists()) {
            throw new Exception("Файл не найден");
        }
        if (update) {
            Bridge.post("toast", new JSONObject().put("text", "Обновление LockFlow-TV")
                    .put("detail", "Выберите «Установить» и нажмите OK"));
        }
        if (Compat.SDK >= 21) {
            // Android 7+ запрещает передавать установщику file://-ссылки — ставим через сессию
            installSession(c, f);
        } else {
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(Uri.fromFile(f), "application/vnd.android.package-archive");
            start(c, intent);
        }
        return new JSONObject().put("ok", true).put("unknown_sources", unknownSources(c));
    }

    private static void installSession(Context c, File f) throws Exception {
        android.content.pm.PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        android.content.pm.PackageInstaller.SessionParams params = new android.content.pm.PackageInstaller.SessionParams(
                android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int id = pi.createSession(params);
        try (android.content.pm.PackageInstaller.Session s = pi.openSession(id)) {
            try (java.io.InputStream in = new java.io.FileInputStream(f);
                 java.io.OutputStream out = s.openWrite("base.apk", 0, f.length())) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                s.fsync(out);
            }
            android.app.PendingIntent done = android.app.PendingIntent.getBroadcast(c, id,
                    new Intent(c, InstallReceiver.class),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT | Compat.mutable());
            s.commit(done.getIntentSender());
        }
    }

    /** Разрешена ли установка из неизвестных источников (на Android 8+ — для LockFlow-TV). */
    @SuppressWarnings("deprecation")
    static boolean unknownSources(Context c) {
        if (Compat.SDK >= 26) {
            return c.getPackageManager().canRequestPackageInstalls();
        }
        return Settings.Secure.getInt(c.getContentResolver(), Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1;
    }

    // ---------- снимок экрана ----------

    /**
     * Снимок экрана LockFlow-TV для веб-пульта: рисуем своё окно в картинку.
     * Чужие приложения без root снять нельзя — только наши экраны.
     */
    static JSONObject screenshot(Context c) throws Exception {
        Activity a = Bridge.resumed;
        if (a == null) {
            throw new Exception("Сейчас на экране не LockFlow-TV — снимок возможен только для его экранов");
        }
        android.view.View root = a.getWindow().getDecorView();
        int w = root.getWidth();
        int h = root.getHeight();
        if (w <= 0 || h <= 0) {
            throw new Exception("Экран ещё не готов");
        }
        float scale = Math.min(1f, 1280f / w);
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(Math.round(w * scale), Math.round(h * scale),
                android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(b);
        canvas.scale(scale, scale);
        root.draw(canvas);
        File out = new File(c.getCacheDir(), "screen.jpg");
        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(out)) {
            b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, fo);
        } finally {
            b.recycle();
        }
        return new JSONObject().put("path", out.getAbsolutePath()).put("width", w).put("height", h);
    }

    // ---------- пульт ----------

    static JSONObject key(Context c, String key) throws Exception {
        int media = mediaKey(key);
        if (media != 0) {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            long now = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, media, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, media, 0));
            return ok();
        }
        if (key.equals("volup") || key.equals("voldown")) {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    key.equals("volup") ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
            return ok();
        }
        if (key.equals("mute")) {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            setMuted(c, am, am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0);
            return ok();
        }
        if (key.equals("home")) {
            goHome(c);
            return ok();
        }
        if (key.equals("back") && MirrorLink.stopFromKey()) {
            return ok();
        }
        int code = navKey(key);
        if (Bridge.resumed != null) {
            // В своё окно приложение может посылать события без особых разрешений
            new Instrumentation().sendKeyDownUpSync(code);
            return ok();
        }
        RemoteAccessibilityService service = RemoteAccessibilityService.instance;
        if (service != null && service.handleKey(key)) {
            return ok();
        }
        if (service == null) {
            throw new Exception("Чтобы управлять другими приложениями, включите «Веб-пульт LockFlow-TV» в Специальных возможностях телевизора");
        }
        throw new Exception("Это приложение не поддерживает такое управление");
    }

    /** Перезапуск зависшей службы отладки. Право выдаётся при первом включении расширенного доступа. */
    static JSONObject restartAdb(Context c) throws Exception {
        android.content.ContentResolver r = c.getContentResolver();
        try {
            Settings.Global.putInt(r, Settings.Global.ADB_ENABLED, 0);
            Thread.sleep(1500);
        } finally {
            Settings.Global.putInt(r, Settings.Global.ADB_ENABLED, 1);
        }
        return ok();
    }

    static void goHome(Context c) {
        c.startActivity(new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .setClass(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
    }

    private static int navKey(String key) {
        switch (key) {
            case "up": return KeyEvent.KEYCODE_DPAD_UP;
            case "down": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "left": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "back": return KeyEvent.KEYCODE_BACK;
            case "menu": return KeyEvent.KEYCODE_MENU;
            default: return KeyEvent.KEYCODE_DPAD_CENTER;
        }
    }

    private static int mediaKey(String key) {
        switch (key) {
            case "playpause": return KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            case "next": return KeyEvent.KEYCODE_MEDIA_NEXT;
            case "prev": return KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            case "stop": return KeyEvent.KEYCODE_MEDIA_STOP;
            default: return 0;
        }
    }

    static JSONObject text(Context c, String text, boolean replace) throws Exception {
        RemoteAccessibilityService service = RemoteAccessibilityService.instance;
        if (service == null) {
            throw new Exception("Для ввода текста включите «Веб-пульт LockFlow-TV» в Специальных возможностях телевизора");
        }
        if (!service.typeText(text, replace)) {
            throw new Exception("На экране телевизора нет активного поля ввода");
        }
        return ok();
    }
}
