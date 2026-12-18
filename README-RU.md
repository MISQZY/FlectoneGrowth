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

  <h1>FlectoneGrowth – Естественный рост со временем!</h1>

  <a href="https://github.com/MISQZY/FlectoneGrowth/releases"><img src="https://img.shields.io/github/v/release/MISQZY/FlectoneGrowth?include_prereleases&style=for-the-badge&color=5494FF&label=Release" alt="Release"></a>
  <a href="https://github.com/MISQZY/FlectoneGrowth/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/MISQZY/FlectoneGrowth/ci.yml?branch=master&style=for-the-badge&label=CI" alt="CI"></a>
  <a href="Release.md"><img src="https://img.shields.io/badge/Changelog-Release.md-A6D8FF?style=for-the-badge" alt="Changelog"></a>
  <img src="https://img.shields.io/badge/Java-21%2B-orange?style=for-the-badge" alt="Java 21+">
  <img src="https://img.shields.io/badge/Minecraft-1.20.5%2B-brightgreen?style=for-the-badge" alt="Minecraft 1.20.5+">
</div>

## Что такое FlectoneGrowth?

FlectoneGrowth — это **плагин для серверов Minecraft**, который плавно увеличивает рост игрока в зависимости от **наигранного времени**, вместо того чтобы все игроки с первой секунды были одинакового размера. Рост применяется через ванильный атрибут `minecraft:scale` — без клиентских модов и ресурспаков, полностью совместимо с любыми скинами и текстурами.

Чистые настройки по умолчанию для быстрого старта и гибкая конфигурация для сетей и RP-серверов.

### Почему FlectoneGrowth, а не обычный плагин на `/scale`?

| Возможность | FlectoneGrowth | Обычный плагин на рост |
|---|:---:|:---:|
| Плавный рост по реальному онлайну (а не по календарному времени оффлайн) | ✅ | ❌ |
| Фиксированное или случайное индивидуальное время роста (сохраняется навсегда) | ✅ | ❌ |
| Гибкая система полов с лимитами роста и алиасами для каждого типа | ✅ | ❌ |
| Автопауза роста, если игрок зажат потолком или противоположными стенами | ✅ | ❌ |
| Работает на Bukkit, Spigot, Paper, Purpur и **Folia** (`EntityScheduler`) | ✅ | ⚠️ (редко Folia) |
| Встроенный **Velocity**-релей и централизованный учёт времени по всей сети | ✅ | ❌ |
| Автоопределение языка клиента Minecraft (`en`, `ru`, свои локализации) | ✅ | ❌ |
| 4 хранилища (H2, MySQL, MariaDB, YAML) + команда `/fg migrate storage` | ✅ | ⚠️ (обычно 1–2) |
| Ленивая загрузка JDBC-драйверов через Libby с проверкой SHA-256 (~3 МБ JAR) | ✅ | ❌ |
| Потокобезопасный PlaceholderAPI (15 плейсхолдеров + `%rel_*%`, оффлайн) + Java API и события | ✅ | ⚠️ (только main thread) |
| Нативная интеграция с **FlectonePulse** (`<fcolor:N>`, `server-id`, отправка сообщений) | ✅ | ❌ |
| Автомиграция конфигов и БД с сохранением комментариев и резервными копиями | ✅ | ❌ |
| Не требует модов или ресурспаков на клиенте | ✅ | ✅ |

### Требования

На каждой платформе требуется **Java 21 или выше**.

| Платформа | Поддерживаемые версии | Примечания |
|---|---|---|
| **Bukkit / Spigot / Paper / Purpur** | 1.20.5 – 1.21.x / 26.2 | Динамический поиск атрибута через `Registry.ATTRIBUTE` (`scale` / `generic.scale`) |
| **Folia** | 1.20.5 – Latest | Использует `GlobalRegionScheduler`, `EntityScheduler` и `AsyncScheduler` |
| **Velocity** *(опционально)* | 3.4+ / 4.x | Мгновенная межсерверная синхронизация кэша (BungeeCord не поддерживается) |

> **Установка:** Поместите универсальный `FlectoneGrowth-Bukkit-<version>.jar` в папку `plugins/` каждого игрового сервера. Если вы используете прокси Velocity и хотите живую межсерверную синхронизацию — положите тот же универсальный JAR (или лёгкий `FlectoneGrowth-Velocity-<version>.jar`) в папку `plugins/` прокси Velocity (у релея нет собственных конфигов).

