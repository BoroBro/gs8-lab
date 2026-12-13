package com.gs8.lab;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.speech.tts.TextToSpeech;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Locale;

/**
 * Read-only проба звука на ГУ: на какие потоки и с какой громкостью уходит голос.
 * Ничего не меняет в системе. Единственное «действие» — тестовая фраза через TTS в выбранный канал.
 */
public class AudioProbe {
    private static final String[] NAMES = {"0 звонок(VOICE_CALL)", "1 SYSTEM", "2 RING", "3 MUSIC",
            "4 ALARM", "5 NOTIFICATION", "10 ACCESSIBILITY"};
    private static final int[] IDS = {0, 1, 2, 3, 4, 5, 10};
    private static TextToSpeech sTts;
    private static volatile boolean sReady;

    /** Громкости потоков + свойства звуковой карты. */
    public static String snapshot(Context c) {
        StringBuilder sb = new StringBuilder();
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        sb.append("громкости потоков (тек/макс):\n");
        for (int i = 0; i < IDS.length; i++) {
            try { sb.append("  ").append(NAMES[i]).append(": ").append(am.getStreamVolume(IDS[i]))
                    .append('/').append(am.getStreamMaxVolume(IDS[i])).append('\n'); }
            catch (Throwable t) { sb.append("  ").append(NAMES[i]).append(": ошибка ").append(t.getClass().getSimpleName()).append('\n'); }
        }
        sb.append("музыка активна: ").append(am.isMusicActive()).append('\n');
        sb.append("режим: ").append(am.getMode()).append('\n');
        sb.append("--- getprop (zh/audio/sound) ---\n");
        sb.append(run(new String[]{"sh", "-c", "getprop | grep -iE 'zh\\.|sound|audio|lower\\.music|navi'"}, 40));
        sb.append("--- dumpsys audio (focus/streams) ---\n");
        sb.append(run(new String[]{"sh", "-c", "dumpsys audio 2>&1 | grep -iE 'focus|stream|usage|Denied|Permission' | head -60"}, 60));
        return sb.toString();
    }

    /** Тестовая фраза в выбранный канал: media / nav / acc. Потом смотрим, какой ползунок реагирует. */
    public static void speak(final Context c, final String channel, final Runnable onDone) {
        final Context app = c.getApplicationContext();
        if (sTts == null) {
            sTts = new TextToSpeech(app, st -> {
                sReady = st == TextToSpeech.SUCCESS;
                if (sReady) sTts.setLanguage(new Locale("ru", "RU"));
                if (sReady) say(channel);
                if (onDone != null) onDone.run();
            });
        } else if (sReady) {
            say(channel);
            if (onDone != null) onDone.run();
        }
    }

    private static void say(String ch) {
        AudioAttributes.Builder b = new AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH);
        if ("nav".equals(ch)) b.setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE);
        else if ("acc".equals(ch)) b.setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY);
        else b.setUsage(AudioAttributes.USAGE_MEDIA);
        sTts.setAudioAttributes(b.build());
        sTts.speak("Через двести метров поверните направо. Канал " + ch, TextToSpeech.QUEUE_FLUSH, null, "probe");
    }

    private static String run(String[] cmd, int maxLines) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String l; int n = 0;
            while ((l = r.readLine()) != null && n++ < maxLines) sb.append(l).append('\n');
            if (n == 0) sb.append("(пусто)\n");
        } catch (Throwable t) { sb.append("(не удалось: ").append(t).append(")\n"); }
        return sb.toString();
    }
}
