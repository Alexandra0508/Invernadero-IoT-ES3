# Invernadero IoT — ES3 Integración Smart Devices

**Asignatura:** TI3042 · INACAP San Pedro de la Paz · 2026-2  
**Integrantes:** Alexandra Duran- Yerko Tapia 
**Versión:** Android 3.1-sqlite / firmware candidato NVS  
**Entrega:** 29/11/2026, 23:59 · Demostración: 02/12/2026 (9 min).

## 1. Sistema y arquitectura
Prototipo de monitoreo ambiental y control de ventilación e iluminación. ESP32 clásico lee DHT11 y LDR; Android recibe telemetría y envía órdenes mediante Bluetooth clásico SPP/RFCOMM. Firebase Authentication identifica al usuario y Realtime Database recibe el historial por HTTPS. El control local no depende de Internet; se necesita una sesión previamente iniciada.

![Esquema de conexiones](docs/esquema-arduino.svg)

| Módulo | Señal | Alimentación | Tierra | Estado físico |
|---|---|---|---|---|
| DHT11 | S → GPIO15 | 3V3 | GND | Probado |
| LDR | AO → GPIO34; DO libre | 3V3 | GND | Pendiente |
| Ventilador | IN+ → GPIO25; IN− → GPIO27 | 5 V, confirmar módulo | GND | Encendido/apagado probado; giro pendiente de confirmar |
| LED | S → GPIO26 | 3V3 | GND | Pendiente |

Usar distribución segura de alimentación, verificar compatibilidad lógica de 3,3 V y capacidad de fuente para el motor; no alimentar motor directamente desde GPIO ni conectar cargas de red eléctrica. El esquema representa el montaje previsto, no una fotografía de montaje completo.

## 2. Protocolo e integridad
JSON UTF-8 delimitado por LF, máximo 512 bytes por trama. El receptor acumula hasta LF y descarta JSON inválido y tramas excesivas hasta el siguiente delimitador. El firmware valida tipo CMD, comando, autorización, tipo y rango de parámetros antes de actuar.

| Dirección | Mensaje | Parámetros | Respuesta |
|---|---|---|---|
| App → ESP32 | AUTH | token privado | ACK / ERR |
| App → ESP32 | PING | ninguno; cada 4 s | ACK |
| App → ESP32 | MODE | value AUTO o MANUAL | ACK + DATA / ERR |
| App → ESP32 | VENT / LUZ | value entero 0 o 1; solo manual | ACK + DATA / ERR |
| App → ESP32 | SET_UMBRAL | value entero 10–50 °C | ACK + DATA / ERR |
| App → ESP32 | GET_DATA | ninguno | ACK + DATA |
| ESP32 → App | DATA | sensor_ok, temp, hum, ldr, mode, vent, light, threshold | Actualiza panel |
| ESP32 → App | HISTORY | id, temp, hum, ldr, uptime, dropped | HISTORY_ACK tras persistencia local |
| App → ESP32 | HISTORY_ACK | id de primera muestra pendiente | Retira muestra confirmada |
| ESP32 → App | ACK / ERR | cmd y estado / code | Confirmación o error |

Ejemplo: `{"type":"CMD","cmd":"VENT","value":1}` + LF. Pruebas negativas previstas: `{"type":"CMD","cmd":"NO_EXISTE"}` → UNKNOWN_CMD; `{"type":"CMD","cmd":"SET_UMBRAL","value":99}` → OUT_OF_RANGE. Ejecutar con sesión autorizada. No deben modificar el estado. JSON inválido → BAD_FRAME. ACK confirma estado lógico, no movimiento físico. DATA se emite cada 3 s sin solicitud. LDR es ADC 0–4095, no lux. El historial usa fecha de recepción Android; uptime no es hora absoluta del ESP32. En automático se activa ventilación por sensor inválido, temperatura mayor al umbral (28 °C inicial) o humedad superior a 75%; luz según ADC > 2000, pendiente de verificar polaridad física.

