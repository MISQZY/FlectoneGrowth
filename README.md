# FlectoneGrowth

FlectoneGrowth is a Minecraft server plugin that grows a player's in-game
height gradually over played time, instead of every player being the same
fixed size from the moment they join. Height is applied through the vanilla
scale attribute, so it works with any resource pack or skin and needs no
client-side mod.

## Requirements

- **Java:** 21 or newer
- **Server:** Minecraft 1.20.5+ (Spigot, CraftBukkit, Paper, Purpur, or other Bukkit-API forks; Folia is not supported)
- **Proxy (optional):** Velocity 3.4+ / 4.x (for live cross-server sync)

## Features

### Growth

- **Gradual growth over played time.** Each player grows from a configurable
  minimum height toward a maximum, linearly, based on time spent online —
  not real-world offline calendar time. Growth can also pause automatically
  while a player is boxed in by a ceiling or opposing solid walls
  (`growth.pause-when-boxed-in`).
- **Fixed or randomized growth duration.** Either every player takes the
  same configured number of minutes to reach full height
  (`growth.time-minutes`), or — if a min/max range is configured instead
  (`growth.time-min-minutes` / `growth.time-max-minutes`) — each player is
  assigned their own random target on first join, persisted so it stays the
  same across restarts.
- **Per-gender height caps.** Gender types are fully configurable in
  `gender.yml` — add, rename, or alias as many as you like, each with its
  own maximum height — or turn the whole gender system off and use one
  shared cap for everyone.
- **Manual overrides.** Players (or admins, for other players) can set an
  exact custom height at any time, which is then respected as-is instead of
  being overwritten by the growth curve. Setting a gender that caps below an
  existing custom height clamps it down automatically.

### Networks and cross-server play

- **Centralized playtime tracking.** On a network sharing one database
  (`network.sync-enabled: true`), a player's growth-driving playtime is
  tracked centrally instead of separately per server, so splitting time
  between backend servers doesn't desync their growth. Two settings apply
  per server, not network-wide:
  - `network.per-server` — track this server's played time in its own
    bucket instead of contributing to one network-wide total.
  - `network.include-server` — whether time spent on this server counts
    toward growth at all; set to `false` on a hub/lobby so idling there
    doesn't help a player grow.
- **Live cross-server sync.** A lightweight Velocity proxy relay
  (`minecraft/velocity`) propagates cache-invalidation signals between
  backend servers immediately so sibling servers re-read authoritative state
  from the shared database instead of waiting for a player to reconnect.
  Optional: skip the proxy install entirely on a single-server setup.
- **FlectonePulse-aware.** If FlectonePulse is installed, FlectoneGrowth can
  reuse its configured server identifier (through its stable Java API),
  route chat messages through FlectonePulse's own delivery pipeline, and
  match its `<fcolor:N>` color palette. Each of these is toggled
  independently in `integrations.yml`.

### Storage

- **Four backends:** H2 (embedded single-JVM, zero external DB setup, the default),
  MySQL, MariaDB, or plain YAML files — switch with `storage.type`.
- **Lazy runtime SQL driver loading.** To keep the distributable JAR lightweight (~3 MB),
  the JDBC driver for the configured SQL backend (`H2`, `MYSQL`, or `MARIADB`) is downloaded
  once from Maven Central via Flectone's Libby fork into `plugins/FlectoneGrowth/libs/`,
  verified against a pinned SHA-256 checksum, and loaded inside an isolated classloader.
  Air-gapped/offline servers can place the driver JAR manually at the path logged on startup
  (or switch `storage.type` to `YAML`).
- **Configurable table prefix.** `storage.database.table-prefix` (default
  `flectonegrowth`, separator added automatically) lets a network sharing
  one physical MySQL/MariaDB/H2 database run multiple FlectoneGrowth
  instances side by side without their tables colliding. Legacy
  `playergrowth_*` tables from pre-rebrand installs are renamed automatically
  when using the default `flectonegrowth` prefix.
- **Configurable connection parameters.** `storage.database.params` lets you
  override the JDBC URL's query string (e.g.
  `sslMode=REQUIRED&characterEncoding=utf8` for MySQL or
  `sslMode=verify-full&timezone=UTC` for MariaDB) instead of using the
  built-in defaults. Only a strict allowlist of safe TLS, encoding, timezone,
  timeout, and statement/batching parameters is accepted.
