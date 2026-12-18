# HYDRA panel adaptation

HYDRA Core 1.1.10.

This directory adapts the stock Pterodactyl panel v1.15.3 so it can drive **HYDRA Core** as
its node daemon instead of Wings. It contains **no vendored panel** - the panel is 12 MB and
1494 files, so the adaptation ships as five unified diffs plus the contract that documents
what the panel actually requires of the daemon.

```
panel/
  DAEMON_CONTRACT.md   what the panel demands of the daemon, with file:line evidence
  README.md            this file
  patches/             01..05, one per concern, each applies to a pristine v1.15.3 tree
  patches/VERIFICATION.txt   proof that every patch applies cleanly (git apply --check)
```

The panel itself is not vendored here. `work/` (a scratch clone used to build the patches)
is gitignored and is recreated on demand by the regeneration recipe at the end of this file.

Read `DAEMON_CONTRACT.md` first. It answers, from panel source, the five open questions in
`docs/API_CONTRACT.md` §7 and lists the behaviours that would break a node silently
(CORS preflight on `/api/system`, the websocket `stats` arg being a JSON string, the JWT being
signed with the node token rather than `APP_KEY`, and so on).

---

## Prerequisites

HYDRA Core itself runs *inside* a Pterodactyl container. The panel runs wherever you host it.
Use Pterodactyl's own requirements for the panel host:

- A web server (nginx is what Pterodactyl documents), PHP-FPM.
- **PHP 8.3** with the extensions Pterodactyl lists. `composer.json:20` allows
  `^8.2 || ^8.3`; Pterodactyl's own docs target 8.3.
- **MariaDB 10.4+** (or MySQL 8) for the panel database.
- **Redis** (optional but recommended for queues/cache as Pterodactyl documents).
- Composer 2 and, only if you build assets yourself, **Node >= 22**
  (`package.json:4`) - the release tarball ships pre-built assets, so this is usually not
  needed.
- A TLS-terminating reverse proxy for the panel. The panel treats a secure panel as a hard
  requirement for node connectivity (see the node form's warning,
  `resources/views/admin/nodes/new.blade.php:74-78`), and the daemon's own CORS header is
  built from the panel URL (`DAEMON_CONTRACT.md` §5.1).

Follow <https://pterodactyl.io/panel/1.0/getting_started.html> for the base install, then
apply the patches below. Nothing in this adaptation changes the install procedure.

---

## Applying the patches

Start from a **clean Pterodactyl v1.15.3 tree** (git clone or release tarball). The patches
were generated against commit `8fd1225e316c52b2b98a8706e3c35b5ecae01925` (tag `v1.15.3`).

```bash
cd /var/www/pterodactyl
git rev-parse HEAD        # must be 8fd1225e316c52b2b98a8706e3c35b5ecae01925

for p in 01-hide-unsupported 02-node-health 03-startup-not-editable \
         04-backups-local-only 05-brand-hydra; do
    git apply --check "/path/to/panel/patches/$p.patch" \
      && git apply "/path/to/panel/patches/$p.patch" \
      && echo "applied $p"
done
```

Each patch is independent and applies cleanly to a pristine tree on its own; they are also
verified to apply **in sequence** in the order above. `git apply` may be swapped for
`patch -p1 < …` if you are not in a git checkout.

After applying:

```bash
# if config/app.php or config/pterodactyl.php were changed (patches 02 and 05):
php artisan config:clear
php artisan view:clear

# only if you changed anything under resources/scripts/ - the release ships built assets:
yarn install --frozen-lockfile
yarn build:production
```

> Patches 01, 03 and 05 touch `resources/scripts/**` and `public/themes/pterodactyl/css/`.
> If you build from source, run `yarn build:production`. If you are on the release tarball,
> the PHP/blade changes take effect immediately but the React changes do **not** until you
> rebuild. Note also the lesson in the co-located `LESSONS.md`: if the panel sits behind
> Cloudflare, version the asset URL or purge the cache, otherwise browsers keep running the
> old JS.

### What each patch does

