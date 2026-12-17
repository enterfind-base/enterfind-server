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
| `postgres` | `568:568` (the `apps` user) | `700` | `/var/lib/postgresql/data` | the database: the index, face data, settings |
| `logs` | `PUID:PGID` | `750` | `/app/logs` | Enterfind's log files |
| `home` | `PUID:PGID` | `750` | `/home/enterfind` | downloaded vision models (`~/.enterfind/models`) |
| `secrets` (a folder is enough) | `root` | `711` | – | the database password and `.env` file, each readable only by its container's user |

**Set the ACL type to POSIX when you create each dataset** (Dataset Preset *Generic*, then under Advanced: ACL Type *POSIX*, ACL Mode *Discard*). A dataset created under one shared over SMB inherits NFSv4 ACLs in `restricted` mode, and there PostgreSQL's start-up `chown` and `chmod` fail.

Pick a dedicated TrueNAS user for the app process, for example `enterfind` with uid 3000, and use its uid as `PUID`. `PGID` is the group that may read your shares (next section).

The `home` dataset matters when the container runs with dropped capabilities, as in the example below: the image's home folder belongs to uid 998, and without `CAP_DAC_OVERRIDE` the start-up script cannot hand it to `PUID`, so the vision treatments fail with *Failed to download the built-in model*. Mounting a dataset there also keeps the models across updates.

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
- **`/tmp` in memory.** Treatments copy items to temporary files while they process them: the vision treatments and OCR up to 25 MB each, Content without a limit for some formats such as images. A `tmpfs` keeps those copies off the disk; its `size` is then the largest file Content can handle, and it counts against the container's memory limit. Give it `exec`: Docker mounts a tmpfs `noexec` by default, and ONNX Runtime, which runs object detection and the face treatments, loads its library from `/tmp`.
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
    deploy: {resources: {limits: {memory: 3g}}}
    logging: {driver: none}
    restart: unless-stopped

  postgres:
    image: postgres:16-alpine
    user: "568:568"
    environment:
      POSTGRES_DB: enterfind
      POSTGRES_USER: enterfind
      POSTGRES_PASSWORD_FILE: /run/secrets/pg-password    # the same password as DB_PASSWORD
    volumes:
      - /mnt/tank/apps/enterfind/postgres:/var/lib/postgresql/data
      - /mnt/tank/apps/enterfind/secrets/pg-password:/run/secrets/pg-password:ro
    restart: unless-stopped
```

Make `secrets/pg-password` owned by `568:568` and `secrets/enterfind.env` by `root`, both mode `400`. Then open `http://<nas>:8080` and add a data source for each mounted share.

## Updates

When a newer `latest` image is published, TrueNAS shows **Update available** on the app and raises an alert. *Update* pulls the image and recreates the containers. Compose itself never pulls an image it already has, so without that step the app keeps running the cached one.

[Watchtower](installation.md#automatic-updates-watchtower) is not a good fit here: it needs the Docker socket, and it replaces containers behind TrueNAS's back. Read [Upgrading and rolling back](operations.md#upgrading-and-rolling-back) before updating; a snapshot of the `postgres` dataset taken just before is the quickest rollback.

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

**See also:** [Installation](installation.md) · [Data Sources](datasources.md) · [Operations](operations.md) · [ARM Hardware Compatibility](arm-hardware.md)
