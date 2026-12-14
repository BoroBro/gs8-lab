package com.gs8.lab;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import dalvik.system.DexClassLoader;

/**
 * Лаборатория TSR (лимит скорости на HUD). Исходный анализ: navtbox-docs/docs/tsr-hud-analysis.md.
 *
 * Идея: штатной «Карты» пути «лимит -> HUD» нет; знак на HUD рисуется по статусу камеры IFC
 * (head 931). Здесь собраны ВСЕ шаги проверки, чтобы поставить и прогнать за одну поездку:
 *
 *  Ш0 (только чтение)  — слушаем сырые CAN-кадры, пишем в лог изменения head 931 (статус TSR камеры),
 *                        head 996 (состояние HUD, бит 15 = показ ADAS-TSR), head 608 (скорость).
 *  Ш1 (запись, HUD)    — cmd 1519 HUDADASTSRDisReq: включить/выключить показ TSR на HUD.
 *  Ш2 (запись, камера) — ЕДИНЫЙ кадр ACU_2_AB (0x8208) со всеми полями сразу
 *                        (switch/zone/type/unit/limit) вместо пяти раздельных NoCache-кадров, которые
 *                        обнуляли друг друга. Для сравнения есть старый способ (5 кадров) и один лимит.
 *
 * Каждая запись — только по явной кнопке. Ничего не отправляется само.
 * Лог: logcat тег GS8Tsr + файл tsr_log.txt в getExternalFilesDir (или filesDir).
 */
public class TsrLab {

    public static final String TAG = "GS8Tsr";
    private static final String CAN_PKG = "com.zhonghong.can";
    private static final String CLS_CANPROXY = "android.zhonghong.mcuservice.CanProxy";
    private static final String CLS_LISTENER = "android.zhonghong.mcuservice.RegistManager$ICanInfoChangedListener";

    public static final int HEAD_SPEED = 608;     // VehicleSpeed
    public static final int HEAD_IFC1 = 931;      // статус камеры IFC (TSR)
    public static final int HEAD_HUD = 996;       // ArHud 1_B (состояние HUD)
    private static final int ACU_2_AB = 33288;    // 0x008208, кадр ГУ -> камера

    private static final TsrLab I = new TsrLab();
    public static TsrLab get() { return I; }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Object proxy;
    private Method mSetCanData, mSendRaw, mRegist, mUnregist;
    private Class<?> listenerIface;
    private ClassLoader cl;
    private Object listenerObj;
    private Context app;

    public volatile boolean listening = false;
    public volatile boolean logAll = false;        // писать изменения ВСЕХ head (сниффинг)
    public volatile int rxFrames = 0;
    public volatile float speedKmh = -1;
    public volatile String ifc1 = "нет кадров 931";
    public volatile String hud = "нет кадров 996";
    public volatile String initStatus = "не инициализировано";
    private volatile boolean repeating = false;

    // ограничения полей
    public int limit = 60, type = 0, unit = 0, zone = 0;

    private final Map<Integer, byte[]> last = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer, Integer> counts = new java.util.concurrent.ConcurrentSkipListMap<>();
    public final ArrayDeque<String> tail = new ArrayDeque<>();
    private FileWriter fw;
    private long fileBytes = 0;
    private Runnable onUpdate;

    public void setOnUpdate(Runnable r) { onUpdate = r; }

    // ------------------------------------------------------------------ init
    public synchronized boolean init(Context ctx) {
        if (proxy != null) return true;
        app = ctx.getApplicationContext();
        try {
            String apk = apkPath();
            DexClassLoader dcl = new DexClassLoader(apk, app.getCodeCacheDir().getAbsolutePath(), null,
                    TsrLab.class.getClassLoader());
            Class<?> cp = dcl.loadClass(CLS_CANPROXY);
            proxy = cp.getConstructor().newInstance();
            mSetCanData = cp.getMethod("setCanData", int.class, int.class, int.class, int.class);
            mSendRaw = cp.getMethod("sendCanDataToMcu", byte[].class);
            listenerIface = dcl.loadClass(CLS_LISTENER);
            mRegist = cp.getMethod("registCanInfoChangedListener", listenerIface);
            mUnregist = cp.getMethod("unregistCanInfoChangeListener", listenerIface);
            cl = dcl;
            initStatus = "CanProxy готов (" + apk + ")";
            log(initStatus);
            return true;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            initStatus = "init ОШИБКА: " + c;
            log(initStatus);
            return false;
        }
    }

