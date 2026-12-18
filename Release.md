# FlectoneGrowth — Release Notes (v0.1.1 → v0.7.0)

A summary of everything new for players and server owners since v0.1.1,
newest first.

---

## v0.7.0

- **Runtime JDBC driver loading via Flectone Libby (~2.9 MB universal JAR).**
  - Switched H2, MySQL Connector/J, and MariaDB Client drivers to lazy, SHA-256-verified runtime downloading into `plugins/FlectoneGrowth/libs/` inside isolated classloaders (`IsolatedClassLoader` + `DriverBackedDataSource`), cutting the Bukkit plugin JAR from ~8.8 MB down to ~2.9 MB.
  - Added proper H2 `org.h2.Driver.unload()` and MySQL `AbandonedConnectionCleanupThread.checkedShutdown()` cleanup on reload/shutdown, plus `LinkageError` fallback to YAML storage.
- **Core engine concurrency, reload, and lifecycle fixes.**
  - Fixed `System.nanoTime()` session-start sentinel (`Long` instead of `0L`), drained in-flight async tasks on shutdown before closing storage, moved `runSerialized` completion outside `ConcurrentHashMap.compute`, pinned `network.sync-enabled` across reloads, checkpointed active sessions before switching storage/buckets, added lossless sync-refresh coalescing, and guarded reloads against transient DB read failures.
- **Storage, migrations, and security hardening.**
  - Switched `storage.database.params` from a denylist to a strict allowlist of safe TLS, encoding, timezone, timeout, and statement/batching parameters.
  - Made `/fg migrate playtime` idempotent (`GREATEST` / `Math.max` merge instead of additive doubling) so re-running it never doubles playtime or lowers an existing higher total.
  - Added debounced, snapshot-based disk persistence with synchronous flush-on-close to `YamlStorage` (eliminating write-lock stalls during disk `fsync` and coalescing rapid bursts into a single atomic write).
  - Extracted shared `BaseSqlStorage`, `JdbcMetadataUtils` (with LIKE wildcard escaping), and `AtomicFiles`; fixed greedy regex in the `0.2.7` schema migration and H2 standalone PK guards; eliminated InnoDB `AUTO_INCREMENT` burn on repeated username upserts with deadlock retry.
- **Config, localization, and update checker hardening.**
  - Added bounds/ordering/overflow guards in `CoreConfig`, finite-double validation in `YamlConfigView`, broken-`config.yml` and unchanged-file guards in `ConfigMigrator`, SnakeYAML-based `ServerIdProvisioner`, proper YAML quoting in `YamlNodeOps`, `Messages#resolveLocale`, CR stripping in `PluginLog`, and bounded streaming / total timeout / `-SNAPSHOT` handling in `UpdateChecker`.
- **Bukkit, Folia, API, and Velocity improvements.**
  - Added full Folia support (`GlobalRegionScheduler` / `EntityScheduler` / `AsyncScheduler`, `folia-supported: true` in `plugin.yml`, per-entity `tickPlayer`, and region-safe playtime migration).
  - Made `FlectoneGrowthAPI` fully thread-safe via in-memory `snapshotOnline` reads (zero Bukkit/NMS calls), added locale-aware `getGenderDisplayName(Player, String locale)`, and added public Bukkit events (`PlayerScaleChangeEvent`, `PlayerGenderChangeEvent`, `PlayerMaxGrowthReachedEvent`).
  - Added `/fg migrate storage <from> <to>` to migrate all player profiles (usernames, scales, genders, growth times, and all playtime buckets) cleanly between `YAML`, `H2`, `MYSQL`, and `MARIADB`.
  - Improved `PlaceholderAPIHook` (added `Relational` `%rel_flectonegrowth_*%` / `%rel_flectonegrowth_target_*%` for viewer-localized belowname/TAB/chat, `%flectonegrowth_gender_key%`, explicit `_<locale>`/`_server` suffixes, offline `world/stats/<uuid>.json` fallback, cached `PlayerLocaleChangeEvent` locale, `lastAppliedScale`, cache generation invalidation, DB outage backoff), `MigrateCommand` (async `DirectoryStream` scan, accurate scanned player count, `handedOff` guard), `GrowthBlockCache` (2.5s TTL + 0.1-block quantization), `BukkitPlayerAdapter` (cross-world/collision accuracy), `PlayerChangedWorldEvent` handling, `BukkitNetworkMessenger` rate limiting, and Velocity relay fan-out / `ForwardResult` / echo checks.
