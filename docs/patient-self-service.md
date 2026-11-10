# Patient self-service reads

A signed access token with the `PACIENTE` role and a canonical UUID string in `paciente_id` can call these GraphQL queries without arguments:

```graphql
query {
  miPerfilPaciente { id ciNit nombres apellidos }
  misCuotas { id numeroCuota montoCuotaBs estado }
  misPagos { id numeroRecibo montoTotalBs fechaEmision }
}
```

The verified claim is the only patient scope; username, local user identity and account links are not used as fallbacks. Missing or invalid claims and non-JWT authentication are forbidden. Staff-only tokens cannot call these queries, and the patient role does not gain staff permissions. Installments include all states; receipts are restricted through their movement, installment and patient order.

Patient accounts are provisioned by staff; these queries do not create accounts or modify financial data.
Responses carry `Cache-Control: no-store` and `X-ERP-No-Replay: true`. Even when an
`Idempotency-Key` is supplied, patient data is not retained or replayed: a later signed
token with the same subject but a different `paciente_id` must read its own scope.
