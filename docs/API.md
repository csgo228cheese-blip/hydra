# HYDRA Core - the client API

HYDRA Core 1.2.6.

The core serves **one port**. The browser interface and the API share it; what tells them apart is
the path (`/api/…`) and the credential (`Authorization: Bearer …` instead of a cookie). There is no
second listener to open, no second service to secure, and nothing extra to expose through a hosting
panel that only forwards one port.

The API is Pterodactyl's **client API**, which is what the interface itself calls. Anything the panel
can do, a script can do with the same endpoints - the panel's screens and your scripts are the same
client.

## 1. Making a key

1. Sign in to the panel.
2. **Account → API Credentials** (the "API Keys" box on the account screen).
3. Description: what the key is for. Allowed IPs: leave empty for "from anywhere", or one address
   or CIDR range per line to pin it.
4. Press **Create**. The key is shown **once** - copy it then; only a SHA-256 digest of its secret is
   stored, so it cannot be shown again.

A key looks like `ptlc_Ab3dEf9hIjK1` + 32 more characters (48 characters in total). It is the
identifier followed by the secret.

```bash
export HYDRA_KEY='ptlc_Ab3dEf9hIjK1…'
export HYDRA_URL='http://127.0.0.1:8080'

curl -s "$HYDRA_URL/api/client" -H "Authorization: Bearer $HYDRA_KEY"
```

No CSRF header, no cookies: a header credential cannot be sent by a web page on its own, which is
why the API does not need the CSRF dance the browser does.

## 2. What a key can and cannot do

A key acts as **the account that made it**, with exactly that account's rights on exactly those
servers. An administrator's key can do everything an administrator can do.

Deliberately, a key **cannot**:

| Refused | Why |
|---|---|
| `PUT /api/client/account/password` | a stolen key must not be able to lock the owner out |
| `PUT /api/client/account/email` | nor change where a reset link goes |
| `POST /api/client/account/two-factor*` | nor add or remove a second factor |
| `GET/POST/DELETE /api/client/account/api-keys` | nor mint a successor for itself, nor delete the evidence |

Those four need a signed-in browser session. Everything else is available.

Other properties:

- **Revocation is immediate.** Delete the key in the account screen and every request using it
  answers `401` from that moment - no restart, no cache.
- **An address list is enforced per request.** A key used from an address outside its list answers
  `403` and the attempt is written to the activity log as `auth:ip-blocked`.
- **240 requests a minute per key.** Beyond that: `429` with `Retry-After: 60`.
- **Every key-driven write is in the audit trail** with `is_api: true`, so "who did this" is never
  ambiguous between a person and a script.
- **`last_used_at`** is recorded (at most once every 30 seconds, to keep the file quiet).

## 3. Errors

The shape is Laravel's, because the panel parses it:

```json
{"errors":[{"code":"AccessDeniedHttpException","status":"403","detail":"…"}]}
```

| Status | Meaning |
|---|---|
| `401` | no key, or a key that is unknown or revoked |
| `403` | the key exists but this address, or this account, may not do this |
| `404` | no such server / key / object |
| `419` | a browser session without its CSRF header (API keys never get this) |
| `422` | the body did not make sense (validation) |
| `429` | rate limit for this key |
| `501` | a part of the interface the core does not implement (SFTP) |

## 4. Endpoints

