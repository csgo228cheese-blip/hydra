# HYDRA Core - daemon API contract

HYDRA Core 1.1.10.

The core implements the **Wings daemon API** (v1.13.6). This is the interface between the core
and the adapted Pterodactyl panel (`panel/`). Claims marked *verified* were read from source,
with the path given so it can be re-checked; `reference/wings/` is authoritative for anything
not repeated here, and `panel/DAEMON_CONTRACT.md` is the panel-side extraction (what the panel
actually calls and reads, with `file:line` for every claim).

## 1. Roles and authentication

| Direction | Transport | Credential |
|---|---|---|
| Panel → core | `http(s)://<node-fqdn>:<listen-port>` | `Authorization: Bearer <node token>` |
| Panel → core (websocket) | `GET /api/servers/{uuid}/ws?token=<jwt>` | JWT, HS256, **signed with the node token** |
| Panel → core (files, backups) | signed, expiring URLs handed to the browser | signature + expiry in the query |

The node token arrives in `POST /api/update` and is persisted in `hydra-config.json`
(*verified*: `wings/router/router_system.go:135-190`). The websocket JWT is signed with that
same token - not with the panel's `APP_KEY` (*verified*: `wings/config/config.go:475-481`,
`_jwtAlgo = jwt.NewHS256([]byte(c.Token.Token))`). It carries `server_uuid`, `user_uuid`,
`permissions` and `exp` (*verified*: `wings/router/websocket/websocket.go:220-260`).

The node health check is a **browser-side** request, not a server-side one: the admin's browser
calls `GET /api/system` on the daemon origin every 10 s with the bearer token and a 5 s timeout,
and reads only `version` (`resources/views/admin/nodes/index.blade.php:53,79-105`). Two
consequences: the daemon must answer **CORS preflight** (`OPTIONS`) for that origin, and it must
not require cookies or a session (*verified*: `wings/router/router.go:68`,
`middleware.SetAccessControlHeaders()`).

## 2. Endpoint map

Unauthenticated, signed-URL only (*verified*: `wings/router/router.go:87-91`):

| Method | Path | Purpose |
|---|---|---|
| GET | `/download/backup` | stream a backup to the browser |
| GET | `/download/file` | stream a file to the browser |
| POST | `/upload/file` | receive an uploaded file |
| GET | `/api/servers/{uuid}/ws` | console + stats websocket |

