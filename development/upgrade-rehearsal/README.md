# Upgrade rehearsal

This rehearsal upgrades a database written by an older build of OBP-API to a newer build. It runs
on PostgreSQL, SQL Server, MySQL or Oracle. It checks that the newer build starts, that the schema and the rows
are as they should be, and that stored data and stored code still work.

The test suites start from an empty database. An existing deployment has tables that already hold
rows, and Users have stored data and code in them. Failures of this kind only show up when a
deployment is upgraded. The rehearsal finds them before then.

## What it does

`run.sh` takes two refs: `FROM_REF` (the older build) and `TO_REF` (the newer build). The default
`FROM_REF` is the last commit built with Scala 2.

First it builds both refs and caches each build by its commit. An older release builds a WAR file,
which runs with Jetty Runner. Later builds are a jar with a `lib` directory. It then starts the
database and Redis in Docker.

1. It boots the newer build on an empty database, `obp_reference`. This gives the schema the newer
   build creates from scratch.
2. It boots the older build on a second empty database, `obp_upgrade`. Then `exercise.py` imports
   the sandbox data, grants every Role, and stores dynamic code, such as ABAC rules, Dynamic
   Entities and dynamic resource docs. It runs a set of checks against what it stored.
3. While the older build runs, it adds rows that the newer build cannot take as they are (see
   below). It then saves the answers of the documented GET endpoints, twice. It also asks the main
   listings with paging, sorting and filter parameters, valid and refused ones. Answers that differ
   between the two runs change by themselves, so the comparison ignores them.
4. It boots the newer build on `obp_upgrade`. It compares the schema with `obp_reference`, and on
   PostgreSQL, MySQL and Oracle it compares the rows of every table before and after. It saves the GET answers again,
   first with the Redis content the older build left, then with an empty Redis. It runs the same
   checks and reports the differences. A trading offer (kept in the memory of the process) or, with
   an empty Redis, a signal channel (kept in Redis) that is no longer found is listed as `NOTINDB`
   and does not fail the rehearsal.
5. It boots the older build on the upgraded database again, to see whether going back works. This
   result is reported and does not decide whether the rehearsal passes.

### Two instances, MariaDB

With `TWO_INSTANCES=true` a second instance of the newer build starts on the database at the same time
as the first, as it does when a deployment runs more than one. Both must start without a schema error.
On PostgreSQL the creation of Liquibase's own two tables waits ten seconds, so that both instances
always try to create them. One instance then finds them already there and has to try again.

MariaDB runs as `DB_VENDOR=mysql` with a MariaDB image in `MYSQL_IMAGE`.

### Write requests

With `WRITES=true`, on PostgreSQL, the rehearsal compares how the two builds answer writes. The older
build stores data as usual. The database is then copied. The older build is sent every documented POST
and PUT request on the copy: with the example body of the endpoint, with an empty body, and with
copies of the example that hold values of the wrong type (numbers as text, text as numbers, fractions
and nulls). Each value of the example is also null in a request of its own, because with everything
null the first value to fail hides the rest.
Requests higher up in a path are sent first, and the ids that answers give are used in the later ones.
The newer build upgrades the original database and is sent the same requests. `compare-writes.txt`
lists each request the two builds answered differently. `SERVERERROR` lines are requests that only the
newer build answers with a server error. The differences are reported and do not fail the run.

After those, every documented DELETE is sent twice, with ids taken from the answers of the same build.
At the end the rows of both databases are compared. `compare-rows.txt` names each table whose row
count differs, and each column that holds other values. Ids, dates, hashes and random strings are left
out of that comparison.

The write requests end with deletions, which empty many tables. So the rows are also written out
just before the first deletion, and `compare-stored.txt` holds the differences between them.

What the requests stored is also read back through the API. `compare-reads.txt` compares the two
builds reading the rows that the older one wrote. `compare-own.txt` compares each build reading its
own rows, where only the `STATUS` lines mean much because the ids differ.

With `POPULATE=true` and `NULLS=true` as well, the older build first stores a row for most kinds of
data, and the nullable columns of those rows are set to NULL. Both builds then change and delete rows
that an earlier release could have left without values.