## 3. Seguridad y datos personales (ISO 27000)
- **Control de acceso:** Firebase Auth y reglas por UID, denegación por defecto, validación de campos y rangos. Evidencia reportada: seis pruebas del simulador (lectura/escritura sin autenticación denegadas, lectura propia permitida, lectura ajena denegada, escritura válida permitida, humedad 150 denegada).
- **Autorización del ESP32:** clave de 12–64 caracteres provisionada por USB, sin valor predeterminado. AUTH previo a órdenes; conexión autorizada comprobada en laboratorio. Rechazo de clave incorrecta pendiente de prueba explícita. No publicar token ni contraseña.
- **Confidencialidad:** socket RFCOMM seguro en Android, HTTPS para Firebase, permisos Bluetooth y consentimiento por usuario. Mediciones SQLite cifradas con AES-256-GCM y Android Keystore. UID, ID, fecha y bandera de sincronización no tienen cifrado adicional dentro de la base privada. No se verificó cifrado efectivo del enlace por captura ni cifrado NVS. SSP sin teclado/pantalla (`enableSSP(false,false)`) facilita vinculación, pero no ofrece comparación numérica contra intermediarios. No se afirma certificación ISO ni protección contra replay.
- Datos personales: correo de autenticación y UID identifican al usuario; Firebase gestiona contraseña. Mediciones ambientales y hora asociadas a UID pueden revelar patrones de uso. Se envían por Bluetooth datos ambientales, comandos y token; no correo ni contraseña Firebase. Se sincronizan mediciones por UID/ID. Una persona con acceso físico a flash o dispositivo comprometido podría acceder a secretos/metadatos. Limitar acceso, no publicar capturas con datos identificables y revocar credenciales comprometidas.

## 4. Reconexión y contingencia
Android reintenta con espera 1, 2, 4, 8 y 15 s (tope), restablece espera al conectar y conserva estado durante rotación mediante ViewModel. Tiempo límite de conexión 12 s, vigilancia de recepción 10 s y orden pendiente 8 s. ESP32 retorna a automático al perder sesión o tras 15 s sin actividad. No se garantiza funcionamiento de la app cerrada.

| Incidente | Respuesta |
|---|---|
| Bluetooth perdido | Aviso, controles no disponibles, reintento automático; ESP32 en automático |
| Internet perdido | Conservar historial local, reintentar al recuperar red |
| Sensor inválido | Indicar error; ventilación preventiva en automático |
| Cola llena | Conservar pendientes antiguos; registrar descarte de nuevas muestras |
| Clave incorrecta | Denegar autorización, solicitar revisión de clave por USB |
| Fallo de firmware nuevo | Conservar versión probada en laboratorio como respaldo; repetir validación antes de demo |

## 5. Almacenamiento temporal
**Android:** SQLiteOpenHelper, `mediciones.db`, tablas mediciones, recibidos, migraciones. Clave primaria UID/ID; hasta 500 muestras por usuario. Elimina primero muestras sincronizadas; si todas están pendientes, rechaza nuevas sin ACK. Los IDs de deduplicación se conservan y crecen con uso. Migración transaccional desde preferencias cifradas. Firebase usa ID estable y marca sincronizado tras respuesta del servidor. Reintento cada 15 s con panel abierto y al recibir historial. El panel muestra últimas 25. No se garantiza pérdida cero cuando se supera capacidad. Ver [pruebas SQLite](PRUEBAS_SQLITE.md).

**ESP32:** Preferences/NVS `historial_v1`, 60 registros válidos pendientes (aprox. 3 min desde vacío). Recuperación FIFO tras reinicio; HISTORY_ACK elimina únicamente la primera muestra coincidente. Si se llena conserva antiguas y descarta nuevas. Escritura por registro, no por cola completa; NVS distribuye desgaste. Hasta 28.800 inserciones y 28.800 eliminaciones lógicas/día a 3 s, no equivalentes a borrados físicos. Para operación continua evaluar frecuencia, escrituras agrupadas y vida útil. Persistencia nueva pendiente de compilación y prueba en placa. Ver [detalle flash](firmware/PRUEBAS_Y_FLASH.md).

## 6. Energía y compatibilidad
Estimación de diseño, no medición; P = V × I.

