# Supervisor notification contract

`SupervisorNotificationPort.notify(eventId, decision)` is an internal, synchronous handoff, not a scheduler or a patient reminder. The caller owns authorization, run history, and claiming a send outside any long-lived database transaction. Assign and persist one stable UUID per logical alert **before** sending. It is a correlation ID, not an n8n idempotency key. Do not automatically replay an attempted event, including on `UNCONFIRMED`: the workflow might have run. A future retry policy requires a durable deduplication design first.

| Result | Meaning |
| --- | --- |
| `DISABLED`, `NOT_CONFIGURED` | No request: opt-in off, or required settings missing/invalid. |
| `NO_DETECTION`, `INVALID_DECISION` | No request: no `DETECTED` finding, or malformed/mismatched/duplicate detected evidence. |
| `WEBHOOK_ACCEPTED` | n8n returned HTTP 202 after authentication and payload validation, **before** attempting Telegram. Not a delivery receipt or a durable queue acknowledgment. |
| `WEBHOOK_REJECTED` | HTTP 4xx except 408. |
| `UNCONFIRMED` | HTTP 408, redirect, other unexpected status, timeout, or transport failure. |

POST `/webhook/erp-supervisor-alert` with `X-ERP-Supervisor-Secret` and JSON: `event: supervisor.alert.detected.v1`, `eventId` (UUID), `evaluatedAt` (UTC instant), and one to three distinct `facts`. Allowed facts: `OVERDUE_DEBT` (`cutoff`, positive `count`, `amountBs`), `FALLING_INCOME` (`baselineStart`, `currentStart`, `endExclusive`, `currentBs`, `baselineBs`), `STOCK_SHORTAGE` (positive `count`). Dates are ISO Bolivia business dates; income periods are half-open. Counts and two-decimal BOB amounts are strings to preserve precision. The workflow rejects unknown fields, including destinations, messages and patient identifiers. No other finding status or display text is sent.

## Operator setup (not activated by this change)

- Configure `erp.supervisor.notification.enabled=true` only after provisioning the dedicated workflow. Default is `false`. Set `erp.supervisor.notification.webhook-url` to its HTTPS production webhook URL; plain HTTP is permitted only on numeric loopback for local testing. Supply `erp.supervisor.notification.webhook-secret` from a secret store, as a nonblank printable ASCII token without whitespace. The adapter does not follow redirects or automatically replay requests. Connect/read defaults are 1000/2000 ms (each clamped to 100–5000 ms).
- Import `infrastructure/n8n/supervisor-telegram.json` inactive. Bind a dedicated n8n Header Auth credential with name `X-ERP-Supervisor-Secret` and the matching secret as its value. Bind a dedicated Telegram bot credential restricted to the internal channel, and configure `ERP_SUPERVISOR_TELEGRAM_CHAT_ID` on the n8n server. The workflow needs node environment access for that setting. Never select a destination from webhook input or reuse patient reminder credentials/routes.
- Keep execution-data saving disabled and redact the header at any reverse proxy; avoid request/debug logging and manual runs with real data. Telegram attempts after 202 can fail independently. Neither provider success nor a Telegram delivery/read receipt is reported back to ERP.
- Local contract verification uses synthetic loopback responses and static workflow inspection; it does not activate n8n or contact Telegram.
