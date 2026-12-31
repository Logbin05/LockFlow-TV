package com.local.tvlauncher;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Приём трансляции: аппаратное декодирование H.264 (MediaCodec) на Surface
 * и проигрывание PCM-звука. Работает в отдельном процессе «:mirror», поэтому не
 * обращается к Core и Bridge: кадры приходят из основного процесса (MirrorLink).
 * Кадры декодируются заранее, а показываются по меткам времени из буфера (MirrorBuffer):
 * неровная доставка по сети не превращается в рывки. Звук идёт по тем же часам.
 */
final class MirrorPlayer {
    private static final String TAG = "MirrorPlayer";
    private static final Handler main = new Handler(Looper.getMainLooper());
    /** Насколько раньше срока отдаём кадр системе, если она умеет показывать по времени (API 21+). */
    private static final long RENDER_AHEAD = 25_000;
    /** Кадр опоздал настолько, что его лучше пропустить ради следующего. */
    private static final long TOO_LATE = 50_000;
    /** Расхождение звука с часами, которое пора исправлять: разовое и устойчивое. */
    private static final long AUDIO_JUMP = 150_000;
    private static final long AUDIO_SKEW = 45_000;

    interface Listener {
        /** Размер видео известен или изменился (главный поток). */
        void onVideoSize(int width, int height);

        /** Первый кадр показан (главный поток). */
        void onFirstFrame();

        /** Трансляция окончена (главный поток). */
        void onEnd();
    }

    /** Поток, который последним держал декодер: на ТВ он обычно один на всех. */
    private static Thread decoderOwner;

    private final LocalSocket socket = new LocalSocket();
    private final int mode;
    private final Listener listener;
    private DataOutputStream out;
    private volatile boolean active = true;
    private final MirrorBuffer buffer;
    private final Thread audioThread;
    private Thread videoThread;
    private long lastKeyRequest;

    MirrorPlayer(final String address, final int session, int mode, int bufferMs, Listener listener) {
        this.mode = mode;
        buffer = new MirrorBuffer(bufferMs);
        this.listener = listener;
        audioThread = new Thread(this::audioLoop, "mirror-audio");
        audioThread.start();
        new Thread(() -> receive(address, session), "mirror-receive").start();
    }

    /** Чтение кадров из основного процесса. Закрытый сокет — трансляция окончена. */
    private void receive(String address, int session) {
        try {
            socket.connect(new LocalSocketAddress(address));
            synchronized (socket) {
                out = new DataOutputStream(socket.getOutputStream());
                out.writeInt(session);
            }
            requestKeyframe();
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
            while (active) {
                int size = in.readInt();
                if (size < 0 || size > 16 * 1024 * 1024) {
                    throw new IOException("размер пакета " + size);
                }
                int kind = in.readByte();
                long ts = in.readLong();
                int a = in.readInt();
                int b = in.readInt();
                byte[] data = new byte[size];
                in.readFully(data);
                onMedia(kind, ts, a, b, data);
            }
        } catch (IOException e) {
            if (active) {
                Log.i(TAG, "link closed: " + e.getMessage());
            }
        }
        active = false;
        main.post(listener::onEnd);
    }

    private void send(JSONObject m) {
        synchronized (socket) {
            if (out == null) {
                return;
            }
            try {
                // Без flush(): у LocalSocket он усыпляет поток, а здесь бывает поток видео
                out.writeUTF(m.toString());
            } catch (IOException ignored) {
                // основной процесс закрыл связь — receive() завершит показ
            }
        }
    }

    /** Чем занят декодер: если процесс упадёт, это останется в отчёте о сбое. */
    private void stage(String text) {
        try {
            send(new JSONObject().put("type", "stage").put("text", text));
        } catch (JSONException ignored) {
            // не критично
        }
    }

    /** Остановка на телевизоре (кнопка «Назад», уход с экрана): сообщаем браузеру. */
    void stopLocally() {
        if (active) {
            active = false;
            try {
                send(new JSONObject().put("type", "stopped"));
            } catch (JSONException ignored) {
                // строка постоянная
            }
        }
    }

    void close() {
        active = false;
        if (videoThread != null) {
            videoThread.interrupt();
        }
        audioThread.interrupt();
        MirrorLink.close(socket);
    }

