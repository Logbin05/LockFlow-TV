package com.local.tvlauncher;

import android.content.Context;
import android.content.Intent;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Process;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Date;

/**
 * Трансляция на стороне основного процесса (где веб-пульт). Сам показ — MirrorActivity —
 * живёт в отдельном процессе «:mirror»: аппаратные декодеры ТВ умеют падать вместе с
 * процессом, и пульт от этого страдать не должен. Кадры идут туда через локальный сокет.
 *
 * Если процесс показа упал, запускаем его снова в более простом режиме.
 */
final class MirrorLink {
    private static final String TAG = "MirrorLink";
    static final String EXTRA_SOCKET = "socket";
    static final String EXTRA_SESSION = "session";
    static final String EXTRA_FROM = "from";
    static final String EXTRA_MODE = "mode";
    static final String EXTRA_BUFFER = "buffer";
    static final int DEFAULT_BUFFER_MS = 400;

    /** Обычный режим. */
    static final int NORMAL = 0;
    /** Без необязательных настроек декодера и без изменения размера Surface. */
    static final int SAFE = 1;
    /** Программный декодер: медленнее, но не зависит от прошивки ТВ. */
    static final int SOFTWARE = 2;

    private static final Object LOCK = new Object();
    private static final Object WRITE = new Object();
    private static LocalServerSocket server;
    private static String serverName;
    private static LocalSocket link;
    private static volatile OutputStream out;
    private static volatile boolean active;
    private static int session;
    private static String from = "";
    private static int bufferMs = DEFAULT_BUFFER_MS;
    private static volatile String stage = "";

    private MirrorLink() {
    }

    static void start(Context app, JSONObject cfg) throws IOException {
        synchronized (LOCK) {
            closeLink();
            ensureServer(app);
            session++;
            from = cfg.optString("from");
            bufferMs = cfg.optInt("buffer", DEFAULT_BUFFER_MS);
            stage = "запуск";
            active = true;
            launch(app);
        }
    }

    /** Остановка с ПК: процесс показа увидит закрытый сокет и закроет экран. */
    static void stopFromRemote() {
        synchronized (LOCK) {
            active = false;
            closeLink();
        }
    }

    /** Кнопка «Назад» веб-пульта, когда на экране трансляция. */
    static boolean stopFromKey() {
        synchronized (LOCK) {
            if (!active) {
                return false;
            }
            stopFromRemote();
        }
        toBrowser("{\"type\":\"stopped\"}");
        return true;
    }

    /**
     * Кадр или звук из ядра. Запись блокирующая: так браузер видит, что ТВ не успевает.
     *
     * Без flush(): у LocalSocket он ждёт, пока другая сторона всё прочитает, шагами по
     * 10 мс, а пакетов больше сотни в секунду — трансляция отставала бы всё сильнее.
     */
    static void onMedia(int kind, long ts, int a, int b, byte[] data) {
        OutputStream o = out;
        if (o == null) {
            return;
        }
        ByteBuffer packet = ByteBuffer.allocate(21 + data.length);
        packet.putInt(data.length).put((byte) kind).putLong(ts).putInt(a).putInt(b).put(data);
        synchronized (WRITE) {
            try {
                o.write(packet.array());
            } catch (IOException ignored) {
                // процесс показа закрылся — это обработает поток чтения
            }
        }
    }

    // ---------- режим: запоминается, пока не обновили LockFlow-TV ----------

    static int mode(Context c) {
        return c.getSharedPreferences("mirror", 0).getInt(modeKey(c), NORMAL);
    }

    private static void setMode(Context c, int mode) {
        c.getSharedPreferences("mirror", 0).edit().clear().putInt(modeKey(c), mode).commit();
    }

    private static String modeKey(Context c) {
        try {
            return "mode-" + c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return "mode";
        }
    }

    // ---------- связь с процессом показа ----------

    private static void launch(Context app) {
        app.startActivity(new Intent(app, MirrorActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_SOCKET, serverName)
                .putExtra(EXTRA_SESSION, session)
                .putExtra(EXTRA_FROM, from)
                .putExtra(EXTRA_BUFFER, bufferMs)
                .putExtra(EXTRA_MODE, mode(app)));
    }

