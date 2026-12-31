package com.local.tvlauncher;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Главный экран в стиле Apple TV: витрина, Избранное и сетка приложений. */
public class MainActivity extends Activity implements Bridge.Listener {
    private static final float SIDE = 0.065f;

    private Backdrop backdrop;
    private FocusScrollView scroll;
    private ShelfText shelf;
    private View spacer;
    private TextView gridHeader;
    private TopBar topBar;
    private TileView lastTile;
    private ControlCenter controlCenter;
    private TileGrid dock;
    private TileGrid grid;
    private TextView clock;
    private Overlays.Banner banner;
    private Overlays.ActionSheet sheet;
    private Overlays.PairOverlay pair;

    private JSONObject config = new JSONObject();
    private JSONObject layout;
    private JSONObject pendingPair;
    private String movingId;
    private String wallpaperKey = "";
    private int accent = 0xFF0A84FF;
    private int side;
    private final ExecutorService background = Executors.newSingleThreadExecutor();

    private final Runnable reloadApps = () -> AppRepository.reload(this, this::applyLayout);

    private final BroadcastReceiver packagesReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            Bridge.main.removeCallbacks(reloadApps);
            Bridge.main.postDelayed(reloadApps, 600);
        }
    };

    private final BroadcastReceiver timeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateClock();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.init(this);
        Core.ensureStarted(this);
        startService(new Intent(this, CoreService.class));
        setContentView(buildUi());

        config = Core.config();
        applyConfig(false);
        Bridge.addListener(this);

        IntentFilter pkgs = new IntentFilter();
        pkgs.addAction(Intent.ACTION_PACKAGE_ADDED);
        pkgs.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pkgs.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pkgs.addDataScheme("package");
        registerReceiver(packagesReceiver, pkgs);
        IntentFilter external = new IntentFilter();
        external.addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE);
        external.addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE);
        registerReceiver(packagesReceiver, external);

        reloadApps.run();
        if (!Core.available()) {
            banner.show("Безопасный режим", "Ядро LockFlow-TV не загрузилось, веб-пульт недоступен");
        }
    }

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        side = Math.round(Ui.screenW * SIDE);

        backdrop = new Backdrop(this);
        root.addView(backdrop, match());

        shelf = new ShelfText(this);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(Math.round(Ui.screenW * 0.6f), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        slp.leftMargin = side;
        slp.topMargin = Math.round(Ui.screenH * 0.2f);
        root.addView(shelf, slp);

        scroll = new FocusScrollView(this);
        scroll.setTarget(this::scrollFor);
        root.addView(scroll, match());

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setClipToPadding(false);
        column.setPadding(side, 0, side, Ui.px(200));
        scroll.addView(column, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Верхний ряд стоит в нижней части экрана, над ним — витрина (tvOS 17)
        spacer = new View(this);
        column.addView(spacer, new LinearLayout.LayoutParams(1, Math.round(Ui.screenH * 0.6f)));

        dock = new TileGrid(this);
        column.addView(dock, gridParams());

        gridHeader = Ui.text(this, 30, Ui.TEXT2, Ui.BOLD);
        gridHeader.setText("Все приложения");
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.px(30);
        hlp.bottomMargin = Ui.px(30);
        column.addView(gridHeader, hlp);

        grid = new TileGrid(this);
        column.addView(grid, gridParams());

        // Верхняя панель как в веб-пульте: название ТВ, разделы, часы
        topBar = new TopBar(this, side);
        topBar.setListener(this::onTab);
        clock = topBar.clock;
        root.addView(topBar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        banner = new Overlays.Banner(this);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        blp.topMargin = Ui.px(140);
        blp.rightMargin = side;
        root.addView(banner, blp);

        controlCenter = new ControlCenter(this);
        root.addView(controlCenter, match());
        sheet = new Overlays.ActionSheet(this);
        root.addView(sheet, match());
        pair = new Overlays.PairOverlay(this);
        root.addView(pair, match());
        return root;
    }

    /**
     * У сетки есть внутренние поля под увеличенную плитку с тенью: на Android 4.4
     * всё, что рисуется за пределами контейнера, оставляет следы. Отрицательные
     * отступы компенсируют поля, и плитки стоят ровно по колонкам.
     */
    private int gridOverflow() {
        return Math.round(Ui.screenW * 0.05f);
    }

    private LinearLayout.LayoutParams gridParams() {
        int p = gridOverflow();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(-p, -p, -p, -p);
        return lp;
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    // ---------- раскладка ----------

    private void applyLayout(JSONObject l) {
        if (l == null || l.has("error")) {
            banner.show("Не удалось загрузить приложения", l == null ? "" : l.optString("error"));
            return;
        }
        layout = l;
        String keep = focusedId();
        int cols = Math.max(4, Math.min(7, l.optInt("columns", config.optInt("columns", 5))));
        boolean always = "always".equals(config.optString("labels"));

        int width = Ui.screenW - side * 2;
        int gapX = Math.round(width * 0.034f);
        int cardW = (width - gapX * (cols - 1)) / cols;
        int cardH = Math.round(cardW * 0.6f);
        int labelSpace = Ui.px(76);
        int gapY = Ui.px(26);
        int pad = gridOverflow();
        dock.setPadding(pad, pad, pad, pad);
        grid.setPadding(pad, pad, pad, pad);
        dock.setGeometry(cols, cardW, cardH + labelSpace, gapX, gapY);
        grid.setGeometry(cols, cardW, cardH + labelSpace, gapX, gapY);

        fill(dock, l.optJSONArray("dock"), cardW, cardH, labelSpace, always, true);
        fill(grid, l.optJSONArray("grid"), cardW, cardH, labelSpace, always, false);
        gridHeader.setVisibility(dock.getChildCount() > 0 && grid.getChildCount() > 0 ? View.VISIBLE : View.GONE);

        TileView target = keep != null ? find(keep) : null;
        if (target == null) {
            target = firstTile();
        }
        if (target != null && !modalShown()) {
            target.requestFocus();
        }
        if (movingId != null) {
            TileView moving = find(movingId);
            if (moving == null) {
                movingId = null;
            } else {
                moving.setWiggle(true);
            }
        }
    }

    private void fill(TileGrid g, JSONArray apps, int cardW, int cardH, int labelSpace, boolean always, boolean inDock) {
        g.removeAllViews();
        if (apps == null) {
            return;
        }
        for (int i = 0; i < apps.length(); i++) {
            JSONObject a = apps.optJSONObject(i);
            if (a == null) {
                continue;
            }
            String id = a.optString("id");
            AppRepository.AppInfo info = AppRepository.get(id);
            boolean showLabel = !inDock || !config.optBoolean("top_shelf", true);
            final TileView t = new TileView(this, info, a.optString("label"),
                    Ui.parseColor(a.optString("color"), 0xFF3A3A3E), cardW, cardH, labelSpace, always, showLabel);
            if (info == null) {
                // Ядро знает приложение, а иконка ещё не загружена — плитка всё равно работает
                t.setTag(id);
            }
            t.setOnClickListener(v -> onTileClick(t, id));
            t.setOnLongClickListener(v -> {
                showSheet(t, id, inDock);
                return true;
            });
            t.setOnFocusChangeListener((v, has) -> {
                if (has) {
                    onTileFocused(id, inDock);
                }
            });
            g.addView(t);
        }
    }

    private String focusedId() {
        View f = getCurrentFocus();
        return f instanceof TileView ? idOf((TileView) f) : null;
    }

    private static String idOf(TileView t) {
        return t.appId.isEmpty() && t.getTag() != null ? t.getTag().toString() : t.appId;
    }

    private TileView find(String id) {
        for (TileGrid g : new TileGrid[]{dock, grid}) {
            for (int i = 0; i < g.getChildCount(); i++) {
                TileView t = (TileView) g.getChildAt(i);
                if (id.equals(idOf(t))) {
                    return t;
                }
            }
        }
        return null;
    }

    private TileView firstTile() {
        if (dock.getChildCount() > 0) {
            return (TileView) dock.getChildAt(0);
        }
        return grid.getChildCount() > 0 ? (TileView) grid.getChildAt(0) : null;
    }

    private int scrollFor(View focused) {
        if (!(focused instanceof TileView) || focused.getParent() == dock) {
            return 0;
        }
        // Ряд с фокусом держится в верхней трети экрана
        return scroll.offsetOf(focused) - Math.round(Ui.screenH * 0.3f);
    }

    private void onTileFocused(String id, boolean inDock) {
        lastTile = find(id);
        topBar.setCurrent(inDock ? TopBar.HOME : TopBar.APPS);
        setTopChromeShown(inDock);
        if (!inDock) {
            backdrop.hideArt();
            shelf.setShown(false);
            return;
        }
        shelf.setShown(true);
        if (config.optBoolean("top_shelf", true)) {
            AppRepository.AppInfo app = AppRepository.get(id);
            backdrop.showApp(app);
            shelf.showApp(app);
        } else {
            showShelfHome();
        }
    }

    private void showShelfHome() {
        backdrop.hideArt();
        shelf.showHome(config.optString("tv_name", "Телевизор"));
    }

    /** Верхняя панель уходит, пока листаем сетку, — иначе закрывает плитки. */
    private void setTopChromeShown(boolean show) {
        topBar.animate().alpha(show ? 1f : 0f).setDuration(200).start();
    }

    /** Разделы верхней панели. */
    private void onTab(int tab) {
        switch (tab) {
            case TopBar.HOME:
                goTop();
                break;
            case TopBar.APPS:
                if (grid.getChildCount() > 0) {
                    grid.getChildAt(0).requestFocus();
                }
                break;
            case TopBar.CONTROL:
                openControlCenter();
                break;
            default:
                startActivity(ControlCenter.settingsIntent(this, ""));
                break;
        }
    }

    /** Вернуть фокус на плитку, с которой ушли в верхнюю панель. */
    private void backToTiles() {
        TileView t = lastTile != null && lastTile.getParent() != null ? lastTile : firstTile();
        if (t != null) {
            t.requestFocus();
        }
    }

    /** Верхний ряд экрана: над ним только пункт управления. */
    private boolean isTopRow(TileView t) {
        if (t.getParent() == dock) {
            return true;
        }
        return dock.getChildCount() == 0 && t.getParent() == grid && grid.indexOfChild(t) < grid.columns();
    }

    private void openControlCenter() {
        stopMoving();
        blockTiles(true);
        controlCenter.show(getCurrentFocus(), new ControlCenter.Host() {
            @Override
            public void openSettings(String page) {
                startActivity(ControlCenter.settingsIntent(MainActivity.this, page));
            }

            @Override
            public void showBanner(String title, String text) {
                banner.show(title, text);
            }
        }, () -> blockTiles(false));
    }

    /** Название ТВ и адрес веб-пульта в верхней панели. */
    private void updateRemoteHint() {
        topBar.setInfo(config.optString("tv_name", "Телевизор"), TvSystem.webUrl(), accent);
    }

    private void onTileClick(TileView t, String id) {
        if (movingId != null) {
            stopMoving();
            return;
        }
        t.pulse();
        launch(id);
    }

    private void launch(String id) {
        try {
            TvSystem.launch(this, id);
        } catch (Exception e) {
            banner.show("Не удалось открыть", e.getMessage());
        }
    }

    private void op(JSONObject o) {
        JSONObject l = Core.cmd("layoutOp", o);
        if (l.has("error")) {
            banner.show("Не получилось", l.optString("error"));
        } else {
            applyLayout(l);
        }
    }

    private static JSONObject json(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) {
                o.put((String) kv[i], kv[i + 1]);
            }
        } catch (Exception ignored) {
            // ключи — строковые литералы
        }
        return o;
    }

    // ---------- меню и перемещение ----------

    private void showSheet(TileView t, String id, boolean inDock) {
        if (movingId != null) {
            return;
        }
        AppRepository.AppInfo app = AppRepository.get(id);
        boolean builtin = AppRepository.SETTINGS_ID.equals(id);
        sheet.begin(app, id)
                .add("Открыть", false, () -> launch(id))
                .add(inDock ? "Убрать из Избранного" : "Добавить в Избранное", false,
                        () -> op(json("op", "favorite", "id", id, "value", !inDock)))
                .add("Переместить", false, () -> startMoving(id));
        if (!builtin) {
            sheet.add("Скрыть с главного экрана", false, () -> op(json("op", "hide", "id", id, "value", true)))
                    .add("О приложении", false, () -> appAction(id, "info"))
                    .add("Удалить", true, () -> appAction(id, "uninstall"));
        }
        sheet.add("Отмена", false, () -> { });
        blockTiles(true);
        sheet.show(t, () -> blockTiles(false));
    }

    private void appAction(String id, String action) {
        try {
            TvSystem.appAction(this, id, action);
        } catch (Exception e) {
            banner.show("Не получилось", e.getMessage());
        }
    }

    private void blockTiles(boolean block) {
        scroll.setDescendantFocusability(block ? ViewGroup.FOCUS_BLOCK_DESCENDANTS : ViewGroup.FOCUS_AFTER_DESCENDANTS);
    }

    private boolean modalShown() {
        return sheet.isShown2() || pair.isShown2() || controlCenter.isShown2();
    }

    private void startMoving(String id) {
        TileView t = find(id);
        if (t == null) {
            return;
        }
        movingId = id;
        t.requestFocus();
        t.setWiggle(true);
        banner.show("Перемещение", "Стрелками выберите место, OK — готово");
    }

    private void stopMoving() {
        TileView t = movingId == null ? null : find(movingId);
        if (t != null) {
            t.setWiggle(false);
        }
        movingId = null;
    }

    private void moveBy(int delta) {
        TileView t = find(movingId);
        if (t == null || !(t.getParent() instanceof TileGrid)) {
            stopMoving();
            return;
        }
        TileGrid g = (TileGrid) t.getParent();
        int target = g.indexOfChild(t) + delta;
        if (target < 0 || target >= g.getChildCount()) {
            return;
        }
        t.setWiggle(false);
        op(json("op", "move", "id", movingId, "index", target));
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (movingId != null && !modalShown()) {
            int cols = grid.columns();
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (down) moveBy(-1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (down) moveBy(1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (down) moveBy(-cols);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (down) moveBy(cols);
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_ESCAPE:
                    if (!down) stopMoving();
                    return true;
                default:
                    break;
            }
        }
        if (!modalShown() && code == KeyEvent.KEYCODE_DPAD_UP) {
            View f = getCurrentFocus();
            if (f instanceof TileView && isTopRow((TileView) f)) {
                // Из верхнего ряда — в панель разделов, как вкладки веб-пульта
                if (down && event.getRepeatCount() == 0) {
                    setTopChromeShown(true);
                    topBar.focusTab(TopBar.HOME);
                }
                return true;
            }
            if (topBar.hasTabFocus()) {
                return true;
            }
        }
        if (!modalShown() && topBar.hasTabFocus()
                && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (down) {
                topBar.moveFocus(code == KeyEvent.KEYCODE_DPAD_RIGHT);
            }
            return true;
        }
        if (!modalShown() && topBar.hasTabFocus()
                && (code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_BACK)) {
            if (down) {
                backToTiles();
            }
            return true;
        }
        if (!modalShown() && code == KeyEvent.KEYCODE_MENU) {
            if (!down) {
                View f = getCurrentFocus();
                if (f instanceof TileView) {
                    TileView t = (TileView) f;
                    showSheet(t, idOf(t), t.getParent() == dock);
                }
            }
            return true;
        }
        if (!modalShown() && code == KeyEvent.KEYCODE_BACK) {
            if (!down) {
                goTop();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    /** «Назад» и «Домой» на главном экране возвращают к началу, как на tvOS. */
    private void goTop() {
        TileView first = firstTile();
        if (first != null) {
            first.requestFocus();
        }
        scroll.smoothScrollTo(0, 0);
    }

    // ---------- настройки и события ядра ----------

    private void applyConfig(boolean relayout) {
        accent = Ui.parseColor(config.optString("accent"), 0xFF0A84FF);
        updateRemoteHint();
        boolean topShelf = config.optBoolean("top_shelf", true);
        spacer.getLayoutParams().height = Math.round(Ui.screenH * (topShelf ? 0.6f : 0.42f));
        spacer.requestLayout();
        shelf.reset();
        if (!topShelf) {
            showShelfHome();
        }
        updateClock();

        String key = config.optString("wallpaper") + "#" + config.optLong("wallpaper_rev");
        if (!key.equals(wallpaperKey)) {
            wallpaperKey = key;
            final JSONObject cfg = config;
            background.execute(() -> {
                Bitmap b = Wallpaper.load(this, cfg);
                if (b != null) {
                    Bridge.main.post(() -> backdrop.setWallpaper(b));
                }
            });
        }
        if (relayout && layout != null) {
            applyLayout(Core.cmd("layout", (String) null));
        }
    }

    private void updateClock() {
        boolean h24 = config.optBoolean("clock_24h", true);
        clock.setText(new SimpleDateFormat(h24 ? "H:mm" : "h:mm a", Locale.getDefault()).format(new Date()));
    }

    @Override
    public void onBridgeEvent(String type, JSONObject data) {
        switch (type) {
            case "layout":
                applyLayout(Core.cmd("layout", (String) null));
                break;
            case "config":
                config = Core.config();
                applyConfig(true);
                break;
            case "pairCode":
            case "pairWindow":
                if (type.equals("pairWindow") && !data.optBoolean("open")) {
                    if (pair.isWaiting()) {
                        pair.close();
                    }
                    break;
                }
                try {
                    data.put("overlay", type);
                } catch (Exception ignored) {
                    // ключ — литерал
                }
                if (Bridge.resumed != this) {
                    pendingPair = data;
                    TvSystem.goHome(this);
                } else {
                    showPair(data);
                }
                break;
            case "pairDone":
                pair.close();
                updateRemoteHint();
                banner.show("Устройство подключено", data.optString("name"));
                break;
            case "pairCancel":
                pair.close();
                break;
            case "toast":
                banner.show(data.optString("text"), data.optString("detail"));
                break;
            default:
                break;
        }
    }

    private void showPair(JSONObject data) {
        sheet.close();
        stopMoving();
        blockTiles(true);
        View focus = getCurrentFocus();
        if ("pairWindow".equals(data.optString("overlay"))) {
            pair.showWaiting(TvSystem.webUrl(), data.optInt("ttl", 180), focus, accent, () -> blockTiles(false));
        } else {
            pair.show(data.optString("code"), data.optInt("ttl", 120), focus, accent, () -> blockTiles(false));
        }
    }

    // ---------- жизненный цикл ----------

    @Override
    protected void onResume() {
        super.onResume();
        Bridge.resumed = this;
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_TIME_TICK);
        f.addAction(Intent.ACTION_TIME_CHANGED);
        f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(timeReceiver, f);
        updateClock();
        updateRemoteHint();
        if (pendingPair != null) {
            JSONObject p = pendingPair;
            pendingPair = null;
            showPair(p);
        } else if (getCurrentFocus() == null) {
            TileView first = firstTile();
            if (first != null) {
                first.requestFocus();
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (Bridge.resumed == this) {
            Bridge.resumed = null;
        }
        unregisterReceiver(timeReceiver);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (pendingPair == null && !pair.isShown2()) {
            sheet.close();
            stopMoving();
            goTop();
        }
    }

    @Override
    public void onBackPressed() {
        // лаунчер не закрывается
    }

    @Override
    protected void onDestroy() {
        Bridge.removeListener(this);
        unregisterReceiver(packagesReceiver);
        background.shutdownNow();
        super.onDestroy();
    }
}