    private String apkPath() {
        try {
            String s = app.getPackageManager().getApplicationInfo(CAN_PKG, 0).sourceDir;
            if (s != null && new File(s).exists()) return s;
        } catch (Exception ignore) {}
        return "/system/priv-app/ZHCanService/ZHCanService.apk";
    }

    // ------------------------------------------------------------------ Ш0: чтение
    public synchronized void startListening(Context ctx) {
        if (!init(ctx) || listening) return;
        try {
            Object p = Proxy.newProxyInstance(cl, new Class<?>[]{listenerIface}, new InvocationHandler() {
                @Override public Object invoke(Object o, Method m, Object[] a) {
                    if (a != null && a.length == 1 && a[0] instanceof byte[] && "notify".equals(m.getName())) {
                        try { onFrame((byte[]) a[0]); } catch (Throwable t) { Log.w(TAG, "frame", t); }
                    }
                    return null;
                }
            });
            listenerObj = p;
            mRegist.invoke(proxy, p);
            listening = true;
            log("Ш0: слушаю CAN (931/996/608" + (logAll ? " + все" : "") + ")");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            log("Ш0 ОШИБКА regist: " + c);
        }
    }

    public synchronized void stopListening() {
        if (!listening || proxy == null) return;
        try { mUnregist.invoke(proxy, listenerObj); } catch (Throwable ignore) {}
        listening = false;
        log("Ш0: подписка остановлена; кадры по head: " + counts);
    }

    private void onFrame(byte[] b) {
        rxFrames++;
        if (b == null || b.length < 4) return;
        int head = ((b[0] & 255) << 8) | (b[1] & 255);
        counts.merge(head, 1, (a, b2) -> a + b2);
        boolean interesting = head == HEAD_IFC1 || head == HEAD_HUD || head == HEAD_SPEED;
        if (!interesting && !logAll) return;
        if (!interesting && !adaptiveChanged(head, b)) return;   // сниффинг: только «редкие» изменения
        byte[] prev = last.get(head);
        if (interesting && prev != null && java.util.Arrays.equals(prev, b)) return;
        last.put(head, b.clone());
        if (head == HEAD_SPEED) {
            if (bits(b, 37, 1) == 1) speedKmh = bits(b, 40, 13) * 0.05625f;
            return;   // скорость в лог не пишем (меняется постоянно)
        }
        String hex = hex(b);
        if (head == HEAD_IFC1) {
            ifc1 = String.format(Locale.US,
                    "TSR лимит=%d ед=%d тип=%d сост=%d вкл=%d предупр=%d  SLCAhead=%d ISD=%d аудио=%d круиз=%d lks=%d",
                    bits(b, 35, 5), bits(b, 40, 2), bits(b, 12, 2), bits(b, 42, 3),
                    bits(b, 49, 1), bits(b, 51, 1), bits(b, 0, 4), bits(b, 8, 4), bits(b, 20, 1), bits(b, 14, 2), bits(b, 24, 3));
            log("931 " + ifc1 + "  raw=" + hex);
        } else if (head == HEAD_HUD) {
            hud = String.format(Locale.US,
                    "HUD выкл=%d яркость=%d высота=%d угол=%d NAV=%d TSR-показ=%d Cruise-показ=%d режим=%d",
                    bits(b, 0, 2), bits(b, 2, 5), bits(b, 19, 5), bits(b, 8, 5), bits(b, 13, 2),
                    bits(b, 15, 1), bits(b, 7, 1), bits(b, 17, 2));
            log("996 " + hud + "  raw=" + hex);
        } else {
            log("head " + head + " raw=" + hex);
        }
    }

    // Адаптивный фильтр сниффинга: байты, которые меняются почти в каждом кадре (счётчики, контрольная
    // сумма, датчики), считаем «шумом»; пишем кадр, только когда изменился НЕшумовой байт.
    private final Map<Integer, int[]> chg = new java.util.concurrent.ConcurrentHashMap<>();     // [0]=кадров, [1..]=смен по байтам
    private final Map<Integer, byte[]> lastSeen = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer, byte[]> lastLogged = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean adaptiveChanged(int head, byte[] b) {
        int n = b.length;
        int[] c = chg.get(head);
        if (c == null || c.length != n + 1) { c = new int[n + 1]; chg.put(head, c); }
        byte[] ls = lastSeen.get(head);
        c[0]++;
        if (ls != null && ls.length == n) for (int i = 0; i < n; i++) if (ls[i] != b[i]) c[i + 1]++;
        lastSeen.put(head, b.clone());
        byte[] ll = lastLogged.get(head);
        if (ll == null || ll.length != n) { lastLogged.put(head, b.clone()); return true; }   // первый кадр head
        for (int i = 3; i < n; i++) {
            boolean noisy = c[0] >= 40 && c[i + 1] > 0.25 * c[0];
            if (!noisy && ll[i] != b[i]) { lastLogged.put(head, b.clone()); return true; }
        }
        return false;
    }

