package com.gs8.lab;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import com.zhonghong.navi_client.INaviStateCallback;
import com.zhonghong.navi_client.INaviStateInterface;

import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Сниффер штатного навигационного тракта ГУ — ТОЛЬКО ЧТЕНИЕ.
 *
 * Тракт, восстановленный по дампу прошивки (V3.1-20230925):
 *
 *   «Карта» (automotive_roctec, com.kartatech.kartaauto.roctec.gac60ui)
 *        │  NDrive AIDL com.ndrive.common.services.aidl.INaviInterface
 *        │  (ZHLauncher NaviManager вызывает setWidgetStateControl(provider))
 *        ▼
 *   ZHLauncher  com.zhonghong.cardbar.service.NaviStateService
 *        │  реализует INaviStateProvider, веерно рассылает через RemoteCallbackList
 *        │  AIDL com.zhonghong.navi_client.INaviStateInterface
 *        │  exported=true, permission ОТСУТСТВУЕТ  ← сюда подключаемся мы
 *        ▼
 *   MeterController MapProcessor → MapBus → MeterCanBus → CanProxy → CAN
 *        ▼
 *   приборка + AR-HUD
 *
 * Мы встаём ещё одним подписчиком в RemoteCallbackList. Это не отнимает данные
 * у MeterController (веер, а не единственный слушатель) и ничего не пишет в шину.
 */
public class NaviSniffer {

    public static final String TAG = "GS8Sniff";

    private static final String LAUNCHER_PKG = "com.zhonghong.launcher";
    private static final String NAVI_ACTION   = "com.zhonghong.navi_client_action";

    private static final String HUR_NAV_ACTION = "com.andrerinas.headunitrevived.NAVIGATION_UPDATE";
    private static final String AUTONAVI_ACTION = "AUTONAVI_STANDARD_BROADCAST_SEND";

    /** Команды NaviStateService.onStartCommand — ЗАПИСЬ, вызываются только по кнопке. */
    public static final int CMD_OPEN_NAVIGATION  = 10044;
    public static final int CMD_CLOSE_NAVIGATION = 10045;
    public static final int CMD_STOP_NAVIGATION  = 10046;
    public static final int CMD_GO_HOME          = 10047;
    public static final int CMD_FIND_GAS_STATION = 10048;

    /** instruction → код иконки TBT на CAN. Снято из MeterController MapIcon;
     *  подтверждено по байткоду: MapProcessor$1 вызывает getTBTValue(getInstruction()).
     *  В JSON есть ещё поле direction ("LEFT"/"RIGHT") — это грубая сторона, НЕ ключ таблицы. */
    private static final Map<String, Integer> TBT = new HashMap<>();
    static {
        TBT.put("GoLeft", 7);                   TBT.put("GoRight", 3);
        TBT.put("GoSoftLeft", 6);               TBT.put("GoSoftRight", 4);
        TBT.put("GoSharpLeft", 8);              TBT.put("GoSharpRight", 2);
        TBT.put("GoBackLeft", 9);               TBT.put("GoBackRight", 1);
        TBT.put("GoBackWhenPossibleLeft", 9);   TBT.put("GoBackWhenPossibleRight", 1);
        TBT.put("GoAhead", 5);                  TBT.put("GoAheadOnto", 5);
        TBT.put("KeepAhead", 5);                TBT.put("KeepAheadOnto", 5);
        TBT.put("GoBifurcationLeft", 12);       TBT.put("GoBifurcationRight", 11);
        TBT.put("Destination", 30);             TBT.put("ExitFerry", 26);
        TBT.put("GoRRoundaboutRight", 19);      TBT.put("GoRRoundaboutAhead", 21);
        TBT.put("GoRRoundaboutLeft", 23);       TBT.put("GoBackRRoundabout", 25);
        TBT.put("GoLRoundaboutLeft", 132);      TBT.put("GoLRoundaboutAhead", 133);
        TBT.put("GoLRoundaboutRight", 134);     TBT.put("GoBackLRoundabout", 135);
        TBT.put("EnterRRoundabout", 99);        TBT.put("EnterLRoundabout", 120);
    }

    private static NaviSniffer sInst;
    public static synchronized NaviSniffer get() {
        if (sInst == null) sInst = new NaviSniffer();
        return sInst;
    }

    public interface Listener { void onSniffUpdate(); }

    private Context mCtx;
    private Listener mListener;
    private INaviStateInterface mBinder;
    private boolean mBound = false;
    private boolean mRegistered = false;
    private PrintWriter mOut;
    private File mFile;

