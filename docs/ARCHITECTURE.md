# HYDRA Core - architecture

HYDRA Core 1.2.3. The subprocess engine, and every decision in force in this release. It supersedes the
previous `net.hydra.*` orchestrator, which was decompiled, obfuscated and structurally broken; that tree
is kept read-only under `reference/hydra/` for ideas only.

Every choice below was paid for by a measurement or a failure; where that is so, the measurement is written
next to it rather than a preference.

## 1. The environment we are welded to

These are not preferences. Every design decision below follows from them.

| Fact | Consequence |
|---|---|
| We run **inside a Pterodactyl (Wings) container** on Ubuntu, as the "Minecraft server" the host thinks it started. | The core is just a process to the host. It owns everything inside the container and nothing outside it. |
| The **startup command is not ours** - it comes from the host's egg (typically `java -jar <jar>`). | The core must be a JAR that can play the role of `server.jar`. It cannot be a Go/Rust binary, and it cannot rely on custom JVM flags. |
| Wings marks the server **running when the container starts** and **offline when our process exits**. On exit the panel kills the whole container. | The core is the single lifeline. Children can never outlive it, and we never need to fake a Minecraft boot banner. |
| The host's JVM flags (`-Xmx…`) apply to the **core JVM**, not to children. | The core's own heap must stay tiny; every child gets its own JVM with its own `-Xmx` and `-XX:ActiveProcessorCount`. |
| **No root**, no Docker, no systemd, no `apt`. | Only portable artefacts: a JAR, downloadable JRE tarballs, plain files. No native libraries that need installation. **One carve-out:** local database mode runs MariaDB's own `bintar`, which is built against the `libcrypt.so.1` and `libsystemd.so.0` the Pterodactyl base image already ships - nothing is added to the image. (MySQL 8.4's tarball would not qualify: it also needs `libaio.so.1` and `libnuma.so.1` shipped by hand.) |
| RAM/CPU/disk are a **shared cgroup quota** across core + all children. | The core enforces its own per-instance limits and disk quota accounting; it must never assume it is alone. |
| The panel's server volume is our working directory. | All state lives under the volume; nothing important outside it. |
| Only **ports allocated by the host** are reachable from the internet. Extra allocations do not appear in the environment. | The primary allocation comes from `SERVER_PORT`; the full list of purchased ports is operator-declared in `hydra-config.json`. |

## 2. Shape of the solution

- One JAR, launched by the host egg, acting as the "Minecraft server".
- It runs **N child Minecraft servers as subprocesses** under `instances/<id>/`.
- **The JAR is the product: it serves its own web panel and its own API.** The assets live
  inside the jar and are served by the JDK's HTTP server - no PHP, no database server, no second
  process to install. Open the panel port, log in, create servers.
- The single public port is served by a **Velocity proxy child**; backends listen on
  `127.0.0.1`. A child may instead bind `0.0.0.0:<port>` directly when the operator has
  bought an extra port for it.
- The API is **Wings-shaped** (`docs/API_CONTRACT.md`) and authenticated either by a panel user
  session (our own UI) or by a node token (an external Pterodactyl panel). That is deliberate: it
  makes the adapted panel in `panel/` an *option* for operators who already run one, never a
  dependency of the product.
- Engine boundary: everything process-related sits behind `ServerRuntime`. Stage 1 ships
  `SubprocessRuntime`. A future hosted environment that forbids subprocesses gets a second
  engine behind the same boundary.

## 3. Stack, and why

