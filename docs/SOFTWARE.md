# Server software catalogue

HYDRA Core 1.1.10. How the install screen works, and what has actually been verified against the
live providers on **2026-12-11** and again since. Anything not verified is marked as such.

## 1. Verified sources

| Software | Endpoint | Checksum published | Launch shape |
|---|---|---|---|
| Vanilla | `launchermeta.mojang.com/mc/game/version_manifest_v2.json` → per-version json → `downloads.server` | **sha1** + size | `-jar` |
| Paper | `fill.papermc.io/v3/projects/paper/versions` → `/versions/{v}/builds` | **sha256** + size | `-jar` |
| Velocity | `fill.papermc.io/v3/projects/velocity/…` (same API) | **sha256** | `-jar` (proxy) |
| Folia | `fill.papermc.io/v3/projects/folia/…` | **sha256** | `-jar` |
| Purpur | `api.purpurmc.org/v2/purpur` → `/v2/purpur/{version}/latest` | **md5 only** | `-jar` |
| Fabric | `meta.fabricmc.net/v2/versions/loader/{mc}` → `/v2/versions/loader/{mc}/{loader}/{installer}/server/jar` | none published | `-jar` |
| NeoForge | `maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml` | `.sha256` sidecar | **installer run**, then arg files |
| Forge | `maven.minecraftforge.net/net/minecraftforge/forge/maven-metadata.xml` | `.sha256` sidecar | **installer run**, then arg files |
| BungeeCord | `ci.md-5.net/job/BungeeCord/lastSuccessfulBuild/artifact/bootstrap/target/BungeeCord.jar` | none published | `-jar` (proxy) |

Waterfall is not offered: it is end of life, and a choice that installs an abandoned proxy is a worse
offer than no choice. BungeeCord replaces it, configured from the same list of servers.

Verified live: vanilla manifest and the server object (sha1 `61082a6d…`, 64 MB, direct jar URL);
Paper's build list for 1.21.4 (224 builds, `sha256 5ee4f542…`, 51 MB, direct jar URL); Purpur
(42 versions, latest build 2663, md5 only); Fabric (255 loader versions for 1.21.4); NeoForge
maven (1900 versions).

**PaperMC API v2 is dead.** `api.papermc.io/v2/...` answers `410 {"error":"sunset"}`. The current
API is `fill.papermc.io/v3`. Any guide, script or addon still pointing at v2 is broken; ours must
not be.

## 2. What the Paper API gives us for free

`/v3/projects/{project}/versions` returns, per Minecraft version, the **minimum Java** and the
**recommended JVM flags** - for Paper 26.4 that is Java 25 with
`-XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+DisableExplicitGC -XX:+PerfDisableSharedMem
-XX:+UnlockExperimentalVMOptions -XX:+UseG1GC -XX:G1HeapRegionSize=8M …`.

That answers "how do I set the launch parameters" for the common case: the defaults are the
ones the software's own maintainers recommend for that exact version, and they are overridable
per server. Nothing here is guessed.

### The Java requirement, for the providers that do not publish one

Not every provider answers with its own requirement. Paper does, and its answer is used as it is; for
a vanilla version - and for a loader that is installed *for* a Minecraft version - the core asks
**Mojang's own metadata for that version** (`version_manifest_v2.json` → the version's document →
`javaVersion.majorVersion`), which is the document the official launcher itself reads.

A table of "which Minecraft needs which Java" cannot keep up, and one is exactly what this core used to
have: it answered 21 for everything from 1.20.5 on, so the first version that moved on - 26.4 needs 25 - 
was installed on a JVM it cannot run on and died at start with `UnsupportedClassVersionError`, while the
panel reported a successful install. The table survives only as the fallback for documents that name
nothing (the very old versions) and for a Mojang that cannot be reached.

### Only versions that can actually be installed are offered

Paper lists a Minecraft version **the day it is released** and publishes a *stable* build for it
days later, and it does not publish a stable build for every version at all (in December 2026,
of 56 released versions, 26.4, 26.1.1 and 1.21.9 have none, among others). The install path takes
the newest build whose channel is `STABLE` and refuses anything else, which is the right policy
and used to be the wrong list: the newest entry - the one the interface selects by default - was
regularly a version whose install refuses. What that produced was a server record, a failed
install, and an instance with no core in it.

