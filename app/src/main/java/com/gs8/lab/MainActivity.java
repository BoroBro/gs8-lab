package com.gs8.lab;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

public class MainActivity extends Activity implements NaviSniffer.Listener {

    private static final String TAG = "GS8Lab";
    private static final String HUR_PKG = "com.andrerinas.headunitrevived";
    private static final String HUR_LOCATION_ACTION = "com.andrerinas.headunitrevived.LOCATION_UPDATE";
    private static final String HUR_QUERY_ACTION = "com.andrerinas.openheadunit.ACTION_QUERY_STATE";
    // LocationManager.KEY_LOCATION_CHANGED == "location" — ровно тот ключ, который читает HUR
    private static final int REQ_PERM = 10;

    private LocationManager mLm;
    private TextView mStatus;
    private CheckBox mAutoFeed;
    private final Handler mUi = new Handler(Looper.getMainLooper());

    private boolean mRunning = false;
    private long mStartMs = 0;
    private long mTtffMs = -1;
    private Location mLastFix;
    private String mSatSummary = "спутники: —";
    private int mFeedCount = 0;
    private String mAa = "—";   // состояние AA (HUR) по QUERY_STATE
    private final Runnable mAaPoll = new Runnable() { public void run() { queryAa(); NaviSniffer.get().pollRunning(); mUi.postDelayed(this, 3000); } };
    private boolean mMockOn = false;
    private String mHudResult = "";
    private String mAudioResult = "";
    private double mMockLat = 55.7900, mMockLon = 37.7700;  // старт: Измайлово (можно от реального фикса)
    private float mMockBearing = 0f;    // 0 = на север
    private float mMockSpeed = 8.3f;    // м/с (~30 км/ч)
    private final Runnable mMockTick = new Runnable() { public void run() { pushMock(); mUi.postDelayed(this, 1000); } };

    // ------------------------------------------------------------------ UI
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        mLm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(20, 20, 20, 20);

        TextView title = new TextView(this);
        title.setText("GS8 Lab — GNSS + сниффер + TSR + лог камеры (v0.20)");
        title.setTextSize(18);
        root.addView(title);

        // Две колонки: слева кнопки (прокрутка), справа лог — всё видно сразу
        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(cols, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        ScrollView topScroll = new ScrollView(this);
        LinearLayout groups = new LinearLayout(this);
        groups.setOrientation(LinearLayout.VERTICAL);
        topScroll.addView(groups);
        cols.addView(topScroll, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 4f));

        // Метки сверху, всегда на виду: нажать, когда на HUD/приборке виден знак
        addBtn(groups, "МЕТКА: вижу ЗНАК лимита на HUD/приборке", v -> { TsrLab.get().mark("знак виден"); render(); });
        addBtn(groups, "МЕТКА: знак пропал", v -> { TsrLab.get().mark("знак пропал"); render(); });
        addBtn(groups, "Поездка: старт лога CAN (все head, шумовые байты отфильтрованы)", v -> {
            TsrLab.get().logAll = true; TsrLab.get().startListening(this); render(); });

