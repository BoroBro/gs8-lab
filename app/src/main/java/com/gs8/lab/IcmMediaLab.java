package com.gs8.lab;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Method;

import dalvik.system.DexClassLoader;

/**
 * ОПЫТ: плеер на приборке (источник звука, время, название/исполнитель). Только по кнопкам, только на стоянке.
 *
 * Кадры строит и шлёт заводской MeterCanBus из MeterController (тот же путь, что HudInjectTest):
 *   0x351 (sendModule351): источник (бит 19, длина 5), общее время (36/40/46), текущее время (52/56/62);
 *   0x38F (sendModule38F(byte[])): текст, тип 5 = название трека, 6 = исполнитель, один кадр = 3 символа.
 * Схема: icm-media/icm-media-player.md в общей папке проекта, docs/icm-media.md.
 *
 * Безопасность: ничего не шлётся без включённого предохранителя «Я на стоянке»; через 90 с после последней отправки
 * автосброс (источник 0, время 0); кнопка СТОП сбрасывает сразу. Только дисплейные поля приборки.
 */
public class IcmMediaLab {
    public static final String TAG = "GS8IcmMedia";
    private static final String MC_APK = "/system/priv-app/MeterController/MeterController.apk";
    private static final String CLS_BUS = "com.zhonghong.meter.can.module.MeterCanBus";
    private static final long AUTO_OFF_MS = 90_000;

    public static volatile boolean armed = false;       // предохранитель «на стоянке»
    public static volatile String status = "";
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static Object bus;
    private static Class<?> busCls;
    private static final Runnable AUTO_OFF = () -> { reset(null); };

    private static synchronized boolean init(Context ctx) {
        if (bus != null) return true;
        try {
            DexClassLoader dcl = new DexClassLoader(MC_APK, ctx.getApplicationContext().getCodeCacheDir().getAbsolutePath(),
                    null, IcmMediaLab.class.getClassLoader());
            busCls = dcl.loadClass(CLS_BUS);
            Method g = busCls.getDeclaredMethod("getCanBus"); g.setAccessible(true);
            bus = g.invoke(null);
            status = "MeterCanBus готов (HAL доступен)";
            return true;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            status = "MeterCanBus недоступен: " + c;
            Log.w(TAG, "init", t);
            return false;
        }
    }

    private static boolean gate(Context ctx) {
        if (!armed) { status = "заблокировано: включите предохранитель «Я на стоянке»"; return false; }
        return init(ctx);
    }

    private static void m351(int bit, int len, int val) throws Exception {
        Method m = busCls.getMethod("sendModule351", int.class, int.class, int.class);
        m.invoke(bus, bit, len, val);
    }

    private static void armAutoOff() {
        UI.removeCallbacks(AUTO_OFF);
        UI.postDelayed(AUTO_OFF, AUTO_OFF_MS);
    }

    /** Шаг 1а: только источник звука (0 = выкл.; кандидаты музыки 1, 2, 6; радио FM = 11). */
    public static String sendSource(Context ctx, int src) {
        if (!gate(ctx)) return status;
        try {
            m351(19, 5, src);
            armAutoOff();
            status = "0x351: источник = " + src + " отправлен (автосброс через 90 с)";
        } catch (Throwable t) { status = "ошибка: " + (t.getCause() != null ? t.getCause() : t); Log.w(TAG, "src", t); }
        Log.i(TAG, status);
        return status;
    }

    /** Шаг 1б: время общее и текущее (секунды передаём честно, в отличие от штатного MediaBus). */
    public static String sendTimes(Context ctx, int totalSec, int curSec) {
        if (!gate(ctx)) return status;
        try {
            m351(36, 4, totalSec / 3600); m351(40, 6, (totalSec / 60) % 60); m351(46, 6, totalSec % 60);
            m351(52, 4, curSec / 3600);   m351(56, 6, (curSec / 60) % 60);   m351(62, 6, curSec % 60);
            armAutoOff();
            status = "0x351: время общее " + fmt(totalSec) + ", текущее " + fmt(curSec) + " отправлено";
        } catch (Throwable t) { status = "ошибка: " + (t.getCause() != null ? t.getCause() : t); Log.w(TAG, "time", t); }
        Log.i(TAG, status);
        return status;
    }

