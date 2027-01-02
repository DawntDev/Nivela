# Nivela para Android

App del teléfono, app del reloj y su esfera. El motor que habla con los sensores es el de [Juggluco](https://github.com/j-kaltes/Juggluco), de Jaap Korthals Altes (GPLv3). Se está sustituyendo por `core/` (Rust); lo que falta está en la Fase 4.5 de [TODO.md](../TODO.md).

## Módulos

| Carpeta | Qué es |
|---|---|
| `phone/` | App del teléfono (`com.dawnt.nivela`) |
| `watch/` | App para Wear OS. Ver [watch/README.md](watch/README.md) |
| `face/` | Esfera del reloj, solo recursos |

## Dónde está cada cosa en `phone/src`

| Carpeta | Qué tiene |
|---|---|
| `mobile/java/dev/dawnt/nivela/` | **La app Nivela**: `ui/`, `data/`, `domain/`, `alarm/` y `widget/` |
| `mobile/java/tk/glucodata/NivelaBridge.kt` | El único puente entre Nivela y el motor |
| `mobile/java/uniffi/`, `mobile/jniLibs/` | `nivela-core` compilado. No se edita: lo genera `core/scripts/build-android.sh` |
| `testMobile/` | Pruebas de la app |
| `main/java/`, `mobile/java/tk/glucodata/` | Motor y pantallas clásicas de Juggluco |
| `main/cpp/` | Motor de Juggluco en C++ (`libg.so`) |
| `libre3/`, `dex/`, `mobileSi/` | Sensores de la versión completa: Libre 3, Dexcom y otros, Sibionics |
| `libreOld/`, `nodex/`, `nosi/`, `mobileNosi/` | Lo mismo, vacío o reducido, para la versión solo con Libre 2 |

## Compilar

Hacen falta el SDK de Android con el NDK y el CMake que indica `phone/build.gradle`, ICU instalado en la computadora y los submódulos:

```sh
git submodule update --init
cd app
./gradlew :phone:assembleMobileLibre3SiDexGoogleDebug    # la que se instala en el teléfono
./gradlew :phone:testMobileLibre3SiDexGoogleDebugUnitTest    # pruebas; compila core/ con Docker
```

`-Pabi=arm64-v8a` compila solo para 64 bits y tarda menos.

### Firma

El teléfono, el reloj y la esfera llevan la misma clave, que está en `.secrets/` (fuera de git): `nivela.keystore` y `nivela-signing.properties`, con `storePassword` y `keyAlias`. La configuración está en `signing.gradle`. Sin esos archivos solo se pueden instalar las versiones de prueba, firmadas con la clave de depuración de tu computadora, y las de `release` salen sin firmar.

### Publicar una versión

1. Cambia `versionName` en `phone/build.gradle`, `watch/build.gradle` y `face/build.gradle`: las tres llevan el mismo número. Sube también cada `versionCode`.
2. Sube la etiqueta `app-vX.Y.Z`.

GitHub (`.github/workflows/app-release.yml`) pasa las pruebas, compila y firma las tres, y las publica en Releases. Solo publica si el commit ya está en `master`. La clave son los secretos `NIVELA_KEYSTORE_BASE64` y `NIVELA_KEYSTORE_PASSWORD`, los mismos de la Mesh.

Las claves de Dexcom Clarity son el secreto `NIVELA_CLARITY_KEYS_BASE64`: el archivo `clarity.mat` en base64. Sin él, GitHub no compila los APK. Para compilar en tu computadora, pon el archivo en `phone/src/mobile/assets/clarity.mat`; git lo ignora.

El repositorio no incluye las bibliotecas cerradas de los fabricantes que usa Juggluco para algunos sensores (`libcalibrate.so`, `libcalibrat2.so`, `libCALCULATION.so` y `libnative-*.so`). La app compila sin ellas. Salen del APK de Juggluco y van en `phone/src/main/jniLibs/<abi>/` las dos primeras y en `phone/src/mobileSi/jniLibs/<abi>/` las demás.
