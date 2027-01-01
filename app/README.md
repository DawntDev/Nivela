# Nivela para Android

App del teléfono, app del reloj y su esfera. El motor que habla con los sensores es el de [Juggluco](https://github.com/j-kaltes/Juggluco), de Jaap Korthals Altes (GPLv3). Se está sustituyendo por `core/` (Rust); lo que falta está en la Fase 4.5 de [TODO.md](../TODO.md).

## Módulos

| Carpeta | Qué es |
|---|---|
| `Common/` | App del teléfono (`com.dawnt.nivela`) |
| `Watch/` | App para Wear OS. Ver [Watch/README.md](Watch/README.md) |
| `Face/` | Esfera del reloj, solo recursos |

## Dónde está cada cosa en `Common/src`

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

Hacen falta el SDK de Android con el NDK y el CMake que indica `Common/build.gradle`, ICU instalado en la computadora y los submódulos:

```sh
git submodule update --init
cd app
./gradlew :Common:assembleMobileLibre3SiDexGoogleDebug    # la que se instala en el teléfono
./gradlew :Common:testMobileLibre3SiDexGoogleDebugUnitTest    # pruebas; compila core/ con Docker
```

`-Pabi=arm64-v8a` compila solo para 64 bits y tarda menos.

El repositorio no incluye las bibliotecas cerradas de los fabricantes que usa Juggluco para algunos sensores (`libcalibrate.so`, `libcalibrat2.so`, `libCALCULATION.so` y `libnative-*.so`). La app compila sin ellas. Salen del APK de Juggluco y van en `Common/src/main/jniLibs/<abi>/` las dos primeras y en `Common/src/mobileSi/jniLibs/<abi>/` las demás.
