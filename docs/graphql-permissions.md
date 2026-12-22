# Permisos de GraphQL y MCP del ERP (S6)

La matriz describe los roles de la cadena JWT, sin el perfil `dev`. «Propio» se refiere a la identidad autenticada, no a un usuario enviado por el cliente. Una llamada anónima a `/graphql` o `/mcp` recibe HTTP 401; una denegación por rol en GraphQL devuelve HTTP 200 con `FORBIDDEN`.

| Operación GraphQL | Roles admitidos |
| --- | --- |
| `crearMonitoreoNegocio`, `pausarMonitoreoNegocio`, `reanudarMonitoreoNegocio`, `cancelarMonitoreoNegocio`, `listarMonitoreosNegocio`, `listarEjecucionesMonitoreo` | ADMIN, con cuenta activa vinculada y acceso solo a sus monitoreos |
| `ejecutarAgenteErp` | ADMIN, CAJERO, RECEPCIONISTA. Las herramientas tienen permisos propios. |
| `listarHistorialAgente` | ADMIN (todos); CAJERO, RECEPCIONISTA y ODONTOLOGO (solo propios) |
| `crearOrdenCobroManual`, `configurarPlanDePagos`, `obtenerOrdenCobroDetalle`, `listarCuotasPendientesPorPaciente`, `obtenerFlujoCaja` | ADMIN, CAJERO, RECEPCIONISTA |
| `verificarPagoQrPagoFacil`, `registrarEgresoCaja` | ADMIN, CAJERO |
| `listarAuditLogs`, `actualizarConfiguracionEmpresa`, `crearConsultorio`, `crearServicioOdontologico` | ADMIN |

La descarga `GET /api/v1/reports/export/{reporteId}/{format}` requiere ADMIN propietario; otro ADMIN recibe 404. El historial, la verificación del QR y la descarga entre administradores ya tienen pruebas en `AgentFallbackIntegrationTest`, `RealPagoFacilHttpTest`, `ManualReportLocalGraphQLTest` y `ReportsIntegrationTest`.

## MCP

Cualquier solicitante autenticado puede iniciar sesión MCP y descubrir herramientas; descubrirlas no otorga permiso para ejecutarlas. La matriz comprueba los 15 nombres registrados con los cinco roles del ERP. Para las herramientas con una operación GraphQL directa, los permisos coinciden:

| Herramientas MCP | Roles | Operación GraphQL directa |
| --- | --- | --- |
| `crearServicioOdontologicoTool`, `crearServicioArancel` | ADMIN | `crearServicioOdontologico` |
| `registrarEgresoCajaTool`, `registrarEgresoCaja` | ADMIN, CAJERO | `registrarEgresoCaja` |
| `obtenerFlujoCajaTool` | ADMIN, CAJERO, RECEPCIONISTA | `obtenerFlujoCaja` |
| `reprogramarPlanPagosOAnularDescuentoTool`, `reprogramarCuotaPlanPago` | ADMIN, CAJERO, RECEPCIONISTA | Sin equivalente exacto; `configurarPlanDePagos` comparte los roles pero no la semántica. |
| `generarReporteDinamicoSqlTool` | ADMIN | Sin equivalente directo; `generarReporteManual` también es ADMIN, pero no usa texto a SQL. |
| `obtenerResumenFinancieroTool`, `listarPacientesConCuotasVencidasTool`, `auditarSaludNegocio`, `anularOrdenCobroPendienteTool`, `dispararAlertaCobranzaN8nTool`, `dispararAlertaCobranzaWhatsapp`, `dispararNotificacionMulticanal` | ADMIN, CAJERO | Sin equivalente directo; la lectura financiera o el permiso de invocar al agente no conceden acceso a estas herramientas. |

## Evidencia reproducible

Desde la raíz, con dependencias Maven ya disponibles y PostgreSQL embebido. Si se comparte el equipo, respete el bloqueo de cargas pesadas antes de cada ejecución. Las clases `NormalJwtAudienceSecurityTest` y `LocalJwtAudienceSecurityTest` ejecutan la matriz de la clase abstracta `JwtAudienceSecurityTest`.

```bash
./mvnw -o -B test -Dtest=GraphQlPermissionsHttpTest
E=ConfigSecurityGraphQLIntegrationTest,UsuarioActualizacionGraphQLIntegrationTest,MasterCatalogGraphQLIntegrationTest,CatalogoActualizacionGraphQLIntegrationTest,FinanceBillingIntegrationTest,QrPaymentIntegrationTest,NormalJwtAudienceSecurityTest,LocalJwtAudienceSecurityTest,PatientSelfServiceGraphQLTest,PatientAccountGraphQLTest,SupervisorGraphQLTest,AgentGuardrailAndAvailabilityTest,AgentFallbackIntegrationTest,AdminMonthlyReportJwtGraphQLTest,OfflineSyncSessionHttpTest,OfflineActivationHttpIntegrationTest
./mvnw -o -B test -Dtest="$E"
```

Compruebe los totales `tests`, `failures`, `errors` y `skipped` en los XML de Surefire de las clases ejecutadas (`target/surefire-reports/`). La configuración del repositorio no fija límites de profundidad o complejidad ni desactiva explícitamente la introspección; `spring.graphql.graphiql.enabled=false` en la configuración base desactiva la interfaz, no la introspección. Las pruebas no miden capacidad ni límites de un entorno desplegado.
