# Nodo Mesh en ESP32

Un ESP32 que escucha los sensores cercanos y manda las lecturas directo a tu servidor, como cualquier otro nodo Mesh. Usa el mismo código que los demás (`core/src/mesh`).

Probado en un **ESP32 clásico de dos núcleos con 4 MB** (ESP32-D0WDQ6). En C3 y S3 no funciona todavía: son otros chips y necesitan su propia compilación.

## Preparar la placa

Los pasos explicados están en la [documentación](https://dawntdev.github.io/nivela/mesh#esp32). En corto:

Necesitas [uv](https://docs.astral.sh/uv/), la placa conectada por USB y dos archivos: `nivela-mesh-esp32-full.bin` y `nivela-esp32.py`. Vienen en las versiones de la Mesh posteriores a la 0.2.5; también puedes [compilarlos](#compilar).

```
uv run nivela-esp32.py flash nivela-mesh-esp32-full.bin
uv run nivela-esp32.py setup
```

`setup` muestra las redes que oye la placa y pide la clave, el servidor y un código de Mesh. Genera el código al final: caduca a los 5 minutos y sirve una vez. El nombre y la habitación se ponen en el panel.

- Solo ve redes de 2,4 GHz.
- Para cambiar de Wi-Fi, repite `setup` y deja el código vacío.
- Grabar de nuevo no borra la configuración.
- `uv run nivela-esp32.py log` muestra lo que va haciendo.
- En Linux tu usuario necesita permiso para usar el puerto USB.

La clave del Wi-Fi y el token se guardan sin cifrar: quien tenga la placa en la mano puede leerlos. Si la pierdes, revoca su acceso en el panel y cambia la clave del Wi-Fi.

## Actualizar

Desde el panel, como los demás nodos. La placa descarga la versión de GitHub, comprueba su suma SHA-256 y reinicia. Si la versión nueva no logra hablar con el servidor en 5 minutos, vuelve sola a la anterior.

## Cómo trabaja

| Núcleo | Qué hace |
|---|---|
| 0 | Bluetooth y lectura de los sensores |
| 1 | Wi-Fi y envío al servidor |

Sin red guarda hasta 64 lecturas, también si se reinicia, y las manda al volver. Los demás nodos guardan más: los límites de cada uno están en `core/src/mesh/limits.rs` y se eligen al compilar.

Solo escucha; nunca se conecta al sensor.

Si pasa 3 minutos sin oír ningún aparato Bluetooth, sea o no un sensor, la placa se reinicia. Si sigue sin oír nada, espera cada vez más antes del siguiente reinicio, hasta 1 hora. Las lecturas guardadas no se pierden. En `log` aparece como `NIVELA-NO-BLUETOOTH`.

## Compilar

```
bash mesh/esp32/build.sh
```

Compila dentro de Docker y deja en `mesh/esp32/build/` el archivo para actualizar y el de una placa nueva. La versión de `Cargo.toml` tiene que ser la misma que la de `mesh/Cargo.toml`.
