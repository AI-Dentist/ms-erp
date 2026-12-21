# Patient access accounts

An ADMIN or RECEPCIONISTA creates an account with `crearCuentaPaciente(pacienteId: ID!)`. The response contains `pacienteId`, `username` and `passwordTemporal`. Deliver the password securely: it is returned only on creation, and the patient must change it on first login. Repeating the mutation returns `CONFLICT` rather than the password.

The username is the patient's CI/NIT exactly. A missing CI is `BAD_REQUEST`; an unknown patient is `NOT_FOUND`. An existing patient link or username returns `CONFLICT`. An identity-provider failure returns `SERVICE_UNAVAILABLE`.

## Credential handling

The temporary password is never written to the local user password hash, audit details or logs.
The HTTP response is `Cache-Control: no-store`; idempotency handling releases the request key
instead of retaining or replaying the credential. Aliases and fragments do not change this policy.
Ordinary non-sensitive operations retain their existing idempotent replay behavior.

## Identity provider configuration

Configure `KEYCLOAK_ADMIN_BASE_URL`, `KEYCLOAK_ADMIN_REALM`, `KEYCLOAK_ADMIN_CLIENT_ID` and `KEYCLOAK_ADMIN_CLIENT_SECRET` on the server. Use the dedicated confidential service-account client `ms-erp-admin` with only `manage-users`, `view-users` and `query-users`; do not expose its credentials to clients. The target realm must contain the `PACIENTE` role and map the `paciente_id` user attribute into access tokens for the patient clients.

The account is enabled with role `PACIENTE`, the patient's `paciente_id` attribute and required action `UPDATE_PASSWORD`. Patient email is sent only when present. The legacy local user table requires an email; absent patient email uses the reserved `patient-<patient UUID>@accounts.invalid` local placeholder, never sent to Keycloak.

Provisioning serializes competing patient requests and rolls back the local account on failure. When Keycloak confirms a newly created identity, rollback attempts to delete only that identity. Deletion can itself fail during an identity-provider outage; an operator must reconcile any orphaned identity before retrying. A pre-existing identity is never adopted or deleted.