- **CI/CD & tests.**
  - Pinned Gradle Wrapper SHA-256 and all GitHub Actions workflows to full commit SHAs, added `.github/dependabot.yml`, added Testcontainers MySQL 8.4 & MariaDB 11.4 integration tests (`:core:integrationTest` + CI job), hardened `ci.yml` & `release.yml`, and expanded regression test coverage across `core`, `minecraft:bukkit`, and `minecraft:velocity`.

---

## v0.6.1

- **Critical playtime & packaging fixes.**
  - Fixed session checkpointing so quitting records only the elapsed session delta (using a monotonic `System.nanoTime()` timer) instead of adding the cumulative total, and added a synchronous shutdown flush so online session playtime is preserved on server stop.
  - Preserved `Multi-Release: true` in the final plugin JAR manifest and removed Guice + Guava in favor of direct constructor wiring.
  - Switched `LegacyText.PaperBridge` to Adventure `JSONOptions.compatibility()` so clickable/hoverable messages work on both Paper 1.20.5–1.21.4 and Paper 1.21.5+ / 26.2.
- **Concurrency, security, and storage hardening.**
  - Serialized per-player async storage operations, prevented half-loaded/ghost profiles from entering `ProfileCache`, and made incoming cross-server sync messages re-read authoritative database state instead of trusting raw packet values.
  - Hardened JDBC URL validation against encoded/dangerous driver parameters and address-equals host injection, made DDL migrations idempotent on MySQL/MariaDB, added H2 parent-row locking, and restricted automatic legacy table renaming to pre-rebrand `playergrowth_*` tables only.
  - Added payload size bounds in the Velocity relay and channel-listener filtering in `BukkitNetworkMessenger`.
- **Integrations, commands, configs, and CI.**
  - Fixed `PlaceholderAPIHook` null-player NPE, eliminated off-thread Bukkit/NMS calls via volatile online snapshots, and synced PAPI registration/cache on `/fg reload`.
  - Hardened FlectonePulse lifecycle/disable guards, `ConfigMigrator` ordering & atomic writes, `ServerIdProvisioner` YAML escaping, `Messages` cascading fallback & escaping, `PluginLog` rate limiting, and `UpdateChecker` pre-release filtering.
  - Rewrote `/fg migrate playtime` to run off-thread with batch writes and an in-progress guard; fixed `GrowthBlockCache` ceiling/single-wall collision checks; improved command suggestions and localized parse errors.
  - Added comprehensive JUnit test suites across `core`, `minecraft:bukkit`, and `minecraft:velocity`, plus GitHub Actions CI & tag-based release workflows.

---

## v0.6.0

- **Java 21 bytecode & MC 1.20.5–1.21.x / 26.2 compatibility.**
  - Dynamically resolves `minecraft:scale` / `generic.scale` via `Registry.ATTRIBUTE`.
- **FlectonePulse stable API & console hygiene.**
  - Moved FlectonePulse integration onto its stable public API (`1.15.2`) and fixed `<fcolor:N>` theme expansion.
  - Consolidated repeated storage/network failures behind rate-limited `PluginLog` (full traces at `FINE`) and moved config backups into `backups/`.
- **Database schema `0.6.0` (Bedrock / Geyser support).**
  - Widened `player.username` to `VARCHAR(32)` so prefixed Geyser/Floodgate gamertags never hit truncation errors.
  - Switched H2 to embedded single-JVM mode (`DB_CLOSE_ON_EXIT=FALSE`) without opening an `AUTO_SERVER` TCP port.

---

## v0.2.10

- Clamped incoming cross-server scale sync values instead of applying them unvalidated.
- Serialized `/flectonegrowth reload` against overlapping invocations and added a warning when `network.sync-enabled` changes require a restart.
- Fixed a quit-then-rejoin race that could corrupt a player's `last_seen` / `ProfileCache` entry.
- Caught YAML syntax errors gracefully on startup and reload, reporting reload failure cleanly back to the command sender.

