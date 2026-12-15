package com.gs8.lab;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

import dalvik.system.DexClassLoader;

/**
 * Перебор поля Navi_IconWS (кадр 0x33E, биты 24..31) штатного MeterController.
 *
 * Основание (декомпилят MeterController): MapBus.sendNaviIconWS(int) -> sendModule33E(24, 8, v) есть,
 * но штатный MapProcessor его никогда не вызывает; колбэки onNextSpeedSign/Camera/NearbySchool
 * в прошивке — пустые заглушки. Гипотеза: «WS» = warning sign (школа/камера/знак скорости),
 * поле дисплейное, идёт тем же проверенным путём, что стрелка манёвра (HudInjectTest).
 *
 * Как HudInjectTest.runManeuverDemo: статус навигации=3, иконка «прямо», метры, дистанция — раз в секунду,
 * плюс WS=n. n либо шагает сам каждые stepSec секунд, либо держится (ручное +1/-1).
 * Каждое значение пишется в журнал (экран и logcat GS8Ws), чтобы сопоставить с тем, что на HUD/приборке.
 */
public class WsProbe {

    public static final String TAG = "GS8Ws";
    private static final String MC_APK = "/system/priv-app/MeterController/MeterController.apk";
    private static final String CLS_MAPBUS = "com.zhonghong.meter.bridge.MapBus";

    private static final WsProbe I = new WsProbe();
    public static WsProbe get() { return I; }

    private final Handler ui = new Handler(Looper.getMainLooper());
    public final ArrayDeque<String> tail = new ArrayDeque<>();
    public volatile boolean running = false;
    public volatile boolean auto = true;
    public volatile int n = 0;          // текущее значение WS
    public volatile int from = 1, to = 60, stepSec = 3;
    private Runnable onUpdate;

    public void setOnUpdate(Runnable r) { onUpdate = r; }

    public synchronized void start(Context ctx, boolean autoSweep, int fromV, int toV, int stepS) {
        if (running) { log("уже идёт"); return; }
        final Context app = ctx.getApplicationContext();
        auto = autoSweep; from = fromV; to = toV; stepSec = Math.max(1, stepS);
        n = fromV;
        running = true;
        new Thread(() -> {
            Object bus = null; Method st = null, wsM = null;
            try {
                DexClassLoader dcl = new DexClassLoader(MC_APK, app.getCodeCacheDir().getAbsolutePath(), null,
                        WsProbe.class.getClassLoader());
                Class<?> mb = dcl.loadClass(CLS_MAPBUS);
                bus = mb.getConstructor().newInstance();
                st = mb.getMethod("sendNaviSt", int.class);
                Method road = mb.getMethod("sendRoadChangeFlag", int.class);
                Method unit = mb.getMethod("sendNaviDistUnit", int.class);
                Method dist = mb.getMethod("sendNaviDist", int.class);
                Method icon = mb.getMethod("sendNaviIconTBT", int.class);
                wsM = mb.getMethod("sendNaviIconWS", int.class);
                log("MapBus создан; перебор WS " + (auto ? from + ".." + to + " шаг " + stepSec + " с" : "ручной"));
                int lastLogged = -1; long tStep = System.currentTimeMillis();
                while (running) {
                    st.invoke(bus, 3);
                    road.invoke(bus, 0);
                    unit.invoke(bus, 1);
                    dist.invoke(bus, 300);
                    icon.invoke(bus, 5);
                    wsM.invoke(bus, n);
                    if (n != lastLogged) { log("WS=" + n + (auto ? "" : " (ручной)")); lastLogged = n; }
                    Thread.sleep(1000);
                    if (auto && System.currentTimeMillis() - tStep >= stepSec * 1000L) {
                        tStep = System.currentTimeMillis();
                        if (n >= to) { log("перебор закончен (дошли до " + to + ")"); break; }
                        n++;
                    }
                }
            } catch (Throwable t) {
                Throwable c = t.getCause() != null ? t.getCause() : t;
                log("ОШИБКА: " + c);
            } finally {
                try { if (bus != null && wsM != null) wsM.invoke(bus, 0); } catch (Throwable ignore) {}
                try { if (bus != null && st != null) st.invoke(bus, 4); } catch (Throwable ignore) {}
                running = false;
                log("остановлено, WS=0, навигация=завершена (st=4)");
            }
        }, "ws-probe").start();
    }

    public void stop() { running = false; }
    public void hold() { auto = false; log("удержание на WS=" + n); }
    public void step(int d) { auto = false; n = Math.max(0, Math.min(255, n + d)); }
    public void setValue(int v) { auto = false; n = Math.max(0, Math.min(255, v)); }

    public String summary() {
        return "WS-перебор: " + (running ? "ИДЁТ" : "стоп") + "  WS=" + n + (auto ? " (авто " + from + ".." + to + ")" : " (ручной)");
    }

    private void log(String s) {
        String line = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + s;
        Log.i(TAG, s);
        synchronized (tail) { tail.addLast(line); while (tail.size() > 40) tail.removeFirst(); }
        if (onUpdate != null) ui.post(onUpdate);
    }
}
