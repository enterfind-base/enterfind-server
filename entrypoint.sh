#!/bin/sh
set -e

# Let the operator's own UID scheme win over the image's baked-in default
# (998).
: "${PUID:=998}"
if [ "$(id -u enterfind)" != "$PUID" ]; then
  usermod -u "$PUID" enterfind 2>/dev/null || true
fi

# Optional primary group for the app process. Unset keeps the image's own
# enterfind group. Set it to a host group that may read the documents (a NAS
# share's group, say), so they can be indexed without granting the PUID user
# its own access to every file. Problems never stop the container: many
# setups carry a PGID copied from other images' templates (often 0 or a group
# name), which older images ignored, so an update must not turn that into an
# outage. Instead they warn loudly and the app starts with the image's group,
# where files the scan can't open will point back at this warning.
# PGID=0 is allowed: it is the root group, not root - no capabilities, only
# the group bits of root-group files in the mounts - but it is worth a warning.
# -o because the gid may already belong to another group in the image; the
# number is all the kernel checks. groupmod also moves enterfind's primary
# group in /etc/passwd, so gosu below picks it up.
if [ -n "${PGID:-}" ]; then
  case "$PGID" in
    *[!0-9]*)
      echo "WARNING: PGID must be a numeric group id, got '$PGID'; ignoring it." >&2
      echo "WARNING: The app runs with the image's own group (gid $(id -g enterfind))." >&2
      ;;
    *)
      if [ "$PGID" -eq 0 ]; then
        echo "WARNING: PGID=0: the app reads mounted files with the root group's permissions." >&2
        echo "WARNING: Prefer a dedicated group that can read just the documents." >&2
      fi
      if [ "$(id -g enterfind)" != "$PGID" ]; then
        if ! groupmod -o -g "$PGID" enterfind; then
          echo "WARNING: could not set the enterfind group to gid $PGID (read-only /etc?); ignoring PGID." >&2
          echo "WARNING: The app runs with the image's own group (gid $(id -g enterfind))." >&2
        fi
      fi
      # Make PGID a supplementary group as well. gosu gives the app only the
      # supplementary groups /etc/group lists for enterfind - none by default -
      # so PGID used to be its primary group only. Mode bits and POSIX ACLs
      # accept that (the kernel counts the effective gid), but NFSv4 ACLs on
      # ZFS, the default on TrueNAS SCALE shares, match a named group entry
      # (and group@) only against supplementary groups: such a share read as
      # "Permission denied" although PGID was its group. Listing enterfind in
      # its own group fixes that and changes nothing else, since the gid is the
      # same. Skipped when PGID wasn't applied; idempotent across restarts.
      if [ "$(id -g enterfind)" = "$PGID" ] \
         && ! getent group enterfind | cut -d: -f4 | tr ',' '\n' | grep -qx enterfind; then
        if ! usermod -a -G enterfind enterfind; then
          echo "WARNING: could not add enterfind to its own group (read-only /etc?)." >&2
          echo "WARNING: PGID $PGID is the primary group only; shares with NFSv4 ACLs (ZFS, TrueNAS) may refuse reads." >&2
        fi
      fi
      ;;
  esac
fi

# /app/logs may be a bind mount or named volume supplied at runtime, so its
# ownership can't be baked in at build time. Best-effort fix it here - but
# this can genuinely fail (e.g. Docker Desktop's VirtioFS bridge on Mac runs
# as an unprivileged host user and can never chown a path it doesn't already
# own, no matter what "root" tries from inside the container). So this must
# never be fatal; the writability probe below is what actually decides.
# On native Linux this always succeeds regardless of any prior owner (real
# root bypasses DAC checks) - so a mature installation converges cleanly
# onto PUID here, on this first attempt, every time.
mkdir -p /app/logs 2>/dev/null || true
chown -R enterfind:enterfind /app/logs 2>/dev/null || true

if gosu enterfind sh -c 'touch /app/logs/.write-test 2>/dev/null && rm -f /app/logs/.write-test'; then
  LOG_DIR=/app/logs