| Componente | V | mA | W | Base |
|---|---:|---:|---:|---|
| ESP32 | 3,3 | 130 | 0,429 | Espressif, TX BT/BLE típico 0 dBm |
| DHT11 | 3,3 | 1,5 | 0,00495 | Referencia provisional de sensor |
| LDR módulo | 3,3 | 20 | 0,066 | Supuesto de diseño |
| LED módulo | 3,3 | 20 | 0,066 | Supuesto de diseño |
| Motor DC 130 | 5 | 400 | 2,000 | Supuesto de diseño; depende de carga |
| Total | | | 2,56595 | Sin pérdidas/regulador ni picos de arranque |

Fuente verificada: [Espressif ESP32 Datasheet, sección 5.4](https://documentation.espressif.com/esp32_datasheet_en.html). Confirmar fichas exactas de los módulos restantes; no se conocen sus referencias completas. Prototipo alimentado por USB, sin batería real, por necesidad de conexión estable durante demostración. A modo ilustrativo, batería 3,7 V / 2000 mAh, eficiencia supuesta 85%: energía útil 6,29 Wh; autonomía con todos activos ~2,45 h, con ventilador 50% ~4,02 h. No dimensionar fuente con esta estimación: considerar corriente de arranque. Ahorro mediante control automático y telemetría espaciada; no Deep Sleep porque interrumpe Bluetooth.

| Android | Valor |
|---|---|
| minSdk | 26 (Android 8) |
| targetSdk / compileSdk | 37 / 37 |
| ABIs | Sin filtros explícitos; inspección del APK pendiente |
| Celular | Android 15/API 35: instalación e interfaz comprobadas |
| Tablet | Android 16/API 36: instalación, historial y uso offline reportados |

## 7. Compilar y ejecutar
Android: abrir raíz con `settings.gradle.kts` en Android Studio. Obtener `app/google-services.json` desde proyecto Firebase autorizado (archivo local excluido); sincronizar Gradle y ejecutar `gradlew.bat assembleDebug`. APK en `app/build/outputs/apk/debug/app-debug.apk`. APK de entrega: `apk/Invernadero_ES3_Final.apk` (agregar antes de publicar). Configurar Realtime Database en Firebase con `database.rules.json` revisando rutas existentes. Iniciar sesión y configurar URL `https://invernaderopi-default-rtdb.firebaseio.com` una vez por dispositivo. No se requieren credenciales de administrador en la app.

Arduino: abrir `firmware/InvernaderoESP32/InvernaderoESP32.ino`, seleccionar ESP32 Dev Module, Espressif 3.3.0, ArduinoJson 7.x, DHT sensor library y Adafruit Unified Sensor. Compilar, seleccionar puerto real, cargar. Monitor serie 115200, nueva línea: `SET_TOKEN <clave privada propia de 12–64 caracteres>` (no copiar literalmente los marcadores). Emparejar Invernadero-ESP32, seleccionar en app e ingresar clave. No borrar NVS salvo necesidad justificada. Probar actuadores primero en condiciones seguras.

## 8. Evidencias, resultados y qué no funcionó
25/11: versión anterior compilada y cargada en COM4; DHT11 registró 24,3 °C y 52,4 %; Bluetooth autorizado, ventilador controlado desde tablet, historial, funcionamiento offline, reconexión y sincronización reportados exitosos. Bloqueo RAV probable en PC personal, carga COM3 fallida resuelta cambiando USB/puerto, vinculación resuelta modificando SSP. No hubo cables/tiempo suficientes para probar LDR y LED; invertir entradas del motor no funcionó, se conserva conexión original.

28/11: Android SQLite compilado (68 tareas), APK instalado en Android 15 y 16; pruebas de apertura, sesión, historial y uso offline reportadas exitosas. No se comprobó recepción de nuevas muestras SQLite con ESP32. La prueba instrumental incluida no se ha ejecutado. El firmware NVS no se ha compilado ni probado físicamente. Adjuntar evidencias propias sin secretos ni datos personales en `docs/evidencias/`.

| Criterio | Estado |
|---|---|
| 3.1.1.1 / 3.1.1.2 | Implementados; pruebas negativas pendientes |
| 3.1.2.5 / 3.1.2.6 | Control y datos comprobados en versión previa; ERR pendiente |
| 3.1.3.8 / 3.1.3.9 | Telemetría comprobada en versión previa; rechazo explícito pendiente |
| 3.1.1.3 / 3.1.4.13 | Reconexión previa comprobada; plan documentado |
| 3.1.2.7 | SQLite compilado; integración y deduplicación extremo a extremo pendientes |
| 3.1.1.4 | NVS implementado; compilación y persistencia pendientes |
| 3.1.4.11 / 3.1.4.12 | Controles y límites documentados; pruebas parciales |
| 3.1.3.10 | Estimación preliminar; fichas exactas pendientes |
| 3.1.4.14 | Dos versiones probadas; ABIs pendientes |

## 9. Demostración (9 min)
2 min arquitectura y montaje; 3 min datos y control manual, comando inexistente y valor fuera de rango (cliente de prueba autorizado si la interfaz no permite órdenes inválidas); 2 min seguridad y datos personales; 2 min apagar/encender ESP32, aviso, reintento y recuperación de datos con hora. Repetir validación con APK y firmware candidatos antes de afirmar resultados de integración final.

## Evidencias de funcionamiento

Las siguientes evidencias corresponden a las pruebas realizadas durante la etapa de integración física del 25 de noviembre de 2026, utilizando la versión anterior a la incorporación de SQLite y almacenamiento persistente de mediciones en el ESP32.

### Conexión Bluetooth y monitoreo

Se estableció una conexión autorizada con el ESP32, recibiendo mediciones reales de temperatura y humedad. El sensor LDR no fue validado físicamente durante esta sesión.

<img src="docs/evidencias/conexion.jpg" width="350" alt="Conexión Bluetooth y telemetría">

### Reconexión automática

Ante la pérdida de conexión, la aplicación informa al usuario, deshabilita los controles y realiza nuevos intentos de conexión automáticamente.

<img src="docs/evidencias/reconexion.jpg" width="350" alt="Reconexión automática">

### Almacenamiento temporal

Se comprobó la visualización del historial de mediciones con fecha, hora y estado pendiente de sincronización durante la ausencia de Internet.

<img src="docs/evidencias/historial.jpg" width="350" alt="Historial de mediciones">

## Evidencias de seguridad en Firebase

Las pruebas fueron realizadas mediante el simulador de reglas de Firebase Realtime Database.

### Control 1: autenticación y control de acceso

Se verificó la restricción de accesos no autenticados y el aislamiento de las mediciones de cada usuario.

| Prueba | Resultado |
|---|---|
| Lectura sin autenticación | Denegada |
| Escritura sin autenticación | Denegada |
| Lectura de datos propios | Permitida |
| Lectura de datos de otro usuario | Denegada |

<p>
<img src="docs/evidencias/firebase-sin-auth.png" width="250" alt="Lectura sin autenticación">
<img src="docs/evidencias/firebase-escritura-denegada.png" width="250" alt="Escritura denegada">
</p>

<p>
<img src="docs/evidencias/firebase-lectura-propia.png" width="250" alt="Lectura propia permitida">
<img src="docs/evidencias/firebase-otro-usuario.png" width="250" alt="Lectura de otro usuario denegada">
</p>

### Control 2: validación e integridad de los datos

Las reglas de Firebase verifican la estructura, los tipos y los rangos de las mediciones antes de permitir su almacenamiento.

Se realizaron pruebas con mediciones válidas y con valores fuera del rango permitido, incluyendo una humedad del 150 %. Las capturas muestran los resultados de evaluación de las reglas.

<p>
<img src="docs/evidencias/firebase-validacion-correcta.png" width="250" alt="Validaciones correctas">
<img src="docs/evidencias/firebase-validacion-rechazada.png" width="250" alt="Validación rechazada">
</p>

Estos controles contribuyen a la confidencialidad e integridad de la información, siguiendo los principios de seguridad de la familia ISO 27000.

Las pruebas de integración física de las nuevas implementaciones SQLite y NVS quedan pendientes de validación.
