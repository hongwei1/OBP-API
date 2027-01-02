#!/bin/bash
# start.sh <name>: starts the packaged server as the image does, with several settings, and says whether it answers.
cd "$GITHUB_WORKSPACE"
try() { # label, extra props line, environment...
  local label="$1" extra="$2"; shift 2
  local dir=/tmp/props-$RANDOM; mkdir -p $dir
  { cat obp-api/src/main/resources/props/test.default.props.template; printf '\nhikari.maximumPoolSize=20\ndev.port=8080\n%s\n' "$extra"; } > $dir/default.props
  env "$@" java -Dprops.resource.dir=$dir/ --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED --add-opens java.base/java.io=ALL-UNNAMED \
    --add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.util.concurrent=ALL-UNNAMED -cp "obp-api/target/obp-api.jar:obp-api/target/lib/*" bootstrap.http4s.Http4sServer > /tmp/server.log 2>&1 &
  local pid=$! outcome="NO ANSWER after 90 s, still running" began=$SECONDS
  while [ $((SECONDS - began)) -lt 90 ]; do
    if [ "$(curl -s -m 5 -o /dev/null -w '%{http_code}' http://localhost:8080/obp/v6.0.0/root)" = 200 ]; then outcome="answers after $((SECONDS - began)) s"; break; fi
    kill -0 $pid 2>/dev/null || { outcome="ENDED after $((SECONDS - began)) s"; break; }
    sleep 1
  done
  echo "START $NAME | $label | $outcome | $(wc -l < /tmp/server.log) log lines"
  case "$outcome" in answers*) ;; *)
    grep -vE "^WARNING" /tmp/server.log | tail -4 | cut -c1-260 | sed "s/^/   log: /"
    jstack $pid 2>/dev/null | grep -A40 '"main"\|"io-compute-0"\|"io-blocker' | grep -E "lzyINIT|getProps|<clinit>|CountDownLatch.await" | head -14 | sed "s/^/   stack:/" ;; esac
  kill -9 $pid 2>/dev/null; wait $pid 2>/dev/null
}
try "plain" "" A=1
try "LOG_LEVEL=DEBUG" "" LOG_LEVEL=DEBUG
try "a prop from the environment" "" OBP_BRANDS_ENABLED=false
try "LOG_LEVEL=DEBUG and a prop from the environment" "" LOG_LEVEL=DEBUG OBP_BRANDS_ENABLED=false
try "LOG_LEVEL=DEBUG and the hostname from the environment" "" LOG_LEVEL=DEBUG OBP_HOSTNAME=http://localhost:8080
try "LOG_LEVEL=DEBUG and the log pool size from the environment" "" LOG_LEVEL=DEBUG OBP_MDC_LOGGING_DISPATCH_THREAD_POOL_SIZE=3
try "a wrong email_domain_to_space_mappings" "email_domain_to_space_mappings=[{" A=1
try "a prop that says is_encrypted=yes" "$(printf 'glossary_requires_role=false\nglossary_requires_role.is_encrypted=yes')" A=1
