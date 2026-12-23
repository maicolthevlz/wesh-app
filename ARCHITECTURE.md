# Decisiones arquitectónicas

## ADR 001 · Integración incremental con Capacitor

La interfaz entregada es HTML, CSS y JavaScript sin framework. Se reutilizan sus estilos, iconos y animación del radar. El prototipo navegable queda en `prototype/` para comparar el diseño. El build incluye únicamente los módulos de producción y elimina la solicitud de fuentes remotas.

## ADR 002 · Límites de la plataforma

La interfaz solicita descubrimiento al puente nativo. La capa de presentación recibe candidatos efímeros. La asociación con una identidad WESH exigirá conexión y verificación antes de crear contactos o exponer mensajería. El origen web admite probar el perfil en un contexto seguro.

## ADR 003 · Identidad y persistencia

La huella local es SHA-256 de la clave pública P-256 en formato SPKI. La clave privada permanece en Android Keystore cuando se ejecuta Android. La vista web de desarrollo usa una clave Web Crypto no exportable en IndexedDB. Las claves locales no constituyen por sí solas un protocolo de autenticación ni cifrado de mensajes.

## ADR 004 · Entrega verificable

SQLite define el contrato durable de mensajería. El transporte futuro deberá autenticar al emisor y confirmar la persistencia antes de emitir un recibo. La UI actual solo expone perfil y descubrimiento.

## ADR 005 · Transporte directo autenticado

Wi-Fi Direct y LAN comparten el servicio de sesiones y el protocolo WESH 1 sobre sockets TLS mutuos. La selección de conexión es manual. Wi-Fi Direct toma el rol del sistema operativo. LAN permite elegir anfitrión y cliente. La interfaz consume eventos del plugin y mantiene una sola sesión por dispositivo. La lógica de texto y recibos queda separada del descubrimiento BLE. [Protocolo](docs/architecture/WESH-PROTOCOL.md)

## ADR 006 · Credencial TLS y persistencia

La credencial TLS delegada mantiene la huella de identidad al actualizar. El pin se introduce después de verificar la huella con el otro participante, sin autoridad central. Los cuerpos y la cola se persisten usando el almacén SQLite v2. La confirmación de entrega se genera después de persistir el mensaje. [Seguridad y amenazas](docs/architecture/SECURITY.md)

## ADR 007 · Motor directo reutilizable y servicio con consentimiento

`WeshSessionEngine` contiene el socket TLS, la persistencia y los recibos. El modo manual lo controla desde Capacitor. El servicio iniciado por el usuario mantiene su propia instancia para un contacto verificado. Se detiene con el control Pausar y no se reinicia desde arranque o cierre forzado. [Detalles de Nexus](docs/architecture/NEXUS.md)

## ADR 008 · Zonas privadas locales

Las zonas se almacenan en la migración SQLite v3. Sus notas usan AES-GCM y Android Keystore. Las zonas locales se identifican en la interfaz como propias del dispositivo. La sincronización requerirá membresía autenticada y recursos compartidos autorizados antes de ofrecer zonas conectadas.

## ADR 009 · Copias de zona sobre la cola autenticada

La primera función de intercambio usa el chat WESH 1, por lo que conserva el cifrado en tránsito y la cola de envío. El formato versionado de copia evita una conexión o un esquema nuevos. La importación verifica el mensaje entrante en SQLite y conserva una sola copia local por mensaje. [Protocolo y límites](docs/architecture/ZONE-SHARE.md)

## ADR 010 · BLE de largo alcance y diagnóstico acotado

Los anuncios legacy se mantienen y el segundo anuncio Coded es opcional. Se prueba escaneo extendido cuando el controlador lo admite. El fallback legacy y el descubrimiento solo receptor preservan funcionalidad cuando el controlador rechaza anuncios. La conexión GATT de Radar sirve para medir el enlace y exponer una marca de servicio fija. No interviene en el contenido privado. [Compatibilidad, política y límites](docs/architecture/RANGE.md)

## ADR 011 · Nexus 2.0 con presentaciones por código corto

Un solo motor administra los transportes mediante contratos comunes, un registro de personas sin duplicados y un planificador con histéresis. La selección manual pasa a Diagnóstico avanzado. Las personas nuevas se agregan con WESH Pair 1 sobre TLS sin pin, con un código de 6 dígitos que confirman ambos teléfonos. Los contactos se reconocen por una baliza HMAC rotativa cuyo secreto solo viaja dentro de sesiones autenticadas. Nexus usa ALPN `wesh/2` y conserva `wesh-relay/1`. [Nexus 2.0](docs/architecture/NEXUS-2.md)

## ADR 012 · Always On 2.0 por turnos

El motor de sesión mantiene una conexión autenticada a la vez. En lugar de varios motores que compitan por el puerto y la batería, el servicio reparte turnos entre todos los contactos de confianza tras un único consentimiento, con exclusiones por contacto,, con prioridad para la cola pendiente y espera exponencial ante fallos. La app y el servicio comparten Nexus con propietarios. En segundo plano no se aceptan presentaciones. [Always On 2.0](docs/architecture/NEXUS-2.md#always-on-20-bloque-b)
