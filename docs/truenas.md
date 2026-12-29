# Running on TrueNAS SCALE

TrueNAS SCALE runs Docker, so Enterfind runs there as a **Custom App** built from a Compose file. This page covers what is different on TrueNAS: datasets and their ACLs, reading shares, encrypted pools, and updates. The [Installation](installation.md#using-docker) page still applies for the image itself and its [environment variables](installation.md#configuration-the-environment-variables).

Tested on TrueNAS SCALE 25.10 (Docker 28). Use image **1.0.16 or newer**: older images cannot read shares whose access comes from NFSv4 ACLs (see [Reading your shares](#reading-your-shares)).

## The shape

- **A Custom App from YAML.** Apps → Discover Apps → ⋮ → *Install via YAML*, then paste a Compose file. Its top level must be `services:`. Changing the app later means editing that YAML (Apps → enterfind → Edit) or calling `app.update` from the shell.
- **Your own datasets, not ix-volumes.** Put Enterfind's database, logs and model cache in datasets you create, so they are snapshotted, replicated and encrypted like the rest of your data, and survive deleting the app.
- **Your shares mounted read-only.** Each share or folder you want indexed is a bind mount with `:ro`, and becomes a [Local Filesystem](datasources.md#local-filesystem) data source inside Enterfind.
- **Port 8080 on the NAS's address.** The TrueNAS web UI already holds ports 80 and 443. For HTTPS on its own address, see [Its own IP address and HTTPS](#its-own-ip-address-and-https).

## Datasets

Create a parent dataset, for example `tank/apps/enterfind`, and four children under it:

| Dataset | Owner | Mode | Mounted at | Holds |
|---|---|---|---|---|
| `postgres` | `568:568` (the `apps` user) | `700` | `/var/lib/postgresql` | the database: the index, face data, vectors for semantic search, settings |
| `logs` | `PUID:PGID` | `750` | `/app/logs` | Enterfind's log files |
| `home` | `PUID:PGID` | `750` | `/home/enterfind` | downloaded models for vision treatments and semantic search (`~/.enterfind/models`) |
| `secrets` (a folder is enough) | `root` | `711` | – | the database password and `.env` file, each readable only by its container's user |

**Set the ACL type to POSIX when you create each dataset** (Dataset Preset *Generic*, then under Advanced: ACL Type *POSIX*, ACL Mode *Discard*). A dataset created under one shared over SMB inherits NFSv4 ACLs in `restricted` mode, and there PostgreSQL's start-up `chown` and `chmod` fail.

Pick a dedicated TrueNAS user for the app process, for example `enterfind` with uid 3000, and use its uid as `PUID`. `PGID` is the group that may read your shares (next section).

To change `PUID` later, stop the app, give the `logs` dataset and everything in it to the new user (`chown -R`), then start it with the new `PUID`. Otherwise the app keeps running as the previous user, without a warning. The `home` dataset is handed over by itself.

The `home` dataset matters when the container runs with dropped capabilities, as in the example below: the image's home folder belongs to uid 998, and without `CAP_DAC_OVERRIDE` the start-up script cannot hand it to `PUID`, so the vision treatments fail with *Failed to download the built-in model*, and the built-in model for semantic search can't be downloaded either. Mounting a dataset there also keeps the models across updates. Leave the dataset's **Exec** option on, as it is by default: semantic search unpacks a library there and loads it.

## Reading your shares

Set `PGID` to the id of a group that can read the shares (Credentials → Groups shows it), and mount each share `:ro`. Nothing else needs to change on the shares themselves.

TrueNAS shares usually carry **NFSv4 ACLs** (the SMB preset). ZFS matches a group entry in such an ACL only against a process's *supplementary* groups, not its primary one. Since 1.0.16 the image gives the app `PGID` as both; with older images such shares answer `Permission denied` although `PGID` is right, and *Folders with problems* counts them ([Operations](operations.md#the-two-counts-that-mean-read-the-log)).

To check, from the TrueNAS shell (no `sudo` needed):

```sh
grep -E '^(Uid|Gid|Groups)' /proc/$(pgrep -x java)/status
```

`Uid` is `PUID`; `Gid` and `Groups` both show `PGID`.

A check with `docker exec -u PUID:PGID … ls /data/…` proves nothing here: `docker exec` adds the group as a supplementary group, the app's own process did not before 1.0.16.

## Encrypted datasets

If Enterfind's datasets or your shares sit on an encrypted dataset that is locked after a reboot, the app cannot start until you unlock it, and **TrueNAS does not start it again after the unlock**. Start it by hand (Apps → enterfind → Start).

TrueNAS keeps everything Docker owns in the `ix-apps` dataset, which is not encrypted: the app's YAML, the images, each container's writable layer and the Docker logs. So:

- **No secrets in the YAML.** Use `env_file:` for Enterfind's settings (`DB_PASSWORD`, `ENTERFIND_ENCRYPTION_KEY`) and `POSTGRES_PASSWORD_FILE` for PostgreSQL, pointing into the `secrets` folder.
- **`/tmp` in memory.** Treatments copy items to temporary files while they process them: the vision treatments and OCR up to 25 MB each, Content without a limit for some formats such as images. A `tmpfs` keeps those copies off the disk; its `size` is then the largest file Content can handle, and it counts against the container's memory limit. Give it `exec`: Docker mounts a tmpfs `noexec` by default, and ONNX Runtime, which runs object detection, the face treatments and the built-in model for semantic search, loads its library from `/tmp`.
- **No Docker log for Enterfind.** `logging: driver: none` keeps its output out of `ix-apps`; the log files in `/app/logs` are on your dataset.

## Example

```yaml
services:
  enterfind:
    image: ghcr.io/enterfind-base/enterfind-server-beta:latest
    env_file: [/mnt/tank/apps/enterfind/secrets/enterfind.env]   # DB_PASSWORD=…, ENTERFIND_ENCRYPTION_KEY=…
    environment:
      PUID: "3000"                       # your enterfind user
      PGID: "3002"                       # a group that can read the shares
      DB_URL: jdbc:postgresql://postgres:5432/enterfind
      DB_USERNAME: enterfind
    ports: ["8080:8080"]
    volumes:
      - /mnt/tank/apps/enterfind/logs:/app/logs
      - /mnt/tank/apps/enterfind/home:/home/enterfind
      - /mnt/tank/documents:/data/documents:ro          # one line per share, always :ro
    tmpfs: ["/tmp:exec,size=1g"]
    depends_on: [postgres]
    cap_drop: [ALL]
    cap_add: [CHOWN, SETUID, SETGID]   # what the start-up script needs; the app itself runs with none
    security_opt: [no-new-privileges:true]
    deploy: {resources: {limits: {memory: 4g}}}   # includes /tmp; the built-in model for semantic search needs about 1 GB
    logging: {driver: none}
    restart: unless-stopped

  postgres:
    image: pgvector/pgvector:pg18       # PostgreSQL 18 with pgvector, for semantic search
    user: "568:568"
    environment:
      POSTGRES_DB: enterfind
      POSTGRES_USER: enterfind
      POSTGRES_PASSWORD_FILE: /run/secrets/pg-password    # the same password as DB_PASSWORD
    volumes:
      - /mnt/tank/apps/enterfind/postgres:/var/lib/postgresql
      - /mnt/tank/apps/enterfind/secrets/pg-password:/run/secrets/pg-password:ro
    shm_size: 1gb
    restart: unless-stopped
```

Make `secrets/pg-password` owned by `568:568` and `secrets/enterfind.env` by `root`, both mode `400`. Then open `http://<nas>:8080` and add a data source for each mounted share.

**Is your app older than this example?** Then its database is PostgreSQL 16, in a dataset mounted at `/var/lib/postgresql/data`. Don't just change the image: PostgreSQL 18 can't open that data. Keep `postgres:16-alpine` and that path, with which everything but semantic search works, or [move the database](#moving-the-database-to-postgresql-18).

## Updates

When a newer `latest` image is published, TrueNAS shows **Update available** on the app and raises an alert. *Update* pulls the image and recreates the containers. Compose itself never pulls an image it already has, so without that step the app keeps running the cached one.

[Watchtower](installation.md#automatic-updates-watchtower) is not a good fit here: it needs the Docker socket, and it replaces containers behind TrueNAS's back. Read [Upgrading and rolling back](operations.md#upgrading-and-rolling-back) before updating; a snapshot of the database's dataset taken just before is the quickest rollback.

## Moving the database to PostgreSQL 18

[Semantic search](semantic-search.md) needs pgvector, which the `postgres:16-alpine` image of earlier versions of this page doesn't have. This is the TrueNAS version of [Moving a Compose installation to PostgreSQL 18](operations.md#moving-a-compose-installation-to-postgresql-18). TrueNAS manages the app's Compose file, so the new database is filled by a temporary container first, and the app is switched over afterwards. The data goes straight from the old database to the new one, without a dump file on disk.

Enterfind is unavailable meanwhile, and you need free space for a second copy of the database. The old dataset isn't changed, so you can go back to it.

1. **Update the app first**, so that it runs the current Enterfind version, and check that it works.

2. **Create a dataset** `postgres18` next to `postgres`, with the same owner (`568:568`), mode (`700`) and ACL type (*POSIX*).

3. **Copy the database**, in the TrueNAS shell as root (`sudo -i`). TrueNAS names the containers after the app; if yours isn't called `enterfind`, look the names up with `docker ps`.

   ```sh
   set -o pipefail
   docker stop ix-enterfind-enterfind-1

   docker run -d --name enterfind-pg18 --user 568:568 \
     -e POSTGRES_DB=enterfind -e POSTGRES_USER=enterfind \
     -e POSTGRES_PASSWORD_FILE=/run/secrets/pg-password \
     -v /mnt/tank/apps/enterfind/secrets/pg-password:/run/secrets/pg-password:ro \
     -v /mnt/tank/apps/enterfind/postgres18:/var/lib/postgresql \
     pgvector/pgvector:pg18
   until docker exec enterfind-pg18 pg_isready -h 127.0.0.1 -U enterfind; do sleep 1; done

   docker exec ix-enterfind-postgres-1 pg_dump -U enterfind enterfind \
     | docker exec -i enterfind-pg18 psql -q -U enterfind -d enterfind -v ON_ERROR_STOP=1 >/dev/null \
     && echo COPIED
   ```

   Go on only if the last line says `COPIED`. If it doesn't, start the app again as it was (Apps → enterfind → Stop, then Start), remove the temporary container with `docker rm -f enterfind-pg18`, and empty the `postgres18` dataset before another try.

4. **Remove the temporary container.** The database stays in the dataset:

   ```sh
   docker stop enterfind-pg18 && docker rm enterfind-pg18
   ```

5. **Edit the app** (Apps → enterfind → Edit) and change two lines of the `postgres` service. The path inside the container is a different one, too:

   ```yaml
       image: pgvector/pgvector:pg18
       volumes:
         - /mnt/tank/apps/enterfind/postgres18:/var/lib/postgresql
   ```

   Saving starts the app on the new database. Log in, check that your data sources are there, and continue with [Enable it](semantic-search.md#2-enable-it).

To go back, undo the edit of step 5. Whatever changed since the move is then missing. Delete the old `postgres` dataset when you no longer need it, and include `postgres18` in your snapshot and replication tasks.

## Its own IP address and HTTPS

To give Enterfind its own LAN address with HTTPS, run a reverse proxy in the app on a **macvlan** network. Three things to know about macvlan:

- **The NAS cannot reach that address itself.** Other machines on the LAN can; test from one of them.
- **Give the container a fixed `mac_address`.** Otherwise every update gives it a new MAC address, and other machines keep sending to the old one until their ARP caches expire.
- **Restrict the network's `ip_range`** to that one address (`192.168.1.50/32`), so Docker never hands out another address in your LAN.

The [Traefik reference stack](installation.md#compose-traefik-reference-stack) shows the Traefik side with Let's Encrypt through a Route53 DNS challenge. On TrueNAS:

- **A read-only Traefik container cannot take inline `configs: content:`.** Compose then refuses the app. Keep the route file in a dataset and give it as `configs: … file: /mnt/…`.
- **The AWS keys can't come from `*_FILE` variables.** Traefik's Route53 provider reads only `AWS_HOSTED_ZONE_ID` that way. Put the keys in an INI-style credentials file in the `secrets` folder and point `AWS_SHARED_CREDENTIALS_FILE` at it. Without it the log says *no EC2 IMDS role found*.
- **Set `AWS_HOSTED_ZONE_ID`** if the provider cannot find the zone by itself.
- **If your LAN DNS answers for the name itself** (a local override pointing at the macvlan address), set `dnschallenge.resolvers` to public resolvers such as `1.1.1.1:53`. Otherwise the challenge looks at the local answer.

## Logs

The TrueNAS UI shows each container's Docker log (Apps → enterfind → Logs); with `logging: none` Enterfind's is empty there, and its log is in the `logs` dataset as described in [Operations](operations.md#reading-the-logs).

**See also:** [Installation](installation.md) · [Semantic Search](semantic-search.md) · [Data Sources](datasources.md) · [Operations](operations.md) · [ARM Hardware Compatibility](arm-hardware.md)
