package io.github.dongshull.caro.byd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.Method;

/** Read-only shell probe. No numeric gear value is interpreted as parking. */
public final class BydGearProbeMain {
    @SuppressLint("PrivateApi")
    public static void main(String[] args) {
        if (android.os.Process.myUid() != 2000) return;
        try {
            Looper.prepare();
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object context = thread.getMethod("getSystemContext").invoke(thread.getMethod("systemMain").invoke(null));
            Class<?> type = Class.forName("android.hardware.bydauto.gearbox.BYDAutoGearboxDevice");
            Method mode = null;
            for (Method method : type.getMethods()) {
                String name = method.getName();
                if (name.startsWith("register") || name.contains("Parking") || name.contains("AutoMode")) {
                    System.out.println("GEAR_API " + method);
                }
                if (name.equals("getGearboxAutoModeType") && method.getParameterTypes().length == 0) mode = method;
            }
            Method parking = type.getMethod("isParking");
            if (parking.getReturnType() != boolean.class && parking.getReturnType() != Boolean.class) {
                throw new IllegalStateException("isParking is not Boolean");
            }
            Object device = type.getMethod("getInstance", Context.class).invoke(null, context);
            // Bound the helper even if the host disappears without closing the transport.
            for (int i = 0; i < 300; i++) {
                long started = SystemClock.elapsedRealtime();
                Object parked = parking.invoke(device);
                String raw = "?";
                if (mode != null) {
                    try {
                        Object value = mode.invoke(device);
                        if (value instanceof Number) raw = value.toString();
                    } catch (ReflectiveOperationException e) {
                        System.out.println("GEAR_API rawModeUnavailable=" + e.getClass().getSimpleName());
                        mode = null;
                    }
                }
                System.out.println("GEAR " + started + " " + parked + " " + raw);
                if (System.out.checkError()) break;
                Thread.sleep(750);
            }
        } catch (Throwable e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            System.out.println("GEAR_ERROR " + cause.getClass().getName());
        } finally {
            System.exit(0);
        }
    }
}
