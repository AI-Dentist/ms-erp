# Patient access accounts

An ADMIN or RECEPCIONISTA creates an account with `crearCuentaPaciente(pacienteId: ID!)`. The response contains `pacienteId`, `username` and `passwordTemporal`. Deliver the password securely: it is returned only on creation, and the patient must change it on first login. Repeating the mutation returns `CONFLICT` rather than the password.

The username is the patient's CI/NIT exactly. A missing CI is `BAD_REQUEST`; an unknown patient is `NOT_FOUND`. An existing patient link or username returns `CONFLICT`. An identity-provider failure returns `SERVICE_UNAVAILABLE`.

## Credential handling

The temporary password is never written to the local user password hash, audit details or logs.
The HTTP response is `Cache-Control: no-store`. The server marks the successful provisioning response with the response header `X-ERP-Account-Created: true`; the idempotency filter then keeps the `Idempotency-Key` claimed and stores only a fixed completion record, never the response, password or account data. Aliases and fragments do not change this policy. Request headers cannot set either marker.

Replaying the same `Idempotency-Key` with the same request returns HTTP 409 with the fixed body `{"error":"La cuenta ya fue creada"}` and `Idempotency-Replayed: true`, without calling Keycloak or writing data. Reusing the key for a different patient or operation returns HTTP 422 (`La Idempotency-Key ya fue usada con una solicitud diferente`) and also does nothing. A failed provisioning (GraphQL errors) releases the key so it can be retried. A lost password is not recoverable by replay; password regeneration is a separate feature.

Patient reads (`miPerfilPaciente`, `misCuotas`, `misPagos`) use the separate `X-ERP-No-Replay: true` marker: the key is released and nothing is stored. Ordinary non-sensitive operations retain their existing idempotent replay behavior.

## Identity provider configuration

Configure `KEYCLOAK_ADMIN_BASE_URL`, `KEYCLOAK_ADMIN_REALM`, `KEYCLOAK_ADMIN_CLIENT_ID` and `KEYCLOAK_ADMIN_CLIENT_SECRET` on the server. Use the dedicated confidential service-account client `ms-erp-admin` with only `manage-users`, `view-users` and `query-users`; do not expose its credentials to clients. The target realm must contain the `PACIENTE` role and map the `paciente_id` user attribute into access tokens for the patient clients.

The account is enabled with role `PACIENTE`, the patient's `paciente_id` attribute and required action `UPDATE_PASSWORD`. Patient email is sent only when present. The legacy local user table requires an email; absent patient email uses the reserved `patient-<patient UUID>@accounts.invalid` local placeholder, never sent to Keycloak.

Provisioning serializes competing patient requests and rolls back the local account on failure. When Keycloak confirms a newly created identity, rollback attempts to delete only that identity. Deletion can itself fail during an identity-provider outage; an operator must reconcile any orphaned identity before retrying. A pre-existing identity is never adopted or deleted.
