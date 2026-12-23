package io.github.dongshull.caro.byd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.util.Base64;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * 经车机本机网络 ADB（app_process，uid=2000 shell 身份）向比亚迪原车仪表多媒体卡片（device 1007）
 * 写入音源、播放状态、UTF-16LE 歌名/歌手、可选歌手名（BYDAutoAudioDevice）与播放进度（HiCar + CarPlay 双协议通用）。
 *
 * 参数格式：`source state textB64 [singerB64] [progress]`，任一位置传 `-` 表示跳过。
 * 特性码优先从车机 `BYDAutoFeatureIds` 动态读取（自动兼容 CAN-FD 与传统 CAN 车型），读取失败时回退 CAN-FD 常量。
 */
public final class BydClusterSongMain {
    private static final int DEVICE = 1007;
    private static final int FALLBACK_SOURCE = 0x43E00030;
    private static final int FALLBACK_STATE = 0x43E0000A;
    private static final int FALLBACK_TEXT = 0x43FB1008;
    private static final int FALLBACK_PROGRESS = 0x43E00010;
    private static final int FALLBACK_SINGER = 0x43F91008;
    private static final int MAX_TEXT_BYTES = 96;
    private static final String ACTION_INSTRUMENT_SOURCE = "byd.intent.action.INSTRUMENT_SOURCE";
    private static final String EXTRA_SOURCE = "byd.intent.extra.SOURCE";

    public static void main(String[] args) {
        try {
            write(args);
        } catch (Throwable error) {
            Throwable cause = error.getCause() != null ? error.getCause() : error;
            System.out.println("write=ERR " + cause.getClass().getSimpleName());
        } finally {
            System.exit(0);
        }
    }

    private static int resolveFeatureId(String fieldName, int fallback) {
        try {
            Class<?> cls = Class.forName("android.hardware.bydauto.BYDAutoFeatureIds");
            return cls.getField(fieldName).getInt(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    @SuppressLint("PrivateApi")
    private static void write(String[] args) throws Exception {
        try {
            Looper.prepareMainLooper();
        } catch (Throwable ignored) {
        }
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object main = activityThread.getMethod("systemMain").invoke(null);
        Context context = (Context) activityThread.getMethod("getSystemContext").invoke(main);

        int sourceCmd = resolveFeatureId("INSTRUMENT_MUSIC_SOURCE_SET", FALLBACK_SOURCE);
        int stateCmd = resolveFeatureId("INSTRUMENT_MUSIC_STATE_SET", FALLBACK_STATE);
        int textCmd = resolveFeatureId("INSTRUMENT_MUSIC_INFO_SET", FALLBACK_TEXT);
        int progressCmd = resolveFeatureId("INSTRUMENT_MUSIC_PLAYBACK_PROGRESS_SET", FALLBACK_PROGRESS);
        System.out.println(
            "cmd=" + Integer.toHexString(sourceCmd) + "/" + Integer.toHexString(stateCmd) + "/" + Integer.toHexString(textCmd)
        );

        Class<?> deviceClass = Class.forName("android.hardware.bydauto.instrument.BYDAutoInstrumentDevice");
        Object device;
        try {
            device = deviceClass.getMethod("getInstance", Context.class).invoke(null, context);
        } catch (InvocationTargetException e) {
            Constructor<?> ctor = deviceClass.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            device = ctor.newInstance(context);
        }
        Method setState = deviceClass.getMethod("setMediaState", int.class, int.class, int.class);
        Method setInfo = deviceClass.getMethod("setMediaInfo", int.class, int.class, byte[].class);
        Method sendSource3 = null;
        try {
            sendSource3 = deviceClass.getMethod("sendMusicSource", int.class, int.class, int.class);
        } catch (NoSuchMethodException ignored) {
        }

        if (args.length > 0 && !"-".equals(args[0])) {
            int sourceVal = Integer.parseInt(args[0]);
            Object ret = sendSource3 != null
                ? sendSource3.invoke(device, DEVICE, sourceCmd, sourceVal)
                : setState.invoke(device, DEVICE, sourceCmd, sourceVal);
            System.out.println("source=" + ret);
            try {
                Intent intent = new Intent(ACTION_INSTRUMENT_SOURCE);
                intent.putExtra(EXTRA_SOURCE, sourceVal);
                context.sendBroadcast(intent);
                System.out.println("broadcast=0");
            } catch (Throwable ignored) {
                System.out.println("broadcast=-1");
            }
        }
        if (args.length > 1 && !"-".equals(args[1])) {
            System.out.println("state=" + setState.invoke(device, DEVICE, stateCmd, Integer.parseInt(args[1])));
        }
        if (args.length > 2 && !"-".equals(args[2])) {
            byte[] utf16le = decodeUtf16LeCapped(args[2], MAX_TEXT_BYTES);
            System.out.println("text=" + setInfo.invoke(device, DEVICE, textCmd, utf16le));
        }
        if (args.length > 3 && !"-".equals(args[3])) {
            writeSingerBestEffort(context, args[3]);
        }
        if (args.length > 4 && !"-".equals(args[4])) {
            try {
                int progress = Math.max(0, Math.min(100, Integer.parseInt(args[4])));
                System.out.println("progress=" + setState.invoke(device, DEVICE, progressCmd, progress));
            } catch (Throwable ignored) {
                System.out.println("progress=-1");
            }
        }
    }

    private static void writeSingerBestEffort(Context context, String singerB64) {
        try {
            int singerCmd = resolveFeatureId("AUDIO_ARMREST_SCREEN_SINGER_NAME_SET", FALLBACK_SINGER);
            Class<?> audioClass = Class.forName("android.hardware.bydauto.audio.BYDAutoAudioDevice");
            Object audioDevice;
            try {
                audioDevice = audioClass.getMethod("getInstance", Context.class).invoke(null, context);
            } catch (InvocationTargetException e) {
                Constructor<?> ctor = audioClass.getDeclaredConstructor(Context.class);
                ctor.setAccessible(true);
                audioDevice = ctor.newInstance(context);
            }
            if (audioDevice == null) {
                System.out.println("singer=-1");
                return;
            }
            Class<?> eventValueClass = Class.forName("android.hardware.bydauto.BYDAutoEventValue");
            Object eventValue = eventValueClass.getDeclaredConstructor().newInstance();
            Field bufField = eventValueClass.getField("bufferDataValue");
            bufField.set(eventValue, decodeUtf16LeCapped(singerB64, MAX_TEXT_BYTES));
            Method setMethod = audioClass.getMethod("set", int[].class, eventValueClass);
            Object ret = setMethod.invoke(audioDevice, new int[] { singerCmd }, eventValue);
            System.out.println("singer=" + ret);
        } catch (Throwable ignored) {
            System.out.println("singer=-1");
        }
    }

    private static byte[] decodeUtf16LeCapped(String base64Utf8, int maxBytes) {
        byte[] utf8 = Base64.decode(base64Utf8, Base64.NO_WRAP);
        String text = new String(utf8, StandardCharsets.UTF_8);
        int end = Math.min(text.length(), maxBytes / 2);
        while (end > 0 && text.substring(0, end).getBytes(StandardCharsets.UTF_16LE).length > maxBytes) {
            end--;
            if (end > 0 && Character.isLowSurrogate(text.charAt(end))) {
                end--;
            }
        }
        return text.substring(0, end).getBytes(StandardCharsets.UTF_16LE);
    }
}
