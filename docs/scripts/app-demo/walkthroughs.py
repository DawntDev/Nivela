"""Los recorridos de la app: qué se toca, cuánto se espera y dónde empieza cada capítulo."""
import json, os, urllib.request

PACKAGE = "com.dawnt.nivela"

# Servidor de prueba. PHONE_URL es la dirección que se escribe en el video.
SERVER = os.environ.get("NIVELA_DEMO_URL", "http://localhost:8088")
PHONE_URL = os.environ.get("NIVELA_DEMO_PHONE_URL", "http://192.168.1.50:8088")
SECRET = os.environ.get("NIVELA_DEMO_SECRET", "")


def tap(text, hold=1.5, **extra):
    return {"do": "tap", "value": text, "hold": hold, **extra}


def scroll(path, hold=1.2, **extra):
    return {"do": "scroll", "value": path, "hold": hold, **extra}


def swipe(path, hold=1.2, **extra):
    return {"do": "swipe", "value": path, "hold": hold, **extra}


def type_(value, hold=1.0, **extra):
    return {"do": "type", "value": value, "hold": hold, **extra}


def wait(seconds, **extra):
    return {"do": "wait", "hold": seconds, **extra}


def pair_code():
    request = urllib.request.Request(
        f"{SERVER}/api/nivela/devices/pair-code",
        data=json.dumps({"role": "phone", "label": "Teléfono de casa"}).encode(),
        headers={"api-secret": SECRET, "Content-Type": "application/json"},
    )
    with urllib.request.urlopen(request, timeout=10) as response:
        return json.load(response)["code"]


PAIRED = [tap("Emparejar sensor", 3.5), tap("Conectar", 8)]
UP, DOWN = (1750, 850), (850, 1750)

WALKTHROUGHS = {
    "app-sensor-onboarding": {
        "steps": [
            wait(1.2, chapter="Toca «Emparejar sensor»"),
            tap("Emparejar sensor", 4.2, chapter="Nivela busca por Bluetooth"),
            tap("Conectar", 7.5, chapter="Conecta tu sensor"),
            swipe("250 1000 860 960 1600", 1.6, chapter="Mira tu glucosa"),
            tap("12 h", 1.8),
            tap("3 h", 1.8),
            tap("Sensor", 3.0, last=True, chapter="Revisa cuánto le queda"),
        ],
    },
    "app-servidor-embebido": {
        "setup": PAIRED,
        "steps": [
            tap("Hogar", 2.6, last=True, chapter="Abre Hogar"),
            tap("Servidor en este teléfono", 3.2, chapter="Enciende el servidor"),
            scroll(UP, 4.0, chapter="Usa el QR o la dirección"),
            scroll(DOWN, 2.6, chapter="Comprueba que está activo"),
        ],
    },
    "app-vincular-homelab": {
        "setup": PAIRED,
        "steps": [
            tap("Hogar", 2.0, last=True, chapter="Abre Hogar"),
            tap("Vincular con QR", 2.6, chapter="Toca «Vincular con QR»"),
            tap("ES5XPY", 0.9, chapter="Escribe el código y la dirección"),
            type_(pair_code, 1.2),
            tap("nivela.example.com", 0.9),
            type_(PHONE_URL, 1.6),
            tap("Vincular", 3.4, last=True, chapter="Vincula"),
            tap("Listo", 3.2),
        ],
    },
    "app-mesita-alarmas": {
        "setup": PAIRED,
        "steps": [
            tap("Modo mesita", 4.5, chapter="Toca la luna"),
            tap("Salir", 1.8, chapter="Sal cuando quieras"),
            tap("Ajustes", 2.0, chapter="Revisa tus alarmas"),
            tap("Baja en camino", 1.6),
            scroll(UP, 1.4),
            tap("Campana", 1.8),
            scroll(UP, 1.4, chapter="Prueba una alarma"),
            tap("Probar alarma ahora", 4.5),
            tap("Silenciar", 2.4, last=True, chapter="Silénciala"),
            tap("Volver a Ajustes", 2.0, at=(540, 2205)),
        ],
    },
    "app-comidas": {
        "setup": PAIRED,
        "steps": [
            tap("Registrar", 1.8, chapter="Toca el botón +"),
            tap("Buscar un alimento", 1.6, chapter="Busca lo que comiste"),
            tap("Nombre, marca o código", 0.8),
            type_("tortilla", 1.6),
            tap("Tortilla de maíz", 1.8, chapter="Elige cuánto"),
            tap("Más", 0.7),
            tap("Más", 1.2),
            tap("Registrar 23", 3.2, chapter="Regístralo"),
        ],
    },
}
