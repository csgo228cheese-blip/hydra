# HYDRA Core

HYDRA Core 1.2.4.

One jar that runs many Minecraft servers inside a single Pterodactyl container, and serves the panel
you manage them from.

The hosting panel starts a container and believes it is running one Minecraft server. This jar takes
that place: it becomes the `server.jar` the egg starts, keeps every real server alive as a subprocess,
and answers the panel's own interface with Pterodactyl's built frontend. An operator gets the screens
they already know, for every server, from one process. It also speaks the Wings daemon API, so an
existing Pterodactyl panel can drive the same jar.

There is no root, no Docker and no PHP. A jar, some JSON, and downloads verified against the checksum
their publisher signs them with.

## How it works

```
hosting panel  ->  container  ->  java -jar hydra-core.jar
                                     |-- the panel's interface, served from inside the jar
                                     |-- the Wings API, so a stock panel can drive it
                                     +-- one child process per Minecraft server
```

The startup command belongs to the host's egg, so the core is a jar. It reads the port and the memory
ceiling from the environment the host sets (`SERVER_PORT`, `SERVER_MEMORY`), runs its servers as child
processes inside the same container, and shares the container's memory, CPU and disk between them.
Only the ports the host allocated are reachable from outside.

## What it costs when it is doing nothing

A panel should be free when nobody is using it, so this is measured rather than assumed.

- **Processor.** In one 60-second recording of an idle panel the JVM produced a few dozen execution samples,
  and almost all of them were its own instrumentation: the core's code appeared in none. The remaining
  timers are the runtime's, not the core's. One 20-second scheduler tick and one update check at startup are
  the only periodic work there is, and neither is visible in a profile.

  ```
  jcmd <pid> JFR.start settings=profile duration=60s filename=idle.jfr
  jfr summary idle.jfr
  ```

- **Memory.** A JVM keeps the heap it has committed until a collection uncommits it, and an idle panel
  allocates too little to make one happen: six megabytes of live objects were measured sitting in 254 MB of
  committed heap. The core now notices that itself. When no server is running and nothing has asked the panel
  for anything for five minutes, it runs the collection deliberately and says what it gave back:

  ```
  [hydra] the panel is idle; 199 MB of heap was given back (55 MB committed, 15 MB in use)
  ```

  Trimming never happens while a server is running, and at most every ten minutes, so the pause is only ever
  paid when nobody is there. The startup banner prints the limit the start command gave the JVM, because that
  is where the number comes from:

  ```
  heap           : 6 MB in use, 254 MB committed, up to 4028 MB allowed
                   an idle panel needs a few tens of megabytes; -Xmx512M in the start command makes that allowance honest
  ```

  `-Xmx512M` (or `-XX:MaxRAMPercentage=25` on a small container) in the egg's start command is the honest
  setting for a panel; the allowance only bounds how far the heap may grow, and it is what an operator sees
  as "the panel uses hundreds of megabytes".

## Requirements

- To run: any Java 17 or newer that the hosting egg provides.
- To build: JDK 17 or newer and Maven 3.9 or newer.

## Build

```
mvn clean package
```

The result is `target/hydra-core.jar`, bytecode target Java 17. The interface assets ship inside the
jar, so there is no second build step. `mvn test` runs the suite; a few tests that need a live
database or a real download are tagged `live` and excluded by default.

## Run

In a Pterodactyl container, put the jar in the server's volume, name it in the egg's startup command,
and start the server:

```
java -jar hydra-core.jar
```

Standalone, in any empty directory:

```
mkdir hydra && cd hydra
java -jar hydra-core.jar
```

The first start prints what it decided to standard output, which is the console the host shows: the
panel's address, the child JVM it found, and, when no owner is configured, a generated password to sign
in with. That password is printed on that boot and never again; from then on it lives only in
`hydra-config.json`, and the console shows where it is kept rather than the password itself. Servers then
live in `instances/<id>/` and the core's state in `runtime/`.

## Configuration

The host's environment supplies the port and the memory ceiling. Everything else comes from
`hydra-config.json` in the same directory, which the core creates on first start:

