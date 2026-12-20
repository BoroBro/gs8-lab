package com.gs8.lab;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Автологирование для расследования «камера заднего вида не показывает картинку».
 * ТОЛЬКО ЧТЕНИЕ: ничего не пишет в систему, CAN, настройки и не трогает камеру.
 *
 * Что делает:
 *  1) держит кольцевой logcat (все буферы) в файлах camlog/ring.log* (ротация средствами logcat);
 *  2) следит (раз в 500 мс) за признаками заднего хода/камеры: Settings.System car_back_state и
 *     zh_avm_display_state, свойства sys.mcuserver.backcar и runtime.backcar.status;
 *  3) при любом изменении сохраняет снимок состояния в camlog/snap_*.txt (сразу, через 4 с и через 12 с),
 *     а также раз в 20 минут лёгкий «базовый» снимок: сравнение плохого случая с хорошим.
 *
 * Чтобы видеть чужие логи и dumpsys, разово (без root) выдать с ПК:
 *   adb shell pm grant com.gs8.lab android.permission.READ_LOGS
 *   adb shell pm grant com.gs8.lab android.permission.DUMP
 * и перезапустить лабу (force-stop). Без этих прав снимки всё равно пишутся, но беднее.
 */
public class CamLogService extends Service {
    static final String TAG = "GS8CamLog";
    static final String PREFS = "camlog";
    static final String PREF_ENABLED = "enabled";
    static final String CHANNEL = "camlog";
    static final String ACTION_MARK = "com.gs8.lab.CAM_MARK";
    static final String EXTRA_OK = "ok";
    private static final int MAX_FAIL_COPIES = 3;
    private static final int MAX_SNAPS = 60;
    private static final String[] NOISE = {
            "BaseCanManager", "CanModeHandler", "CanControlManager", "lo.CanControlManager", "RunForbidVideoHelper"
    };

    private HandlerThread mThread;
    private Handler mH;
    private File mDir;
    private Process mLogcat;
    private String mLast = null;
    private boolean mFirst = true;
    private volatile boolean mStopping = false;
    private int mLogcatRestarts = 0;

