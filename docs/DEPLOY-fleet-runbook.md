# Deploy / update runbook — main + all worker nodes

The canonical "how do I push new code live" for every box. **Read this before updating any node.**

## TL;DR

| Node | What it is | Update command | Run from |
|------|-----------|----------------|----------|
| **main** | server VM `100.67.109.13` (x86) | `cd ~/manga-src && git pull && docker build -f deploy/Dockerfile -t manga-utils:local . && docker compose -f ~/manga/docker-compose.yml up -d --force-recreate manga-utils` | SSH the VM |
| **node-1** | Orange Pi 5 Plus `100.123.37.80` (**arm64**) | `cd /root/manga-src/deploy/worker && git pull && docker compose up -d --build manga-worker` | SSH node-1 |
| **node-3 w1/w2** | Lenovo M720q LXCs 301/302 (x86) | `cd /root/manga-src/deploy && ./mu-lxc-fleet.sh update` | SSH the **PVE host** `100.86.80.89` |

## The one rule: workers run a LOCALLY-BUILT image — never `pull`

The worker image `nake1/manga-utils:latest` is **built in place** on each node (`docker compose up -d --build`).
The registry copy is **stale** (months old) and starts in **server mode**, serving the web-UI HTML on `:8790`.

**Do NOT update a worker with `docker compose pull`.** Symptoms if you do:
- main's Workers screen shows the node **Offline** with `Unexpected JSON token at offset 0: Expected '{' but had '<' ... <!doctype html>` (the worker port is now serving HTML, not the worker JSON API).
- `docker ps` still says the container is "healthy" (the health check passes in server mode), which is misleading.

The correct update is always a **rebuild** (`--build`). On node-1, `pull` additionally fails outright with
`no matching manifest for linux/arm64/v8` — there is no arm64 image in the registry, which is the signal
that the Pi must build locally.

### Recovery if a worker got `pull`-ed by mistake
The previous good image survives as a **dangling** image. Either rebuild (preferred):
```bash
cd /root/manga-src/deploy/worker && git pull --ff-only && docker compose up -d --build manga-worker
```
or roll back to the dangling image: `docker images -a` to find it, `docker tag <id> nake1/manga-utils:latest`,
then `docker compose up -d --force-recreate manga-worker`.

## node-3 (Lenovo M720q) specifics

- **PVE host:** Tailscale `100.86.80.89` (hostname `pve`), LAN `192.168.10.196`. SSH `ssh root@100.86.80.89`.
- Workers are **CT 301 (node-3-w1)** and **CT 302 (node-3-w2)**; SMB is CT 310.
- Update all workers from the host (no per-CT login) with `deploy/mu-lxc-fleet.sh` (drives CTs via `pct exec`):
  ```bash
  ssh root@100.86.80.89
  cd /root/manga-src/deploy
  ./mu-lxc-fleet.sh update        # git pull + rebuild manga-worker + up, on CT 301 and 302
  ./mu-lxc-fleet.sh update 302    # just one CT
  ./mu-lxc-fleet.sh restart       # bounce the stack without rebuilding
  ./mu-lxc-fleet.sh ps            # container status on all
  ./mu-lxc-fleet.sh logs 301 200  # last 200 log lines from CT 301
  ```
- Do **not** SSH the worker LXCs (`100.89.75.60` / `100.91.104.19`) and update them by hand unless the host
  is unreachable; if you must, run the rebuild (`git pull --ff-only && docker compose up -d --build manga-worker`),
  **not** a pull.

## Egress (Mullvad-via-Tailscale) survives a restart

Each worker's exit is pinned at the **node/tailscale** level, not in the `manga-worker` container, so a
`--build`/recreate or `restart` keeps the same exit IP. To check before/after, read `GET /api/workers`
(`egressIp` + `exitCity` per worker). Current pins: node-1 = `was`, node-3-w1 = `sjc`, node-3-w2 = `lax`.
Only a host reboot or a `tailscale set --exit-node=...` change moves the egress.

## Verify after any update

```bash
curl -s http://100.67.109.13:8080/api/version      # main: "commit" == pushed SHA
curl -s http://100.67.109.13:8080/api/workers       # each worker online=true, egressIp set
```
A worker serving HTML on `:8790` (see the "never pull" section) means it was pulled, not built — rebuild it.
