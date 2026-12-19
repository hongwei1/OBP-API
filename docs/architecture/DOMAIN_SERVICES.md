# Domain services

A domain service is a process of its own that owns the data of one business domain. It has its
own Maven module, its own database and its own image, and it is released on its own. OBP-API
stays the place where a request is authenticated and authorised.

Eight services exist. All are test work on the branch `test/service-decomposition`.

| Module | Owns | Connector calls | Endpoints of its own |
|---|---|---|---|
| `obp-atms` | ATMs and branches | 13 | `atms/nearest`, `atms/bulk`, `atms/statistics` |
| `obp-kyc` | KYC checks, documents, media and statuses, and tax residences | 11 | `kyc-summary` |
| `obp-meetings` | Meetings and their invitees | 3 | `meetings/upcoming` |
| `obp-products` | Products, product attributes, fees and collections | 17 | `products/PRODUCT_CODE/fee-summary` |
| `obp-fx` | Exchange rates | 3 | `fx/FROM/TO/convert` |
| `obp-cards` | Physical cards and card attributes | 13 | `cards/expiring` |
| `obp-customers` | Customers, customer attributes, addresses, links to accounts and to other customers, customer messages, and agents | 49 | `customers/CUSTOMER_ID/network`, `agents/pending` |
| `obp-mandates` | Mandates, their provisions and signatory panels, standing orders and direct debits | 18 | `accounts/ACCOUNT_ID/mandates/summary` |

`obp-service-kit` holds the code they share. Besides SQL tables, it offers `Documents`: a table
that keeps each record as JSON plus the columns it is searched by. The services from `obp-products` on store
the `obp-commons` model objects this way (`obp-mandates` stores the plain records `MandateCommons`,
`MandateProvisionCommons` and `SignatoryPanelCommons`, because the mandate traits live in `obp-api`;
`code.mandate.MandateRecords` turns them back into the traits), so their answers are the objects OBP-API already knows. A service depends on `obp-service-kit`, which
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
   connector again. When the class already has a generated override that needs a change, put
   the new one in the body of `object RabbitMQConnector_vOct2024`. Call `sendRequest` on the
   caller's thread, not inside a `Future` callback: the queue comes from the Method Routing,
   which is held in a thread local while the call runs.
8. Code outside the connector that reads the domain's provider directly bypasses the routing.
   Change it to ask the connector. `code.customer.CustomerLookup` does this for customers.
9. A delete whose InBound data is a `Boolean` cannot answer `data: null`. Answer `false` when
   nothing was deleted, and turn `Full(false)` into `Empty` in the override, so the endpoint
   gives the not-found error it gave before.
10. A value OBP-API rounds or checks with data only the core has, such as the decimal places of
   a currency, is rounded or checked in the override before the message is sent.

Test the handler by writing the OutBound message with `JsonSerializers.nullTolerateFormats` and
reading the answer as the InBound message. These are the Formats OBP-API uses, so the test fails
when the two sides disagree.

## What was checked in a cluster

Namespace `obp-micro` in k3d, 2026-12-19: one Postgres with nine databases and nine users,
Redis, RabbitMQ, OBP-API as a migrator, two web replicas and a worker, one replica of each
service, and an Ingress as the gateway. There are 127 Method Routings. The integration test
(152 checks) goes through the gateway only. The full test suite of OBP-API passed on H2 and on
Postgres for the same commit.

- Data written through the OBP-API endpoints is in the database of the service. The tables of
  the core for these domains stay empty. This holds for ATMs, branches, KYC data, tax
  residences, meetings, products and fees, exchange rates, cards and card attributes, customers
  and their attributes, addresses, account links, customer links and messages, agents and their
  flags and account links, mandates, provisions, signatory panels, standing orders and direct
  debits.
- Business errors keep their codes: a taken customer number answers `OBP-30006`, a card number
  and serial number already used at the bank answer `OBP-30060`. A taken agent number, an unknown
  mandate and a second delete of a provision get the errors OBP-API gave before.
- Creating an agent writes to two places in one request: the agent and its account link to
  `obp-customers`, and the agent's new EUR account to the core.
- A card read through OBP-API shows its account: `obp-cards` stores only the account id, and
  OBP-API fills in the account from the core.
- A service's database user can open its own database. The core database refuses it.
- With `obp-kyc` stopped, a KYC endpoint answers an error after 5 seconds. ATMs, banks and
  meetings still answer 200. When the service is back, the endpoint works again without a
  restart of OBP-API.
- A new endpoint of `obp-atms` went live with a release of `obp-atms` alone. The OBP-API pods
  were not changed, and 65 ATM reads through OBP-API during the release all answered 200.
- Two replicas of `obp-atms` share one queue.
- Reading an ATM through `obp-atms` took a median of 20 to 36 ms with three services, 86 to
  108 ms with seven, and 183 to 200 ms with eight; reading a mandate through `obp-mandates` took
  180 to 193 ms. An OBP-API image without the eighth service was not faster in the same cluster,
  so the cause is not in the code that changed; it has not been found yet. Reading a bank from the core took 11 to 22 ms. With every customer call
  routed, each request that checks a customer makes its own trip over RabbitMQ, so the cost
  grows with the number of routed calls in one request.

## What does not work yet

- **Rows stored before the routing are not copied.** An ATM in the core table is no longer
  returned once the routing exists. Copy the rows once before you switch a domain over.
- **Deleting a branch has no Connector method.** `DELETE .../branches/BRANCH_ID` answers 200 and
  the row stays in `obp-atms`.
- **ATM attributes stay in the core.** Their Connector methods return the Lift Mapper class
  `code.atmattribute.AtmAttribute`, not an `obp-commons` type, so a service cannot answer them
  until the signatures change. `getAllAtms` has no caller. `sendCustomerNotification` has no
  transfer object. The sandbox data import also writes
  the core tables directly.
- **Some data stays in the core on purpose.** The links between users and customers and product
  tags stay in OBP-API. To find a user's customers, OBP-API reads the user's
  links and asks `obp-customers` for those ids.
- **Background work reads the core tables directly.** The cascade deletes of banks, customers,
  accounts and products, the retention jobs and the investigation report do not see the data in
  the services.
- **A missing exchange rate falls back to OBP-API's built-in rates**, as before the split. The
  service is asked first.
- **No transaction spans two databases.** A write to the core and a write to a service in one
  request can end with only one of them done. This is acceptable for data that hangs off a
  customer or a bank. It is the reason accounts and transactions are not candidates.
- **The services trust the network.** Nothing authenticates OBP-API to a service or the other
  way round, beyond the RabbitMQ login.
