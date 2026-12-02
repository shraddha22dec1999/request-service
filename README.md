# request-service

Access requests, the L1/L2 approval chain, delegation, cancel and escalation. Hands approved requests to provisioning. Part of the self service portal. Runs on port 8082.

The UI never calls this service directly: every call comes through the BFF
(`self-service-portal`). It calls the catalogue, provisioning and audit services, and writes audit entries and notifications, all through the BFF (`BFF_URL`).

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
| `SUPER_ADMINS` | `super_admin_1,super_admin_2` | Users who see every pending request |
