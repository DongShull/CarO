package io.github.dongshull.caro.byd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.Method;

/**
 * Read-only shell gear probe (uid=2000).
 * Verified on DiLink 3.0: BYDAutoGearboxDevice exposes getGearboxAutoModeType()
 * (P=1, R=2, N=3, D=4) and does NOT expose isParking().
 * Outputs: GEAR <elapsedRealtime> <drivingMode:-1|0|1> <rawMode>
 * where drivingMode follows HiCar 506: 1=parking(P), 0=driving(R/N/D), -1=unsupported/unknown.
 */
public final class BydGearProbeMain {
    private static final int GEAR_P = 1;
    private static final int GEAR_R = 2;
    private static final int GEAR_N = 3;
    private static final int GEAR_D = 4;

    private static final int DRIVING_UNSUPPORTED = -1;
    private static final int DRIVING_MOVING = 0;
    private static final int DRIVING_PARKING = 1;

    @SuppressLint("PrivateApi")
    public static void main(String[] args) {
        if ((android.os.Process.myUid() != 2000 && android.os.Process.myUid() != 0)) return;
        String stage = "init";
        try {
            stage = "Looper.prepare";
            Looper.prepare();
            stage = "ActivityThread.systemMain/getSystemContext";
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object context = thread.getMethod("getSystemContext").invoke(thread.getMethod("systemMain").invoke(null));
            stage = "Class.forName(BYDAutoGearboxDevice)";
            Class<?> type = Class.forName("android.hardware.bydauto.gearbox.BYDAutoGearboxDevice");

            Method modeMethod = null;
            Method parkingMethod = null;
            for (Method method : type.getMethods()) {
                String name = method.getName();
                if (name.startsWith("register") || name.contains("Parking") || name.contains("AutoMode")) {
                    System.out.println("GEAR_API " + method);
                }
                if (name.equals("getGearboxAutoModeType") && method.getParameterTypes().length == 0) {
                    modeMethod = method;
                } else if (name.equals("isParking") && method.getParameterTypes().length == 0) {
                    Class<?> ret = method.getReturnType();
                    if (ret == boolean.class || ret == Boolean.class) {
                        parkingMethod = method;
                    }
                }
            }
            if (parkingMethod == null) {
                try {
                    Method declared = type.getDeclaredMethod("isParking");
                    Class<?> ret = declared.getReturnType();
                    if (ret == boolean.class || ret == Boolean.class) {
                        declared.setAccessible(true);
                        parkingMethod = declared;
                    }
                } catch (NoSuchMethodException ignored) {
                    // DiLink 3.0 does not define isParking(); getGearboxAutoModeType() is the primary source.
                }
            }
            if (modeMethod == null && parkingMethod == null) {
                System.out.println("GEAR_ERROR stage=lookup method=getGearboxAutoModeType/isParking NoSuchMethodException: neither method exists on BYDAutoGearboxDevice");
                return;
            }
            stage = "BYDAutoGearboxDevice.getInstance(Context)";
            Object device = type.getMethod("getInstance", Context.class).invoke(null, context);

            // Bound the helper (~1h at 750ms/poll) so it doesn't churn every 3.75 min while parked.
            for (int i = 0; i < 4800; i++) {
                long started = SystemClock.elapsedRealtime();
                int drivingMode = DRIVING_UNSUPPORTED;
                String raw = "?";
                if (modeMethod != null) {
                    stage = "invoke(getGearboxAutoModeType)";
                    Object value = modeMethod.invoke(device);
                    if (value instanceof Number) {
                        int gear = ((Number) value).intValue();
                        raw = Integer.toString(gear);
                        if (gear == GEAR_P) {
                            drivingMode = DRIVING_PARKING;
                        } else if (gear == GEAR_R || gear == GEAR_N || gear == GEAR_D) {
                            drivingMode = DRIVING_MOVING;
                        }
                    }
                }
                if (drivingMode == DRIVING_UNSUPPORTED && parkingMethod != null) {
                    stage = "invoke(isParking)";
                    Object parked = parkingMethod.invoke(device);
                    if (parked instanceof Boolean) {
                        drivingMode = ((Boolean) parked) ? DRIVING_PARKING : DRIVING_MOVING;
                        if ("?".equals(raw)) raw = parked.toString();
                    }
                }
                System.out.println("GEAR " + started + " " + drivingMode + " " + raw);
                if (System.out.checkError()) break;
                Thread.sleep(750);
            }
        } catch (Throwable e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            String msg = cause.getMessage();
            System.out.println("GEAR_ERROR stage=" + stage + " " + cause.getClass().getName() + (msg != null ? (": " + msg) : ""));
        } finally {
            System.exit(0);
        }
    }
}