```json
{
  "listenHost": "0.0.0.0",
  "listenPort": 8080,
  "owner": { "username": "you", "password": "a long password" },
  "ownedPorts": [25566, 25567]
}
```

- `owner` is the account the panel starts with. A stock password is never adopted; the core prints a
  generated one instead.
- `ownedPorts` declares the extra ports an operator wants to hand out. The host's allocation is the
  only one reachable from outside, so anything else has to be declared here. The Network screen of any
  server hands these out as allocations: the primary port plus as many extras as an operator assigns,
  each with its own note, and the panel's own port and the container's main port are never handed out.
- `email` is off by default and stays off unless you configure SMTP. With it off, an account is
  identified by its username and "forgot your password" is absent. With it on, an address becomes part
  of an account and a reset link is built from `panelUrl`, never from a request header.
- `database` is where a server's databases come from. Name a host you already run:

  ```json
  "database": { "host": "mysql.example.com", "port": 3306, "username": "hydra", "password": "a password", "limitPerServer": 3 }
  ```

  or ask the core to run one itself, with no host at all:

  ```json
  "database": { "mode": "local", "localPort": 3306 }
  ```

  Local mode fetches MariaDB 11.4 LTS (343 MB, SHA-256 verified) into `runtime/db/` and starts it only
  when a server creates its first database, then stops it when the core exits. It is x86_64 only,
  because MariaDB publishes no aarch64 bintar; another architecture is refused with the reason. With no
  `database` section the feature is off and the panel hides its Databases screen.

  It is never fetched until somebody asks for it: nothing is downloaded at boot, and the first database
  created on a local engine starts the one fetch that every later database reuses - an engine is fetched
  once, never once per database. The dialog shows how far that fetch has got, from the core's own byte
  count, and the create completes by itself when it is ready.

  It does not run idle either. The server starts with the first database that needs it, and is stopped again
  when the last database is dropped, or when no running server has databases and nothing has used it for
  five minutes. Nothing is lost by that: its data stays on disk, whatever needs it next starts it again
  (under a second on a host that has run it once, measured), and the only cost of a restart is one slow
  first query. A server that has databases in the panel gets them started for it before it starts, and the
  panel's own database screens start it the same way.

- an operator chooses the engine for each database, and the panel only offers the ones it can create:

  | Engine | What it is | Cost |
  |---|---|---|
  | MariaDB | a server inside this core's volume, in local mode | one shared archive, fetched on first use |
  | MySQL | the host configured above | nothing; it is already running somewhere |
  | SQLite | a file in the server's own folder, databases/<name>.db | nothing: no server, no account, no download |

  A database remembers which engine serves it, and the panel shows that next to its host, so a SQLite file
  is never mistaken for a host one can reach. SQLite works even when no database host is configured at all,
  which is what makes the Databases screen useful on a bare install.
- `autoUpdate` decides whether the core updates itself at every start without being asked. It is off
  unless it is written down, and an operator can turn it on from the hosting panel's console instead of
  editing this file:

  ```
  autoupdate on
  ```

  `HYDRA_AUTO_UPDATE=true` in the host's environment does the same and wins over the file, so an egg can
  decide it in its startup variables.
- `updateCheck` decides whether that one check at startup happens at all. On unless it is turned off:
  a core that never says whether it is current is a core nobody can keep current.
- `updateIntervalMinutes` asks for a background check every so many minutes, and a check that finds a newer
  release installs it at once. Off unless it is written down, because an unattended update costs a few
  seconds of panel time:

  ```json
  "autoUpdate": true,
  "updateIntervalMinutes": 60
  ```

  Both are also environment variables, which win over the file: `HYDRA_UPDATE_CHECK`,
  `HYDRA_UPDATE_INTERVAL_MINUTES`. With nothing written down, a core checks once at startup, says what it
  found, and never updates itself.

## The panel

