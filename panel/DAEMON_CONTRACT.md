# HYDRA Core - what the Pterodactyl panel actually requires of the daemon

HYDRA Core 1.1.11.

**Scope.** This document is the panel-side counterpart to `docs/API_CONTRACT.md`. It was
extracted by reading the **unmodified Pterodactyl panel v1.15.3** (`reference/pterodactyl/`,
commit `8fd1225e316c52b2b98a8706e3c35b5ecae01925`, tag `v1.15.3`) and the **Wings v1.13.6**
source (`reference/wings/`). Every claim cites `path:line`. Where a claim could not be
settled by reading source it is marked **UNVERIFIED** with what would settle it.

No PHP was executed, no database was touched, no `composer install` was run. Everything below
is static reading. That matters for the few runtime questions (column defaults, seeded
permissions) that are called out as such.

---

## 1. The panel's daemon client classes

All panel→daemon HTTP goes through a small set of classes. This is the complete list; if a
call is not made by one of these, the panel does not make it.

| Class | Direction | Endpoints it calls |
|---|---|---|
| `app/Repositories/Wings/DaemonRepository.php` | base class | Builds the Guzzle client: `Authorization: Bearer <node key>`, `Accept: application/json`, `Content-Type: application/json`, TLS verification on in `production` (`:54-63`), `base_uri` from `Node::getConnectionAddress()` (`:55`). |
| `app/Repositories/Wings/DaemonConfigurationRepository.php` | panel → daemon | `GET /api/system[?v=N]` (`:24`), `POST /api/update` (`:42-45`). |
| `app/Repositories/Wings/DaemonServerRepository.php` | panel → daemon | `GET /api/servers/{uuid}` (`:27-29`), `POST /api/servers` (`:47-52`), `POST /api/servers/{uuid}/sync` (`:68`), `DELETE /api/servers/{uuid}` (`:84`), `POST /api/servers/{uuid}/reinstall` (`:100-103`), `POST /api/servers/{uuid}/archive` (`:120-123`), `POST /api/servers/{uuid}/ws/deny` (`:157-160`). |
| `app/Repositories/Wings/DaemonPowerRepository.php` | panel → daemon | `POST /api/servers/{uuid}/power` with `{"action": "<start\|stop\|restart\|kill>"}` (`:27-30`). |
| `app/Repositories/Wings/DaemonCommandRepository.php` | panel → daemon | `POST /api/servers/{uuid}/commands` with `{"commands": [...]}` (`:27-31`). |
| `app/Repositories/Wings/DaemonFileRepository.php` | panel → daemon | `files/contents` (`:35`), `files/write` (`:64`), `files/list-directory` (`:86`), `files/create-directory` (`:109`), `files/rename` (`:133`), `files/copy` (`:157`), `files/delete` (`:180`), `files/compress` (`:204`), `files/decompress` (`:233`), `files/chmod` (`:260`), `files/pull` (`:278`+). |
| `app/Repositories/Wings/DaemonBackupRepository.php` | panel → daemon | `POST /api/servers/{uuid}/backup` (`:40-49`), `POST /api/servers/{uuid}/backup/{backup}/restore` (`:65-74`), `DELETE /api/servers/{uuid}/backup/{backup}` (`:90-93`). |
| `app/Repositories/Wings/DaemonTransferRepository.php` | panel → daemon | `POST /api/servers/{uuid}/transfer` (`:22-32`) - **removed by patch `01-hide-unsupported`**. |
| `app/Repositories/Wings/DaemonRevocationRepository.php` | panel → daemon | `POST /api/deauthorize-user` with `{"user": "...", "servers": [...]}` (`:20-22`). |

There is **no** panel code that calls the node-level `GET /api/servers`. A repository-wide
search for `'/api/servers'` returns only the POST (`DaemonServerRepository.php:47`) and the
per-server paths listed above. The node-level list endpoint exists in Wings
(`wings/router/router.go:106`) and is used by Wings itself only indirectly; the core still
has to expose it for contract completeness, but no panel screen will ever hit it.

---

## 2. The five questions

### Q1. Which fields of `GET /api/system` does the node health check read? Does it send `?v=2`?

**Short answer: only `version`, and no - the health check never sends `?v=2`. `?v=2` is used
only by the optional telemetry job.**

There are two distinct consumers.

**(a) The node list "heartbeat" - a browser-side cross-origin AJAX call.**
`resources/views/admin/nodes/index.blade.php:53` puts the daemon URL and the *decrypted node
token* into the row:

```
data-location="{{ $node->scheme }}://{{ $node->fqdn }}:{{ $node->daemonListen }}/api/system"
data-secret="{{ $node->getDecryptedKey() }}"
```