- **Automatic fallback.** If the configured backend fails to initialize on
  startup, FlectoneGrowth falls back to YAML storage and logs a warning
  instead of leaving the plugin half-broken.

### Integrations

- **PlaceholderAPI support.** 14 `%flectonegrowth_*%` placeholders (listed
  below and via `/papi info flectonegrowth`), safe to evaluate from async
  chat/TAB/scoreboard threads and supporting offline players too.
- **API for other plugins.** A typed, read-only Java API
  (`FlectoneGrowthAPI`) registered through Bukkit's `ServicesManager`,
  plus Bukkit events (`PlayerScaleChangeEvent`, `PlayerGenderChangeEvent`,
  `PlayerMaxGrowthReachedEvent` in `org.misqzy.flectonegrowth.bukkit.api.event`).
  Per-player API methods read thread-safe in-memory snapshots (safe from main
  and async threads) and return `Optional`/`OptionalLong` for currently
  online, loaded players (empty when offline or still loading).
- **Per-integration toggles.** `integrations.yml` lets you turn off
  PlaceholderAPI support or any individual part of the FlectonePulse
  integration independently. Everything defaults to on.

### Messages and locale

- **Localized messages.** Bundled English (`en`) and Russian (`ru`)
  translations, fully MiniMessage-formatted; more locales can be added by
  dropping in another `messages_<locale>.yml` (missing keys cascade back to
  the configured default locale and English).
- **Per-player locale.** Each player sees messages in their own Minecraft
  client language when a matching translation file is loaded, falling back
  to `config.yml`'s configured `locale` otherwise (and for console senders).
- **Theme colors.** Every message supports `<primary>`/`<secondary>`
  theme-color tags configurable in `config.yml`, alongside `<fcolor:N>` and
  standard MiniMessage tags.

### Operations

- **Safe config/database migrations.** Upgrading merges newly added config
  keys automatically without discarding customizations or comments (after
  backing up files into `backups/`), and applies idempotent database schema
  migrations automatically.
- **Update notifications.** Checks GitHub tags once on startup for a newer
  stable version; if one exists, warns in console and notifies players with
  `flectonegrowth.update-notify` (default: op) on join. Disable with
  `update-checker.enabled: false`.
- **Live reload.** `/flectonegrowth reload` re-reads `config.yml`,
  `gender.yml`, `integrations.yml`, and `localizations/messages_*.yml` off
  the main thread, updates PlaceholderAPI registration, and refreshes
  already-online players. Toggling `network.sync-enabled` or changing
  `server` / `flectonepulse.server-id` still requires a server restart.

## Supported platforms

| Module | Use when... |
|---|---|
| `minecraft/bukkit` | Your backend server — works unmodified on Spigot, CraftBukkit, Paper, Purpur, and any other Bukkit-API server software. Detects Paper's native Adventure support at runtime (compatible across MC 1.20.5–1.21.x and 26.2). |
| `minecraft/velocity` | You run a Velocity proxy and want live cross-server sync between backend servers. Optional — skip it on a single-server setup. Has no configuration files of its own. |

