# Nivela para Wear OS

App propia para el reloj. Sustituye a la clásica de Juggluco (`wear` y `small` de `:phone`), retirada el 2027-01-01.
Recibe las lecturas y las alarmas del teléfono: cifra grande al abrir; al bajar, la gráfica, el día y, si no está puesta, la esfera; registrar al deslizar de derecha a izquierda (sin botón, lo pidió el usuario) y alarma a pantalla completa. La esfera «Aro» está en `app/face`.

El reloj del usuario es un **Samsung Galaxy Watch Ultra** (Wear OS, pantalla redonda de 480×480).

## Qué hay

| Archivo | Para qué |
|---|---|
| `build.gradle` | Módulo `:watch`. Kotlin y Compose para reloj, sin C++ ni nada de `:phone` |
| `Glucose.kt` | Lectura, alarma y reglas de zonas; lee lo que manda el teléfono |
| `Link.kt` | Recibe con la app cerrada (`LinkService`), guarda lo último y manda «Silenciar» |
| `Ringer.kt` | Vibración, notificación y apertura de la alarma |
| `AlarmActivity.kt` | La alarma, con la animación de `ui/Bedside.kt` |
| `WatchActivity.kt`, `Chart.kt` | La cifra y la gráfica |
| `Today.kt`, `FacePage.kt` | El día desde medianoche, y el aro con cómo ponerlo |
| `Events.kt` | Las marcas de comida, insulina y ejercicio de la gráfica |
| `LogActivity.kt`, `Logbook.kt` | Registrar, y lo que espera a que el teléfono lo reciba |
| `Dial.kt`, `Counter.kt` | La cantidad: se gira el borde desde cualquier punto o la corona, y los dígitos ruedan. Sin relleno de color, lo pidió el usuario |
| `Foods.kt` | La lista de comidas y su buscador |
| `Ring.kt`, `Complications.kt` | Lo que se ve en las esferas |
| `Theme.kt` | Colores, letra y curvas de movimiento, con los mismos valores que `ui/Theme.kt` |

En el teléfono: `data/WatchLink.kt` manda, `alarm/WatchListenerService.kt` recibe y `data/WatchDiary.kt` guarda los registros.

```sh
cd app
./gradlew :watch:assembleDebug    # watch/build/outputs/apk/debug/watch-debug.apk
```

## Lo que no se puede cambiar

- **Mismo `applicationId` (`com.dawnt.nivela`) y misma firma que la app del teléfono.** Wear OS no deja que se hablen si no coinciden:
  debug con debug y release con release. Si el reloj aún tiene la app clásica de Juggluco, hay que quitarla antes: no caben las dos.
- **`versionCode` único y siempre hacia arriba.** El teléfono va por 939 y esta por 941; el 940 lo usó la app clásica del reloj, ya retirada.
- No instalar nada en su teléfono ni en su reloj sin preguntarle.

## Cómo se hablan

| Ruta | Sentido | Qué lleva |
|---|---|---|
| `/nivela/glucose` | teléfono → reloj | Última lectura, rango, 24 h de curva cada 5 min, la proyección y el día desde medianoche (zonas, mínima, promedio y máxima) |
| `/nivela/alarm` | teléfono → reloj | La alarma que suena, o que ya no suena ninguna |
| `/nivela/foods` | teléfono → reloj | Comidas: primero favoritas, registradas y propias; después, todos los alimentos sencillos. Un producto de tienda solo va si se usa |
| `/nivela/events` | teléfono → reloj | Comida, insulina y ejercicio de las últimas 24 h, los registrara quien los registrara |
| `/nivela/silence` | reloj → teléfono | La alarma que se silenció |
| `/nivela/log/<id>` | reloj → teléfono | Un registro: comida, insulina o ejercicio |
| `/nivela/unlog/<id>` | reloj → teléfono | Quitar ese registro, recién hecho o de antes, aunque se hiciera en el teléfono |
| `/nivela/ok` | teléfono → reloj | La ruta que ya atendió; el reloj la borra |

- Un ejemplo de cada dato está en `src/test/resources`. Lo leen las pruebas de los dos lados: si cambia el formato, fallan las dos.
- **Un registro no se pierde ni se repite.** Es un dato, no un mensaje: espera en el reloj hasta que el teléfono contesta. El
  teléfono (`data/WatchDiary.kt`) recuerda los últimos 200 que atendió, así que da igual que llegue dos veces o después de deshacerlo.
