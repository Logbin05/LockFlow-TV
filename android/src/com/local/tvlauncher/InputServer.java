package com.local.tvlauncher;

import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * Процесс ввода с правами shell: LockFlow-TV запускает его через свой ADB
 * (`app_process`), команды приходят в stdin. Вводит клавиши и касания прямо
 * в систему — работает в любом приложении без специальных возможностей.
 *
 * Команды: key КОД · tap X Y · swipe X1 Y1 X2 Y2 МС · paste 0|1 · ping
 */
public final class InputServer {
    private static Object manager;
    private static Method inject;

    private InputServer() {
    }

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Class<?> cls;
        try {
            // Android 14+: ввод перенесён в InputManagerGlobal
            cls = Class.forName("android.hardware.input.InputManagerGlobal");
        } catch (ClassNotFoundException e) {
            cls = Class.forName("android.hardware.input.InputManager");
        }
        manager = cls.getMethod("getInstance").invoke(null);
        inject = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
        System.out.println("LOCKFLOW-INPUT-READY");
        System.out.flush();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = in.readLine()) != null) {
            try {
                handle(line.trim().split(" +"));
            } catch (Exception e) {
                System.out.println("ERR " + e);
                System.out.flush();
            }
        }
    }

    private static void handle(String[] a) throws Exception {
        switch (a[0]) {
            case "key":
                key(Integer.parseInt(a[1]), 0);
                break;
            case "tap":
                swipe(f(a[1]), f(a[2]), f(a[1]), f(a[2]), 40);
                break;
            case "swipe":
                swipe(f(a[1]), f(a[2]), f(a[3]), f(a[4]), Math.max(50, Math.min(2000, Integer.parseInt(a[5]))));
                break;
            case "paste":
                if ("1".equals(a[1])) {
                    ctrl(KeyEvent.KEYCODE_A);
                }
                ctrl(KeyEvent.KEYCODE_V);
                break;
            default:
                break;
        }
    }

    private static float f(String s) {
        return Float.parseFloat(s);
    }

    private static void send(InputEvent e) throws Exception {
        // 0 — асинхронно: не ждём, пока приложение обработает событие
        inject.invoke(manager, e, 0);
    }

    private static void key(int code, int meta) throws Exception {
        long now = SystemClock.uptimeMillis();
        send(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD));
        send(new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD));
    }

    /** Ctrl+клавиша: поля ввода Android понимают Ctrl+A и Ctrl+V с Android 3.0. */
    private static void ctrl(int code) throws Exception {
        int meta = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        long now = SystemClock.uptimeMillis();
        send(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD));
        key(code, meta);
        send(new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD));
    }

    /** Касание с ведением пальца; нажатие — касание без движения. */
    private static void swipe(float x1, float y1, float x2, float y2, int ms) throws Exception {
        long down = SystemClock.uptimeMillis();
        touch(down, MotionEvent.ACTION_DOWN, x1, y1);
        int steps = Math.max(1, ms / 16);
        for (int i = 1; i <= steps; i++) {
            Thread.sleep(ms / steps);
            float t = (float) i / steps;
            touch(down, MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * t, y1 + (y2 - y1) * t);
        }
        touch(down, MotionEvent.ACTION_UP, x2, y2);
    }

    private static void touch(long down, int action, float x, float y) throws Exception {
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 1f, 1f, 0, 1f, 1f, 0, 0);
        e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        send(e);
        e.recycle();
    }
}
