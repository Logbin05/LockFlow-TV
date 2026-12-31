package com.local.tvlauncher;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Проверка буфера трансляции на модели сети: сравнивает показ «сразу по приходу»
 * (как было до 3.2) с показом из буфера. Запуск: tools/test-buffer.sh
 */
public class MirrorBufferTest {
    static final int FPS = 30;
    static final int N = FPS * 120;
    static final long STEP = 1_000_000 / FPS;
    static final long VSYNC = 16_667;

    /** Время прихода кадров: TCP сохраняет порядок, поэтому затор задерживает всё за собой. */
    static long[] network(double stallsPerSec, int minMs, int maxMs, long seed) {
        Random r = new Random(seed);
        long[] at = new long[N];
        long free = 0;
        for (int i = 0; i < N; i++) {
            long sent = i * STEP;
            if (r.nextDouble() < stallsPerSec / FPS) {
                free = Math.max(free, sent + (minMs + r.nextInt(maxMs - minMs + 1)) * 1000L);
            }
            at[i] = Math.max(sent + 3000 + r.nextInt(6000), free);
            free = at[i] + 1500; // передача самого кадра
        }
        return at;
    }

    /** Кадр виден, если до следующего обновления экрана его не сменил другой. Доля потерь, %. */
    static double lost(List<Long> shownAt) {
        int seen = 0;
        for (int i = 0; i < shownAt.size(); i++) {
            if (i + 1 == shownAt.size() || shownAt.get(i) / VSYNC != shownAt.get(i + 1) / VSYNC) {
                seen++;
            }
        }
        return 100.0 * (N - seen) / N;
    }

    /** Старая схема: очередь 6 кадров, 8 мс на кадр, переполнение — сброс до ключевого (~80 мс). */
    static double before(long[] at) {
        List<Long> shown = new ArrayList<>();
        List<Long> done = new ArrayList<>();
        long busy = 0;
        long keyAt = 0;
        for (int i = 0; i < N; i++) {
            final long now = at[i];
            done.removeIf(t -> t <= now);
            if (now < keyAt) {
                continue;
            }
            if (done.size() >= 6) {
                shown.removeAll(done);
                done.clear();
                keyAt = now + 80_000;
                busy = now;
                continue;
            }
            busy = Math.max(busy, now) + 8000;
            done.add(busy);
            shown.add(busy);
        }
        return lost(shown);
    }

    static double after(long[] at, int delayMs, long clockSkew) {
        MirrorBuffer b = new MirrorBuffer(delayMs);
        List<Long> shown = new ArrayList<>();
        long busy = Long.MIN_VALUE;
        for (int i = 0; i < N; i++) {
            long now = at[i] + clockSkew;
            MirrorBuffer.Packet p = new MirrorBuffer.Packet(i == 0 ? 1 : 2, i * STEP, 1920, 1080, new byte[10]);
            check(b.offer(p, now), "лишний запрос ключевого кадра");
            check(b.takeVideo(b.peekVideo()), "кадр потерян");
            busy = Math.max(busy, now) + 8000;
            shown.add(Math.max(busy, b.dueAt(p.ts)));
        }
        return lost(shown);
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    static MirrorBuffer.Packet frame(int kind, long ms) {
        return new MirrorBuffer.Packet(kind, ms * 1000, 1920, 1080, new byte[10]);
    }

    static void rules() {
        MirrorBuffer b = new MirrorBuffer(400);
        check(!b.offer(frame(2, 0), 0), "без ключевого кадра показывать нечего");
        check(b.offer(frame(1, 10), 10_000), "ключевой кадр принят");
        check(b.dueAt(10_000) == 410_000, "показ через 400 мс, а не " + b.dueAt(10_000));

        // Опоздание увеличивает задержку, спокойный период возвращает её обратно
        b.offer(frame(2, 40), 640_000);
        check(b.delayMs() == 400, "опоздание на старте не считается");
        b.offer(frame(2, 4000), 4_000_000);
        b.offer(frame(2, 4040), 4_640_000);
        int grown = b.delayMs();
        check(grown > 600 && grown < 640, "задержка после опоздания " + grown);
        b.restartVideo();
        for (int t = 5000; t < 120_000; t += 33) {
            b.offer(frame(1, t), t * 1000L);
            b.takeVideo(b.peekVideo());
        }
        check(b.delayMs() == 400, "задержка не вернулась: " + b.delayMs());

        // Декодер встал: остаёмся на свежем ключевом кадре, а без него просим новый
        b = new MirrorBuffer(400);
        for (int t = 0; t < 1890; t += 30) {
            check(b.offer(frame(t == 0 || t == 900 ? 1 : 2, t), t * 1000L), "рано просим ключевой");
        }
        b.offer(frame(2, 1950), 1_950_000);
        check(b.peekVideo().ts == 900_000 && b.takeDropped() == 30, "переход на свежий ключевой");
        b = new MirrorBuffer(400);
        boolean ok = true;
        for (int t = 0; t < 2100 && ok; t += 30) {
            ok = b.offer(frame(t == 0 ? 1 : 2, t), t * 1000L);
        }
        check(!ok && b.peekVideo() == null, "переполнение без ключевого");
    }

    public static void main(String[] args) {
        rules();
        String[] names = {"ровная сеть", "Wi-Fi, заторы 50-150 мс", "Wi-Fi, заторы 100-350 мс", "плохой Wi-Fi, 200-900 мс"};
        double[][] nets = {{0, 1, 2}, {1, 50, 150}, {1, 100, 350}, {0.5, 200, 900}};
        System.out.printf("%-28s %8s %8s %8s %8s%n", "потеряно кадров, %", "было", "120 мс", "400 мс", "1000 мс");
        for (int i = 0; i < nets.length; i++) {
            double[] sum = new double[4];
            for (int seed = 0; seed < 10; seed++) {
                long[] at = network(nets[i][0], (int) nets[i][1], (int) nets[i][2], seed);
                sum[0] += before(at) / 10;
                sum[1] += after(at, 120, 7_000_000_000L) / 10;
                sum[2] += after(at, 400, -5_000_000_000L) / 10;
                sum[3] += after(at, 1000, 0) / 10;
            }
            System.out.printf("%-28s %8.1f %8.1f %8.1f %8.1f%n", names[i], sum[0], sum[1], sum[2], sum[3]);
            check(sum[2] <= sum[0] + 0.5, "буфер сделал хуже");
        }
        System.out.println("OK");
    }
}
