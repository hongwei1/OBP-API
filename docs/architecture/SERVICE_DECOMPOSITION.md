# Splitting OBP-API into modules and processes

This document decides how OBP-API is divided: which parts are modules inside the code base, which parts
run as their own process, and which parts stay together. Figures were measured on `develop` at `5971de2f4`
(2026-12-11) and will drift; the rules are what matters.

## Decision

- **One repository and one jar.**
- **Eight internal modules**, with the direction of their dependencies checked by a test.
- **Three processes, and two more when a measurement justifies them.** Every process runs the same jar;
  a setting, `instance.role`, selects what it starts. The default, `all`, starts everything, as today.
- **API versions, API standards and individual models are not process boundaries.**

## What decides a process boundary

A part becomes its own process only if all three hold:

1. It has a measurable reason to be apart: it scales differently, its failures must be contained, it needs
   a different security boundary, or it is released on a different schedule.
2. Nothing ties it to the rest: no shared database transaction, no place on the authorisation path of every
   request, and no chatty back-and-forth with the core.
3. Somebody owns its deployment.

| Candidate boundary | Process? | Why |
|---|---|---|
| One service per model | No | 149 Mapper entity files share one database. Views, entitlements and consumers are read on the path of ordinary requests: `Views.views.vend` is called in 171 places across 38 files. |
| One service per API version | No | Versions are successive interfaces to the same business logic. `v700ToV600Bridge` and `v600ToV510Bridge` are compile-time references, so a process that serves v7.0.0 needs the older versions too. |
| One service per standard | No, but a module | UK Open Banking and Berlin Group translate the same core functions into another format (41 and 120 `NewStyle.function` calls). As services, each of those calls would cross the network. |
| What the process does at run time | Yes | Requests, background jobs, schema changes, long-lived streams and run-time compilation scale and fail in different ways. |
| Ownership of data outside the authorisation path | Yes, if somebody owns it | The connector already provides this boundary: 7 of the 10 registered connectors call another system. |

## Modules

| Module | Packages under `code` | Files | Lines |
|---|---|---:|---:|
| `core` | `api/util`, `api/cache`, `model`, `views`, `entitlement`, `consent`, `users`, and every package not listed below | 522 | 112,357 |
| `connectors` | `bankconnectors` | 50 | 40,352 |
| `api-obp` | `api/v1_2` to `api/v7_0_0`, `api/ResourceDocs1_4_0` | 77 | 100,362 |
| `standard-ukob` | `api/UKOpenBanking` | 38 | 27,862 |
| `standard-bg` | `api/berlin` | 333 | 15,165 |
| `dynamic` | `api/dynamic`, `abacrule`, `dynamic*`, `api/util/DynamicUtil.scala` | 68 | 17,125 |
| `realtime` | `obp/grpc`, `chat`, `signal`, `logcache`, `metricsstream` | 75 | 14,562 |
| `jobs` | `scheduler`, `retention`, `transactionstatus` | 14 | 2,650 |

Rules:

- `core` and `connectors` form the base. They refer to each other today (31 and 39 files), so they are treated
  as one layer. Telemetry and the message outbox belong to the base, because every module uses them.
- Every other module may depend on the base. The base must not depend on any of them.
- `api-obp` may also use `dynamic`, `realtime` and `jobs`, because it holds their management endpoints.
- `jobs` may also use `dynamic` and `realtime`, because it cleans up and archives their data.
- The two standards must not depend on each other, nor on `api-obp`.
- `Http4sApp`, `ResourceDocRegistry`, `TelemetryBindings` and `Boot` assemble the application and may refer to
  everything.

`ModuleBoundaryTest` checks these rules. The references that break a rule today are listed in
`module_boundary_exceptions.txt`, one file per line:

| From | To | Files |
|---|---|---:|
| base | `api-obp` | 29 |
| base | `dynamic` | 21 |
| base | `realtime` | 6 |
| base | `standard-bg` | 6 |
| `dynamic` | `api-obp` | 6 |
| `api-obp` | `standard-bg` | 5 |
| `realtime` | `api-obp` | 3 |
| `api-obp` | `standard-ukob` | 2 |
| base | `jobs` | 1 |
| `jobs` | `standard-bg` | 1 |
| `standard-ukob` | `api-obp` | 1 |

A new exception fails the test, and so does a line that is no longer needed, so the list can only become
shorter. Separate Maven modules come later, once the exceptions are gone.

## Processes