### Account and system

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/client` | every server this account may see, with live state |
| GET | `/api/client/permissions` | the permission groups this core honours |
| GET | `/api/client/account` | the account |
| GET | `/api/client/account/activity?page=` | this account's audit entries |
| GET | `/api/client/account/api-keys` | the keys (never their secrets) |
| POST | `/api/client/account/api-keys` | `{description, allowed_ips:[…]}` → the key, once (session only) |
| POST | `/api/client/account/two-factor/disable` | turn two-factor off for this account, with a code from the authenticator or a recovery code |
| DELETE | `/api/client/account/api-keys/{identifier}` | revoke (session only) |
| GET | `/api/client/software` | available software, including the fixed public `port` for proxies |
| GET | `/api/client/software/{provider}/versions` | available versions in `data` and the suggested `default_version` |
| GET | `/api/client/admin` | everything the administration section shows, for administrators: counters, every server with its state and limits and start-on-boot flag, databases with their engine and endpoint, accounts, invitations and recent activity |
| GET | `/api/client/databases/engines` | the database engines this panel can create, and how far a local one's fetch has got |
| GET | `/api/client/system/updates` | the version this core runs, the newest release on GitHub, and whether an update exists |
| GET | `/api/client/modpacks/search?source=modrinth&q=` | modpacks a pack can be installed from |
| GET | `/api/client/modpacks/{source}/{projectId}/versions` | available releases for the selected modpack |
| POST | `/api/client/modpacks/plan` | `{source, projectId, fileId}` returns the loader, Minecraft version and confirmation requirement |
| GET | `/api/client/software/{provider}/versions/{version}` | the build that would be installed for one version, and whether a stable one exists yet |
| POST | `/api/client/system/updates` | `{confirmed: true}` downloads that release, verifies it against GitHub's digest and hands the core over to it |
| POST | `/api/client/system/update` | `{file, confirmed: true}` hands the core over to a jar already in the volume |

### Creating a server

Administrators can create a server with `POST /api/client/servers`. For example,
`{"id":"survival","name":"Survival","provider":"paper","version":"1.21.4","memoryMb":2048,"cpus":2}`.
Use `provider: "custom"` to upload a jar yourself. For a pack, replace provider and version with
`"modpack":{"source":"modrinth","projectId":"…","fileId":"…"}` and include `"confirmed":true` only
after accepting the preview warning.

Omit `port` to pick a free port. Velocity and BungeeCord always use the public port on creation.
The API returns `201` with the server record. Check `is_installing` and the server console for
progress. An unknown provider, invalid identifier or invalid numeric field returns `422`.
A duplicate identifier or occupied port returns `409`.

### One server

`{id}` is the server's identifier, as listed by `GET /api/client`.

| Method | Path | Body / query | Purpose |
|---|---|---|---|
| GET | `/api/client/servers/{id}` | | detail, limits, startup variables, allocations |
| DELETE | `/api/client/servers/{id}` | `?delete_backups=1` to take the backups too, `?keep_databases=1` to keep its databases | delete the server, its folder and everyone's access; its databases go with it, and the backups stay unless asked for |
| GET | `/api/client/servers/{id}/resources` | | memory, CPU, disk, network, uptime |
| POST | `/api/client/servers/{id}/power` | `{"signal":"start\|stop\|restart\|kill"}` | power; answers `204` |
| POST | `/api/client/servers/{id}/command` | `{"command":"say hi"}` | one console line |
| GET | `/api/client/servers/{id}/logs?size=200` | | tail of the console |
| GET | `/api/client/servers/{id}/websocket` | | a JWT for the console socket |
| GET | `/api/client/servers/{id}/players` | | who is playing (through RCON) |
| GET | `/api/client/servers/{id}/activity` | | this server's audit entries |
| PUT | `/api/client/servers/{id}/startup/variable` | `{"key":"SERVER_JARFILE","value":"paper.jar"}` | change how it starts |
| POST | `/api/client/servers/{id}/settings/rename` | `{"name":"…","description":"…"}` | rename |

Startup variable keys: `SERVER_JARFILE`, `SERVER_JAVA`, `SERVER_JVM_ARGS`, `SERVER_APP_ARGS`.

### Files

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/client/servers/{id}/files/list?directory=/` | one directory |
| GET | `/api/client/servers/{id}/files/contents?file=/server.properties` | read a text file, UTF-8 by default |
| POST | `/api/client/servers/{id}/files/write?file=/server.properties` | body is the new text in UTF-8, stored as UTF-8 by default |
| POST | `/api/client/servers/{id}/files/create-folder` | `{root:"/", name:"plugins"}` |
| POST | `/api/client/servers/{id}/files/rename` | `{root:"/", files:[{from:"a", to:"b"}]}` |
| POST | `/api/client/servers/{id}/files/copy` | `{location:"/a.txt"}` |
| POST | `/api/client/servers/{id}/files/delete` | `{root:"/", files:["a.txt"]}` |
| POST | `/api/client/servers/{id}/files/compress` | `{root:"/", files:["world"]}` → an archive |
| POST | `/api/client/servers/{id}/files/decompress` | `{root:"/", file:"world.zip"}` |
| GET | `/api/client/servers/{id}/files/download?file=/world/level.dat` | `{attributes:{url}}`, a signed URL |
| GET | `/api/client/servers/{id}/files/upload` | `{attributes:{url}}` for a `multipart/form-data` POST |

Download and upload URLs are signed and short-lived, exactly as Wings issues them, so a browser (or
`curl -O`) can fetch them without a key.

