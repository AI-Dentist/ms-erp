# Agent reports and authenticated automation

Existing GraphQL names and export URLs remain supported. This extension adds report fields, streamed downloads and authenticated n8n webhook integration without changing offline synchronization or idempotency.

## Reports

`ejecutarAgenteErp` and `listarHistorialAgente` retain the **OBJECT** `AgenteInteraccionResponse`. `RespuestaAgenteErp` is declared with the same fields, but is not the mutation return type: this deliberate compatibility decision preserves legacy fragments, introspection and generated clients.

`reporteGenerado` adds `titulo`, `sqlGenerado`, `filas` (arrays of text cells), and `resumenAnalitico` (a factual summary, not invented AI conclusions). `consultaSqlEjecutada` and `filasJson` remain available. Monetary values are numeric in `filasJson`; downloads preserve numeric Bs formatting.

The SQL guardrail uses a closed SELECT grammar over approved reporting views. It rejects EXEC/EXECUTE and other write or procedural statements, comments and semicolons. Missing LIMIT becomes LIMIT 500; explicit limits must be between 1 and 500. The dedicated SELECT-only reporting login, JDBC row cap and query timeout remain mandatory; see the [bounded SQL contract](report-sql-guardrail.md).

For ADMIN, `genera un reporte de los ingresos del mes de noviembre` uses the configured clock year in AI mode. The exact phrase is case-insensitive and accepts an optional `de YYYY` (1000–9999) and final period, for example `Genera un reporte de los ingresos del mes de noviembre de 2026.` An explicit year overrides the clock, including in the deterministic daily-income report. In AI mode, the original instruction sets the period even when the callback paraphrases it; callback business filters are still sent to the SQL generator. The title shows November 1–30 of the resolved year. SQL must cover that exact date window (an equivalent half-open range ending before December 1 is valid), or the report is rejected.

For that November request in interactive AI mode, if the model replies without attempting the report, the server invokes the same ADMIN-protected tool under the caller's identity. A failed callback is not retried by this fallback. If the model replies after a failed callback, the response and history record `No se pudo completar la solicitud: No se pudo generar el reporte solicitado`, without a report or successful report-tool entry. A successful callback is not repeated, and access denials remain forbidden and audited.

### Comparación de ingresos del analista financiero

El copiloto interactivo y la herramienta MCP `generarReporteDinamicoSqlTool` aceptan para ADMIN una gramática acotada en español, insensible a mayúsculas y acentos. Ejemplos: «Compará los ingresos de marzo con febrero de 2025», «Compara los ingresos de noviembre con octubre» y «Analiza los ingresos de noviembre, comparalos con octubre, identificá las posibles causas de la variación y generame un reporte.» Si se omite el año, se usa el del reloj configurado. Los meses deben ser distintos y del mismo año; la comparación no admite filtros adicionales. Los reportes de un solo período siguen su ruta anterior.

La respuesta y las descargas muestran los dos meses completos de caja (`America/La_Paz`), lado a lado. La diferencia es siempre el primer mes nombrado menos el segundo, y el porcentaje toma como base el segundo mes; si la base es cero, figura como no calculable. El desglose por método de pago muestra aportes contables observados, no causas. La comparación es determinística, sin llamadas al modelo ni SQL generado; en respaldo conserva la etiqueta sin IA. Se hacen dos lecturas protegidas, una por mes (no una instantánea transaccional compartida), y el reporte registra los dos SELECT ejecutados en líneas separadas. La respuesta interactiva conserva la ejecución de la herramienta y el identificador del reporte en el historial; las descargas mantienen el control de propietario y rol ADMIN.

| Download | Input |
| --- | --- |
| GET `/api/v1/reports/export/{reporteId}/{format}` | Existing path parameters |
| GET `/api/v1/reports/export` | `reporteId` and `format` query parameters |
| POST `/api/v1/reports/export` | JSON `{ "reporteId": "<uuid>", "format": "xlsx" }` |

All three require ADMIN and the identity that generated the cached report. Formats are `xlsx` and `pdf` only. Exports write directly to the servlet output stream (no complete byte-array response); POI/OpenPDF write to that stream, using the existing clinic letterhead and Bs formatting. Responses include the format's Content-Type, an attachment Content-Disposition, Cache-Control: no-store and nosniff. Once a streaming response starts, a transport/export failure can produce a truncated download; clients must not treat an incomplete file as success. Invalid format returns 400; missing/expired/foreign-owner report returns 404; authorization is unchanged.

## Related contracts

- [MCP tools, categories and business diagnosis](mcp-business-tools.md)
- [Authenticated n8n configuration and payload](n8n-automation.md)
