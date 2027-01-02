// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;

import androidx.activity.result.contract.ActivityResultContract;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Consumer;

/** Escáner de QR y códigos de barras para Nivela. Las variantes sin ZXing tienen su propia copia, que devuelve null. */
public final class NivelaQr {
    private NivelaQr() { }

    /** Recibe el texto de ayuda y devuelve lo leído de un QR, o null si se canceló. */
    @Nullable
    public static ActivityResultContract<String, String> contract() {
        return scanner(Collections.singletonList(ScanOptions.QR_CODE));
    }

    /** Recibe el texto de ayuda y devuelve el código de la caja de un sensor o de un medidor, o null si se canceló. */
    @Nullable
    public static ActivityResultContract<String, String> sensor() {
        return scanner(Arrays.asList(ScanOptions.DATA_MATRIX, ScanOptions.QR_CODE));
    }

    /**
     * El escáner de Google lee mejor los códigos diminutos de los sensores, pero no está en todos los teléfonos:
     * con {@code missing} hay que usar {@link #sensor()}.
     */
    public static void google(@NonNull Activity activity, @NonNull Consumer<String> found, @NonNull Runnable missing) {
        if (!Natives.getGoogleScan()) {
            missing.run();
            return;
        }
        try {
            GmsBarcodeScanning.getClient(activity, new GmsBarcodeScannerOptions.Builder()
                            .setBarcodeFormats(Barcode.FORMAT_DATA_MATRIX, Barcode.FORMAT_QR_CODE).build())
                    .startScan()
                    .addOnSuccessListener(code -> found.accept(code.getRawValue()))
                    .addOnCanceledListener(() -> found.accept(null))
                    .addOnFailureListener(e -> missing.run());
        } catch (Throwable e) {
            missing.run();
        }
    }

    /** Recibe el texto de ayuda y devuelve el código de barras de un producto, o null si se canceló. */
    @Nullable
    public static ActivityResultContract<String, String> barcode() {
        return scanner(ScanOptions.PRODUCT_CODE_TYPES);
    }

    /** Genera un código QR en blanco y negro, o null si no se pudo codificar. */
    @Nullable
    public static Bitmap encodeQr(@NonNull String content, int sizePx) {
        if (content.isEmpty() || sizePx <= 0) return null;
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.MARGIN, 1);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            BitMatrix matrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints);
            int w = matrix.getWidth();
            int h = matrix.getHeight();
            int[] pixels = new int[w * h];
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    pixels[row + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
                }
            }
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.setPixels(pixels, 0, w, 0, 0, w, h);
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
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
