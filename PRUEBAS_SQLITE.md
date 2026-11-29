# Android 3.1 — SQLite (candidato)

- Base privada `mediciones.db`, tablas mediciones, recibidos y migraciones. Clave primaria (uid,id). Límite de 500 muestras por usuario; elimina únicamente muestras sincronizadas. Si todas están pendientes, rechaza nuevas muestras y no emite ACK. No garantiza ausencia de pérdida si se llena la cola del ESP32.
- Los valores de sensores se cifran con AES-256-GCM y clave Android Keystore. UID, ID, fecha de recepción y bandera de sincronización son metadatos sin cifrado adicional; la base completa no está cifrada. No se guarda token ni contraseña en SQLite.
- Migra las antiguas preferencias cifradas en una transacción por usuario; elimina los registros antiguos solo después del commit. Conserva configuración URL y consentimiento. La tabla de IDs recibidos no se poda automáticamente para reconocer reenvíos antiguos, por lo que crece con el uso.
- El protocolo Bluetooth no cambia: HISTORY_ACK después de guardar localmente. Firebase conserva ruta uid/id, y marca synced tras éxito de servidor. Reintento cada 15 segundos mientras el panel está abierto; no es sincronización en segundo plano con app cerrada.
- Prueba instrumental incluida, no ejecutada. No hay APK compilado en este ZIP. No se dispone de SDK Android en el entorno de edición.

## Validación en tu equipo
1. Conservar copia 4B y APK anterior. Abrir carpeta raíz en Android Studio y sincronizar Gradle. El ZIP privado conserva google-services.json original para compilar; no publicar el ZIP completo ni ese archivo en Git. No incluir credenciales de usuario, tokens ni archivos de firma.
2. Build APK debug. Instalar sobre la app anterior con misma firma, sin desinstalar (para conservar historial). Si Android rechaza firma distinta, no desinstalar sin respaldo; probar en otro equipo/dispositivo. Verificar login, consentimiento y configuración URL.
3. Abrir historial sin internet: comprobar que mantiene mediciones anteriores. Reiniciar app y revisar de nuevo. En Android Studio App Inspection / Database Inspector (dispositivo API 26+ debug), comprobar tabla mediciones y pendientes; no publicar capturas con UID.
4. Activar internet: esperar sincronización y comprobar que pendientes disminuyen. Verificar Firebase por ID, sin duplicados. Cerrar y reabrir app. Probar con ESP32 cuando esté disponible y repetir las pruebas de desconexión y reenvío.
5. Ejecutar MedicionesDbTest en emulador/dispositivo. La prueba crea un UID ficticio local; comprueba persistencia, deduplicación, aislamiento y confirmación. No conecta Firebase.
