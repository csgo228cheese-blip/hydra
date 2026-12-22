# What works, and what cannot

HYDRA Core 1.2.4.

The panel is **the Pterodactyl interface's own built assets**, served from inside the jar and fed by
this core: console, power, live graphs, file manager, subusers with per-server permissions, startup
parameters, backups, the activity log and the account screens are the interface the operator already
knows. This document says exactly which of its screens are wired, and which can never be.

## 1. Wired to the core

| Screen | What it does | Permission it needs |
|---|---|---|
| Dashboard | the servers a person may see, with their live state | any grant on the server |
| Console | websocket output and commands, plus a REST log tail | `CONSOLE_READ`, `CONSOLE_WRITE` |
| Files | listing, editing, creating folders, renaming, copying, deleting, archiving, chmod, upload and download through signed links; the editor reads and writes UTF-8 by default and offers a character-set selector for files saved in another one | `FILES_READ`, `FILES_WRITE` |
| Backups | create, download, restore, lock, delete | `BACKUPS` |
| Databases | create, view (with the password), rotate the password, delete - MySQL databases on the host named in `hydra-config.json`, or on a MariaDB the core provisions and runs itself when the section says `"mode": "local"` | `DATABASES` |
| Startup | the jar, the Java version, JVM arguments, application arguments, each editable, with the command line they produce | `STARTUP` |
| Users | who has access to this one server and what they may do there | `USERS` |
| Settings | rename, reinstall, and delete the server - its files, its access, but not its backups unless the operator asks for them too | `STARTUP` |
| Activity | who did what on this server | `ACTIVITY` |
| Account | identity, the person's own activity | signed in |
| *(ours)* Servers | every server this core runs: state, limits, disk, backups, and the backups of servers that no longer exist, with one button that clears them. Read-only on purpose - creating and deleting live in the dialogs below | administrator |
| *(ours)* Admin | what is running, the databases that have been handed out, the accounts, the invitation codes (hand one out or withdraw it), the audit log and the settings this process runs under. Pterodactyl's own administration area is PHP, so its "Admin" link lands here instead of on the interface's 404 | administrator |
| *(ours)* New Server | a dialog, not a screen: opened by the button on the list of servers. Pick a core (or a modpack) and a version - only versions that can actually be installed are offered - name it, set its limits | administrator |
| *(ours)* Delete Server | a dialog, not a screen: a card on the server's own Settings screen, next to "Reinstall Server", cloned from it. It asks for the server's name to be typed out, and offers to take the backups with it | administrator |
| *(ours)* Register | sign up with an invitation code | a code from the owner |
| *(ours)* Marketplace | plugins and mods that fit this server, searched in Modrinth (and CurseForge when a key is set), installed into `plugins/`, `mods/` or `world/datapacks/`; a section of the server's own navigation, built from the panel's components | `FILES_WRITE` |
| Client API | the same endpoints the interface calls, authenticated by a per-account key instead of a session cookie; the key is made on the account screen and is shown once | the account's own rights |
| Two-factor | set up an authenticator app from the account screen, with recovery codes; the sign-in then stops at the checkpoint | signed in |
| Password reset | "forgot your password" mails a one-use link, when email and a mail server are configured | signed out |

## 2. Deliberately absent

SFTP, port allocations and server transfers. None of them is possible without root, and the host gives
us nothing to build them on.

They are absent in a way that is visible rather than confusing:

- The subuser dialog renders only the permission groups the core honours, because it is built from
  the catalogue at `/api/client/permissions`. Allocations and SFTP simply are not offered.
- The interface shows a screen when the server object's `feature_limits` allows it. Backups report
  three, so that screen appears; databases report the configured limit - or zero when there is no
  database server at all (no host named and no local mode), in which case that screen hides itself
  rather than offering something that cannot work.
- Anything not wired answers `501` with a readable reason. An unimplemented endpoint that returns an
  empty list looks like a bug in the interface, and that is worse than an honest refusal.

Per-server MySQL databases used to be on this list. They are wired now, against the MySQL or MariaDB
host named in `hydra-config.json` (see `docs/SOFTWARE.md`); with no host named the screen stays hidden
and the endpoint says exactly that. A `"mode": "local"` section needs no host: the core downloads a
portable MariaDB 11.4 LTS into `runtime/db/`, runs it as a child, and hands out databases from it - the
same screen, the same statements, the same permission. It is x86_64 only, and refuses a host that
cannot run it before downloading anything.

## 3. Addons

A Pterodactyl addon is PHP running inside a panel, and it reaches a server through the panel's
client API, which forwards to the daemon's `files/*`, `power` and `commands` endpoints. Those exist
here - an addon that installs a plugin or a mod jar into a server works against this core's
endpoints.

The honest caveats:

- This jar **is** the panel. It does not run PHP, so an addon cannot be installed *into* it. Running
  an addon means running a stock Pterodactyl panel and pointing it at this core's daemon API.
- Addons that assume Docker images, egg install scripts or SFTP cannot work, for the reasons above.
  (Databases are not on that list: an addon that manages a server's databases through the client API
  reaches this core's own Databases endpoints, which are the same shape upstream's panel serves.)
- A marketplace is therefore better built into the core than borrowed: the core already knows how to
  fetch and verify artefacts from the providers it supports, which is the harder half.
  (`reference/hydra` holds a previous marketplace module: its architecture is worth reading, its code
  is not.)

## 4. Server software

| Provider | Verified | Checksum |
|---|---|---|
| Paper, Velocity, Folia | yes, live | sha256, plus the minimum Java and the recommended JVM flags |
| BungeeCord | yes, live | no checksum is published for it; the catalogue says so instead of inventing one |
| Version lists | stable only | prereleases (`-pre`, `-rc`, snapshots) are left out of what the install screen offers |
| Vanilla | yes, live | sha1 |
| Purpur | yes, live | md5 |
| Fabric | yes, live | none published - the catalogue says so instead of pretending |
| Forge, NeoForge | **not yet** | they publish an installer rather than a server jar, which needs an installer run and a second launch shape (an argument file instead of `-jar`) |

## 5. Coming from the previous core

Put this jar where the old one was and start it; the previous core's folder of servers (`servers/`) is
read as it is - renaming it to `instances/` is optional, not required. The folders are adopted
read-only: the core writes nothing inside them and keeps their names. `data/servers.json`, when it is
there, supplies the memory, CPU count, Java version, jar and port; otherwise they come from
`server.properties` and from what the jar declares, and a recorded Java version is raised if the jar
needs a newer one. The version it settles on is always one this core provides (8, 11, 17, 21, 25) and
the startup report says so when it differs from the record; the panel's startup screen refuses any
other version instead of quietly running the server on something else. A server keeps listening where
it listened, so a setup that worked keeps working.

The previous core's `config.json` is not read at all: the panel reads `hydra-config.json` and nothing else, so
its bind address, its port and its owner account are this core's own from the first boot. A missing
`hydra-config.json` is written on the next start with the settings in use - with a generated owner password
when there is no account yet, and without one when the accounts already live in `runtime/users.json`. The
panel's accounts (`runtime/users.json`), two-factor settings and marketplace data are this core's own too.

PaperMC's old API answers `410 sunset`; anything still pointing at it is broken, including most
guides. The live one is `fill.papermc.io/v3`.