### Data for the reads

With `POPULATE=true`, on PostgreSQL, the older build is sent the POST and PUT requests with their
example bodies before the two builds are compared. A request that fails is sent again, up to three
times in all, since what it needs may exist by then. The newer build is then asked to read many more
kinds of stored data. `rehearsal.log` names the tables that stay empty.

### The rows it adds

`seed-dirty-data.sql` (SQL Server) and `dbtool.py seed` (the other databases) compare the two schemas. For each
table that exists in the older schema:

- If the table gets a new unique index, they add two rows with the same key.
- If the table gets a new NOT NULL column, they add two rows.

So a unique index added by a later change is covered without editing the rehearsal.

Some migrations rewrite values already stored, and the schemas cannot show these cases, because
only the migration's code says which values it renames. So each one is written by hand, in
`seed-known-cases.sql` for SQL Server and in `dbtool.py` for the others. When you write a migration
that rewrites a column of a unique key, add a case to both.

### When it passes

All of these must hold:

- the newer build answers `200` on its root endpoint;
- its log has no database error;
- the upgraded database has every unique index and column of `obp_reference` that is in use;
- every check that passed on the older build passes on the newer one, apart from the ABAC rules
  in `NEEDS_A_REWRITE` of `exercise.py`, which use what Scala 3 no longer has;
- the GET endpoints give the same status codes. An endpoint that answered with a server error on the
  older build and succeeds on the newer one is listed as `REPAIRED` and does not fail the rehearsal.

A difference in the answers does not always mean a fault. Documentation endpoints, counters and
timestamps change between builds. Read `compare-warm.txt` and `compare-cold.txt` to decide.

The row comparison is for you to read. It does not decide the result, because an upgrade is
expected to remove some duplicate rows.

## Running it on a Mac

You need Docker, Maven, Python 3 and JDK 25. For MySQL you also need the Python package
`PyMySQL[rsa]`, and for Oracle `oracledb`. An older release may also need JDK 11. The script
finds each JDK with `/usr/libexec/java_home`; you can also set `JAVA_HOME_FROM` and `JAVA_HOME_TO`.
The SQL Server images are built for amd64 only, so Docker emulates them on Apple silicon, which
makes the boots slower.

```bash
development/upgrade-rehearsal/run.sh                       # from the last Scala 2 build to HEAD
development/upgrade-rehearsal/run.sh <from-ref> <to-ref>
```

The exit code is 0 when the rehearsal passes. `result.txt` in the log directory says `PASS` or
gives the reason it failed.

Settings, all optional:

| Variable | Default | Meaning |
|---|---|---|
| `DB_VENDOR` | `postgres` | `postgres`, `sqlserver`, `mysql` or `oracle` |
| `EXERCISE` | `true` | `false` skips the HTTP data, checks and answers |
| `FROM_MIGRATIONS` | `true` | Whether the older build runs its migration scripts |
| `JDK_FROM` | `25` | JDK major version of the older build |
| `BUILD_ONLY` | `false` | `true` builds both refs and stops |
| `WORK_DIR` | `$TMPDIR/obp-upgrade-rehearsal` | Sources, builds and props |
| `CACHE_DIR` | `$WORK_DIR/cache` | Builds, kept by commit |
| `LOG_DIR` | `$WORK_DIR/logs` | Logs; the passwords are removed from them at the end |
| `POSTGRES_IMAGE` | `postgres:16-alpine` | PostgreSQL version |
| `MSSQL_IMAGE` | `mcr.microsoft.com/mssql/server:2017-CU20-ubuntu` | SQL Server version |
| `MYSQL_IMAGE` | `mysql:8.4` | MySQL version; it is started with `lower_case_table_names=1` |
| `ORACLE_IMAGE` | `gvenzl/oracle-free:23-slim` | Oracle version |
| `MYSQL_PORT`, `ORACLE_PORT` | `13306`, `15521` | Local ports |
| `POSTGRES_PORT`, `MSSQL_PORT`, `REDIS_PORT`, `API_PORT` | `15432`, `14334`, `16380`, `18086` | Local ports; `REDIS_PORT` + 1 is used too |
| `BOOT_TIMEOUT` | `900` | Seconds each boot may take to answer |
| `KEEP_CONTAINERS` | `false` | `true` keeps the containers running afterwards |
| `MAVEN_ARGS` | | Passed to Maven, e.g. `-Dmaven.repo.local=...` |

