# Pruebas de Silencio de Llamadas 1.1.2

## Resultado del 16 de diciembre de 2026

Se instaló el APK optimizado con R8 y firmado para pruebas en un emulador aislado de Android 16, API 36. Se verificaron la firma y la alineación del APK. No se instaló en un teléfono físico.

| Comprobación | Resultado |
| --- | --- |
| Reglas telefónicas | 28 ejecuciones aprobadas |
| Clasificador de notificaciones | 36 aprobadas |
| Integración de los servicios y la interfaz | 262 aprobadas |
| Arranque, privacidad y migración | 36 aprobadas |
| Control del silencio durante la reproducción | 58 aprobadas |
| Total automático | 420 ejecuciones, sin fallos ni omisiones. Robolectric repite casos en las API 29, 30, 31, 35, 36 y 37. |
| Compilaciones | APK de desarrollo, APK optimizado y paquete AAB generados |
| Android Lint | 0 errores y 5 advertencias en cada variante |
| Llamadas telefónicas simuladas con música | 10 de 10 rechazadas por el filtro |
| Antes del primer desbloqueo | Se verificó el rechazo con el interruptor encendido y la autorización de la llamada con el interruptor apagado. |

Lint señaló las versiones de Gradle, del SDK de compilación y del SDK objetivo, el requisito de telefonía y la solicitud opcional de exclusión del ahorro de batería. Conviene revisar esta última antes de distribuir la aplicación en Google Play.

### Actualización y reinicio

En la 1.1.1 se registró una llamada telefónica simulada. Se activó el silencio con música y se apagó el interruptor general. Al instalar la primera compilación de prueba de la 1.1.2 sobre la anterior, se conservaron ese registro, ambos ajustes, el rol telefónico y el permiso del servicio de notificaciones.

Con la compilación final se reinició dos veces el emulador con PIN de prueba. Android confirmó el estado de usuario `RUNNING_LOCKED` antes y después de cada llamada. Telecom identificó al servicio de Silencio de Llamadas como autor de las decisiones `Reject` y `Allow`, respectivamente. En las pruebas de almacenamiento, la pausa de emergencia prevaleció sobre el bloqueo y la aplicación no encoló números antes del primer desbloqueo.

### Teléfono y música

Se usó un reproductor temporal con `AudioTrack`, solicitud de foco y registro de posición. Con la pantalla apagada y el silencio con música activado, Telecom rechazó diez llamadas seguidas. Desde `FILTERING_INITIATED` hasta `SCREENING_COMPLETED` se midieron 57 ms en la primera y entre 8 y 17 ms en las siguientes nueve. Al terminar la serie no aparecía ningún aviso telefónico activo.

El reproductor siguió avanzando durante las llamadas y no recibió eventos de pérdida de foco. La pantalla estaba apagada al final de la serie. Al pausar y reanudar manualmente la reproducción, Android retiró y restableció el indicador de silencio. Se observó la misma secuencia al revocar y volver a conceder el permiso del servicio durante la reproducción. Al detener el reproductor el indicador volvió a cero.

### WhatsApp simulado

- **Misma notificación, dos personas con el mismo nombre.** El emisor de prueba ignoró cuatro solicitudes de rechazo y sustituyó la llamada por otra sin retirar el aviso. Cambiaron la identidad y el botón de rechazo. La segunda recibió su propia solicitud en unos 214 ms.
- **Avisos de pérdida.** Al usar el mismo nombre con identificadores de persona diferentes, quedó el aviso ajeno y se retiró el asociado a la segunda llamada. También se mantuvieron un aviso con título privado «WhatsApp», un chat, una llamada activa y una saliente.
- **Botón tardío.** El botón de la llamada apareció unos 500 ms después de publicarse la notificación. El emisor recibió el primer rechazo unos 212 ms después de que apareció el botón y tres reintentos a los 1,5, 4 y 8 segundos de aquel envío. No se ejecutaron acciones de respuesta ni de fin de llamada activa.
- **Reactivación.** Con el filtro de WhatsApp apagado se publicó una llamada clásica. El aviso seguía presente hasta que se activó el filtro. La app envió entonces el rechazo y retiró el aviso relacionado de pérdida. El indicador de silencio volvió a cero tras el margen de salida.

Los dos componentes temporales se usaron únicamente en el emulador y no forman parte de la aplicación. Los tiempos corresponden a esta ejecución. No demuestran por sí solos una aceleración respecto a la versión anterior. El emulador tenía deshabilitado el audio físico y las notificaciones simuladas usaron un canal de prueba silencioso. Quedan pendientes la medición de bajadas de volumen, el primer timbre, la vibración, Bluetooth, el efecto del operador y las versiones oficiales de WhatsApp y Business.

## Repetir las pruebas automáticas

Con JDK 21 y Android SDK 36 configurados, desde la raíz del proyecto ejecuta

```bash
./gradlew testDebugUnitTest -PtestSdks=29,30,31,35,36,37 lintDebug lintRelease assembleDebug assembleRelease bundleRelease
```

Sin `-PtestSdks`, las pruebas de integración usan las API 29 y 35. Los informes quedan en `app/build/reports/`. La batería cubre el bloqueo total, llamadas ocultas, pausas de emergencia, conflictos entre botones, reintentos, llamadas simultáneas, desconexión, temporizadores de música, historial y estados de la pantalla. Las pruebas unitarias del motor conservan casos de reglas que la interfaz actual no ofrece.

Para simular telefonía, selecciona un emulador con módem, instala el APK de prueba y concede el rol desde la aplicación. Sustituye `emulator-5554` por el identificador de ese emulador.

```bash
adb -s emulator-5554 emu gsm call 51999111222
adb -s emulator-5554 shell dumpsys telecom
adb -s emulator-5554 emu gsm list
```

## Validación pendiente en un teléfono con SIM

Usa dos teléfonos de prueba y llamadas normales acordadas con otra persona. **Las emergencias se simulan exclusivamente en las pruebas automatizadas. Nunca llames a un servicio de emergencia para probar la aplicación.**

1. Verifica el rol telefónico, el permiso de contactos, el acceso a notificaciones y los interruptores. Repite con altavoz y Bluetooth, pantalla encendida y apagada, y tras reiniciar y desbloquear el teléfono.
2. Reproduce música continua. Recibe llamadas de un contacto guardado y de otro número. Comprueba el rechazo, cualquier descenso de volumen o pausa, timbre, vibración, encendido de pantalla, avisos y buzón. Repite diez veces con la pantalla apagada.
3. Repite con voz, video y grupo en WhatsApp y WhatsApp Business. Comprueba que se mantienen los mensajes, las llamadas salientes y las que ya están en curso. Contrasta «solicitud de rechazo enviada» con el resultado que ve quien llama.
4. Detén la música y comprueba que desaparece el silencio temporal. Apaga el bloqueador general y verifica que la app deja de rechazar y silenciar. Los cambios externos de tono y pantalla completa se revisan en Android y WhatsApp.
5. Anota modelo, versión de Android, operador, aplicación de música, salida de audio y versión de WhatsApp. Evita incluir números de teléfono y nombres reales en los resultados compartidos.