    /** Начать показ на этом Surface (главный поток). */
    void attach(Surface s) {
        buffer.restartVideo();
        requestKeyframe();
        final Thread previous = decoderOwner;
        if (previous != null) {
            previous.interrupt();
        }
        videoThread = new Thread(() -> {
            try {
                // Ждём, пока декодер освободит прошлый показ
                if (previous != null) {
                    previous.join(3000);
                }
                videoLoop(s);
            } catch (InterruptedException ignored) {
                // показ закрыли раньше, чем он начался
            } catch (Throwable t) {
                Log.e(TAG, "video thread", t);
            }
        }, "mirror-video");
        decoderOwner = videoThread;
        videoThread.start();
    }

    /**
     * Surface уничтожается сразу после возврата, поэтому ждём, пока поток отпустит
     * декодер: вывод кадра в уничтоженный Surface роняет процесс.
     */
    void detach() {
        Thread t = videoThread;
        videoThread = null;
        if (t == null) {
            return;
        }
        t.interrupt();
        try {
            t.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            Log.w(TAG, "decoder is still busy after surface is gone");
        }
    }

    // ---------- приём кадров ----------

    private void onMedia(int kind, long ts, int a, int b, byte[] data) {
        if (!active) {
            return;
        }
        if (!buffer.offer(new MirrorBuffer.Packet(kind, ts, a, b, data), now())) {
            requestKeyframe();
        }
    }

    private static long now() {
        return System.nanoTime() / 1000;
    }

    private void requestKeyframe() {
        requestKeyframe(400);
    }

    private synchronized void requestKeyframe(long minGapMs) {
        long now = SystemClock.uptimeMillis();
        if (now - lastKeyRequest < minGapMs) {
            return;
        }
        lastKeyRequest = now;
        try {
            send(new JSONObject().put("type", "keyframe"));
        } catch (Exception ignored) {
            // не критично: ключевые кадры всё равно приходят раз в 10 секунд
        }
    }

    // ---------- видео ----------

    private int shown;
    private int skipped;

