# GraphQL del Supervisor de Negocio

Superficie GraphQL separada de `ejecutarAgenteErp` para el monitoreo programado descrito en [supervisor-runs.md](supervisor-runs.md). Sólo rol `ADMIN`; cada operación se ejecuta mediante los casos de uso existentes (`SupervisorScheduleLifecycle`, `SupervisorRunHistory`), que resuelven al propietario desde el JWT autenticado y su vínculo local activo. Ninguna operación acepta un identificador de propietario del cliente.

| Operación | Descripción |
|---|---|
| `crearMonitoreoNegocio(instruccion: String!)` | Interpreta con `SupervisorObjective.parse` («Monitorea mi negocio cada 15 minutos y avisame por Telegram si detectás deudas vencidas, disminución de ingresos o falta de insumos.»). Una instrucción no soportada responde «Indicá cada cuántos minutos monitorear y qué señales vigilar por Telegram» y no guarda nada. Un objetivo equivalente activo o pausado se rechaza. |
| `pausarMonitoreoNegocio` / `reanudarMonitoreoNegocio` / `cancelarMonitoreoNegocio(monitoreoId: UUID!)` | Transiciones idempotentes; la cancelación es terminal. |
| `listarMonitoreosNegocio` | Monitoreos del administrador autenticado, incluidos pausados y cancelados, ordenados por ID. |
| `listarEjecucionesMonitoreo(monitoreoId: UUID!, limite: Int = 20)` | Historial del propietario, más reciente primero. `limite` entre 1 y 100; fuera de rango responde «El límite debe estar entre 1 y 100». |

`MonitoreoNegocio` expone `estado` (`ACTIVE|PAUSED|CANCELLED`), `frecuenciaMinutos`, `senales` y `proximaEjecucion` (nulo si no está activo). `EjecucionMonitoreo` expone `estado`, `vencimiento`, `evaluadaEn`, `hallazgos` (`senal`, `estado` `DETECTED|NOT_DETECTED|UNAVAILABLE`, `mensaje`, `recomendacion` sólo si hay detección) y `notificacion`. No se exponen propietario, evidencia cruda ni destino de notificación.

`notificacion.resultado` es el resultado persistido. `aceptadaPorN8n` es verdadero únicamente con `WEBHOOK_ACCEPTED` (n8n aceptó la solicitud); `entregaConfirmada` es siempre `false` porque el ERP no consulta la entrega a Telegram. `UNCONFIRMED` y `WEBHOOK_REJECTED` no son aceptación.

Errores: un rol distinto de `ADMIN` o un administrador sin vínculo local activo recibe `Forbidden`; el ID de otro propietario o inexistente recibe «El monitoreo no existe», sin distinguir ambos casos.

Verificación: `./mvnw -q -o -Dtest=SupervisorGraphQLTest,SchemaExportTest -Dsurefire.failIfNoSpecifiedTests=true test`. Para regenerar `docs/graphql/schema.graphqls` e `introspection.json`, agregue `-Dcontract.regenerate=true`. Las pruebas usan bearer firmado, PostgreSQL embebido y datos sintéticos; no acreditan la entrega real a Telegram.