`contents` and `write` take an optional `encoding` query parameter: `utf-8` (the default), `utf-8-bom`,
`ascii`, `windows-1251`, `windows-1252`, `iso-8859-1`, `koi8-r`, `ibm866`, `utf-16le`, `utf-16be`. The request
body of a write is always UTF-8 (the browser's text), and the file is stored in the named character set; the
response of a read is always UTF-8 text. Both directions are strict: a file whose bytes are not valid in the
named character set is refused with `422` and the list of encodings, and so is text containing characters the
named character set cannot hold - nothing is replaced with `?`. The panel's editor puts this choice in a
selector next to its Save button, UTF-8 until another encoding is picked for the file.

### Backups, schedules, subusers, marketplace

| Method | Path | Purpose |
|---|---|---|
| GET / POST | `/api/client/servers/{id}/backups` | list / `{name, ignored_files, is_locked}` |
| POST | `/api/client/servers/{id}/backups/{uuid}/restore` | restore |
| DELETE | `/api/client/servers/{id}/backups/{uuid}` | delete |
| DELETE | `/api/client/backups/orphans` | the backups of servers that no longer exist; answers how many went |
| GET / POST | `/api/client/servers/{id}/databases` | list / `{database, engine?, remote?}` - creates the database on the engine chosen (mariadb, mysql, or sqlite, whose file goes to `databases/<name>.db`); a local engine that is not fetched yet answers `202` with its `state`, `received_bytes` and `total_bytes`, and the same request sent again once it is ready creates it on the host named in `hydra-config.json` |
| POST | `/api/client/servers/{id}/databases/{db}/rotate-password` | a new password for that database's user |
| DELETE | `/api/client/servers/{id}/databases/{db}` | drop the database and its user |
| DELETE | `/api/client/databases/orphans` | the databases of servers that no longer exist: each one could not be dropped when its server was deleted; answers `{dropped, failed, reason}` |
| GET | `/api/client/servers/{id}/network/allocations` | every port this server may use - the primary first, then its extras, each with `id` (the port), `ip`, `ip_alias`, `port`, `notes` and `is_default` |
| POST | `/api/client/servers/{id}/network/allocations` | assign the next free port from `ownedPorts`; answers with the allocation, or `400` with the reason when the container owns no spare port |
| POST | `/api/client/servers/{id}/network/allocations/{port}` | `{"notes":"voice"}` - the note kept next to one of its ports |
| PUT | `/api/client/servers/{id}/network/allocations/{port}` | `{"port":25570}` - move that port (primary or extra) to another number; the old number is free at once, `server.properties` follows, a port another server holds answers `409` naming it, the panel's own port and a number the server already has answer `422`, and a running server takes the new number on its next restart. The Network screen's "Change Port" button calls this |
| POST | `/api/client/servers/{id}/network/allocations/{port}/primary` | make another of its ports the primary one; the old primary stays as an allocation, and `server.properties` follows the new one |
| DELETE | `/api/client/servers/{id}/network/allocations/{port}` | release an extra port; the primary answers `400`, and a port of another server is `404` |
| GET / POST | `/api/client/invites` | the invitation codes an administrator has handed out / mint one (`{max_uses, expires_in_days}`) |
| DELETE | `/api/client/invites?code=…` | withdraw a code |
| GET / POST | `/api/client/servers/{id}/schedules` | list / create |
| POST | `/api/client/servers/{id}/schedules/{sid}/tasks` | add a step |
| GET / POST | `/api/client/servers/{id}/users` | who may use this server |
| DELETE | `/api/client/servers/{id}/users/{uuid}` | take access away |
| GET | `/api/client/servers/{id}/marketplace/search?source=modrinth&q=…` | plugins and mods for this server |
| POST | `/api/client/servers/{id}/marketplace/install` | `{projectId, source}` → downloads and verifies |

## 5. Recipes

```bash
# What exists, and what is running
curl -s "$HYDRA_URL/api/client" -H "Authorization: Bearer $HYDRA_KEY" \
  | jq -r '.data[] | "\(.attributes.identifier)\t\(.attributes.status)\t\(.attributes.name)"'

# Start a server and follow it
curl -s -X POST "$HYDRA_URL/api/client/servers/survival/power" \
  -H "Authorization: Bearer $HYDRA_KEY" -H 'Content-Type: application/json' \
  -d '{"signal":"start"}'
curl -s "$HYDRA_URL/api/client/servers/survival/logs?size=50" \
  -H "Authorization: Bearer $HYDRA_KEY" | jq -r .data

# Say something in game
curl -s -X POST "$HYDRA_URL/api/client/servers/survival/command" \
  -H "Authorization: Bearer $HYDRA_KEY" -H 'Content-Type: application/json' \
  -d '{"command":"say hello"}'

# Read, then change, a configuration file
curl -s "$HYDRA_URL/api/client/servers/survival/files/contents?file=/server.properties" \
  -H "Authorization: Bearer $HYDRA_KEY"
curl -s -X POST "$HYDRA_URL/api/client/servers/survival/files/write?file=/server.properties" \
  -H "Authorization: Bearer $HYDRA_KEY" --data-binary @server.properties

# Download a world
curl -s "$HYDRA_URL/api/client/servers/survival/files/download?file=/world/level.dat" \
  -H "Authorization: Bearer $HYDRA_KEY" | jq -r '.attributes.url' \
  | xargs curl -sO
```

`tools/hydra-api.ps1` wraps the same calls for PowerShell.

## 6. Security notes

- **Put TLS in front of the panel port.** The core speaks HTTP; a key over plain HTTP across the
  internet is a key in a log somewhere. A reverse proxy with a real certificate (Cloudflare, Caddy,
  nginx) in front of the same port is the intended deployment.
- **Keep the key out of URLs.** It goes in the `Authorization` header, never in a query string,
  where proxies and browser history keep it.
- **One key per script.** Then "revoke" is a decision about one thing, and `last_used_at` tells you
  whether it is still alive.
- **Pin the address** when the script has a fixed one; treat "anywhere" as the exception.
- The account screen, the audit log and the key list are the three places to look after a leak:
  revoke, read `is_api` entries, see what the key touched.