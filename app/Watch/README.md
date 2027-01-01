# Nivela para Wear OS

App propia para el reloj, aparte de la clásica de Juggluco. **Solo está la estructura:** se abre y dice que aún no recibe datos.
Esta nota es para quien la continúe.

El reloj del usuario es un **Samsung Galaxy Watch Ultra** (Wear OS, pantalla redonda de 480×480).

## Qué hay

| Archivo | Para qué |
|---|---|
| `build.gradle` | Módulo `:Watch`. Kotlin y Compose para reloj, sin C++ ni nada de `:Common` |
| `src/main/AndroidManifest.xml` | Declara que es de reloj y que necesita el teléfono |
| `.../watch/WatchActivity.kt` | La única pantalla |

```sh
cd app
./gradlew :Watch:assembleDebug    # Watch/build/outputs/apk/debug/Watch-debug.apk
```

## Lo que no se puede cambiar

- **Mismo `applicationId` (`com.dawnt.nivela`) y misma firma que la app del teléfono.** Wear OS no deja que se hablen si no coinciden:
  debug con debug y release con release. Por eso no puede estar instalada a la vez que la clásica (`wear*`) en el mismo reloj.
- **`versionCode` único y siempre hacia arriba.** El teléfono va por 939, las variantes clásicas de reloj por 940 y esta por 941.
- **`wear` y `small` de `:Common` se quedan** hasta que esta funcione en el reloj del usuario y él diga que se quiten.
- No instalar nada en su teléfono ni en su reloj sin preguntarle.

## Cómo llevar la glucosa al reloj

1. **En el teléfono**, publicar cada lectura nueva de `GlucoseHub` (`app/Common/src/mobile/java/dev/dawnt/nivela/data/GlucoseHub.kt`) con
   `DataClient`, marcada como urgente (`setUrgent()`): sin eso, el sistema la puede retrasar para ahorrar batería. Debe llevar la hora, los mg/dL,
   la flecha, el cambio, la unidad, el rango objetivo y las últimas horas para la gráfica. `play-services-wearable` ya está en `:Common`.
2. Usar una ruta propia, como `/nivela/glucose`, para no cruzarse con las de Juggluco (`/data`, `/netinfo`, `/settings`…), que atiende
   `tk.glucodata.MessageReceiver`.
3. **En el reloj**, recibirla con `WearableListenerService`, que funciona con la app cerrada, y guardar la última.

## Qué falta, por orden

- [ ] Recibir y guardar las lecturas.
- [ ] Pantalla con la cifra, la flecha, el cambio y la hora. Una lectura de más de 15 minutos no se muestra como actual.
- [ ] Gráfica de las últimas horas.
- [ ] Alarmas con vibración. Decidir con el usuario si suenan en los dos equipos, y que posponer en uno valga para el otro.
- [ ] Complicación, para ver la glucosa en cualquier esfera (`SuspendingComplicationDataSourceService`).
- [ ] Quitar `wear` y `small` de `:Common`, con su permiso.

Colores, zonas y reglas de la glucosa: `dev.dawnt.nivela.ui.Theme` y `dev.dawnt.nivela.domain` en `:Common`. Conviene copiar lo poco que haga falta:
depender de `:Common` traería el motor entero.

La 1.7 de Wear Compose pide `compileSdk 37`; con el 36 de toda la app, la última que sirve es la 1.6.

## Documentación oficial

- [Compose en Wear OS](https://developer.android.com/training/wearables/compose)
- [Data Layer](https://developer.android.com/training/wearables/data/overview)
- [Complicaciones](https://developer.android.com/training/wearables/complications/exposing-data)
- [Empaquetado y versiones](https://developer.android.com/training/wearables/packaging)