and `:79-105` polls it every ten seconds (`:103`) with a 5 s timeout (`:87`):

```js
$.ajax({ type: 'GET', url: $(element).data('location'),
         headers: { 'Authorization': 'Bearer ' + $(element).data('secret') },
         timeout: 5000 })
  .done(function (data) {
      $(element).find('i').tooltip({ title: 'v' + data.version });   // :90
```

So the health indicator needs **`200 OK` plus a JSON body with a `version` field**. Nothing
else is read. Failure (any non-2xx, timeout, CORS rejection) paints the node red (`:93-100`).

This is a **direct browser→daemon request**, not a panel-proxied one. It is therefore a
CORS preflight (see §5.1) - the single easiest way to make a healthy node look dead.

**(b) The node "About" page - panel-proxied.**
`resources/views/admin/nodes/view/index.blade.php:157` fetches
`/admin/nodes/view/{id}/system-information`, which is
`app/Http/Controllers/Admin/Nodes/SystemInformationController.php:28`:

```php
$data = $this->repository->setNode($node)->getSystemInformation();   // no $version argument
```

and returns (`:30-38`):

| Panel output | Daemon field |
|---|---|
| `version` | `version` |
| `system.type` | `Str::title($data['os'])` |
| `system.arch` | `architecture` |
| `system.release` | `kernel_version` |
| `system.cpus` | `(int) $data['cpu_count']` |

All five are `?? default`-guarded, so a missing field degrades to `''` / `'Unknown'` / `--` /
`0` rather than throwing. The dashboard JS reads exactly those (`index.blade.php:160-162`).

**(c) `?v=2` is telemetry-only.**
`app/Repositories/Wings/DaemonConfigurationRepository.php:24` appends `?v=` only when a
version is passed, and the only caller that passes one is
`app/Services/Telemetry/TelemetryCollectionService.php:61`
(`getSystemInformation(2)`). That collector reads `docker.version`, `docker.cgroups.*`,
`docker.containers.*`, `docker.storage.*`, `docker.runc.version`, `system.cpu_threads`,
`system.memory_bytes`, `system.os_type` (`:70-102`) and POSTs the result to
`https://telemetry.pterodactyl.io` (`:43`). It is scheduled only when
`config('pterodactyl.telemetry.enabled')` is true (`app/Console/Kernel.php:47-48,74`), and
the default is `true` (`config/pterodactyl.php:190`).

Consequence for the core: **`?v=2` is optional.** A core that returns the v1 five-field shape
for every request makes the telemetry payload docker-less but does not break anything - 
`TelemetryCollectionService::__invoke()` swallows exceptions (`:37-41`) and the per-node
closure returns `null` on error (`:62-64`). Patch `02-node-health` turns telemetry off by
default so we neither ship false Wings telemetry nor make a `?v=2` call we cannot answer.

### Q2. Which fields of the instance response do the UI require, and must any be non-null?

**Short answer: `state` and `utilization.*` only, and none are required to be non-null - 
every field the panel reads is `Arr::get(..., default)`-guarded. The panel never displays the
daemon's `configuration` block at all.**

The panel's *server list* and *server detail* screens do **not** read the daemon. They read
the panel database through `app/Transformers/Api/Client/ServerTransformer.php:32-83`
(name, node, `invocation` computed by the panel from the `startup` field, `docker_image`,
`sftp_details`, `feature_limits`, `status`). Changing what the core returns for
`GET /api/servers/{uuid}` does not change those screens.

There are exactly three daemon-response consumers:

1. **`GET /api/client/servers/{uuid}/resources`** →
   `app/Http/Controllers/Api/Client/Servers/ResourceUtilizationController.php:32-39` calls
   `DaemonServerRepository::getDetails()` (cached 20 s, `:33`) and transforms it with
   `app/Transformers/Api/Client/StatsTransformer.php:20-30`:

   ```
   current_state      <- state            (default 'stopped')
   is_suspended       <- is_suspended     (default false)
   resources.memory_bytes      <- utilization.memory_bytes      (0)
   resources.cpu_absolute      <- utilization.cpu_absolute      (0)
   resources.disk_bytes        <- utilization.disk_bytes        (0)
   resources.network_rx_bytes  <- utilization.network.rx_bytes  (0)
   resources.network_tx_bytes  <- utilization.network.tx_bytes  (0)
   resources.uptime            <- utilization.uptime            (0)
   ```

   The browser maps these in
   `resources/scripts/api/server/getServerResourceUsage.ts:18-29`. Note `disk_bytes`: it is
   **not** in the `docs/API_CONTRACT.md` §3 example, but Wings does emit it
   (`wings/server/resources.go:26`, `json:"disk_bytes"`). A core that omits it shows 0 B of
   disk on the console until the websocket `stats` frame arrives.