## Reading the logs

| File | Content |
|---|---|
| `rehearsal.log` | What was done, with timings, the main findings and the result |
| `exercise.log` | `SEED` and `CHECK` lines from `exercise.py` |
| `seed.txt` | `CANDIDATE`, `SEEDED` and `SKIPPED` lines from the added rows |
| `data.txt` | PostgreSQL, MySQL and Oracle: the tables whose rows changed |
| `check-schema.txt` | `MISSING` and `ONLYUPGRADED` lines, or a single `OK` line |
| `schema-errors.txt` | Database errors found in `boot-to-upgrade.log` |
| `compare-warm.txt`, `compare-cold.txt` | `BROKEN`, `KNOWN`, `STATUS`, `REPAIRED`, `SHAPE`, `VALUE` and `ORDER` lines |
| `checks-*.json`, `answers-*.json` | The full check results and GET answers |
| `boot-*.log` | Output of each boot |
| `build-from.log`, `build-to.log` | Maven output, when a build ran |

A `SKIPPED` line means that the older schema itself refused the added rows, for example because it
already had a narrower unique index. Such a table cannot hold duplicates for the new index either.

## In GitHub Actions

`.github/workflows/upgrade_rehearsal.yml` runs the same script for five cases: PostgreSQL, MySQL,
Oracle and SQL Server 2022 from the last Scala 2 build, and SQL Server 2017 from an older release.
The older build was not made for MySQL or Oracle, so those two cases need help:

- On MySQL its database uses the character set `utf8mb3`, because it cannot create its schema in a
  `utf8mb4` one. It also stops on six index names and two index keys that are longer than MySQL allows.
  `run.sh` then makes those indexes by hand (`mysql-old-build-indexes.sql`) and starts it again.
  It runs without its migration scripts, which use `ADD COLUMN IF NOT EXISTS`, a form MySQL does
  not have.
- On Oracle it runs without its migration scripts, because with them it stops with `ORA-03050`: one
  script names a column `COLUMN`. No data is stored through its API, because Oracle keeps an empty
  string as NULL, so the older build never finds a system Role it has granted. The case checks that
  the newer build adopts the schema and keeps the rows.

Start it from the Actions tab with `from_ref` and `to_ref`, both optional. The logs are uploaded as
`rehearsal-logs-<number>` artifacts.

## Columns that are NULL

Older builds added columns to existing tables without filling them, so real databases hold NULL where
the seeded one does not. With `NULLS=true` (PostgreSQL only) the nullable columns of the older
database are set to NULL before the two builds are asked anything. Ids and the columns needed to log
in are left alone. `nulls.txt` lists what was changed.

## Rolling upgrade

With `ROLLING=true` (PostgreSQL only) the older build keeps running while the newer one starts on
the same database and Redis. Requests then go to both: tokens and consents made on one build are used
on the other, a record made on one is read and deleted through the other, and every GET endpoint is
asked on one build and then on the other, so that the second reads what the first cached. Calls sent
to the two builds in turn must also use up one rate limit count. The
differences are listed in `rolling-from-first.txt` and `rolling-to-first.txt`. They are reported and
do not fail the run.

## Account lists from the bank, and Gateway Login

`BANK_ACCOUNTS=true` (PostgreSQL only) routes `getBankAccountsForUser` to a bank that the harness runs.
The bank gives one list of accounts after another: a view added, a view removed, an account removed,
a view or an account that does not exist, the same account twice, no accounts. After each list the
user is refreshed, and the accounts and views the user then has are recorded. One user also signs in
through Gateway Login. `compare-lists.txt` holds the differences between the answers of the two
builds, and `compare-rows.txt` the differences between the rows they left behind.