- **Quitar un registro viejo:** en la gráfica, tocar su icono y luego «Quitar» dos veces. La gráfica llega a 24 h.
- **Lo registrado en el reloj sale en la gráfica al momento**, sin esperar al teléfono: `merged` lo junta con lo que manda él por su id.
- Decide el teléfono: el reloj no calcula alarmas. Suena el teléfono, vibra el reloj, y silenciar en uno calla los dos.
- **La alarma se abre desde `LinkService` y no más tarde.** Android no deja abrir pantallas con la app cerrada, salvo mientras
  Play Services tiene enlazado ese servicio (`BAL_ALLOW_PERMISSION` en el registro). No hace falta ningún permiso especial.
- **La vibración la pide la app.** En el emulador, Wear OS no hizo vibrar la notificación aunque su canal lo pide. Se para desde el
  mismo contexto que la empezó; si no, sigue.

Para probar sin teléfono, la versión debug trae `DebugReceiver`, que mete un dato por Play Services. En Wear OS 5.1 (emulador) la
alarma se abre sola con la pantalla encendida y apagada.

## La esfera

`app/face` es Watch Face Format 1: solo recursos, en otro paquete porque Wear OS no admite una esfera dentro de una app. La hora y la
fecha las pone ella; el aro, la cifra y el estado los dibuja `Ring.kt` y se los da `RingSource` como una imagen de complicación.

- `SAFE_WATCH_FACES` en el manifiesto de `:watch` deja que esa esfera se llene sin pedir permiso. Lleva el nombre de su paquete.
- La esfera se actualiza en cuanto cambian la cifra o la flecha, y si no, cada 5 minutos (`FaceUpdates`). Google aconseja no pasar de una
  vez cada 5 minutos de media, por la batería; el usuario pidió que no fuera por detrás de la medición.
- En reposo, la esfera solo se redibuja al cambiar el minuto, aunque el dato ya haya llegado (medido en el emulador, Wear OS 5.1): una
  lectura puede tardar hasta un minuto en verse. Con la pantalla encendida tarda menos de un segundo.
- A los 15 minutos sin lecturas, la cifra pasa a «--» sola.
- Sin lecturas, las marcas de hace más de 11 h y media se quitan solas: `planAging` vuelve a pedir el dibujo cada media hora.
- La página de la esfera no lleva botón: una app solo puede cambiar la esfera con [Watch Face Push](https://developer.android.com/training/wearables/watch-face-push)
  (Wear OS 6, una sola vez y solo con las esferas que instala ella).
- Esa página solo sale si el aro no está puesto. Wear OS no dice qué esfera hay, pero avisa a `RingSource` cuando una empieza o deja de
  enseñar el aro (`Store.ringWorn`). Si otra esfera lo usa como complicación, la página también se oculta.
- `NumberSource` da la cifra y su flecha a cualquier otra esfera.
- Al tocar `watchface.xml`, pasarle el [validador de Google](https://github.com/google/watchface/releases): `java -jar wff-validator.jar 1 …`

Para verla en un emulador: `adb shell am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation set-watchface --es
watchFaceId com.dawnt.nivela.face`

## Qué falta, por orden

- [ ] Comprobar con su teléfono y su reloj: que llegan las lecturas, que silenciar en el reloj calla el teléfono y que la alarma no
  sale dos veces (Wear OS también copia al reloj las notificaciones del teléfono).
- [x] Un registro del reloj entra al diario del teléfono y deshacer lo quita, comprobado en sus equipos.
- [ ] Comprobar en sus equipos que un registro viejo se quita desde la gráfica.

Diseño aprobado de todo lo anterior: https://claude.ai/artifact/US121AyVjwJ79f8yFHXCvh

Colores, zonas y reglas de la glucosa: `dev.dawnt.nivela.ui.Theme` y `dev.dawnt.nivela.domain` en `:phone`. Conviene copiar lo poco que haga falta:
depender de `:phone` traería el motor entero.

La 1.7 de Wear Compose pide `compileSdk 37`; con el 36 de toda la app, la última que sirve es la 1.6.

## Documentación oficial

- [Compose en Wear OS](https://developer.android.com/training/wearables/compose)
- [Data Layer](https://developer.android.com/training/wearables/data/overview)
- [Complicaciones](https://developer.android.com/training/wearables/complications/exposing-data)
- [Empaquetado y versiones](https://developer.android.com/training/wearables/packaging)