| Patch | Concern |
|---|---|
| `01-hide-unsupported` | Removes everything the core cannot provide: the per-server **Databases** tab and its client/admin routes, client **SFTP** details and account SSH-key management, client **allocation editing** (create / delete / make-primary / notes) leaving the list read-only, the **Docker image** control (client Startup tab, admin startup page, new-server form), **egg install-script** controls (the "Skip Egg Install Script" checkbox and the client Reinstall box), and the admin **server transfer** box and its route. |
| `02-node-health` | Matches `/api/system` handling to what the core returns: drops the "Latest: (Wings release)" comparison, which is meaningless for HYDRA and shows `error` when the Pterodactyl CDN is unreachable, and disables the telemetry job by default so the panel no longer makes a `?v=2` call it cannot answer. |
| `03-startup-not-editable` | The invocation belongs to the host egg: the admin "Startup Command" box becomes read-only, and the new-server form derives `startup` from the egg instead of letting an operator type it. The value still flows to the core in `settings.invocation`. |
| `04-backups-local-only` | Keeps only the local (`wings`) backup adapter. Removes the S3 disk and its presigned-upload settings, pins the default and the daemon requests to `wings`, and drops the S3 branches from download/delete/restore. |
| `05-brand-hydra` | Replaces Pterodactyl branding: application name default, page titles, the login logo asset, the admin footer, the theme/mask colours, the React `primary` palette and the admin theme accent CSS. |

---

## Creating the node so it points at HYDRA Core

HYDRA Core listens on a TCP port inside its container and authenticates the panel with a
bearer token. Two things have to line up: a **network path** from the panel to the core's
port, and the **token**.

### 1. Make the core's port reachable from the panel

`Node::getConnectionAddress()` is `scheme://fqdn:daemonListen`
(`app/Models/Node.php:134-137`), so everything the panel does uses the FQDN and Daemon Port
you enter in the node form. The core must be listening on that same port
(`api.port` in the `POST /api/update` payload is `daemonListen`, `app/Models/Node.php:151`).

Pick whichever fits your deployment, but be explicit about it because this is the step that
most often makes a node look dead:

- **Public port** - forward/expose the core's listen port on the host and use the host's
  FQDN. Simplest; keep the panel's `scheme` consistent with whether you terminate TLS.
- **Reverse proxy** - put nginx in front of the core with a real certificate and enter that
  hostname. Set the panel node to `https` and note that TLS is **verified** in production
  (`app/Repositories/Wings/DaemonRepository.php:54`).

A self-signed certificate, an HTTP node on an HTTPS panel, or a port only reachable from
inside the host will all produce a permanently red node with no useful error.

### 2. Create the node

1. **Locations** → create one if you have none (the node form requires it).
2. **Nodes → Create New** and fill in:
   - **FQDN** - the host that reaches the core (see above). An IP is only accepted for an
     HTTP node (`resources/views/admin/nodes/new.blade.php:60`).
   - **Communicate Over SSL** - `https` only if the core's port presents a certificate the
     panel trusts.
   - **Daemon Port** - the port the core listens on. Must equal the core's configured listen
     port.
   - **Daemon Server File Directory** - irrelevant to the core (it works under its volume);
     leave the default.
   - **Total Memory / Disk** - node capacity used by the panel's own allocation maths.
   - **Daemon SFTP Port** - irrelevant; SFTP is not supported. Leave the default.
3. **Create Node**, then create at least one **Allocation**. The panel needs an allocation to
   attach a server to (`ServerCreationService` requires `allocation_id`), and it uses the
   allocation's IP and port for the `{{SERVER_IP}}` / `{{SERVER_PORT}}` substitution it shows
   in the panel. The core's real listen port comes from its own environment, not from here.

### 3. Give the core its token

The panel generates a node token at creation but only ever pushes it to the daemon via
`POST /api/update`, which is sent **when you save the node's Settings - not at creation**
(`DAEMON_CONTRACT.md` Q3). That is a chicken-and-egg problem: the core rejects an
unauthenticated `POST /api/update`, so the panel cannot bootstrap it.

Do this once, by hand:

1. Open the node → **Configuration** tab. It renders the full config with the **plaintext
   token** (`$node->getYamlConfiguration()`,
   `resources/views/admin/nodes/view/configuration.blade.php:38`; the token comes from
   `app/Models/Node.php:148`).
2. Put that token into the core's `hydra-config.json` as the node token, and set the core's
   listen port to match the node's Daemon Port.