---

## v0.2.9

- Internal stability and FlectonePulse integration refinements prior to migrating to the stable public API.

---

## v0.2.8

- Added indexed case-insensitive username lookups (`VARCHAR_IGNORECASE` on H2, `utf8mb4_unicode_ci` + `idx_player_username` on MySQL/MariaDB) to speed up join/offline lookups.

---

## v0.2.7

- **`/growth summary`/`height`/`gender <target>` now work for offline
  players too** - just type their username. Previously these commands could
  only look up someone currently online.
- **Command-syntax hints are now clickable.** The usage line shown after
  mistyping a command now fills your chat input with the correct command
  instead of just displaying it as text.
- Finished the locale-per-recipient fix started in v0.2.6: PlaceholderAPI's
  height-unit and remaining-growth-time placeholders, and `/growth height`'s
  unit label, now also render in the viewing player's own client language
  instead of always falling back to config.yml's configured default.
- **Database change: player UUIDs are now stored in one dedicated table**
  instead of being duplicated across every table, with usernames tracked
  there too (kept up to date on every join) - this is what makes offline
  username lookups above possible. Upgrading runs an automatic one-time
  migration on first startup.
  **Back up your database before upgrading to this version** - the
  migration restructures every existing table (MySQL/MariaDB do not support
  transactional DDL, so a failure partway through could leave a table
  half-migrated).

---

## v0.2.6

- **`/growth summary`/`height`/`gender` now show gender name and remaining
  growth time in your own client language**, matching the locale-per-player
  behavior v0.2.1 already gave regular messages - these two specific pieces
  previously always rendered in config.yml's configured default locale
  regardless of who was looking at them.
- **Reduced PlaceholderAPI's database load** for leaderboard/hologram/GUI
  plugins that repeatedly query offline players: offline lookups are now
  cached for a few seconds instead of hitting storage on every single
  placeholder resolution.
- Fixed the "pause growth while boxed in" check forcing an unnecessary
  chunk load when checking a block in a neighboring, unloaded chunk.
- Internal cleanup: shared HTTP client for update checks instead of
  creating a new one per check, small consistency fixes across the
  FlectonePulse integration, and a few minor thread-safety and
  code-organization improvements. No other changes to how the plugin
  looks, feels, or behaves.

---

## v0.2.5

- **New `/flectonegrowth migrate playtime` admin command** (alias
  `/fg migrate playtime`). Imports every known player's vanilla playtime
  statistic into FlectoneGrowth's own tracking, adding to any existing
  record rather than overwriting it - useful when turning
  `network.sync-enabled` on for an existing install. Runs off the main
  thread and reloads already-online players' growth state afterward.
- **Clearer, more consistent syntax hints on a mistyped command.** Instead
  of enumerating every possible subcommand (including admin-only ones you
  may not even have permission for), a mistyped command now shows a short
  generic hint like `/height <type> [args]`.
- **You now get feedback when a command fails**, instead of nothing
  happening: a permission-denied attempt and an unexpected internal error
  both now show a message (the internal-error case is also logged on the
  console with full detail for an admin to check).
- `/flectonegrowth reload`'s short alias is now `/fg` (was `/pg`).
- `/flectonegrowth help` has been removed - command syntax is now shown
  inline whenever you mistype one, instead of needing a separate command
  to look it up.

---

## v0.2.4

- **Fixed schema migrations ignoring a custom database table prefix.**
  If `storage.database.table-prefix` (added in v0.2.3) was changed from its
  default, the automatic schema-upgrade steps that run on startup still
  targeted the old, hardcoded table names underneath - on MySQL/MariaDB/H2
  this could fail outright or silently patch the wrong table. Migrations
  now always target the actually-configured table names.
- **Safer config/data file writes.** `player_data.yml` (YAML storage) and
  every migrated config file (`config.yml`, `gender.yml`, `integrations.yml`,
  translation files) are now written to a temporary file and atomically
  swapped into place, instead of being overwritten in place - a crash or
  power loss mid-write can no longer leave a truncated file behind. Config
  migration also refuses to rewrite a file if backing it up first failed,
  rather than proceeding without a safety copy.
