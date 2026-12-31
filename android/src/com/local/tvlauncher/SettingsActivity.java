package com.local.tvlauncher;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Настройки в стиле tvOS: слева крупная иконка раздела, справа список. */
public class SettingsActivity extends Activity implements Bridge.Listener {
    private interface IntChoice {
        void pick(int index);
    }

    private interface Toggle {
        void set(boolean on) throws Exception;
    }

    private interface Action {
        void run() throws Exception;
    }

    private static final String[] TIMEOUT_LABELS = {"5 минут", "15 минут", "30 минут", "1 час", "4 часа", "Никогда"};
    private static final int[] TIMEOUT_VALUES = {300000, 900000, 1800000, 3600000, 14400000, Integer.MAX_VALUE};

    private ImageView wallpaperView;
    private ImageView pageIcon;
    private TextView pageTitle;
    private TextView pageHint;
    /** Пояснение страницы; при фокусе на строке его сменяет описание строки. */
    private String pageDefaultHint = "";
    private String pickerTitle = "";
    private List<String> pickerOptions = new ArrayList<>();
    private int pickerIndex;
    private IntChoice pickerCallback;
    private int pickerIcon = Glyph.GEAR;
    private LinearLayout list;
    private ScrollView listScroll;
    private Overlays.Banner banner;
    private String page = "main";
    private final Deque<String[]> stack = new ArrayDeque<>();
    private JSONObject config = new JSONObject();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.init(this);
        Core.ensureStarted(this);
        setContentView(buildUi());
        Bridge.addListener(this);
        config = Core.config();
        loadWallpaper();
        String requested = getIntent().getStringExtra("page");
        if (requested != null && !requested.isEmpty()) {
            page = requested;
        }
        render(0);
    }

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        wallpaperView = new ImageView(this);
        wallpaperView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(wallpaperView, new FrameLayout.LayoutParams(-1, -1));
        View dim = new View(this);
        dim.setBackgroundColor(0x8C000000);
        root.addView(dim, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(row, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER);
        row.addView(left, new LinearLayout.LayoutParams(0, -1, 1f));

        pageIcon = new ImageView(this);
        left.addView(pageIcon, new LinearLayout.LayoutParams(Ui.px(280), Ui.px(280)));
        pageTitle = Ui.text(this, 56, Ui.TEXT, Ui.BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
        tlp.topMargin = Ui.px(56);
        left.addView(pageTitle, tlp);
        pageHint = Ui.text(this, 26, Ui.TEXT3, Ui.REGULAR);
        pageHint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(Ui.px(620), -2);
        hlp.topMargin = Ui.px(20);
        left.addView(pageHint, hlp);

        listScroll = new ScrollView(this);
        listScroll.setVerticalScrollBarEnabled(false);
        listScroll.setClipToPadding(false);
        // Список — на «стеклянной» панели, как карточки веб-пульта
        listScroll.setPadding(0, Ui.px(20), 0, Ui.px(20));
        listScroll.setBackground(Ui.glass(34));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(Math.round(Ui.screenW * 0.47f), -1);
        rlp.rightMargin = Math.round(Ui.screenW * 0.06f);
        rlp.topMargin = Ui.px(90);
        rlp.bottomMargin = Ui.px(90);
        row.addView(listScroll, rlp);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        // Поля по бокам — место для увеличенной строки в фокусе внутри списка:
        // на Android 4.4 то, что вылезло за край контейнера, не перерисовывается
        list.setPadding(Ui.px(24), Ui.px(8), Ui.px(24), Ui.px(8));
        list.setClipToPadding(false);
        listScroll.addView(list, new ViewGroup.LayoutParams(-1, -2));

        banner = new Overlays.Banner(this);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        blp.topMargin = Ui.px(40);
        blp.rightMargin = Ui.px(40);
        root.addView(banner, blp);
        return root;
    }

    private void loadWallpaper() {
        final JSONObject cfg = config;
        new Thread(() -> {
            Bitmap b = Wallpaper.load(this, cfg);
            if (b != null) {
                Bridge.main.post(() -> wallpaperView.setImageBitmap(b));
            }
        }).start();
    }

    // ---------- навигация ----------

    private void open(String next) {
        stack.push(new String[]{page, String.valueOf(focusedIndex())});
        page = next;
        render(0);
    }

    @Override
    public void onBackPressed() {
        if (stack.isEmpty()) {
            finish();
            return;
        }
        String[] prev = stack.pop();
        page = prev[0];
        render(Integer.parseInt(prev[1]));
    }

    private int focusedIndex() {
        View f = getCurrentFocus();
        for (int i = 0; i < list.getChildCount(); i++) {
            if (list.getChildAt(i) == f) {
                return i;
            }
        }
        return 0;
    }

    private void refresh() {
        render(focusedIndex());
    }

    private static int iconFor(String page) {
        switch (page) {
            case "look": return Glyph.PALETTE;
            case "av": return Glyph.SPEAKER;
            case "net": return Glyph.WIFI;
            case "remote": return Glyph.REMOTE;
            case "apps": return Glyph.GRID;
            case "android": return Glyph.SLIDERS;
            case "about": return Glyph.INFO;
            case "security": return Glyph.SHIELD;
            case "advanced": return Glyph.SHIELD;
            case "access": return Glyph.ACCESS;
            case "allscreens": return Glyph.SLIDERS;
            default: return Glyph.GEAR;
        }
    }

    private void render(int focusIndex) {
        list.removeAllViews();
        pageHint.setText("");
        pageIcon.setImageDrawable(new Glyph("picker".equals(page) ? pickerIcon : iconFor(page), 0xE6FFFFFF));
        try {
            switch (page) {
                case "picker": picker(); break;
                case "look": look(); break;
                case "av": av(); break;
                case "net": net(); break;
                case "remote": remote(); break;
                case "apps": apps(); break;
                case "android": android(); break;
                case "about": about(); break;
                case "security": securityLog(); break;
                case "advanced": advanced(); break;
                case "access": accessibility(); break;
                case "allscreens": allScreens(); break;
                default: main(); break;
            }
        } catch (Exception e) {
            info("Ошибка", e.getMessage());
        }
        pageDefaultHint = pageHint.getText().toString();
        View target = null;
        for (int i = Math.min(focusIndex, list.getChildCount() - 1); i >= 0 && target == null; i--) {
            View v = list.getChildAt(i);
            if (v.isFocusable()) {
                target = v;
            }
        }
        for (int i = 0; target == null && i < list.getChildCount(); i++) {
            if (list.getChildAt(i).isFocusable()) {
                target = list.getChildAt(i);
            }
        }
        if (target != null) {
            target.requestFocus();
        }
        if (focusIndex == 0) {
            listScroll.scrollTo(0, 0);
        }
    }

    // ---------- страницы ----------

    private void main() throws Exception {
        pageTitle.setText("Настройки");
        JSONObject state = TvSystem.state(this);
        JSONObject wifi = state.optJSONObject("wifi");
        pageHint.setText("LockFlow-TV " + TvSystem.info(this).optString("launcher_version"));
        nav(Glyph.PALETTE, "Оформление", presetName(config.optString("wallpaper")), "look");
        desc("Обои, акцентный цвет, размер плиток и витрина");
        nav(Glyph.SPEAKER, "Изображение и звук", "", "av");
        desc("Громкость, яркость и отключение экрана");
        nav(Glyph.WIFI, "Сеть", wifi != null ? wifi.optString("ssid") : "", "net");
        desc("Wi-Fi, Bluetooth и IP-адрес телевизора");
        nav(Glyph.ACCESS, "Специальные возможности", config.optBoolean("filter_enabled") ? "фильтр вкл" : "", "access");
        desc("Фильтр синего света, затемнение и режим мыши — как в новых версиях Android");
        nav(Glyph.REMOTE, "Веб-пульт", state.optString("url").replace("http://", ""), "remote");
        desc("Управление с компьютера и телефона: подключённые устройства и журнал безопасности");
        JSONArray hidden = Core.cmd("layout", (String) null).optJSONArray("hidden");
        nav(Glyph.GRID, "Приложения", hidden != null && hidden.length() > 0 ? "Скрыто: " + hidden.length() : "", "apps");
        desc("Скрытые приложения и порядок на главном экране");
        nav(Glyph.SLIDERS, "Системные настройки Android", "", "android");
        desc("Стандартные и скрытые производителем разделы Android");
        nav(Glyph.SHIELD, "Расширенный доступ", config.optBoolean("adb_trusted") ? "включён" : "", "advanced");
        desc("Тихая установка, снимки любых приложений, скорость анимаций и другие возможности Android 4.4 без root");
        nav(Glyph.INFO, "Об устройстве", android.os.Build.MODEL, "about");
        desc("Модель, память, версия Android и LockFlow-TV");
    }

    private void look() {
        pageTitle.setText("Оформление");
        pageHint.setText("Свои обои и название телевизора можно задать в веб-пульте");

        JSONArray presets = parseArray(Core.cmd("wallpapers", (String) null));
        final List<String> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (int i = 0; presets != null && i < presets.length(); i++) {
            JSONObject p = presets.optJSONObject(i);
            ids.add(p.optString("id"));
            names.add(p.optString("name"));
        }
        if (new File(getFilesDir(), "wallpaper.img").exists()) {
            ids.add("custom");
            names.add("Своё фото");
        }
        choice("Обои", names, ids.indexOf(config.optString("wallpaper")), i -> setConfig("wallpaper", ids.get(i)));
        desc("Фон главного экрана. Своё фото можно загрузить в веб-пульте");

        JSONArray accents = parseArray(Core.cmd("accents", (String) null));
        final List<String> colors = new ArrayList<>();
        List<String> accentNames = new ArrayList<>();
        for (int i = 0; accents != null && i < accents.length(); i++) {
            colors.add(accents.optJSONObject(i).optString("color"));
            accentNames.add(accents.optJSONObject(i).optString("name"));
        }
        choice("Акцентный цвет", accentNames, colors.indexOf(config.optString("accent")), i -> setConfig("accent", colors.get(i)));
        desc("Цвет кода подключения, ползунков и веб-пульта");

        List<String> cols = new ArrayList<>();
        for (int n = 4; n <= 7; n++) {
            cols.add(String.valueOf(n));
        }
        choice("Плиток в ряду", cols, config.optInt("columns", 5) - 4, i -> setConfig("columns", i + 4));
        desc("Меньше плиток — крупнее значки и подписи");
        List<String> labelModes = new ArrayList<>();
        labelModes.add("При выборе");
        labelModes.add("Всегда");
        choice("Подписи под плитками", labelModes, "always".equals(config.optString("labels")) ? 1 : 0,
                i -> setConfig("labels", i == 1 ? "always" : "focus"));
        desc("Названия под всеми плитками или только под выбранной");
        toggle("Витрина", config.optBoolean("top_shelf", true), on -> setConfig("top_shelf", on));
        desc("Выбранное приложение из верхнего ряда показывается крупно на весь экран, как в tvOS");
        toggle("24-часовой формат времени", config.optBoolean("clock_24h", true), on -> setConfig("clock_24h", on));
        info("Название телевизора", config.optString("tv_name"));
        desc("Меняется в веб-пульте: Оформление → Название телевизора");
    }

    private void av() throws Exception {
        pageTitle.setText("Изображение и звук");
        pageHint.setText("Стрелками влево и вправо меняйте значение");
        JSONObject s = TvSystem.state(this);
        slider("Громкость", 0, s.optInt("volume_max", 15), 1, s.optInt("volume"), "", v -> system("volume", v));
        slider("Яркость", 0, 100, 5, s.optInt("brightness"), "%", v -> system("brightness", v));
        int timeout = s.optInt("timeout");
        int idx = TIMEOUT_VALUES.length - 1;
        for (int i = 0; i < TIMEOUT_VALUES.length; i++) {
            if (timeout <= TIMEOUT_VALUES[i]) {
                idx = i;
                break;
            }
        }
        List<String> labels = new ArrayList<>();
        for (String l : TIMEOUT_LABELS) {
            labels.add(l);
        }
        choice("Отключать экран через", labels, idx, i -> system("timeout", TIMEOUT_VALUES[i]));
        action("Настройки экрана Android", "", () -> TvSystem.open(this, "display"));
        action("Настройки звука Android", "", () -> TvSystem.open(this, "sound"));
    }

    private void net() throws Exception {
        pageTitle.setText("Сеть");
        JSONObject s = TvSystem.state(this);
        JSONObject wifi = s.optJSONObject("wifi");
        boolean wifiOn = wifi != null && wifi.optBoolean("enabled");
        toggle("Wi-Fi", wifiOn, on -> {
            system("wifi", on);
            Bridge.main.postDelayed(this::refresh, 1500);
        });
        if (wifi != null && !wifi.optString("ssid").isEmpty()) {
            info("Сеть", wifi.optString("ssid") + "  ·  сигнал " + wifi.optInt("level") + "/4");
        }
        info("IP-адрес", s.optString("ip").isEmpty() ? "нет подключения" : s.optString("ip"));
        if (!s.isNull("bluetooth")) {
            toggle("Bluetooth", s.optBoolean("bluetooth"), on -> {
                system("bluetooth", on);
                Bridge.main.postDelayed(this::refresh, 1500);
            });
        }
        action("Настройки Wi-Fi Android", "", () -> TvSystem.open(this, "wifi"));
        if (!s.isNull("bluetooth")) {
            action("Настройки Bluetooth Android", "", () -> TvSystem.open(this, "bluetooth"));
        }
    }

    private void remote() throws Exception {
        pageTitle.setText("Веб-пульт");
        String url = TvSystem.webUrl();
        pageHint.setText(url.isEmpty()
                ? "Подключите телевизор к сети"
                : "Управлять телевизором могут только устройства, которые вы подключили здесь");
        info("Адрес", url.isEmpty() ? "нет сети" : url);
        JSONObject sec = Core.cmd("security", (String) null);
        JSONObject pairing = sec.optJSONObject("pairing");
        long locked = pairing == null ? 0 : pairing.optLong("locked_for");
        action("Подключить новое устройство", locked > 0 ? "заблокировано " + ((locked + 59) / 60) + " мин" : "", () -> {
            JSONObject r = Core.cmd("openPairing", (String) null);
            if (r.has("error")) {
                banner.show("Не получилось", r.optString("error"));
            }
            // Окно подключения покажет главный экран (событие pairWindow)
        });

        header("Подключённые устройства");
        JSONArray devices = parseArray(Core.cmd("devices", (String) null));
        if (devices == null || devices.length() == 0) {
            info("Пока нет", "");
        } else {
            for (int i = 0; i < devices.length(); i++) {
                final JSONObject d = devices.optJSONObject(i);
                String ip = d.optString("last_ip");
                action(d.optString("name"), (ip.isEmpty() ? "" : ip + "  ·  ") + "Отключить", () -> {
                    Core.cmd("revokeDevice", new JSONObject().put("id", d.optString("id")));
                    banner.show("Устройство отключено", d.optString("name"));
                    refresh();
                });
            }
            action("Отключить все устройства", "", () -> confirmTwice("Отключить все устройства?", () -> {
                Core.cmd("revokeAll", (String) null);
                banner.show("Все устройства отключены", "Каждому понадобится новый код");
                refresh();
            }));
        }
        JSONArray events = sec.optJSONArray("events");
        nav("Журнал безопасности", events == null || events.length() == 0 ? "" : "событий: " + events.length(), "security");

        header("Управление другими приложениями");
        boolean on = RemoteAccessibilityService.instance != null;
        action("Стрелки и ввод текста с ПК", on ? "Включено" : "Выключено", () -> {
            TvSystem.open(this, "accessibility");
            banner.show("Включите «Веб-пульт LockFlow-TV»", "Тогда стрелки, OK и ввод текста с ПК заработают в любых приложениях");
        });
    }

    private void picker() {
        pageTitle.setText(pickerTitle);
        pageHint.setText("Выберите вариант и нажмите OK");
        for (int i = 0; i < pickerOptions.size(); i++) {
            final int index = i;
            row(pickerOptions.get(i), i == pickerIndex ? "✓" : "", false).setOnClickListener(v -> {
                if (pickerCallback != null) {
                    pickerCallback.pick(index);
                }
                onBackPressed();
            });
        }
        // Фокус — на текущем варианте
        final int selected = pickerIndex;
        list.post(() -> {
            if (selected < list.getChildCount()) {
                list.getChildAt(selected).requestFocus();
            }
        });
    }

    private void securityLog() {
        pageTitle.setText("Журнал");
        pageHint.setText("Подключения, неверные коды и отклонённые запросы");
        JSONArray events = Core.cmd("security", (String) null).optJSONArray("events");
        if (events == null || events.length() == 0) {
            info("Событий пока нет", "");
            return;
        }
        java.text.DateFormat fmt = new java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.getDefault());
        for (int i = 0; i < Math.min(events.length(), 40); i++) {
            JSONObject e = events.optJSONObject(i);
            String ip = e.optString("ip");
            info(e.optString("detail") + (ip.isEmpty() ? "" : "  ·  " + ip), fmt.format(new java.util.Date(e.optLong("at"))));
        }
    }

    private long confirmUntil;

    /** Опасное действие — нужно нажать OK второй раз в течение 4 секунд. */
    private void confirmTwice(String question, Action action) throws Exception {
        long now = android.os.SystemClock.uptimeMillis();
        if (now < confirmUntil) {
            confirmUntil = 0;
            action.run();
        } else {
            confirmUntil = now + 4000;
            banner.show(question, "Нажмите OK ещё раз, чтобы подтвердить");
        }
    }

    private static final String[] TIMES = {"18:00", "19:00", "20:00", "21:00", "22:00", "23:00", "00:00",
            "05:00", "06:00", "07:00", "08:00", "09:00"};

    private void accessibility() {
        pageTitle.setText("Специальные возможности");
        pageHint.setText("Возможности новых версий Android для этого телевизора");
        header("Фильтр экрана");
        toggle("Фильтр синего света", config.optBoolean("filter_enabled"), on -> setConfig("filter_enabled", on));
        desc("Тёплый оттенок поверх всех приложений: меньше нагрузки на глаза вечером. Как «Ночная подсветка» в Android 7");
        slider("Теплота", 0, 100, 10, config.optInt("filter_warmth", 50), "%", v -> setConfig("filter_warmth", v));
        desc("Насколько тёплым будет изображение");
        slider("Затемнение", 0, 90, 10, config.optInt("filter_dim", 0), "%", v -> setConfig("filter_dim", v));
        desc("Темнее минимальной яркости — для просмотра в темноте. Как «Сверхтёмный режим» в Android 12");
        toggle("По расписанию", config.optBoolean("filter_schedule"), on -> setConfig("filter_schedule", on));
        desc("Фильтр включается сам в заданное время");
        final List<String> times = java.util.Arrays.asList(TIMES);
        choice("Включать в", times, Math.max(0, times.indexOf(config.optString("filter_from", "22:00"))),
                i -> setConfig("filter_from", TIMES[i]));
        choice("Выключать в", times, Math.max(0, times.indexOf(config.optString("filter_to", "07:00"))),
                i -> setConfig("filter_to", TIMES[i]));

        header("Управление");
        toggle("Режим мыши", MouseMode.isActive(), on -> MouseMode.get(this).setActive(on));
        desc("Курсор для приложений под сенсорный экран: стрелки двигают, OK — нажатие, CH± — прокрутка, Menu — выход. "
                + "Также можно водить тачпадом в веб-пульте");
        boolean service = RemoteAccessibilityService.instance != null;
        info("Стрелки пульта для мыши", service ? "работают" : "нужна служба");
        desc(service ? "Служба «Веб-пульт LockFlow-TV» включена"
                : "Включите «Веб-пульт LockFlow-TV» в Специальных возможностях Android или включите Расширенный доступ");
        info("Точные нажатия", config.optBoolean("adb_trusted") ? "через расширенный доступ" : "по элементам");
        desc("С расширенным доступом курсор нажимает точно в точку — работает и в браузерах и играх");
    }

    private void apps() {
        pageTitle.setText("Приложения");
        pageHint.setText("Скрытые приложения не видны на главном экране, но остаются установленными");
        action("Упорядочить по алфавиту", "", () -> {
            Core.cmd("layoutOp", new JSONObject().put("op", "reset"));
            Bridge.post("layout", new JSONObject());
            banner.show("Готово", "Приложения расставлены по алфавиту");
        });
        header("Скрытые");
        JSONArray hidden = Core.cmd("layout", (String) null).optJSONArray("hidden");
        if (hidden == null || hidden.length() == 0) {
            info("Скрытых приложений нет", "");
        } else {
            for (int i = 0; i < hidden.length(); i++) {
                final JSONObject a = hidden.optJSONObject(i);
                action(a.optString("label"), "Показать", () -> {
                    Core.cmd("layoutOp", new JSONObject().put("op", "hide").put("id", a.optString("id")).put("value", false));
                    Bridge.post("layout", new JSONObject());
                    refresh();
                });
            }
        }
        header("Android");
        action("Все приложения", "", () -> TvSystem.open(this, "apps"));
    }

    private void android() {
        pageTitle.setText("Android");
        pageHint.setText("Стандартные разделы настроек телевизора");
        String[][] items = {
                {"Все настройки", "settings"}, {"Экран", "display"}, {"Звук", "sound"},
                {"Wi-Fi", "wifi"}, {"Дата и время", "date"}, {"Язык", "language"},
                {"Клавиатура и ввод", "input"}, {"Память", "storage"}, {"Приложения", "apps"},
                {"Безопасность", "security"}, {"Специальные возможности", "accessibility"},
                {"Для разработчиков", "developer"}, {"Сброс", "reset"}, {"О телевизоре", "about"},
        };
        for (final String[] item : items) {
            action(item[0], "", () -> TvSystem.open(this, item[1]));
        }
        try {
            JSONObject screens = TvSystem.screens(this);
            JSONArray hidden = screens.optJSONArray("hidden");
            if (hidden != null && hidden.length() > 0) {
                header("Скрыто производителем");
                for (int i = 0; i < hidden.length(); i++) {
                    final JSONObject h = hidden.optJSONObject(i);
                    action(h.optString("title"), "", () -> TvSystem.open(this, h.optString("key")));
                    desc(h.optString("desc"));
                }
            }
            JSONArray all = screens.optJSONArray("all");
            nav("Все экраны системных настроек", all == null ? "" : String.valueOf(all.length()), "allscreens");
            desc("Полный список экранов, которые есть в прошивке");
        } catch (Exception ignored) {
            // список экранов не обязателен
        }
    }

    private void allScreens() throws Exception {
        pageTitle.setText("Все экраны");
        pageHint.setText("Экраны системных настроек, которые можно открыть на этой прошивке");
        JSONArray all = TvSystem.screens(this).optJSONArray("all");
        if (all == null || all.length() == 0) {
            info("Ничего не найдено", "");
            return;
        }
        for (int i = 0; i < all.length(); i++) {
            final JSONObject s = all.optJSONObject(i);
            action(s.optString("title"), "", () -> TvSystem.open(this, s.optString("key")));
            desc(s.optString("key").substring(4));
        }
    }

    // ---------- расширенный доступ (ADB) ----------

    private JSONObject advStatus;
    private JSONObject advFlags;
    private boolean advBusy;

    /** Запросы к ADB идут в фоне: команды на Android 4.4 выполняются секундами. */
    private void advLoad() {
        if (advBusy) {
            return;
        }
        advBusy = true;
        new Thread(() -> {
            JSONObject st = Core.cmd("adbStatus", (String) null);
            JSONObject fl = Core.cmd("adbSettings", (String) null);
            Bridge.main.post(() -> {
                advBusy = false;
                advStatus = st;
                advFlags = fl.has("error") ? null : fl;
                if ("advanced".equals(page)) {
                    refresh();
                }
            });
        }).start();
    }

    private void advRun(final String cmd, final JSONObject args, final String done) {
        banner.show("Выполняется…", "");
        new Thread(() -> {
            final JSONObject r = Core.cmd(cmd, args);
            Bridge.main.post(() -> {
                if (r.has("error")) {
                    banner.show("Не получилось", r.optString("error"));
                } else if (done != null) {
                    banner.show(done, "");
                }
                advStatus = null;
                advLoad();
            });
        }).start();
    }

    private void advanced() {
        pageTitle.setText("Расширенный доступ");
        pageHint.setText("Возможности Android 4.4, закрытые для обычных приложений. Работает через сетевую отладку (ADB) самого телевизора, без root");
        if (advStatus == null) {
            info("Проверка…", "");
            advLoad();
            return;
        }
        boolean port = advStatus.optBoolean("port_open");
        boolean connected = advStatus.optBoolean("connected");
        Object root = advStatus.opt("root");
        boolean modern = advStatus.optInt("sdk") >= 30;
        boolean tls = "tls".equals(advStatus.optString("mode"));
        info("Отладка", port ? (tls ? "беспроводная" : "по сети") : "выключена");
        if (!port && modern) {
            desc("Android 11+: включите «Для разработчиков → Беспроводная отладка», затем в веб-пульте "
                    + "откройте «Телевизор → Расширенный доступ» и введите код из «Подключить устройство с помощью кода»");
            return;
        }
        desc(port ? (tls ? "Беспроводная отладка Android отвечает" : "Служба ADB телевизора отвечает на порту 5555")
                : "На этой прошивке ADB по сети выключен — расширенный доступ недоступен без root");
        if (!port) {
            return;
        }
        if (!connected) {
            action("Включить расширенный доступ", "", () -> advRun("adbEnable", new JSONObject(), "Расширенный доступ включён"));
            desc(tls ? "Если ТВ ещё не сопряжён — введите код в веб-пульте: «Телевизор → Расширенный доступ»"
                    : "Появится запрос «Разрешить отладку?» — отметьте «Всегда разрешать» и нажмите OK");
            return;
        }
        info("LockFlow-TV", Boolean.TRUE.equals(root) ? "включён · права root" : "включён");
        desc("Тихая установка APK, снимки экрана любых приложений, принудительная остановка, стрелки во всех приложениях");
        if (advFlags == null) {
            return;
        }
        header("Система");
        final String[] modes = {"normal", "fast", "off"};
        List<String> modeNames = new ArrayList<>();
        modeNames.add("Обычные");
        modeNames.add("Быстрые");
        modeNames.add("Выключены");
        int idx = java.util.Arrays.asList(modes).indexOf(advFlags.optString("animations", "normal"));
        choice("Анимации системы", modeNames, Math.max(0, idx), i -> {
            try {
                advRun("adbApply", new JSONObject().put("animations", modes[i]), "Анимации изменены");
            } catch (Exception ignored) {
                // ключ — литерал
            }
        });
        desc("Быстрые или выключенные анимации заметно ускоряют слабые ТВ. Иногда применяется после перезагрузки");
        advToggle("Не выключать экран", "stay_awake", "Экран не гаснет сам, пока телевизор включён");
        advToggle("Неизвестные источники", "unknown_sources", "Разрешить установку APK не из магазина");
        advToggle("Меню «Для разработчиков»", "developer", "Показать скрытый раздел в системных настройках");
    }

    private void advToggle(String label, final String key, String description) {
        toggle(label, advFlags.optBoolean(key), on -> advRun("adbApply", new JSONObject().put(key, on), null));
        desc(description);
    }

    private void about() throws Exception {
        pageTitle.setText("Об устройстве");
        JSONObject i = TvSystem.info(this);
        info("Модель", i.optString("manufacturer") + " " + i.optString("model"));
        info("Android", i.optString("android") + " (API " + i.optInt("sdk") + ")");
        info("Разрешение", i.optString("resolution"));
        info("Процессор", i.optString("abi"));
        info("Память", gb(i.optLong("ram_free")) + " свободно из " + gb(i.optLong("ram_total")));
        info("Хранилище", gb(i.optLong("storage_free")) + " свободно из " + gb(i.optLong("storage_total")));
        long up = i.optLong("uptime_ms") / 60000;
        info("Работает", (up / 60) + " ч " + (up % 60) + " мин");
        info("Версия LockFlow-TV", i.optString("launcher_version"));
        info("Play Маркет", i.optBoolean("play_store") ? "установлен" : "нет");
        info("Сервисы Google", i.optBoolean("google_services") ? "установлены" : "нет");
        info("Root", i.optBoolean("su") ? "найден su" : "нет");
    }

    // ---------- строки списка ----------

    private LinearLayout row(String label, String value, boolean chevron) {
        return row(-1, label, value, chevron);
    }

    private LinearLayout row(int glyph, String label, String value, boolean chevron) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Ui.px(36), Ui.px(26), Ui.px(36), Ui.px(26));
        ImageView icon = null;
        Glyph normal = null;
        Glyph focused = null;
        if (glyph >= 0) {
            icon = new ImageView(this);
            normal = new Glyph(glyph, Ui.TEXT);
            focused = new Glyph(glyph, Ui.FOCUS_TEXT);
            icon.setImageDrawable(normal);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(Ui.px(40), Ui.px(40));
            ilp.rightMargin = Ui.px(26);
            r.addView(icon, ilp);
        }
        TextView l = Ui.text(this, 30, Ui.TEXT, Ui.REGULAR);
        l.setText(label);
        l.setTag(Ui.TEXT);
        l.setSingleLine(true);
        l.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(l, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView v = Ui.text(this, 28, Ui.TEXT2, Ui.REGULAR);
        v.setTag(Ui.TEXT2);
        v.setText(chevron ? (value.isEmpty() ? "›" : value + "  ›") : value);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        v.setMaxWidth(Math.round(Ui.screenW * 0.24f));
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-2, -2);
        vlp.leftMargin = Ui.px(24);
        r.addView(v, vlp);
        r.setTag(v);
        Ui.focusable(r, new TextView[]{l, v}, 16);
        final View.OnFocusChangeListener base = r.getOnFocusChangeListener();
        final ImageView iconView = icon;
        final Glyph iconNormal = normal;
        final Glyph iconFocused = focused;
        r.setOnFocusChangeListener((view, has) -> {
            base.onFocusChange(view, has);
            if (iconView != null) {
                iconView.setImageDrawable(has ? iconFocused : iconNormal);
            }
            if (has) {
                Object d = view.getTag(R.id.description);
                pageHint.setText(d != null ? d.toString() : pageDefaultHint);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = Ui.px(6);
        list.addView(r, lp);
        return r;
    }

    /** Описание последней добавленной строки — показывается слева, когда строка в фокусе. */
    private void desc(String text) {
        for (int i = list.getChildCount() - 1; i >= 0; i--) {
            View v = list.getChildAt(i);
            if (v.isFocusable()) {
                v.setTag(R.id.description, text);
                return;
            }
        }
    }

    private TextView valueOf(LinearLayout r) {
        return (TextView) r.getTag();
    }

    private void header(String text) {
        TextView h = Ui.text(this, 24, Ui.TEXT3, Ui.BOLD);
        h.setText(text.toUpperCase());
        h.setPadding(Ui.px(36), Ui.px(40), 0, Ui.px(14));
        list.addView(h);
    }

    private void info(String label, String value) {
        row(label, value == null ? "" : value, false);
    }

    private void nav(String label, String value, final String target) {
        nav(-1, label, value, target);
    }

    private void nav(int glyph, String label, String value, final String target) {
        row(glyph, label, value, true).setOnClickListener(v -> open(target));
    }

    private void action(String label, String value, final Action action) {
        row(label, value, false).setOnClickListener(v -> run(action));
    }

    private void run(Action action) {
        try {
            action.run();
        } catch (Exception e) {
            banner.show("Не получилось", e.getMessage());
        }
    }

    private void toggle(String label, final boolean value, final Toggle onChange) {
        final boolean[] state = {value};
        final LinearLayout r = row(label, value ? "Вкл" : "Выкл", false);
        r.setOnClickListener(v -> {
            try {
                onChange.set(!state[0]);
                state[0] = !state[0];
                valueOf(r).setText(state[0] ? "Вкл" : "Выкл");
            } catch (Exception e) {
                banner.show("Не получилось", e.getMessage());
            }
        });
    }

    private void choice(String label, final List<String> options, int index, final IntChoice onPick) {
        if (options.isEmpty()) {
            return;
        }
        final int[] current = {Math.max(0, index)};
        final LinearLayout r = row(label, options.get(current[0]) + "  ›", false);
        final Runnable apply = () -> {
            valueOf(r).setText(options.get(current[0]) + "  ›");
            onPick.pick(current[0]);
        };
        // OK — список вариантов с галочкой (как в tvOS); влево/вправо — быстрое переключение
        r.setOnClickListener(v -> {
            pickerTitle = label;
            pickerOptions = options;
            pickerIndex = current[0];
            pickerIcon = iconFor(page);
            pickerCallback = onPick;
            open("picker");
        });
        r.setOnKeyListener((v, code, e) -> {
            if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) {
                return false;
            }
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                int d = code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1;
                current[0] = (current[0] + d + options.size()) % options.size();
                apply.run();
            }
            return true;
        });
    }

    private void slider(String label, final int min, final int max, final int step, int value,
                        final String unit, final IntChoice onChange) {
        final int[] current = {Math.max(min, Math.min(max, value))};
        final LinearLayout r = row(label, current[0] + unit, false);
        // Полоса уровня под строкой
        final View bar = new View(this);
        final GradientDrawable fill = Ui.rounded(Ui.parseColor(config.optString("accent"), 0xFF0A84FF), 3);
        bar.setBackground(fill);
        final FrameLayout track = new FrameLayout(this);
        track.setBackground(Ui.rounded(0x33FFFFFF, 3));
        track.addView(bar, new FrameLayout.LayoutParams(0, -1));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, Ui.px(6));
        tlp.leftMargin = Ui.px(36);
        tlp.rightMargin = Ui.px(36);
        tlp.bottomMargin = Ui.px(18);
        list.addView(track, tlp);
        final Runnable draw = () -> {
            valueOf(r).setText(current[0] + unit);
            int w = track.getWidth();
            float frac = max == min ? 0 : (current[0] - min) / (float) (max - min);
            bar.getLayoutParams().width = Math.round(w * frac);
            bar.requestLayout();
        };
        track.post(draw);
        r.setOnKeyListener((v, code, e) -> {
            if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) {
                return false;
            }
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                int next = current[0] + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? step : -step);
                next = Math.max(min, Math.min(max, next));
                if (next != current[0]) {
                    current[0] = next;
                    draw.run();
                    onChange.pick(next);
                }
            }
            return true;
        });
    }

    // ---------- действия ----------

    private void setConfig(String key, Object value) {
        try {
            JSONObject r = Core.cmd("setConfig", new JSONObject().put(key, value));
            if (r.has("error")) {
                banner.show("Не получилось", r.optString("error"));
                return;
            }
            config = r;
            Bridge.post("config", new JSONObject());
            if ("wallpaper".equals(key)) {
                loadWallpaper();
            }
        } catch (Exception e) {
            banner.show("Не получилось", e.getMessage());
        }
    }

    private void system(String key, Object value) {
        try {
            TvSystem.apply(this, new JSONObject().put(key, value));
        } catch (Exception e) {
            banner.show("Не получилось", e.getMessage());
        }
    }

    private String presetName(String id) {
        if ("custom".equals(id)) {
            return "Своё фото";
        }
        JSONArray presets = parseArray(Core.cmd("wallpapers", (String) null));
        for (int i = 0; presets != null && i < presets.length(); i++) {
            if (id.equals(presets.optJSONObject(i).optString("id"))) {
                return presets.optJSONObject(i).optString("name");
            }
        }
        return "";
    }

    /** Списки из ядра Core.cmd кладёт в поле __list. */
    private static JSONArray parseArray(JSONObject wrapped) {
        return wrapped.optJSONArray("__list");
    }

    private static String gb(long bytes) {
        return String.format(java.util.Locale.getDefault(), "%.1f ГБ", bytes / 1073741824.0);
    }

    // ---------- события ----------

    @Override
    public void onBridgeEvent(String type, JSONObject data) {
        if ("config".equals(type) || "layout".equals(type)) {
            JSONObject fresh = Core.config();
            boolean wallpaperChanged = !fresh.optString("wallpaper").equals(config.optString("wallpaper"))
                    || fresh.optLong("wallpaper_rev") != config.optLong("wallpaper_rev");
            config = fresh;
            if (wallpaperChanged) {
                loadWallpaper();
            }
            refresh();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Bridge.resumed = this;
        refresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (Bridge.resumed == this) {
            Bridge.resumed = null;
        }
    }

    @Override
    protected void onDestroy() {
        Bridge.removeListener(this);
        super.onDestroy();
    }
}
