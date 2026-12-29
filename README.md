<p align="center">
  <img src="android/app/src/main/res/mipmap-xhdpi/ic_banner.png" alt="sergPlayer for Android" width="320" />
</p>

<h1 align="center">sergPlayer (Android / Android TV)</h1>

<p align="center">
  <a href="#русский">Русский</a> · <a href="#faq">FAQ</a> · <a href="#english">English</a> · <a href="#faq-en">FAQ (EN)</a>
</p>

---

## Русский

### Описание проекта

**sergPlayer** — оптимизированный медиаплеер и медиапортал для Android TV и ТВ-приставок. Приложение построено на гибридной архитектуре: нативный интерфейс Android Views (без WebView и тяжёлых фреймворков) в сочетании с высокопроизводительным ядром на **Rust** (`libsergcore.so`), обеспечивающим минимальное потребление оперативной памяти и стабильную работу на устройствах с ограниченными ресурсами.

Также доступна [версия для LG webOS](https://github.com/serg-2005/sergPlayer).

### Системные требования

- **ОС:** Android 5.0 (API 21) и выше (Android TV, Google TV, AOSP TV-приставки, эмуляторы).
- **Оперативная память:** от 1 ГБ ОЗУ (встроен автоматический режим экономии памяти при воспроизведении).
- **Поддерживаемые архитектуры (ABI):** `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64` (а также `universal` APK).
- **Управление:** пульт ДУ (D-pad, медиа-кнопки, голосовой ввод), мышь / аэромышь.

### Основные возможности

- **Воспроизведение видео и адаптивный плеер:** Media3 ExoPlayer с приоритетным аппаратным декодированием (`MediaCodec`) и программной поддержкой расширенного набора аудио/видео кодеков через FFmpeg (`nextlib-media3ext`). Единый компактный стиль кнопок с автоматическим скрытием неиспользуемых элементов (субтитры, выбор озвучки, качество, главы), настройка скорости, соотношения сторон и живой предпросмотр положения/стиля субтитров.
- **Внешние проигрыватели:** передача потока во внешний плеер (Vimu, JustPlayer или системный выбор приложения) с сохранением позиции просмотра.
- **Встроенный торрент-движок:** потоковое воспроизведение торрентов (на базе `seedpipe` в Rust-ядре) без установки сторонних серверов, с отображением буфера, скорости, пиров и сидов. При желании можно подключить внешний TorrServe.
- **Умный пропуск заставок, превью и переход к следующей серии:** автоматическое определение и пропуск вступительных заставок, повторов («Ранее в сериале») и финальных титров с переходом к следующей серии (главы внутри файла + открытые базы TheIntroDB, IntroDB, SkipDB, AniSkip). Прямо поверх видео доступен полупрозрачный редактор **«Заставка | Превью»** с навигацией по кадрам и кнопкой **«Запустить тест»** (настройки запоминаются для всего сериала). Предусмотрены защита от повторного автопропуска при перемотке назад, автоотключение пропуска превью в 1-й серии 1-го сезона и задержка отмены `×3` в 1-й серии нового сезона.
- **Навигация по главам и трейлеры:** отметки глав на полосе перемотки и список глав в плеере; просмотр трейлера прямо из карточки фильма или сериала.
- **Расширенный поиск:** сквозной поиск по источникам и серверам JacRed (с возможностью указать свои адреса через запятую), кнопка «Найти ещё» в карточке, голосовой поиск с визуализацией микрофона, история запросов и прогресс поиска с таймаутами.
- **IPTV и каталоги:** поддержка плейлистов M3U / Xtream Codes, телепрограммы (EPG), логотипов каналов, пользовательских JS/ZIP/JSON-парсеров, избранного и истории просмотров (с группировкой сериалов).
- **Интерфейс для ТВ, языки и каналы Android TV:** плиточный и списочный режимы, скины и масштабирование интерфейса, публикация разделов витрины на главный экран Android TV 8.0+, автоопределение и смена языка интерфейса (с загрузкой собственных переводов `.json`), настройка часового пояса.
- **Добавление источников с телефона:** встроенный локальный веб-сервер с сессионной защитой и QR-код для быстрой передачи ссылок на плейлисты и парсеры со смартфона в одной Wi-Fi сети, а также выбор локальных файлов с приставки.
- **Автообновление:** проверка новых версий в [GitHub Releases](https://github.com/serg-2005/SergPlayer-android/releases) при запуске и из раздела *«Настройки → О программе»* с прокруткой списка изменений с пульта (`▲`/`▼`), проверкой SHA-256 и автоматическим подбором APK под архитектуру устройства.

### Политика распространения парсеров контента

> **Важно:** Исходный код парсеров контента **не распространяется** и исключён из настоящего репозитория (в GitHub публикуется чистая исходная сборка `--clean` без встроенных модулей контента).
>
> Для демонстрации возможностей приложения готовые парсеры включены в собранные установочные пакеты **APK**, доступные в разделе [Releases](https://github.com/serg-2005/SergPlayer-android/releases). Пользователи также могут подключать собственные плейлисты и парсеры.

### Установка

1. Перейдите в раздел **[Releases](https://github.com/serg-2005/SergPlayer-android/releases)** и скачайте APK для архитектуры вашего устройства:
   - `armeabi-v7a` — большинство 32-битных Android TV приставок;
   - `arm64-v8a` — современные 64-битные ARM-устройства;
   - `x86` / `x86_64` — устройства и эмуляторы на базе Intel/AMD;
   - `universal` — универсальный пакет (если архитектура неизвестна).
2. Установите APK на устройство (через файловый менеджер, USB-накопитель или `adb install -r <файл>.apk`).
3. Дальнейшие обновления приложение предложит скачать и установить автоматически.

<a id="faq"></a>
### FAQ (Часто задаваемые вопросы)

- **Чем витрина sergPlayer отличается от других и в чём её преимущество?**
  Большинство подобных приложений просто дублируют общие списки с TMDB или Кинопоиска, где много ещё не вышедших фильмов, «пустых» карточек без раздач, а отечественные новинки и телепередачи почти не представлены или теряются среди зарубежных релизов. Витрина sergPlayer строится иначе — от реальных доступных релизов:
  - **Только то, что уже можно посмотреть:** в подборки попадают фильмы, сериалы, мультфильмы, аниме, телешоу и юмор, у которых действительно есть рабочие источники, а не просто анонсы.
  - **Сильная подборка российского контента:** отдельные актуальные разделы с отечественными фильмами, российскими сериалами, телешоу и юмором — свежие серии и выпуски появляются по мере выхода с нормальными обложками и описаниями самих передач, а не случайными заглушками из зарубежных баз.
  - **Все раздачи в одной карточке:** вместо множества одинаковых постеров с разных трекеров все варианты качества и озвучки объединены в одной карточке, самые «живые» раздачи отображаются выше, а кнопкой «Найти ещё» можно быстро подключить дополнительный поиск (включая JacRed и Jackett).
  - **Наглядные метки качества:** сразу видно, вышел ли фильм в хорошем качестве (1080p / 4K) или пока доступна только экранка.
  - **Быстрая работа на любом ТВ:** витрина заранее собрана и отсортирована, поэтому главная страница открывается практически мгновенно и не нагружает телевизор.
  - **Трейлеры, актёры и гибкая настройка:** прямо из карточки можно посмотреть трейлер (с приоритетом русского языка) или перейти к фильмам с выбранным актёром, а саму витрину — полностью настроить под себя (порядок категорий, плитка или список, размер постеров и шрифта).
  - **Бесплатно и без рекламы:** без подписок, скрытых ограничений и рекламных вставок.
- **Нужно ли устанавливать TorrServe?**
  Нет, в приложение уже встроен торрент-движок Seedpipe. При желании адрес своего сервера TorrServe можно указать в разделе *«Настройки → Плеер и торренты»*.
- **Не загружаются каталоги, трекеры или постеры — что делать?**
  Откройте *«Настройки → Edge-прокси и сеть»* и включите **«Каскад Edge-шлюзов»**.
- **Откуда берутся таймкоды для автопропуска и почему он работает в основном для зарубежных сериалов?**
  Программа ищет метки заставок, превью и титров в двух источниках: сначала проверяет **главы, вшитые в сам видеофайл** (они точнее всего соответствуют конкретной раздаче), а при их отсутствии обращается к **внешним открытым базам таймкодов** (`TheIntroDB`, `IntroDB`, `SkipDB`, а для аниме — `AniSkip`). Поскольку международные базы и разметка глав в файлах наполняются преимущественно для зарубежных релизов и аниме, для российских сериалов и локальных раздач автоматических данных в открытых базах обычно нет.
- **Зачем нужен ручной режим «Заставка | Превью» и как им пользоваться?**
  Ручной режим предназначен для российских сериалов, редких раздач и случаев, когда автотаймкоды смещены из-за вставок озвучки или рекламы. Нажмите кнопку **«Заставка»** на панели плеера, выберите в верхнем слайдере **«Заставка»** или **«Превью»**, отметьте начало и конец (удобно листать кадры прямо из окна и нажимать *«Задать текущую позицию»*) и при желании проверьте кнопкой **«Запустить тест»**. Настройка сохраняется для всего сериала, автоматически применяется в следующих сериях и имеет приоритет выше внешних баз. Общие параметры (включение, время на отмену, минимальная длина, задержка `×3` в 1-й серии нового сезона) находятся в *«Настройки → Плеер и торренты»*.
- **Как добавить свой плейлист или парсер (`.zip` / `.js` / `.json`)?**
  Перейдите в раздел *«Источники»* и выберите *«Добавить с телефона (HTTP)»* (по QR-коду в одной Wi-Fi сети) либо *«Добавить источник → + Парсер → Локальный файл / URL»*.
- **Как подключить свои серверы JacRed?**
  Откройте *«Настройки → Плеер и торренты → Серверы JacRed»* и укажите адреса через запятую (по умолчанию указан `jac.red`).
- **Как вывести каналы на главный экран Android TV?**
  Откройте *«Настройки → Интерфейс и скины → Каналы главного экрана Android TV»*, отметьте нужные разделы витрины и нажмите *«Опубликовать / обновить»*.
- **Как сменить или добавить язык интерфейса?**
  Откройте *«Настройки → Интерфейс и скины → Язык»* — доступен автовыбор по системе, встроенные языки и подключение собственного файла перевода (`.json`).
- **Как закрыть приложение?**
  Удерживайте кнопку **«Назад»** на пульте ДУ.

---

## English

### Overview

**sergPlayer** is a lightweight media player and media portal for Android TV and TV boxes. It combines a native Android Views UI (no WebView overhead) with a high-performance **Rust** core (`libsergcore.so`), designed for low RAM consumption and smooth operation even on entry-level 1 GB RAM devices.

Also available: [LG webOS version](https://github.com/serg-2005/sergPlayer).

### System Requirements

- **OS:** Android 5.0 (API 21) or higher (Android TV, Google TV, AOSP TV boxes, emulators).
- **RAM:** 1 GB minimum (automatic low-RAM memory trimming during playback).
- **Supported ABIs:** `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64` (plus a `universal` APK).
- **Input:** TV remote control (D-pad, media keys, voice search), mouse / air mouse.

### Key Features

- **Playback Engine & Adaptive Player UI:** Media3 ExoPlayer with hardware-first video decoding (`MediaCodec`) and extended audio/video codec support via FFmpeg (`nextlib-media3ext`). Unified compact player toolbar that automatically hides unused buttons (subtitles, audio tracks, quality, chapters), playback speed & aspect controls, and live subtitle position/style preview.
- **External Players:** Optional playback handoff to external players (Vimu, JustPlayer, or Android system chooser) with watch-position tracking.
- **Embedded Torrent Streaming:** Built-in Rust torrent engine (`seedpipe`) with live buffer, speed, seed/peer telemetry, requiring no external server (optional TorrServe support included).
- **Smart Intro / Preview Skip & Next Episode:** Automatic detection and skipping of opening title sequences, recaps, and end credits with next-episode handoff (embedded file chapters + open databases: TheIntroDB, IntroDB, SkipDB, AniSkip). Includes a translucent on-video **Opening | Preview** manual editor with frame navigation and a **Run test** button, saved per series. Automatically suppresses re-triggering after manual rewind, disables preview skip on S01E01, and triples cancel delay on new-season premieres (configurable in Settings).
- **Chapter Navigation & Trailers:** Chapter markers on the seek bar, chapters drawer in the player, and in-card trailer playback.
- **Unified Search & JacRed:** Cross-source and JacRed search (custom comma-separated server list), in-card *“Find more”*, voice search with live microphone spectrum visualizer, search history, and per-source progress with timeouts.
- **IPTV & Catalogs:** M3U / Xtream playlists, EPG program guide, channel logos, custom JS/ZIP/JSON parser support, favorites, and watch history with series grouping.
- **TV-First UI, Languages & Android TV Channels:** Grid and list views, themes/skins, UI scaling, Android TV 8.0+ home screen channels, system auto-language & custom `.json` translation packs, and time-zone sync for clock and EPG.
- **Phone Upload via QR Code:** Local token-protected web server with QR code to send playlist URLs and parser archives from a smartphone on the same Wi-Fi network, plus local file picker support.
- **In-App Updates:** Startup and manual update checks against [GitHub Releases](https://github.com/serg-2005/SergPlayer-android/releases) with remote-scrollable release notes (`▲`/`▼`), SHA-256 verification, and ABI-aware APK installation.

### Content Parsers Distribution Notice

> **Notice:** Source code for content parsers is **not distributed** in this repository (only the clean `--clean` application source without built-in content modules is published to GitHub).
>
> For demonstration purposes, prebuilt parsers are included in the compiled **APK** release packages available under [Releases](https://github.com/serg-2005/SergPlayer-android/releases). Users may also add their own playlists and parsers.

### Installation

1. Download the matching APK for your device architecture from **[Releases](https://github.com/serg-2005/SergPlayer-android/releases)** (`armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`, or `universal`).
2. Install it via a file manager, USB drive, or ADB (`adb install -r <file>.apk`).
3. Subsequent updates can be downloaded and installed directly from inside the app.

<a id="faq-en"></a>
### FAQ

- **How is the sergPlayer showcase different from other apps, and what are its advantages?**
  Most similar apps simply mirror generic TMDB or Kinopoisk lists filled with unreleased titles and empty cards without working streams, while local releases and TV shows are missing or buried. The sergPlayer showcase is built bottom-up from real available releases:
  - **Only watchable titles:** movies, series, cartoons, anime, TV shows, and comedy appear in the showcase only when working sources actually exist — not just announcements.
  - **Strong regional & TV show coverage:** dedicated up-to-date rows for regional movies, series, TV shows, and comedy with proper release artwork and descriptions instead of mismatched foreign metadata.
  - **All releases merged into one card:** instead of duplicate posters from different trackers, every quality and dub option is grouped in a single card with the healthiest releases on top, plus a one-click *“Find more”* search (including JacRed and Jackett).
  - **Clear quality badges:** immediately shows whether a title is out in 1080p / 4K or only available as a CAM release.
  - **Instant loading on any TV:** the showcase is pre-built and sorted, so the home screen opens almost immediately without stressing low-end hardware.
  - **Trailers, cast & full customization:** watch trailers right from the card, jump to other titles by a selected actor, and customize category order, grid/list mode, poster size, and font size.
  - **Free and ad-free:** no subscriptions, hidden limits, or ad inserts.
- **Do I need to install TorrServe?**
  No. The Seedpipe torrent engine is built directly into the app. If you prefer an external TorrServe server, you can configure its URL under *Settings → Player & Torrents*.
- **Where do intro/preview skip timestamps come from, and why does auto-skip work mostly on international shows?**
  The player checks two sources: first **embedded chapters inside the video file** (most accurate for that exact release), and then **open community databases** (`TheIntroDB`, `IntroDB`, `SkipDB`, and `AniSkip` for anime). Because community databases and chapter markers are primarily populated for international series and anime, local/regional releases often have no entries there.
- **What is the manual “Opening | Preview” mode for, and how do I use it?**
  Manual mode covers regional shows, rare releases, or releases with shifted timings due to dub intros. Press **Intro** on the player bar, switch between **Opening** and **Preview** at the top, mark start and end while scrubbing the video right behind the translucent panel, and optionally click **Run test**. Saved ranges apply automatically to all episodes of that series and take priority over external databases.
- **How do I add custom playlists, parsers (`.zip` / `.js` / `.json`), or JacRed servers?**
  Open *Sources* to add via QR code from your phone or from a local file/URL. Custom JacRed servers can be set in *Settings → Player & Torrents → JacRed servers*.
- **How do I publish channels to the Android TV home screen or switch language?**
  Go to *Settings → Interface & Skins* to configure Android TV Home Channels and interface language (including importing custom `.json` language packs).
- **How do I exit the app?**
  Press and hold the **Back** button on your remote.

---

### Licenses & Attributions

Open-source licenses and third-party database notices (Seedpipe, librqbit, Media3 ExoPlayer, NextLib FFmpeg, SkipDB ODbL 1.0, etc.) are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and bundled inside the app under *Settings → About → Licenses*.