### Файлы конфигурации

| Файл | Назначение |
|---|---|
| `config.yml` | ID сервера, скорость/кривая роста, границы, цвета темы, хранилище, сеть, проверка обновлений |
| `gender.yml` | Типы полов, алиасы, максимальный рост для каждого пола (или полное отключение полов) |
| `integrations.yml` | Отдельные переключатели для PlaceholderAPI и каждого модуля FlectonePulse |
| `localizations/messages_<locale>.yml` | Переводы сообщений в формате MiniMessage (встроены `en` и `ru`, можно добавить любые) |

Все файлы прокомментированы, автоматически восстанавливаются при удалении и безопасно мигрируют при обновлении плагина (с бэкапами в `backups/`), сохраняя все ваши правки и комментарии.

---

## 🌱 Плавный рост и система полов

- **Линейный рост по наигранному времени.** Игрок плавно растёт от `scale.min` до максимума своего пола. Рост автоматически ставится на паузу, если игрок находится в тесном пространстве под потолком или между стенами (`growth.pause-when-boxed-in: true`).
- **Фиксированная или случайная длительность.** Задайте единое `growth.time-minutes` для всех или укажите диапазон `growth.time-min-minutes` / `growth.time-max-minutes` — тогда при первом входе каждому игроку выпадет своя длительность роста, сохраняемая в БД.
- **Свои полы и ручной рост.** Настраивайте любые полы в `gender.yml` или задавайте игрокам конкретный рост командой `/height`. При смене пола на вариант с меньшим потолком кастомный рост автоматически подстраивается под новый предел.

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

## 🌐 Межсерверная синхронизация и Velocity

При включении `network.sync-enabled: true` с общей БД MySQL/MariaDB:

- **Единый учёт времени по сети.** Переходы между серверами сети не ломают и не сбрасывают прогресс роста.
- **Мгновенное обновление кэша.** При изменении роста или пола Velocity-релей отправляет сигнал инвалидации, и соседние серверы тут же подгружают актуальное состояние из базы данных.

| Параметр | Область | Поведение |
|---|---|---|
| `network.sync-enabled` | Вся сеть | Включает централизованный учёт времени и синхронизацию через Velocity (требует рестарт) |
| `network.per-server` | Локально | Считать время этого сервера отдельно, а не в общий сетевой счётчик |
| `network.include-server` | Локально | Установите `false` в хабе/лобби, чтобы стояние в лобби не засчитывалось в рост |

## 🗄️ Хранилища и миграции

| Хранилище | Настройка | Особенности |
|---|---|---|
| **H2** *(по умолчанию)* | Без внешней БД | Встроенный single-JVM режим (`data/flectonegrowth`), не открывает TCP-порты |
| **MySQL** | Общая БД | Рекомендуется для сетей с Velocity (пул HikariCP) |
| **MariaDB** | Общая БД | Рекомендуется для сетей с Velocity (пул HikariCP) |
| **YAML** | Файл | Отложенная пакетная запись снимками (окно 2 с + flush при выключении) и автофоллбек |

- **Ленивая загрузка SQL-драйверов.** Драйверы H2, MySQL Connector/J и MariaDB скачиваются один раз при старте через форк Flectone Libby в `plugins/FlectoneGrowth/libs/`, проверяются по **SHA-256** и загружаются в изолированный classloader — поэтому универсальный JAR весит всего **~3 МБ**. Для серверов без интернета драйвер можно положить вручную по пути из лога или переключиться на `YAML`.
- **Безопасность и префиксы.** `storage.database.table-prefix` позволяет запускать несколько инстансов в одной физической БД (а старые таблицы `playergrowth_*` автоматически переименовываются на дефолтном префиксе). `storage.database.params` пропускает только строгий allowlist безопасных параметров TLS, кодировки, часового пояса, таймаутов и батчинга.
- **Удобные команды миграции:**
  - `/fg migrate playtime` — идемпотентный асинхронный импорт ванильной статистики наигранного времени для всех онлайн и оффлайн игроков (повторный запуск никогда не удваивает время).
  - `/fg migrate storage <from> <to>` — асинхронный перенос всех профилей (ники, рост, полы, длительность роста и все записи времени) между `YAML`, `H2`, `MYSQL` и `MARIADB`.

## 🌍 Язык клиента и цветовые темы

Каждый игрок видит сообщения, единицы измерения, названия полов и оставшееся время на **языке своего клиента Minecraft** (например `ru_RU` → `ru`, с откатом к `locale` из `config.yml` и `en`).

