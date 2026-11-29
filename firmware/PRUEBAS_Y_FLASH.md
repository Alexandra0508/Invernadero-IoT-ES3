# Almacenamiento persistente ESP32 — versión candidata

- NVS mediante Preferences, namespace `historial_v1`, separado del token. Hasta 60 registros válidos pendientes (menos si existen registros ilegibles reservados). Una muestra cada 3 s: aproximadamente 3 minutos de capacidad desde cola vacía. Cada registro conserva identificador de arranque, secuencia, orden, temperatura, humedad, ADC y uptime. El uptime no es fecha absoluta; Android asigna hora de recepción.
- Se escribe una clave por muestra válida, no se reescribe la cola completa. NVS distribuye el desgaste; no se escribe una muestra si la cola está llena. Al llenarse se conservan las antiguas y se descartan las nuevas, con contador de descartes de la sesión. Los errores de escritura se notifican por serie. No se garantiza ausencia de pérdida cuando se llena o falla la flash.
- Tras reiniciar, se recuperan los registros y se ordenan en FIFO. Se envía HISTORY con el mismo ID; solo se elimina al recibir HISTORY_ACK para el primero. La app puede reconocer reenvíos por ID. Si el ACK se pierde, se reenvía. El ACK confirma almacenamiento local, no Firebase.
- Desgaste: a 3 s hay hasta 28.800 inserciones y 28.800 eliminaciones lógicas por día si todas las lecturas son válidas y confirmadas. No equivale a igual número de borrados físicos. Esta configuración es para demostración breve; para uso permanente se debe evaluar vida útil, partición NVS, frecuencia de historial y estrategia de escrituras agrupadas. No se ha medido desgaste ni capacidad física efectiva.

## Prueba pendiente en placa
1. Compilar con ESP32 Dev Module, Espressif 3.3.0, ArduinoJson 7 y DHT/Adafruit. Verificar memoria.
2. Cargar sin borrar NVS; conectar DHT11 y mantener actuadores desconectados si no se verificó montaje.
3. Conectar por Bluetooth y comprobar datos y ACK. Desconectar Bluetooth sin quitar alimentación, esperar 20 s.
4. Cortar alimentación y volver a encender. Monitor serie 115200: verificar `NVS historial recuperado: N/60` con N mayor que cero.
5. Reconectar app y comprobar historial recuperado sin duplicados; esperar vaciado, reiniciar y comprobar que no se reenvían los IDs confirmados. Pueden existir nuevas mediciones posteriores.
6. Dejar sin Bluetooth más de 3 min para probar capacidad y descartes.

Versión no compilada ni validada en hardware. Mantener el ZIP recuperado de laboratorio como respaldo. No cambiar APK para esta prueba.
