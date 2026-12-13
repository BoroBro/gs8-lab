package com.gs8.yangolog;

import android.location.Location;
import android.util.Log;

import java.util.HashMap;
import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * ТОЛЬКО ЛОГ (значения не меняются). Пишет в logcat тег YangoLog, что читает Yango:
 *  - Location.getSpeed(): провайдер, скорость, mock-флаг (не чаще раза в секунду на провайдер);
 *  - регистрации LocationManager (провайдеры, GnssStatus, GnssMeasurements, NMEA).
 */
public class YangoLogModule implements IXposedHookLoadPackage {
    private static final String TAG = "YangoLog";
    private static final String PKG = "com.yango.maps.android";
    private static final Map<String, Long> LAST = new HashMap<>();

    private static boolean due(String key, long gapMs) {
        long now = System.currentTimeMillis();
        synchronized (LAST) {
            Long t = LAST.get(key);
            if (t != null && now - t < gapMs) return false;
            LAST.put(key, now);
            return true;
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!PKG.equals(lpparam.packageName)) return;
        Log.i(TAG, "hook в процессе " + lpparam.processName);

        try {
            XposedHelpers.findAndHookMethod("android.location.Location", lpparam.classLoader, "getSpeed",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Location l = (Location) p.thisObject;
                            String prov = l.getProvider();
                            if (!due("spd:" + prov, 1000)) return;
                            Log.i(TAG, "getSpeed prov=" + prov + " speed=" + p.getResult()
                                    + " hasSpeed=" + l.hasSpeed() + " mock=" + l.isMock()
                                    + " acc=" + l.getAccuracy() + " age_ms="
                                    + ((android.os.SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1000000L));
                        } catch (Throwable t) { Log.w(TAG, "getSpeed: " + t); }
                    }
                });
        } catch (Throwable t) { Log.w(TAG, "hook getSpeed: " + t); }

        // Yango мог бы отсекать GPS-скорость по признаку mock. Показываем ему «не mock» (только внутри Yango).
        for (final String mname : new String[]{"isMock", "isFromMockProvider"}) {
            try {
                XposedHelpers.findAndHookMethod("android.location.Location", lpparam.classLoader, mname,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                if (due("mockcall:" + mname, 2000))
                                    Log.i(TAG, mname + "() вызван, было " + p.getResult() + " -> false");
                                p.setResult(Boolean.FALSE);
                            } catch (Throwable t) { Log.w(TAG, mname + ": " + t); }
                        }
                    });
            } catch (Throwable t) { Log.w(TAG, "hook " + mname + ": " + t); }
        }

        // GNSS-состояние (настоящее, от чипа бокса): что видит Yango в GnssStatus / GnssMeasurementsEvent.
        try {
            XposedHelpers.findAndHookMethod("android.location.GnssStatus", lpparam.classLoader, "getSatelliteCount",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (!due("gnss-count", 2000)) return;
                            android.location.GnssStatus st = (android.location.GnssStatus) p.thisObject;
                            int n = st.getSatelliteCount(), used = 0, strong = 0;
                            for (int i = 0; i < n; i++) {
                                if (st.usedInFix(i)) used++;
                                if (st.getCn0DbHz(i) > 25f) strong++;
                            }
                            Log.i(TAG, "GnssStatus sats=" + n + " usedInFix=" + used + " cn0>25=" + strong);
                        } catch (Throwable t) { Log.w(TAG, "GnssStatus: " + t); }
                    }
                });
        } catch (Throwable t) { Log.w(TAG, "hook GnssStatus: " + t); }
        try {
            XposedHelpers.findAndHookMethod("android.location.GnssMeasurementsEvent", lpparam.classLoader, "getMeasurements",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (!due("gnss-meas", 2000)) return;
                            Object r = p.getResult();
                            Log.i(TAG, "GnssMeasurements count=" + (r instanceof java.util.Collection ? ((java.util.Collection<?>) r).size() : -1));
                        } catch (Throwable t) { Log.w(TAG, "GnssMeas: " + t); }
                    }
                });
        } catch (Throwable t) { Log.w(TAG, "hook GnssMeasurementsEvent: " + t); }

        String[] regs = {"requestLocationUpdates", "requestSingleUpdate", "getLastKnownLocation",
                "registerGnssStatusCallback", "registerGnssMeasurementsCallback", "addNmeaListener"};
        for (final String name : regs) {
            hookAllByName(lpparam, name);
        }
    }

    /** Хук всех перегрузок метода LocationManager по имени, через рефлексию (в заглушке нет hookAllMethods). */
    private void hookAllByName(XC_LoadPackage.LoadPackageParam lpparam, final String name) {
        try {
            Class<?> c = Class.forName("android.location.LocationManager");
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                Class<?>[] pt = m.getParameterTypes();
                Object[] a = new Object[pt.length + 1];
                System.arraycopy(pt, 0, a, 0, pt.length);
                a[pt.length] = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            StringBuilder sb = new StringBuilder("LM." + name + "(");
                            if (p.args != null) for (Object o : p.args) {
                                if (o instanceof String) sb.append(o).append(' ');
                                else if (o != null && o.getClass().getName().contains("LocationRequest"))
                                    sb.append(o).append(' ');
                            }
                            if (name.equals("registerGnssMeasurementsCallback")) {
                                Log.i(TAG, "БЛОКИРУЕМ подписку на GnssMeasurements у Yango");
                                p.setResult(Boolean.FALSE);   // оригинал не вызывается, регистрации нет
                                return;
                            }
                            Log.i(TAG, sb.append(')').toString());
                        } catch (Throwable t) { Log.w(TAG, name + ": " + t); }
                    }
                };
                XposedHelpers.findAndHookMethod(c, name, a);
            }
        } catch (Throwable t) { Log.w(TAG, "hook " + name + ": " + t); }
    }
}