Все строки поддерживают полный синтаксис **MiniMessage** и тематические теги:

| Тег | Источник |
|---|---|
| `<primary>`, `<secondary>` | Цвета из `config.yml` (`colors.primary` / `colors.secondary`) |
| `<fcolor:N>` | Подхватывается напрямую из палитры `format.fcolor.default_colors` в FlectonePulse |
| `<gradient>`, `<hover>`, `<click>`, `<#rrggbb>` | Полная поддержка Adventure MiniMessage (Paper 1.20.5–1.21.4 и 1.21.5+ / 26.2) |

## 🎮 Команды и права

| Команда | Описание | Право (по умолчанию) |
|---|---|---|
| `/height <значение>` | Задать свой кастомный рост | `flectonegrowth.height` (`true`) |
| `/height remove` | Сбросить кастомный рост и вернуться к естественному | `flectonegrowth.height` (`true`) |
| `/height set <игрок> <значение>` | Задать кастомный рост другому игроку | `flectonegrowth.height.others` (`op`) |
| `/height remove <игрок>` | Сбросить кастомный рост другому игроку | `flectonegrowth.height.others` (`op`) |
| `/gender <пол>` | Выбрать свой пол | `flectonegrowth.gender` (`true`) |
| `/gender set <игрок> <пол>` | Задать пол другому игроку | `flectonegrowth.gender.others` (`op`) |
| `/growth summary [игрок]` | Показать рост, пол и прогресс (работает оффлайн) | `flectonegrowth.info` (`true`) / `.others` (`op`) |
| `/growth height [игрок]` | Показать только рост и прогресс (работает оффлайн) | `flectonegrowth.info` (`true`) / `.others` (`op`) |
| `/growth gender [игрок]` | Показать только пол (работает оффлайн) | `flectonegrowth.info` (`true`) / `.others` (`op`) |
| `/fg reload` *(или `/flectonegrowth reload`)* | Асинхронная перезагрузка конфигов, локализаций и PAPI | `flectonegrowth.admin.reload` (`op`) |
| `/fg migrate playtime` | Идемпотентный асинхронный импорт ванильной статистики времени | `flectonegrowth.admin.migrate` (`op`) |
| `/fg migrate storage <from> <to>` | Асинхронная миграция всех данных между `YAML`/`H2`/`MYSQL`/`MARIADB` | `flectonegrowth.admin.migrate` (`op`) |

> Право `flectonegrowth.update-notify` (`op`) определяет, кто получает уведомление в игре о выходе новой стабильной версии на GitHub.

## 🧩 Плейсхолдеры (PlaceholderAPI)

Все 15 плейсхолдеров **потокобезопасны** (можно использовать в async-чате, TAB и скорбордах) и поддерживают оффлайн-игроков:

| Плейсхолдер | Результат |
|---|---|
| `%flectonegrowth_height%` | Текущий рост в метрах (напр. `1.42`) |
| `%flectonegrowth_height_full%` | Текущий рост с локализованной единицей (напр. `1.42 м`) |
| `%flectonegrowth_height_min%` | Минимальный рост из конфига в метрах (работает без игрока) |
| `%flectonegrowth_height_max%` | Максимальный рост игрока с учётом пола в метрах |
| `%flectonegrowth_scale%` | Текущий сырой множитель `scale` (напр. `0.76`) |
| `%flectonegrowth_scale_min%` | Минимальный множитель `scale` (работает без игрока) |
| `%flectonegrowth_scale_max%` | Максимальный множитель `scale` с учётом пола |
| `%flectonegrowth_gender%` | Локализованное название пола |
| `%flectonegrowth_gender_key%` | Сырой непереведённый ключ пола (напр. `male`, `female`) |
| `%flectonegrowth_growth_remaining_seconds%` | Осталось секунд до полного роста (`0`, если вырос или кастом) |
| `%flectonegrowth_growth_remaining_formatted%` | Остаток времени в читаемом виде на языке игрока |
| `%flectonegrowth_growth_percentage%` | Прогресс роста в целых процентах (напр. `42%`) |
| `%flectonegrowth_growth_max_reached%` | `true` / `false` — достигнут ли максимум естественного роста |
| `%flectonegrowth_growth_active%` | `true` / `false` — продолжается ли сейчас естественный рост |
| `%flectonegrowth_has_custom_scale%` | `true` / `false` — установлен ли ручной кастомный рост |

