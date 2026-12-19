# Domain services

A domain service is a process of its own that owns the data of one business domain. It has its
own Maven module, its own database and its own image, and it is released on its own. OBP-API
stays the place where a request is authenticated and authorised.

Three services exist. All are test work on the branch `test/service-decomposition`.

| Module | Owns | Connector calls | Endpoints of its own |
|---|---|---|---|
| `obp-atms` | ATMs and branches | 13 | `atms/nearest`, `atms/bulk`, `atms/statistics` |
| `obp-kyc` | KYC checks, documents, media and statuses, and tax residences | 11 | `kyc-summary` |
| `obp-meetings` | Meetings and their invitees | 3 | `meetings/upcoming` |

`obp-service-kit` holds the code the three share. A service depends on `obp-service-kit`, which
depends on `obp-commons`. No service depends on `obp-api`.

## The two ways into a service

**Connector calls from OBP-API.** The existing endpoints of OBP-API stay where they are. OBP-API
checks the login, the roles and the bank, then calls its Connector. With `connector=star`, a
Method Routing sends the call to `rabbitmq_vOct2024`, and the routing's `queue` parameter names
the request queue of the service. The service answers on the reply queue of the caller. The
client sees the same URL and the same JSON as before.

**Endpoints of its own.** A service serves its own HTTP API under `/obp-<service>/v1/`. A
gateway sends these paths to the service and every other path to OBP-API. To know who is
calling, the service passes the caller's credential headers to
`GET /obp/v6.0.0/users/current` of OBP-API and reads the user and the entitlements from the
answer. It keeps the answer for 30 seconds. A new endpoint of this kind needs a release of the
service only.

Each service lists its endpoints and its connector calls at `GET /obp-<service>/v1/endpoints`.

## What OBP-API needs

1. `connector=star`, and `starConnector_supported_types` that includes `rabbitmq_vOct2024`.
2. The `rabbitmq_connector.*` props. Set `rabbitmq_connector.response_timeout` low, for example
   `5000`. It is how long a caller waits when a service is down.
3. One Method Routing for each Connector method a service answers:

```json
{
  "method_name": "getAtm",
  "connector_name": "rabbitmq_vOct2024",
  "bank_id_pattern": ".*",
  "is_bank_id_exact_match": false,
  "parameters": [{"key": "queue", "value": "obp_atms_rpc_queue"}]
}
```

Create them with `POST /obp/v5.1.0/management/method_routings`. A method without a routing
stays in the local store, as before.

## Settings of a service

| Variable | Meaning |
|---|---|
| `DB_JDBC_URL`, `DB_USERNAME`, `DB_PASSWORD` | The service's own database. It creates its tables when it starts. |
| `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD`, `RABBITMQ_VIRTUAL_HOST` | The broker OBP-API also uses. |
| `RABBITMQ_REQUEST_QUEUE` | The queue the service reads. The default is `obp_<service>_rpc_queue`. |
| `OBP_API_URL` | Where the service asks who a caller is. |
| `HTTP_PORT` | The port of the service's own API. The default is 8080. |
| `SERVICE_VERSION` | Shown in the list of endpoints. |

Health checks are `/health/live` and `/health/ready`.

## How to write a service

1. Add a module that depends on `obp-service-kit`.
2. List the tables in a `Schema` object. Use `CREATE TABLE IF NOT EXISTS`.
3. Write a store class on top of `Database`.
4. Extend `ConnectorHandler`. Give it one entry for each connector call: the key is the name
   OBP-API sends, such as `obp_get_atm`, and the value turns the OutBound message into the
   InBound message. Answer `data: null` without an error when nothing is found. OBP-API then
   gives its own not-found error. Throw `Refused(code, message)` to refuse a request with an
   error the client should see, and start the message with the OBP error code.
5. Write the service's own endpoints as `Route` values. Call `identity.caller(request)` for a
   login and `identity.requireOneOf(caller, bankId, roles)` for a role.
6. Start everything with `DomainService.run` in `Main`.
7. If the RabbitMQ connector of OBP-API has no override for a Connector method, write one by
   hand after the generated part, in the form of the generated ones. Do not generate the
   connector again.

Test the handler by writing the OutBound message with `JsonSerializers.nullTolerateFormats` and
reading the answer as the InBound message. These are the Formats OBP-API uses, so the test fails
when the two sides disagree.

## What was checked in a cluster

Namespace `obp-micro` in k3d, 2026-12-19: one Postgres with four databases and four users,
Redis, RabbitMQ, OBP-API as a migrator, two web replicas and a worker, one replica of each
service, and an Ingress as the gateway.

- Data written through the OBP-API endpoints is in the database of the service. The tables of
  the core for these domains stay empty.
- A service's database user can open its own database. The core database refuses it.
- With `obp-kyc` stopped, a KYC endpoint answers an error after 5 seconds. ATMs, banks and
  meetings still answer 200. When the service is back, the endpoint works again without a
  restart of OBP-API.
- A new endpoint of `obp-atms` went live with a release of `obp-atms` alone. The OBP-API pods
  were not changed, and 65 ATM reads through OBP-API during the release all answered 200.
- Two replicas of `obp-atms` share one queue.
- Reading an ATM through `obp-atms` took a median of 20 to 36 ms. Reading a bank from the core
  took 11 to 22 ms. One trip over RabbitMQ costs about 10 to 20 ms.

## What does not work yet

- **Rows stored before the routing are not copied.** An ATM in the core table is no longer
  returned once the routing exists. Copy the rows once before you switch a domain over.
- **Deleting a branch has no Connector method.** `DELETE .../branches/BRANCH_ID` answers 200 and
  the row stays in `obp-atms`.
- **Methods without a transfer object stay in the core.** These are `getAllAtms` and the three
  methods for ATM attributes. The sandbox data import also writes the core tables directly.
- **No transaction spans two databases.** A write to the core and a write to a service in one
  request can end with only one of them done. This is acceptable for data that hangs off a
  customer or a bank. It is the reason accounts and transactions are not candidates.
- **Cards are not split.** A card carries a whole account object, so a card service would have
  to copy accounts or call back for each one. Change the transfer object to carry the account id
  first.
- **The services trust the network.** Nothing authenticates OBP-API to a service or the other
  way round, beyond the RabbitMQ login.