2. **`only_when_online` schedules** →
   `app/Services/Schedules/ProcessScheduleService.php:49-56`:

   ```php
   $details = ...->getDetails();
   $state = $details['state'] ?? 'offline';
   if (in_array($state, ['offline', 'stopping'])) { /* skip the task */ }
   ```

   So `state` must use Wings' vocabulary (`offline|starting|running|stopping`) for schedules
   to fire. Any other string is treated as "not offline and not stopping" → the task runs.

3. **The console websocket** (see §4/§5.3) - `stats` is a *separate* path and has a different
   wire shape from the REST `utilization` object.

Nothing here is mandatory non-null. `configuration` in the response is never read by the
panel; the core can return it for API parity with no UI risk.

### Q3. When is `POST /api/update` sent, and what does the panel require in response?

**Short answer: only when an admin saves a node (create does not send it), and the panel
requires only a 2xx - it reads no field from the body.**

Send path: `app/Services/Nodes/NodeUpdateService.php:33-79` - called by the admin UI
(`app/Http/Controllers/Admin/NodesController.php:86-92`, `updateSettings`) and the
application API (`app/Http/Controllers/Api/Application/Nodes/NodeController.php`). It updates
the DB row, then `:56`:

```php
$this->configurationRepository->setNode($node)->update($updated);
```

which is `POST /api/update` with the body from `Node::getConfiguration()`
(`app/Repositories/Wings/DaemonConfigurationRepository.php:42-45`). That payload is
`app/Models/Node.php:142-168`:

```json
{
  "debug": false,
  "uuid": "<node uuid>",
  "token_id": "<daemon_token_id>",
  "token": "<decrypted daemon token>",
  "api": { "host": "0.0.0.0", "port": <daemonListen>, "ssl": {"enabled":…, "cert":…, "key":…}, "upload_limit": … },
  "system": { "data": "<daemonBase>", "sftp": { "bind_port": <daemonSFTP> } },
  "allowed_mounts": [...],
  "remote": "https://<panel>/"        // :166 - route('index')
}
```

`token` is the **plaintext** node token (`:148` decrypts it). `remote` is the panel base URL - 
the core should persist it as its panel/CORS origin.

Response handling is lenient: `NodeUpdateService` never inspects the body, only whether the
Guzzle call threw. A `DaemonConnectionException` is logged and turned into a warning-level
`ConfigurationNotPersistedException` for the UI (`:57-69`, `:74-76`) - **the DB update is kept
even when the daemon is offline**. So a 2xx of any shape is accepted; Wings answers
`200 {"applied": true}` (`wings/router/router_system.go:130-132,187-189`) and the panel simply
never looks at `applied`.

Equally important: **`POST /api/update` is not sent at node creation.**
`app/Services/Nodes/NodeCreationService.php:25-32` only writes DB fields and generates the
token. Until an admin opens the node and saves Settings, the core has never been told its
token. The node therefore boots with whatever token is in `hydra-config.json`, and only learns
the panel's new token on the first Settings save. (The panel's own generated `daemon_token` is
encrypted into the DB at creation; the daemon only receives it via `/api/update`.)

### Q4. After `POST /api/servers` returns `202`, does the panel poll `GET /api/servers/{uuid}`, and which state strings does it wait for / display?

**Short answer: no polling. The panel marks the server `installing` in its own database, the UI
watches *websocket events*, and the row only clears when the core calls back to the panel's
remote install endpoint.**

Creation: `app/Services/Servers/ServerCreationService.php:96-106` calls
`DaemonServerRepository::create()` (`:42-56`, body `{"uuid": …, "start_on_completion": bool}`)
and returns immediately after a 2xx. The DB row is written with
`'status' => Server::STATUS_INSTALLING` (`:147`). Any non-2xx becomes a
`DaemonConnectionException` and the server is force-deleted (`:100-104`), so the create call
must succeed - but the status code is not otherwise inspected, so `202` is fine (Wings uses
`202`, `wings/router/router_system.go:127`).

There is **no** follow-up `GET /api/servers/{uuid}`. `getDetails()` is only reached from the
resources endpoint and `only_when_online` schedules (§Q2), neither of which is on the install
path.

The UI states are two different vocabularies:

*Panel-owned install status* (`app/Transformers/Api/Client/ServerTransformer.php:76`,
`resources/scripts/components/server/ConflictStateRenderer.tsx:15-42`,
`resources/scripts/api/server/types.d.ts:1-7`):
`installing`, `install_failed`, `reinstall_failed`, `suspended`, `restoring_backup`, `null`.
While it is `installing` the console is replaced by the "Running Installer" screen.

