#!/usr/bin/env bash
#
# Upgrade rehearsal on PostgreSQL, SQL Server, MySQL or Oracle (DB_VENDOR).
#
# It boots an older build (FROM_REF) on an empty database, so the database gets that
# build's schema. It then adds rows that the newer build (TO_REF) cannot index as they are:
# duplicates under each unique index the newer build adds to an existing table, and rows in each
# existing table that gets a new NOT NULL column. Finally it boots the newer build on that database
# and checks that it starts and that it created every unique index it declares.
#
# The list of indexes and columns is not written by hand. The newer build is first booted on a
# second, empty database. Comparing that schema with the older one gives the list.
#
# The rehearsal passes when the newer build answers on its root endpoint, its log has no schema
# error, and the upgraded database has every unique index the empty one has.
#
# With EXERCISE=true it also uses both builds over HTTP: exercise.py stores data and dynamic code on
# the older build, then checks on the newer build that all of it still works and that the GET
# endpoints answer the same.
#
# With POPULATE=true (PostgreSQL only) the older build is also sent every documented POST and PUT with
# its example body, so that the newer build is asked to read many more kinds of stored data.
# With WRITES=true (PostgreSQL only) it does something else: it sends the same POST and PUT requests
# to both builds, each on its own copy of the seeded database, and reports where they answer differently.
# POPULATE=true and NULLS=true then change the seeded database before it is copied.
#
# With ROLLING=true (PostgreSQL only) it leaves the older build running while the newer one starts on
# the same database and Redis, and sends requests to both, as during a rolling upgrade.
#
# With GRPC=true (PostgreSQL only) it calls the gRPC services of both builds and compares what they
# answer and push. Needs the Python packages grpcio-tools and grpcio-reflection.
#
# With WEBHOOKS=true (PostgreSQL only) it registers webhooks on the older build and compares what
# they receive from each build.
#
# With CONNECTOR_MESSAGES=true (PostgreSQL only) it compares what the two builds send to a bank
# through the REST connector.
#
# With CONNECTOR_REPLIES=true (PostgreSQL only) it compares what the two builds answer when the bank
# behind the REST connector replies in different ways.
#
# With NULLS=true (PostgreSQL only) the nullable columns of the older database are set to NULL
# before the two builds are compared.
#
# With AKKA=true (PostgreSQL only) both builds are asked through the akka connector.
#
# With BANK_ACCOUNTS=true (PostgreSQL only) a bank of our own gives both builds changing lists of a
# user's accounts, and one user signs in through Gateway Login.
#
# With STORED_CODE=true (PostgreSQL only) the older build stores a body for every connector method in
# each language, and both builds save and run them, also with approval and the allowlist switched on.
#
# With FLOWS=true (PostgreSQL only) payments, consents and other requests that belong together are
# left open on the older build, and both builds finish them.
#
# Usage: development/upgrade-rehearsal/run.sh [FROM_REF] [TO_REF]
# See development/upgrade-rehearsal/README.md for the settings and how to read the result.

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="${REPO:-$(git -C "$HERE" rev-parse --show-toplevel)}"

FROM_REF="${1:-${FROM_REF:-5cf322eee41e5f5231e42101dc103079830a66f5}}"
TO_REF="${2:-${TO_REF:-HEAD}}"

WORK_DIR="${WORK_DIR:-${RUNNER_TEMP:-${TMPDIR:-/tmp}}/obp-upgrade-rehearsal}"
WORK_DIR="${WORK_DIR%/}"
CACHE_DIR="${CACHE_DIR:-$WORK_DIR/cache}"
LOG_DIR="${LOG_DIR:-$WORK_DIR/logs}"

DB_VENDOR="${DB_VENDOR:-postgres}"
EXERCISE="${EXERCISE:-true}"
WRITES="${WRITES:-false}"
POPULATE="${POPULATE:-false}"
ROLLING="${ROLLING:-false}"
CONNECTOR_MESSAGES="${CONNECTOR_MESSAGES:-false}"
CONNECTOR_REPLIES="${CONNECTOR_REPLIES:-false}"
RABBITMQ="${RABBITMQ:-false}"
RABBITMQ_IMAGE="${RABBITMQ_IMAGE:-rabbitmq:3.13-alpine}"
RABBITMQ_PORT="${RABBITMQ_PORT:-15673}"
# The bank replies, over the RabbitMQ connector.
[ "$RABBITMQ" != true ] || CONNECTOR_REPLIES=true
NULLS="${NULLS:-false}"
AKKA="${AKKA:-false}"
BANK_ACCOUNTS="${BANK_ACCOUNTS:-false}"
FLOWS="${FLOWS:-false}"
JOBS="${JOBS:-false}"
STORED_CODE="${STORED_CODE:-false}"
# More settings for the next start of a build, separated by spaces.
EXTRA_PROPS=""
GRPC="${GRPC:-false}"
GRPC_PORT="${GRPC_PORT:-15051}"
WEBHOOKS="${WEBHOOKS:-false}"
WEBHOOK_PORT="${WEBHOOK_PORT:-18099}"
SEARCH="${SEARCH:-false}"
ELASTIC_IMAGE="${ELASTIC_IMAGE:-docker.elastic.co/elasticsearch/elasticsearch:8.19.0}"
ELASTIC_PORT="${ELASTIC_PORT:-19200}"
ELASTIC_PROXY_PORT="${ELASTIC_PROXY_PORT:-19201}"
# Whether the older build runs its migration scripts, as a deployment that keeps them on does.
FROM_MIGRATIONS="${FROM_MIGRATIONS:-true}"
JDK_FROM="${JDK_FROM:-25}"
POSTGRES_IMAGE="${POSTGRES_IMAGE:-postgres:16-alpine}"
POSTGRES_PORT="${POSTGRES_PORT:-15432}"
MSSQL_IMAGE="${MSSQL_IMAGE:-mcr.microsoft.com/mssql/server:2017-CU20-ubuntu}"
MYSQL_IMAGE="${MYSQL_IMAGE:-mysql:8.4}"
# MariaDB runs as DB_VENDOR=mysql with a MariaDB image, whose client has another name.
case "$MYSQL_IMAGE" in mariadb*) MYSQL_CLIENT=mariadb ;; *) MYSQL_CLIENT=mysql ;; esac
# Whether two instances of the newer build start at once on the database to upgrade.
TWO_INSTANCES="${TWO_INSTANCES:-false}"
MYSQL_PORT="${MYSQL_PORT:-13306}"
ORACLE_IMAGE="${ORACLE_IMAGE:-gvenzl/oracle-free:23-slim}"
ORACLE_PORT="${ORACLE_PORT:-15521}"
REDIS_IMAGE="${REDIS_IMAGE:-redis:7-alpine}"
MSSQL_PORT="${MSSQL_PORT:-14334}"
REDIS_PORT="${REDIS_PORT:-16380}"
API_PORT="${API_PORT:-18086}"
BOOT_TIMEOUT="${BOOT_TIMEOUT:-900}"
KEEP_CONTAINERS="${KEEP_CONTAINERS:-false}"
SANDBOX_FILE="${SANDBOX_FILE:-$REPO/obp-api/src/main/scala/code/api/sandbox/example_data/example_import.json}"
JETTY_RUNNER_VERSION="${JETTY_RUNNER_VERSION:-9.4.58.v20250814}"

CONTAINER_PREFIX="${CONTAINER_PREFIX:-obp-upgrade-rehearsal}"
MSSQL_CONTAINER="$CONTAINER_PREFIX-mssql"
POSTGRES_CONTAINER="$CONTAINER_PREFIX-postgres"
MYSQL_CONTAINER="$CONTAINER_PREFIX-mysql"
ORACLE_CONTAINER="$CONTAINER_PREFIX-oracle"
REDIS_CONTAINER="$CONTAINER_PREFIX-redis"
RABBITMQ_CONTAINER="$CONTAINER_PREFIX-rabbitmq"
ELASTIC_CONTAINER="$CONTAINER_PREFIX-elasticsearch"
UPGRADE_DB="obp_upgrade"
REFERENCE_DB="obp_reference"

# A throwaway password for a container that is removed at the end. It is kept out of the logs.
SA_PASSWORD="${SA_PASSWORD:-Rh1!$(openssl rand -hex 12)}"
# Logins of the throwaway server the rehearsal talks to.
ADMIN_PASSWORD="Rh1!$(openssl rand -hex 12)Aa"  # NOSONAR made up for each run
CONSUMER_KEY="$(openssl rand -hex 20)"
CONSUMER_SECRET="$(openssl rand -hex 20)"

START_SECONDS=$SECONDS
APP_PID=""
OTHER_PID=""

log() { printf '[%s] %s\n' "$(date -u +%H:%M:%S)" "$*" | tee -a "$LOG_DIR/rehearsal.log"; }
fail() { log "FAIL: $*"; echo "FAIL: $*" > "$LOG_DIR/result.txt"; exit 1; }

java_home_for() {
  # $1 is the major version. GitHub's setup-java exports JAVA_HOME_<v>_X64; macOS has java_home.
  local version="$1" from_env
  from_env="$(printenv "JAVA_HOME_${version}_X64" || true)"
  if [ -n "$from_env" ]; then echo "$from_env"; return; fi
  from_env="$(printenv "JAVA_HOME_${version}_ARM64" || true)"
  if [ -n "$from_env" ]; then echo "$from_env"; return; fi
  if [ -x /usr/libexec/java_home ]; then /usr/libexec/java_home -v "$version"; return; fi
  echo "No JDK $version found. Set JAVA_HOME_FROM or JAVA_HOME_TO." >&2
  return 1
}

sqlcmd() {
  # Runs sqlcmd inside the SQL Server container. The 2017 and 2019 images have mssql-tools,
  # the 2022 image has mssql-tools18, which also needs -C to accept the self-signed certificate.
  if docker exec "$MSSQL_CONTAINER" test -x /opt/mssql-tools18/bin/sqlcmd; then
    docker exec "$MSSQL_CONTAINER" /opt/mssql-tools18/bin/sqlcmd -C -S localhost -U sa -P "$SA_PASSWORD" -b "$@"
  else
    docker exec "$MSSQL_CONTAINER" /opt/mssql-tools/bin/sqlcmd -S localhost -U sa -P "$SA_PASSWORD" -b "$@"
  fi
}

run_sql_file() {
  # $1 database, $2 SQL file; the rest is passed to sqlcmd (e.g. -v NAME=value).
  local db="$1" file="$2"; shift 2
  # unique-keys.sql is included by other files with :r, so it goes into the container as well.
  docker cp "$HERE/unique-keys.sql" "$MSSQL_CONTAINER:/tmp/unique-keys.sql" >/dev/null
  docker cp "$file" "$MSSQL_CONTAINER:/tmp/$(basename "$file")" >/dev/null
  sqlcmd -d "$db" -I -W -s '|' "$@" -i "/tmp/$(basename "$file")"
}

