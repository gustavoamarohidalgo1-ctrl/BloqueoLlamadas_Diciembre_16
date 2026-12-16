# Silencio de Llamadas 1.1.2

Aplicación para teléfonos con Android 10 o posterior. Su objetivo es que las llamadas entrantes interrumpan lo menos posible el audio, la pantalla y las notificaciones. Funciona en el dispositivo y conserva la app Teléfono habitual.

## Configuración para reducir interrupciones

1. Activa **Bloqueador general** y pulsa **Elegir como filtro de llamadas**. Confirma la selección en Android. Si la pantalla indica bloqueo parcial, concede el permiso de contactos para incluir también sus llamadas.
2. Pulsa **Dar acceso a notificaciones**, concede el acceso a **Silencio de Llamadas** y comprueba que el filtro de WhatsApp aparezca activo. Mantén encendido **Bloquear llamadas y videollamadas**.
3. Activa **Silenciar llamadas con música**. Viene apagado. Con el acceso a notificaciones y el bloqueo general activos, pide a Android que silencie los efectos de llamada mientras reproduces música o video. Abarca incluso llamadas permitidas y funciona aunque apagues solo el filtro de WhatsApp.
4. Para reducir el primer instante de timbre, abre los ajustes de notificaciones de WhatsApp, elige **Ninguno** como tono de llamadas y desactiva su vibración. Si está disponible, revisa también el permiso de notificaciones de pantalla completa. Configura WhatsApp Business por separado si usas ambas versiones.

Los cambios de tono, vibración y pantalla completa en otras aplicaciones se conservan al apagar el bloqueador. Si el teléfono desconecta el filtro en segundo plano, revisa las opciones de batería e inicio automático disponibles en la pantalla principal.

Si actualizas desde la versión 1.1.1, abre la aplicación con el teléfono desbloqueado para que se conserve tu elección del bloqueo general también durante el arranque. El historial y los ajustes de música y WhatsApp permanecen en su ubicación protegida. La actualización no enciende las opciones que dejaste apagadas.

## Qué hace la aplicación

- **Teléfono.** Se mantiene el bloqueo total de llamadas entrantes que Android entrega al filtro, incluidos los contactos cuando existe cobertura. La app comprueba el estado del bloqueo y las excepciones de emergencia, responde a Telecom y luego guarda el historial en segundo plano. No consulta la agenda. La pantalla no ofrece listas de números ni selección de modos.
- **Reinicio y emergencias.** Antes del primer desbloqueo, el filtro usa el estado general guardado si Android le entrega la llamada. Si desconoce el estado o no puede leerlo, deja pasar la llamada. En ese intervalo no registra números en el historial local. Si Android comunica una salida identificada como emergencia, la aplicación permite las devoluciones telefónicas durante dos horas y suspende sus solicitudes de silencio. El rechazo de WhatsApp puede seguir funcionando. La pantalla permite reanudar antes.
- **WhatsApp y WhatsApp Business.** Al activar el filtro o recuperar la conexión se revisan las llamadas entrantes presentes. Se usa la acción de rechazo en cuanto está disponible. Si la llamada continúa, se vuelve a comprobar a los 1,5, 4 y 8 segundos desde el primer envío, con un máximo de cuatro envíos. Cuando cambia la persona y también la acción de rechazo, otra llamada puede usar la misma notificación sin heredar los intentos anteriores. Se evitan acciones ambiguas, llamadas activas y mensajes.
- **Avisos de pérdida.** Se busca una única coincidencia en la misma aplicación y perfil durante la llamada o hasta 15 segundos después. Se comparan los identificadores disponibles y, cuando faltan, el nombre mostrado. Un título genérico como «WhatsApp» por sí solo no identifica a una persona. Si dos personas comparten nombre y faltan otros datos, no siempre es posible distinguirlas.
- **Audio.** El bloqueo solicita a Android que suprima los efectos de llamada. La app no cambia el volumen, el modo de audio ni el foco del reproductor. Cada llamada detectada puede mantener la solicitud hasta 75 segundos desde la primera detección, con un margen final de hasta dos segundos dentro de ese límite. El silencio con música se controla aparte. Tras detectar una pausa espera unos cuatro segundos y comprueba si el teléfono aún está sonando.
- **Recuperación.** Si se pierde el indicador de silencio, la app puede repetir la solicitud hasta dos veces. Durante la reproducción comprueba cada 15 segundos si se perdió un aviso de pausa, sin despertar el teléfono para esa comprobación. Si el servicio se desconecta e inicialmente no se recupera solo, solicita una reconexión si conserva el permiso y hay una protección que lo necesita. Las solicitudes se espacian al menos un minuto por proceso.
- **Historial.** Se guardan hasta 100 entradas locales y se muestran las últimas 20. En WhatsApp se distingue una detección de una solicitud de rechazo enviada. El envío por sí solo no confirma que la llamada se haya cortado. Borrar el historial local no modifica el historial de Teléfono ni el de WhatsApp.

## Límites

Android controla [qué llamadas recibe el filtro](https://developer.android.com/reference/android/telecom/CallScreeningService#onScreenCall(android.telecom.Call.Details)) y [si respeta la solicitud de silencio](https://developer.android.com/reference/android/service/notification/NotificationListenerService#requestListenerHints(int)). Una llamada puede quedar en el registro del sistema o ir al buzón del operador. WhatsApp puede tomar el foco del audio, sonar o encender la pantalla antes de publicar la notificación. La app no puede rechazar una llamada de WhatsApp sin una acción compatible.

## Compilar y verificar

Usa JDK 21 para la matriz completa, Android SDK 36 y el Gradle Wrapper del proyecto. Configura `JAVA_HOME` y `ANDROID_HOME` con las rutas de tu equipo. Las dependencias de Robolectric se descargan para las pruebas y no se incluyen en el APK.

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
./gradlew testDebugUnitTest -PtestSdks=29,30,31,35,36,37 lintRelease assembleRelease bundleRelease
```

El APK de desarrollo queda en `app/build/outputs/apk/debug/`. El APK optimizado de `app/build/outputs/apk/release/` necesita firma. Para actualizar una instalación existente se necesita una firma compatible.

Consulta el [plan y los resultados de prueba](docs/TEST_PLAN.md) y la [política de privacidad](docs/PRIVACY_POLICY.md).