    private int markNo = 0;
    /** Метка «вижу знак на HUD/приборке» — для сопоставления с кадрами в логе. */
    public void mark(String text) { log("МЕТКА#" + (++markNo) + " " + text); }

    // ------------------------------------------------------------------ Ш1: показ TSR на HUD
    /** cmd 1519 = module 15 * 100 + index 19: HUDADASTSRDisReq (AcuIBImpl: бит 48, длина 2). */
    public String hudTsrDisplay(Context ctx, int on) {
        if (!init(ctx)) return initStatus;
        String r = invokeSet(15, 19, 2, on);
        log("Ш1: HUDADASTSRDisReq=" + on + " -> " + r);
        return r;
    }

    // ------------------------------------------------------------------ Ш2: запись лимита
    /** Единый кадр ACU_2_AB: [00 82 08] + 8 байт. Раскладка по Acu2ABImp: switch(12,2) type(32,2) unit(34,2) zone(36,3) limit(24,8). */
    public byte[] buildFrame(int sw, int zone, int type, int unit, int limit) {
        byte[] f = new byte[3 + 8];
        f[0] = (byte) ((ACU_2_AB >> 16) & 255);
        f[1] = (byte) ((ACU_2_AB >> 8) & 255);
        f[2] = (byte) (ACU_2_AB & 255);
        put(f, 12, 2, sw);
        put(f, 24, 8, limit);
        put(f, 32, 2, type);
        put(f, 34, 2, unit);
        put(f, 36, 3, zone);
        return f;
    }

    private static void put(byte[] f, int bit, int len, int v) {
        int idx = 3 + bit / 8, off = bit % 8;
        f[idx] |= (byte) (((1 << len) - 1) & v) << off;
    }

    /** Один единый кадр. */
    public String sendUnified(Context ctx, int sw) {
        if (!init(ctx)) return initStatus;
        byte[] f = buildFrame(sw, zone, type, unit, limit);
        String r;
        try {
            Object res = mSendRaw.invoke(proxy, (Object) f);
            r = String.valueOf(res);
        } catch (Throwable t) { r = "ОШИБКА " + (t.getCause() != null ? t.getCause() : t); }
        log("Ш2: единый кадр " + hex(f) + " (sw=" + sw + " zone=" + zone + " type=" + type + " unit=" + unit
                + " limit=" + limit + ") -> " + r);
        return r;
    }

    /** Диагностический кадр с произвольными полями; label попадает в лог и нумерует тест. */
    private int testNo = 0;
    public String sendCustom(Context ctx, String label, int sw, int zone, int type, int unit, int limit) {
        if (!init(ctx)) return initStatus;
        byte[] f = buildFrame(sw, zone, type, unit, limit);
        String r;
        try { r = String.valueOf(mSendRaw.invoke(proxy, (Object) f)); }
        catch (Throwable th) { r = "ОШИБКА " + (th.getCause() != null ? th.getCause() : th); }
        log("ТЕСТ#" + (++testNo) + " [" + label + "] кадр " + hex(f) + " -> " + r);
        return r;
    }

    /** Единый кадр раз в 200 мс, durSec секунд (как делал бы живой ACU). Стоп: stopRepeat(). */
    public void sendUnifiedRepeat(Context ctx, int durSec) {
        if (!init(ctx)) return;
        if (repeating) { log("повтор уже идёт"); return; }
        new Thread(() -> {
            repeating = true;
            long end = SystemClock.elapsedRealtime() + durSec * 1000L;
            int n = 0;
            byte[] f = buildFrame(1, zone, type, unit, limit);
            log("Ш2: повтор " + durSec + " с, кадр " + hex(f));
            try {
                while (repeating && SystemClock.elapsedRealtime() < end) {
                    mSendRaw.invoke(proxy, (Object) f);
                    n++;
                    Thread.sleep(200);
                }
            } catch (Throwable t) { log("повтор ОШИБКА " + t); }
            repeating = false;
            log("Ш2: повтор окончен, кадров: " + n);
        }, "tsr-repeat").start();
    }

