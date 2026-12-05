package com.gs8.lab;

import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;

import dalvik.system.DexClassLoader;

/**
 * ТЕСТ вывода манёвра на приборку/HUD — экспериментальный, только по кнопке.
 *
 * Идея: не собирать CAN-кадр руками (риск кривого кадра), а загрузить РОДНЫЕ классы
 * штатного MeterController и вызвать его же метод отправки. Кадр строит и шлёт
 * заводской код — формат гарантированно верный.
 *
 * Цепочка, которую повторяем (снято из прошивки V3.1-20230925):
 *   MeterCanBus.getCanBus().sendModule33E(8, 8, icon)
 *     -> AcuSender33E (moduleId 0x33E08)
 *       -> android.zhonghong.mcuservice.CanProxy.sendCanDataToMcu(byte[])  -> MCU
 *
 * icon = 5 — по таблице MapIcon это "GoAhead" ("прямо"), самый безобидный манёвр.
 *
 * Это ЗАПИСЬ в MCU (дисплейное поле, к управлению машиной отношения не имеет).
 * Обратимо: при активной штатной навигации поле перезатрётся в цикле 1 Гц,
 * иначе сбрасывается само / циклом зажигания.
 *
 * Параллельно это проверка: пройдёт ли наш UID к HIDL HAL
 * android.hardware.zhmcucomm@1.0::IZhMcucomm при permissive SELinux. Если нет —
 * увидим исключение на шаге Б, и значит без системных прав никак.
 */
public class HudInjectTest {

    public static final String TAG = "GS8HudTest";
    private static final String MC_APK = "/system/priv-app/MeterController/MeterController.apk";
    private static final String CLS_BUS = "com.zhonghong.meter.can.module.MeterCanBus";

    /** Шлёт один кадр TBT-иконки = значение. Возвращает пошаговый отчёт. */
    public static String sendTbtIcon(Context ctx, int icon) {
        StringBuilder r = new StringBuilder();
        Object bus;
        Class<?> busCls;

        // Шаг А — загрузить родной класс MeterCanBus
        try {
            DexClassLoader dcl = new DexClassLoader(
                    MC_APK,
                    ctx.getCodeCacheDir().getAbsolutePath(),
                    null,
                    HudInjectTest.class.getClassLoader());
            busCls = dcl.loadClass(CLS_BUS);
            r.append("А. класс MeterCanBus загружен ✓\n");
        } catch (Throwable t) {
            r.append("А. загрузка класса УПАЛА: ").append(t).append('\n');
            Log.w(TAG, "step A", t);
            return r.toString();
        }

        // Шаг Б — получить экземпляр (здесь создаётся CanProxy -> коннект к HAL)
        try {
            Method getBus = busCls.getDeclaredMethod("getCanBus");
            getBus.setAccessible(true);
            bus = getBus.invoke(null);
            r.append("Б. getCanBus() + CanProxy ✓ (HAL доступен)\n");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            r.append("Б. getCanBus()/CanProxy УПАЛ: ").append(c).append('\n');
            r.append("   => похоже, нашему UID к HAL хода нет, нужен системный UID/рут\n");
            Log.w(TAG, "step B", t);
            return r.toString();
        }

        // Шаг В — отправить кадр 0x33E, поле TBT (bitOffset 8, длина 8), значение icon
        try {
            Method send = busCls.getMethod("sendModule33E", int.class, int.class, int.class);
            send.invoke(bus, 8, 8, icon);
            r.append("В. sendModule33E(8,8,").append(icon).append(") отправлен ✓\n");
            r.append("   -> смотри на HUD/приборку: иконка манёвра\n");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            r.append("В. отправка УПАЛА: ").append(c).append('\n');
            Log.w(TAG, "step C", t);
        }
        return r.toString();
    }
}
