# Supervisor: evidencia de faltantes de insumos (MS3)

El supervisor de ERP consulta `GET /api/agendamiento/internal/supervisor/stock-shortages` en MS3. Solo acepta HTTP 200 con un objeto JSON `{ "shortageCount": n }` que contenga exactamente ese campo, con un entero entre `0` y `9223372036854775807`. MS3 cuenta los tipos de insumo monitoreados con existencias iguales o inferiores a su mínimo. Cero confirma que no se detectaron faltantes; datos no verificables producen `Optional.empty()`, no cero.

## Configuración

No habilitar hasta que el proveedor de identidad y MS3 estén configurados. Los valores provienen de configuración de despliegue de confianza, nunca de una solicitud de usuario.

| Propiedad Spring | Valor esperado |
| --- | --- |
| `erp.supervisor.stock.enabled` | `true` para habilitar; por defecto `false`. |
| `erp.supervisor.stock.ms3-origin` | Origen HTTPS de MS3, sin ruta, salvo `/` opcional. ERP agrega la ruta fija. |
| `erp.supervisor.stock.token-url` | URL HTTPS completa del endpoint de tokens del proveedor de identidad de confianza. |
| `erp.supervisor.stock.client-id` | Cliente confidencial dedicado al supervisor de stock. Debe coincidir exactamente con el `azp` autorizado en MS3. |
| `erp.supervisor.stock.client-secret` | Inyectar desde el gestor de secretos del entorno. No versionar, registrar ni compartir con otros clientes. |

No se aceptan URLs con credenciales, query ni fragmento. Aprovisionar una cuenta de servicio exclusiva, con la única autorización `supervisor-stock-read`, sin roles administrativos ni de usuario. Configurar en MS3 el `azp` exacto y el `sub` exacto de esa cuenta de servicio; MS3 valida el token y aplica esa autorización. No reutilizar el cliente administrativo de Keycloak ni el cliente de reportes manuales. ERP pide un token nuevo por lectura con `client_credentials` y `client_secret_basic`, y envía solo ese Bearer a MS3, nunca un JWT de usuario.

Las dos llamadas no siguen redirecciones y usan el almacén de confianza TLS y la validación de nombre del cliente HTTP, sin proxy. Por llamada: 1 s para conectar, 2 s para leer o escribir y 3 s de límite total. No se cachean tokens ni respuestas, ni se registran encabezados o cuerpos. Mantener esas mismas reglas en proxies, trazas y registros de infraestructura. La falta de configuración, el rechazo del servicio, un timeout o datos malformados dejan la evidencia no disponible, sin alternativa a MS3.

`SupervisorStockEvidenceTest` usa transporte simulado y tokens sintéticos. No valida el aprovisionamiento real, el flujo programado ni la entrega por n8n/Telegram.
