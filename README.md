<div align="center">
  <h3>
    <a href="README.md">EN</a> |
    <a href="README-RU.md">RU</a>
  </h3>
</div>

<div align="center">
  <a href="https://github.com/MISQZY/FlectoneGrowth/releases"><img src="https://flectone.net/assets/badges/bukkit.webp" alt="bukkit"></a>
  <a href="https://github.com/MISQZY/FlectoneGrowth/releases"><img src="https://flectone.net/assets/badges/spigot.webp" alt="spigot"></a>
  <a href="https://github.com/MISQZY/FlectoneGrowth/releases"><img src="https://flectone.net/assets/badges/paper.webp" alt="paper"></a>
  <a href="https://github.com/MISQZY/FlectoneGrowth/releases"><img src="https://flectone.net/assets/badges/purpur.webp" alt="purpur"></a>
  <a href="https://github.com/MISQZY/FlectoneGrowth/releases"><img src="https://flectone.net/assets/badges/folia.webp" alt="folia"></a>
  <a href="https://github.com/MISQZY/FlectoneGrowth/releases"><img src="https://flectone.net/assets/badges/velocity.webp" alt="velocity"></a>

  <h1>FlectoneGrowth – Grow Naturally Over Time!</h1>

  <a href="https://github.com/MISQZY/FlectoneGrowth/releases"><img src="https://img.shields.io/github/v/release/MISQZY/FlectoneGrowth?include_prereleases&style=for-the-badge&color=5494FF&label=Release" alt="Release"></a>
  <a href="https://github.com/MISQZY/FlectoneGrowth/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/MISQZY/FlectoneGrowth/ci.yml?branch=master&style=for-the-badge&label=CI" alt="CI"></a>
  <a href="Release.md"><img src="https://img.shields.io/badge/Changelog-Release.md-A6D8FF?style=for-the-badge" alt="Changelog"></a>
  <img src="https://img.shields.io/badge/Java-21%2B-orange?style=for-the-badge" alt="Java 21+">
  <img src="https://img.shields.io/badge/Minecraft-1.20.5%2B-brightgreen?style=for-the-badge" alt="Minecraft 1.20.5+">
</div>

## What Is FlectoneGrowth?

FlectoneGrowth is a **Minecraft server plugin** that grows a player's in-game height gradually over **played time**, instead of every player being the same fixed size from the moment they join. Height is applied via the vanilla `minecraft:scale` attribute — no client-side mods or resource packs required, and full compatibility with any skin or texture pack.

Clean defaults for quick setup, deep configuration for networks and roleplay servers.

### Why FlectoneGrowth instead of other scale/height plugins?

| Feature | FlectoneGrowth | Typical scale plugin |
|---|:---:|:---:|
| Gradual growth over actual online playtime (not offline calendar time) | ✅ | ❌ |
| Fixed or per-player randomized growth duration (persisted across restarts) | ✅ | ❌ |
| Configurable gender system with custom per-gender height caps & aliases | ✅ | ❌ |
| Auto-pause growth when boxed in by ceilings or opposing solid walls | ✅ | ❌ |
| Works on Bukkit, Spigot, Paper, Purpur, and **Folia** (`EntityScheduler`) | ✅ | ⚠️ (rarely Folia) |
| Built-in **Velocity** relay & centralized cross-server playtime tracking | ✅ | ❌ |
| Per-player Minecraft client language detection (`en`, `ru`, custom locales) | ✅ | ❌ |
| 4 storage backends (H2, MySQL, MariaDB, YAML) + live `/fg migrate storage` | ✅ | ⚠️ (usually 1–2) |
| Lazy SHA-256-verified SQL driver loading via Libby (~3 MB universal JAR) | ✅ | ❌ |
| Thread-safe PlaceholderAPI (15 placeholders + `%rel_*%`, offline) & Java API + Events | ✅ | ⚠️ (sync-only) |
| Native **FlectonePulse** integration (`<fcolor:N>`, server ID, message dispatch) | ✅ | ❌ |
| Comment-preserving automatic config & database migrations | ✅ | ❌ |
| Zero client mods or resource packs needed | ✅ | ✅ |