*Daemon-owned power status* (`resources/scripts/state/server/index.ts:11`,
`resources/scripts/components/server/console/PowerButtons.tsx:17`,
`Console.tsx:171`): `offline`, `starting`, `running`, `stopping`, delivered as `status` frames
on the websocket and used to enable/disable the power buttons.

How the install status clears, in order:

1. The core emits websocket events `install started` and `install completed`
   (`wings/server/events.go:12-13`; publish sites `wings/server/install.go:46,74`).
   `resources/scripts/components/server/InstallListener.tsx:20-28` listens: on
   `install started` it locally sets `status = 'installing'`; on `install completed` it
   re-fetches `GET /api/client/servers/{uuid}` (the *panel* API).
2. The core must also `POST /api/remote/servers/{uuid}/install` with
   `{"successful": bool, "reinstall": bool}` - Wings does this via
   `wings/remote/servers.go:95-102`. The panel handler
   `app/Http/Controllers/Api/Remote/Servers/ServerInstallController.php:53-88` sets the DB
   `status` to `null` on success, or `install_failed` / `reinstall_failed` on failure
   (`:63-69`), and stamps `installed_at` (`:76`).

If the core emits the websocket events but never POSTs the remote install status, an open
console clears its local state but **the panel keeps `installing` in the database** and every
fresh page load shows "Running Installer" again. If the core POSTs the status but never emits
`install completed`, the DB clears but an already-open console stays on the installer screen
until refreshed.

### Q5. Exact permission strings required in the websocket JWT for (a) connecting, (b) sending a command?

**Short answer: `websocket.connect` for the connection, `control.console` for stdin.**

The panel builds the JWT in
`app/Http/Controllers/Api/Client/Servers/WebsocketController.php:56-64`:
claims `{"server_uuid": …, "permissions": [...]}`, scope `websocket`, signed HS256 with the
**node token** (`NodeJWTService` uses `$node->getDecryptedKey()`,
`app/Services/Nodes/NodeJWTService.php:77`).

The `permissions` array comes from
`app/Services/Servers/GetUserPermissionsService.php:15-33`:

- owner or root admin → `['*']` (`:18`), plus `admin.websocket.errors`,
  `admin.websocket.install`, `admin.websocket.transfer` for root admins (`:20-24`);
- subuser → their stored permission list (`:30-32`), which may be empty.

Daemon side, `wings/router/websocket/websocket.go`:

| Requirement | Wings constant | Value | Enforced at |
|---|---|---|---|
| connect | `PermissionConnect` | `websocket.connect` | `:30`, `:85` (`NewTokenPayload`), plus scope `websocket` |
| send a console command | `PermissionSendCommand` | `control.console` | `:31`, `:504` |
| `set state start` | `PermissionSendPowerStart` | `control.start` | `:32`, `:440` |
| `set state stop` / `kill` | `PermissionSendPowerStop` | `control.stop` | `:33`, `:443` |
| `set state restart` | `PermissionSendPowerRestart` | `control.restart` | `:34`, `:442` |
| receive `admin.websocket.errors`-gated frames | `admin.websocket.errors` | | `:35`, `:266-287` |
| receive install output | `admin.websocket.install` | | `:36`, `:166-170` |
| receive transfer logs | `admin.websocket.transfer` | | `:37`, `:181-185` |
| receive backup events | `backup.read` | | `:38`, `:174-178` |

The panel-side mirrors are `app/Models/Permission.php:18-22`
(`ACTION_WEBSOCKET_CONNECT`, `ACTION_CONTROL_CONSOLE`, `ACTION_CONTROL_START`,
`ACTION_CONTROL_STOP`, `ACTION_CONTROL_RESTART`) and the UI gates in
`resources/scripts/components/server/console/Console.tsx:66` (`control.console` makes the
input usable) and `PowerButtons.tsx:51,60,65`.

`*` must be honoured as a wildcard: an owner/admin JWT contains only `*` plus the three
`admin.websocket.*` strings, so a daemon that compares permissions literally would lock every
server owner out of their own console. Wings implements this in
`wings/router/tokens/websocket.go:116-121` - a `*` claim satisfies any permission that does
**not** start with `admin`.

---

## 3. Request/response detail the panel parses

### 3.1 Headers the panel always sends

`app/Repositories/Wings/DaemonRepository.php:53-63`:

```
Authorization: Bearer <decrypted node token>
Accept: application/json
Content-Type: application/json
```

