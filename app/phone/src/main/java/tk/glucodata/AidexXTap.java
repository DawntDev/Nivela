// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata;

/**
 * Oye lo que pasa por la conexión de un sensor AiDEX X y lo que contestó el motor, para el modo sombra de Nivela. Corre en
 * el hilo de Bluetooth: tiene que ser breve. No puede cambiar nada de lo que hace el motor.
 */
public interface AidexXTap {
    void connected(String sensor, long sensorptr, boolean bonded);
    void key(String sensor, byte[] value);
    void sessionKey(String sensor, byte[] value, byte[] answer);
    void control(String sensor, byte[] value, byte[] answer, boolean bonded);
    /** ended: con este mensaje, el motor cerró la conexión. */
    void current(String sensor, byte[] value, boolean ended);
    void advert(String sensor, byte[] value);
    /** Se pidió desvincular el sensor, o borrarlo. */
    void leaving(String sensor, boolean clear);
}
