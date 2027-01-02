// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata;

import android.app.Activity;
import android.graphics.Bitmap;

import androidx.activity.result.contract.ActivityResultContract;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.function.Consumer;

/** Esta variante no incluye ZXing: Nivela ofrece escribir el código a mano. */
public final class NivelaQr {
    private NivelaQr() { }

    @Nullable
    public static ActivityResultContract<String, String> contract() {
        return null;
    }

    @Nullable
    public static ActivityResultContract<String, String> sensor() {
        return null;
    }

    public static void google(@NonNull Activity activity, @NonNull Consumer<String> found, @NonNull Runnable missing) {
        missing.run();
    }

    @Nullable
    public static ActivityResultContract<String, String> barcode() {
        return null;
    }

    @Nullable
    public static Bitmap encodeQr(@NonNull String content, int sizePx) {
        return null;
    }
}