Timeout/connect-timeout come from `config('pterodactyl.guzzle.*')`, and `verify` is
`$app->environment('production')` (`:54`) - i.e. **TLS certificates are verified in
production**. A self-signed cert on the node port fails every panel→core call, including
`/api/update`, with the daemon-offline banner.

### 3.2 Calls and what is required back

| Call | Sent by | Panel reads | Minimum requirement |
|---|---|---|---|
| `GET /api/system` | browser (`nodes/index.blade.php:81-88`) and panel (`SystemInformationController.php:28`) | `version`; plus `os`, `architecture`, `kernel_version`, `cpu_count` | 200 + JSON object with `version` (string). Others optional but displayed. |
| `POST /api/update` | `NodeUpdateService.php:56` | nothing | any 2xx |
| `POST /api/servers` | `ServerCreationService.php:97` | nothing | any 2xx; Wings uses 202 |
| `GET /api/servers/{uuid}` | `ResourceUtilizationController.php:34`, `ProcessScheduleService.php:49` | `state`, `is_suspended`, `utilization.*` | 200 + JSON object; `state` in Wings vocabulary |
| `POST /api/servers/{uuid}/power` | `DaemonPowerRepository.php:27` | nothing | any 2xx; Wings 202, suspended start → 400 |
| `POST /api/servers/{uuid}/commands` | `DaemonCommandRepository.php:27` | nothing | any 2xx; Wings 204 / 502 when offline |
| `POST /api/servers/{uuid}/sync` | `BuildModificationService.php:68`, `SuspensionService.php:52` | nothing | any 2xx |
| `DELETE /api/servers/{uuid}` | `ServerDeletionService.php:46` | nothing | 2xx; a 404 is tolerated when `force` (`:52`) |
| `POST /api/servers/{uuid}/reinstall` | `ReinstallServerService.php:36` | nothing | any 2xx |
| `POST /api/servers/{uuid}/archive` | `DaemonServerRepository.php:120` (transfer) | nothing | removed by patch 01 from the UI; the core can 404 |
| `POST /api/servers/{uuid}/ws/deny` | `DaemonServerRepository.php:157` | nothing | any 2xx |
| `POST /api/deauthorize-user` | `DaemonRevocationRepository.php:20` | nothing | any 2xx |
| `files/*` | `DaemonFileRepository.php` | see below | see below |
| `backup` create/restore/delete | `DaemonBackupRepository.php` | nothing | any 2xx |
| `POST /api/servers/{uuid}/transfer` | `DaemonTransferRepository.php:22` | nothing | removed by patch 01 |

### 3.3 The file API response shapes the panel parses

Only two file calls have a **response body that gets parsed**:

- `GET …/files/list-directory?directory=<path>` - parsed by
  `app/Http/Controllers/Api/Client/Servers/FileController.php:44-53` then
  `app/Transformers/Api/Client/FileObjectTransformer.php:13-26`. Every entry must be an
  object with these keys, exactly as Wings' `Stat` emits them:

  ```
  name, mode, mode_bits, size, file (bool), symlink (bool), mime,
  created (<time string>), modified (<time string>)
  ```

  `created` and `modified` go through `Carbon::parse()` (`:23-24`), so an empty string is a
  parse error, not a default. Missing `file` defaults to `true`; missing `mime` defaults to
  `application/octet-stream`.

- `POST …/files/compress` - response `json_decode`d
  (`DaemonFileRepository.php:203-219`) and then wrapped by the panel in the same
  `FileObjectTransformer` (`app/Http/Controllers/Api/Client/Servers/FileController.php:175-190`).
  Wings answers a **bare `Stat` object** here, not an envelope
  (`wings/router/router_server_files.go:469-472`), because the panel builds the envelope
  itself. Emit the same nine keys as a `list-directory` entry.

Everything else (`write`, `create-directory`, `rename`, `copy`, `delete`, `decompress`,
`chmod`, `contents`) is status-code-only. `contents` is returned verbatim as `text/plain`
(`FileController.php:62-69`); note that the panel enforces its "max edit size" by reading the
**`Content-Length` response header** (`DaemonFileRepository.php:44-47`), not by sending a
size limit - so the core must set an accurate `Content-Length` on that response.

### 3.4 The remote API (core → panel)

Wings calls these panel routes (`routes/api-remote.php`), authenticated with the node token:

