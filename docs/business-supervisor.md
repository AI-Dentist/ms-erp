# Business Supervisor: decisión de una ejecución (T2)

> «Monitorea mi negocio cada 15 minutos y avisame por Telegram si detectás deudas vencidas, disminución de ingresos o falta de insumos.»

El supervisor es independiente del analista financiero: evalúa señales predefinidas con lecturas agregadas y emite hallazgos y recomendaciones. No genera reportes, SQL ni acciones mediante un modelo. Tampoco invoca el modo `autonomo` del copiloto ni envía recordatorios a pacientes. Este módulo no agenda, persiste ni envía nada.

## Objetivo aceptado

`SupervisorObjective.parse(instruction)` valida y convierte la frase a `cadenceMinutes` y un conjunto no vacío de señales. Acepta el formato del ejemplo, uno o más de los tres nombres de señal, comas y una conjunción final `y` u `o`; las repeticiones no duplican lecturas. No distingue mayúsculas o acentos y admite el punto final. `N` es un entero positivo en minutos que cabe en `int`; T3 es responsable de los límites operativos y las cuotas de programación. No se admiten otros canales, negaciones, cláusulas ni acciones. Una frase rechazada no se incluye en el error. La indicación de Telegram sólo expresa el canal esperado; no otorga permisos ni selecciona destinatarios.

## Evidencia de solo lectura

`BusinessSupervisorUseCase` recibe los tres puertos de `SupervisorEvidence`. Sólo llama a los puertos elegidos en el objetivo. Sus contratos no transportan nombres, identificadores, teléfonos, movimientos individuales ni datos de pacientes.

| Señal | Contrato del adaptador | Cuándo se detecta |
| --- | --- | --- |
| Deuda vencida | `DebtReadPort.readOverdue(cutoff)`: conteo de cuotas y suma de sus montos en Bs. Conserva el criterio de `MonitoreoNegocioJdbcAdapter`: cuotas `PENDIENTE` con fecha de vencimiento **anterior** al corte local, de órdenes `PENDIENTE` o `PARCIAL`. No incluye cuotas que vencen el día del corte. Proyectar los agregados en la fuente, sin cargar la proyección con datos personales ni cambiar estados. | Conteo mayor que cero. |
| Disminución de ingresos | `IncomeReadPort.readIncome(periods)`: totales brutos en Bs de movimientos de caja `INGRESO`, no egresos, saldo neto, órdenes pendientes ni valores nominales de QR. Convertir los límites de fecha local a medianoche de `America/La_Paz` y usar inicio inclusivo y fin exclusivo; no usar los dos extremos inclusivos de la consulta de caja actual. El adaptador debe verificar cobertura de ambos períodos. | Total actual estrictamente menor al anterior. La diferencia se expresa en Bs, sin inferir causas ni dividir por una base que podría ser cero. |
| Falta de insumos | `StockReadPort.readShortages(evaluatedAt)`: conteo de tipos de insumo distintos en el alcance monitorizado de MS3 con existencias iguales o inferiores a su mínimo, según el criterio de `Insumo` de MS3. El adaptador debe verificar alcance, completitud y vigencia de la lectura. | Conteo mayor que cero. |

La base de ingresos compara los **últimos siete días calendario completos** con los **siete días completos inmediatamente anteriores**, en Bolivia. Son períodos adyacentes del mismo largo y con los mismos días de semana; se excluye el día en curso en cada corrida. Por ejemplo, el 7 de noviembre de 2026 local se compara `[31-oct, 7-nov)` contra `[24-oct, 31-oct)`. Una semana sin movimientos puede sumar cero sólo si su cobertura se confirmó. Una corrida cada 15 minutos vuelve a evaluar los mismos períodos de ingresos hasta el siguiente día local; eso no obliga a entregar la misma notificación en cada corrida.

Los puertos devuelven `Optional.empty()` cuando la fuente está deshabilitada, inaccesible o no permite verificar un dato completo/vigente. Un cero verificado se devuelve como un agregado presente. T3 debe traducir las indisponibilidades esperadas a ese contrato sin incluir datos de error de la fuente en el hallazgo; las demás excepciones son fallas técnicas de la ejecución, no resultados sanos. Para stock, no reutilizar `Ms3ManualReportHttpAdapter` con su JWT de usuario: las ejecuciones en segundo plano requieren una identidad de servicio de mínimo privilegio. Hasta disponer de esa integración, devolver `Optional.empty()` explícitamente.

## API y responsabilidades de T3

1. Autorizar la creación del objetivo y parsearlo antes de persistirlo. Guardar la configuración tipada (`cadenceMinutes`, `signals`) en el ciclo de vida de T3; no hace falta almacenar ni volver a interpretar el texto original. Aplicar permisos, alcance empresarial y política de programación fuera de T2. Los adaptadores se resuelven en ese alcance de confianza; el objetivo nunca elige otro negocio, un token o un endpoint.
2. Para cada ejecución admitida, llamar `decide(objective, evaluatedAt)` con el instante real de evaluación. El método no obtiene un JWT del solicitante ni programa la próxima ejecución. Persista en el historial el instante y los hallazgos por señal: `DETECTED`, `NOT_DETECTED` (sólo para la señal verificada) o `UNAVAILABLE`. Los hallazgos contienen un mensaje fijo salvo por fechas y cantidades agregadas, evidencia tipada cuando existe, y recomendación cuando se detecta la señal. No inferir salud global ni ocultar `UNAVAILABLE`.
3. `Decision.shouldNotify()` sólo indica que existe al menos un hallazgo `DETECTED`: no es entrega, autorización ni un evento persistido. Construir el envío por separado, con los hallazgos detectados y sus recomendaciones, hacia un destinatario autorizado y configurado de Telegram vía n8n. T3 controla idempotencia, deduplicación, reintentos, pausa/cancelación, historial de entrega separado y tratamiento operativo de fuentes indisponibles. Nunca activar el flujo de cobranza hacia pacientes.

La verificación de T2 usa puertos sintéticos. Los adaptadores reales, la ejecución periódica sin navegador, el historial y la recepción en Telegram no quedan demostrados hasta T3/T4.
