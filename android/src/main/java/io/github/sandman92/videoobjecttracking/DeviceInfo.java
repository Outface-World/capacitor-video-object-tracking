package io.github.sandman92.videoobjecttracking;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The API's {@code DeviceInfo} on Android. */
final class DeviceInfo {

    private DeviceInfo() {}

    static JSONObject read(Context context) throws JSONException {
        JSONObject info = new JSONObject()
            .put("platform", "android")
            .put("model", (Build.MANUFACTURER + " " + Build.MODEL).trim())
            .put("memoryBytes", memoryBytes(context))
            .put("osVersion", Build.VERSION.RELEASE);
        String chip = chip();
        if (chip != null) info.put("chip", chip);
        return info.put(
            "accelerators",
            new JSONArray()
                .put(accelerator(Accelerators.GPU, LiteRtRunner.gpuOffered() ? "available" : "not-available"))
                .put(accelerator(Accelerators.CPU, "available"))
                // The plugin runs no model on an NPU, whether the device has one or not.
                .put(accelerator("npu", "not-supported"))
        );
    }

    private static JSONObject accelerator(String name, String state) throws JSONException {
        return new JSONObject().put("accelerator", name).put("state", state);
    }

    /** The chip's maker and model, which Android names from Android 12; null before, or where it does not know. */
    private static String chip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        String maker = known(Build.SOC_MANUFACTURER);
        String model = known(Build.SOC_MODEL);
        if (maker == null && model == null) return null;
        return ((maker == null ? "" : maker) + " " + (model == null ? "" : model)).trim();
    }

    private static String known(String value) {
        return value == null || value.isEmpty() || Build.UNKNOWN.equals(value) ? null : value;
    }

    private static long memoryBytes(Context context) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        return memory.totalMem;
    }
}
