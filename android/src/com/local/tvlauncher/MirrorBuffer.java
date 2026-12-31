package com.local.tvlauncher;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Буфер трансляции на телевизоре: сжатые кадры копятся здесь и показываются по меткам
 * времени, с постоянной задержкой относительно ПК. Рывки сети короче этой задержки
 * на экране не видны.
 *
 * Часы ПК и ТВ не сверяются: за точку отсчёта берётся самая быстрая доставка пакета
 * (offset), кадр показывается в момент ts + offset + задержка. Если кадры всё же
 * опаздывают, задержка растёт сама, а после спокойного периода возвращается к заданной.
 *
 * Время везде в микросекундах. Класс не зависит от Android — см. tools/MirrorBufferTest.java.
 */
final class MirrorBuffer {
    static final int VIDEO_KEY = 1;
    static final int AUDIO = 3;

    static final class Packet {
        final int kind;
        final long ts;
        final int a;
        final int b;
        final byte[] data;

        Packet(int kind, long ts, int a, int b, byte[] data) {
            this.kind = kind;
            this.ts = ts;
            this.a = a;
            this.b = b;
            this.data = data;
        }
    }

    /** Часы ПК и ТВ расходятся; 200 мкс/с с запасом покрывают погрешность кварца. */
    private static final double DRIFT = 200e-6;
    /** Метки ушли так далеко — это новый отсчёт времени, а не задержка сети. */
    private static final long RESYNC = 5_000_000;
    /** Старт: кодировщик и захват разгоняются, опоздания ещё ничего не говорят о сети. */
    private static final long WARMUP = 3_000_000;
    private static final long CALM = 20_000_000;
    private static final long MAX_EXTRA = 600_000;
    /** Сколько видео сверх задержки держим, прежде чем признать, что декодер не успевает. */
    private static final long OVERFLOW = 1_500_000;
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    private final long base;
    private final ArrayDeque<Packet> video = new ArrayDeque<>();
    private final ArrayDeque<Packet> audio = new ArrayDeque<>();
    private int videoBytes;
    private boolean waitingKey = true;

    private boolean synced;
    private long offset;
    private long offsetAt;
    private long syncedAt;
    private long extra;
    private long lateAt;

    private int dropped;
    private long minMargin = Long.MAX_VALUE;

    MirrorBuffer(int delayMs) {
        base = Math.max(0, Math.min(2000, delayMs)) * 1000L;
    }

    /** Пакет пришёл из сети. false — нужен ключевой кадр. */
    synchronized boolean offer(Packet p, long now) {
        sync(p.ts, now);
        if (p.kind == AUDIO) {
            audio.addLast(p);
            while (p.ts - audio.peekFirst().ts > delay() + OVERFLOW) {
                audio.pollFirst();
            }
            notifyAll();
            return true;
        }
        measure(p.ts, now);
        if (waitingKey && p.kind != VIDEO_KEY) {
            dropped++;
            return false;
        }
        waitingKey = false;
        video.addLast(p);
        videoBytes += p.data.length;
        if (p.ts - video.peekFirst().ts > delay() + OVERFLOW || videoBytes > MAX_BYTES) {
            skipToLastKey();
        }
        notifyAll();
        return !waitingKey;
    }

    private void sync(long ts, long now) {
        long seen = now - ts;
        if (!synced || Math.abs(seen - offset) > RESYNC) {
            synced = true;
            offset = seen;
            syncedAt = now;
            lateAt = now;
        } else {
            offset = Math.min(offset + (long) ((now - offsetAt) * DRIFT), seen);
        }
        offsetAt = now;
    }

    /** Запас времени кадра на входе: отрицательный — показать вовремя уже нельзя. */
    private void measure(long ts, long now) {
        if (now - syncedAt < WARMUP) {
            return;
        }
        long margin = dueAt(ts) - now;
        minMargin = Math.min(minMargin, margin);
        if (margin < 0) {
            extra = Math.min(MAX_EXTRA, extra - margin + 20_000);
            lateAt = now;
        } else if (extra > 0 && now - lateAt > CALM) {
            extra = extra > 80_000 ? extra / 2 : 0;
            lateAt = now;
        }
    }

    /** Декодер отстал: продолжаем с самого свежего ключевого кадра, если он уже здесь. */
    private void skipToLastKey() {
        int last = -1;
        int i = 0;
        for (Packet p : video) {
            if (p.kind == VIDEO_KEY) {
                last = i;
            }
            i++;
        }
        if (last <= 0) {
            dropped += video.size();
            video.clear();
            videoBytes = 0;
            waitingKey = true;
            return;
        }
        Iterator<Packet> it = video.iterator();
        for (i = 0; i < last; i++) {
            videoBytes -= it.next().data.length;
            it.remove();
            dropped++;
        }
    }

    /** Момент показа для метки времени ПК. */
    synchronized long dueAt(long ts) {
        return ts + offset + delay();
    }

    private long delay() {
        return base + extra;
    }

    synchronized Packet peekVideo() {
        return video.peekFirst();
    }

    /** Забрать первый кадр; false — за это время буфер перескочил на другой. */
    synchronized boolean takeVideo(Packet p) {
        if (video.peekFirst() != p) {
            return false;
        }
        video.pollFirst();
        videoBytes -= p.data.length;
        return true;
    }

    synchronized Packet peekAudio(long waitMs) throws InterruptedException {
        if (audio.isEmpty()) {
            wait(waitMs);
        }
        return audio.peekFirst();
    }

    synchronized void pollAudio() {
        audio.pollFirst();
    }

    synchronized void clearAudio() {
        audio.clear();
    }

    /** Ждать новых данных, но не дольше waitMs. */
    synchronized void await(long waitMs) throws InterruptedException {
        wait(Math.max(1, waitMs));
    }

    /** Начать с нового ключевого кадра (декодер пересоздан или сбился). */
    synchronized void restartVideo() {
        video.clear();
        videoBytes = 0;
        waitingKey = true;
    }

    synchronized boolean needsKey() {
        return waitingKey;
    }

    synchronized int delayMs() {
        return (int) (delay() / 1000);
    }

    synchronized int takeDropped() {
        int n = dropped;
        dropped = 0;
        return n;
    }

    /** Наименьший запас с прошлого вызова, мс; null — кадров не было. */
    synchronized Integer takeMarginMs() {
        long m = minMargin;
        minMargin = Long.MAX_VALUE;
        return m == Long.MAX_VALUE ? null : (int) (m / 1000);
    }
}