    public void stopRepeat() { repeating = false; }

    /** Старый способ NavTBox: 5 раздельных NoCache-кадров через setCanData (для A/B сравнения). */
    public String sendLegacyFive(Context ctx) {
        if (!init(ctx)) return initStatus;
        StringBuilder r = new StringBuilder();
        r.append(invokeSet(5, 31, 2, 1)).append(' ');
        r.append(invokeSet(5, 13, 3, zone)).append(' ');
        r.append(invokeSet(5, 11, 2, type)).append(' ');
        r.append(invokeSet(5, 12, 2, unit)).append(' ');
        r.append(invokeSet(5, 10, 8, limit));
        log("Ш2-старый: 5 кадров setCanData limit=" + limit + " -> " + r);
        return r.toString();
    }

    /** Только поле лимита через setCanData (cmd 510), длина 8. */
    public String sendLimitOnly(Context ctx) {
        if (!init(ctx)) return initStatus;
        String r = invokeSet(5, 10, 8, limit);
        log("Ш2-лимит: setCanData(5,10,8," + limit + ") -> " + r);
        return r;
    }

    private String invokeSet(int module, int index, int len, int what) {
        try { return String.valueOf(mSetCanData.invoke(proxy, module, index, len, what)); }
        catch (Throwable t) { return "ОШИБКА " + (t.getCause() != null ? t.getCause() : t); }
    }

    // ------------------------------------------------------------------ утилиты
    public String summary() {
        return "CAN: " + initStatus + "\nслушаю: " + listening + "  кадров: " + rxFrames
                + "  скорость: " + (speedKmh < 0 ? "—" : String.format(Locale.US, "%.1f", speedKmh)) + " км/ч\n"
                + ifc1 + "\n" + hud + "\nполя: limit=" + limit + " type=" + type + " unit=" + unit + " zone=" + zone
                + "\nhead -> кадров: " + counts + "\nлог: " + logPath();
    }

    public String logPath() {
        return app == null ? "—" : new File(logDir(), "tsr_log.txt").getAbsolutePath();
    }

    private File logDir() {
        File d = app.getExternalFilesDir(null);
        return d != null ? d : app.getFilesDir();
    }

    private synchronized void log(String s) {
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + s;
        Log.i(TAG, s);
        synchronized (tail) { tail.addLast(line); while (tail.size() > 60) tail.removeFirst(); }
        try {
            if (app != null && fileBytes < 4_000_000) {
                if (fw == null) fw = new FileWriter(new File(logDir(), "tsr_log.txt"), true);
                fw.write(line + "\n"); fw.flush(); fileBytes += line.length() + 1;
            }
        } catch (Throwable ignore) {}
        if (onUpdate != null) ui.post(onUpdate);
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 255));
        return sb.toString();
    }

    // порт DataUtils.getLSB_BCAN_MatrixIntByBit (как в NavTBox CanBridge), смещение полезной нагрузки = 3
    private static int bits(byte[] bytes, int startBit, int len) {
        return lsb(bytes, 3, startBit / 8, startBit, len);
    }

    private static int sb(byte b, int start, int len) { return ((b & 255) >> start) & ((1 << len) - 1); }

    private static int lsb(byte[] bytes, int off, int startByteIndex, int startBit, int len) {
        int i2 = startByteIndex + off;
        int bit2 = startBit + off * 8;
        int lastLen = ((i2 + 1) * 8) - bit2 - len;
        if (i2 >= bytes.length) return -1;
        if (lastLen > 0) return sb(bytes[i2], bit2 - i2 * 8, len);
        int firstStart = bit2 - i2 * 8;
        int firstLen = 8 - firstStart;
        int value = sb(bytes[i2], firstStart, firstLen);
        int mid = Math.abs(lastLen / 8);
        int lastBits = Math.abs(lastLen % 8);
        for (int i = 0; i < mid; i++) {
            int mi = (i2 - i) - 1;
            if (mi < 0 || mi >= bytes.length) return -1;
            value |= (bytes[mi] & 255) << ((((mid - 1) - i) * 8) + firstLen);
        }
        if (lastBits > 0) {
            int li = (i2 - mid) - 1;
            if (li < 0 || li >= bytes.length) return -1;
            value |= sb(bytes[li], 0, lastBits) << (mid * 8 + firstLen);
        }
        return value;
    }
}
