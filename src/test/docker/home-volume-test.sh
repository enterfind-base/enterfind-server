#!/bin/bash
# Checks that downloaded models survive on the home folder's volume, and that the app can still write there
# after PUID changes. Uses the real image, the shipped docker-compose.minimal.yml and a real model download.
#
#   mvn package -DskipTests               first: the image is built from target/enterfind-server.jar
#   src/test/docker/home-volume-test.sh   run all cases, then remove everything again
#     --old FILE   also run an entrypoint.sh from before the fix, which must fail: shows the test can fail
#   src/test/docker/home-volume-test.sh clean   remove what an interrupted run left behind
#
#   IMAGE=...    test this image instead of building one
#   PORT=18088   port on this computer, on 127.0.0.1 only
#   KEEP=1       leave containers, volumes and images for a look; "clean" removes them
#
# Runs where Docker is, so not in the devcontainer. Needs Docker, Compose, curl and about 430 MB of download.
# Everything it creates is named eftest-home*. Results and logs: target/docker-test/results.
set -uo pipefail

REPO=$(cd "$(dirname "$0")/../../.." && pwd)
OUT=$REPO/target/docker-test; WORK=$OUT/work; RESULTS=$OUT/results
X=eftest-home; PORT=${PORT:-18088}; URL=http://127.0.0.1:$PORT
BUILT=$X/enterfind-server:test; OLD_IMAGE=$X/enterfind-server:old; IMAGE=${IMAGE:-}; KEEP=${KEEP:-}
APP=$X-app; PG=$X-postgres; MAIN=${X}_enterfind_home; NAS=$X-nas-home; NAS_LOGS=$X-nas-logs; DOCS=$X-documents
OLD=; ACTION=run; FAILED=0; CASE=; LOG=/dev/null
TOKENIZER=7fc9e475f2ac473f070052d92b0c46ec2b91d9cd672935feb6fd837a65d33f78   # BuiltInTextEmbeddingModel.TOKENIZER_FILE

while [ $# -gt 0 ]; do case "$1" in
  clean) ACTION=clean;;
  --old) OLD=${2:-}; [ -f "$OLD" ] || { echo "--old needs a file"; exit 2; }; OLD=$(cd "$(dirname "$OLD")" && pwd)/$(basename "$OLD"); shift;;
  *) sed -n '2,17p' "$0"; exit 2;;
esac; shift; done

say() { echo "$(date +%H:%M:%S) $*" | tee -a "$RESULTS/results.txt"; }
pass() { say "PASS  [$CASE] $*"; }
fail() { say "FAIL  [$CASE] $*"; FAILED=$((FAILED+1)); }
same() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '${3:0:300}', got '${2:0:300}'"; fi; }
stop_now() { say "STOP  $*"; exit 1; }

docker version --format '{{.Server.Version}}' >/dev/null 2>&1 || { echo "Can't reach Docker. Run this where Docker is, as a user who may use it."; exit 2; }
command -v curl >/dev/null || { echo "curl is needed"; exit 2; }
if docker compose version >/dev/null 2>&1; then COMPOSE="docker compose"
elif command -v docker-compose >/dev/null; then COMPOSE=docker-compose
else echo "Docker Compose is needed"; exit 2; fi

ours() { # everything of this test that exists now
  docker ps -aq --filter "name=^/?$X" | sed 's/^/container /'
  docker volume ls -q | grep "^$X" | sed 's/^/volume /'
  docker network ls --format '{{.Name}}' | grep "^$X" | sed 's/^/network /'; }

remove_all() {
  # The logs belong to the app's user, so only a container can delete them
  local i; for i in "$IMAGE" "$BUILT"; do
    [ -n "$i" ] && [ -d "$WORK" ] && docker image inspect "$i" >/dev/null 2>&1 \
      && docker run --rm --name $X-helper --network none -v "$WORK:/w" --entrypoint sh "$i" -c 'rm -rf /w/logs' </dev/null && break; done
  ours | while read -r kind name; do
    case $kind in container) docker rm -f "$name";; esac; done >/dev/null 2>&1
  ours | while read -r kind name; do
    case $kind in volume) docker volume rm "$name";; network) docker network rm "$name";; esac; done >/dev/null 2>&1
  docker image rm "$OLD_IMAGE" "$BUILT" >/dev/null 2>&1
  rm -rf "$WORK"; }