| Choice | Reason |
|---|---|
| Java 17 bytecode (`--release 17`) | The floor is the host egg's JVM. Java 25 is used to build; 17 keeps every current yolks image working. |
| Jetty 12.0.21 (ee10, server and websocket) | One embedded server for the panel, its assets, the API, multipart uploads and the console websocket on the same port. The JDK's `com.sun.net.httpserver` cannot upgrade a connection, and a hand-rolled websocket handshake or multipart parser is exactly the code this core should not own. |
| Gson 2.11.0 | JSON for API, state and every generated config; small, stable, record support. |
| MariaDB Connector/J 3.4.1 | Speaks the MySQL wire protocol, so it reaches MySQL and MariaDB alike, and it is **LGPL-2.1** - redistributable inside a product, unlike Oracle's Connector/J, which is GPL-2.0 with a FOSS exception that does not cover a commercial build. Its `jna` transitive dependency (five megabytes of native dispatch binaries for nine platforms, for a Unix-socket transport this core never uses) is excluded. |
| JSON state files, not SQLite | State is a handful of instances. Atomic writes give the durability a database would, without a native library to extract or trust. |
| ZIP via `java.util.zip` | Backups and archives with no dependency and no shelling out to `tar`/`zip`. |
| SQLite (a file per database) | The engine that costs nothing: no server to reach, no account to create, no archive to fetch. A plugin opens the file it is given, so provisioning is the file and the path. It is what makes the database screen useful on an install that configured nothing. |
| One shared `HttpClient` | Every client of its own is a selector thread and a connection pool, and this core fetches from nine places: on an idle panel seven of those selectors were measured alive doing nothing. They share connections, DNS and TLS state anyway, so there is one. |
| Downloadable Temurin JRE | Instances need Java 8/17/21/25; the host image ships one. Verified SHA-256 downloads into the volume cover the rest, without root - once per version, however many requests ask for it at the same time, and never because somebody merely opened a screen. It is fetched where a download is expected and visible: during an install, or when an operator chooses that version on the startup screen. Starting a server asks for it too, as the last resort, and that is the only request that may wait for one. |
| SHA-256 verified downloads | Every jar/JRE we fetch from the internet (Paper, Velocity, Adoptium) is checksummed before it is used. A corrupted or swapped artefact must fail loudly. |
| MariaDB 11.4 LTS `bintar` (local database mode) | The second implementation of `MySqlAdmin`: a database server the core provisions into its own volume and supervises, for an installation with no MySQL host. Fetched from `archive.mariadb.org` against the SHA-256 published beside it, x86_64 only, started on the first database rather than at boot, stopped when the core closes. |

## 4. Layout inside the volume

```
<volume>/                       the panel's server directory = our working directory
  server.jar                    the core itself, named as the host egg expects
  hydra-config.json             core config: listen port, node token, panel url, owned ports
  runtime/
    state.json                  instances, atomic write, per-entry recovery
    logs/core.log               core log (also mirrored to stdout for the host panel)
    jre/<major>/                portable JREs, checksum-verified
    db/                         local database mode: 11.4.14/ (the MariaDB bintar), data/, the socket, pid and log
    databases.json              the databases this core allocated, passwords sealed, each with its engine
    users.json, grants.json, invites.json, activity.jsonl, api-keys.json
  instances/<id>/               a real Minecraft server directory (jar, world/, plugins/)
    .install                    while an install runs; read at boot so an interrupted one is reported
    .running_pid                while the server runs; the contract that makes a hot update possible
    databases/<name>.db         a SQLite database: a file the plugin opens, no server involved
  proxy/                        velocity.jar, velocity.toml, forwarding secret
```

`<id>` is the folder name for a server this core creates. A server taken over from the previous core
keeps the folder it already had (`instances/<folder>/`, with the id derived from it), which is why the
instance record carries the folder separately from the id - `ServerLayout`, the file manager, backups
and the runtime all resolve a server through that one field.

The previous core's `servers/` folder is read as well, and a folder is looked for there when it is not
under `instances/`: taking over a volume must not require renaming somebody's world folders first.

Path safety rules (every one of them is enforced by a test):

- An instance id is `[a-z0-9][a-z0-9_-]{0,35}` and nothing else - it names a directory.
- The folder an instance lives in is validated as one path element (no separators, no `.` or `..`),
  so an adopted server cannot point outside `instances/` either.
- A jar name may not contain a separator, so it cannot point outside its instance directory.
- Every path arriving from the panel's file API is resolved and verified to stay inside
  that instance's root, symlinks included.

## 5. Process and lifecycle model

- One JVM per instance: `java -Xms… -Xmx<instance>M -XX:ActiveProcessorCount=<cpus> … -jar <jar> nogui`.
- Started in its own **process group**; stop/kill signals the whole group so no child of a
  child is left behind. `ProcessHandle.descendants()` is the fallback.
- stdout and stderr are pumped into a per-instance ring buffer and to subscribers (console
  websocket, log file). Console input goes to the process's stdin.
