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

    /** Тестовая фраза в выбранный канал: media / nav / acc / gis (usage 17) / gis11 (stream 11). */
    public static void speak(final Context c, final String channel, final java.util.function.Consumer<String> onResult) {
        final Context app = c.getApplicationContext();
        final boolean legacy = "gis11".equals(channel);   // этому варианту нужен движок без setAudioAttributes
        TextToSpeech cur = legacy ? sTts2 : sTts;
        if (cur == null) {
            final TextToSpeech[] holder = new TextToSpeech[1];
            holder[0] = new TextToSpeech(app, st -> {
                boolean ok = st == TextToSpeech.SUCCESS;
                if (ok) holder[0].setLanguage(new Locale("ru", "RU"));
                if (legacy) sReady2 = ok; else sReady = ok;
                if (ok) { String r = say(holder[0], channel); if (onResult != null) onResult.accept(r); }
                else if (onResult != null) onResult.accept("TTS не поднялся, код " + st);
            });
            if (legacy) sTts2 = holder[0]; else sTts = holder[0];
        } else if (legacy ? sReady2 : sReady) {
            String r = say(cur, channel);
            if (onResult != null) onResult.accept(r);
        } else if (onResult != null) onResult.accept("TTS ещё не готов или не поднялся, перезапусти лабу");
    }

    private static TextToSpeech sTts2;
    private static volatile boolean sReady2;

    /** usage 17 (USAGE_GIS) из ATCAudioManager; если Builder его не принял, ставим поле через reflection. */
    static AudioAttributes gisAttrs(StringBuilder info) {
        AudioAttributes.Builder b = new AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).setUsage(17);
        AudioAttributes a = b.build();
        info.append("builder usage=").append(a.getUsage());
        if (a.getUsage() != 17) {
            try {
                java.lang.reflect.Field f = AudioAttributes.class.getDeclaredField("mUsage");
                f.setAccessible(true); f.setInt(a, 17);
                info.append(" -> reflection usage=").append(a.getUsage());
            } catch (Throwable t) { info.append(" reflection: ").append(t.getClass().getSimpleName()); }
        }
        try {
            java.lang.reflect.Field f = AudioAttributes.class.getDeclaredField("mContentType");
            f.setAccessible(true); f.setInt(a, 5);
            info.append(" content=").append(a.getContentType());
        } catch (Throwable t) { info.append(" content: ").append(t.getClass().getSimpleName()); }
        return a;
    }

    private static String say(TextToSpeech tts, String ch) {
        StringBuilder info = new StringBuilder("канал " + ch + ": ");
        android.os.Bundle params = null;
        if ("gis".equals(ch)) {
            tts.setAudioAttributes(gisAttrs(info));
        } else if ("gis11".equals(ch)) {
            params = new android.os.Bundle();
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, 11);   // STREAM_GIS без AudioAttributes
            info.append("KEY_PARAM_STREAM=11");
        } else {
            AudioAttributes.Builder b = new AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH);
            if ("nav".equals(ch)) b.setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE);
            else if ("acc".equals(ch)) b.setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY);
            else b.setUsage(AudioAttributes.USAGE_MEDIA);
            tts.setAudioAttributes(b.build());
        }
        int r = tts.speak("Через двести метров поверните направо. Канал " + ch, TextToSpeech.QUEUE_FLUSH, params, "probe");
        info.append("  speak=").append(r == TextToSpeech.SUCCESS ? "ok" : ("код " + r));
        return info.toString();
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
