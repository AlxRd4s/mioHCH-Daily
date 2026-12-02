# HCH Daily

Reproductor de la señal en vivo de HCH Televisión para Android TV (y también
para teléfonos y tablets).

## Cómo funciona

La app tiene dos modos de carga:

1. **Reproductor directo (por defecto).** Carga solo el reproductor de
   Dailymotion que usa `hch.tv`, sin la portada, las noticias ni la analítica
   del sitio. Arranca en segundos y gasta bastante menos memoria.
2. **Sitio completo.** Carga `https://hch.tv/#en-vivo` y deja el área del vivo
   a pantalla completa. Se usa como respaldo automático si el reproductor
   directo falla, y se puede abrir manualmente con el botón **MENU**.

En ambos modos la app vigila la reproducción:

- Si se cae la red, reintenta con espera progresiva (2 s, 4 s, 8 s… hasta
  30 s) y **nunca deja de reintentar** mientras está en primer plano.
- Si el video se congela, no descarga segmentos o el `<video>` no avanza,
  reinicia solo el reproductor (o recarga la señal) sin cerrar la app.
- Si el proceso del WebView muere por falta de memoria, lo recrea.
- Al volver de un segundo plano largo, recarga la señal.
- Si el reproductor directo falla repetidamente, pasa solo a la web completa.

No se bloquean los anuncios del canal: solo se omite la analítica de Google
(`googletagmanager.com` / `google-analytics.com`) para ahorrar CPU y red.

## Controles del control remoto

| Tecla | Acción |
| --- | --- |
| **MENU** / **INFO** | Alterna entre reproductor directo y sitio completo |
| **OK** | Reintenta si se muestra la capa de error; si no, controla el reproductor |
| **PLAY** / **PLAY/PAUSE** | Reanuda la reproducción |
| **ATRÁS** | Sale de la app (en modo sitio navega atrás dentro del sitio) |

## Compilar e instalar

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Para una versión de distribución:

```bash
./gradlew :app:assembleRelease
```

El APK de release queda en `app/build/outputs/apk/release/`. Recuerda firmarlo
con tu keystore desde Android Studio o con `apksigner`.

## Configuración

Las URLs, los tiempos de vigilancia y los reintentos están como constantes al
inicio de `app/src/main/java/com/hch/hchdaily/MainActivity.kt`.

- `PLAYER_URL`: embed directo de Dailymotion.
- `SITE_URL`: web completa usada como respaldo.
- `MAX_PLAYER_FAILURES`: fallos del embed antes de pasar a la web.
- `WATCHDOG_INTERVAL_MS`, `MEDIA_STALL_TIMEOUT_MS`, `NO_MEDIA_TIMEOUT_MS`:
  frecuencia y umbrales de la vigilancia.

## Requisitos

- Android 5.0 (API 23) o superior.
- WebView actualizado (en Android TV conviene mantenerlo al día desde
  Play Store).
- Conexión a Internet estable.
