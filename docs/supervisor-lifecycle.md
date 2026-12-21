# Supervisor: ciclo de vida del monitoreo (T3)

`SupervisorScheduleLifecycle` es la API de aplicación para una futura exposición GraphQL. El ejemplo «Monitorea mi negocio cada 15 minutos y avisame por Telegram si detectás deudas vencidas, disminución de ingresos o falta de insumos.» registra una cadencia de 15 minutos y tres señales tipadas: `OVERDUE_DEBT`, `FALLING_INCOME` y `STOCK_SHORTAGE`. No persiste instrucciones, JWT, credenciales ni destinos de notificación.

- `create`: comienza `ACTIVE`. Una misma identidad no puede duplicar la combinación de cadencia y señales mientras esté activa o pausada. Cambiar el orden de las señales no crea un objetivo distinto.
- `read`: consulta por ID, sólo para la identidad que lo registró. Devuelve el objetivo tipado, el estado y la próxima ejecución, sin exponer el vínculo de identidad. Un ID ajeno se trata como inexistente.
- `pause` y `resume`: pausar elimina la próxima ejecución; reanudar fija una nueva con la hora del servidor más la cadencia, igual que al crear. Repetir la operación en su estado de destino no cambia el registro.
- `cancel`: elimina la próxima ejecución. Es terminal: se puede leer o repetir la cancelación, pero no pausar ni reanudar. Se puede registrar un nuevo monitoreo equivalente con otro ID.

Todas estas operaciones requieren que Spring autentique el JWT y autorice `ROLE_ADMIN`, más un `sub` exacto vinculado a un usuario ERP activo con rol `ADMIN`. No se admite `X-Dev-User`, el bypass de desarrollo ni una coincidencia por `preferred_username` o `username`.

La fila conserva el UUID del dueño y el `iss`/`sub` originales. El futuro planificador debe usar ese vínculo con `SupervisorScheduleAuthorization.isStillAuthorized` dentro de una transacción: exige el emisor configurado y comprueba de nuevo la cuenta, rol activo y vínculo exacto. Para coordinarse con las operaciones de usuario, debe adquirir primero el bloqueo de identidad, luego el de la fila de monitoreo, y revalidar su estado antes de reclamar la corrida. La verificación local no equivale a verificar en vivo roles revocados solo en Keycloak.

La migración `17.1` es aditiva y debe aplicarse después de `17` y antes de la `18` diferida. Este corte no incluye GraphQL, ejecución en segundo plano, historial de corridas, integraciones de stock ni avisos n8n/Telegram; por sí solo no completa S1 ni S3.