| Process | `instance.role` | Replicas | Port | Does |
|---|---|---|---|---|
| `obp-migrator` | `migrator` | a job | none | Creates and migrates the schema, then exits. |
| `obp-web` | `web` | any number | 8080 | Serves every HTTP endpoint, all versions and all standards. |
| `obp-worker` | `worker` | 1 | 8080, for probes | Runs the background jobs. |
| `obp-realtime` (optional) | `realtime` | any number | 50051 | Serves the gRPC streams. |
| `obp-dynamic` (optional) | `web` | 0 or 1 | 8080 | Serves the endpoints that compile code at run time. |

They share one database and one Redis.

### What each process starts

| Started by `Boot` | migrator | web | worker | realtime |
|---|:--:|:--:|:--:|:--:|
| Schema creation, migration scripts, seed data | yes | | | |
| HTTP routes | | yes | probes only | |
| gRPC server, when `grpc.server.enabled=true` | | yes, unless `obp-realtime` runs | | yes |
| `Telemetry`, `MetricBatchWriter`, `ConnectorMetricBatchWriter` | | yes | yes | yes |
| `DataBaseCleanerScheduler`, `DatabaseDriverScheduler`, `ConsentScheduler`, `TransactionScheduler`, `TransactionRequestStatusScheduler`, `MessageOutboxRelay`, `ChatEmailDigestScheduler`, `MetricsArchiveScheduler`, `RetentionScheduler` | | | yes | |

Telemetry and the metric writers hold a buffer per process, so each process that produces metrics runs its own.

### Conditions for the optional processes

**`obp-realtime`** is worth running when the number of open gRPC streams, rather than the HTTP load, decides how
many replicas are needed. Before that the streams stay in `obp-web`.

**`obp-dynamic`** isolates the run-time Scala compiler, so that only one process can execute submitted code. Its
paths are `/management/connector-methods`, `/management/dynamic-resource-docs`, `/management/dynamic-message-docs`,
`/management/abac-rules`, `/management/abac-policies`, `/management/dynamic-code-approval-config`, and the
bank-level variants of the resource docs and message docs. A proxy can send these paths to a separate `web`
process today. That alone does not take the compiler out of `obp-web`: twelve files refer to it directly, so it
first needs an interface that lets `obp-web` run without it. A deployment that uses ABAC rules
for account access, or serves compiled dynamic endpoints, needs the compiler in `obp-web` as well, because both
run during ordinary requests.

## What stays together

Banks, accounts, transactions, payments, customers, counterparties, views, account access, entitlements, scopes,
consents, users, consumers and rate limits stay in `obp-web`, together with every API version and standard.

## Why not more services

Each process adds a deployment, monitoring, network failures and version skew. That cost is worth paying for
independent teams, and OBP-API is developed by a small group. The published experience points the same way:

- Martin Fowler advises [starting with a monolith](https://www.martinfowler.com/bliki/MonolithFirst.html) and
  describes the fixed cost of microservices as a [premium](https://martinfowler.com/bliki/MicroservicePremium.html)
  that only complex systems repay.
- *Software Architecture: The Hard Parts*, [chapter 7](https://www.thoughtworks.com/content/dam/thoughtworks/documents/books/bk_software_architecture_hard_parts_ch7_en.pdf),
  weighs reasons to split (scope, volatility, scaling, fault tolerance, security) against reasons to stay together
  (transactions, workflow, shared code, data relationships). The test above is based on it.
- Shopify keeps [2.8 million lines of Ruby](https://shopify.engineering/shopify-monolith) in one code base and
  checks component boundaries with a tool.
- A Google paper proposes [writing a modular monolith and deciding the deployment separately](https://pages.cs.wisc.edu/~rgrandl/papers/ms.pdf),
  which is the approach taken here.
- Uber, with about 2,200 microservices, [grouped them back into domains](https://www.uber.com/blog/microservice-architecture/).
- Apache Fineract, an open-source core banking platform, has
  [archived its microservice rewrite](https://cwiki.apache.org/confluence/spaces/FINERACT/pages/66851897/FINERACT+CN+DEPRECATED).

## Order of work

1. This document.
2. A test that checks the module rules.
3. Make several `obp-web` replicas safe: one scheduler at a time, and a review of state held in memory. What
   still does not work across replicas is listed in `docs/operations/SPLIT_DEPLOYMENT.md`.
4. `instance.role` in `Boot`, with deployment notes in `docs/operations`.
5. Measure a real deployment, then decide on `obp-realtime` and `obp-dynamic`.