- `/` is the interface. Sign in as the owner.
- `New Server` on the server list opens the dialog that creates a server and downloads its software.
- `/admin` is the administration page: what is running, the databases handed out, accounts and
  invitation codes, the audit log, and the settings this process runs under. Pterodactyl's own
  administration area is PHP and is not part of this jar, so its link lands here.
- `/servers` lists every server with its limits, disk and backups.
- `/auth/register?invite=<code>` is where somebody signs up. The administration page hands out the
  codes.

A server's Startup screen holds its numbers: the jar, the Java version, the JVM and application
arguments, its memory, the cores its JVM is told it has, and the disk limit of its own folder. Limits
are enforced when a server starts or a file is written, and the command line shown on that screen is
the one that actually runs, heap ceiling included. A Java version that has to be fetched is fetched
during an install or when the version is changed, so opening a page never starts a download.

Files are edited in the panel's own file manager. Its editor reads and writes UTF-8, and a selector next to
its Save button names another character set for a file that was saved in one (ASCII, Windows-1251, KOI8-R,
UTF-16 and the rest): the file is then read and written in that set, and a file whose bytes do not match
the chosen one is refused with an error naming the choice instead of being shown or saved as mojibake.

Plugins and mods come from a screen inside a server's navigation. It searches Modrinth, and CurseForge
when a key is configured, and installs into the folder that server's loader actually reads:
`panel/screenshots/marketplace-results.png`.

## Updating the core while the servers keep running

Put the new jar in the volume, through SFTP or the panel's file manager, and ask for the handover:

```
curl -X POST http://<node>:<port>/api/client/system/update \
  -H "Authorization: Bearer ptlc_..." -H "Content-Type: application/json" \
  -d '{"file": "hydra-next.jar", "confirmed": true}'
```

The new jar is checked by running it (`--version`) before anything changes, so a jar that is not a core
is refused while the panel is still there to say so. Then the panel releases its port, the new core
binds the same port, and it takes every running server over through the pid file each one leaves
behind. Its console is read from the log file the server writes anyway, and its commands go over RCON,
so a player never sees the update. The old process stays resident as the container's keeper, because
the container dies with it, and it hands the console on: every line typed into the hosting panel goes to
the core that actually runs the servers, and the container ends when that core does. Only the process the
host started announces that ending; a keeper created by a handover is itself a successor with its own
watcher above it, so it goes quietly and the line is printed once, however many updates came before.

That console, though, belongs to the process the container started, so it is always one build behind the
core being read. A core older than 1.1.3 (which is when the keeper began passing lines on) ignores what is
typed there after an update: restart the container once, which saves and stops the servers, and from then on
the console follows every update, however many of them there are.

## Updates from GitHub

The core knows where it is published and can say whether a newer release exists. It asks GitHub once at
startup, in the background, and prints a single line:

```
[hydra] version 1.1.2 is running; v1.1.3 is the newest release: https://github.com/csgo228cheese-blip/hydra/releases/tag/v1.1.3
```

The release API is asked first because its answer carries the notes and the size. That API allows sixty
requests an hour per address to anyone without a token, and a hosting provider's address is shared by
everybody on it, so a refusal there is not treated as a failure: the check reads the same facts from the
public release pages instead - the latest release address redirects to the tag, and the tag's asset page
names the jar and prints its digest, neither of which has a quota.

The same answer is on the API, and installing that release is the handover above with the download done
for you:

```
curl -s http://<node>:<port>/api/client/system/updates \
  -H "Authorization: Bearer ptlc_..."

curl -X POST http://<node>:<port>/api/client/system/updates \
  -H "Authorization: Bearer ptlc_..." -H "Content-Type: application/json" \
  -d '{"confirmed": true}'
```

The jar is downloaded from the release and checked against the digest GitHub publishes for that file, so a
download that arrives short or altered is refused before it can become the process the container runs. A
transfer that breaks off is picked up where it stopped - six attempts, each asking for the rest with a range
request, with the pause between them growing - because a container's link can be slow enough that ten megabytes
take an hour and one dropped connection should not lose all of it. A transfer that goes completely quiet for a
minute is treated as broken rather than read for ever, and a connection gets a minute to be made at all, which is
what a slow link needs and what "HTTP connect timed out" was.
Both calls are for administrators, and the result of a check is remembered for ten minutes rather than
asked again on every page. Nothing about the panel depends on any of it: a core that cannot reach GitHub
says why and carries on serving.