if [ $ACTION = clean ]; then remove_all; left=$(ours); [ -z "$left" ] && echo "removed" && exit 0; echo "still there: $left"; exit 1; fi

[ -z "$(ours)" ] || { echo "An earlier run left something behind. Remove it with: $0 clean"; exit 2; }
if curl -s -m 3 -o /dev/null "$URL/"; then echo "Port $PORT is in use. Choose another with PORT=..."; exit 2; fi
rm -rf "$RESULTS" "$WORK" 2>/dev/null
mkdir -p "$RESULTS" "$WORK/documents" "$WORK/logs" || { echo "Can't write to $OUT"; exit 2; }
others() { docker ps -aq --no-trunc | sort; docker volume ls -q | sort; }
OTHERS=$(others)

finish() {
  local rc=$?; trap - EXIT INT TERM
  if [ -n "$KEEP" ]; then say "kept; remove it with: $0 clean"
  else remove_all; [ -z "$(ours)" ] || say "NOTE  still there: $(ours | tr '\n' ' ')"
    [ "$(others)" = "$OTHERS" ] && say "the other containers and volumes are the same as before" \
      || say "NOTE  the list of other containers or volumes changed meanwhile; this test only removes $X*"; fi
  [ $rc = 0 ] && [ $FAILED -gt 0 ] && rc=1
  if [ $rc = 0 ]; then say "RESULT  everything passed"; else say "RESULT  $FAILED check(s) failed, exit $rc"; fi
  echo "Results and logs: $RESULTS"; exit $rc; }
trap finish EXIT; trap 'say "interrupted"; exit 130' INT TERM

# ---- image --------------------------------------------------------------------------------------------
build() {
  local jar=$REPO/target/enterfind-server.jar c=$WORK/image
  [ -f "$jar" ] || stop_now "no $jar; run mvn package -DskipTests first"
  say "building the image from the jar of $(date -r "$jar" '+%F %H:%M')"
  # A folder of its own, because target/ may hold files this user can't read
  mkdir -p "$c/target"; cp "$REPO"/{Dockerfile,entrypoint.sh,LICENSE,NOTICE} "$c/" && cp "$jar" "$c/target/" || stop_now "copying the files for the image"
  if docker buildx version >/dev/null 2>&1; then docker buildx build --load -t "$BUILT" "$c" > "$RESULTS/build.log" 2>&1
  else # the old builder doesn't know BUILDPLATFORM and TARGETARCH
    local arch; arch=$(docker version --format '{{.Server.Arch}}')
    sed -i "s/^FROM --platform=\$BUILDPLATFORM /FROM /; s/^ARG TARGETARCH\$/ARG TARGETARCH=$arch/" "$c/Dockerfile"
    DOCKER_BUILDKIT=0 docker build -t "$BUILT" "$c" > "$RESULTS/build.log" 2>&1; fi || stop_now "the image didn't build, see build.log"
  rm -rf "$c"; IMAGE=$BUILT; }