So the version list is filtered to versions that answer
`/versions/{v}/builds?channel=STABLE` with at least one build. That is one question per version,
asked sixteen at a time (about 0.4 s for Paper's 56 versions, measured), through a three-byte
range request rather than the fifty kilobytes of commit messages a full answer carries, and the
result is remembered for fifteen minutes. A version that has no stable build is not offered; if
one is asked for by hand, the refusal says *stable*: `no stable build of paper 26.4 is published
yet`.

### The vanilla jar a Paper install also fetches

Paper's own launcher cannot run anything until it has the vanilla server jar, and it fetches that by itself on the
first start, into `cache/mojang_<version>.jar`. A container that cannot reach Mojang's CDN hangs at that step with
no traffic and no error: the console shows `Downloading mojang_<version>.jar` for ever and the server never starts
(reported from a real deployment, and reproduced only by blocking that host - the same Paper build boots normally
wherever Mojang answers).

So the install fetches it too, from the version manifest Mojang publishes, verified by the SHA-1 in that document,
and names it where the launcher looks for it. A first start then needs no network at all. That fetch is deliberately
**best effort**: the launcher can still do it itself, so a version manifest that answered slowly does not turn a
working install into a failed one. What an operator gets instead is the reason in the console, and the same warning
again if they start a Paper server whose cache is still empty, naming the host this container has to reach.

### Which Minecraft versions are offered

A version appears once the provider has a build for it at all. Paper lists a Minecraft version the day it is
released and cuts a stable build for it days later, and hiding the version for those days leaves an operator unable
to install what they just asked for. A stable build is preferred where there is one: the version this core offers by
default is the newest one that has one, and the create dialog says when the version an operator picked has only
experimental builds, and which build an install would take.
## 3. Why "install" is more than a download

For Paper-family, Vanilla, Purpur and Fabric, installing is: download, verify, place as the
instance's jar, record the minimum Java the provider asks for.

Forge and NeoForge are different: their published artefact is an **installer**, not a server jar.
It has to be run inside the instance directory (`java -jar installer.jar --installServer`), which
downloads the libraries and writes an argument file. The server is then started as
`java @libraries/net/neoforged/neoforge/<version>/unix_args.txt nogui` - an **argument file**, not
`-jar <jar>`.

So the instance model needs a second launch shape (`JAR` and `ARGS_FILE`), and the installer run
needs to happen as a visible subprocess with its output streamed to the console. That is the real
reason this slice is more than a download, and it is planned with its own tests rather than
bolted on.

## 4. Where each launch parameter lives

| Parameter | Set where | Reaches the server as |
|---|---|---|
| memory, CPU count, disk, port, name, description | the panel's server record (the panel is the source of truth) | `GET /api/remote/servers/{uuid}` → `build`, `allocations`, `meta` |
| which core and version (Paper/NeoForge/…) | the core's catalogue, chosen in the panel's install/startup tab | the instance's `jar` (or arg file) after installation |
| Java version | the Minecraft version's own requirement (Mojang's metadata; the provider's `minimum` where it publishes one), overridable per server | the JVM the child runs on |
| JVM arguments | provider-recommended by default, overridable per server | the child's command line, before `-jar` |
| application arguments (`nogui`, `--forceUpgrade`, …) | per server | the child's command line, after the jar |
| bind address, proxy role, autostart | the core | `server-ip` in `server.properties`, membership in the proxy config |

## 5. Planned slice, in order

1. `ServerSoftware` catalogue: `resolve(project, version, build)` → `{url, checksum, algorithm,
   size, fileName, minimumJava, recommendedFlags}`. Providers above, each with its own parser and
   a fixture-based test (the JSON shapes above are captured as fixtures, so tests run offline).
2. `Downloader`: fetch to `runtime/cache/*.part`, verify the checksum, then move into place.
   A checksum mismatch deletes the file and refuses - never "install anyway".
3. `LaunchMode.ARGS_FILE` in the instance model and in `MinecraftCommand`, with tests.
4. `Core.install(id, request)` and `Core.reinstall(id, request)`, streaming progress to the
   instance console.
5. Daemon endpoints `POST /api/servers/{uuid}/install` and `/reinstall`, the websocket frames
   `install started` / `install completed`, and the call back to the panel
   (`POST /api/remote/servers/{uuid}/install`) that clears its installing state.
6. A version picker in the panel (patch `03-startup-not-editable` deliberately removes editing
   the host's invocation; choosing server software is a different thing and belongs in the
   install UI).

## 6. Databases: three engines, and what each one needs

An operator chooses the engine for each database, and the panel offers only the ones this configuration can
actually create. All of them are the same screen, the same `DATABASES` permission and the same names
(`s<serverId>_<name>`, `u<serverId>_<ten random characters>`); what differs is what has to exist first.

| Engine | Needs | Fetched | Account |
|---|---|---|---|
| MariaDB, local mode | nothing outside the volume | the 11.4 LTS bintar, on the first database that asks, **once for all of them** | generated, sealed in `runtime/databases.json` |
| MySQL | a host an operator runs, named in `hydra-config.json` | nothing | the same, on that host |
| SQLite | nothing at all | nothing | none: the plugin opens the file |

A database remembers which engine serves it, and the panel shows it next to the host, so a SQLite file is never
mistaken for a host one can reach. Asking for an engine this core cannot create is refused with the list of the
ones it can.

A host, when one is configured, is a **client** of a MySQL-compatible server, configured like this:

```json
"database": {
  "host": "mysql.example.com", "port": 3306,
  "username": "hydra", "password": "…",
  "limitPerServer": 3,
  "publicHost": "mysql.example.com", "publicPort": 3306
}
```

`publicHost`/`publicPort` are what the operator is shown as the endpoint (leaving them empty shows the
core's own public address). The account needs `CREATE USER`, `CREATE DATABASE` and `GRANT`; a plugin
connects with the account the core creates.

Verified against a real MariaDB 10.11.14, end to end (panel API and the panel's own screen): create →
`CREATE DATABASE IF NOT EXISTS \`sjustchill_123123\``, `CREATE USER \`ujustchill_…\`@\`%\` IDENTIFIED BY
'…'`, the upstream privilege list `GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER, REFERENCES,
INDEX, LOCK TABLES, CREATE ROUTINE, ALTER ROUTINE, EXECUTE, CREATE TEMPORARY TABLES, CREATE VIEW, SHOW
VIEW, EVENT, TRIGGER ON \`…\`.* TO \`…\`@\`%\`` and `FLUSH PRIVILEGES`; rotate →
`ALTER USER … IDENTIFIED BY` (the old password stops working, the new one connects over TCP); delete →
`DROP USER IF EXISTS` and `DROP DATABASE IF EXISTS`. Two facts worth keeping:

- **Names.** A database is `s<serverId>_<name>`, clamped to 48 characters, which is inside MySQL's and
  MariaDB's 64-character limit. A username is `u<serverId>_<ten random characters>`, clamped to **32**
  characters because MySQL's grant table caps user names there while MariaDB allows 128 - the tighter
  of the two, or an installation on MySQL would refuse the account.
- **The auth plugin matters to plugins.** MariaDB defaults new users to `mysql_native_password`, which
  older Minecraft plugins (and old JDBC drivers) expect; MySQL 8.4 disables that plugin by default and
  MySQL 9 removes it, so a MySQL-hosted installation may need
  `default-authentication-plugin=mysql_native_password` (or `mysql-native-password=ON`) if the plugins
  in use cannot do `caching_sha2_password`.

**A restarted host does not need a restarted panel.** The panel keeps one connection to the host and pings it
before use: a connection that outlived the MySQL server it points at is thrown away and replaced, so an
operator whose host was restarted - or whose connection simply dropped - carries on from the panel instead of
being told to restart the whole core to make its databases work again.

**Deleting a server takes its databases with it.** A schema is not a copy of anything the way a backup is,
and it sits on a host the operator may share with other installations, so `DELETE /api/client/servers/{id}`
drops each of its databases and the account that reached it. `?keep_databases=1` keeps them instead, which
is how one ends up whose server is gone on purpose. If the host is not answering at that moment the deletion
still finishes - the server's files are gone either way, and refusing would leave the operator with half a
deletion and no way to complete it - and the record of every database that could not be dropped is kept,
listed on the administration page as belonging to a server that no longer exists, and finished off there
(or by `DELETE /api/client/databases/orphans`). The audit line says which of the three happened.

A portable MariaDB the core could download and run itself was investigated in the same way - MariaDB's
own `bintar` tarball needs nothing beyond Pterodactyl's base image (`libsystemd.so.0` and `libcrypt.so.1`
are already there; MySQL 8.4's tarball would additionally need `libaio.so.1` and `libnuma.so.1` shipped
by hand) and the whole lifecycle ran unprivileged: `mariadb-install-db`, `mariadbd` bound to
`0.0.0.0:<port>`, create/rotate/drop, TCP connect as the `'…'@'%'` user, clean shutdown. It is not the
default because it idles at ~87 MB and unpacks to ~1.1 GB, and because MariaDB publishes no aarch64
tarball while Oracle publishes one for MySQL. That is now **`local` mode**:

### `local` mode: the core runs its own MariaDB

`hydra-config.json` names no host and asks for it:

```json
"database": { "mode": "local", "localPort": 3306 }
```

Everything above is unchanged - the same screen, the same statements, the same `DATABASES` permission - 
because all of it lives above `MySqlAdmin` and only the connection underneath differs. What this core
does with it:

- the archive is fetched **only when the first database on a local engine asks for it**, never at boot, and the
  fetch is shared: a second database, and the hundredth, join the preparation that is already running instead of
  starting another. The dialog shows how far it has got from the core's own byte count, and the create completes
  by itself when it is ready. The archive is `mariadb-11.4.14-linux-systemd-x86_64.tar.gz` (the **11.4 LTS**
  bintar) from `archive.mariadb.org`, verified against the **SHA-256** published next to it in `sha256sums.txt`
  before it is kept, and unpacked into `runtime/db/11.4.14/`. This is the one step that takes minutes, which is
  why it is taken off the request path;
- on the first database a server actually creates - and not before - it runs
  `scripts/mariadb-install-db --auth-root-authentication-method=normal --skip-test-db` once into
  `runtime/db/data/`, starts `bin/mariadbd` with everything stated rather than inherited
  (`--no-defaults --basedir --datadir --socket --pid-file --port --bind-address=0.0.0.0 --log-error`,
  `--innodb_buffer_pool_size=64M`, `--performance_schema=OFF` and `--skip-ssl`), and creates
  `'hydra'@'localhost'` - the account the panel administers with, whose generated password is sealed in
  the `database` section of `hydra-config.json` with the panel's own key, exactly like the per-database
  passwords in `runtime/databases.json` and the two-factor secrets.

The daemon is what waits for a database that needs it: an installation that never allocates one never
starts an 87 MB process, and never fetches its archive either. It is stopped when the last database is
dropped, and when no running server has databases and nothing has used it for five minutes; everything that
talks to it starts it again (measured: 967 ms on a host that has run it once), so an idle installation pays
nothing for the feature. A crash is not hidden - the next request starts it again - and a core update
**adopts** the server the previous core left running, through its own pid file, rather than starting a second
one on the same port. `root` is left as `mariadb-install-db` made it (a password the server only accepts over
its own loopback), which is also the recovery path if the panel's key is ever replaced.

### SQLite: the engine that needs nothing

An operator who wants a database for a plugin and has no database host gets one anyway: SQLite needs no server
to reach and no account to create, so provisioning is the file and the path. It goes to
`instances/<id>/databases/<name>.db`, inside the server's own folder, which is where a plugin on that server can
see it - and where it belongs when the server is deleted. Nothing is downloaded, nothing is started, and the
screen does not need a database host configured at all, which is what makes it useful on a bare install.

**Cost, measured:** the download is **343 MB** (359 741 460 bytes), the unpacked installation **1079 MB**,
the data directory about **155 MB** before any game data is written, and the idle server costs about
**87 MB** resident. All of it lives under `runtime/db/` inside the volume. TLS is deliberately off: the
clients are the game servers in this same container, MariaDB's automatic certificates need an `openssl`
the image may not have, and a self-signed certificate a Minecraft plugin cannot verify is a failure mode
rather than a protection.

**x86_64 only.** MariaDB publishes its Linux bintar for x86_64 and nothing else, while Oracle publishes
an aarch64 MySQL. On any other architecture this core refuses, before downloading a byte, with the reason
and the alternative (`point the core at a MySQL host instead`); it does not install a server that cannot
execute.