A first sign in through Gateway Login fails in both builds. A new user cannot be created, because
both the REST and the mapped connector need the user to exist before they can list accounts. It fails
for a user who exists too. No request can create such a user, so the run stores one in the older
database. The builds are compared on the later sign ins of that
user, which work.

## Payments and consents

`FLOWS=true` (PostgreSQL only) runs requests that only work one after the other, each with the ids
that the request before it answered. The older build starts payments of every type above the challenge
threshold, consents, a consent request, Berlin Group payments and a signing basket, an account access
request and a chat room. Nothing is finished there. Both builds then finish everything from a copy of
that database, with a wrong passcode first and the right one next. Then they run every flow once more
from its beginning. They do the same with records that are made first and then changed, decided or
deleted, such as customers, groups, organisations, views, API product subscriptions, dynamic entities,
retention runs and market orders. `compare-flows.txt` holds the differences between the answers of the two builds,
and `compare-rows.txt` the differences between the rows they left behind. The log gives the number of
steps that succeeded: a step that fails in both builds compares no more than its error.

## Code an operator stored

`STORED_CODE=true` (PostgreSQL only) tests the code that an operator keeps in the database. The older
build saves a Scala, a Java and a JavaScript body for every connector method. It also stores a dynamic
message doc in each language and an endpoint that calls them. The run has three parts, and each part
uses both builds, each on its own copy of the database:

- `compare-stored.txt`: dynamic code needs approval. The older build approved half of the changes, and
  each build approves the others. Then each build runs everything that is stored.
- `compare-stored-limited.txt`: stored code may call only the listed OBP methods. The list holds the
  calls that the older build finds in the endpoint `rehearsalPlain`. Both builds must accept that
  endpoint and refuse the bodies that call something else.
- `compare-stored-all.txt`: each build saves every body again. Then one connector method at a time
  answers with its JavaScript body.

A refusal is compared by its status and error code. The full text is in `exercise.log`.

## RabbitMQ

Set `RABBITMQ=true` to run the bank replies over the RabbitMQ connector (PostgreSQL only). The script
starts a RabbitMQ server and answers as the bank's Adapter. It also compares the message each
connector method sends, in `compare-connector.txt`. It needs the Python package `pika`.

## Connector messages

With `CONNECTOR_MESSAGES=true` (PostgreSQL only) one connector method at a time is routed to the REST
connector, which is pointed at a server inside `exercise.py`. Both builds get the same API requests,
each on its own copy of the seeded database. `compare-connector.txt` lists the messages that differ.
Ids, dates and other values that change from one request to the next are left out. The differences
are reported and do not fail the run.

With `CONNECTOR_REPLIES=true` (PostgreSQL only) the same server replies to the connector. It sends
the example reply of the message docs, and then changed forms of it: each field removed, set to null
or given another type, error statuses and text that is not JSON. Both builds get identical replies.
`compare-replies.txt` lists where the API then answers with another status, another body or another
error code. A difference in the wording of an error is only counted.

With `AKKA=true` (PostgreSQL only) nine connector methods are routed to the akka connector. Its
adapter runs inside the same build, so the messages are serialised and read back. `compare-akka.txt`
compares the two builds. An adapter built from the older code and called by the newer build is not
covered.

## gRPC services

Set `GRPC=true` to compare the gRPC services of the two builds (PostgreSQL only). Both builds are
started with the gRPC server on port `GRPC_PORT`. The script lists the services, calls `getBanks`
with and without a token, and reads one message from each stream. It needs the Python packages
`grpcio-tools` and `grpcio-reflection`. The differences are in `compare-grpc.txt`.

## Elasticsearch

Set `SEARCH=true` to compare the search endpoints of the two builds (PostgreSQL only). The script
starts an Elasticsearch server, fills it with the same rows for each build, and sends both the same
searches. It records each answer, the requests the build sends to Elasticsearch, and the fields it
writes for the metrics. The differences are in `compare-searches.txt`.

## Webhooks

Set `WEBHOOKS=true` to compare what webhooks receive from the two builds (PostgreSQL only). The
account, notification and Dynamic Entity webhooks are registered on the older build only, so the
newer build sends from what is in the database. The differences are in `compare-webhooks.txt`.
