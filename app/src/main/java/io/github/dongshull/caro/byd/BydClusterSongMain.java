package io.github.dongshull.caro.byd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Looper;
import android.util.Base64;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * 经车机本机网络 ADB（app_process，uid=2000 shell 身份）向比亚迪原车仪表多媒体卡片（device 1007）
 * 写入音源、播放状态与 UTF-16LE 歌名/歌手（HiCar + CarPlay 双协议通用）。
 */
public final class BydClusterSongMain {
    private static final int DEVICE = 1007;
    private static final int SOURCE = 0x33F00030;
    private static final int STATE = 0x43E0000A;
    private static final int TEXT = 0x43FB1008;
    private static final int MAX_TEXT_BYTES = 255;

    public static void main(String[] args) {
        try {
            if (android.os.Process.myUid() != 2000) {
                throw new SecurityException("Instrument writer requires shell UID");
            }
            write(args);
        } catch (Throwable error) {
            Throwable cause = error.getCause() != null ? error.getCause() : error;
            System.out.println("write=ERR " + cause.getClass().getSimpleName());
        } finally {
            System.exit(0);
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
        Object context = activityThread.getMethod("getSystemContext").invoke(main);
        Class<?> deviceClass = Class.forName("android.hardware.bydauto.instrument.BYDAutoInstrumentDevice");
        Object device;
        try {
            device = deviceClass.getMethod("getInstance", Context.class).invoke(null, context);
        } catch (InvocationTargetException | NoSuchMethodException e) {
            Constructor<?> ctor = deviceClass.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            device = ctor.newInstance(context);
        }
        Method setState = deviceClass.getMethod("setMediaState", int.class, int.class, int.class);
        Method setInfo = deviceClass.getMethod("setMediaInfo", int.class, int.class, byte[].class);
        if (device == null) throw new IllegalStateException("Instrument service unavailable");
        if (args.length == 1 && "--probe".equals(args[0])) {
            System.out.println("probe=READY");
            return;
        }
        if (args.length > 0 && !"-".equals(args[0])) {
            System.out.println("source=" + setState.invoke(device, DEVICE, SOURCE, Integer.parseInt(args[0])));
        }
        if (args.length > 1 && !"-".equals(args[1])) {
            System.out.println("state=" + setState.invoke(device, DEVICE, STATE, Integer.parseInt(args[1])));
        }
        if (args.length > 2 && !"-".equals(args[2])) {
            byte[] utf8 = Base64.decode(args[2], Base64.NO_WRAP);
            byte[] utf16le = new String(utf8, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_16LE);
            if (utf16le.length > MAX_TEXT_BYTES) {
                System.out.println("text=ERR");
            } else {
                System.out.println("text=" + setInfo.invoke(device, DEVICE, TEXT, utf16le));
            }
        }
    }
}
