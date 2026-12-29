// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata;

import androidx.activity.result.contract.ActivityResultContract;
import androidx.annotation.Nullable;

/** Esta variante no incluye ZXing: Nivela ofrece escribir el código a mano. */
public final class NivelaQr {
    private NivelaQr() { }

    @Nullable
    public static ActivityResultContract<String, String> contract() {
        return null;
    }

    @Nullable
    public static ActivityResultContract<String, String> barcode() {
        return null;
    }
}