| Panel route | Used for |
|---|---|
| `GET /api/remote/servers` (`:9`) | boot-time discovery. **Paginated**: `ServerDetailsController::list` calls `->paginate((int) $request->input('per_page', 50))` (`ServerDetailsController.php:76`). The response is `{data:[…], meta:{current_page,last_page,…}}`. Wings loops pages (`wings/remote/servers.go:25-53`, `:193-213`). A core that reads only the first page silently loses instances once a node has >50 servers. |
| `POST /api/remote/servers/reset` (`:10`) | boot: clears `installing` / `restoring_backup` states (`ServerDetailsController.php:89-134`). |
| `GET /api/remote/servers/{uuid}` (`:14`) | settings + process configuration. Response is `{"settings": …, "process_configuration": …}` (`ServerDetailsController.php:56-59`). |
| `GET|POST /api/remote/servers/{uuid}/install` (`:15-16`) | fetch the (ignored) egg script; post install result. |
| `POST /api/remote/activity` (`:11`) | batched activity log. |
| `GET|POST /api/remote/backups/{backup}` and `POST …/restore` (`:22-24`) | S3 upload URLs / backup status / restore status. With the local adapter the upload-URL route is unused, but the status/restore routes are how a backup is marked complete. |

`settings` carries the values the core actually needs
(`app/Services/Servers/ServerConfigurationStructureService.php:43-92`):

```
uuid, meta.{name,description}, suspended, environment{…}, invocation,
skip_egg_scripts, build.{memory_limit,swap,io_weight,cpu_limit,threads,disk_space,oom_disabled},
container.{image,oom_disabled,requires_rebuild},
allocations.{force_outgoing_ip, default.{ip,port}, mappings},
mounts[], egg.{id,file_denylist}
```

`process_configuration` (`app/Services/Eggs/EggConfigurationService.php:22-34`) is
`{startup:{done[],user_interaction[],strip_ansi}, stop:{type,value}, configs:[…]}`. The
`stop` object is what the core should use for graceful shutdown:
`{"type":"command","value":"stop"}` or `{"type":"signal","value":"SIGTERM"}`
(`:57-72`).

---

## 4. The websocket, exactly as the panel speaks it

Frame format is `{"event": "<name>", "args": ["…"]}`; the panel's decoder is
`resources/scripts/plugins/Websocket.ts:25-32` - `args` is spliced into the emitter, so
**`args[0]` is the callback argument**. `Websocket.send()` (`:92-94`) always wraps a scalar in
an array.

Client → daemon:

| Frame | Sent at | Notes |
|---|---|---|
| `{"event":"auth","args":["<jwt>"]}` | `Websocket.ts:72-76` on open, and again on `token expiring` | Wings joins `args` and parses the JWT (`websocket.go:367`). |
| `{"event":"send logs"}` | `Console.tsx:189` | Wings replays the log tail only while the process runs (`websocket.go:470-490`). |
| `{"event":"send stats"}` | `ServerDetailsBlock.tsx:70` | |
| `{"event":"set state","args":["start"]}` (etc.) | `PowerButtons.tsx:29`, feature modals | `start|stop|restart|kill` |
| `{"event":"send command","args":["<line>"]}` | `Console.tsx:121` | |

Daemon → client, and who depends on it:

| Frame | Consumer | Critical detail |
|---|---|---|
| `auth success` | `WebsocketHandler.tsx:35` → sets connected | required, or the UI stays "connecting" |
| `status` `["running"]` | `WebsocketHandler.tsx:44`, `Console.tsx:171` | sent on first auth and on every change (`websocket.go:411-417`) |
| `console output` `["line"]` | `Console.tsx:172`, `StatGraphs`/feature modals | |
| `stats` **`["<JSON string>"]`** | `ServerDetailsBlock.tsx:73-79`, `StatGraphs.tsx:52-58` | **args[0] is a JSON-encoded string, not an object.** The panel does `JSON.parse(data)`. A JSON object here is a silent no-op (the parse throws and is caught). |
| `daemon message` `["text"]` | `Console.tsx:176` | |
| `daemon error` `["text"]` | `WebsocketHandler.tsx:46`, `Console.tsx:177` | |
| `jwt error` | `WebsocketHandler.tsx:52-63` | strings `jwt: exp claim is invalid` and `jwt: created too far in past (denylist)` trigger a token refresh (`:10`) |
| `token expiring` / `token expired` | `WebsocketHandler.tsx:50-51` → re-fetch token | Wings sends at ≤60 s / ≤0 s (`wings/router/websocket/listeners.go:46-67`) |
| `throttled` | no listener | harmless |
| `install started` / `install completed` | `InstallListener.tsx:20-28` | see Q4 |
| `install output` `["line"]` | `Console.tsx:173` | gated on `admin.websocket.install` |
| `backup completed:<backup uuid>` / `backup restore completed` | `BackupRow.tsx:24-44`, `InstallListener.tsx:12-15` | the event name is suffixed with the backup uuid and `args[0]` is a JSON string (`{"is_successful":…, "checksum_type":…, "checksum":…, "file_size":…}`); Wings publishes `BackupCompletedEvent+":"+b.Identifier()` (`wings/server/backup.go:87,111`). Gated on `backup.read`. |
| `deleted` | no listener | Wings publishes it on delete (`wings/router/router_server.go:207`) |

