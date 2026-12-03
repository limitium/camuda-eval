#!/usr/bin/env bash
# Turns a few plain environment variables into the service's settings, so an instance is described
# by its tier, its brokers and its applications — the same variables a k8s config map would carry.
#
#   RULES_ENV            the tier this instance serves: dev, stg, prod            (required)
#   RULES_ROLE           author (edit, release, deploy) | deployer (deploy only)  (default author)
#   RULES_ALLOW_DRAFT    true lets a work space's version be tried here           (default: true on dev)
#   KAFKA_BOOTSTRAP      this tier's brokers, host:port[,host:port]               (required with RULES_APPS)
#   RULES_APPS           the applications this instance deploys to, space-separated:
#                          name=file,file[@topic]   e.g. "emea-street=pricing,fees amer-street=pricing"
#   RULES_TOPIC_TEMPLATE a topic for an app that names none; {app} and {env} are filled in
#                                                                               (default dmn-{app}-{env})
#   GIT_REMOTE_URL       where every instance meets (file:///git/rules.git, https://…)
#                          blank: the rules repository is kept in /data only and this instance works alone
#   GIT_USER / GIT_TOKEN credentials for that remote, if it needs them
#   GIT_SYNC_SECONDS     how often to exchange with the remote                  (default 15)
#   RULES_USER           without a proxy in front: who every request is (a demo only)
#   KAFKA_PROPERTIES     extra client properties for every app, one key=value per line
#                          (values may hold spaces, e.g. sasl.jaas.config=... required username="u" password="p";)
#   ASSISTANT_URL        an OpenAI-compatible server running Qwen, for the assistant panel
#                          e.g. http://host.docker.internal:11434/v1                (default: none)
#   ASSISTANT_MODEL      the model's name on that server                          (default qwen2.5:7b)
#   ASSISTANT_KEY        a bearer token, if that server wants one
#   JAVA_OPTS            JVM options
set -euo pipefail

: "${RULES_ENV:?set RULES_ENV to the tier this instance serves (dev, stg, prod)}"
if [ -n "${RULES_APPS:-}" ]; then
  : "${KAFKA_BOOTSTRAP:?set KAFKA_BOOTSTRAP to the brokers of this tier, or leave RULES_APPS empty}"
fi
ROLE="${RULES_ROLE:-author}"
DEFAULT_TEMPLATE='dmn-{app}-{env}'
TEMPLATE="${RULES_TOPIC_TEMPLATE:-$DEFAULT_TEMPLATE}"
if [ -z "${RULES_ALLOW_DRAFT:-}" ]; then
  [ "$RULES_ENV" = "dev" ] && RULES_ALLOW_DRAFT=true || RULES_ALLOW_DRAFT=false
fi

# Settings reach the service in a file only it can read, not as arguments: a process listing shows
# arguments to anyone on the host, and some of these are tokens and passwords.
CONF=$(mktemp /tmp/rules-XXXXXX.properties)
set_prop() { printf '%s=%s\n' "$1" "$(printf '%s' "$2" | sed 's/\\/\\\\/g')" >> "$CONF"; }

set_prop server.port 7070
set_prop dmn.data.root /data
set_prop dmn.role "$ROLE"
set_prop dmn.deploy.env "$RULES_ENV"
set_prop dmn.deploy.allow-draft-publish "$RULES_ALLOW_DRAFT"

set_prop dmn.git.enabled true
if [ -n "${GIT_REMOTE_URL:-}" ]; then
  set_prop dmn.git.remote-url "$GIT_REMOTE_URL"
  set_prop dmn.git.sync-seconds "${GIT_SYNC_SECONDS:-15}"
  [ -n "${GIT_USER:-}" ] && set_prop dmn.git.username "$GIT_USER"
  [ -n "${GIT_TOKEN:-}" ] && set_prop dmn.git.token "$GIT_TOKEN"
fi

if [ -n "${ASSISTANT_URL:-}" ]; then
  set_prop dmn.assistant.url "$ASSISTANT_URL"
  set_prop dmn.assistant.model "${ASSISTANT_MODEL:-qwen2.5:7b}"
  [ -n "${ASSISTANT_KEY:-}" ] && set_prop dmn.assistant.api-key "$ASSISTANT_KEY"
fi

if [ -n "${RULES_USER:-}" ]; then
  set_prop dmn.auth.allow-anonymous true
  set_prop dmn.auth.anonymous-user "$RULES_USER"
fi

for spec in ${RULES_APPS:-}; do
  name="${spec%%=*}"
  rest="${spec#*=}"
  files="${rest%%@*}"
  if [ "$rest" != "$files" ]; then topic="${rest#*@}"; else topic="${TEMPLATE//\{app\}/$name}"; topic="${topic//\{env\}/$RULES_ENV}"; fi
  p="dmn.deploy.applications.$name"
  set_prop "$p.type" kafka
  set_prop "$p.bootstrap-servers" "$KAFKA_BOOTSTRAP"
  set_prop "$p.topic" "$topic"
  set_prop "$p.files" "$files"
  while IFS= read -r kv; do
    [ -n "$kv" ] && set_prop "$p.properties[${kv%%=*}]" "${kv#*=}"
  done <<< "${KAFKA_PROPERTIES:-}"
  echo "rules: $name reads ${files} from topic ${topic} on ${KAFKA_BOOTSTRAP}"
done

remote=$(printf '%s' "${GIT_REMOTE_URL:-none (repository in /data only)}" | sed -E 's#//[^/@]*@#//#')
echo "rules: tier ${RULES_ENV}, role ${ROLE}, drafts ${RULES_ALLOW_DRAFT}, remote ${remote}, assistant ${ASSISTANT_URL:-none}"

run=(java ${JAVA_OPTS:-} -jar /app/rules.jar "--spring.config.additional-location=file:$CONF")
if [ "$(id -u)" = 0 ]; then
  # Started as root only to hand the volumes (made by earlier images, or by the seed container) to the
  # service's own user; it runs as that user.
  chown -R rules:rules /data /git 2>/dev/null || true
  chown rules:rules "$CONF"
  exec setpriv --reuid=rules --regid=rules --init-groups "${run[@]}"
fi
exec "${run[@]}"
