<p align="center">
  <img src="android/app/src/main/res/mipmap-xhdpi/ic_banner.png" alt="sergPlayer Lite for Android" width="320" />
</p>

<h1 align="center">sergPlayer Lite (Android / Android TV)</h1>

<p align="center">
  <a href="#русский">Русский</a> · <a href="#english">English</a>
</p>

---

## Русский

### Описание проекта

**sergPlayer Lite** — оптимизированный медиаплеер и медиапортал для Android TV и ТВ-приставок. Приложение построено на гибридной архитектуре: нативный интерфейс Android Views (без WebView и тяжёлых фреймворков) в сочетании с высокопроизводительным ядром на **Rust** (`libsergcore.so`), обеспечивающим минимальное потребление оперативной памяти и стабильную работу на устройствах с ограниченными ресурсами.
[Версия для WebOS](https://github.com/serg-2005/sergPlayer)

### Системные требования

- **ОС:** Android 5.0 (API 21) и выше (Android TV, AOSP TV-приставки, эмуляторы).
- **Оперативная память:** от 1 ГБ ОЗУ (встроен автоматический режим экономии памяти при воспроизведении).
- **Поддерживаемые архитектуры (ABI):** `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64` (а также `universal` APK).
- **Управление:** пульт ДУ (D-pad, медиа-кнопки, голосовой ввод), мышь / аэромышь.

### Основные возможности

- **Воспроизведение видео:** Media3 ExoPlayer с приоритетным аппаратным декодированием (`MediaCodec`) и программной поддержкой расширенного набора аудио/видео кодеков через FFmpeg (`nextlib-media3ext`), настройка субтитров, аудиодорожек, скорости и соотношения сторон.
- **Внешние проигрыватели:** возможность передачи потока во внешний плеер (Vimu, JustPlayer или системный выбор приложения) с сохранением позиции просмотра.
- **Встроенный торрент-движок:** потоковое воспроизведение торрентов (на базе `seedpipe` в Rust-ядре) без установки сторонних серверов, с отображением кэша, скорости, пиров и сидов.
- **IPTV и каталоги:** поддержка плейлистов M3U / Xtream Codes, телепрограммы (EPG), логотипов каналов, пользовательских JS/ZIP-парсеров, избранного и истории просмотров (с группировкой сериалов).
- **Интерфейс для ТВ:** плиточный и списочный режимы каталога, поддержка скинов и масштабирования интерфейса, голосовой поиск с визуализацией микрофона, пошаговый прогресс поиска с таймаутами.
- **Добавление источников с телефона:** встроенный локальный веб-сервер и QR-код для быстрой передачи ссылок на плейлисты и парсеры со смартфона в одной Wi-Fi сети.
- **Автообновление:** проверка новых версий в [GitHub Releases](https://github.com/serg-2005/SergPlayer-android/releases) при запуске и из раздела *«Настройки → О программе»* с автоматическим подбором APK под архитектуру устройства.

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

---

## English

### Overview

**sergPlayer Lite** is a lightweight media player and media portal for Android TV and TV boxes. It combines a native Android Views UI (no WebView overhead) with a high-performance **Rust** core (`libsergcore.so`), designed for low RAM consumption and smooth operation even on entry-level 1 GB RAM devices.
[WebOS version](https://github.com/serg-2005/sergPlayer)

### System Requirements

- **OS:** Android 5.0 (API 21) or higher (Android TV, AOSP TV boxes, emulators).
- **RAM:** 1 GB minimum (automatic low-RAM memory trimming during playback).
- **Supported ABIs:** `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64` (plus a `universal` APK).
- **Input:** TV remote control (D-pad, media keys, voice search), mouse / air mouse.

### Key Features

- **Playback Engine:** Media3 ExoPlayer with hardware-first video decoding (`MediaCodec`) and extended audio/video codec support via FFmpeg (`nextlib-media3ext`), subtitle customization, audio track selection, playback speed, and aspect ratio controls.
- **External Players:** Optional playback handoff to external players (Vimu, JustPlayer, or Android system chooser) with watch-position tracking.
- **Embedded Torrent Streaming:** Built-in Rust torrent engine (`seedpipe`) with live buffering, cache, speed, seed/peer telemetry, requiring no external server.
- **IPTV & Catalogs:** M3U / Xtream playlists, EPG program guide, channel logos, custom JS/ZIP parser support, favorites, and watch history with series grouping.
- **TV-First UI:** Grid and list views, themes/skins, UI scaling, voice search with live microphone spectrum visualizer, and per-source search progress with timeouts.
- **Phone Upload via QR Code:** Local web server with QR code to send playlist URLs and parser archives from a smartphone on the same Wi-Fi network.
- **In-App Updates:** Automatic startup and manual update checks against [GitHub Releases](https://github.com/serg-2005/SergPlayer-android/releases) with ABI-aware APK download and installation.

### Content Parsers Distribution Notice

> **Notice:** Source code for content parsers is **not distributed** in this repository (only the clean `--clean` application source without built-in content modules is published to GitHub).
>
> For demonstration purposes, prebuilt parsers are included in the compiled **APK** release packages available under [Releases](https://github.com/serg-2005/SergPlayer-android/releases). Users may also add their own playlists and parsers.

### Installation

1. Download the matching APK for your device architecture from **[Releases](https://github.com/serg-2005/SergPlayer-android/releases)** (`armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`, or `universal`).
2. Install it via a file manager, USB drive, or ADB (`adb install -r <file>.apk`).
3. Subsequent updates can be downloaded and installed directly from inside the app.