- **More reliable plugin reloads when only connection details change.**
  `/flectonegrowth reload` now also reconnects storage if you edit the DB
  host, port, credentials, table prefix, or connection-pool settings while
  keeping the same backend - previously only switching backend entirely
  triggered a reconnect, so those edits silently kept using the old
  connection until a full restart.
- Storage errors are now logged with their full stack trace instead of
  just a one-line message, making real problems much easier to diagnose
  from the console.
- Backend groundwork for an upcoming playtime-import admin command (adds
  to a player's existing tracked playtime instead of overwriting it - no
  user-facing change yet on its own).
- Fixed a rare race where a player quitting (and possibly rejoining) while
  a height/gender change or profile load was still being written to
  storage could resurrect a stale profile or clobber a newer one.
- Internal cleanup: case-insensitive comparisons (gender keys, storage
  type parsing) no longer depend on the server's default locale, which
  could otherwise behave unexpectedly under some regional JVM locale
  settings.

---

## v0.2.3

- **New: configurable database table prefix.** `storage.database.table-prefix`
  in `config.yml` (default `flectonegrowth`) lets a network sharing one
  physical MySQL/MariaDB/H2 database run more than one FlectoneGrowth
  instance against it without their tables colliding - useful if you already
  run another plugin, or another FlectoneGrowth install, on the same
  database. No need to type the trailing separator yourself, it's added
  automatically. If you change it on an existing install, your data is
  renamed over automatically rather than starting empty.
- **New: configurable database connection parameters.**
  `storage.database.params` lets you override the JDBC connection string's
  parameters for MySQL/MariaDB (e.g. to require SSL) instead of the plugin's
  built-in defaults. Leave it blank (the default) and nothing changes.
- **Fixed a brief flash to maximum height right when a player joins**, on
  servers with the "pause growth while boxed in" check enabled - a joining
  player could very briefly appear at full height before settling into
  their real, in-progress size a moment later.
- **Reduced the performance cost of the "pause growth while boxed in"
  check**, especially on servers with many online players - a stationary
  player no longer re-scans the blocks around them on every growth tick,
  only when they've actually moved.
- **More reliable plugin reloads** when switching database backends via
  `/flectonegrowth reload` - closed a narrow timing window that could
  otherwise cause a transient storage error during the switch.
- The startup console notice **and** the in-game update notification now
  both correctly link to this project's tags page instead of a releases
  page that was never used.
- **`/flectonegrowth help` and `/growth summary`/`height`/`gender` now
  arrive as one message** instead of several separate chat lines - easier
  to read, and no longer possible for another plugin's chat message to end
  up sandwiched in the middle of the output.
- Internal cleanup and code organization improvements (deduplicated storage
  code, simplified some integration internals). No other changes to how the
  plugin looks, feels, or behaves.

---

## v0.2.2

- **Config files keep their comments after an update.** Upgrading the
  plugin used to lose every explanatory comment in `config.yml`/`gender.yml`
  when they were automatically updated to the new version's shape - your
  settings were always kept, just not the comments describing them. They're
  now preserved.
- **Translation files now keep your edits across updates too**, instead of
  being fully replaced by the new bundled translation on every upgrade -
  any wording you customized in `messages_en.yml`/`messages_ru.yml` stays
  put, and newly added messages are still added automatically. (One
  tradeoff: if a future update improves the wording of a message you've
  already customized, you won't get that improvement automatically anymore -
  delete the file to get the fresh version if you want it.)
- **Fixed being unable to set your height to a value the plugin itself just
  showed you.** `/height` displays its min/max limits rounded to 2 decimal
  places; typing that exact displayed value back could be rejected due to
  rounding, e.g. a configured minimum of `0.3` displayed as `0.56` m, but
  `/height 0.56` could fail. Setting your height to the displayed limit now
  always works.
- **New `integrations.yml` file** lets you turn off individual integrations
  (or just part of one) without removing the other plugin - e.g. disable
  PlaceholderAPI support entirely, or keep FlectonePulse's server-id/message
  routing but turn off just its color-palette matching. Everything defaults
  to on, so nothing changes unless you edit this file.

