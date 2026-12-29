// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata;

import android.content.Context;
import android.content.Intent;

import androidx.activity.result.contract.ActivityResultContract;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;

/** Escáner de QR para Nivela. Las variantes sin ZXing tienen su propia copia, que devuelve null. */
public final class NivelaQr {
    private NivelaQr() { }

    /** Recibe el texto de ayuda y devuelve lo leído, o null si se canceló. */
    @Nullable
    public static ActivityResultContract<String, String> contract() {
        return new ActivityResultContract<String, String>() {
            private final ScanContract scan = new ScanContract();

            @NonNull
            @Override
            public Intent createIntent(@NonNull Context context, String prompt) {
                return scan.createIntent(context, new ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setCaptureActivity(MyCaptureActivity.class)
                        .setOrientationLocked(false)
                        .setBeepEnabled(false)
                        .setPrompt(prompt));
            }

            @Override
            public String parseResult(int resultCode, @Nullable Intent intent) {
                return scan.parseResult(resultCode, intent).getContents();
            }
        };
    }
}