        // --- Группа: GNSS ---
        LinearLayout gGnss = addSection(groups, "GNSS / фикс / mock", true);
        addBtn(gGnss, "Старт GNSS", v -> start());
        addBtn(gGnss, "Стоп", v -> stop());
        addBtn(gGnss, "Отправить фикс в HUR", v -> feedToHur());
        mAutoFeed = new CheckBox(this);
        mAutoFeed.setText("Авто-отправка каждого фикса в HUR");
        gGnss.addView(mAutoFeed);
        addBtn(gGnss, "Настройки локации", v ->
                startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)));
        addBtn(gGnss, "Фикт. GPS (mock): старт/стоп", v -> toggleMock());
        addBtn(gGnss, "Настройки разработчика", v -> {
            try { startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)); }
            catch (Exception e) { toast("Откройте Настройки → Для разработчиков вручную"); }
        });

        // --- Группа: сниффер ---
        LinearLayout gSniff = addSection(groups, "Сниффер штатной навигации (чтение)", true);
        addBtn(gSniff, "Сниффер: старт", v -> {
            NaviSniffer.get().start(this, this);
            toast("журнал: " + NaviSniffer.get().logPath());
        });
        addBtn(gSniff, "Сниффер: стоп", v -> NaviSniffer.get().stop());
        addBtn(gSniff, "Журнал → logcat (тег GS8Sniff)", v -> {
            NaviSniffer.get().dumpToLogcat();
            toast("вылито в logcat, тег GS8Sniff");
        });
        addBtn(gSniff, "Запустить штатную «Карту» (запись)", v ->
                NaviSniffer.get().sendCmd(NaviSniffer.CMD_OPEN_NAVIGATION));
        addBtn(gSniff, "Остановить ведение (запись)", v ->
                NaviSniffer.get().sendCmd(NaviSniffer.CMD_STOP_NAVIGATION));

        // --- Группа: тест вывода на HUD ---
        LinearLayout gHud = addSection(groups, "ТЕСТ вывода на HUD/приборку (эксперимент)", true);
        addBtn(gHud, "Одиночный кадр: стрелка «прямо» (0x33E)", v -> {
            mHudResult = HudInjectTest.sendTbtIcon(this, 5);
            toast("готово, см. отчёт внизу");
            render();
        });
        addBtn(gHud, "Демо манёвра 15с (статус+иконка+дистанция)", v -> {
            HudInjectTest.runManeuverDemo(this, 15, () -> { mHudResult = HudInjectTest.demoStatus; render(); });
            toast("демо запущено");
        });
        addBtn(gHud, "Стоп демо", v -> HudInjectTest.stopDemo());

        // --- ОПЫТ: плеер на приборке (0x351 источник/время, 0x38F текст). Только на стоянке, см. docs/icm-media.md ---
        LinearLayout gIcm = addSection(groups, "ОПЫТ: плеер на приборке (только на стоянке)", true);
        final Button[] armBtn = new Button[1];
        addBtn(gIcm, "Предохранитель «Я на стоянке»: ВЫКЛ (нажать — включить)", v -> {
            IcmMediaLab.armed = !IcmMediaLab.armed;
            ((Button) v).setText("Предохранитель «Я на стоянке»: " + (IcmMediaLab.armed ? "ВКЛ (нажать — выключить)" : "ВЫКЛ (нажать — включить)"));
            toast(IcmMediaLab.armed ? "включено, автосброс через 90 с после отправки" : "выключено");
        });
        addBtn(gIcm, "СТОП / сброс (источник 0, время 0)", v -> { mHudResult = IcmMediaLab.reset(this); render(); });
        addBtn(gIcm, "Ш1: источник = 2", v -> { mHudResult = IcmMediaLab.sendSource(this, 2); render(); });
        addBtn(gIcm, "Ш1: источник = 1", v -> { mHudResult = IcmMediaLab.sendSource(this, 1); render(); });
        addBtn(gIcm, "Ш1: источник = 6", v -> { mHudResult = IcmMediaLab.sendSource(this, 6); render(); });
        addBtn(gIcm, "Ш1: источник = 11 (радио FM, контроль)", v -> { mHudResult = IcmMediaLab.sendSource(this, 11); render(); });
        addBtn(gIcm, "Ш3: источник = 12", v -> { mHudResult = IcmMediaLab.sendSource(this, 12); render(); });
        addBtn(gIcm, "Ш3: источник = 13", v -> { mHudResult = IcmMediaLab.sendSource(this, 13); render(); });
        addBtn(gIcm, "Ш3: источник = 14", v -> { mHudResult = IcmMediaLab.sendSource(this, 14); render(); });
        addBtn(gIcm, "Ш3: источник = 15", v -> { mHudResult = IcmMediaLab.sendSource(this, 15); render(); });
        addBtn(gIcm, "Ш3: источник = 16", v -> { mHudResult = IcmMediaLab.sendSource(this, 16); render(); });
        addBtn(gIcm, "Ш3: источник = 17", v -> { mHudResult = IcmMediaLab.sendSource(this, 17); render(); });
        addBtn(gIcm, "Ш3: источник = 18", v -> { mHudResult = IcmMediaLab.sendSource(this, 18); render(); });
        addBtn(gIcm, "Ш3: источник = 19", v -> { mHudResult = IcmMediaLab.sendSource(this, 19); render(); });
        addBtn(gIcm, "Ш3: источник = 20", v -> { mHudResult = IcmMediaLab.sendSource(this, 20); render(); });
        addBtn(gIcm, "Ш4: источник = 7", v -> { mHudResult = IcmMediaLab.sendSource(this, 7); render(); });
        addBtn(gIcm, "Ш4: источник = 22", v -> { mHudResult = IcmMediaLab.sendSource(this, 22); render(); });
        addBtn(gIcm, "Ш4: источник = 3", v -> { mHudResult = IcmMediaLab.sendSource(this, 3); render(); });
        addBtn(gIcm, "Ш4: источник = 4", v -> { mHudResult = IcmMediaLab.sendSource(this, 4); render(); });
        addBtn(gIcm, "Ш4: источник = 5", v -> { mHudResult = IcmMediaLab.sendSource(this, 5); render(); });
        addBtn(gIcm, "Ш4: источник = 8", v -> { mHudResult = IcmMediaLab.sendSource(this, 8); render(); });
        addBtn(gIcm, "Ш4: источник = 9", v -> { mHudResult = IcmMediaLab.sendSource(this, 9); render(); });
        addBtn(gIcm, "Ш4: источник = 10", v -> { mHudResult = IcmMediaLab.sendSource(this, 10); render(); });
        addBtn(gIcm, "Ш4: источник = 21", v -> { mHudResult = IcmMediaLab.sendSource(this, 21); render(); });
        addBtn(gIcm, "Ш4: источник = 23", v -> { mHudResult = IcmMediaLab.sendSource(this, 23); render(); });
        addBtn(gIcm, "Ш4: источник = 24", v -> { mHudResult = IcmMediaLab.sendSource(this, 24); render(); });
        addBtn(gIcm, "Ш4: источник = 25", v -> { mHudResult = IcmMediaLab.sendSource(this, 25); render(); });
        addBtn(gIcm, "Ш4: источник = 26", v -> { mHudResult = IcmMediaLab.sendSource(this, 26); render(); });
        addBtn(gIcm, "Ш4: источник = 27", v -> { mHudResult = IcmMediaLab.sendSource(this, 27); render(); });
        addBtn(gIcm, "Ш4: источник = 28", v -> { mHudResult = IcmMediaLab.sendSource(this, 28); render(); });
        addBtn(gIcm, "Ш4: источник = 29", v -> { mHudResult = IcmMediaLab.sendSource(this, 29); render(); });
        addBtn(gIcm, "Ш4: источник = 30", v -> { mHudResult = IcmMediaLab.sendSource(this, 30); render(); });
        addBtn(gIcm, "Ш4: источник = 31", v -> { mHudResult = IcmMediaLab.sendSource(this, 31); render(); });
        addBtn(gIcm, "Ш3: FM 98,0 МГц", v -> { mHudResult = IcmMediaLab.sendFm(this, 98.0); render(); });
        addBtn(gIcm, "Ш3: FM 104,5 МГц", v -> { mHudResult = IcmMediaLab.sendFm(this, 104.5); render(); });
        addBtn(gIcm, "Ш3: AM 999 кГц", v -> { mHudResult = IcmMediaLab.sendAm(this, 999); render(); });
        addBtn(gIcm, "Ш3: AM 1269 кГц", v -> { mHudResult = IcmMediaLab.sendAm(this, 1269); render(); });
        addBtn(gIcm, "Ш1: время 3:45 / 1:10", v -> { mHudResult = IcmMediaLab.sendTimes(this, 225, 70); render(); });
        addBtn(gIcm, "Ш2: название «ABC» (тип 5, без BOM)", v -> { mHudResult = IcmMediaLab.sendText(this, 5, "ABC", false); render(); });
        addBtn(gIcm, "Ш2: название «AB» (тип 5, с BOM как штатно)", v -> { mHudResult = IcmMediaLab.sendText(this, 5, "AB", true); render(); });
        addBtn(gIcm, "Ш2: исполнитель «XYZ» (тип 6, без BOM)", v -> { mHudResult = IcmMediaLab.sendText(this, 6, "XYZ", false); render(); });
        addBtn(gIcm, "Ш2: название «Ян» (кириллица, тип 5, без BOM)", v -> { mHudResult = IcmMediaLab.sendText(this, 5, "Ян", false); render(); });

        // --- WS-перебор (0x33E, штатный MapBus) при ВКЛЮЧЁННОМ TSR; параллельно пишется чтение 931/996 ---
        final WsProbe ws = WsProbe.get();
        ws.setOnUpdate(() -> render());
        LinearLayout gWs = addSection(groups, "WS-перебор 0x33E (TSR камеры должен быть ВКЛ)", true);
        addBtn(gWs, "Старт авто: WS 1..60, 3 с", v -> { TsrLab.get().logAll = true; TsrLab.get().startListening(this); ws.start(this, true, 1, 60, 3); });
        addBtn(gWs, "Старт авто: WS 61..120, 3 с", v -> { TsrLab.get().logAll = true; TsrLab.get().startListening(this); ws.start(this, true, 61, 120, 3); });
        addBtn(gWs, "Старт авто: WS 121..255, 3 с", v -> { TsrLab.get().logAll = true; TsrLab.get().startListening(this); ws.start(this, true, 121, 255, 3); });
        addBtn(gWs, "СТОП (WS=0, сброс навигации)", v -> ws.stop());

        // --- Группа: TSR / лимит скорости на HUD ---
        final TsrLab tsr = TsrLab.get();
        tsr.setOnUpdate(() -> render());
        LinearLayout gTsr = addSection(groups, "TSR: только чтение CAN (931/996)", true);
        addBtn(gTsr, "Ш0 (чтение): старт лога CAN 931/996", v -> tsr.startListening(this));
        addBtn(gTsr, "Ш0: стоп лога", v -> tsr.stopListening());
        CheckBox cbAll = new CheckBox(this);
        cbAll.setText("Ш0: писать изменения ВСЕХ head (сниффинг, больше нагрузка)");
        cbAll.setOnCheckedChangeListener((btn, on) -> tsr.logAll = on);
        gTsr.addView(cbAll);
        // --- Группа: звук / каналы озвучки (read-only, кроме тестовой фразы) ---
        LinearLayout gAud = addSection(groups, "ЗВУК: каналы голоса навигации (проба)", true);
        addBtn(gAud, "Снимок сейчас (потоки, getprop, dumpsys audio)", v -> {
            mAudioResult = AudioProbe.snapshot(this); render();
        });
        addBtn(gAud, "Снимок через 10 с (запусти голос штатной карты)", v -> {
            toast("через 10 с сниму состояние");
            mUi.postDelayed(() -> { mAudioResult = "[снято через 10 с]\n" + AudioProbe.snapshot(this); render(); }, 10000);
        });
        addBtn(gAud, "Сказать: канал МЕДИА (как у карты)", v -> AudioProbe.speak(this, "media", null));
        addBtn(gAud, "Сказать: канал НАВИГАЦИЯ", v -> AudioProbe.speak(this, "nav", null));
        addBtn(gAud, "Сказать: канал СПЕЦ. (поток 10)", v -> AudioProbe.speak(this, "acc", null));
        addBtn(gAud, "Сказать: GIS по usage 17 (канал навигации ГУ)", v -> AudioProbe.speak(this, "gis", r -> mUi.post(() -> { mAudioResult = r; render(); })));
        addBtn(gAud, "Сказать: GIS по потоку 11 (KEY_PARAM_STREAM)", v -> AudioProbe.speak(this, "gis11", r -> mUi.post(() -> { mAudioResult = r; render(); })));

        // --- Группа: лог камеры заднего вида (только чтение) ---
        LinearLayout gCam = addSection(groups, "ЛОГ КАМЕРЫ: кольцо logcat + снимки (только чтение)", true);
        addBtn(gCam, "МЕТКА: КАМЕРА ЕСТЬ (картинка показалась)", v -> {
            CamLogService.sendMark(this, true); toast("метка: камера есть");
        });
        addBtn(gCam, "МЕТКА: КАМЕРЫ НЕТ (прозрачность / нет картинки)", v -> {
            CamLogService.sendMark(this, false); toast("метка: камеры нет, логи сохраняются");
        });
        addBtn(gCam, "Включить лог камеры (и автозапуск после загрузки)", v -> {
            CamLogService.setEnabled(this, true); CamLogService.startIt(this);
            toast("лог камеры включён"); render();
        });
        addBtn(gCam, "Выключить лог камеры", v -> {
            CamLogService.setEnabled(this, false); CamLogService.stopIt(this);
            toast("лог камеры выключен"); render();
        });
        addBtn(gCam, "Статус лога камеры", v -> { mHudResult = CamLogService.status(this); render(); });

        // Лог снизу — всегда виден, занимает больше места, чем свёрнутые группы
        mStatus = new TextView(this);
        mStatus.setTextSize(12);
        mStatus.setTypeface(android.graphics.Typeface.MONOSPACE);
        mStatus.setTextColor(Color.parseColor("#00C853"));
        mStatus.setBackgroundColor(Color.BLACK);
        mStatus.setPadding(12, 12, 12, 12);
        ScrollView logScroll = new ScrollView(this);
        logScroll.addView(mStatus);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 5f);
        lp.leftMargin = 12;
        cols.addView(logScroll, lp);

        setContentView(root);
        render();
    }

    private LinearLayout addSection(LinearLayout parent, String title, boolean collapsed) {
        final Button header = new Button(this);
        header.setAllCaps(false);
        header.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        header.setText((collapsed ? "\u25B6 " : "\u25BC ") + title);
        header.setOnClickListener(v -> {
            boolean vis = body.getVisibility() == View.VISIBLE;
            body.setVisibility(vis ? View.GONE : View.VISIBLE);
            header.setText((vis ? "\u25B6 " : "\u25BC ") + title);
            if (!vis) header.post(() -> {
                // прокрутить так, чтобы заголовок раскрытой группы был вверху видимой области
                View sc = (View) parent.getParent();
                if (sc instanceof ScrollView) ((ScrollView) sc).smoothScrollTo(0, header.getTop());
            });
        });
        parent.addView(header);
        parent.addView(body);
        return body;
    }

    private void addBtn(LinearLayout p, String t, View.OnClickListener l) {
        Button btn = new Button(this);
        btn.setText(t); btn.setAllCaps(false); btn.setOnClickListener(l);
        p.addView(btn);
    }

    @Override protected void onResume() { super.onResume(); mUi.post(mAaPoll); render(); }
    @Override protected void onPause()  { super.onPause(); mUi.removeCallbacks(mAaPoll); }
    @Override protected void onDestroy() { super.onDestroy(); stop(); stopMock(); }

    // ------------------------------------------------------------------ start/stop
    private boolean hasPerm() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void start() {
        if (!hasPerm()) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERM);
            return;
        }
        if (mRunning) return;
        try {
            mLm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, mLocListener);
            mLm.registerGnssStatusCallback(mGnss, mUi);
            mRunning = true;
            mStartMs = SystemClock.elapsedRealtime();
            mTtffMs = -1;
            Log.i(TAG, "GNSS started");
        } catch (SecurityException e) {
            Log.w(TAG, "perm: " + e);
        }
        render();
    }

    private void stop() {
        if (!mRunning) return;
        try { mLm.removeUpdates(mLocListener); } catch (Exception ignore) {}
        try { mLm.unregisterGnssStatusCallback(mGnss); } catch (Exception ignore) {}
        mRunning = false;
        render();
    }

    @Override
    public void onRequestPermissionsResult(int rc, String[] p, int[] r) {
        if (rc == REQ_PERM && r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) start();
        else render();
    }

    // ------------------------------------------------------------------ callbacks
    private final LocationListener mLocListener = new LocationListener() {
        @Override public void onLocationChanged(Location loc) {
            mLastFix = loc;
            if (mTtffMs < 0) mTtffMs = SystemClock.elapsedRealtime() - mStartMs;
            if (mAutoFeed.isChecked()) sendToHur(loc);
            render();
        }
        @Override public void onStatusChanged(String p, int s, Bundle e) {}
        @Override public void onProviderEnabled(String p) { render(); }
        @Override public void onProviderDisabled(String p) { render(); }
    };

    private final GnssStatus.Callback mGnss = new GnssStatus.Callback() {
        @Override public void onSatelliteStatusChanged(GnssStatus st) {
            int n = st.getSatelliteCount();
            int[] seen = new int[8], used = new int[8];
            float cn0Max = 0; int cn0Cnt = 0; float cn0Sum = 0;
            for (int i = 0; i < n; i++) {
                int c = st.getConstellationType(i);
                if (c < 0 || c > 7) c = 0;
                seen[c]++;
                boolean uf = st.usedInFix(i);
                if (uf) used[c]++;
                float cn0 = st.getCn0DbHz(i);
                if (cn0 > 0) { cn0Sum += cn0; cn0Cnt++; if (cn0 > cn0Max) cn0Max = cn0; }
            }
            int totSeen = 0, totUsed = 0;
            for (int c = 0; c < 8; c++) { totSeen += seen[c]; totUsed += used[c]; }
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.US, "спутники: видно %d, в фиксе %d\n", totSeen, totUsed));
            sb.append(line("GPS", seen[1], used[1]));
            sb.append(line("GLONASS", seen[3], used[3]));
            sb.append(line("BeiDou", seen[5], used[5]));
            sb.append(line("Galileo", seen[6], used[6]));
            sb.append(line("QZSS", seen[4], used[4]));
            sb.append(line("SBAS", seen[2], used[2]));
            sb.append(String.format(Locale.US, "C/N0: макс %.0f, среднее %.0f dB-Hz",
                    cn0Max, cn0Cnt > 0 ? cn0Sum / cn0Cnt : 0f));
            mSatSummary = sb.toString();
            render();
        }
        @Override public void onFirstFix(int ttffMillis) {
            if (mTtffMs < 0) mTtffMs = ttffMillis;
            render();
        }
    };

    private String line(String name, int seen, int used) {
        if (seen == 0) return String.format(Locale.US, "  %-8s —\n", name);
        return String.format(Locale.US, "  %-8s %d видно / %d в фиксе\n", name, seen, used);
    }

    // ------------------------------------------------------------------ HUR feed
    private void feedToHur() {
        if (mLastFix == null) { toast("Нет фикса — сначала поймайте GPS"); return; }
        sendToHur(mLastFix);
        toast("Отправлено в HUR");
    }

    private void sendToHur(Location loc) {
        try {
            Intent it = new Intent(HUR_LOCATION_ACTION);
            it.setPackage(HUR_PKG);
            it.putExtra(LocationManager.KEY_LOCATION_CHANGED, loc);
            sendBroadcast(it);
            mFeedCount++;
            Log.i(TAG, "-> HUR LOCATION_UPDATE " + loc.getLatitude() + "," + loc.getLongitude());
        } catch (Exception e) {
            Log.w(TAG, "feed err: " + e);
        }
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ AA state
    private void queryAa() {
        if (!isInstalled(HUR_PKG)) { mAa = "HUR не установлен"; return; }
        try {
            Intent q = new Intent(HUR_QUERY_ACTION);
            q.setPackage(HUR_PKG);
            sendOrderedBroadcast(q, null, new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    String data = getResultData();
                    String d = data == null ? "" : data.replaceAll("\\s", "");
                    if (d.contains("\"connected\":true")) mAa = "подключён ✓";
                    else if (d.contains("\"connected\":false")) mAa = "не подключён";
                    else mAa = "нет ответа (HUR не запущен?)";
                    render();
                }
            }, mUi, 0, null, null);
        } catch (Exception e) { mAa = "ошибка опроса"; }
    }

    // ------------------------------------------------------------------ mock GPS
    private void toggleMock() { if (mMockOn) stopMock(); else startMock(); }

    private void startMock() {
        try {
            mLm.addTestProvider(LocationManager.GPS_PROVIDER, false, false, false, false, true, true, true, 0, 5);
            mLm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, true);
            if (mLastFix != null) { mMockLat = mLastFix.getLatitude(); mMockLon = mLastFix.getLongitude(); }
            mMockOn = true;
            mUi.post(mMockTick);
            toast("Фикт. GPS включён (едем на север ~30 км/ч)");
        } catch (SecurityException e) {
            toast("Выберите gs8-lab: Настройки разработчика -> Приложение фикт. местоположений");
        } catch (Exception e) { toast("mock err: " + e); }
        render();
    }

    private void stopMock() {
        mMockOn = false;
        mUi.removeCallbacks(mMockTick);
        try { mLm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, false); } catch (Exception ignore) {}
        try { mLm.removeTestProvider(LocationManager.GPS_PROVIDER); } catch (Exception ignore) {}
        render();
    }

    private void pushMock() {
        double dist = mMockSpeed * 1.0;  // м за тик
        double dLat = (dist / 111320.0) * Math.cos(Math.toRadians(mMockBearing));
        double dLon = (dist / (111320.0 * Math.cos(Math.toRadians(mMockLat)))) * Math.sin(Math.toRadians(mMockBearing));
        mMockLat += dLat; mMockLon += dLon;
        Location loc = new Location(LocationManager.GPS_PROVIDER);
        loc.setLatitude(mMockLat); loc.setLongitude(mMockLon);
        loc.setAccuracy(5f); loc.setAltitude(150.0);
        loc.setBearing(mMockBearing); loc.setSpeed(mMockSpeed);
        loc.setTime(System.currentTimeMillis());
        loc.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        try { mLm.setTestProviderLocation(LocationManager.GPS_PROVIDER, loc); }
        catch (Exception e) { toast("mock push err: " + e); stopMock(); return; }
        mLastFix = loc;
        if (mAutoFeed.isChecked()) sendToHur(loc);
        render();
    }

    // ------------------------------------------------------------------ render
    private void render() {
        StringBuilder sb = new StringBuilder();
        boolean gpsOn = false;
        try { gpsOn = mLm.isProviderEnabled(LocationManager.GPS_PROVIDER); } catch (Exception ignore) {}
        sb.append("—— WS-перебор ——\n").append(WsProbe.get().summary()).append('\n');
        synchronized (WsProbe.get().tail) { for (String l : WsProbe.get().tail) sb.append(l).append('\n'); }
        sb.append("\n");
        sb.append("—— TSR (лимит на HUD) ——\n").append(TsrLab.get().summary()).append('\n');
        synchronized (TsrLab.get().tail) { for (String l : TsrLab.get().tail) sb.append(l).append('\n'); }

        if (!mAudioResult.isEmpty()) {
            sb.append("\n—— ЗВУК ——\n").append(mAudioResult);
        }
        sb.append("\n");
        sb.append("Разрешение FINE_LOCATION: ").append(hasPerm() ? "есть ✓" : "НЕТ ✗").append('\n');
        sb.append("GPS провайдер: ").append(gpsOn ? "включён ✓" : "ВЫКЛЮЧЕН ✗").append('\n');
        sb.append("Статус: ").append(mRunning ? "слушаем GNSS…" : "остановлено").append('\n');
        sb.append("HUR установлен: ").append(isInstalled(HUR_PKG) ? "да ✓" : "нет ✗").append('\n');
        sb.append("AA (HUR): ").append(mAa).append('\n');
        sb.append("Провайдеры: ").append(providers()).append('\n');
        sb.append("Фикт. GPS (mock): ").append(mMockOn ? "ВКЛ" : "выкл").append('\n');
        sb.append("Отправлено в HUR: ").append(mFeedCount).append('\n');
        sb.append("TTFF: ").append(mTtffMs >= 0 ? (mTtffMs / 1000.0 + " c") : "—").append("\n\n");

        if (mLastFix != null) {
            Location f = mLastFix;
            sb.append(String.format(Locale.US,
                    "ФИКС\n  %.6f, %.6f\n  точность: %.1f м\n  скорость: %.1f км/ч\n  высота: %.0f м\n  провайдер: %s\n\n",
                    f.getLatitude(), f.getLongitude(),
                    f.hasAccuracy() ? f.getAccuracy() : -1f,
                    f.hasSpeed() ? f.getSpeed() * 3.6f : -1f,
                    f.hasAltitude() ? f.getAltitude() : 0.0,
                    f.getProvider()));
        } else {
            sb.append("ФИКС: пока нет\n\n");
        }
        sb.append(mSatSummary).append("\n\n");

        NaviSniffer sn = NaviSniffer.get();
        sb.append("—— СНИФФЕР НАВИГАЦИИ ——\n");
        sb.append("ZHLauncher: ").append(isInstalled("com.zhonghong.launcher") ? "есть ✓" : "НЕТ ✗").append('\n');
        sb.append("«Карта»: ").append(isInstalled("com.kartatech.kartaauto.roctec.gac60ui") ? "есть ✓" : "НЕТ ✗").append('\n');
        sb.append("Связь: ").append(sn.bindState).append('\n');
        sb.append("isNavigationRunning: ").append(sn.naviRunning).append('\n');
        sb.append("событий AIDL: ").append(sn.evCount)
          .append("  HUR: ").append(sn.hurCount)
          .append("  AUTONAVI: ").append(sn.autonaviCount).append('\n');
        sb.append("журнал: ").append(sn.logPath()).append("\n\n");
        sb.append("манёвр:    ").append(sn.lastManeuver).append('\n');
        sb.append("следующий: ").append(sn.lastNextManeuver).append('\n');
        sb.append("цель:      ").append(sn.lastDestination).append('\n');
        sb.append("полосы:    ").append(sn.lastLane).append('\n');
        sb.append("знак:      ").append(sn.lastSpeedSign).append('\n');
        sb.append("камера:    ").append(sn.lastCamera).append('\n');
        sb.append("HUR:       ").append(sn.lastHur).append('\n');
        sb.append("AUTONAVI:  ").append(sn.lastAutonavi).append("\n\n");
        sb.append("—— последние события ——\n");
        synchronized (sn.tail) { for (String l : sn.tail) sb.append(l).append('\n'); }

        if (!mHudResult.isEmpty()) {
            sb.append("\n—— ТЕСТ HUD ——\n").append(mHudResult);
        }

        mStatus.setText(sb.toString());
    }

    private String providers() {
        try {
            java.util.List<String> ps = mLm.getProviders(true);
            return ps == null || ps.isEmpty() ? "—" : android.text.TextUtils.join(", ", ps);
        } catch (Exception e) { return "—"; }
    }

    @Override public void onSniffUpdate() { mUi.post(this::render); }

    private boolean isInstalled(String pkg) {
        try { getPackageManager().getPackageInfo(pkg, 0); return true; }
        catch (PackageManager.NameNotFoundException e) { return false; }
    }
}