A release is published from this repository as a tag, a jar built from that tag, and a release whose asset
is that jar. The version a core reports is `Launcher.VERSION`, and the repository it reads is
`Updates.DEFAULT_REPOSITORY`.

Version numbers are `x.y.z` with `z` running from 0 to 9: after `1.0.9` comes `1.1.0`, and after `1.1.9`
comes `1.2.0`. There is never a two-digit last part - the middle number is the step that follows the ninth
release of the one before, whatever the changes were.

### From the hosting panel's console

An operator who is already watching the container does not need a browser and an API key. The core reads
its own standard input, which is the console the hosting panel shows, and understands three commands
besides the words that stop it (and after a core update, the keeper that holds the container passes those
lines on to the core that runs the servers):

```
update            checks the published releases and, when one is newer, installs it and restarts the core
autoupdate on     updates at every start without being asked, and remembers it in hydra-config.json
autoupdate off    stops doing that
```

`update` answers in that same console: the version that is running, the release it found, the download and
its digest check, then whether the handover succeeded. Nothing changes when there is nothing newer, when
GitHub cannot be reached, or when the release cannot be installed, and it says which of those it was.

After a successful update the new jar is left in place of the file the container starts the core from, with
the old one beside it as `<name>.previous`, so a restart of the container starts the new version rather
than going back to the old one. `autoupdate on` is the same check at every start, on its own thread, after
the panel is already serving: a GitHub that is slow or blocked never delays a core that is ready.

## API

The client API lives on the panel's port. Make a key under `Account` then `API Credentials`, and:

```
curl -s http://127.0.0.1:8080/api/client -H "Authorization: Bearer <identifier><secret>"
```

It is the same API the interface uses, so a script can do everything the panel can: power, console,
files, backups, startup parameters, schedules, subusers, installs. Keys are stored as digests, can be
pinned to addresses, are rate limited, and stop working the moment they are deleted. `docs/API.md` has
the endpoint map, recipes, and `tools/hydra-api.ps1`.

## Documentation

| File | What it says |
|---|---|
| `docs/ARCHITECTURE.md` | the environment the core is welded to, and the decisions that follow from it |
| `docs/API_CONTRACT.md` | the daemon API this core implements, and where it differs from stock Wings |
| `docs/API.md` | the client API: keys, endpoints, recipes |
| `docs/COMPATIBILITY.md` | which panel features and addons work, and which cannot |
| `docs/SOFTWARE.md` | the verified sources for downloading a server core |
| `panel/` | the adaptation of the Pterodactyl panel: the patch set and the contract taken from the panel's side |

## Licence and credits

This project is under the GNU Affero General Public License v3.0, in `LICENSE`. The text there is the
canonical one, unmodified, so tooling recognises it as AGPL-3.0.

AGPL is the licence this project wants to be under: it is free to use, run, modify and sell, and section 13
adds one thing - whoever offers it to others as a network service has to offer them the source of the
version they are being served. A panel is exactly that kind of program, so the rule lands on us as well:
each release is built from a tag in this repository, and that tag is the source of the jar.

Earlier releases were MIT (1.1.8 and before) and GPL-3.0 before that. A licence cannot be taken back from
anybody who already received the code, so those copies keep the permissions they came with; 1.1.9 is the
first release under AGPL.

The interface is Pterodactyl's built frontend, redistributed under its MIT licence, which ships inside
the jar as `src/main/resources/web/pterodactyl-LICENSE.md`. The daemon API this core implements is the
one Wings speaks, also MIT licensed; `docs/API_CONTRACT.md` records where this core follows it exactly
and where it deliberately does not. Both notices travel inside the jar, together with this project's own
`LICENSE`, and the MIT parts stay MIT: their terms are compatible with being carried in an AGPL work.
