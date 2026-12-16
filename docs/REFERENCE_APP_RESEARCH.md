# Investigación de la aplicación de referencia

> Documento histórico. La comparación de modos y las mediciones de esta investigación corresponden a etapas anteriores. La versión 1.1.2 mantiene el bloqueo total. Consulta la [configuración vigente](../README.md) y sus [resultados de prueba](TEST_PLAN.md).

Revisión realizada el 4 de agosto de 2026 sobre el paquete `call.blacklist.blocker`. Esta investigación usa información pública; no incluye ingeniería inversa ni acceso a su código privado.

## Qué ofrece públicamente

La [ficha de Google Play](https://play.google.com/store/apps/details?id=call.blacklist.blocker&hl=es) identifica la aplicación como **Bloqueador de llamadas**, publicada por Spam Call Blocker Apps y con Appvestor ApS como desarrollador. En la fecha de revisión mostraba:

- más de 5 millones de descargas;
- valoración de 4,1 con unas 49,8 mil reseñas;
- anuncios y compras dentro de la aplicación;
- última actualización el 15 de junio de 2026.

La ficha declara listas negras, bloqueo manual o desde contactos, modo para recibir solo llamadas de contactos, identificación de llamadas y una pantalla posterior a la llamada. Estas funciones mezclan dos productos diferentes: **filtrado local** e **identificación de números mediante datos externos**.

Las reseñas públicas son evidencia anecdótica, no una prueba técnica. Hay usuarios que describen una reducción efectiva de llamadas molestas y otro usuario que informa que la identificación de call centers funciona mal en Perú. También aparece una petición para añadir varios números de una sola vez. La ficha y las reseñas no documentan específicamente la continuidad de la música ni permiten comprobar el camino interno usado para rechazar una llamada.

## Privacidad declarada por la referencia

La sección Seguridad de los datos de Google Play declara que la aplicación puede recopilar información personal, actividad en la aplicación y otros tipos de datos, y que puede compartir ubicación, información personal y otros datos con terceros.

Su [política de privacidad](https://legal.appvestor.com/privacy-policy-for-call-blacklist-blocker/) indica, entre otras cosas, tratamiento de números y duración de llamadas, contactos, identificador publicitario, información técnica y ubicación opcional con consentimiento. Enumera proveedores de publicidad, analítica, suscripciones, ubicación y rendimiento de red. También declara el uso de permisos de registro de llamadas y contactos para la función de identificación.

Eso no significa por sí solo que la aplicación sea maliciosa: son prácticas declaradas por su desarrollador. Sí significa que replicar toda su identificación de llamadas implicaría una arquitectura, permisos y tratamiento de datos muy distintos al bloqueo privado solicitado para este proyecto.

## Qué se replica y qué se descarta

| Capacidad | Aplicación de referencia | Silencio de Llamadas |
| --- | --- | --- |
| Bloquear números no guardados | Sí | Sí, modo predeterminado |
| Lista de excepciones | No queda detallada en la ficha | Sí, con prioridad máxima |
| Número exacto y prefijo | Lista negra; el detalle de prefijos no es público | Sí, normalizado para Perú |
| Identificación en una base externa | Sí, declarada | No |
| Bloquear un contacto guardado | Sí, declarado | No; se delega a la app Teléfono |
| Pantalla después de cada llamada | Sí, declarada | No |
| Internet, anuncios o analítica | Sí | No |
| Historial propio | La ficha menciona llamadas recientes | Sí, local y limitado a 100 entradas |

La implementación nueva replica el objetivo importante —que una llamada no deseada sea rechazada sin timbre ni notificación— sin copiar marca, interfaz, código o bases de datos de terceros.

## Base técnica elegida

Android 10 o posterior ofrece [`CallScreeningService`](https://developer.android.com/reference/android/telecom/CallScreeningService). El sistema consulta al servicio durante el filtrado y exige una respuesta en menos de cinco segundos. La aplicación responde inmediatamente con llamada no permitida y rechazada, antes de guardar su historial.

La [guía oficial de filtrado](https://developer.android.com/develop/connectivity/telecom/dialer-app/screen-calls) explica que este mecanismo permite rechazar llamadas silenciosamente. Mientras esta aplicación no tenga `READ_CONTACTS`, Android solo le entrega números que no están guardados (`CallScreeningServiceFilter`: se omite la app si `contactExists && !hasReadContactsPermission()`). Aunque la documentación pública de `onScreenCall` dice lo contrario, el código de Telecom (Android 10 a 17) **sí** entrega las llamadas con identidad restringida, desconocida, no disponible o de teléfono público, con `getHandle() == null`; desde la versión 1.1 se rechazan en los modos de bloqueo de no guardados y total. Algunos fabricantes pueden no entregarlas: para cubrir ese caso sigue disponible el bloqueo nativo de la app Teléfono.

La documentación de [`CallResponse.Builder`](https://developer.android.com/reference/android/telecom/CallScreeningService.CallResponse.Builder) confirma que una aplicación normal de terceros no puede ocultar la entrada bloqueada del registro del sistema: `setSkipCallLog` queda reservado a filtros del operador o del sistema. Sí puede pedir que no aparezca una notificación de llamada perdida.

## Conclusión sobre la música

La decisión de arquitectura más importante es **rechazar durante el filtrado de Telecom**, no detectar el timbre para colgar después. En el emulador Android 17, el sistema confirmó el rechazo antes de entrar en modo de audio de llamada; las respuestas con el proceso ya enlazado tardaron entre 0 y 2 ms y una ejecución en frío quedó muy por debajo del límite de cinco segundos.

Esto da la mejor protección técnicamente disponible para una app de terceros, pero no constituye una garantía universal sobre todos los fabricantes, operadores, módems o dispositivos Bluetooth. La prueba definitiva requiere un teléfono real con SIM y música reproduciéndose; la matriz está en [TEST_PLAN.md](TEST_PLAN.md).

## Actualización 1.1 — WhatsApp

Las llamadas de WhatsApp son llamadas de Internet: Telecom nunca las pasa por `CallScreeningService` (las llamadas autogestionadas y transaccionales se saltan el filtrado). La única vía sin privilegios es un `NotificationListenerService` que:

- reconoce la notificación de llamada entrante (`Notification.CallStyle` con `android.callType = 1` y `android.declineIntent`, o botones clásicos «Rechazar» / «Decline»);
- silencia los timbres con `requestListenerHints(HINT_HOST_DISABLE_CALL_EFFECTS)`, que aplica una restricción de AppOps (`OP_PLAY_AUDIO` y `OP_VIBRATE`) al uso `USAGE_NOTIFICATION_RINGTONE` y que el sistema retira solo si el servicio se desconecta;
- envía el `PendingIntent` de rechazo y elimina el aviso de llamada perdida.

En el emulador (Android 15) el rechazo llegó a la app de llamadas de prueba unos 215–225 ms después de publicar la notificación; casi todo ese tiempo es el retraso fijo que `NotificationManagerService` aplica cuando hay un asistente de notificaciones. El reproductor del timbre quedó marcado `mutedState:appOps` mientras sonaba.