    private final SimpleDateFormat mTs =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    // живая сводка для экрана
    public String bindState = "не подключён";
    public String naviRunning = "—";
    public int evCount = 0, hurCount = 0, autonaviCount = 0;
    public String lastManeuver = "—";
    public String lastNextManeuver = "—";
    public String lastDestination = "—";
    public String lastLane = "—";
    public String lastSpeedSign = "—";
    public String lastCamera = "—";
    public String lastHur = "—";
    public String lastAutonavi = "—";
    public final ArrayDeque<String> tail = new ArrayDeque<>();

    // ------------------------------------------------------------ управление

    public void start(Context ctx, Listener l) {
        mListener = l;
        if (mBound) {                       // защита от повторного нажатия «старт»
            line("старт проигнорирован: сниффер уже подключён");
            push();
            return;
        }
        mCtx = ctx.getApplicationContext();
        openLog();
        line("---- старт сниффера, прошивка ГУ: " + android.os.Build.DISPLAY + " ----");

        Intent i = new Intent(NAVI_ACTION).setPackage(LAUNCHER_PKG);
        try {
            mBound = mCtx.bindService(i, mConn, Context.BIND_AUTO_CREATE);
            bindState = mBound ? "bindService принят, ждём onServiceConnected" : "bindService ОТКАЗ";
            line("bindService(" + LAUNCHER_PKG + " / " + NAVI_ACTION + ") -> " + mBound);
        } catch (Exception e) {
            bindState = "исключение: " + e;
            line("bindService EXC " + e);
        }

        try {
            mCtx.registerReceiver(mHurRx, new IntentFilter(HUR_NAV_ACTION));
            mCtx.registerReceiver(mAutoNaviRx, new IntentFilter(AUTONAVI_ACTION));
            line("приёмники HUR + AUTONAVI зарегистрированы");
        } catch (Exception e) {
            line("registerReceiver EXC " + e);
        }
        push();
    }

    public void stop() {
        if (mCtx == null) return;
        if (mRegistered && mBinder != null) {
            try { mBinder.unregisterNaviStateCallback(mCb); } catch (Exception ignore) {}
        }
        mRegistered = false;
        if (mBound) { try { mCtx.unbindService(mConn); } catch (Exception ignore) {} }
        mBound = false;
        mBinder = null;
        bindState = "остановлен";
        try { mCtx.unregisterReceiver(mHurRx); } catch (Exception ignore) {}
        try { mCtx.unregisterReceiver(mAutoNaviRx); } catch (Exception ignore) {}
        line("---- стоп сниффера ----");
        closeLog();
        push();
    }

    public boolean isActive() { return mBound; }
    public String logPath() { return mFile == null ? "—" : mFile.getAbsolutePath(); }

    /** ЗАПИСЬ: просит ZHLauncher выполнить команду навигации. Только по кнопке. */
    public void sendCmd(int cmd) {
        if (mCtx == null) return;
        Intent i = new Intent(NAVI_ACTION).setPackage(LAUNCHER_PKG).putExtra("cmd", cmd);
        try { mCtx.startService(i); line("ЗАПИСЬ: startService cmd=" + cmd); }
        catch (Exception e) { line("startService cmd=" + cmd + " EXC " + e); }
        push();
    }

    public void pollRunning() {
        if (mBinder == null) { naviRunning = "—"; return; }
        try { naviRunning = String.valueOf(mBinder.isNavigationRunning()); }
        catch (RemoteException e) { naviRunning = "RemoteException"; }
    }

    // ------------------------------------------------------------ соединение

