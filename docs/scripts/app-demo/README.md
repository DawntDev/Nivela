# Videos de la app

Los recorridos se graban en la app real, dentro de un emulador. Lo único inventado es el sensor:
`demo-sensor.patch` lo agrega a una **copia** de la app. Nunca lo apliques en `app/`: mostraría una
glucosa falsa.

Necesitas el SDK de Android con un emulador **x86_64 de Android 15 o más nuevo** (ejecuta la app,
que es solo arm64), Java 21, `ffmpeg`, `rsync` y un servidor Nivela de prueba, vacío.

```bash
bash build-demo.sh                          # compila y muestra dónde quedó el APK
adb -s emulator-5554 install -r -g RUTA.apk

export NIVELA_DEMO_URL=http://localhost:8088        # el servidor de prueba, desde tu PC
export NIVELA_DEMO_PHONE_URL=http://10.0.2.2:8088   # el mismo, visto desde el emulador
export NIVELA_DEMO_SECRET=el-secreto-de-ese-servidor
python3 record_app.py --serial emulator-5554 --out /tmp/nivela-videos
bash transcode.sh /tmp/nivela-videos
```

`record_app.py` borra los datos de la app antes de cada toma, así que solo acepta emuladores. Junto a
cada video deja un `.json` con el segundo en que empieza cada capítulo: pásalos a
`src/data/nav.ts`. La app se pone en español sola.

Las portadas son imágenes sacadas de los propios videos. El video de la web se graba aparte, con
`pnpm record-videos`.