Two close codes are special to the panel (`Websocket.ts:37-51`): `4409` (suspended) and `4400`
stop reconnection. Wings returns `4409` when the server is suspended.

---

## 5. Things that silently break a node

These are the failure modes that produce no error message in the panel - just a red dot, an
empty console, or a screen that never advances.

### 5.1 CORS on `/api/system` (highest risk)

The node heartbeat is a browser→daemon request with an `Authorization` header
(`nodes/index.blade.php:81-88`). `Authorization` is not a CORS-safelisted header, so the
browser sends a **preflight `OPTIONS /api/system`** first. If the daemon does not answer it,
the node is permanently red even though `curl` works.

Wings implements this in `wings/router/middleware/middleware.go:92-138`:
`Access-Control-Allow-Origin` = panel URL (echoing the origin when it is on the allow-list,
`:118-131`), `Access-Control-Allow-Credentials: true` (`:102`),
`Access-Control-Allow-Methods` (`:103`), `Access-Control-Allow-Headers` including
`Authorization` (`:104`), `Access-Control-Allow-Private-Network: true` for Chrome PNA
(`:106-110`), and `OPTIONS` → `204` (`:132-135`).

The core needs the same. The panel origin is whatever `POST /api/update` delivered as
`remote` (`Node.php:166`). Without it, the only visible symptom is a red heartbeat.

### 5.2 TLS verification

`DaemonRepository.php:54` verifies certificates in production. A plain-HTTP node must be
configured with `scheme = http` in the panel; an HTTPS node needs a certificate the panel box
trusts.

### 5.3 `stats` must be a JSON *string*

Covered in §4. This is the difference between a live console chart and a flat one, with no
error anywhere.

### 5.4 The `*` permission

Covered in Q5. Owners' JWTs carry `*`; comparing literally locks them out.

### 5.5 The panel treats "not 2xx" as "daemon is down"

Every repository method wraps Guzzle in `DaemonConnectionException` on any non-2xx. For power
and commands the panel does not even read the body, so a `400`/`409` from the core becomes a
user-visible "connection to daemon failed" flash rather than "server is already running".

### 5.6 Disk bytes

`StatsTransformer.php:26` reads `utilization.disk_bytes`; Wings emits it
(`resources.go:26`). Omit it and the console's disk figure is 0 B until the socket reports.

### 5.7 `GET /api/remote/servers` pagination

Covered in §3.4.

### 5.8 `process_configuration.stop`

Graceful stop should follow the egg's `stop` object (`EggConfigurationService.php:57-72`), not
a hardcoded `stop` line. Eggs declare `{"type":"signal"}`.

### 5.9 `POST /api/update` on token rotation

`NodeUpdateService` writes the new token to the DB **before** calling the daemon
(`:36-42`, `:56`) and keeps the new value even if the daemon call fails (`:57-69`). If the
core is offline or rejects the push during a token reset, panel and core now hold different
tokens and every subsequent panel→core call gets `401`. There is no automatic recovery: the
operator has to copy the token out of the node **Configuration** tab into `hydra-config.json`
(the same bootstrap step as §"Give the core its token" in `README.md`).

**Operational rule: reset the node token only while the core is online and reachable.**

---

## CONTRADICTIONS

Behaviours where the panel/Wings source contradicts `docs/API_CONTRACT.md`. The core should
follow what is written here, not the contract text, where they disagree.

1. **`POST /api/servers/{uuid}/power` returns `202 Accepted`, not `204`.**
   `docs/API_CONTRACT.md` §3 says "answers `204 No Content`". Wings returns
   `c.Status(http.StatusAccepted)` - `wings/router/router_server.go:104`. The panel accepts
   any 2xx (`DaemonPowerRepository.php:27-30`), so this is cosmetic, but the contract is
   wrong.

2. **The websocket `stats` arg is a JSON string, not an object.**
   `docs/API_CONTRACT.md` §4 lists `stats | [{…}]`. The panel does `JSON.parse(args[0])`
   (`ServerDetailsBlock.tsx:73-79`, `StatGraphs.tsx:52-58`) and Wings sends
   `Args: []string{string(b)}` (`wings/router/websocket/websocket.go:425-429,494-498`). An
   object arg is silently ignored.

