# Casa Inteligente IoT

Proyecto desarrollado para integrar una aplicación Android con un microcontrolador ESP32 mediante Firebase.

## Tecnologías utilizadas

- ESP32
- Android Studio
- Kotlin
- Jetpack Compose
- Firebase Authentication
- Firebase Realtime Database
- Comunicación Serial USB mediante USB OTG
- AES-256-GCM
- HMAC-SHA256
- TLS/HTTPS

## Funcionalidades principales

- Monitoreo de temperatura y humedad.
- Medición de iluminación.
- Detección de movimiento mediante sensor PIR.
- Control manual y automático de actuadores.
- Control de iluminación.
- Control de ventilador.
- Sistema de alarma.
- Autenticación de usuarios.
- Gestión de usuarios y roles.
- Bloqueo de cuenta después de tres intentos fallidos.
- Recuperación de contraseña.
- Comunicación Serial bidireccional entre Android y ESP32.
- Reconexión automática ante pérdida de Wi-Fi.
- Almacenamiento temporal de lecturas en el ESP32.
- Sincronización automática de datos al recuperar la conexión.
- Persistencia offline en la aplicación Android.

## Seguridad

El sistema incorpora distintos mecanismos de seguridad:

- AES-256-GCM para cifrado e integridad de comandos.
- TLS/HTTPS para comunicaciones seguras con Firebase.
- HMAC-SHA256 para verificar la integridad de datos almacenados.
- Firebase Authentication para validación de credenciales.
- Control de acceso mediante roles.
- Reglas restrictivas de lectura y escritura en Firebase Realtime Database.

## Comunicación Serial

La aplicación Android puede conectarse directamente al ESP32 mediante USB OTG utilizando comunicación Serial a:

- 115200 baudios
- 8 bits de datos
- Sin paridad
- 1 bit de parada (8N1)

Se implementaron los comandos:

- `PING`
- `ESTADO`
- `BUFFER`

## Funcionamiento offline

Ante una pérdida de conexión, el ESP32 continúa leyendo los sensores y almacena temporalmente hasta 120 lecturas.

Cuando se restablece la conectividad, las lecturas pendientes se sincronizan automáticamente con Firebase.

La aplicación Android también utiliza persistencia local de Firebase para sincronizar operaciones pendientes cuando vuelve la conexión.

## Archivos sensibles

Por razones de seguridad, este repositorio no incluye credenciales ni claves privadas.

Se excluyeron archivos como:

- `AesSecrets.kt`
- `google-services.json`
- `local.properties`
- `secrets.h`

Estos archivos deben configurarse localmente para ejecutar el proyecto con un entorno Firebase propio.
