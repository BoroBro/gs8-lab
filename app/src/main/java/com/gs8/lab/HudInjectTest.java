package com.gs8.lab;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Method;

import dalvik.system.DexClassLoader;

/**
 * ТЕСТ вывода манёвра на приборку/HUD — экспериментальный, только по кнопке.
 *
 * Не собираем CAN-кадр руками (риск кривого кадра), а грузим РОДНЫЕ классы штатного
 * MeterController и зовём его же методы. Кадр строит и шлёт заводской код.
 *
 * Цепочка (прошивка V3.1-20230925):
 *   new MapBus() -> MeterCanBus.getCanBus() -> sendModuleXXX (накопление полей в кадре)
 *     -> android.zhonghong.mcuservice.CanProxy.sendCanDataToMcu(byte[]) -> MCU
 *
 * Поля — только дисплейные, к управлению машиной отношения не имеют. Обратимо.
 * Проверка 05.12.2026: обычный /data-UID прошёл к HAL (permissive SELinux), кадр ушёл.
 */
public class HudInjectTest {

    public static final String TAG = "GS8HudTest";
    private static final String MC_APK = "/system/priv-app/MeterController/MeterController.apk";
    private static final String CLS_BUS = "com.zhonghong.meter.can.module.MeterCanBus";
    private static final String CLS_MAPBUS = "com.zhonghong.meter.bridge.MapBus";

    public static volatile String demoStatus = "";
    private static volatile boolean demoRunning = false;

    /** Одиночный кадр TBT-иконки = значение. Пошаговый отчёт. */
    public static String sendTbtIcon(Context ctx, int icon) {
        StringBuilder r = new StringBuilder();
        Class<?> busCls;
        Object bus;
        try {
            DexClassLoader dcl = new DexClassLoader(MC_APK,
                    ctx.getCodeCacheDir().getAbsolutePath(), null,
                    HudInjectTest.class.getClassLoader());
            busCls = dcl.loadClass(CLS_BUS);
            r.append("А. класс MeterCanBus загружен ✓\n");
        } catch (Throwable t) {
            r.append("А. загрузка класса УПАЛА: ").append(t).append('\n');
            Log.w(TAG, "A", t); return r.toString();
        }
        try {
            Method g = busCls.getDeclaredMethod("getCanBus"); g.setAccessible(true);
            bus = g.invoke(null);
            r.append("Б. getCanBus()+CanProxy ✓ (HAL доступен)\n");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            r.append("Б. getCanBus()/CanProxy УПАЛ: ").append(c).append('\n')
             .append("   => нашему UID к HAL хода нет, нужен системный UID/рут\n");
            Log.w(TAG, "B", t); return r.toString();
        }
        try {
            Method s = busCls.getMethod("sendModule33E", int.class, int.class, int.class);
            s.invoke(bus, 8, 8, icon);
            r.append("В. sendModule33E(8,8,").append(icon).append(") ушёл ✓\n");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            r.append("В. отправка УПАЛА: ").append(c).append('\n');
            Log.w(TAG, "C", t);
        }
        return r.toString();
    }

    /**
     * Демо «ведение»: ~durSec секунд, раз в секунду шлёт через родной MapBus набор полей
     * одного манёвра — статус «идёт», иконка «прямо», единицы=метры, убывающую дистанцию.
     * Повторяет штатный MapProcessor.onCurrentManeuverCallback. Останавливается сам.
     */
    public static void runManeuverDemo(Context ctx, int durSec, Runnable onUpdate) {
        if (demoRunning) { demoStatus = "демо уже идёт"; onUpdate.run(); return; }
        final Context app = ctx.getApplicationContext();
        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            demoRunning = true;
            try {
                DexClassLoader dcl = new DexClassLoader(MC_APK,
                        app.getCodeCacheDir().getAbsolutePath(), null,
                        HudInjectTest.class.getClassLoader());
                Class<?> mb = dcl.loadClass(CLS_MAPBUS);
                Object bus = mb.getConstructor().newInstance();   // new MapBus() -> MeterCanBus+CanProxy

                Method st     = mb.getMethod("sendNaviSt", int.class);
                Method road   = mb.getMethod("sendRoadChangeFlag", int.class);
                Method unit   = mb.getMethod("sendNaviDistUnit", int.class);
                Method dist   = mb.getMethod("sendNaviDist", int.class);
                Method icon   = mb.getMethod("sendNaviIconTBT", int.class);

                post(ui, onUpdate, "демо: MapBus создан ✓ (HAL доступен), шлю серию…");

                int d = 300;
                for (int i = 0; i < durSec && demoRunning; i++) {
                    st.invoke(bus, 3);           // навигация идёт (цель есть)
                    road.invoke(bus, 0);         // флаг смены дороги
                    unit.invoke(bus, 1);         // метры
                    dist.invoke(bus, d);         // дистанция до манёвра
                    icon.invoke(bus, 5);         // GoAhead = «прямо»
                    post(ui, onUpdate, "демо: кадр " + (i + 1) + "/" + durSec
                            + "  иконка=прямо, " + d + " м");
                    d -= 15; if (d < 10) d = 10;
                    Thread.sleep(1000);
                }
                // сброс: навигация завершена
                try { st.invoke(bus, 4); } catch (Throwable ignore) {}
                post(ui, onUpdate, "демо завершено, поля сброшены (sendNaviSt=4)");
            } catch (Throwable t) {
                Throwable c = t.getCause() != null ? t.getCause() : t;
                Log.w(TAG, "demo", t);
                post(ui, onUpdate, "демо УПАЛО: " + c);
            } finally {
                demoRunning = false;
            }
        }, "hud-demo").start();
    }

    public static void stopDemo() { demoRunning = false; }

    private static void post(Handler ui, Runnable onUpdate, String s) {
        demoStatus = s;
        Log.i(TAG, s);
        ui.post(onUpdate);
    }
}