    private static void ensureServer(final Context app) throws IOException {
        if (server != null) {
            return;
        }
        serverName = "lockflow-mirror-" + Process.myPid();
        server = new LocalServerSocket(serverName);
        final LocalServerSocket s = server;
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    final LocalSocket peer = s.accept();
                    // Имя сокета видно всем приложениям — пускаем только себя
                    if (peer.getPeerCredentials().getUid() != Process.myUid()) {
                        peer.close();
                        continue;
                    }
                    new Thread(() -> serve(app, peer), "mirror-link").start();
                } catch (IOException e) {
                    Log.w(TAG, "accept", e);
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
            }
        }, "mirror-accept");
        t.setDaemon(true);
        t.start();
    }

    private static void serve(Context app, LocalSocket peer) {
        int mine = -1;
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(peer.getInputStream()));
            mine = in.readInt();
            synchronized (LOCK) {
                if (!active || mine != session || link != null) {
                    close(peer);
                    return;
                }
                link = peer;
                out = peer.getOutputStream();
            }
            while (true) {
                String text = in.readUTF();
                JSONObject m = new JSONObject(text);
                String type = m.optString("type");
                if ("stage".equals(type)) {
                    stage = m.optString("text");
                    continue;
                }
                if ("stopped".equals(type)) {
                    synchronized (LOCK) {
                        if (link == peer) {
                            active = false;
                            closeLink();
                        }
                    }
                    toBrowser(text);
                    return;
                }
                toBrowser(text);
            }
        } catch (Exception e) {
            boolean crashed;
            synchronized (LOCK) {
                // Если закрыли сами, link уже другой или пустой
                crashed = link == peer && active;
                if (link == peer) {
                    closeLink();
                }
            }
            close(peer);
            if (crashed) {
                onCrash(app, mine);
            }
        }
    }

    private static void onCrash(final Context app, final int crashed) {
        int was = mode(app);
        Log.w(TAG, "mirror process died: mode=" + was + ", stage=" + stage);
        // Даём системе дописать журнал о падении
        sleep(1200);
        saveReport(app, was);
        if (was >= SOFTWARE) {
            setMode(app, NORMAL);
            synchronized (LOCK) {
                if (!active || session != crashed) {
                    return;
                }
                active = false;
            }
            toBrowser("{\"type\":\"stopped\",\"message\":\"Декодер телевизора не справился с трансляцией. Скачайте «Журнал сбоев»\"}");
            return;
        }
        setMode(app, was + 1);
        // Программный декодер старых Android понимает только профиль Baseline
        toBrowser("{\"type\":\"decoderError\",\"restarted\":true,\"baseline\":" + (was + 1 == SOFTWARE) + "}");
        Bridge.main.post(() -> {
            synchronized (LOCK) {
                if (active && session == crashed) {
                    stage = "перезапуск";
                    launch(app);
                }
            }
        });
    }

    /** Отчёт без ADB: свои строки журнала приложение может читать и так. */
    private static void saveReport(Context app, int mode) {
        ArrayDeque<String> lines = new ArrayDeque<>();
        java.lang.Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-v", "time", "-t", "600"});
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                lines.add(line);
                if (lines.size() > 400) {
                    lines.poll();
                }
            }
        } catch (IOException e) {
            lines.add("журнал недоступен: " + e);
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
        StringBuilder s = new StringBuilder();
        s.append(new Date()).append("\nрежим: ").append(mode).append("\nэтап: ").append(stage).append("\n\n");
        for (String l : lines) {
            s.append(l).append('\n');
        }
        try (FileOutputStream o = new FileOutputStream(new File(app.getFilesDir(), "mirror-crash.txt"))) {
            o.write(s.toString().getBytes("UTF-8"));
        } catch (IOException e) {
            Log.w(TAG, "save report", e);
        }
    }

    private static void toBrowser(String json) {
        Core.cmd("mirrorSend", json);
    }

    /** Вызывать под LOCK. */
    private static void closeLink() {
        out = null;
        LocalSocket s = link;
        link = null;
        if (s != null) {
            close(s);
        }
    }

    /** close() не будит поток, заблокированный на чтении, — сначала shutdown. */
    static void close(LocalSocket s) {
        try {
            s.shutdownInput();
        } catch (IOException ignored) {
            // уже закрыт
        }
        try {
            s.shutdownOutput();
        } catch (IOException ignored) {
            // уже закрыт
        }
        try {
            s.close();
        } catch (IOException ignored) {
            // уже закрыт
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