- States: `offline → starting → running → stopping → offline`. `running` means the JVM is
  alive and has not exited - deliberately not gated on parsing a log line, because that is
  how the host judges us.
- Stop is graceful first: `stop` on stdin → wait → SIGTERM → SIGKILL.
- The state follows the *process*, never the pipe. A run ends when the process this core started exits - not
  when the last writer of its output lets go. A grandchild that inherits that output (a wrapper script, a
  launcher that execs the real server, something a mod spawns) keeps the pipe open after the server itself is
  gone, and reading the output to its end as the end of the run would leave the panel calling a dead server
  `stopping` - and refusing to start it - for as long as that other process lives. Output is drained by a
  separate, patient thread; the process is what decides.
- The grace is the same ten minutes Wings gives a container: a stop is a request to save and shut down, and a
  world cut mid-save is damaged (a save of a just-generated tiny world was measured at fifteen seconds).
  Impatience is answered by `kill`, not by a short window, and the servers are stopped *together* rather than
  in turn so that the host's own window covers all of them at once.
- An adopted server's console is the log file it writes, and that file carries no colour: a server's own colour goes
  to the terminal a child of this core is given, never to its log. So the core colours what it reads back - a warning
  yellow, an error red, and nothing else - and leaves a line that already arrives coloured exactly as it was. Only a
  level carries a colour, in the shape a logger prints it (`[Server thread/WARN]:`), so everything else an operator
  reads - a server's ordinary output and this core's own lines alike - stays exactly as it arrived. Every line this
  core writes ends with the colour reset, which marks it finished: a core relaying that console (the keeper a
  handover leaves behind is an older build than the one being read) then leaves it alone instead of colouring it
  again by its own rules. Starting that server from the panel hands it back to the ordinary
  engine, with its console on a pipe and its commands on RCON. Stopping one is asked over RCON when the server has
  it, and signalled - the whole process tree, because what a container records is often a launcher whose real JVM is
  its child - when it does not; the signal goes out at once rather than after the window, since a server nothing was
  ever asked has nothing on its way to wait for.
