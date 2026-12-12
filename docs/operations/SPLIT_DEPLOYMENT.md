# Running OBP-API as several processes

One build of OBP-API can run as one process or as several. The prop `instance.role` decides what a
process does. Without the prop a process does everything, as before.

## The roles

| Role | Schema and first data | API | gRPC | Background jobs | How many |
|---|---|---|---|---|---|
| `all` (default) | yes | yes | yes | yes | 1 |
| `migrator` | yes, then it ends | no | no | no | one run per release |
| `web` | no | yes | yes | no | as many as you need |
| `worker` | no | no | no | yes | 1 |
| `realtime` | no | no | yes | no | as many as you need |

The gRPC server also needs `grpc.server.enabled=true`. With a `realtime` process, leave that prop out
for `web`, so that long-lived streams and API requests do not share a process.

Every role except `migrator` answers `/health`, `/status` and `/alive` on `dev.port`. A `worker` or
`realtime` process answers 404 for everything else.

A process that only handles user-supplied code is a `web` process that receives only those paths. It needs
no role of its own: the proxy in front decides which paths go to it.

## What the processes share

- **The database.** Every process uses the same database and the same `db.url`.
- **Redis.** Caches, rate limits and the event streams go through it.
- **`api_instance_id`.** Give every process the same value, for example `mybank`. It is the prefix of the
  Redis keys, so processes with different values do not see each other's cache changes or events. Do not end
  the value in `final`: without that ending, each process adds its own unique part where it needs one, such as
  the locks of the background jobs.

## The order of a release

1. Run the `migrator` and wait until it ends with exit code 0.
2. Replace the `web`, `worker` and `realtime` processes.

A process that does not prepare the schema compares it with its own build when it starts. When something is
missing, it logs the first missing statements and ends with exit code 1. The platform then starts it again, so
a process that started too early recovers once the migrator is done.

Set `migration_scripts.enabled=true` and `migration_scripts.execute_all=true` on the `migrator`, or list the
scripts to run. The other processes ignore those props.
The `migrator` also creates the first admin user, so give it `super_admin_username`,
`super_admin_inital_password` and `super_admin_email`. Give `super_admin_user_ids` to every process.

## What does not work across several `web` processes

- **Trading with the `mapped` connector.** It keeps offers, orders, trades, settlements, deposits and
  withdrawals in memory, so each process has its own. A connector to a real trading system is not affected.

## An example for Kubernetes

[`split-deployment-example.yaml`](split-deployment-example.yaml) runs the migrator as a Job, two `web`
replicas, one `worker` and one `realtime` process. It expects a Secret `obp-db` with the key `url` and a Redis
reachable as `redis`. Props are environment variables: `instance.role` becomes `OBP_INSTANCE_ROLE`.
Replace the image name `obp-api:your-build` with the image of your build, the same one in every process.