Install the distributable JAR on every backend server (and drop the same
universal JAR — or the standalone lightweight `FlectoneGrowth-Velocity`
JAR — into Velocity's `plugins/` folder if you run a proxy). Supports Spigot,
Paper, Purpur, and Folia (`GlobalRegionScheduler` / `EntityScheduler` /
`AsyncScheduler`). There is no BungeeCord support; Velocity is the only
supported proxy.

## Commands

| Command | Description | Permission (default) |
|---|---|---|
| `/height <type>` | Set your own custom height (online). | `flectonegrowth.height` (everyone) |
| `/height remove` | Remove your custom height and resume natural growth (online). | `flectonegrowth.height` (everyone) |
| `/height set <player> <type>` | Set another player's custom height (online). | `flectonegrowth.height.others` (op) |
| `/height remove <player>` | Remove another player's custom height (online). | `flectonegrowth.height.others` (op) |
| `/gender <type>` | Set your own gender (online). | `flectonegrowth.gender` (everyone) |
| `/gender set <player> <type>` | Set another player's gender (online). | `flectonegrowth.gender.others` (op) |
| `/growth summary [player]` | View height, gender, and growth progress (supports offline players). | `flectonegrowth.info` (everyone) / `.others` (op) |
| `/growth height [player]` | View height and growth progress only (supports offline players). | `flectonegrowth.info` (everyone) / `.others` (op) |
| `/growth gender [player]` | View gender only (supports offline players). | `flectonegrowth.info` (everyone) / `.others` (op) |
| `/flectonegrowth reload` (alias `/fg reload`) | Reload `config.yml`, `gender.yml`, `integrations.yml`, and localizations without a restart. | `flectonegrowth.admin.reload` (op) |
| `/flectonegrowth migrate playtime` (alias `/fg migrate playtime`) | Import every known player's vanilla playtime statistic into FlectoneGrowth's own tracking (batch, off-thread, idempotent). | `flectonegrowth.admin.migrate` (op) |
| `/flectonegrowth migrate storage <from> <to>` (alias `/fg migrate storage <from> <to>`) | Migrate all player records (usernames, scales, genders, growth times, playtime buckets) between `YAML`, `H2`, `MYSQL`, and `MARIADB` backends off-thread. | `flectonegrowth.admin.migrate` (op) |

`flectonegrowth.update-notify` (default: op) is not a command permission —
it controls who gets notified in-game about a pending plugin update.

## Placeholders (PlaceholderAPI)

| Placeholder | Output |
|---|---|
| `%flectonegrowth_height%` | Current height in meters (e.g. `1.42`) |
| `%flectonegrowth_height_full%` | Current height with localized unit (e.g. `1.42 m`) |
| `%flectonegrowth_height_min%` | Configured minimum height in meters (works without player context) |
| `%flectonegrowth_height_max%` | Player's gender-aware maximum height in meters |
| `%flectonegrowth_scale%` | Current raw scale multiplier (e.g. `0.76`) |
| `%flectonegrowth_scale_min%` | Configured minimum raw scale (works without player context) |
| `%flectonegrowth_scale_max%` | Player's gender-aware maximum raw scale |
| `%flectonegrowth_gender%` | Localized gender display name |
| `%flectonegrowth_growth_remaining_seconds%` | Remaining seconds until full growth (`0` when custom/full) |
| `%flectonegrowth_growth_remaining_formatted%` | Human-readable remaining time in viewer's locale |
| `%flectonegrowth_growth_percentage%` | Whole-number growth progress percentage (e.g. `42%`) |
| `%flectonegrowth_growth_max_reached%` | `true` / `false` whether natural max growth is reached |
| `%flectonegrowth_growth_active%` | `true` / `false` whether natural growth is still progressing |
| `%flectonegrowth_has_custom_scale%` | `true` / `false` whether a manual custom height is set |

## Configuration

The Bukkit module generates and manages:

- **`config.yml`** — server id, growth speed/curve, scale bounds, theme
  colors, storage backend (including table prefix/connection params),
  cross-server network settings, update checker.
- **`gender.yml`** — gender types, aliases, per-type max height.
- **`integrations.yml`** — per-integration on/off toggles (PlaceholderAPI,
  FlectonePulse and its submodules).
- **`localizations/messages_<locale>.yml`** — every player-facing message,
  one file per locale.

All four are commented in place and regenerate automatically if deleted;
existing installs are migrated forward automatically on version upgrades
(with timestamped backups in `backups/` first) without losing customizations
or comments. The Velocity relay has no configuration files.

## Building from source

```bash
./gradlew build
```

Builds and tests all three modules (`core`, `minecraft/bukkit`,
`minecraft/velocity`). The Bukkit build produces the universal merged JAR at
`minecraft/bukkit/build/libs/FlectoneGrowth-Bukkit-<version>.jar` (works on
both Bukkit-family servers and Velocity proxies), and `minecraft/velocity`
also outputs a standalone lightweight relay JAR at
`minecraft/velocity/build/libs/FlectoneGrowth-Velocity-<version>.jar`.