- The same is true one level up. The core itself is asked to stop the way the host asks any server - a
  `stop` line on *its own* stdin (the egg's `process_configuration.stop`), or a signal - and it then asks
  every server it holds to stop before it ends: the ones it started *and* the ones it took over, because they
  run inside this container and the container ends with it, so being asked first is the only thing between them
  and a SIGKILL in the middle of a save. A server handed on to a newer core has been `released` by then, and a
  stop on a released runtime does nothing at all. The shutdown also holds the process open for as long as it
  runs: the panel's threads are what normally keep this JVM alive and the panel is closed first, so a stop left
  on the console thread alone - a daemon - was cut off in the middle, and every server was killed with the
  container instead of being asked.
- Crash restart: bounded exponential backoff, counter reset only after a stable uptime.
  A crash loop must not become a fork bomb.
- Every running server leaves `.running_pid` in its own directory and removes it when it exits.
  That file is the contract that makes a **core update** possible without restarting anybody: a new
  core finds the process by pid, verifies it is alive and is Java, reads its console from
  `logs/latest.log` (which the server writes anyway) and sends its commands over RCON. The pipe a
  child was started with cannot be inherited, and this is said out loud rather than faked: without
  RCON an adopted server cannot be commanded, only signalled.
- `POST /api/client/system/update` performs the handover: the new jar is proven to start
  (`--version`) before anything changes, the panel port is released, the new core binds it and
  adopts the running servers, and the **old process stays alive** as the container's keeper - it
  drains its children's pipes for ever (a closed pipe would kill them) and never stops a server it
  handed over. The container dies with its main process, so nothing here may exit.
- Local database mode adds one more child, and it obeys the same rules: `mariadbd` is started by the
  first database request (never at boot, and its archive is not even fetched until then - the one fetch is
  shared by every database that ever uses it), stops when the last database is dropped or when no running
  server has databases and nothing has used it for five minutes, and writes a pid file of its own so the
  successor core in a hot update adopts it instead of starting a second one on the same port. Its data
  stays on disk; whatever needs it next starts it again, measured at 967 ms on a host that has run it once.
- An idle panel gives back what it is holding. A JVM keeps the heap it committed until a collection
  uncommits it, and an idle panel allocates too little to make one happen: six megabytes of live objects
  were measured sitting in 254 MB of committed heap. When no server is running and nothing has asked the
  panel for anything for five minutes, it runs that collection deliberately and says what it gave back
  (`200 MB of heap was given back`). The pause is never paid by a running server or by an operator.

## 6. Security

- **The panel has its own users**, stored in `runtime/users.json`: PBKDF2-HMAC-SHA256 with a
  random salt, never plaintext. On first boot, when no user exists, the core creates `admin` with
  a generated password, prints it once and writes it into `hydra-config.json`; the operator changes it in
  the panel. Later boots name where the password is kept and never print it again, and the console never
  lists credentials - it ends up in screenshots. `hydra-config.json` is the only configuration file: the
  previous core's `config.json` is not read at all. If `hydra-config.json` is missing, it is written on the
  next boot with the settings in use and without an owner whose password the panel cannot know (accounts
  stay in `runtime/users.json`).
- A login returns a bearer token, kept in `sessionStorage` by the panel and sent on every
  request. No cookies means no CSRF surface; every state-changing route requires the token.
- The daemon API additionally accepts a **node token** (`Authorization: Bearer <node token>`), so
  an external Pterodactyl panel can act as an administrator (`POST /api/update` persists it).
- File downloads/uploads use signed, expiring URLs, the way Wings does.
- Taking over a volume from the previous core takes its servers (see section 3) and nothing else from it:
  its `config.json`, its accounts and its settings are not read.
- Websocket auth is a JWT (HS256, panel secret) carrying `server_uuid`, `user_uuid` and permission
  claims; `exp` and the server uuid are both validated. The console socket behaves like the daemon's: it
  pushes statistics every two seconds without being asked, announces `token expiring` inside the last
  minute and `token expired` afterwards, and accepts a second `auth` on the same socket as a renewal
  (one pump only), so a panel left open reconnects and keeps working. An expired token of ours is
  answered `token expired` and the socket stays open; a forged one is answered `jwt error`. Neither
  closes the socket with a code the interface would never retry.
- Tokens and panel secrets never reach the log.
- Disk quota is enforced on write, counted per instance; a backup temporarily counts toward
  the quota that produced it.

## 7. The network

The host publishes **one** game port, so exactly one process may own it: the proxy.

- A server created from Velocity or BungeeCord becomes the proxy: it binds `0.0.0.0:<public port>`
  and there is only ever one, because a second would fight the first for that port.
- Every other server binds `127.0.0.1:<internal port>`. They are reachable only through the proxy,
  which is both the design and a security property: nobody can skip the proxy by connecting to a
  backend directly, because no backend listens on an interface the host publishes.
- `velocity.toml` (or BungeeCord's `config.yml`) is written from the core's own list of servers **each time the proxy starts**.
  A proxy configured yesterday is a server that exists and cannot be reached. A server created
  after the last start is therefore reachable after the next proxy start, and the operator does not
  maintain a second list by hand.
- Backends are configured for Velocity's modern forwarding with a secret created once and reused.
  A backend configuration the operator has already tuned is never overwritten - taking over a file
  someone edited is worse than leaving it as they left it.
- An operator who bought extra ports declares them (`ownedPorts`); such a server may bind `0.0.0.0`
  and be reached directly. That same list is the pool the Network screen assigns allocations from: a
  server's primary port is `port`, its extras are `allocations`, an allocation is named by its port
  (`id`), and promoting another port makes it the primary one and writes it into `server.properties`, so
  the screen and the server never disagree. A port outside `ownedPorts` is never handed out - the host
  does not map it, so it would be a promise nobody can keep - and the panel's own port and the
  container's main port are never handed out either.

## 8. Non-goals for stage 1

Bedrock, Docker/OCI isolation per server, SFTP, egg install scripts, server transfers, multi-node
clustering, Windows as a runtime host (the code stays portable; the deployment target is Linux).

Per-server databases used to be on this list. They are wired now, and an operator chooses the engine for each
one: point the core at a MySQL host an operator runs (`database.host`), let it provision and supervise a
MariaDB of its own (`database.mode = "local"`), or create a SQLite file inside the server's own folder.
The panel offers only the engines this configuration can actually create, and a database remembers which one
serves it. All of them are the same panel screen, the same `DATABASES` permission, and the same statements
behind a different `MySqlAdmin` implementation (see `docs/SOFTWARE.md`).

PostgreSQL is the obvious fourth and is deliberately not half-built: it has no portable Linux distribution the
way MariaDB has a bintar, so a local one needs an XZ-packed build and a real instance to verify the statements
against, and an external one needs a second host configuration.

## 9. Risks we are not pretending away

- The host may consider subprocess fan-out a violation of its terms. That is the operator's
  call, not a technical one.
- Extra allocations are invisible to the container, so purchased ports must be declared by
  hand. The core validates that each declared port is actually bound by a child.
- One container's worth of CPU/RAM is the hard ceiling for everything running inside it,
  proxy included.
- Stage 2 (a host that forbids subprocesses) needs a different engine behind the same
  control plane: several worlds inside one JVM process. Nothing in the API layer assumes
  processes, so the interface survives; the engine does not.

## 10. Updating the core itself, hot

The hosting panel stops the container when its main process exits, and every Minecraft server is a
child of that process. So a core update is a **handover**, not a restart:

1. the operator drops the new jar into the volume and calls `POST /api/client/system/update`
   with `{"file": "...", "confirmed": true}`;
2. the running core proves the jar works by starting it (`--version`) and refuses, with the reason,
   anything that is not a core, does not run, or is the build already running;
3. the panel listener is stopped - that is the only downtime, seconds;
4. the new core starts, adopts the running servers by their pid files, and binds the same port, then
   writes the handover token to `runtime/.takeover-ready`;
5. the old core stops listening for ever, marks every server `released` so a later `stop`/`close`
   cannot reach it, and **stays alive**: it drains the pipes of its children (a closed pipe kills
   them) and does nothing else. Its main thread would otherwise return the moment Jetty stops, which
   would end the process and take the container with it - hence the keeper thread, which is the whole
   reason the handover can be hot at all.

The keeper is also what keeps the host's console working. The container's standard input stays with the process
the host started, and a successor is spawned with a pipe of its own that nothing would ever write to - so the
keeper forwards every line it reads to the core that runs the servers (a `stop` included, which must stop them
rather than end the keeper underneath them), and ends the container when that core ends: a keeper with nothing
behind it is a container the host still counts as serving while no panel answers.

Only the process the host started says that the container ends. A core updated twice without a restart leaves
a chain of keepers, each watching the one below it; a keeper that was itself a handover has its own predecessor
still watching, so it ends quietly instead of announcing an ending that has not happened yet (it used to print
the same line once per update).

The console therefore belongs to whichever process the container itself started, and that is always one build
behind the core being read. A keeper from before this forwarding existed (anything older than 1.1.3) reads every
line and does nothing with it, so an operator on such a build who updates twice in a row finds the console silent
- which reads as the whole hot update being broken. One restart of the container hands the console over for good:
after it, every update follows, however many of them there are. The core that takes the panel over says that in
its own console rather than leaving the operator to work it out.

Nothing about that needs a jar dropped in by hand any more. The core asks GitHub for its own newest release
(`docs/API.md`), and an operator updates it from the hosting panel's console. The release API is asked
first, and when it refuses - sixty requests an hour per address, shared with every other container behind
the same hosting address - the check reads the same tag, jar and digest from the public release pages,
which have no such quota. A rate limit therefore costs the notes and the asset's declared size, not the
update.

- `update` checks the published releases and, when one is newer, downloads it, verifies it against the
  digest GitHub publishes for that asset, hands the panel over as above, and then
- **leaves the new jar in place of the file this container starts the core from**, keeping the old one beside
  it as `<name>.previous`. A container restart then starts the new version rather than going back to the
  old one; where the running jar cannot be moved (a JVM on Windows holds its own), the release keeps its own
  name, the old core is left untouched, and the console says which file the new core actually runs from.
- `autoupdate on` makes that happen at every start, on its own thread once the panel is already serving, and
  writes the choice into `hydra-config.json`; `HYDRA_AUTO_UPDATE` in the host's environment overrides the
  file, so an egg can decide it in its startup variables.