# ---- installation --------------------------------------------------------------------------------------
write_compose() {
  sed -E -e "s#image: ghcr.io/enterfind-base/enterfind-server-beta:latest#image: \${TEST_IMAGE}\n    container_name: $APP#" \
    -e "s#image: pgvector/pgvector.*#&\n    container_name: $PG#" -e "s#\"8080:8080\"#\"127.0.0.1:$PORT:8080\"#" \
    -e 's/restart: unless-stopped/restart: "no"/' \
    -e 's@# - /path/to/your/documents:/data/documents:ro@- ./documents:/data/documents:ro@' "$REPO/docker-compose.minimal.yml" > "$WORK/compose.yaml"
  local want; for want in 'image: ${TEST_IMAGE}' "container_name: $PG" "127.0.0.1:$PORT:8080" '      - ./documents:/data/documents:ro' 'enterfind_home:/home/enterfind'; do
    grep -qF -- "$want" "$WORK/compose.yaml" || stop_now "docker-compose.minimal.yml has changed: '$want' is missing after the replacements"; done
  # The way docs/truenas.md runs it. nocopy: a dataset doesn't get the image's own home folder and its owner
  cat > "$WORK/nas.yaml" <<Y
version: '3.8'
services:
  enterfind:
    environment: {PGID: "3002"}
    volumes: ["$NAS:/home/enterfind:nocopy", "$NAS_LOGS:/app/logs:nocopy"]
    tmpfs: ["/tmp:exec,size=1g"]
    cap_drop: [ALL]
    cap_add: [CHOWN, SETUID, SETGID]
    security_opt: ["no-new-privileges:true"]
volumes:
  $NAS: {external: true}
  $NAS_LOGS: {external: true}
Y
  cat > "$WORK/nested.yaml" <<Y
version: '3.8'
services:
  enterfind:
    volumes: ["$DOCS:/home/enterfind/documents:nocopy"]
volumes:
  $DOCS: {external: true}
Y
  printf 'DB_PASSWORD=%s\nENTERFIND_ENCRYPTION_KEY=%s\n' "$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')" "$(head -c 32 /dev/urandom | base64)" > "$WORK/.env"
  echo "The ferry to the island leaves the harbour every morning at seven. Tickets are sold on board the boat." > "$WORK/documents/ferry.txt"
  echo "Bake the bread for forty minutes in a hot oven. Knead the dough well and let the yeast rise first." > "$WORK/documents/bread.txt"
  echo "The dentist recommends brushing your teeth twice a day and replacing the toothbrush every three months." > "$WORK/documents/teeth.txt"
  chmod 755 "$WORK/documents"; chmod 644 "$WORK"/documents/*; }

FILES=(); export TEST_IMAGE
dc() { (cd "$WORK" && $COMPOSE -p $X --project-directory "$WORK" "${FILES[@]}" "$@" </dev/null) >> "$RESULTS/compose.log" 2>&1; }
volume() { # $1 = volume, $2 = commands, run as root with the volume at /v
  docker run --rm --name $X-helper --network none -v "$1:/v" --entrypoint sh "$IMAGE" -c "$2" </dev/null; }
gql() { curl -s -m 180 "$URL/graphql" -H 'Content-Type: application/json' -d "{\"query\":\"$1\"}"; }
db() { docker exec $PG psql -XAtq -U enterfind -d enterfind -c "$1" </dev/null; }

save_logs() { # of the present container, before it is removed
  docker inspect $APP >/dev/null 2>&1 || return 0
  docker logs $APP > "$RESULTS/$LOG-container.log" 2>&1
  docker cp $APP:/var/log/enterfind-internal "$RESULTS/$LOG-internal-logs" >/dev/null 2>&1; return 0; }

start() { # $1 = PUID or none, $2... = further Compose files. A new container on the same volumes, like an update
  local puid=$1 f i; shift
  save_logs; LOG=$(echo "$CASE" | tr -c 'A-Za-z0-9\n' '-')
  FILES=(-f "$WORK/compose.yaml"); for f in "$@"; do FILES+=(-f "$WORK/$f"); done
  if [ "$puid" != none ]; then
    printf "version: '3.8'\nservices:\n  enterfind:\n    environment: {PUID: \"%s\"}\n" "$puid" > "$WORK/puid.yaml"; FILES+=(-f "$WORK/puid.yaml"); fi
  docker rm -f $APP >/dev/null 2>&1; dc up -d
  for i in $(seq 180); do curl -sf -m 3 "$URL/actuator/health" >/dev/null && { pass "started"; return 0; }
    [ "$(docker inspect -f '{{.State.Status}}' $APP 2>/dev/null)" = exited ] && break; sleep 1; done
  fail "didn't start, see compose.log and $LOG-container.log"; docker logs $APP > "$RESULTS/$LOG-container.log" 2>&1; return 1; }

setup() { # $1 = mutation. Nothing after it makes sense if it fails
  local r; r=$(gql "$1"); echo "$r" >> "$RESULTS/setup.log"; case $r in *'"errors"'*|"") fail "setting up: ${r:0:300}"; exit 1;; esac; }
# docker top insists on the pid column
java_uid() { docker top $APP -eo pid,uid,args 2>/dev/null | awk '$3 ~ /(^|\/)java$/ {print $2; exit}'; }
semantic_status() { gql '{semanticSearchStatus{status detail}}'; }
settled() { # the status once no download is running any more
  local i s=; for i in $(seq 600); do s=$(semantic_status); case $s in *DOWNLOADING_MODEL*|"") sleep 1;; *) break;; esac; done; echo "$s"; }
# Something the app must fetch and unpack again, so that a start really writes. The model itself stays.
take_away() { save_logs; docker rm -f $APP >/dev/null 2>&1 || true
  volume "$1" "rm -rf /v/.enterfind/models/$TOKENIZER /v/.djl.ai/tokenizers; test -d /v/.enterfind/models && test -d /v/.djl.ai" || fail "the volume has no .enterfind/models or .djl.ai"; }
finds() { local r; r=$(gql '{search(searchString:\"when does the ship sail\",searchMode:SEMANTIC,howmany:1){totalHits items{name}}}')
  case $r in *'"ferry.txt"'*) pass "semantic search finds the document";; *) fail "semantic search: ${r:0:300}";; esac; }
owners() { # $1 = volume, $2 = uid. The home folder, and everything in the two folders the app creates
  same "the app's files belong to uid $2" "$(volume "$1" "stat -c '%u' /v; ls -d /v/.enterfind /v/.djl.ai; find /v/.enterfind /v/.djl.ai ! -uid $2 | head -5" 2>&1 | tr '\n' ' ')" "$2 /v/.djl.ai /v/.enterfind "; }
works() { # $1 = volume, $2 = expected uid
  local s; same "runs as uid $2" "$(java_uid)" "$2"; s=$(settled)
  case $s in *'"READY"'*) pass "semantic search is ready";; *) fail "semantic search isn't ready: ${s:0:300}";; esac
  finds; owners "$1" "$2"; }
models() { volume "$1" "cd /v/.enterfind/models && find . -type f -printf '%p %s %i %T@\n' | sort"; }

# ---- cases ----------------------------------------------------------------------------------------------
if [ -n "$IMAGE" ]; then docker image inspect "$IMAGE" >/dev/null 2>&1 || docker pull -q "$IMAGE" >/dev/null || stop_now "there is no image $IMAGE"; else build; fi
TEST_IMAGE=$IMAGE; write_compose
say "Docker $(docker version --format '{{.Server.Version}} {{.Server.Arch}}'), $($COMPOSE version --short 2>/dev/null | head -1); image $(docker image inspect -f '{{.Id}}' "$IMAGE" | cut -c8-19)"

CASE="1 new volume"; start none || exit 1
setup 'mutation{enableSemanticSearch{status}}'
s=$(settled); case $s in *'"READY"'*) pass "model downloaded";; *) fail "no model: ${s:0:300}"; exit 1;; esac
setup 'mutation{createLocalFileSystemDataSource(input:{name:\"docs\",localPath:\"/data/documents\"}){name}}'
for t in CONTENT EMBEDDINGS; do setup "mutation{addDataSourceTreatment(input:{dataSourceName:\\\"docs\\\",dataSourceType:LOCAL_FILESYSTEM,treatment:$t}){treatment}}"; done
setup 'mutation{scanDataSource(name:\"docs\",type:LOCAL_FILESYSTEM){__typename}}'
for i in $(seq 180); do n=$(db 'SELECT count(DISTINCT item_treatment_id) FROM chunk_embeddings'); [ "$n" = 3 ] && break; sleep 1; done
same "documents embedded" "$n" 3; [ "$n" = 3 ] || exit 1
works $MAIN 998

CASE="2 same settings again"; before=$(models $MAIN)
start none && { works $MAIN 998; same "model files are the same, nothing downloaded" "$(models $MAIN)" "$before"; }

CASE="3 PUID 1500"; take_away $MAIN; start 1500 && works $MAIN 1500
CASE="4 PUID 1600"; take_away $MAIN; start 1600 && works $MAIN 1600
CASE="5 PUID removed"; take_away $MAIN; start none && works $MAIN 998

# TrueNAS: few capabilities, and datasets that belong to PUID from the start. The model is copied, not downloaded.
save_logs; CASE="6a TrueNAS, PUID 3000"; docker rm -f $APP >/dev/null 2>&1
docker volume create $NAS >/dev/null; docker volume create $NAS_LOGS >/dev/null
docker run --rm --name $X-helper --network none -v $MAIN:/from:ro -v $NAS:/v -v $NAS_LOGS:/l --entrypoint sh "$IMAGE" \
  -c 'cp -a /from/.enterfind /from/.djl.ai /v/ && chown -R 3000:3002 /v /l && chmod 750 /v /l' </dev/null || fail "preparing the volumes"
take_away $NAS; start 3000 nas.yaml && works $NAS 3000

# If the log folder still belongs to the old PUID and can't be handed over, entrypoint.sh runs the app as its owner.
# So the user id isn't checked here, only that it works.
CASE="6b TrueNAS, PUID 3001, nothing else changed"; take_away $NAS
start 3001 nas.yaml && { say "      [$CASE] runs as uid $(java_uid)"; s=$(settled)
  case $s in *'"READY"'*) pass "semantic search is ready";; *) fail "semantic search isn't ready: ${s:0:300}";; esac; finds; }

CASE="6c TrueNAS, PUID 3001, logs handed over"; take_away $NAS
volume $NAS 'chown 3000:3002 /v && chown -R 3000:3002 /v/.enterfind /v/.djl.ai'; volume $NAS_LOGS 'chown -R 3001:3002 /v'
start 3001 nas.yaml && works $NAS 3001

if [ -n "$OLD" ]; then # must fail where the fix is needed. Continues with the volume of case 5, which belongs to 998
  mkdir -p "$WORK/old"; cp "$OLD" "$WORK/old/entrypoint.sh"; printf 'FROM %s\nCOPY entrypoint.sh /entrypoint.sh\nRUN chmod +x /entrypoint.sh\n' "$IMAGE" > "$WORK/old/Dockerfile"
  CASE="old entrypoint"; docker build -t "$OLD_IMAGE" "$WORK/old" >> "$RESULTS/build.log" 2>&1 || stop_now "the image with the old entrypoint didn't build"
  TEST_IMAGE=$OLD_IMAGE
  CASE="old entrypoint, PUID 1500"; take_away $MAIN; start 1500 && works $MAIN 1500
  for p in 1600 none; do CASE="old entrypoint, PUID $p"; take_away $MAIN
    start $p && { s=$(settled); case $s in *MODEL_DOWNLOAD_FAILED*) pass "fails as expected: ${s:0:200}";; *) fail "should have failed: ${s:0:200}";; esac; }; done
  TEST_IMAGE=$IMAGE
fi

save_logs; CASE="7 documents in the home folder, PUID 1700"; docker rm -f $APP >/dev/null 2>&1; docker volume create $DOCS >/dev/null
volume $DOCS 'mkdir /v/private && echo secret > /v/private/a.txt && chown -R 4321:4321 /v && chmod 700 /v/private'
listing() { volume $DOCS "find /v -printf '%u:%g %m %p\n' | sort"; }
before=$(listing); take_away $MAIN; start 1700 nested.yaml && works $MAIN 1700
same "the documents keep their owner and mode" "$(listing)" "$before"

save_logs
docker run --rm --name $X-helper --network none -v "$WORK/logs:/a:ro" -v $NAS_LOGS:/b:ro --entrypoint sh "$IMAGE" -c 'cat /a/enterfind-server*.log' </dev/null > "$RESULTS/server.log" 2>/dev/null
docker run --rm --name $X-helper --network none -v $NAS_LOGS:/b:ro --entrypoint sh "$IMAGE" -c 'cat /b/enterfind-server*.log' </dev/null > "$RESULTS/server-nas.log" 2>/dev/null
exit 0
