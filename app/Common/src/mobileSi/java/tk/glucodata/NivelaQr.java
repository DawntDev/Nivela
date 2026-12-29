// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata;

import android.content.Context;
import android.content.Intent;

import androidx.activity.result.contract.ActivityResultContract;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;

import java.util.Collection;
import java.util.Collections;

/** Escáner de QR y códigos de barras para Nivela. Las variantes sin ZXing tienen su propia copia, que devuelve null. */
public final class NivelaQr {
    private NivelaQr() { }

    /** Recibe el texto de ayuda y devuelve lo leído de un QR, o null si se canceló. */
    @Nullable
    public static ActivityResultContract<String, String> contract() {
        return scanner(Collections.singletonList(ScanOptions.QR_CODE));
    }

    /** Recibe el texto de ayuda y devuelve el código de barras de un producto, o null si se canceló. */
    @Nullable
    public static ActivityResultContract<String, String> barcode() {
        return scanner(ScanOptions.PRODUCT_CODE_TYPES);
    }

    private static ActivityResultContract<String, String> scanner(Collection<String> formats) {
        return new ActivityResultContract<String, String>() {
            private final ScanContract scan = new ScanContract();

            @NonNull
            @Override
            public Intent createIntent(@NonNull Context context, String prompt) {
                return scan.createIntent(context, new ScanOptions()
                        .setDesiredBarcodeFormats(formats)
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