3. **`utilization.disk_bytes` is required by the panel but missing from the contract's
   response example.**
   Contract §3's example omits it; `StatsTransformer.php:26` reads it and Wings emits it
   (`wings/server/resources.go:26`). Add it.

4. **`POST /api/servers` must return 2xx, and the panel does not read the body.**
   Contract §3 implies a `202`; the panel is status-class-only (`ServerCreationService.php:96-106`).
   Not a disagreement so much as a clarification: any 2xx works, no body is parsed.

5. **Install completion is a two-channel event, not one.**
   The contract (§5) only lists `POST /api/remote/servers/{uuid}/install`. The panel *also*
   requires the websocket `install started` / `install completed` frames for an open console
   (`InstallListener.tsx:20-28`, `wings/server/events.go:12-13`). Implementing only the panel
   callback leaves open consoles stuck on the installer screen; implementing only the frames
   leaves the DB stuck on `installing`.

6. **The websocket JWT is signed with the node token, not the panel `APP_KEY`.**
   `docs/API_CONTRACT.md` §1 says "JWT, HS256, panel's `APP_KEY`" (and `ARCHITECTURE.md` §6
   says "panel secret"). The panel signs with `InMemory::plainText($node->getDecryptedKey())`
   (`app/Services/Nodes/NodeJWTService.php:77`) - the same per-node token sent as
   `Authorization: Bearer`. A core that validates the socket with `APP_KEY` rejects every
   connection.

---

## CORE-SIDE FINDINGS (additions to the contract, not contradictions)

1. **CORS + `OPTIONS` preflight** on `/api/system` (§5.1). Ring-fenced as a hard requirement.
2. **`GET /api/remote/servers` is paginated** and must be followed to `meta.last_page`
   (§3.4). The contract's `GET /api/remote/servers` row does not mention pagination.
3. **`process_configuration.stop`** must be honoured for graceful stop (§5.8).
4. **`GET /api/servers/{uuid}/logs?size=N`** - the panel never calls it; the console replays
   logs over the websocket instead (`wings/router/websocket/websocket.go:470-490`). Keep the
   REST endpoint for parity, but do not expect the UI to use it.
5. **`POST /api/servers/{uuid}/archive` and `/transfer`** are only used by the transfer
   feature. The panel patch removes the UI; the core may 404 them.
6. **The file-object JSON contract** for `list-directory` (§3.3) - `created`/`modified` must
   be `Carbon::parse`-able.
7. **The JWT `sub`/`jti` headers**: the token carries a `jti`/`jti` header equal to
   `sha256(user_id . server_uuid)` (`NodeJWTService.php:76,82-83`) and Wings denylists by
   that value (`wings/router/router_server.go:251-264`). The core needs it to implement
   `/ws/deny` and `/api/deauthorize-user` meaningfully.
8. **`GET /api/servers` (node list) is never called by the panel.** It exists in Wings and is
   cheap to keep, but nothing in the UI depends on it.

---

## UNVERIFIED

- **Whether `Carbon::parse('')` throws in this panel's Carbon version.** I read that
  `created`/`modified` are parsed (`FileObjectTransformer.php:23-24`) but could not execute
  PHP. Safe assumption: always emit a real timestamp string. Settled by running
  `php -r "var_dump(\Carbon\Carbon::parse(''));"` in a panel install.
- **Exact column defaults / seeded permission rows.** These live in migrations and seeders
  and would need a database (forbidden here). The permission *strings* are proven from
  `Permission.php`; whether a given subuser has them is DB state.
- **Whether the panel ever sends `?v=2` outside telemetry.** Proven negative for `app/` and
  `resources/` by a repo-wide search for `/api/system`; a third-party plugin could differ.
- **Runtime behaviour of `DaemonConnectionException` HTTP mapping** (which panel exception
  page a `500` from the daemon produces). Read but not executed.
- **The `favicons/manifest.json` app name** - not read in detail; the branding patch does not
  touch favicons beyond the `theme-color` meta.

---

## 6. Patch ↔ contract cross-reference

| Patch | Contract question it addresses |
|---|---|
| `01-hide-unsupported` | Removes the UI/routes for databases, SFTP, transfers, Docker image, egg install-script controls, and allocation editing (Q2/Q4 surfaces that would show panel-DB data the core never produces). |
| `02-node-health` | Q1: strips the "Latest: (Wings release)" comparison and disables the `?v=2` telemetry job. |
| `03-startup-not-editable` | Makes `invocation` read-only; the value still flows to the core in `settings.invocation`. |
| `04-backups-local-only` | Forces the `wings` adapter for create/restore/delete/download/delete-on-S3, matching the core's local backups. |
| `05-brand-hydra` | Title, logo asset, primary colour. |