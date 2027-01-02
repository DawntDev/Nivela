// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata;

/** Recibe cómo va desvincular o reiniciar un AiDEX X, desde cualquier hilo. */
public interface AidexXProgress {
    void postMessage(String message);
    void postFinished(String message,boolean success);
    /** Ya no queda nada por hacer: se puede cerrar. */
    void postCloser();
}