stop_app() {
  if [ -n "$APP_PID" ] && kill -0 "$APP_PID" 2>/dev/null; then
    kill "$APP_PID" 2>/dev/null || true
    for _ in $(seq 1 60); do kill -0 "$APP_PID" 2>/dev/null || break; sleep 1; done
    kill -9 "$APP_PID" 2>/dev/null || true
  fi
  APP_PID=""
}

redact_logs() {
  # The logs get uploaded, so the throwaway logins are taken out of them.
  local f secret
  for f in "$LOG_DIR"/*; do
    [ -f "$f" ] || continue
    for secret in "$SA_PASSWORD" "$ADMIN_PASSWORD" "$CONSUMER_KEY" "$CONSUMER_SECRET"; do
      sed -i.bak "s/$(printf '%s' "$secret" | sed 's/[][\/.*^$!]/\\&/g')/***/g" "$f" && rm -f "$f.bak"
    done
  done
}

cleanup() {
  local status=$?
  stop_app
  [ -n "$OTHER_PID" ] && kill "$OTHER_PID" 2>/dev/null
  if [ "$KEEP_CONTAINERS" != "true" ]; then
    docker rm -f "$MSSQL_CONTAINER" "$POSTGRES_CONTAINER" "$MYSQL_CONTAINER" "$ORACLE_CONTAINER" \
      "$REDIS_CONTAINER" "$REDIS_CONTAINER-reference" "$ELASTIC_CONTAINER" "$RABBITMQ_CONTAINER" >/dev/null 2>&1 || true
  fi
  rm -rf "$WORK_DIR/src-from" "$WORK_DIR/src-to"
  [ -d "$LOG_DIR" ] && redact_logs
  log "Finished in $((SECONDS - START_SECONDS))s with exit code $status. Logs: $LOG_DIR"
  exit $status
}

