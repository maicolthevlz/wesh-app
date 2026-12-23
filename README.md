# WESH

Mensajería para hablar con las personas que tienes cerca **sin internet**: sin Wi-Fi del router, sin datos móviles y sin cuenta ni número de teléfono.

<img src="docs/screenshots/banner.png" alt="WESH" width="720">

<img src="docs/screenshots/bienvenida.png" alt="Pantalla de bienvenida" width="300">

## Qué hace

- **Chat cifrado de extremo a extremo** entre teléfonos cercanos, con contactos verificados por código QR.
- **Varias rutas sin internet:** Bluetooth Low Energy, Wi-Fi Direct y red local (LAN). La app elige la ruta disponible.
- **Llamadas de voz y video** directas entre dos teléfonos (audio Opus).
- **Zonas:** chats de grupo locales; quien entra tarde recibe el historial reciente de los demás miembros.
- **Archivos, notas de voz y mensajes programados.**
- **Safe:** puntos de encuentro, SOS y ubicación en vivo temporal con contactos de emergencia, sobre un mapa sin conexión (datos de Natural Earth, dominio público). Se pueden importar calles en GeoJSON.

## Tecnología

JavaScript (módulos ES, sin framework) · Capacitor 8 · Android nativo en Kotlin (BLE, Wi-Fi Direct, servicios en primer plano, llamadas) · SQLite · `node:test` y JUnit.

## Estructura

| Ruta | Qué es |
|---|---|
| `src/` | Interfaz y lógica de la app (chat, radar, Safe, llamadas) |
| `android/` | Proyecto Android y código nativo Kotlin |
| `native/` | Migraciones SQLite y sus pruebas |
| `tests/` | Pruebas de JavaScript |

## Ejecutar

```bash
npm ci
npm test              # pruebas de JavaScript
npm run android:sync  # compila la web y sincroniza con Android
```

Requisitos para Android: JDK 21 y Android SDK 36.

El servicio en la nube opcional (respaldo cifrado) no forma parte de este repositorio: la app funciona completa sin él.

## Probarla

Descarga **WESH-1.0.0-beta.apk** desde [Releases](../../releases). Es una beta de prueba firmada con certificado de depuración, no una versión publicada en Google Play.

---

© 2026 Michael Velásquez. Código publicado como portafolio; todos los derechos reservados.