### Requirements

**Java 21 or newer** is required on every platform.

| Platform | Supported Versions | Notes |
|---|---|---|
| **Bukkit / Spigot / Paper / Purpur** | 1.20.5 – 1.21.x / 26.2 | Dynamic `Registry.ATTRIBUTE` resolution (`scale` / `generic.scale`) |
| **Folia** | 1.20.5 – Latest | Uses `GlobalRegionScheduler`, `EntityScheduler`, and `AsyncScheduler` |
| **Velocity** *(optional)* | 3.4+ / 4.x | Live cross-server cache-invalidation relay (no BungeeCord support) |

> **Installation:** Drop the universal `FlectoneGrowth-Bukkit-<version>.jar` into every backend server's `plugins/` folder. If you run a Velocity proxy and want live cross-server sync, drop either the same universal JAR or the standalone lightweight `FlectoneGrowth-Velocity-<version>.jar` into Velocity's `plugins/` folder (the Velocity relay needs no config files).

### Configuration Files

| File | Purpose |
|---|---|
| `config.yml` | Server ID, growth curve/bounds, theme colors, storage backend, network sync, update checker |
| `gender.yml` | Gender types, aliases, per-gender maximum height caps (or disable genders globally) |
| `integrations.yml` | Independent toggles for PlaceholderAPI and each FlectonePulse submodule |
| `localizations/messages_<locale>.yml` | Per-language MiniMessage translations (`en` and `ru` bundled; drop more freely) |

All configuration files are commented in place, regenerate automatically if deleted, and migrate forward on version upgrades (with timestamped backups in `backups/`) without losing comments or custom edits.

---

## 🌱 Gradual Growth & Gender System

- **Linear playtime growth.** Players grow smoothly from `scale.min` to their gender's max scale over online playtime. Growth automatically pauses while boxed in by a ceiling or opposing solid walls (`growth.pause-when-boxed-in: true`).
- **Fixed or randomized target duration.** Use a single `growth.time-minutes` for everyone, or set `growth.time-min-minutes` / `growth.time-max-minutes` so each player rolls their own persistent growth duration on first join.
- **Custom genders & manual overrides.** Define any number of genders in `gender.yml` — or override any player's height manually with `/height`. Switching to a gender with a lower cap clamps an existing custom height automatically.

```yaml
enabled: true
default: male

types:
  male:
    max-scale: 1.0
    aliases: [m, man, boy]
  female:
    max-scale: 0.9
    aliases: [f, woman, girl]
```

## 🌐 Cross-Server Sync & Velocity Network

When `network.sync-enabled: true` is enabled with a shared MySQL/MariaDB database:

- **Centralized playtime tracking.** Splitting playtime across backend servers stays consistent — no double-counting or desync.
- **Live cache invalidation.** Changes to height or gender broadcast an invalidation hint through the Velocity relay so sibling servers immediately re-read authoritative state from the database.

| Option | Scope | Behavior |
|---|---|---|
| `network.sync-enabled` | Network | Enables centralized playtime tracking and Velocity sync relay (requires restart) |
| `network.per-server` | Per-server | Track this server's playtime in its own bucket instead of the shared network total |
| `network.include-server` | Per-server | Set to `false` on lobbies/hubs so idling there does not advance growth |

## 🗄️ Storage Backends & Migrations

| Backend | Setup | Notes |
|---|---|---|
| **H2** *(default)* | Zero external setup | Embedded single-JVM mode (`data/flectonegrowth`), no open TCP ports |
| **MySQL** | Shared DB | Recommended for multi-server Velocity networks (HikariCP pool) |
| **MariaDB** | Shared DB | Recommended for multi-server Velocity networks (HikariCP pool) |
| **YAML** | Flat file | Debounced snapshot persistence (2s coalescing + flush on shutdown) & automatic fallback |

