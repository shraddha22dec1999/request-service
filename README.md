# request-service

Access requests, the L1/L2 approval chain, delegation, cancel and escalation. Hands approved requests to provisioning. Part of the self service portal. Runs on port 8082.

The UI never calls this service directly: every call comes through the BFF
(`self-service-portal`). It reads the catalogue and audit services through the BFF (`BFF_URL`). Everything else is a Kafka event
(`KAFKA_BOOTSTRAP_SERVERS`, default `localhost:9092`): audit entries, notifications, and the hand-over to
provisioning. After the last approval the request is `PROVISIONING` until provisioning-service reports
back on `portal.provisioning.completed`; then it is `ACTIVE` or `FAILED` (a successful retry of a failed
job makes it `ACTIVE`). Requests still provisioning after 2 minutes get the hand-over sent again.
Successful approval, rejection, or delegation resolves the acting approver's matching reminder as read;
the requester's outcome notification remains unread.

## Build and run

Needs Java 21 and Maven, and the shared library installed first:

```
(cd ../portal-common && mvn install)
mvn spring-boot:run
```

Docker image (needs `../portal-common` as a build context):

```
docker build --build-context portal-common=../portal-common -t ssp-request-service .
```

To run the whole portal locally, use `docker compose up --build -d` in `../self-service-portal`.

## Configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `OPA_URL` | `http://localhost:8181` | Open Policy Agent |
| `BFF_URL` | `http://localhost:8080` | The BFF. All calls to other portal services go here |
| `INTERNAL_TOKEN` | `local-dev-internal-token` | Shared secret the BFF requires on `/internal` calls. Set a strong value outside local development |
| `SUPER_ADMINS` | `super_admin_1` | User who sees every pending request |
| `DEMO_DATA_ENABLED` | `false` | Seed three sample requests when the database is empty |