    private void videoLoop(Surface target) {
        MediaCodec codec = null;
        byte[] sps = null;
        byte[] pps = null;
        int width = 0;
        int height = 0;
        boolean shownFirst = false;
        // Сторож: декодер принял кадры, но ничего не выдал — профиль ему не по силам
        boolean codecOutput = false;
        int fed = 0;
        long createdAt = 0;
        long starvedSince = 0;
        // Последний отданный декодеру кадр: до его показа декодер не пересоздаём
        long lastFedTs = 0;
        // Раскодированный кадр, который ждёт своего времени
        int ready = -1;
        long readyTs = 0;
        long statsAt = SystemClock.uptimeMillis();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (!Thread.currentThread().isInterrupted()) {
                long ms = SystemClock.uptimeMillis();
                if (ms - statsAt >= 1000) {
                    sendStats(ms - statsAt);
                    statsAt = ms;
                }
                boolean starved = starvedSince != 0 && ms - starvedSince > 2500;
                if (codec != null && !codecOutput && (fed >= 6 || starved) && ms - createdAt > 2500) {
                    Log.w(TAG, "decoder gives no output, asking for a simpler profile");
                    decoderFailed(sps);
                    release(codec);
                    codec = null;
                    sps = null;
                    buffer.restartVideo();
                    requestKeyframe();
                }
                if (buffer.needsKey() && active) {
                    // Прошлый запрос мог потеряться — без повтора картинка стояла бы до 10 секунд
                    requestKeyframe(1000);
                }
                if (!target.isValid()) {
                    buffer.await(20);
                    continue;
                }
                boolean busy = false;
                try {
                    // 1. Отдаём декодеру всё, что он готов принять: он работает с опережением
                    MirrorBuffer.Packet p = buffer.peekVideo();
                    if (p != null && p.kind == MirrorBuffer.VIDEO_KEY) {
                        byte[][] params = parameterSets(p.data);
                        boolean changed = codec == null || p.a != width || p.b != height
                                || !Arrays.equals(params[0], sps) || !Arrays.equals(params[1], pps);
                        if (changed && params[0] != null && params[1] != null) {
                            if (codec != null && codecOutput && now() < buffer.dueAt(lastFedTs) + 20_000) {
                                p = null; // сначала досматриваем кадры прежнего формата
                            } else {
                                ready = -1;
                                release(codec);
                                codec = null;
                                sps = params[0];
                                pps = params[1];
                                width = p.a;
                                height = p.b;
                                codec = createDecoder(target, width, height, sps, pps);
                                codecOutput = false;
                                fed = 0;
                                starvedSince = 0;
                                createdAt = ms;
                                if (codec == null) {
                                    decoderFailed(sps);
                                }
                                final int w = width;
                                final int h = height;
                                main.post(() -> listener.onVideoSize(w, h));
                            }
                        }
                    }
                    if (codec == null) {
                        if (p != null) {
                            buffer.takeVideo(p);
                        } else {
                            buffer.await(50);
                        }
                        continue;
                    }
                    if (p != null) {
                        int in = codec.dequeueInputBuffer(0);
                        if (in >= 0) {
                            starvedSince = 0;
                            busy = true;
                            ByteBuffer buf = codec.getInputBuffers()[in];
                            buf.clear();
                            if (!buffer.takeVideo(p)) {
                                codec.queueInputBuffer(in, 0, 0, p.ts, 0);
                            } else if (p.data.length > buf.capacity()) {
                                codec.queueInputBuffer(in, 0, 0, p.ts, 0);
                                skipped++;
                                buffer.restartVideo();
                                requestKeyframe();
                            } else {
                                buf.put(p.data);
                                codec.queueInputBuffer(in, 0, p.data.length, p.ts, 0);
                                lastFedTs = p.ts;
                                fed++;
                            }
                        } else if (starvedSince == 0) {
                            starvedSince = ms;
                        }
                    }

                    // 2. Забираем готовый кадр; опоздавший уступает место следующему
                    if (ready < 0 || buffer.dueAt(readyTs) + TOO_LATE < now()) {
                        int out = codec.dequeueOutputBuffer(info, 0);
                        if (out >= 0) {
                            busy = true;
                            codecOutput = true;
                            if (ready >= 0) {
                                codec.releaseOutputBuffer(ready, false);
                                skipped++;
                            }
                            ready = out;
                            readyTs = info.presentationTimeUs;
                        } else if (out != MediaCodec.INFO_TRY_AGAIN_LATER) {
                            busy = true; // INFO_OUTPUT_FORMAT_CHANGED / BUFFERS_CHANGED
                        }
                    }

                    // 3. Показываем в срок
                    long wait = 5000;
                    if (ready >= 0) {
                        long now = now();
                        long due = buffer.dueAt(readyTs);
                        if (due - now > 5_000_000) {
                            due = now; // декодер испортил метку времени — показываем сразу
                        }
                        wait = due - now - (Build.VERSION.SDK_INT >= 21 ? RENDER_AHEAD : 0);
                        // До следующего кадра ещё не дошли — опоздавший всё равно лучше, чем ничего
                        if (wait <= 1000) {
                            int out = ready;
                            ready = -1;
                            if (Build.VERSION.SDK_INT >= 21 && due > now) {
                                Timed.release(codec, out, due * 1000);
                            } else {
                                codec.releaseOutputBuffer(out, true);
                            }
                            shown++;
                            busy = true;
                            if (!shownFirst) {
                                shownFirst = true;
                                stage("показ идёт " + width + "x" + height + ", режим " + mode);
                                main.post(() -> listener.onFirstFrame());
                            }
                        }
                    }
                    if (!busy) {
                        Thread.sleep(Math.max(1, Math.min(5, wait / 1000)));
                    }
                } catch (RuntimeException | OutOfMemoryError e) {
                    Log.w(TAG, "decoder error", e);
                    if (!shownFirst) {
                        decoderFailed(sps);
                    }
                    release(codec);
                    codec = null;
                    ready = -1;
                    sps = null;
                    buffer.restartVideo();
                    requestKeyframe();
                }
            }
        } catch (InterruptedException ignored) {
            // выходим
        } finally {
            stage("освобождение декодера");
            release(codec);
        }
    }

    /** Отдельный класс: на Android 4.4 этого метода нет, и загружать его там нельзя. */
    private static final class Timed {
        static void release(MediaCodec codec, int index, long atNs) {
            codec.releaseOutputBuffer(index, atNs);
        }
    }

    private MediaCodec createDecoder(Surface s, int w, int h, byte[] sps, byte[] pps) {
        MediaCodec codec = null;
        try {
            MediaFormat format = MediaFormat.createVideoFormat("video/avc", w, h);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
            if (mode == MirrorLink.NORMAL) {
                // Размер несжатого кадра: больше ключевой кадр не бывает
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(w * h * 3 / 2, 512 * 1024));
            }
            String what = w + "x" + h + ", профиль " + (sps.length > 5 ? sps[5] & 0xFF : 0) + ", режим " + mode;
            stage("создание декодера " + what);
            String software = mode == MirrorLink.SOFTWARE ? softwareDecoder() : null;
            codec = software != null ? MediaCodec.createByCodecName(software) : MediaCodec.createDecoderByType("video/avc");
            stage("настройка " + codec.getName() + " " + what);
            codec.configure(format, s, null, 0);
            codec.start();
            stage("декодер запущен " + codec.getName() + " " + what);
            return codec;
        } catch (Exception | OutOfMemoryError e) {
            Log.e(TAG, "cannot create decoder " + w + "x" + h, e);
            // Иначе единственный аппаратный декодер останется занят
            release(codec);
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static String softwareDecoder() {
        for (int i = 0; i < MediaCodecList.getCodecCount(); i++) {
            MediaCodecInfo ci = MediaCodecList.getCodecInfoAt(i);
            String name = ci.getName();
            if (!ci.isEncoder() && (name.startsWith("OMX.google.") || name.startsWith("c2.android."))
                    && Arrays.asList(ci.getSupportedTypes()).contains("video/avc")) {
                return name;
            }
        }
        return null;
    }

    /** Декодер не принял поток (обычно профиль High/Main) — просим браузер упростить. */
    private void decoderFailed(byte[] sps) {
        int profile = sps != null && sps.length > 5 ? sps[5] & 0xFF : 0;
        try {
            send(new JSONObject().put("type", "decoderError").put("profile", profile));
        } catch (Exception ignored) {
            // браузер останется на текущем профиле
        }
    }

    private static void release(MediaCodec codec) {
        if (codec == null) {
            return;
        }
        try {
            codec.stop();
        } catch (RuntimeException ignored) {
            // уже остановлен
        }
        try {
            codec.release();
        } catch (RuntimeException ignored) {
            // уже освобождён
        }
    }

    /** SPS и PPS из ключевого кадра в формате Annex B (вместе со стартовыми кодами). */
    static byte[][] parameterSets(byte[] data) {
        byte[] sps = null;
        byte[] pps = null;
        int i = 0;
        int n = data.length;
        while (i + 3 < n) {
            int sc = startCode(data, i);
            if (sc == 0) {
                i++;
                continue;
            }
            int nalStart = i + sc;
            int next = nalStart;
            while (next + 3 < n && startCode(data, next) == 0) {
                next++;
            }
            if (next + 3 >= n) {
                next = n;
            }
            if (nalStart < n) {
                int type = data[nalStart] & 0x1F;
                if (type == 7 || type == 8) {
                    byte[] nal = new byte[4 + next - nalStart];
                    nal[3] = 1;
                    System.arraycopy(data, nalStart, nal, 4, next - nalStart);
                    if (type == 7) {
                        sps = nal;
                    } else {
                        pps = nal;
                    }
                } else if (type == 5 || type == 1) {
                    break; // дальше только данные кадра
                }
            }
            i = next;
        }
        return new byte[][]{sps, pps};
    }

    private static int startCode(byte[] d, int i) {
        if (d[i] == 0 && d[i + 1] == 0) {
            if (d[i + 2] == 1) {
                return 3;
            }
            if (d[i + 2] == 0 && i + 3 < d.length && d[i + 3] == 1) {
                return 4;
            }
        }
        return 0;
    }

    private void sendStats(long periodMs) {
        if (!active) {
            return;
        }
        int fps = Math.round(shown * 1000f / periodMs);
        int lost = skipped + buffer.takeDropped();
        shown = 0;
        skipped = 0;
        try {
            JSONObject m = new JSONObject().put("type", "stats").put("fps", fps).put("dropped", lost)
                    .put("delay", buffer.delayMs());
            Integer margin = buffer.takeMarginMs();
            if (margin != null) {
                m.put("margin", margin.intValue());
            }
            send(m);
        } catch (Exception ignored) {
            // статистика не обязательна
        }
    }

    // ---------- звук ----------

    private void audioLoop() {
        AudioTrack track = null;
        int rate = 0;
        int channels = 0;
        long written = 0;
        long latency = 0;
        double skew = 0;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                MirrorBuffer.Packet p = buffer.peekAudio(200);
                if (p == null) {
                    continue;
                }
                try {
                    if (track == null || p.a != rate || p.b != channels) {
                        release(track);
                        track = null;
                        rate = p.a;
                        channels = p.b;
                        int config = channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
                        int min = AudioTrack.getMinBufferSize(rate, config, AudioFormat.ENCODING_PCM_16BIT);
                        int size = Math.max(min * 2, rate * channels * 2 / 10);
                        track = new AudioTrack(AudioManager.STREAM_MUSIC, rate, config, AudioFormat.ENCODING_PCM_16BIT,
                                size, AudioTrack.MODE_STREAM);
                        track.play();
                        written = 0;
                        skew = 0;
                        // Не больше трети запаса: иначе на малом буфере звук рвался бы при каждом заторе
                        latency = Math.min(buffer.delayMs() * 1000L / 3,
                                outputLatency(track, size * 1_000_000L / (rate * channels * 2)));
                        Log.i(TAG, "audio " + rate + "x" + channels + ", track " + size + " bytes, latency " + latency / 1000 + " ms");
                    }
                    int frame = channels * 2;
                    // Когда прозвучит этот пакет, если записать его сейчас, и когда он должен
                    long queued = ((written - track.getPlaybackHeadPosition()) & 0xFFFFFFFFL) * 1_000_000L / rate;
                    long gap = buffer.dueAt(p.ts) - (now() + queued + latency);
                    if (gap > AUDIO_JUMP) {
                        // Рано: ждём, а последние 100 мс до начала заполнит тишина
                        Thread.sleep(Math.min(20, (gap - 100_000) / 1000));
                        if (queued > 0) {
                            continue;
                        }
                        gap = buffer.dueAt(p.ts) - (now() + latency);
                        if (gap > AUDIO_JUMP) {
                            continue;
                        }
                    }
                    skew += (gap - skew) * 0.1;
                    if (gap < -AUDIO_JUMP || skew < -AUDIO_SKEW) {
                        buffer.pollAudio();
                        skew = Math.min(0, skew + p.data.length / frame * 1_000_000.0 / rate);
                        continue;
                    }
                    if (skew > AUDIO_SKEW || (queued == 0 && gap > 0)) {
                        byte[] silence = new byte[(int) (Math.max(0, gap) * rate / 1_000_000) * frame];
                        written += write(track, silence) / frame;
                        skew = 0;
                    }
                    buffer.pollAudio();
                    written += write(track, p.data) / frame;
                } catch (RuntimeException | OutOfMemoryError e) {
                    // Звук не должен ронять трансляцию: пробуем открыть вывод заново
                    Log.w(TAG, "audio error", e);
                    release(track);
                    track = null;
                    buffer.clearAudio();
                    Thread.sleep(1000);
                }
            }
        } catch (InterruptedException ignored) {
            // выходим
        } finally {
            release(track);
        }
    }

    private static int write(AudioTrack track, byte[] pcm) {
        int n = track.write(pcm, 0, pcm.length);
        if (n < 0) {
            throw new IllegalStateException("AudioTrack.write " + n);
        }
        return n;
    }

    /** Задержка звукового тракта ТВ сверх буфера AudioTrack; метод скрытый, но есть с Android 4. */
    private static long outputLatency(AudioTrack track, long bufferUs) {
        try {
            int ms = (Integer) AudioTrack.class.getMethod("getLatency").invoke(track);
            return Math.max(0, Math.min(300_000, ms * 1000L - bufferUs));
        } catch (Exception e) {
            return 0;
        }
    }

    private static void release(AudioTrack track) {
        if (track == null) {
            return;
        }
        try {
            track.stop();
        } catch (RuntimeException ignored) {
            // уже остановлен
        }
        track.release();
    }
}