- **Lazy JDBC driver downloads.** H2, MySQL Connector/J, and MariaDB drivers are downloaded once on demand via Flectone's Libby fork into `plugins/FlectoneGrowth/libs/`, verified against pinned **SHA-256** checksums, and loaded inside isolated classloaders — keeping the universal plugin JAR around **~3 MB**. Air-gapped servers can place the driver JAR manually at the path logged on startup or use `YAML`.
- **Safe JDBC parameters & prefixes.** `storage.database.table-prefix` isolates multiple instances sharing one physical DB (and automatically renames legacy `playergrowth_*` tables on the default prefix). `storage.database.params` enforces a strict allowlist of safe TLS, encoding, timezone, timeout, and batching flags.
- **Zero-hassle migration commands:**
  - `/fg migrate playtime` — idempotently imports every online & offline player's vanilla playtime statistic off-thread (never doubles on re-run).
  - `/fg migrate storage <from> <to>` — migrates all usernames, scales, genders, growth times, and playtime buckets cleanly between `YAML`, `H2`, `MYSQL`, and `MARIADB`.

## 🌍 Per-Player Language & Theme Colors

Every player receives messages, height units, gender display names, and remaining growth times in **their own Minecraft client language** (e.g. `ru_RU` → `ru`, falling back to `config.yml`'s `locale` and `en`).

All messages support standard **MiniMessage** tags alongside custom theme tags:

| Tag | Source |
|---|---|
| `<primary>`, `<secondary>` | Configured in `config.yml` (`colors.primary` / `colors.secondary`) |
| `<fcolor:N>` | Pulled live from FlectonePulse's `format.fcolor.default_colors` palette |
| `<gradient>`, `<hover>`, `<click>`, `<#rrggbb>` | Full Adventure MiniMessage support (works on both Paper 1.20.5–1.21.4 and 1.21.5+ / 26.2) |

## 🎮 Commands & Permissions

| Command | Description | Permission (default) |
|---|---|---|
| `/height <value>` | Set your own custom height | `flectonegrowth.height` (`true`) |
| `/height remove` | Remove your custom height and resume natural growth | `flectonegrowth.height` (`true`) |
| `/height set <player> <value>` | Set another player's custom height | `flectonegrowth.height.others` (`op`) |
| `/height remove <player>` | Remove another player's custom height | `flectonegrowth.height.others` (`op`) |
| `/gender <type>` | Set your own gender | `flectonegrowth.gender` (`true`) |
| `/gender set <player> <type>` | Set another player's gender | `flectonegrowth.gender.others` (`op`) |
| `/growth summary [player]` | View height, gender, and growth progress (works offline) | `flectonegrowth.info` (`true`) / `.others` (`op`) |
| `/growth height [player]` | View height and growth progress (works offline) | `flectonegrowth.info` (`true`) / `.others` (`op`) |
| `/growth gender [player]` | View gender (works offline) | `flectonegrowth.info` (`true`) / `.others` (`op`) |
| `/fg reload` *(or `/flectonegrowth reload`)* | Live async reload of configs, localizations, and PAPI | `flectonegrowth.admin.reload` (`op`) |
| `/fg migrate playtime` | Idempotent async import of vanilla playtime statistics | `flectonegrowth.admin.migrate` (`op`) |
| `/fg migrate storage <from> <to>` | Async migration of all data between `YAML`/`H2`/`MYSQL`/`MARIADB` | `flectonegrowth.admin.migrate` (`op`) |

> `flectonegrowth.update-notify` (`op`) controls who receives in-game notifications when a newer stable GitHub release is available.

## 🧩 Placeholders (PlaceholderAPI)

All 15 placeholders are **async-safe** (backed by volatile snapshots & cached offline lookups) and work for both online and offline players:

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
| `%flectonegrowth_gender_key%` | Raw unlocalized gender key (e.g. `male`, `female`) |
| `%flectonegrowth_growth_remaining_seconds%` | Remaining seconds until full growth (`0` when custom/full) |
| `%flectonegrowth_growth_remaining_formatted%` | Human-readable remaining time in player's locale |
| `%flectonegrowth_growth_percentage%` | Whole-number growth progress percentage (e.g. `42%`) |
| `%flectonegrowth_growth_max_reached%` | `true` / `false` whether natural max growth is reached |
| `%flectonegrowth_growth_active%` | `true` / `false` whether natural growth is still progressing |
| `%flectonegrowth_has_custom_scale%` | `true` / `false` whether a manual custom height is set |

**Multi-language belowname / TAB / chat (viewer-localized):**
- **`%rel_flectonegrowth_<key>%`** *(FlectonePulse & standard PAPI)* — renders the subject's data in the **viewer's** client language (e.g. `%rel_flectonegrowth_gender%`, `%rel_flectonegrowth_height_full%`, `%rel_flectonegrowth_growth_remaining_formatted%`).
- **`%rel_flectonegrowth_target_<key>%`** *(NEZNAMY/TAB)* — same, with inverted `(viewer, target)` argument order.
- **Explicit locale suffix** — append `_<locale>` or `_server` to `gender`, `height_full`, or `growth_remaining_formatted` (e.g. `%flectonegrowth_gender_ru%`, `%flectonegrowth_height_full_en%`, `%flectonegrowth_gender_server%`) to force a specific language regardless of the player's client locale.

## 🤝 Integration with Plugins & Developer API

| Integration | What it adds |
|---|---|
| 💬 **[FlectonePulse](https://github.com/Flectone/FlectonePulse)** | Reuses configured `server-id`, routes chat through FlectonePulse's pipeline, and inherits its `<fcolor:N>` color palette (each toggleable in `integrations.yml`) |
| 🧩 **[PlaceholderAPI](https://github.com/PlaceholderAPI/PlaceholderAPI)** | 15 async-safe `%flectonegrowth_*%` placeholders, viewer-localized `%rel_flectonegrowth_*%`, explicit locale suffixes, and offline support |
| 🗣️ **Geyser / Floodgate** | `VARCHAR(32)` usernames so prefixed Bedrock gamertags never truncate |
| ⚙️ **Java API & Events** | Thread-safe `FlectoneGrowthAPI` via Bukkit `ServicesManager` + `PlayerScaleChangeEvent`, `PlayerGenderChangeEvent`, `PlayerMaxGrowthReachedEvent` |

```java
RegisteredServiceProvider<FlectoneGrowthAPI> provider =
        Bukkit.getServicesManager().getRegistration(FlectoneGrowthAPI.class);
if (provider != null) {
    FlectoneGrowthAPI api = provider.getProvider();
    api.getHeight(player).ifPresent(meters -> ...);
    api.getGenderDisplayName(player, player.getLocale()).ifPresent(name -> ...);
}
```

## 🛠️ Building from Source

```bash
# Build all modules and run unit tests
./gradlew build

# Run Testcontainers integration tests against real MySQL 8.4 & MariaDB 11.4 (requires Docker)
./gradlew :core:integrationTest
```

Output artifacts:
- `minecraft/bukkit/build/libs/FlectoneGrowth-Bukkit-<version>.jar` — universal JAR (Bukkit/Spigot/Paper/Purpur/Folia + Velocity)
- `minecraft/velocity/build/libs/FlectoneGrowth-Velocity-<version>.jar` — standalone lightweight Velocity relay JAR

## 🙏 Acknowledgments

FlectoneGrowth is built on these great projects:

- 💬 **[FlectonePulse](https://github.com/Flectone/FlectonePulse)** & 📦 **[Flectone Libby](https://github.com/Flectone/libby)** – ecosystem integration and runtime SHA-256-verified dependency loading
- 🎨 **[Adventure & MiniMessage](https://github.com/KyoriPowered/adventure)** – modern text component formatting
- ⌨️ **[Cloud](https://github.com/Incendo/cloud)** – commands, parsers, and dynamic tab completion
- 📚 **[HikariCP](https://github.com/brettwooldridge/HikariCP)** with **H2 / MySQL / MariaDB** – fast, reliable database access
- 📄 **[SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml)** – comment-preserving YAML configuration & migrations
- 🧩 **[PlaceholderAPI](https://github.com/PlaceholderAPI/PlaceholderAPI)** – placeholder ecosystem integration
- 🐳 **[Testcontainers](https://testcontainers.com/)** – real MySQL & MariaDB integration verification

And thanks to everyone using and supporting FlectoneGrowth! Every star on GitHub helps the project grow ⭐