Node-level, bearer token required (*verified*: `router.go:103-109`):

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/update` | panel pushes node configuration + token |
| GET | `/api/system` | node/system info; `?v=2` for the extended shape (telemetry only) |
| GET | `/api/servers` | every instance known to this node (no panel screen calls it) |
| POST | `/api/servers` | create an instance and start installation |
| POST | `/api/transfers`, DELETE `/api/transfers/{uuid}` | transfer bookkeeping |
| POST | `/api/deauthorize-user` | revoke a user's ws sessions |

Per-instance (*verified*: `router.go:113-158`):

| Method | Path | Purpose |
|---|---|---|
| GET / DELETE | `/api/servers/{uuid}` | read state/utilization, or destroy |
| GET | `/api/servers/{uuid}/logs?size=N` | tail the console log → `{"data":[...]}` |
| POST | `/api/servers/{uuid}/power` | `{"action":"start\|stop\|restart\|kill","wait_seconds":30}` |
| POST | `/api/servers/{uuid}/commands` | `{"commands":["say hi"]}` |
| POST | `/api/servers/{uuid}/install` \| `/reinstall` | run/re-run installation |
| POST | `/api/servers/{uuid}/sync` | re-fetch configuration from the panel |
| POST | `/api/servers/{uuid}/archive` | archive bookkeeping (called by the panel) |
| POST | `/api/servers/{uuid}/ws/deny` | `{"jtis":[...]}` deny websocket tokens |
| POST / DELETE | `/api/servers/{uuid}/transfer` | transfer lifecycle (removed from the UI by our patch) |

Files (`/api/servers/{uuid}/files/…`): `GET contents`, `GET list-directory`, `PUT rename`,
`POST copy`, `POST write`, `POST create-directory`, `POST delete`, `POST compress`,
`POST decompress`, `POST chmod`, `GET/POST/DELETE pull`. Directory listings and compress calls
must emit the nine-key `Stat` shape of `wings/server/filesystem/stat.go`, with timestamps the
panel can parse (`Carbon::parse` - send real values, never empty strings). `contents` must send
an accurate `Content-Length`, or the panel's editor truncates the file.

Backups (`/api/servers/{uuid}/backup`): `POST` create, `POST /{backup}/restore`,
`DELETE /{backup}`.

## 3. Response shapes the panel parses

`GET /api/servers/{uuid}` and each element of `GET /api/servers` (*verified*:
`wings/server/server.go:372-391`, `wings/server/resources.go:14-27`):

```json
{
  "state": "running",
  "is_suspended": false,
  "utilization": {
    "state": "running",
    "memory_bytes": 0,
    "memory_limit_bytes": 0,
    "cpu_absolute": 0.0,
    "network": { "rx_bytes": 0, "tx_bytes": 0 },
    "uptime": 0,
    "disk_bytes": 0
  },
  "configuration": { "uuid": "…", "meta": {"name": "…", "description": "…"},
                     "suspended": false, "invocation": "java -jar server.jar",
                     "skip_egg_scripts": false, "environment": {}, "allocations":
                     {"force_outgoing_ip": false, "default": {"ip": "0.0.0.0", "port": 25565},
                      "mappings": {"0.0.0.0": [25565]}},
                     "build": { "memory_limit": 0, "swap": 0, "io_weight": 500,
                                "cpu_limit": 0, "threads": null, "disk_space": 0 },
                     "labels": {}, "container": {"image": "…"},
                     "egg": {"id": "…", "file_denylist": []} }
}
```

`utilization` fields are *verified* in `wings/environment/stats.go:4-30` plus `disk_bytes` and
`state` in `wings/server/resources.go:14-27`; `uptime` is milliseconds. The panel reads only
`state` and `utilization.{memory_bytes,cpu_absolute,disk_bytes,network.*,uptime}`
(`app/Transformers/Api/Client/StatsTransformer.php:20-30`) and never reads `configuration` - but
the shape is kept because Wings emits it.

`GET /api/system` without `?v=2` returns exactly
`{"architecture","cpu_count","kernel_version","os","version"}`
(*verified*: `wings/router/router_system.go:32-44`).

`POST /api/servers/{uuid}/power` accepts `start|stop|restart|kill`, clamps `wait_seconds` to
`0..300` (default 30), dispatches the action on a background thread and answers
**`202 Accepted`** with no body. A suspended instance answers `400` with `{"error": …}`
(*verified*: `wings/router/router_server.go:53-105`).

`POST /api/update` answers `{"applied": true}` (*verified*: `router_system.go:130-190`) and the
panel only checks for 2xx: it sends it when an admin saves node settings, never at creation
(`app/Services/Nodes/NodeUpdateService.php:33-79`).

Server configuration is **pulled from the panel by the core** when an instance starts:
`GET /api/remote/servers/{uuid}` → `{"settings": {…}, "process_configuration": {…}}`
(*verified*: `wings/remote/types.go:50-53`). `process_configuration.stop` (`{"type":"command"|
"signal","value":"…"}`) must be honoured: it is the platform saying how a graceful stop is
performed.

`GET /api/remote/servers` is **paginated** (`wings/remote/servers.go:195`): the core walks
`current_page`/`last_page`.

## 4. Websocket protocol

Connect to `/api/servers/{uuid}/ws?token=<jwt>`; then every frame is
`{"event": "<name>", "args": [...]}` (*verified*: `wings/router/websocket/message.go`,
`websocket.go:340-510`).

Client → core:

| Event | Args | Meaning |
|---|---|---|
| `auth` | `[jwt]` | first frame; must precede anything else |
| `set state` | `["start"\|"stop"\|"restart"\|"kill"]` | power action from the console UI - the interface's `PowerButtons` sends this over the socket rather than calling a REST route, so an unhandled `set state` is a dead power button; the action is checked against `control.start`/`control.stop`/`control.restart`, and one exclusive action at a time (a `kill` deliberately passes that lock, because forcing a stuck server is when it must not stand in the way) |
| `send command` | `["<line>"]` | write a line to the server's stdin |
| `send logs` | - | replay recent console output |
| `send stats` | - | emit a `stats` frame immediately |

**Where the log comes from, and when.** Wings answers `send logs` only while the environment is running,
and pushes nothing on connect; the interface clears its terminal and asks as soon as it is connected, so
that request is the only source of the console's history. This core does the same, with one deliberate
delta: it answers the request for a stopped server too, with the lines that server printed before it
stopped, because reading why it stopped is the first thing an operator wants. A server that has never
started answers with one line saying so, rather than leaving the interface's spinner turning.

**The socket follows the runtime, not the object it authenticated with.** A server's runtime object is
replaced whenever an operator changes a setting (the Java version, the memory, the jar) and the server is
started again. A socket that kept the object from its `auth` went deaf at that moment - its console stopped
printing and its power buttons kept the last state they had heard, so a running server showed a dead Stop
button until the page was reloaded. This core re-subscribes to the current runtime and re-reads the state
from it, so the page stays live across a swap.


Core → client:

| Event | Args | Meaning |
|---|---|---|
| `auth success` | - | jwt accepted; listeners registered |
| `status` | `["running"]` | current state, on auth and on every change |
| `console output` | `["<line>"]` | one line of child stdout/stderr |
| `stats` | `["<json string>"]` | **a JSON-encoded string**, not an object; the same utilization object as the REST API (*verified*: `websocket.go:425-428`) |
| `daemon message` | `["<text>"]` | core speaking to the operator |
| `daemon error` | `["<text>"]` | core-level error |
| `install started`, `install completed` | - | installation progress the panel's install listener waits for |
| `backup completed:<uuid>` | `["<json string>"]` | suffixed event name; the arg is a JSON string |
| `jwt error`, `token expiring`, `token expired`, `throttled` | - | token lifecycle |

Installation is only considered finished when **both** happen: the websocket frames above and
a `POST /api/remote/servers/{uuid}/install` from the core to the panel. The panel does not poll
the daemon after `POST /api/servers` (`app/Services/Servers/ServerCreationService.php:147`).

Websocket permissions: `websocket.connect` to connect (scope `websocket`) and `control.console`
to send a command; a server owner carries `["*"]`, which matches every non-`admin.*` claim
(*verified*: `wings/router/tokens/websocket.go:116-121`, `app/Models/Permission.php:18-19`).

## 5. Calls the core makes to the panel

The panel's remote API must stay reachable with the node token (*verified*:
`pterodactyl/routes/api-remote.php`):

| Method | Panel path | When |
|---|---|---|
| GET | `/api/remote/servers` | boot: discover this node's instances, paginated |
| POST | `/api/remote/servers/reset` | boot: reset stale states |
| GET | `/api/remote/servers/{uuid}` | start/sync: settings + process configuration |
| POST | `/api/remote/servers/{uuid}/install` | installation finished (successful or not) |
| POST | `/api/remote/activity` | batched activity log |
| GET / POST | `/api/remote/backups/{backup}` | backup upload URLs / status |
| POST | `/api/remote/backups/{backup}/restore` | restore status |

## 6. Intentional deltas from stock Wings

The core is Wings-shaped, not Wings. The panel adaptation must assume the following and must
not rely on the corresponding Wings behaviour:

1. **No Docker.** No container images, no pulls, no `container.image` semantics.
   `POST /api/servers` creates a directory and installs a jar; it never creates an environment.
2. **No egg install scripts.** Installation means: ensure the JVM, fetch the requested server jar
   with a checksum, write `eula.txt` and `server.properties`. `skip_egg_scripts` is effectively
   always true.
3. **No SFTP.** It is a host-level service (a separate daemon, an account, a port) that we do not
   get without root. The panel hides it (patch `01-hide-unsupported`).
3a. **Databases are MySQL over the network, or a MariaDB the core runs itself.** By default the core does
   exactly what upstream's panel does: it connects to the MySQL or MariaDB host named in
   `hydra-config.json` as an account that may create databases and users, and issues `CREATE DATABASE` /
   `CREATE USER` / `GRANT` / `ALTER USER` / `DROP`. The alternative is `"mode": "local"` in that section,
   for an installation with no database host to point at: the core then keeps a MariaDB 11.4.14 **bintar**
   of its own under `runtime/db/`, downloaded from `archive.mariadb.org` and verified against the
   `sha256sums.txt` next to it, under an administrator account whose password is sealed in
   `hydra-config.json`. That mode is opt-in because it is not free: the download is about 343 MB, the
   unpacked installation about 1.1 GB and the daemon about 87 MB resident, so it is only ever started by
   the first database a server asks for (never at boot), and it is refused outright on a platform MariaDB
   publishes no tarball for (anything but x86_64 Linux). With neither a host nor `local` configured,
   `feature_limits.databases` is 0, the interface hides the screen, and the endpoint says why - rather than
   offering something that cannot work. Either way a database goes with the server that owned it (see
   `/api/client/servers/{id}` in `API.md`), and one that could not be dropped at the time is listed on the
   administration page with the way to finish the job.
4. **Allocations are operator-declared.** The container's reachable ports come from the host's
   allocation list, which is not visible inside the container. The operator declares them in
   `hydra-config.json`; the core reports them back and the panel shows them read-only.
5. **The invocation belongs to the host.** `invocation` reflects the host egg's command line;
   the panel must not offer to edit it (patch `03-startup-not-editable`). Child command lines are
   built by the core from memory/CPU/jar settings.
6. **State is local JSON.** `runtime/state.json`, atomic writes, per-entry recovery; a failed
   write rolls back in memory and never leaves memory and disk disagreeing.
7. **Backups are local.** The `wings` (local) adapter only; S3 adapters are out of scope
   (patch `04-backups-local-only`).
8. **Graceful stop honours `process_configuration.stop`** (`command` or `signal`): a child is asked to stop
   on its stdin, then signalled, then killed. The core itself is stopped the same way the host asks - the
   hosting panel's Stop is a `stop` line on the *container's* stdin, or a signal - so the core reads its own
   stdin and, on that command, stops every server it started (each one asked to stop rather than killed) and
   then ends its own process. A core that does not read its stdin cannot be stopped at all: Wings holds the
   power lock for ten minutes and then SIGKILLs the container, and every attempt after that is refused with
   "another power action is currently being processed". A server taken over from a previous core is left
   running - it is not this core's to end.

9. **A server's state follows its process, never the pipe.** It reads `offline` when the process this core
   started exits, not when the last writer of its output lets go: a grandchild that inherits that output (a
   wrapper script, a launcher that execs the real server, something a mod spawns) keeps the pipe open after the
   server itself is gone, and the panel would otherwise call a dead server `stopping` - and refuse to start it - 
   for as long as that process lives. Output is drained by its own patient thread.

10. **The grace is ten minutes**, the window Wings gives a container, because a stop is a request to save and
    shut down and a world cut mid-save is damaged; a save of a just-generated small world was measured at
    fifteen seconds. Impatience is answered by `kill`, not by a short window. When the core itself ends, its
    servers are stopped *together* rather than in turn, so the host's own window covers all of them at once.

## 7. The client API

The core *is* the panel, so the interface's own client API (`/api/client/…`) is served on the same
port and is available to scripts: an account creates a key on its account screen, and the key is
sent as `Authorization: Bearer <key>` instead of a session cookie. A key carries its account's
rights, is stored only as a digest of its secret, may be pinned to addresses or CIDR ranges, is rate
limited per key, and stops working the moment it is revoked. It may not change the account's
password, email or two-factor settings, nor create or delete keys.

`docs/API.md` is the map: every endpoint, the error shape, and recipes. `tools/hydra-api.ps1` is a
small PowerShell client over the same calls.