package dev.notune.transcribe;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;

import java.util.Arrays;

/** The same device and private-storage snapshot for setup and model selection. */
final class ModelDevice {
    private ModelDevice() {}

    static ModelRecommendation.DeviceProfile profile(Context context) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        boolean optimized = NativeLibraries.supportsOptimizedBackend();
        return new ModelRecommendation.DeviceProfile(
                Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a"),
                optimized, optimized, memory.totalMem, context.getFilesDir().getUsableSpace(), null);
    }
}