---

## v0.2.1

- **Messages now show in each player's own client language** instead of a
  single language for the whole server - if a translation for a player's
  client locale isn't bundled, they fall back to the language set in
  `config.yml` (as before).
- **PlaceholderAPI placeholders now work for offline players**, not just
  players currently online - useful for leaderboard/hologram plugins that
  query offline players' height, gender, or growth progress.
- **Simplified network playtime settings.** The old `network.blocklist`
  (a list every server on the network had to keep in sync) is replaced by
  two settings each server sets for itself: whether to track its own
  playtime separately (`network.per-server`) and whether its playtime
  counts toward growth at all (`network.include-server`). Existing installs
  are migrated automatically - a server that was previously blocklisted
  keeps behaving the same way.
- **More reliable diagnostics** when FlectonePulse is installed - a single
  consolidated health-check now logs the status of server-id detection,
  theme-color matching, and message dispatch on startup/reload, instead of
  each one failing silently on its own.

---

## v0.2.0

Version housekeeping release. Includes everything listed under v0.1.7
below - no additional changes on top of it.

---

## v0.1.7

- **Growth now stays consistent across your whole server network**, not
  just on whichever server a player happens to be standing on - when you
  run multiple servers sharing one network (with server sync turned on),
  a player's growth progress is tracked centrally instead of separately on
  each server.
  - If you only run a single server, nothing changes for you.
  - New setting: a "blocklist" for servers (like a hub or lobby) whose
    playtime shouldn't count toward growth - so idling in a lobby doesn't
    help a player grow.
- **Supports a wider range of server versions.** The plugin previously
  required the very latest Minecraft server version to even load; it now
  works on older servers too (back to Minecraft 1.20.5), while still fully
  supporting the newest versions.

---

## v0.1.6

- **Fixed two crashes** that could happen on server startup or when using
  plugin commands if FlectonePulse wasn't installed. FlectoneGrowth now works
  correctly whether or not FlectonePulse is present.

---

## v0.1.5

- Internal cleanup and code organization improvements. No changes to how
  the plugin looks, feels, or behaves for players or server owners.

---

## v0.1.4

- **One universal plugin file now supports every common server type**
  (Spigot, CraftBukkit, Paper, and Purpur) - if you were previously using a
  separate Paper-only version, switch to the standard version on your next
  update; everything works the same, including full support for nicer
  in-game text on Paper/Purpur servers.
- **Added a shorter command alias**: `/pg` now works anywhere `/flectonegrowth`
  does (e.g. `/pg reload`, `/pg help`).
- **Added an automatic update checker.** The plugin now checks for new
  versions on startup, logs a note in the console if one is available, and
  can notify operators in-game the next time they join. This can be turned
  off in the config if you'd rather not be notified.

---

## v0.1.3

- **Reloading the plugin no longer freezes the server**, even briefly -
  reloading is now smooth and also tells you how long it took.
- **Translations now update properly when you upgrade the plugin.** Before,
  only brand-new messages were added on upgrade; existing message text and
  colors could get stuck on old wording. Now the full translation always
  updates to match the new version (your own custom settings in the main
  config are still preserved).
- **Chat messages now match FlectonePulse's own styling more closely** when
  FlectonePulse is installed, including working correctly with things like
  Discord bridges.

---

## v0.1.2

- **Deeper FlectonePulse integration** - the plugin now talks to
  FlectonePulse directly instead of guessing settings from its files,
  making server-identification more reliable on networks.
- **Added customizable theme colors.** You can now set your own primary and
  secondary colors for FlectoneGrowth's messages from the config, and the
  plugin can also match FlectonePulse's own configured colors automatically.
- **Fixed colored text gradients showing as a single flat color** instead
  of a proper gradient on some servers.
- The config file was reorganized for clarity; existing installs are
  updated automatically - nothing you need to do manually.

---

## v0.1.1

- **Rebuilt the plugin's internal foundations** for better long-term
  stability and easier future updates. This is an under-the-hood change and
  doesn't affect how the plugin looks or plays.
- **Added a read-only API** so other plugins on your server can read a
  player's height, gender, and growth progress directly, without needing
  PlaceholderAPI as a middle step.