    // ---------------------------------------------------------------- публичное
    static File dir(Context c) {
        File base = c.getExternalFilesDir(null);
        if (base == null) base = c.getFilesDir();
        File d = new File(base, "camlog");
        d.mkdirs();
        return d;
    }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, on).apply();
    }

    static boolean isEnabled(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_ENABLED, false);
    }

    static void startIt(Context c) {
        Intent i = new Intent(c, CamLogService.class);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception e) {
            Log.w(TAG, "start: " + e);
        }
    }

    static void stopIt(Context c) {
        c.stopService(new Intent(c, CamLogService.class));
    }

    /** Короткий статус для UI. */
    static String status(Context c) {
        boolean logs = c.checkSelfPermission("android.permission.READ_LOGS") == PackageManager.PERMISSION_GRANTED;
        boolean dump = c.checkSelfPermission("android.permission.DUMP") == PackageManager.PERMISSION_GRANTED;
        File d = dir(c);
        File[] fs = d.listFiles();
        int snaps = 0; long bytes = 0;
        if (fs != null) for (File f : fs) { bytes += f.length(); if (f.getName().startsWith("snap_")) snaps++; }
        return "камера-лог: " + (isEnabled(c) ? "ВКЛ" : "выкл")
                + "\nREAD_LOGS: " + (logs ? "есть" : "НЕТ (виден только свой лог)")
                + "\nDUMP: " + (dump ? "есть" : "НЕТ (dumpsys не снимется)")
                + "\nснимков: " + snaps + ", всего " + (bytes / 1024) + " КБ"
                + "\nпапка: " + d.getAbsolutePath();
    }

    // ---------------------------------------------------------------- жизненный цикл
    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        mDir = dir(this);
        mThread = new HandlerThread("camlog");
        mThread.start();
        mH = new Handler(mThread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(41, buildNotification());
        if (intent != null && ACTION_MARK.equals(intent.getAction())) {
            final boolean ok = intent.getBooleanExtra(EXTRA_OK, false);
            if (mH != null && mPollStarted) {
                mH.post(() -> mark(ok));
                return START_STICKY;
            }
            // служба ещё не запущена: запускаем в обычном режиме, метка после старта
            mPendingMark = ok ? 1 : 2;
        }
        mStopping = false;
        mH.removeCallbacksAndMessages(null);
        mH.post(() -> {
            killOldLogcat();
            startLogcat();
            snapshot("start", true);
            mPollStarted = true;
            if (mPendingMark != 0) { mark(mPendingMark == 1); mPendingMark = 0; }
            mH.postDelayed(mPoll, 500);
            mH.postDelayed(mPeriodic, 20 * 60 * 1000L);
        });
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        mStopping = true;
        if (mH != null) mH.removeCallbacksAndMessages(null);
        if (mLogcat != null) { try { mLogcat.destroy(); } catch (Exception ignore) {} }
        killOldLogcat();
        if (mThread != null) mThread.quitSafely();
        super.onDestroy();
    }

    private boolean mPollStarted;
    private int mPendingMark;

    /** Метка от Alex: камера показала картинку (ok) или нет. НЕТ: копия кольца logcat + полный снимок. */
    private void mark(boolean ok) {
        String lbl = ok ? "КАМЕРА ЕСТЬ" : "КАМЕРА НЕТ";
        writeEvent("МЕТКА: " + lbl + " | " + signals());
        snapshot(ok ? "markOK" : "markFAIL", true);
        if (!ok) {
            mH.postDelayed(() -> snapshot("markFAIL+10s", true), 10000);
            try {
                File d = new File(mDir, "fail_" + ts("yyyyMMdd_HHmmss"));
                d.mkdirs();
                sh("cp " + mDir.getAbsolutePath() + "/ring.log* " + d.getAbsolutePath() + "/", 60);
                File[] fs = mDir.listFiles((x, n) -> n.startsWith("fail_"));
                if (fs != null && fs.length > MAX_FAIL_COPIES) {
                    Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
                    for (int i = 0; i < fs.length - MAX_FAIL_COPIES; i++) {
                        sh("rm -r " + fs[i].getAbsolutePath(), 30);
                    }
                }
            } catch (Exception e) { Log.w(TAG, "fail copy: " + e); }
        }
    }

    static void sendMark(Context c, boolean ok) {
        Intent i = new Intent(c, CamLogService.class).setAction(ACTION_MARK).putExtra(EXTRA_OK, ok);
        if (android.os.Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Лог камеры", NotificationManager.IMPORTANCE_MIN));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent pOk = PendingIntent.getService(this, 1,
                new Intent(this, CamLogService.class).setAction(ACTION_MARK).putExtra(EXTRA_OK, true), PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent pNo = PendingIntent.getService(this, 2,
                new Intent(this, CamLogService.class).setAction(ACTION_MARK).putExtra(EXTRA_OK, false), PendingIntent.FLAG_UPDATE_CURRENT);
        return b.setContentTitle("GS8 Lab: лог камеры (только чтение)")
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_camera, "Камера ЕСТЬ", pOk).build())
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_delete, "Камеры НЕТ", pNo).build())
                .setSmallIcon(android.R.drawable.ic_menu_camera).build();
    }

    // ---------------------------------------------------------------- кольцевой logcat
    private File pidFile() { return new File(mDir, "logcat.pid"); }

    /** Если прошлый процесс лаборатории был убит, его logcat мог остаться: гасим только по pid-файлу и проверке cmdline. */
    private void killOldLogcat() {
        try {
            File pf = pidFile();
            if (!pf.exists()) return;
            String pid = readAll(pf).trim();
            if (pid.matches("\\d+")) {
                String cmd = readAll(new File("/proc/" + pid + "/cmdline"));
                if (cmd.contains("logcat")) sh("kill " + pid, 3);
            }
            pf.delete();
        } catch (Exception e) {
            Log.w(TAG, "killOld: " + e);
        }
    }

    private void startLogcat() {
        if (mStopping) return;
        try {
            StringBuilder spec = new StringBuilder("*:V");
            for (String t : NOISE) spec.append(' ').append(t).append(":S");
            String ring = new File(mDir, "ring.log").getAbsolutePath();
            String cmd = "echo $$ > " + pidFile().getAbsolutePath()
                    + "; exec logcat -b all -v threadtime -f " + ring + " -r 16384 -n 12 " + spec;
            mLogcat = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            final Process p = mLogcat;
            new Thread(() -> {
                try { p.waitFor(); } catch (InterruptedException ignore) {}
                if (!mStopping && mH != null) {
                    mLogcatRestarts++;
                    long delay = Math.min(60000, 3000L * mLogcatRestarts);
                    Log.w(TAG, "logcat exited, restart in " + delay);
                    mH.postDelayed(this::startLogcat, delay);
                }
            }, "camlog-wait").start();
        } catch (Exception e) {
            Log.w(TAG, "startLogcat: " + e);
        }
    }

    // ---------------------------------------------------------------- опрос признаков
    private final Runnable mPoll = new Runnable() {
        @Override public void run() {
            if (mStopping) return;
            try {
                String cur = signals();
                if (mLast == null) {
                    mLast = cur;
                } else if (!cur.equals(mLast)) {
                    final String reason = "change";
                    final String was = mLast;
                    mLast = cur;
                    writeEvent("ИЗМЕНЕНИЕ: " + was + "  ->  " + cur);
                    snapshot(reason, true);
                    mH.postDelayed(() -> snapshot("change+4s", true), 4000);
                    mH.postDelayed(() -> snapshot("change+12s", true), 12000);
                }
            } catch (Exception e) {
                Log.w(TAG, "poll: " + e);
            }
            mH.postDelayed(this, 500);
        }
    };

    private final Runnable mPeriodic = new Runnable() {
        @Override public void run() {
            if (mStopping) return;
            snapshot("periodic", false);
            mH.postDelayed(this, 20 * 60 * 1000L);
        }
    };

    private String signals() {
        return "car_back_state=" + sysInt("car_back_state")
                + " zh_avm_display_state=" + sysInt("zh_avm_display_state")
                + " sys.mcuserver.backcar=" + prop("sys.mcuserver.backcar")
                + " runtime.backcar.status=" + prop("runtime.backcar.status");
    }

    private int sysInt(String k) {
        try { return Settings.System.getInt(getContentResolver(), k, -1); } catch (Exception e) { return -2; }
    }

    private static String prop(String k) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            return (String) c.getMethod("get", String.class, String.class).invoke(null, k, "?");
        } catch (Throwable t) {
            return "?";
        }
    }

    // ---------------------------------------------------------------- снимки
    private static String ts(String fmt) { return new SimpleDateFormat(fmt, Locale.US).format(new Date()); }

    private void writeEvent(String line) {
        try (FileWriter w = new FileWriter(new File(mDir, "events.txt"), true)) {
            w.write(ts("yyyy-MM-dd HH:mm:ss.SSS") + " " + line + "\n");
        } catch (Exception e) {
            Log.w(TAG, "event: " + e);
        }
    }

    /** full=true: с dumpsys и хвостом logcat; false: лёгкий базовый снимок. */
    private void snapshot(String reason, boolean full) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("== ").append(ts("yyyy-MM-dd HH:mm:ss.SSS")).append("  причина: ").append(reason).append('\n');
            sb.append("сигналы: ").append(signals()).append('\n');
            sb.append("\n--- свойства\n").append(sh("getprop | grep -i -E 'avm|backcar|arm2|video|suspend|boot_completed|mcuserver'", 6));
            sb.append("\n--- память/нагрузка/температура\n").append(sh(
                    "head -n 5 /proc/meminfo; cat /proc/loadavg; for z in /sys/class/thermal/thermal_zone*; do echo $z $(cat $z/type) $(cat $z/temp); done", 6));
            sb.append("\n--- процессы\n").append(sh(
                    "ps -A | grep -i -E 'avm|backcar|atc|mcu|surfaceflinger|mediaserver|cameraserver|zhonghong|autochips|gs8' ", 8));
            sb.append("\n--- Settings.System (авто/экран)\n").append(sh(
                    "settings list system | grep -i -E 'back|avm|acc_state|power_state|ill'", 8));
            // Проекция Android Auto от бокса (Headunit Revived): гипотеза о конфликте с камерой за экранный слой/декодер
            sb.append("\n--- Android Auto (HUR)\n").append(sh(
                    "ps -A | grep -i headunit; dumpsys window windows | grep -i -E 'Window\\{.*(AapProjection|headunitrevived)'", 10));
            if (full) {
                sb.append("\n--- верхнее окно/активность\n").append(sh(
                        "dumpsys activity activities | grep -E 'mResumedActivity|mFocusedActivity|SurroundView|avmplayer'; "
                                + "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", 15));
                sb.append("\n--- слои SurfaceFlinger\n").append(sh("dumpsys SurfaceFlinger --list", 10));
                sb.append("\n--- сервис avmplayer\n").append(sh("dumpsys activity services com.autochips.avmplayer | head -n 30", 10));
                sb.append("\n--- хвост logcat (последние 400 строк, без шума CAN)\n").append(sh(logcatTail(), 15));
            }
            File f = new File(mDir, "snap_" + ts("yyyyMMdd_HHmmss") + "_" + reason.replaceAll("[^A-Za-z0-9+_-]", "") + ".txt");
            try (FileWriter w = new FileWriter(f)) { w.write(sb.toString()); }
            prune();
        } catch (Exception e) {
            Log.w(TAG, "snapshot: " + e);
        }
    }

    private String logcatTail() {
        StringBuilder spec = new StringBuilder("*:V");
        for (String t : NOISE) spec.append(' ').append(t).append(":S");
        return "logcat -b all -d -t 400 -v threadtime " + spec;
    }

    private void prune() {
        File[] fs = mDir.listFiles((d, n) -> n.startsWith("snap_") && !n.contains("_mark"));
        if (fs == null || fs.length <= MAX_SNAPS) return;
        Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
        for (int i = 0; i < fs.length - MAX_SNAPS; i++) fs[i].delete();
    }

    // ---------------------------------------------------------------- вспомогательное
    private static String readAll(File f) throws Exception {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f)))) {
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = r.readLine()) != null) sb.append(l).append('\n');
            return sb.toString();
        }
    }

    /** Выполнить shell-команду (только чтение), вернуть вывод; по таймауту убить. */
    static String sh(String cmd, int timeoutSec) {
        try {
            final Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            final StringBuilder sb = new StringBuilder();
            Thread rd = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String l;
                    while ((l = r.readLine()) != null) { if (sb.length() < 300000) sb.append(l).append('\n'); }
                } catch (Exception ignore) {}
            });
            rd.start();
            rd.join(timeoutSec * 1000L);
            if (rd.isAlive()) { p.destroy(); sb.append("[таймаут]\n"); }
            return sb.toString();
        } catch (Exception e) {
            return "[ошибка: " + e + "]\n";
        }
    }
}