**Локализация для смотрящего (belowname / TAB / чат):**
- **`%rel_flectonegrowth_<key>%`** *(FlectonePulse и стандарт PAPI)* — берёт данные владельца и переводит их на **язык смотрящего** (напр. `%rel_flectonegrowth_gender%`, `%rel_flectonegrowth_height_full%`, `%rel_flectonegrowth_growth_remaining_formatted%`).
- **`%rel_flectonegrowth_target_<key>%`** *(NEZNAMY/TAB)* — то же самое для плагинов с обратным порядком аргументов `(viewer, target)`.
- **Явный суффикс локали** — добавьте `_<locale>` или `_server` к `gender`, `height_full` или `growth_remaining_formatted` (напр. `%flectonegrowth_gender_ru%`, `%flectonegrowth_height_full_en%`, `%flectonegrowth_gender_server%`), чтобы зафиксировать язык независимо от локали клиента.

## 🤝 Интеграции и API для разработчиков

| Интеграция | Что добавляет |
|---|---|
| 💬 **[FlectonePulse](https://github.com/Flectone/FlectonePulse)** | Переиспользует `server-id`, отправляет сообщения через пайплайн FlectonePulse и подтягивает палитру `<fcolor:N>` (каждый пункт отключается в `integrations.yml`) |
| 🧩 **[PlaceholderAPI](https://github.com/PlaceholderAPI/PlaceholderAPI)** | 15 потокобезопасных плейсхолдеров `%flectonegrowth_*%`, `%rel_flectonegrowth_*%` на языке смотрящего, суффиксы локали и поддержка оффлайн-игроков |
| 🗣️ **Geyser / Floodgate** | `VARCHAR(32)` для ников — префиксные Bedrock-имена не обрезаются |
| ⚙️ **Java API и события** | Потокобезопасный `FlectoneGrowthAPI` через Bukkit `ServicesManager` + события `PlayerScaleChangeEvent`, `PlayerGenderChangeEvent`, `PlayerMaxGrowthReachedEvent` |

```java
RegisteredServiceProvider<FlectoneGrowthAPI> provider =
        Bukkit.getServicesManager().getRegistration(FlectoneGrowthAPI.class);
if (provider != null) {
    FlectoneGrowthAPI api = provider.getProvider();
    api.getHeight(player).ifPresent(meters -> ...);
    api.getGenderDisplayName(player, player.getLocale()).ifPresent(name -> ...);
}
```

## 🛠️ Сборка из исходников

```bash
# Сборка всех модулей и запуск юнит-тестов
./gradlew build

# Интеграционные тесты Testcontainers на реальных MySQL 8.4 и MariaDB 11.4 (требуется Docker)
./gradlew :core:integrationTest
```

Артефакты сборки:
- `minecraft/bukkit/build/libs/FlectoneGrowth-Bukkit-<version>.jar` — универсальный JAR (Bukkit/Spigot/Paper/Purpur/Folia + Velocity)
- `minecraft/velocity/build/libs/FlectoneGrowth-Velocity-<version>.jar` — лёгкий standalone JAR только для прокси Velocity

## 🙏 Благодарности

FlectoneGrowth построен на этих проектах:

- 💬 **[FlectonePulse](https://github.com/Flectone/FlectonePulse)** и 📦 **[Flectone Libby](https://github.com/Flectone/libby)** – интеграция экосистемы и загрузка зависимостей в рантайме с проверкой SHA-256
- 🎨 **[Adventure и MiniMessage](https://github.com/KyoriPowered/adventure)** – современное форматирование текстовых компонентов
- ⌨️ **[Cloud](https://github.com/Incendo/cloud)** – команды, парсеры и динамический таб-комплит
- 📚 **[HikariCP](https://github.com/brettwooldridge/HikariCP)** с **H2 / MySQL / MariaDB** – быстрая и надёжная работа с базами данных
- 📄 **[SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml)** – работа с YAML и миграции с сохранением комментариев
- 🧩 **[PlaceholderAPI](https://github.com/PlaceholderAPI/PlaceholderAPI)** – интеграция плейсхолдеров
- 🐳 **[Testcontainers](https://testcontainers.com/)** – интеграционное тестирование на реальных MySQL и MariaDB

Спасибо всем, кто использует и поддерживает FlectoneGrowth! Каждая звёздочка на GitHub помогает проекту расти ⭐