    private final ServiceConnection mConn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            mBinder = INaviStateInterface.Stub.asInterface(b);
            line("onServiceConnected: " + n + " binder=" + b);
            try {
                mBinder.registerNaviStateCallback(mCb);
                mRegistered = true;
                bindState = "подключён, подписка активна";
                line("registerNaviStateCallback OK");
            } catch (Exception e) {
                bindState = "подключён, подписка НЕ удалась: " + e;
                line("registerNaviStateCallback EXC " + e);
            }
            pollRunning();
            push();
        }
        @Override public void onServiceDisconnected(ComponentName n) {
            mBinder = null; mRegistered = false;
            bindState = "соединение потеряно";
            line("onServiceDisconnected");
            push();
        }
    };

    // ------------------------------------------------------------ колбэки

    private final INaviStateCallback.Stub mCb = new INaviStateCallback.Stub() {

        @Override public void onCurrentManeuverCallback(String json) {
            evCount++; lastManeuver = maneuver("CUR", json); push();
        }
        @Override public void onNextManeuverCallback(String json) {
            evCount++; lastNextManeuver = maneuver("NEXT", json); push();
        }
        @Override public void onDestinationInfoCallback(String json) {
            evCount++;
            String s = json;
            try {
                JSONObject o = new JSONObject(json);
                s = o.optString("destination_name") + " | ост. " +
                    o.optString("distance_to_destination") + " | " +
                    o.optString("remaining_time") + " | приб. " +
                    o.optString("arrival_time");
            } catch (Exception ignore) {}
            lastDestination = s;
            line("DEST  " + s + "   raw=" + json);
            push();
        }
        @Override public void onNextLaneInfoCallback(String json) {
            evCount++; lastLane = json; line("LANE  " + json); push();
        }
        @Override public void onNextSpeedCameraCallback(String json) {
            evCount++; lastCamera = json; line("CAM   " + json); push();
        }
        @Override public void onNextSpeedSignCallback(int v) {
            evCount++; lastSpeedSign = String.valueOf(v); line("SIGN  " + v); push();
        }
        @Override public void onNearbySchoolCallback(String json) {
            evCount++; line("SCHOOL " + json); push();
        }
        @Override public void onMapScreenVisibilityChanged(boolean vis) {
            evCount++; line("MAPVIS " + vis); push();
        }
    };

    private String maneuver(String tag, String json) {
        String s = json;
        try {
            JSONObject o = new JSONObject(json);
            String instr = o.optString("instruction");
            String dir   = o.optString("direction");
            Integer tbt  = TBT.get(instr);
            s = instr + " (TBT=" + (tbt == null ? "НЕТ В ТАБЛИЦЕ" : tbt) + ")"
              + " через " + String.format(Locale.US, "%.0f", o.optDouble("distance_to_instruction", -1)) + " м"
              + " | " + o.optString("street_name")
              + " | сторона " + dir
              + (o.optBoolean("show_exit_number") ? " | выход " + o.optInt("exit_number") : "")
              + (o.optBoolean("is_destination") ? " | ЦЕЛЬ" : "")
              + (o.optBoolean("is_checkpoint") ? " | точка маршрута" : "");
        } catch (Exception ignore) {}
        line(tag + "   " + s + "   raw=" + json);
        return s;
    }

    // ------------------------------------------------------------ броадкасты

    private final BroadcastReceiver mHurRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            hurCount++;
            lastHur = dumpExtras(i);
            line("HUR   " + lastHur);
            push();
        }
    };

    private final BroadcastReceiver mAutoNaviRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            autonaviCount++;
            lastAutonavi = dumpExtras(i);
            line("ANAVI " + lastAutonavi);
            push();
        }
    };

    private String dumpExtras(Intent i) {
        Bundle b = i.getExtras();
        if (b == null) return "(без extras)";
        StringBuilder sb = new StringBuilder();
        for (String k : b.keySet()) {
            Object v = b.get(k);
            if (sb.length() > 0) sb.append(", ");
            sb.append(k).append('=').append(v);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ журнал

    private void openLog() {
        if (mOut != null) return;
        try {
            File dir = mCtx.getExternalFilesDir(null);
            if (dir != null && !dir.exists()) dir.mkdirs();
            String name = "navisniff-" +
                new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".log";
            mFile = new File(dir, name);
            mOut = new PrintWriter(new FileWriter(mFile, true), true);
        } catch (Exception e) {
            Log.w(TAG, "лог не открылся: " + e);
        }
    }

    private void closeLog() {
        if (mOut != null) { try { mOut.flush(); mOut.close(); } catch (Exception ignore) {} mOut = null; }
    }

    private void line(String s) {
        String l = mTs.format(new Date()) + "  " + s;
        Log.i(TAG, l);
        if (mOut != null) mOut.println(l);
        synchronized (tail) {
            tail.addLast(l);
            while (tail.size() > 40) tail.removeFirst();
        }
    }

    /** Повторяет весь файл журнала в logcat — чтобы снять его через adb logcat. */
    public void dumpToLogcat() {
        Log.i(TAG, "==== DUMP BEGIN " + logPath() + " ====");
        try {
            if (mOut != null) mOut.flush();
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(mFile));
            String s;
            while ((s = r.readLine()) != null) Log.i(TAG, s);
            r.close();
        } catch (Exception e) {
            Log.w(TAG, "dump EXC " + e);
        }
        Log.i(TAG, "==== DUMP END ====");
    }

    private void push() { if (mListener != null) mListener.onSniffUpdate(); }
}