3. Restart the core. From here the panel can authenticate, so `POST /api/update` works
   normally.
4. Open the node → **Settings** → **Save Changes** once. This pushes the token, the panel URL
   (as `remote`) and the rest of the node configuration to the core
   (`app/Services/Nodes/NodeUpdateService.php:56`). The core should persist `remote` - it is
   the panel origin it must echo back in `Access-Control-Allow-Origin`.

> If you ever use **Reset Daemon Master Key**, save the node settings while the core is
> online. `NodeUpdateService` keeps the new token in the database even if the daemon call
> fails (`:57-76`), so a failed push leaves panel and core permanently disagreeing with no
> way to re-read the token from the panel.

### 4. Create a server

**Servers → Create New**. Pick a Nest and an Egg, an owner, the node and its primary
allocation, and the memory/CPU/disk limits - the core reads those from
`GET /api/remote/servers/{uuid}` when it starts the instance. On create the panel calls
`POST /api/servers` (`app/Services/Servers/ServerCreationService.php:97`) and marks the server
`installing`. The console clears when the core emits the websocket `install completed` event
**and** posts the install result to `/api/remote/servers/{uuid}/install`
(`DAEMON_CONTRACT.md` Q4).

---

## Verification checklist

After patching and creating the node:

- [ ] **Nodes** list shows a green heartbeat and `v<version>` on hover. If it is red while
      `curl -H 'Authorization: Bearer <token>' https://<node>/api/system` succeeds from the
      panel host, the problem is the CORS preflight, not the core (`DAEMON_CONTRACT.md` §5.1).
- [ ] Node **About** shows a version, an OS string, a CPU-thread count and a kernel release.
- [ ] No **Databases** tab in the server UI, no **Network** create/delete buttons, no SFTP
      block under **Settings**, no Docker image selector under **Startup**.
- [ ] Server console connects, prints `auth success`, shows output and live stats, and the
      power buttons move the state through `offline → starting → running → stopping`.
- [ ] A backup can be created, downloaded, restored and deleted.

---

## Known limitations

1. **No vendored panel, and patches are against v1.15.3 only.** Applying them to another
   panel version will need adjustment; regenerate with the method below.
2. **Client-side allocation editing is removed but the panel still reads allocations from its
   own database, not from the core.** `docs/API_CONTRACT.md` §6.4 asks for the ports the core
   reports (`configuration.allocations` in `GET /api/servers/{uuid}`) to be shown read-only.
   That needs a new panel endpoint that proxies the daemon response; the patch instead leaves
   the panel's own allocation list in place and labels it read-only. **Doing it properly is
   follow-up work** - the core's reported allocations are currently not surfaced anywhere in
   the UI.
3. **`docker_image` is still stored.** Pterodactyl's server validation requires a non-empty
   `image` (`app/Models/Server.php:172`), so patch 01 hides the field but keeps a hidden input
   carrying the egg's first image. It has no effect on how the core runs the instance.
4. **The per-server "Reinstall" action is retained for admins**, reworded to describe the
   core's install (ensure the JVM, fetch the jar, write `eula.txt`/`server.properties`) rather
   than egg install scripts. The client-side Reinstall box is removed.
5. **Node-level SFTP port and Mounts remain.** They are inert with the core: the core has no
   SFTP server and ignores mounts. Removing them would require touching DB columns/defaults,
   which is out of scope for a patch set.
6. **Telemetry is off by default** after patch 02. If you want it, the core has to answer
   `GET /api/system?v=2` with the Wings extended shape including a `docker` block.
7. **S3 backups are gone by design** (patch 04). Existing backup rows whose `disk` is `s3`
   will fail to download or restore; delete them.
8. **The scratch clone is not shipped.** Recreate `panel/work` with the recipe below if you
   need to change a patch; it is gitignored and never committed.

---

## Regenerating the patches

The patches are plain `git diff` output. To change one:

```bash
cp -r /path/to/pristine/pterodactyl panel/work        # include .git
cd panel/work
# ...edit the files for one concern only...
git diff > ../patches/NN-short-name.patch
git checkout -- .                                     # back to pristine
git apply --check ../patches/NN-short-name.patch      # prove it applies
```

Keep each concern in its own patch and leave unrelated lines untouched so the diffs stay
reviewable.