    /**
     * Шаг 2: текст одним кадром 0x38F. type 5 = название, 6 = исполнитель. Не больше 3 символов.
     * withBom: добавить BOM FE FF как штатное приложение (тогда влезают 2 символа).
     */
    public static String sendText(Context ctx, int type, String s, boolean withBom) {
        if (!gate(ctx)) return status;
        try {
            byte[] u = s.getBytes("UTF-16BE");
            int max = withBom ? 4 : 6;
            if (u.length > max) { status = "слишком длинно для одного кадра"; return status; }
            Method gm = busCls.getMethod("getModule38F");
            byte[] a = (byte[]) gm.invoke(bus);          // 3 байта id + 8 байт данных
            for (int i = 3; i < a.length; i++) a[i] = (byte) 0xFF;
            int n = u.length + (withBom ? 2 : 0);
            a[3] = (byte) (type | (n << 3));             // тип (3 бита) | длина в байтах (как штатный MapBus)
            a[4] = 0x08;                                  // бит0=0 (один кадр), счётчик кадров = 1
            int p = 5;
            if (withBom) { a[p++] = (byte) 0xFE; a[p++] = (byte) 0xFF; }
            System.arraycopy(u, 0, a, p, u.length);
            Method sm = busCls.getMethod("sendModule38F", byte[].class);
            sm.invoke(bus, (Object) a);
            armAutoOff();
            status = "0x38F: тип " + type + " «" + s + "»" + (withBom ? " (с BOM)" : "") + " отправлен; кадр " + hex(a);
        } catch (Throwable t) { status = "ошибка: " + (t.getCause() != null ? t.getCause() : t); Log.w(TAG, "text", t); }
        Log.i(TAG, status);
        return status;
    }

    /** Частота FM в МГц (87.5..108.0): кадр 0x351 бит 8 длина 13 = (частота в 10 кГц) - 6500. */
    public static String sendFm(Context ctx, double mhz) {
        if (!gate(ctx)) return status;
        try {
            int raw = (int) Math.round(mhz * 100) - 6500;
            m351(8, 13, raw);
            armAutoOff();
            status = "0x351: FM " + mhz + " МГц (raw " + raw + ") отправлено; нужен источник 11..14/18";
        } catch (Throwable t) { status = "ошибка: " + (t.getCause() != null ? t.getCause() : t); Log.w(TAG, "fm", t); }
        Log.i(TAG, status);
        return status;
    }

    /** Частота AM в кГц (531..1710): бит 24 длина 11 = кГц - 144. */
    public static String sendAm(Context ctx, int khz) {
        if (!gate(ctx)) return status;
        try {
            int raw = khz - 144;
            m351(24, 11, raw);
            armAutoOff();
            status = "0x351: AM " + khz + " кГц (raw " + raw + ") отправлено; нужен источник 15..17/19/20";
        } catch (Throwable t) { status = "ошибка: " + (t.getCause() != null ? t.getCause() : t); Log.w(TAG, "am", t); }
        Log.i(TAG, status);
        return status;
    }

    /** Мгновенный сброс: источник 0, время 0:00:00. Работает и без предохранителя. */
    public static String reset(Context ctx) {
        UI.removeCallbacks(AUTO_OFF);
        try {
            if (bus == null && ctx != null && !init(ctx)) return status;
            if (bus == null) { status = "сброс: нечего сбрасывать"; return status; }
            m351(19, 5, 0);
            m351(8, 13, 0); m351(24, 11, 0);
            m351(36, 4, 0); m351(40, 6, 0); m351(46, 6, 0);
            m351(52, 4, 0); m351(56, 6, 0); m351(62, 6, 0);
            status = "СБРОС: источник 0, время 0";
        } catch (Throwable t) { status = "сброс не удался: " + (t.getCause() != null ? t.getCause() : t); Log.w(TAG, "reset", t); }
        Log.i(TAG, status);
        return status;
    }

    private static String fmt(int s) { return String.format("%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60); }
    private static String hex(byte[] a) { StringBuilder b = new StringBuilder(); for (byte x : a) b.append(String.format("%02X ", x)); return b.toString().trim(); }
}
