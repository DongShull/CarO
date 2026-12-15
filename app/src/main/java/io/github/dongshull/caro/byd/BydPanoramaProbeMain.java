package io.github.dongshull.caro.byd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Looper;

/** One read per authorized probe. No polling or writes. */
public final class BydPanoramaProbeMain {
    @SuppressLint("PrivateApi")
    public static void main(String[] args) {
        if (android.os.Process.myUid() != 2000) return;
        try {
            if (Looper.myLooper() == null) Looper.prepare();
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object main = thread.getMethod("systemMain").invoke(null);
            Object context = thread.getMethod("getSystemContext").invoke(main);
            Class<?> type = Class.forName("android.hardware.bydauto.panorama.BYDAutoPanoramaDevice");
            Object device = type.getMethod("getInstance", Context.class).invoke(null, context);
            for (String name : new String[]{"getPanoWorkState", "getPanoOutputState", "getPanoramaWorkState"}) {
                try {
                    Object value = type.getMethod(name).invoke(device);
                    System.out.println("AVM " + name + "=" +
                            (value instanceof Integer || value instanceof Boolean ? value : "unknown"));
                    return;
                } catch (NoSuchMethodException ignored) {
                    // Probe only names already used by the application monitor.
                }
            }
            System.out.println("AVM noGetter");
        } catch (Throwable error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            System.out.println("AVM error=" + cause.getClass().getName());
        } finally {
            System.exit(0);
        }
    }
}
