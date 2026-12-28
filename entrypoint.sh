#!/bin/bash
#*******************************************************************************
# Copyright 2018-2021 Zebrunner (https://zebrunner.com/).
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#*******************************************************************************

ROOT=/opt/selenium
CONF=$ROOT/config.json

# log <level> <message>: a JSON log line like the ones of the hub (JsonLogFormatter); the message may contain the values
# of the configuration, so it is escaped
log() {
  local message="${2//\\/\\\\}"
  message="${message//\"/\\\"}"
  message="${message//[[:cntrl:]]/ }"
  printf '{"timestamp":"%s","level":"%s","logger":"entrypoint","component":"mcloud-grid","category":"grid","message":"%s"}\n' \
    "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$1" "$message"
}

# the first log line: the image, its version and the port of the hub (CONVENTIONS.md#terminal-output)
log "INFO" $'\xe2\x94\x81\xe2\x94\x81'" mcloud-grid ${IMAGE_VERSION:-dev}"$' \xc2\xb7 '"hub :4444"

#### Configuration

invalidConfig=false

# checkNumber <name> <value> <minimum>: the value goes into config.json as a JSON number: a whole number (no leading
# zeros, at most 9 digits) of at least the minimum
checkNumber() {
  if [[ ! "$2" =~ ^-?(0|[1-9][0-9]{0,8})$ ]] || (($2 < $3)); then
    log "SEVERE" "$1 '$2' is not a whole number of at least $3."
    invalidConfig=true
  fi
}

# checkBoolean <name> <value>: the value goes into config.json as a JSON boolean
checkBoolean() {
  if [[ ! "$2" =~ ^(true|false)$ ]]; then
    log "SEVERE" "$1 '$2' is not true or false."
    invalidConfig=true
  fi
}

# checkClassName <name> <value>: the value goes into config.json as the name of a Java class
checkClassName() {
  if [[ ! "$2" =~ ^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_$]*)*$ ]]; then
    log "SEVERE" "$1 '$2' is not the name of a Java class."
    invalidConfig=true
  fi
}

# checkSecret <name> <value> <empty>: an empty value (what it means: <empty>) or at least 32 characters without
# whitespace, the secret is not logged
checkSecret() {
  if [[ -n "$2" && (${#2} -lt 32 || "$2" =~ [[:space:]]) ]]; then
    log "SEVERE" "$1 has ${#2} characters or whitespace: it is empty ($3) or at least 32 characters without whitespace."
    invalidConfig=true
  fi
}

checkSecret GRID_AUTH_SECRET "$GRID_AUTH_SECRET" "no authentication of the users"
checkSecret NODE_HUB_TOKEN_SECRET "$NODE_HUB_TOKEN_SECRET" "a random secret at every start"
checkBoolean NODE_LEGACY_REGISTRATION "$NODE_LEGACY_REGISTRATION"
checkBoolean METRICS_ENABLED "$METRICS_ENABLED"
checkNumber GRID_NEW_SESSION_WAIT_TIMEOUT "$GRID_NEW_SESSION_WAIT_TIMEOUT" -1
checkNumber GRID_TIMEOUT "$GRID_TIMEOUT" 0
checkNumber GRID_BROWSER_TIMEOUT "$GRID_BROWSER_TIMEOUT" 0
checkNumber GRID_CLEAN_UP_CYCLE "$GRID_CLEAN_UP_CYCLE" 1
checkNumber GRID_JETTY_MAX_THREADS "$GRID_JETTY_MAX_THREADS" -1
checkBoolean GRID_THROW_ON_CAPABILITY_NOT_PRESENT "$GRID_THROW_ON_CAPABILITY_NOT_PRESENT"
checkBoolean GRID_DEBUG "$GRID_DEBUG"
checkClassName GRID_CAPABILITY_MATCHER "$GRID_CAPABILITY_MATCHER"
checkNumber UNHEALTHY_HUB_TIMEOUT "$UNHEALTHY_HUB_TIMEOUT" 0
# a restart does not fix the configuration: exit 0 stops the restarts of the container
if [[ "$invalidConfig" == true ]]; then
  log "SEVERE" "The configuration is invalid, the hub is not started: fix the variables above (README.md#configuration) and start the container again."
  exit 0
fi

if ! /opt/bin/generate_config > "$CONF"; then
  log "SEVERE" "Could not write ${CONF}."
  exit 1
fi

log "INFO" "Starting Selenium hub"

# the health of the hub, as the healthcheck of the image asks it
HEALTH_URL=http://localhost:4444/grid/api/health
HEALTH_INTERVAL=10
# how long a stopped hub may take before it is killed, s
STOP_GRACE=10
# written by the watchdog when it stops the hub; the file system of the container is kept by a restart
UNHEALTHY_MARK=/tmp/mcloud-grid.unhealthy
rm -f "$UNHEALTHY_MARK"

# watchdog <pid>: Docker does not restart an unhealthy container, so the hub of <pid> is stopped when every check of its
# health has failed for UNHEALTHY_HUB_TIMEOUT: the container exits with 2 and its restart policy starts it again
watchdog() {
  local since=""
  while sleep "$HEALTH_INTERVAL"; do
    if curl -sf --max-time 4 -o /dev/null "$HEALTH_URL"; then
      since=""
      continue
    fi
    since="${since:-$SECONDS}"
    if ((SECONDS - since >= UNHEALTHY_HUB_TIMEOUT)); then
      log "SEVERE" "[HEALTH] The hub has not been healthy for ${UNHEALTHY_HUB_TIMEOUT}s (UNHEALTHY_HUB_TIMEOUT), it is stopped: the container exits with 2 and its restart policy starts it again."
      : > "$UNHEALTHY_MARK"
      kill -s SIGTERM "$1"
      for ((i = 0; i < STOP_GRACE; i++)); do
        kill -0 "$1" 2> /dev/null || return 0
        sleep 1
      done
      log "SEVERE" "[HEALTH] The hub did not stop within ${STOP_GRACE}s, it is killed."
      kill -s SIGKILL "$1"
      return 0
    fi
  done
}

# shutdown: stops the hub on SIGTERM and SIGINT
# shellcheck disable=SC2329 # invoked by the trap below
shutdown() {
  log "INFO" "Shutting down hub"
  [[ -n "${watchdogPid:-}" ]] && kill "$watchdogPid" 2> /dev/null
  kill -s SIGTERM "$hubPid"
  wait "$hubPid"
  log "INFO" "shutdown complete"
}

trap shutdown SIGTERM SIGINT

# JAVA_HEAP_OPTS, JAVA_OPTS and SE_OPTS hold several space-separated options, so they are intentionally unquoted
# shellcheck disable=SC2086
java ${JAVA_HEAP_OPTS:--Xms1G -Xmx4G} ${JAVA_OPTS} -Djava.net.preferIPv4Stack=true -Djava.net.preferIPv6Stack=false -XX:+UseG1GC -XX:+UseStringDeduplication -Djava.util.logging.config.file=/opt/selenium/logger.properties -cp /opt/selenium/mcloud-grid-jar-with-dependencies.jar \
  com.zebrunner.mcloud.grid.HubLauncher \
  -role hub \
  -hubConfig "$CONF" \
  ${SE_OPTS} &
hubPid=$!

if ((UNHEALTHY_HUB_TIMEOUT > 0)); then
  watchdog "$hubPid" &
  watchdogPid=$!
fi

wait "$hubPid"
status=$?
[[ -n "${watchdogPid:-}" ]] && kill "$watchdogPid" 2> /dev/null
if [[ -e "$UNHEALTHY_MARK" ]]; then
  exit 2
fi
exit "$status"