else
  # The primary identity (explicit PUID, or the 998 default) can't write
  # here - expected on hosts where a bind mount can't be chowned from
  # inside the container at all (Mac/Windows Docker Desktop). Before
  # falling back, try adopting whatever already owns the directory: this
  # keeps a mature installation's existing logs working on such hosts too,
  # without requiring the operator to know/set PUID themselves.
  EXISTING_OWNER=$(stat -c '%u' /app/logs 2>/dev/null || echo "")
  if [ -n "$EXISTING_OWNER" ] && [ "$EXISTING_OWNER" != "0" ] && [ "$EXISTING_OWNER" != "$(id -u enterfind)" ]; then
    usermod -u "$EXISTING_OWNER" enterfind 2>/dev/null || true
  fi

  if gosu enterfind sh -c 'touch /app/logs/.write-test 2>/dev/null && rm -f /app/logs/.write-test'; then
    LOG_DIR=/app/logs
  else
    LOG_DIR=/var/log/enterfind-internal
    mkdir -p "$LOG_DIR"
    chown -R enterfind:enterfind "$LOG_DIR"
    echo "WARNING: /app/logs is not writable by the enterfind user (uid $(id -u enterfind))." >&2
    echo "WARNING: Logs will go to $LOG_DIR inside the container instead - they will NOT" >&2
    echo "WARNING: persist across container recreation and won't be visible on the host." >&2
    echo "WARNING: To fix: make the directory mounted at /app/logs writable by that uid." >&2
  fi
fi
export LOG_DIR

# The home folder keeps downloaded models and may be a volume that outlives the
# container. usermod above hands over only what belonged to the image's own uid,
# so after PUID changes the files would still belong to the previous one, and
# downloads would fail. Only the folder itself and what the app creates in it:
# never everything below, because documents may be mounted there. Best-effort,
# like the logs.
# The folder goes to root first and to the app last. Without CAP_DAC_OVERRIDE (the
# TrueNAS setup) root can't look into a folder of another user, so it wouldn't find
# the two inside. And if this is interrupted, the next start does it again.
APP_HOME=/home/enterfind
if [ "$(stat -c '%u' "$APP_HOME" 2>/dev/null)" != "$(id -u enterfind)" ]; then
  chown root "$APP_HOME" 2>/dev/null || true
  for dir in .enterfind .djl.ai; do
    if [ -d "$APP_HOME/$dir" ]; then
      chown -R enterfind:enterfind "$APP_HOME/$dir" 2>/dev/null || true
    fi
  done
  chown enterfind:enterfind "$APP_HOME" 2>/dev/null || true
fi

# Defaults for all runtime-configurable startup variables live here, next to
# where they're consumed - this is the single place to touch when adding,
# removing, or renaming one.
: "${SPRING_PROFILES_ACTIVE:=beta}"
: "${DB_URL:=jdbc:postgresql://localhost:5432/enterfind}"
: "${DB_USERNAME:=enterfind}"
: "${DB_PASSWORD:=enterfind}"
: "${ENTERFIND_ENCRYPTION_KEY:=}"
: "${ENTERFIND_APPLIANCE_MODE:=false}"
: "${JAVA_OPTS:=-XX:+UseContainerSupport -XX:MaxRAMPercentage=50.0 -XX:InitialRAMPercentage=25.0 -XX:+UseG1GC -XX:+UseStringDeduplication -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom}"

exec gosu enterfind java $JAVA_OPTS -jar app.jar \
  --spring.profiles.active=${SPRING_PROFILES_ACTIVE} \
  --spring.datasource.url=${DB_URL} \
  --spring.datasource.username=${DB_USERNAME} \
  --spring.datasource.password=${DB_PASSWORD} \
  --enterfind.encryption.key=${ENTERFIND_ENCRYPTION_KEY} \
  --enterfind.appliance-mode=${ENTERFIND_APPLIANCE_MODE}