mkdir -p "$WORK_DIR" "$CACHE_DIR" "$LOG_DIR"
rm -f "$LOG_DIR"/*.log "$LOG_DIR"/*.txt
trap cleanup EXIT

FROM_SHA="$(git -C "$REPO" rev-parse --verify "$FROM_REF^{commit}")"
TO_SHA="$(git -C "$REPO" rev-parse --verify "$TO_REF^{commit}")"
JAVA_HOME_FROM="${JAVA_HOME_FROM:-$(java_home_for "$JDK_FROM")}"
JAVA_HOME_TO="${JAVA_HOME_TO:-$(java_home_for 25)}"
log "FROM $FROM_REF = $FROM_SHA (JDK $JAVA_HOME_FROM)"
log "TO   $TO_REF = $TO_SHA (JDK $JAVA_HOME_TO)"
log "Database $DB_VENDOR"

# ---------------------------------------------------------------------------------------------
# Build both refs. Each build is cached by commit, so a second run with the same refs skips it.
# ---------------------------------------------------------------------------------------------

checkout() {
  # $1 commit, $2 directory. A clone that shares this repository's objects, not a linked worktree:
  # the git plugins of the builds use JGit, which cannot read a linked worktree's .git file.
  rm -rf "$2"
  git clone -q --shared --no-checkout "$REPO" "$2"
  git -C "$2" checkout -q --detach "$1"
}

build() {
  # $1 source directory, $2 JDK home, $3 log file. A failed dependency download leaves a marker
  # in the local Maven repository, and Maven does not try that dependency again until -U says so,
  # so a failed build is tried once more with -U.
  local attempt
  for attempt in 1 2; do
    ( cd "$1" && JAVA_HOME="$2" PATH="$2/bin:$PATH" MAVEN_OPTS="-Xmx3G -Xss2m -XX:MaxMetaspaceSize=1G" \
        mvn -B $([ "$attempt" = 2 ] && echo -U) clean package -Pprod -DskipTests -Dmaven.test.skip=true ) \
      >> "$3" 2>&1 && return 0
    [ "$attempt" = 1 ] && log "Build in $1 failed; trying once more with -U"
  done
  return 1
}

FROM_DIR="$CACHE_DIR/from-$FROM_SHA"
if [ ! -f "$FROM_DIR/obp-api.jar" ] && [ ! -f "$FROM_DIR/obp-api.war" ]; then
  log "Building FROM (older build)"
  checkout "$FROM_SHA" "$WORK_DIR/src-from"
  t=$SECONDS
  build "$WORK_DIR/src-from" "$JAVA_HOME_FROM" "$LOG_DIR/build-from.log" \
    || fail "the FROM build failed, see build-from.log"
  mkdir -p "$FROM_DIR"
  # Old releases build a WAR file; later ones build a jar with its lib directory.
  if [ -f "$WORK_DIR/src-from/obp-api/target/obp-api.jar" ]; then
    cp -R "$WORK_DIR/src-from/obp-api/target/lib" "$FROM_DIR/"
    cp "$WORK_DIR/src-from/obp-api/target/obp-api.jar" "$FROM_DIR/"
  else
    cp "$(ls "$WORK_DIR"/src-from/obp-api/target/obp-api-*.war | head -1)" "$FROM_DIR/obp-api.war"
  fi
  log "FROM built in $((SECONDS - t))s"
else
  log "FROM build found in the cache"
fi

TO_JAR_DIR="$CACHE_DIR/to-$TO_SHA"
if [ ! -f "$TO_JAR_DIR/obp-api.jar" ]; then
  log "Building TO (newer build, a jar with its lib directory)"
  checkout "$TO_SHA" "$WORK_DIR/src-to"
  t=$SECONDS
  build "$WORK_DIR/src-to" "$JAVA_HOME_TO" "$LOG_DIR/build-to.log" \
    || fail "the TO build failed, see build-to.log"
  rm -rf "$TO_JAR_DIR" && mkdir -p "$TO_JAR_DIR"
  cp -R "$WORK_DIR/src-to/obp-api/target/lib" "$TO_JAR_DIR/"
  cp "$WORK_DIR/src-to/obp-api/target/obp-api.jar" "$TO_JAR_DIR/"
  log "TO built in $((SECONDS - t))s"
else
  log "TO build found in the cache"
fi

if [ "${BUILD_ONLY:-false}" = true ]; then exit 0; fi

JETTY_RUNNER="$CACHE_DIR/jetty-runner-$JETTY_RUNNER_VERSION.jar"
if [ -f "$FROM_DIR/obp-api.war" ] && [ ! -f "$JETTY_RUNNER" ]; then
  curl -fsSL --proto '=https' --tlsv1.2 -o "$JETTY_RUNNER" \
    "https://repo1.maven.org/maven2/org/eclipse/jetty/jetty-runner/$JETTY_RUNNER_VERSION/jetty-runner-$JETTY_RUNNER_VERSION.jar"
fi

# ---------------------------------------------------------------------------------------------
# Databases
# ---------------------------------------------------------------------------------------------

log "Starting $DB_VENDOR and Redis"
docker rm -f "$MSSQL_CONTAINER" "$POSTGRES_CONTAINER" "$MYSQL_CONTAINER" "$ORACLE_CONTAINER" "$REDIS_CONTAINER" >/dev/null 2>&1 || true
docker run -d --name "$REDIS_CONTAINER" -p "$REDIS_PORT:6379" "$REDIS_IMAGE" >/dev/null
if [ "$DB_VENDOR" = postgres ]; then
  docker run -d --name "$POSTGRES_CONTAINER" -e "POSTGRES_PASSWORD=$SA_PASSWORD" \
    -p "$POSTGRES_PORT:5432" "$POSTGRES_IMAGE" -c max_connections=200 >/dev/null
  for i in $(seq 1 60); do
    # Over TCP: the image first runs a server that only listens on the socket.
    docker exec "$POSTGRES_CONTAINER" pg_isready -h 127.0.0.1 -U postgres >/dev/null 2>&1 && break
    [ "$i" = 60 ] && fail "PostgreSQL did not start"
    sleep 2
  done
  for db in "$UPGRADE_DB" "$REFERENCE_DB"; do
    docker exec "$POSTGRES_CONTAINER" createdb -U postgres "$db"
  done
elif [ "$DB_VENDOR" = mysql ]; then
  # lower_case_table_names can only be set while the server initialises its data directory.
  docker run -d --name "$MYSQL_CONTAINER" -e "MYSQL_ROOT_PASSWORD=$SA_PASSWORD" -p "$MYSQL_PORT:3306" \
    "$MYSQL_IMAGE" --max-connections=400 --lower-case-table-names=1 >/dev/null
  for i in $(seq 1 90); do
    # Over TCP: the image first runs a server that only listens on the socket.
    docker exec "$MYSQL_CONTAINER" "$MYSQL_CLIENT" -h 127.0.0.1 -uroot "-p$SA_PASSWORD" -e 'SELECT 1' >/dev/null 2>&1 && break
    [ "$i" = 90 ] && fail "MySQL did not start"
    sleep 2
  done
  # The last Scala 2 build cannot create its schema in a utf8mb4 database, which is the default of
  # MySQL 8: one of its unique indexes is then longer than MySQL allows. So a deployment that can be
  # upgraded uses utf8mb3 or latin1. The newer build starts from scratch on the default.
  docker exec "$MYSQL_CONTAINER" "$MYSQL_CLIENT" -h 127.0.0.1 -uroot "-p$SA_PASSWORD" \
    -e "CREATE DATABASE $UPGRADE_DB CHARACTER SET utf8mb3; CREATE DATABASE $REFERENCE_DB;" >/dev/null 2>&1 \
    || fail "could not create the MySQL databases"
  # Each database has a login that sees nothing else, as in a deployment. The last Scala 2 build does
  # not start otherwise: it takes the tables of the other database for its own.
  for db in "$UPGRADE_DB" "$REFERENCE_DB"; do
    docker exec "$MYSQL_CONTAINER" "$MYSQL_CLIENT" -h 127.0.0.1 -uroot "-p$SA_PASSWORD" \
      -e "CREATE USER '$db'@'%' IDENTIFIED BY '$SA_PASSWORD'; GRANT ALL PRIVILEGES ON $db.* TO '$db'@'%';" >/dev/null 2>&1 \
      || fail "could not create the MySQL logins"
  done
elif [ "$DB_VENDOR" = oracle ]; then
  docker run -d --name "$ORACLE_CONTAINER" -e "ORACLE_PASSWORD=$SA_PASSWORD" -p "$ORACLE_PORT:1521" "$ORACLE_IMAGE" >/dev/null
  for i in $(seq 1 90); do
    docker exec "$ORACLE_CONTAINER" healthcheck.sh >/dev/null 2>&1 && break
    [ "$i" = 90 ] && fail "Oracle did not start"
    sleep 5
  done
  # On Oracle a user's schema holds its tables, so the two "databases" are two users.
  { echo "WHENEVER SQLERROR EXIT FAILURE"
    for db in "$UPGRADE_DB" "$REFERENCE_DB"; do
      echo "CREATE USER $db IDENTIFIED BY \"$SA_PASSWORD\" QUOTA UNLIMITED ON users;"
      echo "GRANT CONNECT, RESOURCE, CREATE VIEW, CREATE SEQUENCE, CREATE TRIGGER TO $db;"
    done
  } | docker exec -i "$ORACLE_CONTAINER" sqlplus -S "system/\"$SA_PASSWORD\"@//localhost/FREEPDB1" > "$LOG_DIR/oracle-users.log" 2>&1 \
    || fail "could not create the Oracle users, see oracle-users.log"
else
  # The SQL Server images are built for amd64 only; on an arm64 Mac Docker emulates them.
  docker run -d --name "$MSSQL_CONTAINER" --platform linux/amd64 -e ACCEPT_EULA=Y \
    -e "SA_PASSWORD=$SA_PASSWORD" -e "MSSQL_SA_PASSWORD=$SA_PASSWORD" \
    -p "$MSSQL_PORT:1433" "$MSSQL_IMAGE" >/dev/null
  for i in $(seq 1 90); do
    sqlcmd -Q "SELECT 1" >/dev/null 2>&1 && break
    [ "$i" = 90 ] && fail "SQL Server did not start"
    sleep 2
  done
  sqlcmd -Q "CREATE DATABASE $UPGRADE_DB; CREATE DATABASE $REFERENCE_DB;" >/dev/null
  sqlcmd -h -1 -Q "SET NOCOUNT ON; SELECT @@VERSION" | head -1 | tee -a "$LOG_DIR/rehearsal.log"
fi

# ---------------------------------------------------------------------------------------------
# Booting a build
# ---------------------------------------------------------------------------------------------

db_props() {
  # $1 database. With & inside, so it is not passed through eval anywhere.
  if [ "$DB_VENDOR" = postgres ]; then
    echo "db.driver=org.postgresql.Driver"
    echo "db.url=jdbc:postgresql://localhost:$POSTGRES_PORT/$1?user=postgres&password=$SA_PASSWORD"
  elif [ "$DB_VENDOR" = mysql ]; then
    echo "db.driver=com.mysql.cj.jdbc.Driver"
    echo "db.url=jdbc:mysql://localhost:$MYSQL_PORT/$1?user=$1&password=$SA_PASSWORD&allowPublicKeyRetrieval=true&useSSL=false"
  elif [ "$DB_VENDOR" = oracle ]; then
    echo "db.driver=oracle.jdbc.OracleDriver"
    echo "db.url=jdbc:oracle:thin:@//localhost:$ORACLE_PORT/FREEPDB1"
    echo "db.user=$1"
    echo "db.password=$SA_PASSWORD"
  else
    echo "db.driver=com.microsoft.sqlserver.jdbc.SQLServerDriver"
    echo "db.url=jdbc:sqlserver://localhost:$MSSQL_PORT;databaseName=$1;user=sa;password=$SA_PASSWORD;encrypt=false"
  fi
}

write_props() {
  # $1 props directory, $2 database, $3 whether migration scripts run
  mkdir -p "$1"
  cat > "$1/production.default.props" <<EOF
connector=star
starConnector_supported_types=mapped,internal,rest_vMar2019$([ "$AKKA" = true ] && echo ,akka)
hostname=http://localhost:${HOSTNAME_PORT:-$API_PORT}
dev.port=$API_PORT
$(db_props "$2")
cache.redis.url=localhost
cache.redis.port=$REDIS_PORT
migration_scripts.enabled=$3
migration_scripts.execute_all=$3
hikari.maximumPoolSize=20
transactionRequests_enabled=true
transactionRequests_supported_types=SANDBOX_TAN
super_admin_username=rehearsal.admin
super_admin_inital_password=$ADMIN_PASSWORD
super_admin_email=rehearsal-admin@example.com
oidc_operator_username=rehearsal.oidc
oidc_operator_initial_password=$ADMIN_PASSWORD
oidc_operator_email=rehearsal-oidc@example.com
oidc_operator_consumer_key=$CONSUMER_KEY
oidc_operator_consumer_secret=$CONSUMER_SECRET
allow_sandbox_data_import=true
allow_public_views=true
allow_user_generated_scala_code=true
allow_user_generated_scala_code_without_sandbox=true
authUser.skipEmailValidation=true
methodRouting.cache.ttl.seconds=0
EOF
  if [ "$GRPC" = true ]; then
    printf '%s\n' grpc.server.enabled=true "grpc.server.port=$GRPC_PORT" grpc.log_cache_stream.enabled=true \
      grpc.metrics_stream.enabled=true write_metrics=true redis_logging_enabled=true >> "$1/production.default.props"
  fi
  if [ "$BANK_ACCOUNTS" = true ]; then
    printf '%s\n' allow_gateway_login=true "gateway.host=127.0.0.1,0:0:0:0:0:0:0:1,::1" >> "$1/production.default.props"
  fi
  if [ "$FLOWS" = true ]; then
    # A setting that is given twice keeps its last value. DUMMY makes 123 the passcode of every challenge.
    printf '%s\n' transactionRequests_supported_types=SANDBOX_TAN,ACCOUNT,ACCOUNT_OTP,COUNTERPARTY,SEPA,SIMPLE,FREE_FORM,HOLD,SEPA_CREDIT_TRANSFERS \
      transactionRequest.challenge.ttl.seconds=7200 suggested_default_sca_method=DUMMY mail.test.mode=true \
      consents.allowed=true consumer_validation_method_for_consent=CONSUMER_KEY_VALUE berlin_group_mandatory_headers=X-Request-ID \
      signing_basket_authorisation_enabled=true files.personal.enabled_bank_ids=obp-bank-x-gh \
      retention.minimum_retain_days=0 retention.archive.enabled=true retention.delete.enabled=true \
      additional_system_views=ReadAccountsBerlinGroup,ReadBalancesBerlinGroup,ReadTransactionsBerlinGroup,InitiatePaymentsBerlinGroup,ReadAccountsBasic,ReadBalances,ReadTransactionsBasic,ReadTransactionsDebits \
      >> "$1/production.default.props"
    for kind in SANDBOX_TAN ACCOUNT ACCOUNT_OTP COUNTERPARTY SEPA SIMPLE FREE_FORM HOLD SEPA_CREDIT_TRANSFERS; do
      echo "${kind}_OTP_INSTRUCTION_TRANSPORT=dummy" >> "$1/production.default.props"
    done
  fi
  if [ "$WEBHOOKS" = true ]; then
    printf '%s\n' webhook.allow_http=true webhook.allow_private_addresses=true >> "$1/production.default.props"
  fi
  if [ "$RABBITMQ" = true ]; then
    printf '%s\n' "starConnector_supported_types=mapped,internal,rest_vMar2019,rabbitmq_vOct2024" \
      rabbitmq_connector.host=127.0.0.1 "rabbitmq_connector.port=$RABBITMQ_PORT" rabbitmq_connector.username=guest \
      rabbitmq_connector.password=guest rabbitmq_connector.virtual_host=/ rabbitmq_connector.response_timeout=10000 \
      >> "$1/production.default.props"
  fi
  if [ "$SEARCH" = true ]; then
    # The client of this code takes the port from the tcp setting and speaks HTTP to it.
    printf '%s\n' allow_elasticsearch=true allow_elasticsearch_warehouse=true allow_elasticsearch_metrics=true \
      es.warehouse.allowed.indices=warehouse,small write_metrics=true >> "$1/production.default.props"
    for es in warehouse metrics; do
      printf '%s\n' "es.$es.host=127.0.0.1" "es.$es.port.tcp=$ELASTIC_PROXY_PORT" "es.$es.port.http=$ELASTIC_PROXY_PORT" \
        >> "$1/production.default.props"
    done
  fi
  if [ "$ROLLING" = true ]; then
    printf '%s\n' consents.allowed=true consumer_validation_method_for_consent=CONSUMER_KEY_VALUE \
      >> "$1/production.default.props"
  fi
  # shellcheck disable=SC2086 # one line for each word
  [ -z "$EXTRA_PROPS" ] || printf '%s\n' $EXTRA_PROPS >> "$1/production.default.props"
  chmod 600 "$1/production.default.props"
  # The same settings as OBP_* environment variables, which every build reads before its props
  # file: the newer build reads hostname before Boot has found the props directory.
  grep -v '^#' "$1/production.default.props" | grep '=' | while IFS='=' read -r key value; do
    printf 'OBP_%s=%s\n' "$(printf '%s' "$key" | tr '.' '_' | tr '[:lower:]' '[:upper:]')" "$value"
  done > "$1/env"
  chmod 600 "$1/env"
}

props_env() {
  # $1 props directory. Prints the environment variables written by write_props, one per line.
  cat "$1/env"
}

wait_for_root() {
  # $1 label, $2 log file. Succeeds when the root endpoint answers 200.
  local started=$SECONDS code
  while [ $((SECONDS - started)) -lt "$BOOT_TIMEOUT" ]; do
    if ! kill -0 "$APP_PID" 2>/dev/null; then
      log "$1 exited before it answered on its root endpoint"
      return 1
    fi
    # A failed Boot can leave the JVM running without a server; do not wait for the timeout.
    if grep -qE 'Exception in thread "main"' "$2"; then
      log "$1 failed during Boot: $(grep -m1 -E 'SQLServerException|PSQLException|Caused by' "$2" | cut -c1-300)"
      return 1
    fi
    # Newer builds no longer serve /obp/v4.0.0/root (old-version-only endpoints are commented out),
    # so accept the v5.1.0 root as well.
    for root in /obp/v6.0.0/root /obp/v5.1.0/root /obp/v4.0.0/root; do
      code="$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$API_PORT$root" || true)"
      if [ "$code" = 200 ]; then
        log "$1 answered 200 on $root after $((SECONDS - started))s"
        return 0
      fi
    done
    sleep 5
  done
  log "$1 did not answer 200 within ${BOOT_TIMEOUT}s"
  return 1
}

ADD_OPENS=(--add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED
  --add-opens java.base/java.lang.invoke=ALL-UNNAMED --add-opens java.base/java.io=ALL-UNNAMED
  --add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.util.concurrent=ALL-UNNAMED
  --add-opens java.base/java.util.jar=ALL-UNNAMED --add-opens java.base/java.security=ALL-UNNAMED
  --add-opens java.base/sun.reflect.generics.reflectiveObjects=ALL-UNNAMED)

exercise() { python3 -u "$HERE/exercise.py" "$@" 2>&1 | tee -a "$LOG_DIR/exercise.log"; return "${PIPESTATUS[0]}"; }
BASE_URL="http://localhost:$API_PORT"
STATE="$WORK_DIR/state.json"   # holds logins, so it stays out of the log directory

boot_from() {
  # $1 database, $2 log file name
  local props="$WORK_DIR/props-from"
  write_props "$props" "$1" "$FROM_MIGRATIONS"
  local -a vars=(); local line   # a read loop, not mapfile: macOS ships bash 3.2
  while IFS= read -r line; do vars+=("$line"); done < <(props_env "$props")
  if [ -f "$FROM_DIR/obp-api.jar" ]; then
    # Started the way its own Dockerfile starts it.
    ( cd "$FROM_DIR" && exec env "${vars[@]}" "$JAVA_HOME_FROM/bin/java" -Xmx3G -Xss8m \
        -Drun.mode=production -Dprops.resource.dir="$props/" \
        -jar obp-api.jar ) > "$LOG_DIR/${2:-boot-from.log}" 2>&1 &
  else
    ( cd "$WORK_DIR" && exec env "${vars[@]}" "$JAVA_HOME_FROM/bin/java" -Xmx2G -Xss8m \
        -Drun.mode=production -Dprops.resource.dir="$props/" \
        -jar "$JETTY_RUNNER" --port "$API_PORT" "$FROM_DIR/obp-api.war" ) > "$LOG_DIR/${2:-boot-from.log}" 2>&1 &
  fi
  APP_PID=$!
}

boot_to() {
  # $1 database, $2 log file name
  local props="$WORK_DIR/props-to-$1-$API_PORT"
  write_props "$props" "$1" true
  local -a vars=(); local line   # a read loop, not mapfile: macOS ships bash 3.2
  while IFS= read -r line; do vars+=("$line"); done < <(props_env "$props")
  # -cp, not -jar: stored Scala code is compiled against java.class.path (see README.md of the repository).
  ( cd "$TO_JAR_DIR" && exec env "${vars[@]}" "$JAVA_HOME_TO/bin/java" -Xmx3G -Xss8m "${ADD_OPENS[@]}" \
      -Drun.mode=production -Dprops.resource.dir="$props/" \
      -cp "obp-api.jar:lib/*" bootstrap.http4s.Http4sServer ) > "$LOG_DIR/$2" 2>&1 &
  APP_PID=$!
}

populate_from() {
  log "Storing many more kinds of data on FROM with the documented write requests"
  exercise writes --populate --base "$BASE_URL" --state "$STATE" --label populate \
    --requests "$LOG_DIR/write-requests.json" --out "$LOG_DIR/writes-populate.json" \
    || fail "the write requests did not run on FROM, see exercise.log"
  python3 "$HERE/dbtool.py" rows --container "$POSTGRES_CONTAINER" --db "$UPGRADE_DB" --out "$LOG_DIR/rows-populated.json" \
    || fail "could not read the rows of $UPGRADE_DB"
  python3 -c 'import json, sys
tables = json.load(open(sys.argv[1]))
empty = sorted(name for name, rows in tables.items() if not rows)
names = " ".join(empty)
print(f"POPULATED|{len(tables) - len(empty)} of {len(tables)} tables hold rows; empty: {names}")' \
    "$LOG_DIR/rows-populated.json" | tee -a "$LOG_DIR/rehearsal.log"
  grep -h '^WRITES|populate|' "$LOG_DIR/exercise.log" >> "$LOG_DIR/rehearsal.log" || true
}

null_columns() {
  python3 "$HERE/dbtool.py" nulls --container "$POSTGRES_CONTAINER" --db "$UPGRADE_DB" > "$LOG_DIR/nulls.txt" 2>&1 \
    || { cat "$LOG_DIR/nulls.txt"; fail "could not set the columns to NULL, see nulls.txt"; }
  grep '^NULLEDSUMMARY' "$LOG_DIR/nulls.txt" | tee -a "$LOG_DIR/rehearsal.log"
}

if [ "$WRITES" = true ]; then
  [ "$DB_VENDOR" = postgres ] || fail "WRITES=true needs PostgreSQL, which can copy a database"
  log "Booting FROM on the empty $UPGRADE_DB database"
  boot_from "$UPGRADE_DB"
  wait_for_root FROM "$LOG_DIR/boot-from.log" || fail "the FROM build did not start, see boot-from.log"
  exercise seed --base "$BASE_URL" --state "$STATE" --sandbox "$SANDBOX_FILE" --consumer-key "$CONSUMER_KEY" \
    --admin-password "$ADMIN_PASSWORD" || fail "storing data on the FROM build failed, see exercise.log"
  [ "$POPULATE" != true ] || populate_from
  stop_app
  [ "$NULLS" != true ] || null_columns
  docker exec "$POSTGRES_CONTAINER" createdb -U postgres -T "$UPGRADE_DB" obp_writes || fail "could not copy the database"
  docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
  log "Sending the write requests to FROM, on a copy of the database"
  boot_from obp_writes boot-from-writes.log
  wait_for_root "FROM (writes)" "$LOG_DIR/boot-from-writes.log" || fail "the FROM build did not start on the copy"
  exercise writes --base "$BASE_URL" --state "$STATE" --label from --requests "$LOG_DIR/write-requests.json" \
    --database "$POSTGRES_CONTAINER:obp_writes" --stored "$LOG_DIR/stored-from.json" --out "$LOG_DIR/writes-from.json" || fail "the write requests did not run on FROM"
  # What the write requests stored, read back: first by the build that wrote it.
  exercise snapshot --base "$BASE_URL" --state "$STATE" --label from-1 --out "$LOG_DIR/answers-from-1.json" || fail "no snapshot of FROM"
  exercise snapshot --base "$BASE_URL" --state "$STATE" --label from-2 --out "$LOG_DIR/answers-from-2.json" || fail "no second snapshot of FROM"
  stop_app
  docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
  docker exec "$POSTGRES_CONTAINER" createdb -U postgres -T obp_writes obp_reads || fail "could not copy the database"
  log "Booting TO on a copy of what FROM wrote, to read it"
  boot_to obp_reads boot-to-reads.log
  wait_for_root "TO (reads)" "$LOG_DIR/boot-to-reads.log" || fail "the TO build did not start, see boot-to-reads.log"
  exercise snapshot --base "$BASE_URL" --state "$STATE" --label to-reads --out "$LOG_DIR/answers-to-reads.json" || fail "no snapshot of TO"
  stop_app
  docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
  log "Booting TO on $UPGRADE_DB and sending the same requests"
  boot_to "$UPGRADE_DB" boot-to-upgrade.log
  wait_for_root "TO (upgrade)" "$LOG_DIR/boot-to-upgrade.log" || fail "the TO build did not start, see boot-to-upgrade.log"
  exercise writes --base "$BASE_URL" --state "$STATE" --label to --requests "$LOG_DIR/write-requests.json" \
    --database "$POSTGRES_CONTAINER:$UPGRADE_DB" --stored "$LOG_DIR/stored-to.json" --out "$LOG_DIR/writes-to.json" || fail "the write requests did not run on TO"
  exercise snapshot --base "$BASE_URL" --state "$STATE" --label to-own --out "$LOG_DIR/answers-to-own.json" || fail "no snapshot of TO"
  stop_app
  echo '{}' > "$LOG_DIR/no-checks.json"
  for read in reads own; do
    python3 "$HERE/exercise.py" compare --checks-from "$LOG_DIR/no-checks.json" --checks-to "$LOG_DIR/no-checks.json" \
      --first "$LOG_DIR/answers-from-1.json" --second "$LOG_DIR/answers-from-2.json" \
      --new "$LOG_DIR/answers-to-$read.json" --redis cold --out "$LOG_DIR/compare-$read.txt" > /dev/null || true
    [ -f "$LOG_DIR/compare-$read.txt" ] || fail "what was written could not be compared, $read"
    log "Reading back what was written, $read (reads: rows of FROM; own: rows of TO):"
    grep -E '^(ANSWERS|BROKEN|STATUS|REPAIRED)' "$LOG_DIR/compare-$read.txt" | cut -c1-600 | head -60 | tee -a "$LOG_DIR/rehearsal.log" || true
  done
  exercise compare-writes --first "$LOG_DIR/writes-from.json" --new "$LOG_DIR/writes-to.json" \
    --out "$LOG_DIR/compare-writes.txt" || fail "the comparison did not run"
  grep -hE '^WRITES\|' "$LOG_DIR/exercise.log" >> "$LOG_DIR/rehearsal.log" || true
  grep -E '^(WRITECOMPARE|SERVERERROR)' "$LOG_DIR/compare-writes.txt" | cut -c1-600 | head -60 >> "$LOG_DIR/rehearsal.log" || true
  grep -E '^STATUS\|DELETE' "$LOG_DIR/compare-writes.txt" | cut -c1-600 | head -60 >> "$LOG_DIR/rehearsal.log" || true
  log "Comparing the rows that the write requests left behind"
  for side in from:obp_writes to:"$UPGRADE_DB"; do
    python3 "$HERE/dbtool.py" rows --container "$POSTGRES_CONTAINER" --db "${side#*:}" --out "$LOG_DIR/rows-${side%%:*}.json" \
      || fail "could not read the rows of ${side#*:}"
  done
  python3 "$HERE/dbtool.py" compare-rows --first "$LOG_DIR/rows-from.json" --new "$LOG_DIR/rows-to.json" \
    --out "$LOG_DIR/compare-rows.txt" || fail "the rows could not be compared"
  head -150 "$LOG_DIR/compare-rows.txt" | cut -c1-600 >> "$LOG_DIR/rehearsal.log"
  log "Comparing the rows as they were before the first deletion"
  python3 "$HERE/dbtool.py" compare-rows --first "$LOG_DIR/stored-from.json" --new "$LOG_DIR/stored-to.json" \
    --out "$LOG_DIR/compare-stored.txt" || fail "the stored rows could not be compared"
  head -200 "$LOG_DIR/compare-stored.txt" | cut -c1-600 >> "$LOG_DIR/rehearsal.log"
  log "PASS: the write requests ran on both builds; see compare-writes.txt"
  echo "PASS" > "$LOG_DIR/result.txt"
  exit 0
fi

if [ "$JOBS" = true ]; then
  [ "$DB_VENDOR" = postgres ] || fail "JOBS=true needs PostgreSQL, which can copy a database"
  log "Booting FROM on the empty $UPGRADE_DB database"
  boot_from "$UPGRADE_DB"
  wait_for_root FROM "$LOG_DIR/boot-from.log" || fail "the FROM build did not start, see boot-from.log"
  exercise seed --base "$BASE_URL" --state "$STATE" --sandbox "$SANDBOX_FILE" --consumer-key "$CONSUMER_KEY" \
    --admin-password "$ADMIN_PASSWORD" || fail "storing data on the FROM build failed, see exercise.log"
  populate_from
  stop_app
  docker exec -i "$POSTGRES_CONTAINER" psql -U postgres -d "$UPGRADE_DB" < "$HERE/jobs.sql" > "$LOG_DIR/jobs.txt" 2>&1 \
    || { cat "$LOG_DIR/jobs.txt"; fail "the due rows could not be stored, see jobs.txt"; }
  cat "$LOG_DIR/jobs.txt" | tee -a "$LOG_DIR/rehearsal.log"
  docker exec "$POSTGRES_CONTAINER" createdb -U postgres -T "$UPGRADE_DB" obp_jobs || fail "could not copy the database"
  EXTRA_PROPS="berlin_group_outdated_consents_interval_in_seconds=10 berlin_group_expired_consents_interval_in_seconds=10"
  EXTRA_PROPS="$EXTRA_PROPS obp_expired_consents_interval_in_seconds=10 obp_unfinished_consents_interval_in_seconds=10"
  EXTRA_PROPS="$EXTRA_PROPS uk_open_banking_expired_consents_interval_in_seconds=10 berlin_group_outdated_transactions_interval_in_seconds=10"
  EXTRA_PROPS="$EXTRA_PROPS write_metrics=true enable_metrics_scheduler=true retain_metrics_scheduler_interval_in_seconds=15"
  EXTRA_PROPS="$EXTRA_PROPS retain_metrics_days=100 retain_archive_metrics_days=2000 transaction_request_status_scheduler_delay=10"
  EXTRA_PROPS="$EXTRA_PROPS database_messages_scheduler_interval=15 message_outbox.relay_interval_seconds=5 chat.email_digest_tick_seconds=15"
  EXTRA_PROPS="$EXTRA_PROPS retention.scheduler.enabled=true retention.scheduler.interval_in_seconds=15"
  for side in from:obp_jobs to:"$UPGRADE_DB"; do
    docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
    log "Running the scheduled jobs of ${side%%:*}"
    "boot_${side%%:*}" "${side#*:}" "boot-${side%%:*}-jobs.log"
    wait_for_root "${side%%:*} (jobs)" "$LOG_DIR/boot-${side%%:*}-jobs.log" || fail "the build did not start, see boot-${side%%:*}-jobs.log"
    sleep "${JOBS_SECONDS:-90}"
    stop_app
    python3 "$HERE/dbtool.py" rows --container "$POSTGRES_CONTAINER" --db "${side#*:}" --out "$LOG_DIR/rows-${side%%:*}.json" \
      || fail "could not read the rows of ${side#*:}"
    docker exec "$POSTGRES_CONTAINER" psql -U postgres -d "${side#*:}" -At -c "
      SELECT 'consent', mconsentid, mstatus, mvaliduntil, left(regexp_replace(mnote, '^.*GMT|^[A-Z][a-z]{2}, .{21}|\d+', '', 'g'), 120) FROM mappedconsent WHERE mstatus IS NOT NULL
      UNION ALL SELECT 'payment', mtransactionrequestid, mstatus, NULL, NULL FROM mappedtransactionrequest WHERE mtransactionrequestid LIKE 'due-%'
      UNION ALL SELECT 'metric', correlationid, left(url, 30), NULL, verb FROM metric WHERE date_c IS NULL OR date_c < now() - interval '12 hours'
      UNION ALL SELECT 'archive', regexp_replace(correlationid, '(NOT_SET).*', '\1'), left(url, 30), NULL, concat_ws(' ', verb, duration, httpcode, username, length(responsebody), appname, userid) FROM metricarchive
      UNION ALL SELECT 'lock', jobid, name, NULL, apiinstanceid FROM jobscheduler ORDER BY 1, 2, 3" \
      > "$LOG_DIR/due-${side%%:*}.txt" || fail "could not read the due rows"
    { echo "--- errors and warnings of ${side%%:*}"
      { grep -E '\[(ERROR|WARN)\]|Exception|^Caused by' "$LOG_DIR/boot-${side%%:*}-jobs.log" || true; } | grep -vE 'Migration\\$|main Boot ' \
        | sed -E 's/^[0-9: -]+mdc-log-dispatch-[0-9]+ //; s/dispatcher-[0-9]+//; s/[0-9]+/N/g' | cut -c1-260 | sort | uniq -c | sort -rn | sed -n '1,60p'
    } >> "$LOG_DIR/job-logs.txt"
  done
  python3 "$HERE/dbtool.py" compare-rows --first "$LOG_DIR/rows-from.json" --new "$LOG_DIR/rows-to.json" \
    --out "$LOG_DIR/compare-rows.txt" || fail "the rows could not be compared"
  head -80 "$LOG_DIR/compare-rows.txt" | cut -c1-600 >> "$LOG_DIR/rehearsal.log"
  log "What the jobs made of the due rows, older (<) and newer (>) build:"
  diff "$LOG_DIR/due-from.txt" "$LOG_DIR/due-to.txt" > "$LOG_DIR/compare-due.txt" || true
  cut -c1-300 "$LOG_DIR/compare-due.txt" | head -120 | tee -a "$LOG_DIR/rehearsal.log"
  log "PASS: the jobs of both builds ran"
  echo "PASS" > "$LOG_DIR/result.txt"
  exit 0
fi

if [ "$GRPC" = true ]; then
  [ "$DB_VENDOR" = postgres ] || fail "GRPC=true is written for PostgreSQL"
  grpc_of() {
    exercise grpc --base "$BASE_URL" --target "localhost:$GRPC_PORT" --protos "$REPO/obp-api/src/main/protobuf" \
      --state "$STATE" --label "$1" --out "$LOG_DIR/grpc-$1.json"
  }
  log "Booting FROM on the empty $UPGRADE_DB database"
  boot_from "$UPGRADE_DB"
  wait_for_root FROM "$LOG_DIR/boot-from.log" || fail "the FROM build did not start, see boot-from.log"
  exercise seed --base "$BASE_URL" --state "$STATE" --sandbox "$SANDBOX_FILE" --consumer-key "$CONSUMER_KEY" \
    --admin-password "$ADMIN_PASSWORD" || fail "storing data on the FROM build failed, see exercise.log"
  grpc_of from || fail "the gRPC calls did not run on FROM"
  stop_app
  docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
  log "Booting TO on the same database"
  boot_to "$UPGRADE_DB" boot-to-upgrade.log
  wait_for_root "TO (upgrade)" "$LOG_DIR/boot-to-upgrade.log" || fail "the TO build did not start, see boot-to-upgrade.log"
  grpc_of to || fail "the gRPC calls did not run on TO"
  stop_app
  exercise compare-calls --kind GRPC --first "$LOG_DIR/grpc-from.json" --new "$LOG_DIR/grpc-to.json" \
    --out "$LOG_DIR/compare-grpc.txt" || fail "the comparison did not run"
  grep -hE '^GRPC' "$LOG_DIR/exercise.log" | cut -c1-600 >> "$LOG_DIR/rehearsal.log" || true
  log "PASS: the gRPC calls ran on both builds; see compare-grpc.txt"
  echo "PASS" > "$LOG_DIR/result.txt"
  exit 0
fi

if [ "$WEBHOOKS" = true ]; then
  [ "$DB_VENDOR" = postgres ] || fail "WEBHOOKS=true is written for PostgreSQL"
  webhooks_of() {
    exercise webhooks --base "$BASE_URL" --port "$WEBHOOK_PORT" --state "$STATE" --label "$1" --out "$LOG_DIR/webhooks-$1.json"
  }
  log "Booting FROM on the empty $UPGRADE_DB database"
  boot_from "$UPGRADE_DB"
  wait_for_root FROM "$LOG_DIR/boot-from.log" || fail "the FROM build did not start, see boot-from.log"
  exercise seed --base "$BASE_URL" --state "$STATE" --sandbox "$SANDBOX_FILE" --consumer-key "$CONSUMER_KEY" \
    --admin-password "$ADMIN_PASSWORD" || fail "storing data on the FROM build failed, see exercise.log"
  webhooks_of from || fail "the webhooks did not run on FROM"
  stop_app
  docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
  log "Booting TO on the same database"
  boot_to "$UPGRADE_DB" boot-to-upgrade.log
  wait_for_root "TO (upgrade)" "$LOG_DIR/boot-to-upgrade.log" || fail "the TO build did not start, see boot-to-upgrade.log"
  webhooks_of to || fail "the webhooks did not run on TO"
  stop_app
  exercise compare-calls --kind WEBHOOK --first "$LOG_DIR/webhooks-from.json" --new "$LOG_DIR/webhooks-to.json" \
    --out "$LOG_DIR/compare-webhooks.txt" || fail "the comparison did not run"
  grep -hE '^WEBHOOK' "$LOG_DIR/exercise.log" | cut -c1-600 >> "$LOG_DIR/rehearsal.log" || true
  log "PASS: the webhooks ran on both builds; see compare-webhooks.txt"
  echo "PASS" > "$LOG_DIR/result.txt"
  exit 0
fi

if [ "$SEARCH" = true ]; then
  [ "$DB_VENDOR" = postgres ] || fail "SEARCH=true is written for PostgreSQL"
  log "Starting Elasticsearch"
  docker rm -f "$ELASTIC_CONTAINER" >/dev/null 2>&1 || true
  docker run -d --name "$ELASTIC_CONTAINER" -p "$ELASTIC_PORT:9200" -e discovery.type=single-node \
    -e xpack.security.enabled=false -e cluster.routing.allocation.disk.threshold_enabled=false \
    -e "ES_JAVA_OPTS=-Xms512m -Xmx512m" "$ELASTIC_IMAGE" >/dev/null || fail "Elasticsearch did not start"
  for _ in $(seq 1 60); do
    curl -sf "http://127.0.0.1:$ELASTIC_PORT/_cluster/health?wait_for_status=yellow&timeout=2s" >/dev/null && break
    sleep 2
  done
  curl -sf "http://127.0.0.1:$ELASTIC_PORT/_cluster/health" >/dev/null || fail "Elasticsearch does not answer"
  searches_of() {
    exercise searches --base "$BASE_URL" --port "$ELASTIC_PROXY_PORT" --elastic "http://127.0.0.1:$ELASTIC_PORT" \
      --state "$STATE" --label "$1" --out "$LOG_DIR/searches-$1.json"
  }
  log "Booting FROM on the empty $UPGRADE_DB database"
  boot_from "$UPGRADE_DB"
  wait_for_root FROM "$LOG_DIR/boot-from.log" || fail "the FROM build did not start, see boot-from.log"
  exercise seed --base "$BASE_URL" --state "$STATE" --sandbox "$SANDBOX_FILE" --consumer-key "$CONSUMER_KEY" \
    --admin-password "$ADMIN_PASSWORD" || fail "storing data on the FROM build failed, see exercise.log"
  # Start FROM again, so that both builds set up their Elasticsearch clients while the proxy listens.
  stop_app
  boot_from "$UPGRADE_DB" boot-from-searches.log
  wait_for_root FROM "$LOG_DIR/boot-from-searches.log" || fail "the FROM build did not start again, see boot-from-searches.log"
  searches_of from || fail "the searches did not run on FROM"
  stop_app
  docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
  log "Booting TO on the same database"
  boot_to "$UPGRADE_DB" boot-to-upgrade.log
  wait_for_root "TO (upgrade)" "$LOG_DIR/boot-to-upgrade.log" || fail "the TO build did not start, see boot-to-upgrade.log"
  searches_of to || fail "the searches did not run on TO"
  stop_app
  exercise compare-calls --kind SEARCH --first "$LOG_DIR/searches-from.json" --new "$LOG_DIR/searches-to.json" \
    --out "$LOG_DIR/compare-searches.txt" || fail "the comparison did not run"
  grep -hE '^SEARCH' "$LOG_DIR/exercise.log" | cut -c1-600 >> "$LOG_DIR/rehearsal.log" || true
  log "PASS: the searches ran on both builds; see compare-searches.txt"
  echo "PASS" > "$LOG_DIR/result.txt"
  exit 0
fi

if [ "$ROLLING" = true ]; then
  [ "$DB_VENDOR" = postgres ] || fail "ROLLING=true is written for PostgreSQL"
  OLD_URL="$BASE_URL"
  NEW_PORT=$((API_PORT + 1))
  NEW_URL="http://localhost:$NEW_PORT"
  log "Booting FROM on the empty $UPGRADE_DB database"
  boot_from "$UPGRADE_DB"
  wait_for_root FROM "$LOG_DIR/boot-from.log" || fail "the FROM build did not start, see boot-from.log"
  exercise seed --base "$OLD_URL" --state "$STATE" --sandbox "$SANDBOX_FILE" --consumer-key "$CONSUMER_KEY" \
    --admin-password "$ADMIN_PASSWORD" || fail "storing data on the FROM build failed, see exercise.log"
  exercise consent --base "$OLD_URL" --state "$STATE" --label from || fail "no consent on FROM"
  old_pid="$APP_PID"
  log "Booting TO on the same database while FROM keeps running"
  # The same hostname for both, as behind one load balancer: it names the provider of local users.
  HOSTNAME_PORT="$API_PORT" API_PORT="$NEW_PORT" boot_to "$UPGRADE_DB" boot-to-upgrade.log
  OTHER_PID="$old_pid"
  API_PORT="$NEW_PORT" wait_for_root "TO (next to FROM)" "$LOG_DIR/boot-to-upgrade.log" \
    || fail "the TO build did not start next to FROM, see boot-to-upgrade.log"
  exercise consent --base "$NEW_URL" --state "$STATE" --label to || fail "no consent on TO"
  docker exec "$POSTGRES_CONTAINER" psql -U postgres -d "$UPGRADE_DB" -c \
    "UPDATE mappedconsent SET mstatus = 'ACCEPTED'" >/dev/null || fail "could not accept the consents"
  for first in from to; do
    docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
    exercise rolling --old "$OLD_URL" --new "$NEW_URL" --first "$first" --state "$STATE" \
      --out "$LOG_DIR/rolling-$first-first.txt" || fail "the rolling requests did not run"
  done
  exercise checks --base "$OLD_URL" --state "$STATE" --label from --out "$LOG_DIR/checks-from.json" || fail "the checks did not run on FROM"
  exercise checks --base "$NEW_URL" --state "$STATE" --label to --out "$LOG_DIR/checks-to.json" || fail "the checks did not run on TO"
  grep -hE '^(CONSENT|ROLLING|CHECK\|(from|to)\|FAILED)' "$LOG_DIR/exercise.log" | cut -c1-700 | head -150 >> "$LOG_DIR/rehearsal.log" || true
  stop_app
  APP_PID="$OTHER_PID"; OTHER_PID=""
  stop_app
  log "PASS: both builds served the same database; see rolling-*.txt"
  echo "PASS" > "$LOG_DIR/result.txt"
  exit 0
fi

if [ "$STORED_CODE" = true ]; then
  [ "$DB_VENDOR" = postgres ] || fail "STORED_CODE=true needs PostgreSQL, which can copy a database"
  git -C "$REPO" show "$FROM_SHA:obp-api/src/main/scala/code/bankconnectors/Connector.scala" > "$WORK_DIR/Connector.scala" \
    || fail "the FROM build has no Connector.scala"
  APPROVALS="dynamic_code_requires_approval=true dynamic_code_approval_guard_cache_ttl_seconds=0"
  # The calls that the older build names when it refuses the endpoint rehearsalPlain, so it accepts that one.
  ALLOWED="$(printf '%s' '"code.api.util.APIUtil$ResourceDoc"->"getPathParams",' \
    '"code.api.util.CallContext"->"resourceDocument,httpBody,callContext",' \
    '"com.openbankproject.commons.util.JsonAliases$"->"parse",' \
    '"code.api.util.ErrorMessages$"->"InvalidJsonFormat,InvalidRequestPayload",' \
    '"code.api.util.NewStyle$HttpCode$"->"200",' \
    '"code.api.dynamic.endpoint.helper.DynamicCompileEndpoint$"->"errorResponse,errorResponse$default$2,obpReturnTypeToIOResponse"')"
  LIMITED="dynamic_code_obp_calls_are_restricted=true dynamic_code_allowed_obp_methods=[$ALLOWED]"
  stored_code() {
    # $1 label, $2 from or to, $3 database, $4 more settings. Starts the build, runs the requests and stops it.
    docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
    log "Stored code: $1"
    EXTRA_PROPS="$4"
    "boot_$2" "$3" "boot-$1.log"
    wait_for_root "$1" "$LOG_DIR/boot-$1.log" || fail "the build did not start, see boot-$1.log"
    EXTRA_PROPS=""
    [ "$1" != start ] || exercise seed --base "$BASE_URL" --state "$STATE" --sandbox "$SANDBOX_FILE" --consumer-key "$CONSUMER_KEY" \
      --admin-password "$ADMIN_PASSWORD" || fail "storing data on the FROM build failed, see exercise.log"
    exercise stored-code --base "$BASE_URL" --state "$STATE" --label "$1" --connector "$WORK_DIR/Connector.scala" \
      --out "$LOG_DIR/stored-$1.json" || fail "the stored code did not run ($1), see exercise.log"
    stop_app
  }
  stored_code start from "$UPGRADE_DB" ""
  stored_code approvals from "$UPGRADE_DB" "$APPROVALS"
  docker exec "$POSTGRES_CONTAINER" createdb -U postgres -T "$UPGRADE_DB" obp_stored || fail "could not copy the database"
  for side in "from obp_stored" "to $UPGRADE_DB"; do
    stored_code "${side% *}" "${side% *}" "${side#* }" "$APPROVALS"
    stored_code "${side% *}-limited" "${side% *}" "${side#* }" "$LIMITED"
    stored_code "${side% *}-all" "${side% *}" "${side#* }" ""
  done
  for phase in "" -limited -all; do
    exercise compare-calls --kind STOREDCODE --first "$LOG_DIR/stored-from$phase.json" --new "$LOG_DIR/stored-to$phase.json" \
      --out "$LOG_DIR/compare-stored$phase.txt" || fail "the comparison did not run"
    grep -E '^STOREDCODE' "$LOG_DIR/compare-stored$phase.txt" | cut -c1-600 | head -120 >> "$LOG_DIR/rehearsal.log" || true
  done
  grep -hE '^STOREDCODE\|[a-z-]+\|([0-9]+ answers|refused)' "$LOG_DIR/exercise.log" | cut -c1-500 | head -250 >> "$LOG_DIR/rehearsal.log" || true
  log "PASS: what both builds did with the stored code is in compare-stored*.txt"
  echo "PASS" > "$LOG_DIR/result.txt"
  exit 0
fi

connector_side() {
  # $1 from or to
  if [ "$BANK_ACCOUNTS" = true ]; then
    exercise account-lists --base "$BASE_URL" --state "$STATE" --label "$1" --out "$LOG_DIR/lists-$1.json" || fail "the account lists did not run on $1"
  elif [ "$FLOWS" = true ]; then
    exercise flows --base "$BASE_URL" --state "$STATE" --label "$1" --sandbox "$SANDBOX_FILE" \
      --database "$POSTGRES_CONTAINER:$([ "$1" = from ] && echo obp_messages || echo "$UPGRADE_DB")" --out "$LOG_DIR/flows-$1.json" \
      || fail "the flows did not run on $1"
  elif [ "$AKKA" = true ]; then
    exercise akka --base "$BASE_URL" --state "$STATE" --label "$1" --out "$LOG_DIR/akka-$1.json" || fail "the akka requests did not run on $1"
  elif [ "$CONNECTOR_REPLIES" = true ]; then
    local -a broker=()
    [ "$RABBITMQ" != true ] || broker=(--broker "$RABBITMQ_PORT" --messages "$LOG_DIR/messages-$1.json")
    exercise connector-replies --base "$BASE_URL" --state "$STATE" --label "$1" --examples "$LOG_DIR/reply-examples.json" \
      --out "$LOG_DIR/replies-$1.json" ${broker[@]+"${broker[@]}"} || fail "no replies from $1"
  else
    exercise connector --base "$BASE_URL" --state "$STATE" --label "$1" --out "$LOG_DIR/messages-$1.json" \
      || fail "no connector messages from $1"
  fi
}

if [ "$CONNECTOR_MESSAGES" = true ] || [ "$CONNECTOR_REPLIES" = true ] || [ "$AKKA" = true ] || [ "$BANK_ACCOUNTS" = true ] || [ "$FLOWS" = true ]; then
  [ "$DB_VENDOR" = postgres ] || fail "the connector comparisons need PostgreSQL, which can copy a database"
  if [ "$RABBITMQ" = true ]; then
    log "Starting RabbitMQ"
    docker rm -f "$RABBITMQ_CONTAINER" >/dev/null 2>&1 || true
    docker run -d --name "$RABBITMQ_CONTAINER" -p "$RABBITMQ_PORT:5672" "$RABBITMQ_IMAGE" >/dev/null || fail "RabbitMQ did not start"
    # The server writes this line when its listeners are up. The log is read whole: `grep -q` stops at
    # the first match, and with pipefail the interrupted `docker logs` would count as no match.
    answers=false
    for _ in $(seq 1 90); do
      if [[ "$(docker logs "$RABBITMQ_CONTAINER" 2>&1)" == *"Server startup complete"* ]]; then answers=true; break; fi
      sleep 2
    done
    if [ "$answers" != true ]; then
      docker logs "$RABBITMQ_CONTAINER" 2>&1 | tail -40 >> "$LOG_DIR/rehearsal.log"
      fail "RabbitMQ does not answer"
    fi
  fi
  if [ "$FLOWS" = true ]; then
    # Berlin Group payments are in euros.
    sed 's/"GBP"/"EUR"/g' "$SANDBOX_FILE" > "$LOG_DIR/sandbox-in-euros.json"
    SANDBOX_FILE="$LOG_DIR/sandbox-in-euros.json"
  fi
  log "Booting FROM on the empty $UPGRADE_DB database"
  boot_from "$UPGRADE_DB"
  wait_for_root FROM "$LOG_DIR/boot-from.log" || fail "the FROM build did not start, see boot-from.log"
  exercise seed --base "$BASE_URL" --state "$STATE" --sandbox "$SANDBOX_FILE" --consumer-key "$CONSUMER_KEY" \
    --admin-password "$ADMIN_PASSWORD" || fail "storing data on the FROM build failed, see exercise.log"
  if [ "$FLOWS" = true ]; then
    exercise flows --base "$BASE_URL" --state "$STATE" --label start --sandbox "$SANDBOX_FILE" \
      --database "$POSTGRES_CONTAINER:$UPGRADE_DB" --out "$LOG_DIR/flows-start.json" \
      || fail "the flows did not start on the FROM build"
  fi
  stop_app
  if [ "$BANK_ACCOUNTS" = true ]; then
    # No request can create a user of Gateway Login, so one is stored as an older deployment would hold it.
    docker exec "$POSTGRES_CONTAINER" psql -U postgres -d "$UPGRADE_DB" -v ON_ERROR_STOP=1 -c \
      "INSERT INTO resourceuser (userid_, provider_, providerid, name_, email, company, isdeleted, createdbyconsentid, createdbyuserinvitationid)
       VALUES ('rehearsal-gateway-user', 'Gateway', 'rehearsal.gateway', 'rehearsal.gateway', '', '', false, '', '')" >/dev/null \
      || fail "could not store the Gateway Login user"
  fi
  docker exec "$POSTGRES_CONTAINER" createdb -U postgres -T "$UPGRADE_DB" obp_messages || fail "could not copy the database"
  docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
  boot_from obp_messages boot-from-messages.log
  wait_for_root "FROM (messages)" "$LOG_DIR/boot-from-messages.log" || fail "the FROM build did not start on the copy"
  connector_side from
  stop_app
  docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
  boot_to "$UPGRADE_DB" boot-to-upgrade.log
  wait_for_root "TO (upgrade)" "$LOG_DIR/boot-to-upgrade.log" || fail "the TO build did not start, see boot-to-upgrade.log"
  connector_side to
  stop_app
  if [ "$BANK_ACCOUNTS" = true ] || [ "$FLOWS" = true ]; then
    kind=BANKACCOUNTS name=lists
    [ "$FLOWS" != true ] || kind=FLOWS name=flows
    exercise compare-calls --kind "$kind" --first "$LOG_DIR/$name-from.json" --new "$LOG_DIR/$name-to.json" \
      --out "$LOG_DIR/compare-$name.txt" || fail "the comparison did not run"
    grep -hE "^$kind\|" "$LOG_DIR/exercise.log" | cut -c1-400 >> "$LOG_DIR/rehearsal.log" || true
    grep -E "^$kind" "$LOG_DIR/compare-$name.txt" | cut -c1-700 | head -80 >> "$LOG_DIR/rehearsal.log" || true
    log "Comparing the rows that both builds left behind"
    for side in from:obp_messages "to:$UPGRADE_DB"; do
      python3 "$HERE/dbtool.py" rows --container "$POSTGRES_CONTAINER" --db "${side#*:}" --out "$LOG_DIR/rows-${side%%:*}.json" \
        || fail "could not read the rows of ${side#*:}"
    done
    python3 "$HERE/dbtool.py" compare-rows --first "$LOG_DIR/rows-from.json" --new "$LOG_DIR/rows-to.json" \
      --out "$LOG_DIR/compare-rows.txt" || fail "the rows could not be compared"
    head -150 "$LOG_DIR/compare-rows.txt" | cut -c1-600 >> "$LOG_DIR/rehearsal.log"
    log "PASS: what both builds answered is in compare-$name.txt, the rows in compare-rows.txt"
  elif [ "$AKKA" = true ]; then
    exercise compare-calls --kind AKKA --first "$LOG_DIR/akka-from.json" --new "$LOG_DIR/akka-to.json" \
      --out "$LOG_DIR/compare-akka.txt" || fail "the comparison did not run"
    grep -hE '^AKKA\|' "$LOG_DIR/exercise.log" | cut -c1-500 | head -80 >> "$LOG_DIR/rehearsal.log" || true
    grep -E '^AKKA' "$LOG_DIR/compare-akka.txt" | cut -c1-600 | head -60 >> "$LOG_DIR/rehearsal.log" || true
    log "PASS: what both builds answered through the akka connector is in compare-akka.txt"
  elif [ "$CONNECTOR_REPLIES" = true ]; then
    exercise compare-replies --first "$LOG_DIR/replies-from.json" --new "$LOG_DIR/replies-to.json" \
      --out "$LOG_DIR/compare-replies.txt" || fail "the comparison did not run"
    grep -hE '^REPLIES\|' "$LOG_DIR/exercise.log" >> "$LOG_DIR/rehearsal.log" || true
    grep -E '^REPLY' "$LOG_DIR/compare-replies.txt" | grep -v '|reply ' | cut -c1-600 | tail -300 >> "$LOG_DIR/rehearsal.log" || true
    if [ "$RABBITMQ" = true ]; then
      exercise compare-connector --first "$LOG_DIR/messages-from.json" --new "$LOG_DIR/messages-to.json" \
        --out "$LOG_DIR/compare-connector.txt" || fail "the comparison did not run"
      grep -E '^(CONNECTORCOMPARE|MESSAGE)' "$LOG_DIR/compare-connector.txt" | cut -c1-600 | head -80 >> "$LOG_DIR/rehearsal.log" || true
    fi
    log "PASS: what both builds answered is compared in compare-replies.txt"
  else
    exercise compare-connector --first "$LOG_DIR/messages-from.json" --new "$LOG_DIR/messages-to.json" \
      --out "$LOG_DIR/compare-connector.txt" || fail "the comparison did not run"
    grep -hE '^CONNECTOR\|' "$LOG_DIR/exercise.log" >> "$LOG_DIR/rehearsal.log" || true
    grep -E '^(CONNECTORCOMPARE|MESSAGE)' "$LOG_DIR/compare-connector.txt" | cut -c1-600 | head -80 >> "$LOG_DIR/rehearsal.log" || true
    log "PASS: the connector messages of both builds are in compare-connector.txt"
  fi
  echo "PASS" > "$LOG_DIR/result.txt"
  exit 0
fi

# 1. The newer build on an empty database: its schema is the reference. It gets a Redis of its
# own, so that the other one only ever holds what FROM and then the upgraded TO cached.
log "Booting TO on the empty $REFERENCE_DB database, to get the schema it creates from scratch"
docker run -d --name "$REDIS_CONTAINER-reference" -p "$((REDIS_PORT + 1)):6379" "$REDIS_IMAGE" >/dev/null
REDIS_PORT=$((REDIS_PORT + 1)) boot_to "$REFERENCE_DB" boot-to-reference.log
wait_for_root "TO (reference)" "$LOG_DIR/boot-to-reference.log" \
  || fail "the TO build did not start on an empty database, see boot-to-reference.log"
stop_app
docker rm -f "$REDIS_CONTAINER-reference" >/dev/null

# 2. The older build creates its schema, and is used.
log "Booting FROM on the empty $UPGRADE_DB database"
boot_from "$UPGRADE_DB"
started=true
wait_for_root FROM "$LOG_DIR/boot-from.log" || started=false
if [ "$started" = false ] && [ "$DB_VENDOR" = mysql ] && grep -q "Identifier name .* is too long" "$LOG_DIR/boot-from.log"; then
  stop_app
  log "Making the indexes with names too long for MySQL by hand, then starting FROM again"
  docker exec -i "$MYSQL_CONTAINER" "$MYSQL_CLIENT" -h 127.0.0.1 -uroot "-p$SA_PASSWORD" "$UPGRADE_DB" \
    < "$HERE/mysql-old-build-indexes.sql" > "$LOG_DIR/mysql-indexes.log" 2>&1 \
    || fail "could not make the indexes, see mysql-indexes.log"
  boot_from "$UPGRADE_DB" boot-from-again.log
  wait_for_root FROM "$LOG_DIR/boot-from-again.log" || fail "the FROM build did not start, see boot-from-again.log"
elif [ "$started" = false ]; then
  fail "the FROM build did not start, see boot-from.log"
fi
if [ "$EXERCISE" = true ]; then
  log "Storing data and dynamic code on FROM"
  exercise seed --base "$BASE_URL" --state "$STATE" --sandbox "$SANDBOX_FILE" --consumer-key "$CONSUMER_KEY" \
    --admin-password "$ADMIN_PASSWORD" || fail "storing data on the FROM build failed, see exercise.log"
  if [ "$POPULATE" = true ]; then
    [ "$DB_VENDOR" = postgres ] || fail "POPULATE=true needs PostgreSQL"
    populate_from
  fi
  if [ "$NULLS" = true ]; then
    [ "$DB_VENDOR" = postgres ] || fail "NULLS=true needs PostgreSQL"
    log "Setting nullable columns of $UPGRADE_DB to NULL"
    stop_app
    null_columns
    # FROM starts again with nothing cached, so that it answers from the changed rows.
    docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
    boot_from "$UPGRADE_DB" boot-from-nulls.log
    wait_for_root "FROM (nulls)" "$LOG_DIR/boot-from-nulls.log" || fail "the FROM build did not start, see boot-from-nulls.log"
  fi
  exercise checks --base "$BASE_URL" --state "$STATE" --label from --out "$LOG_DIR/checks-from.json" || fail "the checks did not run on FROM"
fi

# 3. Rows the newer build cannot index as they are, added while FROM still runs.
log "Adding rows the TO schema cannot take as they are"
if [ "$DB_VENDOR" != sqlserver ]; then
  case "$DB_VENDOR" in mysql) DB_PORT="$MYSQL_PORT" ;; oracle) DB_PORT="$ORACLE_PORT" ;; *) DB_PORT="$POSTGRES_PORT" ;; esac
  # The same three settings for every command; "data" only reads files and needs none of them.
  db() { DB_PORT="$DB_PORT" DB_PASSWORD="$SA_PASSWORD" python3 "$HERE/dbtool.py" "$1" --vendor "$DB_VENDOR" --container "$POSTGRES_CONTAINER" "${@:2}"; }
  # Before the seeded rows: the newer build has to remove some of those, and nothing else.
  db fingerprint --db "$UPGRADE_DB" --out "$LOG_DIR/data-unseeded.json" || fail "could not read the data of $UPGRADE_DB"
  db seed --upgrade "$UPGRADE_DB" --reference "$REFERENCE_DB" > "$LOG_DIR/seed.txt" 2>&1 \
    || { cat "$LOG_DIR/seed.txt"; fail "seeding failed, see seed.txt"; }
else
  run_sql_file "$UPGRADE_DB" "$HERE/seed-dirty-data.sql" -v REFERENCE_DB="$REFERENCE_DB" > "$LOG_DIR/seed.txt" 2>&1 \
    || { cat "$LOG_DIR/seed.txt"; fail "seeding failed, see seed.txt"; }
  run_sql_file "$UPGRADE_DB" "$HERE/seed-known-cases.sql" >> "$LOG_DIR/seed.txt" 2>&1 \
    || { cat "$LOG_DIR/seed.txt"; fail "seeding the known cases failed, see seed.txt"; }
fi
grep -E '^(CANDIDATE|SEEDED|SKIPPED)' "$LOG_DIR/seed.txt" | tee -a "$LOG_DIR/rehearsal.log" || true
grep -q '^SEEDED' "$LOG_DIR/seed.txt" || fail "nothing was seeded, so the rehearsal would test nothing"

if [ "$EXERCISE" = true ]; then
  # After the seeded rows, so that both builds are asked about the same data.
  exercise snapshot --base "$BASE_URL" --state "$STATE" --label from-1 --out "$LOG_DIR/answers-from-1.json" || fail "no snapshot of FROM"
  exercise snapshot --base "$BASE_URL" --state "$STATE" --label from-2 --out "$LOG_DIR/answers-from-2.json" || fail "no second snapshot of FROM"
fi
stop_app
if [ "$DB_VENDOR" != sqlserver ]; then
  # The database exactly as the upgrade will find it.
  db fingerprint --db "$UPGRADE_DB" --out "$LOG_DIR/data-before.json" --like "$LOG_DIR/data-unseeded.json" \
    || fail "could not read the data of $UPGRADE_DB"
fi

# 4. The upgrade. Redis still holds what FROM cached, as in a deployment that is upgraded in place.
if [ "$TWO_INSTANCES" = true ] && [ "$DB_VENDOR" = postgres ]; then
  # Liquibase creates its own two tables before it takes its lock. Each creation waits here, so that
  # both instances always find the tables missing and both try to create them.
  docker exec -i "$POSTGRES_CONTAINER" psql -U postgres -d "$UPGRADE_DB" -v ON_ERROR_STOP=1 -q <<'SQL' || fail "could not slow down the creation of Liquibase's tables"
CREATE FUNCTION rehearsal_wait() RETURNS event_trigger LANGUAGE plpgsql AS $$
BEGIN
  IF current_query() ~* 'create table [^(]*databasechangelog' THEN PERFORM pg_sleep(10); END IF;
END $$;
CREATE EVENT TRIGGER rehearsal_wait ON ddl_command_start WHEN TAG IN ('CREATE TABLE') EXECUTE FUNCTION rehearsal_wait();
SQL
fi
LOST_RACE="another instance created the migration tables first"
log "Booting TO on $UPGRADE_DB"
boot_to "$UPGRADE_DB" boot-to-upgrade.log
if [ "$TWO_INSTANCES" = true ]; then
  log "Booting a second TO on $UPGRADE_DB at the same time"
  first="$APP_PID"
  API_PORT=$((API_PORT + 1)) boot_to "$UPGRADE_DB" boot-to-other.log
  OTHER_PID="$APP_PID"
  APP_PID="$first"
fi
booted=true
wait_for_root "TO (upgrade)" "$LOG_DIR/boot-to-upgrade.log" || booted=false
if [ "$TWO_INSTANCES" = true ]; then
  first="$APP_PID"
  APP_PID="$OTHER_PID"
  API_PORT=$((API_PORT + 1)) wait_for_root "TO (second instance)" "$LOG_DIR/boot-to-other.log" || booted=false
  stop_app
  APP_PID="$first"
  OTHER_PID=""
  if [ "$DB_VENDOR" = postgres ]; then
    docker exec "$POSTGRES_CONTAINER" psql -U postgres -d "$UPGRADE_DB" -q \
      -c "DROP EVENT TRIGGER rehearsal_wait" -c "DROP FUNCTION rehearsal_wait()"
    log "$(cat "$LOG_DIR/boot-to-upgrade.log" "$LOG_DIR/boot-to-other.log" | grep -c "$LOST_RACE" || true) time(s) an instance found Liquibase's tables created by the other one"
  fi
fi
[ "$DB_VENDOR" != sqlserver ] && [ "$booted" = true ] && {
  db fingerprint --db "$UPGRADE_DB" --out "$LOG_DIR/data-after.json" --like "$LOG_DIR/data-before.json"
  python3 "$HERE/dbtool.py" data --unseeded "$LOG_DIR/data-unseeded.json" --before "$LOG_DIR/data-before.json" --after "$LOG_DIR/data-after.json" > "$LOG_DIR/data.txt" 2>&1 || true
  tee -a "$LOG_DIR/rehearsal.log" < "$LOG_DIR/data.txt"
}

SCHEMA_ERRORS='CREATE UNIQUE INDEX statement terminated|duplicate key was found|Cannot insert the value NULL|SQLServerException|PSQLException|LiquibaseException|MysqlDataTruncation|SQLSyntaxErrorException|SQLIntegrityConstraintViolationException|OracleDatabaseException|ORA-[0-9]{5}'
other_log=""
[ "$TWO_INSTANCES" = true ] && other_log="$LOG_DIR/boot-to-other.log"
# On MariaDB the MySQL driver asks for the reserved words in a column that MariaDB does not have.
# Liquibase reports that and goes on.
# An instance that lost the race for Liquibase's own tables logs that error and tries again, so what
# it logged before the new try does not count.
for boot_log in "$LOG_DIR/boot-to-upgrade.log" $other_log; do
  tries="$(grep -n "$LOST_RACE" "$boot_log" | tail -1 | cut -d: -f1 || true)"
  grep -nE "$SCHEMA_ERRORS" "$boot_log" | awk -F: -v after="${tries:-0}" -v name="$(basename "$boot_log")" '$1 > after + 0 { print name ":" $0 }'
done \
  | grep -v "Unknown column 'RESERVED' in 'WHERE'" > "$LOG_DIR/schema-errors.txt" || true

log "Comparing the schema of $UPGRADE_DB with $REFERENCE_DB"
schema_ok=true
if [ "$DB_VENDOR" != sqlserver ]; then
  db schema --upgrade "$UPGRADE_DB" --reference "$REFERENCE_DB" > "$LOG_DIR/check-schema.txt" 2>&1 || schema_ok=false
else
  run_sql_file "$UPGRADE_DB" "$HERE/check-schema.sql" -v REFERENCE_DB="$REFERENCE_DB" > "$LOG_DIR/check-schema.txt" 2>&1 || schema_ok=false
fi
grep -E '^(MISSING|ONLYUPGRADED|OK)' "$LOG_DIR/check-schema.txt" | tee -a "$LOG_DIR/rehearsal.log" || true

same=true
if [ "$EXERCISE" = true ] && [ "$booted" = true ]; then
  log "Using TO on the upgraded database, first with the Redis content FROM left, then with an empty Redis"
  exercise snapshot --base "$BASE_URL" --state "$STATE" --label to-warm --out "$LOG_DIR/answers-to-warm.json" || same=false
  stop_app
  docker exec "$REDIS_CONTAINER" redis-cli flushall >/dev/null
  boot_to "$UPGRADE_DB" boot-to-second.log
  if wait_for_root "TO (second start)" "$LOG_DIR/boot-to-second.log"; then
    exercise snapshot --base "$BASE_URL" --state "$STATE" --label to-cold --out "$LOG_DIR/answers-to-cold.json" || same=false
    exercise checks --base "$BASE_URL" --state "$STATE" --label to --out "$LOG_DIR/checks-to.json" || same=false
    for redis in warm cold; do
      python3 "$HERE/exercise.py" compare --checks-from "$LOG_DIR/checks-from.json" --checks-to "$LOG_DIR/checks-to.json" \
        --first "$LOG_DIR/answers-from-1.json" --second "$LOG_DIR/answers-from-2.json" \
        --new "$LOG_DIR/answers-to-$redis.json" --redis "$redis" --out "$LOG_DIR/compare-$redis.txt" > /dev/null || same=false
      log "Compared with the $redis Redis:"
      grep -E '^(CHECKS|ANSWERS|BROKEN|KNOWN|STATUS|REPAIRED|NOTINDB)' "$LOG_DIR/compare-$redis.txt" | tee -a "$LOG_DIR/rehearsal.log" || true
    done
  else
    booted=false
  fi
fi
stop_app

# 5. Going back. This is reported and does not decide the result: nothing promises that it works.
if [ "$EXERCISE" = true ] && [ "$booted" = true ]; then
  log "Booting FROM again on the upgraded database"
  boot_from "$UPGRADE_DB" boot-from-again.log
  if wait_for_root "FROM (going back)" "$LOG_DIR/boot-from-again.log"; then
    exercise checks --base "$BASE_URL" --state "$STATE" --label back --out "$LOG_DIR/checks-back.json" || true
    log "ROLLBACK|the older build starts on the upgraded database; $(grep -c '^CHECK|back|FAILED' "$LOG_DIR/exercise.log" || true) checks fail there, $(grep -c '^CHECK|from|FAILED' "$LOG_DIR/exercise.log" || true) failed before the upgrade"
  else
    log "ROLLBACK|the older build does not start on the upgraded database"
  fi
  stop_app
fi

problems=()
[ "$booted" = true ] || problems+=("TO did not start on the upgraded database (boot-to-upgrade.log)")
[ -s "$LOG_DIR/schema-errors.txt" ] && problems+=("TO logged database errors (schema-errors.txt)")
[ "$schema_ok" = true ] || problems+=("the upgraded database lacks part of the schema the TO build creates (check-schema.txt)")
[ "$same" = true ] || problems+=("TO behaves differently from FROM (compare-warm.txt, compare-cold.txt)")

if [ ${#problems[@]} -gt 0 ]; then
  head -20 "$LOG_DIR/schema-errors.txt" | cut -c1-400 | tee -a "$LOG_DIR/rehearsal.log" || true
  fail "$(printf '%s; ' "${problems[@]}")"
fi

log "PASS: TO $TO_SHA upgraded the FROM $FROM_SHA database with the seeded rows"
echo "PASS" > "$LOG_DIR/result.txt"
