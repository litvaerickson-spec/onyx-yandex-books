# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [v2.1.0] - 2026-12-09

**ПРЕ-РЕЛИЗ (PRE-RELEASE, `versionCode 78`):** Переход на официальный протокол синхронизации Яндекс Книг v6.89 (`sync_state`, `ProgressUpdated` + очередь `books_reading`, калибровка времени `ServerTimeClock`, `SavingGate` на возврате из фона), SQLite v13, полка «Хочу прочитать», «Подписки на авторов» и сортировка библиотеки.

### Added
- **Калибровка времени и таймауты (`ServerTimeClock`, `ServerTimeInterceptor`, `HttpClientFactory`)**:
  - Автоматический расчёт сдвига системных часов ридера относительно заголовка `Date` сервера с компенсацией `RTT/2` (TTL 1 ч, сброс при устаревании > 3 дней) и форматированием ISO-8601 совместимым с Android 4.2.2+ (`API 17`, без паттерна `"XXX"`).
  - Добавлены раздельные OkHttp-клиенты: стандартный (`20 s callTimeout`), быстрый (`3 s` для проверки прогресса при возврате из фона) и загрузочный (`120 s readTimeout` без `callTimeout`).
- **SQLite v13 и очередь прогресса (`DatabaseHelper`, `Book`, `AppSettings`)**:
  - Добавлены таблицы `books_progress`, `books_reading`, `sync_meta`, `followed_authors` и колонки `books` (`changes_count`, `local_status`, `updated_at`, `added_at`, `manually_removed_download`).
  - Реализованы правила слияния карточек (серверное `removed` побеждает, 3-way merge при конкурентной смене полки во время `PUT`), сохранение `subscription_expires_at_ms` (28 дней офлайн-чтения) и сортировка `library_sort` (`UPDATED_AT` / `ADDED_AT`).
- **GraphQL Whitelist и оркестратор (`GraphQLQueries`, `ProgressOutboxController`, `SyncOrchestrator`, `YandexBooksApp`)**:
  - Подключены все 10 whitelisted GraphQL-операций клиента v6.89 (`ProgressUpdated`, `GetContentsFromTimestamp`, `TextBookCurrentProgress`, `UserLibraryCards`, `ProfileSubsCountAgeRestriction`, `ProfileSubscriptions`, `SubscribeOnSource`, `UnsubscribeFromSource`, `SeriesParts`, `PersonV2`), единые заголовки `Bookmate/6.89` и `Subscription-Country`.
  - В `ProgressOutboxController` внедрены активный секундомер на `SystemClock.elapsedRealtime()`, 300-секундная ротация `sessionId`, пакетная отправка до 100 записей, экспоненциальный throttle при 5xx/GraphQL-ошибках (`60 -> 120 -> 240 -> 480 s`) и cooldown (`8 -> 4 -> 2 -> 1 s`).
  - `SyncOrchestrator` коалесцирует запросы (`triggerFullSync`, `triggerDirtyPush`, `triggerFlushUpdates` с дебаунсом `1000 ms`) и реагирует на восстановление Wi-Fi (`CONNECTIVITY_ACTION`).
- **Разделы «Мои книги», авторы, серии и поведение ридера (`activity_main.xml`, `MainActivity`, `ReaderActivity`)**:
  - Добавлены кнопка сортировки `btn_library_sort`, полка **`Хочу прочитать`**, раздел **`Подписки на авторов`** с карточкой автора (`PersonV2` + `SubscribeOnSource`/`UnsubscribeFromSource`), переименование своих полок (`PUT /api/v5/bookshelves/{uuid}`) и переключение серий на GraphQL `SeriesParts`.
  - В `ReaderActivity`: дебаунс `1000 ms`, фоновая отправка каждые `60 s`, проверка серверного прогресса за `3 s` под `SavingGate` после паузы от `15 min`, и 4 автоперехода статуса (`MoveToInProgress`, `AutoAdd`, `ReopenFinished`, `EndOfBook`).

### Fixed
- **Синхронизация названий и порядка полок с официальным приложением Яндекс Книг (`activity_main.xml`, `strings.xml`, `MainActivity`, `user_guide.md`)**: раздел «Мои книги» выстроен в официальном порядке (`Ещё читаю`, `Хочу прочитать`, `Все`, `Законченные`, `На устройстве`), подписи «Все книги», «На устройстве — офлайн», «Прочитано» и «Закончено» приведены к официальным **`Все`**, **`На устройстве`** и **`Законченные`**, а устаревшие «Ещё не читаю», «Неначатые», «Ненач.» и «В планы» заменены на **`Хочу прочитать`** / **`Хочу`**; протокол обмена (`want_to_read` / `pending` / `to_read`) не менялся.
- Исправлено удаление книги с пользовательской полки: переход с ошибочного `DELETE /api/v5/bookshelves/{uuid}/posts/{postUuid}` на `DELETE /api/v5/posts/{postUuid}`.
- Добавлено самоисцеление `POST 422` (через `GET /books/{uuid}` -> `PUT`) и идемпотентный `DELETE 404`, а также глобальная реакция на `HTTP 401` и GraphQL `TOKEN_EXPIRED` через `AuthExpiredListener` (без автоочистки токена/БД и с сохранением ожидающего сигнала при смене экранов).
- **Стабилизация и устранение гонок по итогам глубокого аудита (`v2.1.0`)**:
  - Разделены блокировки `ProgressOutboxController` (`trackingLock` и `flushLock`) — фоновый `flushOutboxSync` больше не может подвесить главный UI-поток при перелистывании; исправлены счетчик пауз, `documentUuid` (без подмены на `bookUuid`) и выставление `progress.is_synced = 1` после подтверждения батча (исключены дубли из `SyncManager`).
  - В `DatabaseHelper` и `SyncOrchestrator`: сохранение `rest_max_changes_count` в `sync_meta` для рабочего `NOOP`, обновление `books.updated_at` при чтении, защита `manually_removed_download` и `local_status='pending'` при `CONFLICT_REPLACE`, устранение двойного `*100` и перезаписи при `readAtMs == 0` в `applyRemoteProgressV3`, сохранность офлайн-флагов оркестратора и безопасный порядок `TokenStorage.clear()` до очистки SQLite и кэша при выходе.
  - В `YandexBooksApiClient`, `ServerTimeClock`, `HttpClientFactory`: изолированные диспетчеры для `fastClient` / `downloadClient`, использование `downloadHttpClient` в `tryDownloadSync` (защита `Auth-Token` на редиректах и снятие лимита 20 с), fallback и строгая проверка `value` в `executeProgressUpdatedBatchSync`, калибровка времени только по хостам Яндекс/Bookmate.
  - В `ReaderActivity` и `MainActivity`: устранены конкурирующие вызовы `getAllUserBooks` / `updateBookShelfState` поверх `SyncOrchestrator`, восстановлена работа переходов `MoveToInProgress` / `ReopenFinished`, исправлена 15-минутная сверка `triggerForegroundResumeQuickSync`, подключено сохранение и проверка 28-дневного офлайн-доступа подписки и сохранение пакетно скачанных томов серий в локальную БД.
- **Сквозной переход по большим сериям (`ReaderActivity`, `YandexBooksApiClient`, `MainActivity`)**: автозагрузка ещё не скачанного следующего тома через `CacheManager.ensureBookReady` при нажатии «Читать следующую →», пропуск уже завершённых томов, исправление 1-индексации `position` в GraphQL `SeriesParts` и прямой запуск `showBatchDownloadDialog` из окна серии.
- **Финальный аудит безопасности, UI и жизненного цикла (`v2.1.0`)**: усилена изоляция WebView/OAuth (`AuthActivity`, `AuthWebViewActivity`, `DeviceCodeAuthManager`, `LocalAuthServer` с CSRF/POST), верификация подписи/SHA-256 и SemVer OTA-обновлений (`AppUpdateManager`, `LocalFileProvider`), атомарная санитизированная диагностика (`DiagSanitizer`, `DiagLogger`, `CrashHandler`, `BugReportPayload`, `BugReportClient`), защита 15-минутной паузы/SavingGate и закрытия диалогов/клавиш в `ReaderActivity`/`HardwareKeyHandler`, контраст E-Ink кнопок, очистка терминологии (ридер вместо устаревших формулировок) и защита слоговых переносов от одиночных букв.
- **Синхронизация «Прочитано» и вёрстка нижней строки с переносом (`#RPT-C6CA60`)**:
  - В `YandexBooksApiClient`, `SyncOrchestrator`, `DatabaseHelper` и `ReaderActivity`: в `pushLibraryCardMutationSync` добавлены проверка фактического `state` в ответе `PUT`, откат на `PATCH`/`DELETE+POST+PUT` через общий `executeCardMutationWithRecoverySync` и логи `DiagLogger`; в `SyncOrchestrator.drainPendingCycles` отправка локальной очереди (`books_reading`, карточки, `sync_queue`, `pending_shelf_moves`, `booksNeedingCloudReset`) перенесена строго до `runRestDeltaPull`, причём `ProgressOutboxController.flushOutboxSync` выполняется до `runPendingCardsPush` (и сохраняет `desiredShelfState="finished"` для `sync_queue`), чтобы `Прочитано` не сбрасывалось ни входящей дельтой, ни старым `ProgressUpdated`.
  - Устранена 20-секундная самоблокировка `AppExecutors.sync()` при разборе устаревшей очереди (`sendReadingProgressOnSyncThread` + `executeReadingProgressTask` в `YandexBooksApiClient` и `SyncOrchestrator`), а также бесконечный цикл повторной отправки старых записей `sync_queue` поверх свежего прогресса (`DatabaseHelper.getUnsyncedProgressList()` выбирает новейший снимок между `sync_queue` и `progress`, а `SyncOrchestrator`/`ProgressOutboxController` очищают `sync_queue` при `latest.isSyncedWithServer()`).
  - В `TextPaginator` и `ReaderCanvasView`: учтён сдвиг `(-fmTop) * (fontScale - 1.0f)` для страниц, начинающихся с заголовка (`fontScale > 1.0f`), захвачены реальные `FontMetrics` в `StyleMeasurer`, а горизонтальное ограничение отрисовки строк в `ReaderCanvasView` расширено с `maxAllowedX + 12f` до `getWidth()`, чтобы нижняя строка и вторая часть перенесённого слова не обрезались на конце страницы.
- **Офлайн-обложки всей библиотеки, убран дубль вкладки «Все» и точная навигация по оглавлению (`v2.1.0`)**:
  - В `CoverLoader`, `YandexBooksApiClient`, `SyncOrchestrator` и `MainActivity`: добавлено постоянное хранилище обложек в `filesDir/library_covers/` и фоновая предзагрузка (`prefetchLibraryCovers`, с валидацией декодирования без выделения пикселей в RAM) для всех книг библиотеки — включая нескачанные тома на дальних страницах списка, — а также учтён GraphQL-ключ `cover.url` и нормализация `//`-URL.
  - Исправлено удаление офлайн-обложек с диска при нехватке памяти (`YandexBooksApp.onTrimMemory` / `onLowMemory` переведены с `CoverLoader.clearAllCaches` на `CoverLoader.clearMemoryCacheIfInitialized`, очищающий только RAM); добавлены защита эпохи `cacheEpoch` и вынос `prefetchLibraryCovers` в `AppExecutors.io()`, логирование ошибок загрузки обложек и проверка `library_covers/` в `CacheManager.getCoverBitmap`.
  - В `activity_main.xml` и `MainActivity`: с верхней панели вкладок убрана дублирующая кнопка `tab_to_read_btn` («Все»); осталось 4 вкладки (`Читаю`, `Мои книги`, `Каталог`, `Поиск`), при открытии `Мои книги → Все книги` активной подсвечивается вкладка `Мои книги` и кнопка «Назад» возвращает в «Мои книги».
  - В `EpubFormatting`, `EpubParser`, `TextPaginator`, `CacheManager` и `ReaderActivity`: добавлена прямая привязка HTML-якорей `id`/`name` к точному смещению строки в отформатированном тексте (минуя погрешность пропорции `visibleBefore/visibleTotal` и ошибку `&nbsp;` в fallback-поиске), исправлен расчёт `splitOffset = globalCharOffset` при переносе первого абзаца целиком на новую страницу (включая `\uFFF2`/`\uE010` префиксы), добавлено фоновое автообновление `toc_v211.flag` для ранее кэшированных книг и точный расчёт номеров страниц оглавления по готовым страницам в `chapterPagesMemoryCache`.
- **Комплексный аудит перед финальной приёмкой (`v2.1.0`)**:
  - Обложки и кэш: безопасный парсинг URL обложек (`extractCleanCoverUrl` + защита от `"null"` и JSON-объектов в `DatabaseHelper`), запрет удаления валидных файлов с диска при OOM (`isCorruptImageFile`), отказ от кэширования текстовых заглушек в `memoryCache`, `cacheEpoch`-проверка и `InFlightCoverTask` в `CoverLoader`, заголовки `Accept`/`Authorization` для хостов Яндекс Книг, очистка `CacheManager.trimMemoryCaches(true)` при переключении дизеринга, предзагрузка после инкрементального `doFlush` и удаление `library_covers/` при удалении книги.
  - Синхронизация, загрузки и статистика: обязательное подтверждение `stateConfirmed` при явной смене полки (`finished`/`want_to_read`), учёт отмены `activeCall.isCanceled()` в `saveResponseBodyToFile`, защита от усечения снимка >200 страниц (`loadLibraryPage`) и от удаления личных файлов при частичном сбое `/profile/uploads` (`allowPrune`), сохранение `total_chapters` и защита `user_books` в `DatabaseHelper`, разблокировка `flushLegacyPendingQueuesBlocking` при смене `authEpoch` и перенос остатка времени чтения >30 минут в `ProgressOutboxController`.
  - Ридер, оглавление, UI и диалоги: блокировка и снятие преждевременного `toc_v211.flag` в `CacheManager.loadTocTree`, асинхронное открытие оглавления и обновление кэша после фонового переразбора в `ReaderActivity`, извлечение `domBlocks` до публикации страниц предзагрузки, исправления `parseNcxTree`, `buildAnchorOffsetMap`, мягких переносов в FB2, `pageStartCharOffset` на пустых абзацах и переноса `splitRest` в `TextPaginator`, строгая проверка имени файла обложки в `ReaderCanvasView`, снятие ложного 400-мс дебаунса в `AboutSupportDialogs` и освобождение реестра диалогов, защита `loadingTextView`/отложенного `onResume`/обновления футера в `MainActivity` и `singleLine`/`ellipsize` на узких E-Ink экранах.
- **Ускорение открытия нескачанных книг, устранение повторного разбора и ANR (`#RPT-430484`)**:
  - `ArchiveSafetyGuard`: проверка путей без `split()`, прямое чтение в буфер по `sizeHint` и быстрый регистронезависимый путь для UTF-8 до JNI `Charset.isSupported`.
  - `EpubFormatting`: нативный `String.indexOf`/`lastIndexOf` в ASCII-поиске, кэш отсутствующих CSS и переиспользование неизменяемого `CssSheet` при единственном внешнем стиле, раздельная проверка `<img>`/`<image>`, однопроходный декодер `NAMED_ENTITY_MAP`, проверка `hasVisibleContent()` без аллокации в `flushRichLine()` и быстрый путь тегов без атрибутов.
  - `EpubParser`: единый индекс записей ZIP на разбор, выборочное хранение `rawHtml` в Фазе 1 только при недостающих якорях, прямое чтение `anchorCharOffsets` в `resolveNodeOffsetsCollect`, параллельный разбор глав в 2 потока через `ParallelChapterWorker` и `setWorkerThreadFactory()` (с дефолтным фоллбэком), лёгкий метод `extractFootnotesOnlyFromEpub()`.
  - `AppExecutors` / `MainActivity` / `CacheManager` / `ReaderActivity`: приоритет `-4` для `ybooks-epub`, `FLAG_KEEP_SCREEN_ON` на диалоге загрузки и ограниченный `PARTIAL_WAKE_LOCK` на время разбора, защита `extrasInFlight` от повторного полного парсинга в `ensureFootnotesExtractedSync`, вынос автообновления TOC с главного потока (устранение ANR из `#RPT-430484`). Добавлены 5 JUnit 5 тестов в `EpubParserPerformanceTest`.
- **Полнота и синхронизация полки «Ещё читаю» (`GraphQLQueries`, `YandexBooksApiClient`, `DatabaseHelper`, `SyncOrchestrator`)**:
  - `YandexBooksApiClient`: исправлен маппинг статуса аудиокарточек `/audio_cards` (`state="listening"` → `"reading"`, `extractAudioCardProgressPercent`, `resolveShelfWithLinkedAudio`); убран пропуск двойных текстово-аудио изданий при `FULL_SYNC`, добавлен перенос `linked_audio_uuid`/`audio_percent`/`audio_updated_at` без понижения активных текстовых полок и без перезаписи текстового прогресса/CFI.
  - `GraphQLQueries` и `YandexBooksApiClient`: добавлен дословный whitelisted-запрос `UserLibrary` (`OPENED`, `ALL`) как рабочий fallback, когда `UserLibraryCards` возвращает пустую страницу (`count=0`), с учётом `TextBook`, `TextSerial` и связанных `AudioBook` без сброса существующего прогресса и без ложной очистки библиотеки при сетевой ошибке; добавлен разбор вложенного `book.library_card` в `extractProgress`/`parseBookFromCard` (для `GET /api/v5/books/{uuid}`) и статусов `"in_progress"`/`"listening"`, а также обработка `AudioBook`/`readAtMs` в `CFT1970`.
  - `DatabaseHelper`: сохранение метаданных аудиокарточек (`linked_audio_uuid`, `audio_percent`, `audio_updated_at`) в `applyRemoteLibraryCardWithConflictRulesTracked` (в т.ч. для `pending` и равного `changes_count`), защита `remoteHasNoProgressOverLocal` от зануления прогресса/CFI при продвижении `to_read → reading` из `UserLibrary(OPENED)` или аудиокарточек, и продвижение `to_read → reading` в `applyRemoteProgressV3` при ненулевом прогрессе.
  - `SyncOrchestrator`: добавлено однократное обновление полной сверки по ключу `sync_reconcile_version` (`"2"`), чтобы устройства с закэшированным `rest_max_changes_count` автоматически пересобрали полку «Ещё читаю» при следующей синхронизации. Добавлены контрактные и регрессионные тесты (`scenario18`–`scenario20` в `SyncMockWebServerContractTest`, `audioCardMappingAndReconcileSchemaUpgradeRulesHold` в `AuditRegressionTest`).
- **Обновление руководства пользователя (`docs/guides/user_guide.md`, `tools/build_user_guide.py`, встроенный `user_guide.epub` и PDF)**:
  - Переписано простым и понятным языком без технического блока и терминологии разработки; актуализирована структура `v2.1.0` (4 вкладки, 10 разделов «Мои книги», 9 пунктов «Меню» со «Статистикой чтения», офлайн-обложки, серии, двойные текстово-аудио книги в «Ещё читаю», обновлённые схемы в EPUB и PDF).

## [v2.0.14] - 2026-12-09

**ПРЕ-РЕЛИЗ (PRE-RELEASE, `versionCode 77`):** Приведение структуры разделов к официальному приложению «Яндекс Книги», полноценная поддержка серий книг, исправление ложного `isUserBook` / скрытых книг / потери прогресса при `pending` и ускоренное двухфазное открытие EPUB с поколенческой отменой по логам `#RPT-66CD`, `#RPT-0626`, `#RPT-C864`.

### Added
- **Единая структура «Яндекс Книг» и центр разделов «Мои книги» (`activity_main.xml`, `MainActivity`, `DatabaseHelper` v12)**:
  - Верхние 5 вкладок приведены к официальной логике: **`Читаю`**, **`Все`** (все текстовые книги + быстрая строка фильтров `Все / Ненач. / Читаю / Законч.`), **`Мои книги`**, **`Каталог`** и **`Поиск`**.
  - Экран **`Мои книги`** объединяет разделы: `Ещё читаю`, `Все книги`, `Законченные`, `На устройстве (офлайн)`, `Серии книг`, `Мои полки` (создание/удаление своих полок и добавление/удаление книг), `Слежу за полками` и `Мои файлы`.
  - В `YandexBooksApiClient` добавлены живые методы работы с полками и авторами (`/profile/bookshelves`, `/users/{login}/bookshelves/following`, `POST/DELETE /bookshelves`, `/bookshelves/{uuid}/posts`, `/bookshelves/{uuid}/followers`, `/authors/{uuid}/books?role=author`).
- **Полноценная поддержка серий книг (`Book`, `DatabaseHelper`, `YandexBooksApiClient`, `MainActivity`, `ReaderActivity`)**:
  - Из карточек библиотеки, `/books/{uuid}`, `/series/{uuid}`, `/series/{uuid}/parts` и `/users/{login}/series/following` извлекаются и кэшируются в `series_cache` серия, порядок томов и авторы.
  - В диалоге «О книге» добавлены кнопки **`Все книги →`** и **`Вся серия →`** + кнопка **`На полку...`**; экран серии отображает все тома строго по порядку с живыми статусами (`Закончена 100%`, `Читаю %`, `В библиотеке`, `Не читалась`, `В памяти`), подпиской на серию и пакетным скачиванием.
  - В `ReaderActivity` при достижении 100% книги из серии предлагается в 1 нажатие открыть следующий том серии.

### Fixed
- **Устранение ложного флага личных файлов, скрытых книг и обрывов синхронизации (`#RPT-66CD`, `#RPT-C864`)**:
  - В `YandexBooksApiClient.parseBookFromCard` и `parseUserUploadedBooksJson` удалена проверка `bObj.is_uploaded` / `bObj.uploaded` (сервер Яндекса ставит её даже обычным издательским книгам ЭКСМО), а в миграции SQLite `v11 → v12` и `DatabaseHelper.reconcileUserUploadedBooks` добавлено автоисцеление ошибочных записей без удаления каталожных книг.
  - `fetchUserUploadedBooks` всегда объединяет `/profile/uploads` и `/profile/books`; `hidden_books` автоматически снимает скрытие при более свежей облачной метке (`cloudTimestamp > removed_at`) и очищается для удалённых с сервера книг; в `extractProgress` добавлен учёт `added_at`, максимума timestamp и положительного `reading_progress` для `state = "pending"`; снят потолок 250 книг (`pass <= LIBRARY_MAX_PAGES`) в `findLibraryCardObjectForBookSync`; `ensureBookOnReadingShelf` использует `pending_shelf_moves`; в `DiagLogger` добавлена статистика синхронизации и снято подавление не-ошибочных переходов.
- **Ускорение открытия книг (без 8-сек блокировки сносками) и безопасная отмена (`#RPT-0626`)**:
  - `EpubParser.extractFootnotes` получил однопроходный O(N)-индекс якорей `buildAnchorOffsetMap` и статический `FOOTNOTE_BLOCK_START_PATTERN`.
  - В `CacheManager` добавлена двухфазная подготовка (Фаза 1 `includeHeavyExtras = false` — мгновенный вход после разбора глав; Фаза 2 `scheduleBackgroundExtrasExtraction` — фоновое извлечение сносок и шрифтов с уведомлением открытого `ReaderActivity`), по-книжная блокировка `getBookLock`, счётчик поколений `prepGenerations`, проброс `cancelFlag` в `saveParsedBookChapters` / `extractEpubFonts` и снятие блокирующей проверки `!isFormattedCacheCurrent` в `ensureBookReady`.

## [v2.0.13] - 2026-12-07

**ПРЕ-РЕЛИЗ (PRE-RELEASE, `versionCode 76`):** Исправление возврата книг обратно на полку «Читаю» после переноса в «В планах» (при ненулевом прогрессе) и автоматическое обновление счётчика «Меню → Мои файлы (N)» при старте и синхронизации.

### Fixed
- **Сохранение переноса в «В планах», возврат из «Прочитано» и межустройственная сверка удалений (`DatabaseHelper`, `YandexBooksApiClient`, `MainActivity`)**:
  - В `DatabaseHelper.saveOrUpdateBookInternal` добавлена явная ветка `else if ("to_read".equals(book.getShelfType()))` и флаг `cloudExplicitNonDoneNewer`: облачный перенос в `to_read` или возврат из `done` в `reading` больше не перетираются локальным прогрессом (`effectivePercent > 0%` или `>= 99%`) при синхронизации на том же или втором устройстве.
  - В `DatabaseHelper.reconcileCloudCatalogBooks` и `MainActivity.loadBooksWithCallback` (при подтверждённом полном обходе страниц `isCompleteSnapshot` в `YandexBooksApiClient.getAllUserBooks`) каталожные книги, убранные пользователем на другом устройстве, очищаются из SQLite и кэша устройства (не затрагивая книги в офлайн-очередях `sync_queue`, `pending_shelf_moves`, несинхронизированного прогресса и `needs_cloud_reset`).
  - В `YandexBooksApiClient.extractProgress` при `isPlannedShelfState(state)` (`pending`, `want_to_read`, `to_read`) выбирается максимальная временная метка из `positionObjects`, `lcObj` и `card`, вместо остановки на старой позиции чтения.
  - В `DatabaseHelper` добавлена офлайн-очередь переносов между полками (`pending_shelf_moves`: `enqueuePendingShelfMove`, `getPendingShelfMoves`, `clearPendingShelfMoveIfMatches`), выгружаемая в `SyncManager.flushOfflineQueue`; `YandexBooksApiClient.updateBookShelfState` выполняет автоматический повтор `PUT` через 1.5 с при сетевом `IOException` и логирует ответ сервера.
- **Живой счётчик «Меню → Мои файлы (N)» и реальное удаление из `/profile/uploads` (`MainActivity`, `DatabaseHelper`, `YandexBooksApiClient`)**:
  - После успешного обновления полок в `MainActivity.loadBooksWithCallback` и при открытии `loadUserUploadedBooks` выполняется `dbHelper.reconcileUserUploadedBooks`, который сохраняет свежие загрузки, очищает `hidden_books` при повторной загрузке ранее скрытого EPUB и удаляет локальные записи и `pending_shelf_moves`, убранные с сервера `/profile/uploads` на другом устройстве (только при подтверждённом ответе хотя бы одного эндпоинта `anyEndpointWorked`).
  - В `YandexBooksApiClient.parseUserUploadedBooksJson` добавлена фильтрация записей истории загрузок `/profile/uploads` со значением `"book": null` (или статусом `failed`/`error`/`deleted`), исключающая появление пустых карточек «Без названия» после удаления книги; `findUploadUuidForBookSync` определяет фактический `upload_uuid` для `DELETE /profile/uploads/{uploadUuid}` с последующей дочисткой `deleteCompanionLibraryCardBestEffort` (`/profile/library_cards/{id}`).

## [v2.0.12] - 2026-12-04

**ПРЕ-РЕЛИЗ (PRE-RELEASE, `versionCode 75`):** Устранение первопричины зависания при открытии книг из «Мои файлы» и долгого разбора EPUB на Android 4.4.4 Dalvik по диагностическому логу `#RPT-C864` (ускорение парсера в 5–10×, общая на процесс синхронизация `CacheManager`, атомарная запись `book.epub` и живой индикатор этапов подготовки).

### Fixed
- **Ускорение разбора EPUB в 5–10× на Android 4.4.4 Dalvik (`#RPT-C864`) (`EpubFormatting`, `EpubParser`)**:
  - Устранена первопричина 34–245-секундного разбора 32–33-главных книг на Dalvik API 19: в `EpubFormatting.isPopupFootnoteContainer` 23 последовательных вызова `hasClassToken` (`String.split("\\s+")` на каждом теге `<p>`/`<div>`) заменены на проверку по `HashSet` (`POPUP_FOOTNOTE_CLASSES` / `SAME_CHAPTER_EXTRA_FOOTNOTE_CLASSES`) с однократным безрегулярным разбиением классов `splitLowerTokens`.
  - В `EpubFormatting.tokenizeHtmlToRichLines` и `extractAttr` 4–6 ICU-регулярок на каждый HTML-тег заменены на однопроходный символьный парсер `parseTagAttributes` / `extractAttr` без regex; в `CssSheet.resolveElement` добавлен быстрый путь с `EMPTY_CSS_PROPS`.
  - В `EpubParser.normalizeInlineFootnoteLinks` регулярка `INLINE_FN_LINK_PATTERN` с опциональным префиксом (вызывавшая посимвольный бэктрекинг на всех главах с `&#160;`) заменена на линейный сканер `<a ` с проверкой наличия `#` и `<a`; в `extractRichHtmlText` убраны тяжёлые регулярки `BODY_TAG_PATTERN` и `EMPTY_P_TAG_PATTERN`, а `decodeAndCleanTextChunk` получил быстрый проход без лишних аллокаций.
  - Флаг кооперативной отмены `cancelFlag` проброшен внутрь `tokenizeHtmlToRichLines`, `splitSingleFileByHeadings`, `resolveNodeOffsets`, внутреннего цикла `extractFootnotes` и `parseFb2Stream`.
- **Исправлено открытие личных книг из «Мои файлы» с первого раза и гонка «EPUB file missing or empty» (`CacheManager`, `MainActivity`, `YandexBooksApiClient`)**:
  - Пулы `bookPrepExecutor` / `backgroundMaintExecutor` и карты `inFlightPrep` / `prepCancelFlags` / `bookDeleteEpochs` / `bgUpgradeInFlight` в `CacheManager` сделаны общими на процесс (`static final`), что устранило рассинхрон и гонки удаления/парсинга между `MainActivity`, `ReaderActivity` и пересозданием окна при масштабировании интерфейса (`130%`).
  - В `MainActivity.openBook` и `showBookDetailsDialog` проверка готовности личного файла переведена с `isBookDownloaded` на `isBookReadyForInstantOpen` (книга переносится в «Читаю» только после реального извлечения глав), добавлена защита от наложения диалогов при двойном нажатии на E-Ink (`activeBookLoadingDialog` / `activeBookLoadingUuid`) и живое обновление этапа в диалоге (`PrepStageListener`: «Скачивание файла книги…» → «Разбор глав и оглавления…»).
  - В `YandexBooksApiClient.attemptDownloadBookEpub` основной маршрут `/books/{uuid}/content/v4` для личных файлов переведён на `downloadHttpClient` (`25 с` вместо `10 с`), а в `saveResponseBodyToFile` замена `book.epub` выполняется атомарным `tempFile.renameTo(destFile)` без промежуточного удаления файла; ошибки в коллбэках `notifyInFlightReady`/`notifyInFlightError` теперь пишутся в `DiagLogger`.

## [v2.0.11] - 2026-12-04

**ПРЕ-РЕЛИЗ (PRE-RELEASE, `versionCode 74`):** Мгновенное открытие скачанных книг без блокирующего переразбора, быстрый линейный парсер сносок (без regex-бэктрекинга на Dalvik), реальная кооперативная отмена подготовки книг, перенос «Мои файлы» с верхней панели в «Меню» (5 широких вкладок сверху), жёсткий лимит ожидания при загрузке личных файлов, удаление личных загрузок через `/profile/uploads` и полная очистка памяти и SQLite при удалении книг с устройства.

### Changed
- **5 широких вкладок на главном экране (`activity_main.xml`, `MainActivity`)**:
  - Вкладка «Файлы» убрана с верхней панели (остались 5 просторных вкладок: `Читаю`, `В планах`, `Прочит.`, `Каталог`, `Поиск`), а облачный раздел «Мои файлы (N)» (`user_books`) сохранён в пункте **«Меню → Мои файлы»**.
- **Неблокирующее фоновое обновление кэша (`CacheManager`, `ReaderActivity`)**:
  - `CacheManager.isBookReadyForInstantOpen` и `ensureBookReady` открывают уже скачанные книги с валидными главами мгновенно (даже если кэш был создан в прошлой версии `format_v205.flag`), а обновление до `format_v210.flag` (очистка хвостов сносок) выполняется тихо на выделенном фоновом исполнителе `backgroundMaintExecutor` (`reparseInBackgroundIfStale`), не задерживая открытие книги.
  - `CacheManager.isBookDownloaded` больше не открывает файлы с диска в UI-потоке списка книг, а `isChapterCacheValid` использует быструю 5-точечную выборку и для старого кэша.

### Fixed
- **Устранено долгое открытие книг, зависание после «Отмены» и голодание пула потоков (`CacheManager`, `EpubParser`, `EpubFormatting`)**:
  - В `EpubFormatting.collectSameChapterFootnoteTargetIds` тяжёлая регулярка `SAME_CH_FN_LINK_PATTERN` и повторный `findAnchorOffset` в цикле заменены на однопроходный линейный сканер `<a ` и индекс якорей `buildAnchorOffsetMap` (`O(N)` без бэктрекинга), а в `startsWithFootnoteAnchorId` добавлен быстрый предварительный фильтр `hasIdOrNameAttrInWindow`.
  - В `EpubParser.parseEpubFull` и `extractFootnotes` добавлен флаг кооперативной отмены `AtomicBoolean cancelFlag`; `CacheManager.cancelBookPrep` теперь немедленно останавливает разбор книги, пул `bookPrepExecutor` увеличен до 4 потоков, а фоновый экспорт `exportToPublicBooksDir` вынесен в `backgroundMaintExecutor`.
- **Устранено зависание при открытии и невозможность удаления личных файлов (`YandexBooksApiClient`, `MainActivity`)**:
  - В `YandexBooksApiClient.downloadBookEpub` введены общий дедлайн ожидания (`deadlineMs`, 28 с для личных файлов) и быстрый `fastFallbackHttpClient` (`8s / 10s`), исключающие минутное зависание на каскаде резервных эндпоинтов; личный файл больше не переносится в «Читаю» до фактического скачивания (`promoteToReadingOnReady`).
  - В `YandexBooksApiClient.removeBookFromLibrary` добавлено удаление личных файлов через `DELETE /profile/uploads/{uuid}` и `DELETE /uploads/{uuid}` (`deleteUserUploadedBook`).
- **Усилен механизм удаления книг из памяти устройства (`CacheManager`, `DatabaseHelper`, `MainActivity`)**:
  - В `DatabaseHelper` добавлен `clearBookDownloadedState(uuid)` (сброс `books.is_downloaded = 0` и очистка строк в таблице `chapters`).
  - `CacheManager.deleteBookCache` теперь инкрементирует `bookDeleteEpochs` (защита от обратной записи файла фоновым потоком/экспортом), отменяет активные задачи, удаляет внутреннюю папку кэша, все копии `*_uuid8.epub` / `.tmp` в `/sdcard/Books/YandexBooks/`, уведомляет системный `MediaScannerConnection` Onyx, чистит `imageDimCache`/`imageCache` и вызывает `clearBookDownloadedState`; `MainActivity` проверяет фактическое удаление файла перед уведомлением пользователя.

## [v2.0.10] - 2026-12-03

**ПРЕ-РЕЛИЗ (PRE-RELEASE, `versionCode 73`):** Устранение бесконечного зависания при открытии личных файлов из «Файлы» и «Читаю» (`#RPT-BC68`), поддержка личных книг FB2 / FB2.ZIP и полное удаление текстов сносок (включая висячие заголовки «Примечания» / «Сноски») из конца глав EPUB с сохранением всплывающих сносок.

### Added
- **Нативный разбор личных файлов FB2 и FB2.ZIP (`EpubParser`)**:
  - Добавлены проверки `hasZipSignature`, `looksLikeFb2File`, `isSupportedBookFile` и потоковый парсер `parseFb2Stream` (автоопределение UTF-8 / `windows-1251`, разбор глав, оглавления и `<body name="notes">` во всплывающие сноски) для загруженных пользователем файлов `.fb2` и `.fb2.zip`.
- **Сторожевой таймер и отмена подготовки книги (`CacheManager`, `ReaderActivity`, `MainActivity`)**:
  - Добавлены `CacheManager.isBookReadyForInstantOpen`, `CacheManager.cancelBookPrep`, дедупликация повторного разбора `reparseAndSaveBook` через `inFlightPrep`, диагностическое логирование этапов загрузки/парсинга в `DiagLogger` и 60-секундный watchdog (`pendingReparseWatchdog`) в `ReaderActivity` с отменой при нажатии «Назад» и `onDestroy`.
- **Тест `80` и расширение `DeviceRuntimeHarness` (`tools/verify_core_logic.py`, `tools/emulator/DeviceRuntimeHarness.java`)**:
  - Добавлены проверки полного удаления текстов сносок в конце глав (с защитой от скрытия основного текста по обратным ссылкам `↑`), разбора FB2 / FB2.ZIP, фильтрации заголовков `isYandexOrBookmateHost`, скорости `findAnchorOffset` на больших HTML и обновления кэша `format_v210.flag`.

### Fixed
- **Устранено бесконечное зависание при открытии личных файлов (`#RPT-BC68`) (`YandexBooksApiClient`, `CacheManager`, `MainActivity`, `ReaderActivity`, `EpubParser`)**:
  - В `YandexBooksApiClient` добавлен фильтр `isYandexOrBookmateHost` / `buildBookDownloadRequestBuilder`, исключающий отправку `Authorization: OAuth` и `Auth-Token` на сторонние S3/CDN-ссылки.
  - Для личных файлов (`isUserBook = true`) отключён запуск каталожного `addBookToLibrary` и фоновой синхронизации полки `updateBookShelfState` без `libraryCardId`; добавлены резервные маршруты `/uploads/{uuid}/file`, `/uploads/{uuid}/content`, `/books/{uuid}/file`, `/books/{uuid}/download`, лимит редиректов (`< 3`) и валидация сигнатуры файла перед записью `book.epub`.
  - Для обычных книг при 401/403/404/422 тяжёлый неотменяемый 16-страничный перебор `findLibraryCardObjectForBookSync` заменён на быстрый тегированный `POST /profile/library_cards`, отменяемый сразу при нажатии «Отмена».
  - В `EpubParser.findAnchorOffset` добавлена быстрая проверка наличия якоря без regex и ограничение backtracking-регулярки для больших HTML (> 300 КБ), а в `extractFootnotes` — кэш резолва, лимит 800 сносок и таймаут 8 секунд, что устранило подвисание парсера на Android 4.4.4 Dalvik.
- **Убраны тексты сносок из конца глав EPUB (`EpubFormatting`, `CacheManager`)**:
  - В `EpubFormatting` добавлен `collectSameChapterFootnoteTargetIds`: перед нормализацией ссылок собираются локальные `#id` сносок, на которые ссылаются маркеры `[1]..[N]` внутри главы и чьё определение расположено ниже ссылки (защита от ложного скрытия абзацев по обратным ссылкам `↑`).
  - Блоки определений сносок (`p`, `li`, `dd`, `div`, `section`, `aside`, `article`, `blockquote` с собственным `id` или вложенным стартовым якорем `<a id/name>` / `<span id>` / `<sup id>`, а также классы `.footnote`, `.endnote`, `.notes`, `role="doc-footnote"`) полностью скрываются из основного потока главы, а `trimTrailingFootnoteSectionArtifacts` убирает висячий заголовок «Примечания» / «Сноски» и пустые разделители в конце главы.
  - Флаг формата кэша повышен с `format_v205.flag` до `format_v210.flag` для автоматического однократного переразбора ранее сохранённых книг; в `normalizeFootnoteBareToken` добавлено декодирование `&nbsp;` / числовых сущностей, в `startsWithFootnoteAnchorId` поддержан префикс до якоря (`1. <a id="fn1">`) и многоабзацные сноски в хвосте главы.
- **Устранение фонового DNS-спама и перезаписи лога при чтении офлайн (`#RPT-3BC4`) (`ReaderActivity`, `MainActivity`, `SyncManager`, `DiagLogger`)**:
  - В `ReaderActivity.saveProgress`, `markBookCompletedAtEnd`, `onPause`, `onBackPressed`, `btnReaderBack`, `MainActivity.checkAuthAndLoad` и `SyncManager` добавлена проверка `ConnectivityManager`: без интернета позиция сразу ложится в офлайн-очередь без холостых запросов к GraphQL/REST.
  - В `DiagLogger` добавлены дедупликация подряд идущих однотипных предупреждений и сохранение хвоста ошибок в `diag_tail.txt`, чтобы отчёт об ошибке не терял историю при перезапуске.

## [v2.0.9] - 2026-12-03

**ПРЕ-РЕЛИЗ (PRE-RELEASE, `versionCode 72`):** Устранение вылета `OutOfMemoryError` на устройствах с 48 МБ Heap (`#RPT-D465`), плотный межстрочный интервал от `0.75x`, универсальный цикл очистки экрана E-Ink в светлой и тёмной теме, отображение читаемых личных файлов в «Читаю» и «Файлы», доработка каталога (фильтрация аудиокниг, состояние загрузки, подсветка и автопрокрутка выбранной категории), устранение дублирующихся popup-сносок в конце глав EPUB и исправление работы клавиатуры/кнопки «Назад» в форме обратной связи.

### Added
- **Плотный межстрочный интервал от `0.75x` (`TypographyConfig`, `ReaderActivity`, `ReaderCanvasView`, `TextPaginator`)**:
  - Снижен минимальный порог `lineSpacingMultiplier` с `0.90f` до `0.75f`, а цикл переключения в `ReaderActivity.cycleLineSpacing` расширен до 8 шагов: `0.75x` → `0.85x` → `0.95x` → `1.00x` → `1.15x` → `1.25x` → `1.50x` → `1.75x`.
  - В `ReaderCanvasView` вертикальные отступы хитбоксов выделения слов и ссылок масштабируются пропорционально реальному межстрочному зазору, предотвращая перекрытие соседних строк при плотной вёрстке.
- **Универсальный E-Ink диалог выбора категории каталога (`MainActivity.showCatalogCategoryPickerDialog`)**:
  - Стандартный системный список заменён на высококонтрастный E-Ink диалог с инвертированной чёрно-белой подсветкой текущей категории (`Color.BLACK` / `Color.WHITE`), автоматической прокруткой прямо к активной строке при открытии и листанием боковыми аппаратными кнопками.
- **Тест `79` и расширение `DeviceRuntimeHarness` (`tools/verify_core_logic.py`, `tools/emulator/DeviceRuntimeHarness.java`)**:
  - Добавлена автоматическая проверка всех 9 исправлений `v2.0.9`, включая потоковый разбор `streamLibraryPageInto`, фильтрацию аудиокниг `isNonTextOrAudioBookCard`, скрытие `.footnotes`/`display: none` в `EpubFormatting` и плотный интервал `0.75x`.

### Fixed
- **Устранён сбой `OutOfMemoryError` на больших библиотеках с 48 МБ Heap (`#RPT-D465`) (`YandexBooksApiClient`, `AndroidManifest.xml`)**:
  - В `YandexBooksApiClient.loadLibraryPage` внедрён потоковый парсер `streamLibraryPageInto` на базе `android.util.JsonReader` (API 11+) с пропуском тяжёлых неиспользуемых полей JSON, уменьшен размер страницы (`per_page=25` вместо `100`), увеличен лимит пагинации (`page < 200`, до 5000 книг), ограничена длина кэшируемой аннотации (`<= 800` символов), добавлен `android:largeHeap="true"` и перехват `Throwable` с возвратом уже загруженных книг.
- **Работающая частота обновления экрана E-Ink в светлой и тёмной теме (`ReaderCanvasView`, `ReaderActivity`)**:
  - Добавлен метод `ReaderCanvasView.triggerEinkFlashRefresh` (краткий 95-мс инверсный кадр `Color.BLACK`/`Color.WHITE` + чистая перерисовка страницы + аппаратный `EpdController.applyGCOnce` / `requestFullRefresh`), вызываемый по счётчику реальных перелистываний (`pageTurnCounter >= refreshInterval`) и по кнопке/долгому нажатию ручного сброса.
- **Личные файлы (`user_books`) снова видны в «Читаю» (`Book`, `DatabaseHelper`, `YandexBooksApiClient`, `MainActivity`)**:
  - В таблицу `books` добавлена колонка `is_user_book` с автоматической миграцией и бэкфиллом; вкладка «Файлы» (`getBooksByShelf("user_books")`) отбирает записи по `is_user_book = 1 OR shelf_type = 'user_books'`, благодаря чему открытые или читаемые личные файлы отображаются одновременно и в «Читаю», и в «Файлы».
- **Корректное состояние загрузки в «Каталоге» (`MainActivity`)**:
  - Добавлен флаг `isCatalogLoading`, устанавливаемый до `updateEmptyState()`: во время загрузки новой категории по центру показывается *«Загрузка каталога... Пожалуйста, подождите...»*, а кнопка *«Обновить каталог»* скрыта (`View.GONE`).
- **Фильтрация аудиокниг и надёжная синхронизация каталога с библиотекой (`YandexBooksApiClient`)**:
  - В `parseBookFromCard` (метод `isNonTextOrAudioBookCard`) и `searchBooks` исключены аудиокниги, подкасты, комиксы и нетекстовые карточки (`can_be_read: false`), а `streamLibraryPageInto` / `loadLibraryPage` отслеживают сырые идентификаторы карточек (`freshRawCards`), чтобы пагинация не обрывалась на страницах, состоящих целиком из аудиокниг, при отсутствии `meta.total`.
  - В `parseBookFromCard` добавлена поддержка статусов `wishlist`/`in_library`/`saved`, а в `updateBookShelfState` — резервный минимальный `POST /profile/library_cards` с `{"book_uuid":...}`.
- **Устранение дублирующихся ссылок/сносок в конце глав EPUB (`EpubFormatting`, `EpubParser`)**:
  - Реализована поддержка CSS `display: none`, атрибута `hidden`, скрытие служебных popup-блоков `.footnotes` / `.footnote-content` / `aside[epub:type=footnote]` в конце глав (с фолбэком для отдельных глав-приложений `notes.xhtml`), а также очистка `stripBrokenTocFootnoteStubs` от голых ссылок-заглушек `1, 2, 3...` внутри синтетического `<div class="toc">`.
- **Клавиатура и кнопка «Назад» в окне «Сообщить об ошибке» (`AboutSupportDialogs`)**:
  - Окно отчёта переведено в режим `SOFT_INPUT_ADJUST_RESIZE` с динамической подгонкой высоты под видимую область экрана (`OnGlobalLayoutListener`), чтобы кнопки «Отмена» и «Отправить» всегда оставались над клавиатурой; добавлена кнопка «Скрыть клав.», обработка `IME_ACTION_DONE`, а нажатие «Назад» при фокусе/открытой клавиатуре сначала скрывает клавиатуру, не закрывая диалог.

## [v2.0.8] - 2026-11-28

**ПРЕ-РЕЛИЗ (PRE-RELEASE / RELEASE CANDIDATE, `versionCode 71`):** Новая иконка приложения в стиле нео-супрематизма, исправление старта сброшенной книги строго с начала, быстрый доступ к «Полный экран», частота полного обновления E-Ink, встроенный шрифт `Merriweather`, «Бионический текст», точная двусторонняя CFI-синхронизация с `ReaderV2`, встроенное EPUB-руководство, раздел «О программе» с анонимной диагностикой, канал обновлений `pre-release` и комплексная доводка интерфейса по итогам живой проверки на Onyx Boox Darwin 5 и Xiaomi Pad 6.

### Added
- **Скриншоты реальных устройств и 78 автотестов (`docs/screenshots/{reader,tablet}/`, `tools/verify_core_logic.py`)**:
  - Подготовлены комплекты иллюстраций интерфейса с физических устройств **Onyx Boox Darwin 5** (`758×1024`, E-Ink) и **Xiaomi Pad 6** (`1800×2880` / `2880×1800`, Android 14).
  - В `tools/verify_core_logic.py` добавлен `Тест 78` (покрывает исправления выбора шрифтов, обогащения локального прогресса в каталоге, скрытия IME и валидации заголовков шрифтов).
- **Встроенный шрифт `Merriweather` (SIL OFL v1.1) и режим «Бионический текст» (`FontHelper`, `TextPaginator`, `ReaderCanvasView`, `AppSettings`, `activity_reader.xml`, `ReaderActivity`, `DatabaseHelper`)**:
  - В каталог встроенных шрифтов добавлено статическое семейство [`Merriweather`](app/src/main/assets/fonts/merriweather.ttf) (`Regular`, `Bold`, `Italic`, `BoldItalic` с полной кириллицей) и загрузка нативных начертаний через `FontHelper.getBuiltinVariantTypeface` на Android 4.2–14+.
  - Во вкладку «Формат» добавлена настройка `row_toggle_bionic_reading` («Бионический текст» / `KEY_BIONIC_READING` с сохранением в бэкапе `backup_meta.json`): [`TextPaginator`](app/src/main/java/com/onyx/yandexbooks/core/typography/TextPaginator.java) выделяет начало каждого слова (`computeBionicFixationLength`) поверх выбранного шрифта с точным измерением глифов, сохранением перелистывания, переносов `TeXHyphenator`, ссылок и цитат.
- **Настройка частоты полного обновления экрана E-Ink (`AppSettings`, `activity_reader.xml`, `ReaderActivity`, `DatabaseHelper`)**:
  - Во вкладку «Вид» панели «Формат» добавлена настройка `row_toggle_epd_refresh` («Обновление экрана» / `btn_toggle_epd_refresh`) с циклическим выбором интервала сброса артефактов E-Ink: `Каждую 1 стр.` → `Каждые 3 стр.` → `Каждые 5 стр.` → `Каждые 8 стр.` (по умолчанию) → `Каждые 12 стр.` → `Каждые 20 стр.` → `Откл`.
  - Значение `epd_full_refresh_interval` сохраняется в [`AppSettings`](app/src/main/java/com/onyx/yandexbooks/core/storage/AppSettings.java), применяется при каждом старте/листании в `ReaderActivity` и включается в резервное копирование `backup_meta.json`.
- **Раздел «О программе / Сообщить об ошибке», встроенное EPUB-руководство и анонимная диагностика (`AboutSupportDialogs`, `ReaderActivity`, `MainActivity`, `core/diag/`, `tools/cloud_relay/`, `tools/build_user_guide.py`, `SUPPORT.md`, `.github/FUNDING.yml`)**:
  - В главное меню добавлен пункт `О программе / Сообщить об ошибке`, а в `createMenuButton` разрешён перенос длинных пунктов до 2 строк с `minHeight` (без обрезки при `uiScale` до `200%`).
  - Реализован E-Ink диалог «О программе» со встроенным **EPUB-руководством** (`assets/user_guide.epub` открывается прямо в [`ReaderActivity`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) в изолированном режиме `local_only_book` с крупным шрифтом, оглавлением и аппаратными кнопками без отправки на полки и в облако; макетная PDF-версия [`YandexBooksLite_UserGuide_v2.0.8.pdf`](docs/guides/YandexBooksLite_UserGuide_v2.0.8.pdf) сохранена на GitHub), блоком «QR слева + 3 полнотекстовые кнопки справа» («Поделиться с друзьями», «Отзывы и GitHub», «Угостить автора кофе» с `supportUrl` из [`version.json`](version.json)) и кнопкой перехода в форму отчёта.
  - Актуализировано описание приложения [`docs/guides/user_guide.md`](docs/guides/user_guide.md) (10 пунктов меню, раздел «О программе / Сообщить об ошибке», канал `pre-release`, двусторонняя синхронизация `ReaderV2` CFI, автоочистка старых APK) и добавлен генератор `tools/build_user_guide.py` для одновременной сборки EPUB и PDF.
  - Добавлен пакет [`core/diag/`](app/src/main/java/com/onyx/yandexbooks/core/diag/DiagLogger.java) (`DiagLogger` на 180 событий, `DiagSanitizer` с вырезанием токенов/логинов/почты/IP/MAC/путей, `CrashHandler` с записью `last_crash.txt` при сбоях, `BugReportPayload` и `BugReportClient` с отправкой через `reportUrl` и сохранением в `/sdcard/Books/YandexBooks/bug_report_<ID>.txt` без интернета), автоматическое окно «Ошибка в прошлом запуске» при старте, серверный ретранслятор для Yandex Cloud Functions [`tools/cloud_relay/index.py`](tools/cloud_relay/index.py) с rate-limit по солёному хэшу IP, документация [`SUPPORT.md`](SUPPORT.md) и `.github/FUNDING.yml`.
- **Новая иконка приложения в стиле нео-супрематизма (`mipmap-*`, `mipmap-anydpi-v26`, `drawable/ic_launcher_*.xml`, `AndroidManifest.xml`, `docs/app_icon.png`, `build_apk.sh`)**:
  - Заменены устаревшие растровые иконки `drawable-*/ic_launcher.png` на прозрачные legacy PNG (`mipmap-mdpi`..`mipmap-xxxhdpi`, `ic_launcher.png` и `ic_launcher_round.png`) для E-Ink экранов и Android 4.2.2–7.1, а также векторную Adaptive Icon (`mipmap-anydpi-v26/ic_launcher*.xml`, `drawable/ic_launcher_background.xml`, `drawable/ic_launcher_foreground.xml`) для Android 8.0–14+ (слой `<monochrome>` API 33+ не подключался, так как `compileSdk 30 < 33`).
  - Обновлён `docs/app_icon.png` (используется в `README.md`, обложке встроенного EPUB-руководства и шапке PDF-версии), а в [`build_apk.sh`](build_apk.sh) упаковка ресурсов переведена на `aapt2` с `--no-version-vectors` при сохранении `javac -bootclasspath android-19`.
- **Выбор канала обновлений (`release` / `pre-release`) в настройках (`AppSettings`, `AppUpdateManager`, `MainActivity`, `DatabaseHelper`)**:
  - В меню «Внешний вид и интерфейс ПО» добавлен переключатель `Получать тестовые версии (pre-release)` (`KEY_INCLUDE_PRERELEASES = "include_prerelease_updates"`, **выключен по умолчанию**, сохраняется в `backup_meta.json`).
  - Когда опция выключена, автопроверка и ручная проверка OTA-обновлений (`AppUpdateManager.fetchLatestRelease` / `selectLatestReleaseFromList`) выбирают исключительно стабильные `release` версии, игнорируя `pre-release` / `-beta` / `-alpha` / `-rc`. При включении опции отображаются и устанавливаются также тестовые сборки (с пометкой `[ТЕСТ]`).

### Fixed
- **Полировка UI и безопасности импорта шрифтов по результатам живого тестирования (`ReaderActivity`, `MainActivity`, `FontHelper`)**:
  - В [`ReaderActivity`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) окно **«Выбор шрифта для чтения»** переведено на двухстрочную вёрстку карточки (название на первой строке, перенесённое описание `maxLines=2` на второй) с рекурсивной инверсией цвета в `updateFontDialogVisuals`, что устранило обрезку названий и описаний при масштабе ОС >100%.
  - В [`MainActivity`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) добавлены скрытие экранной клавиатуры `hideSearchKeyboard()` при переключении со вкладки «Поиск», метод `enrichBooksWithLocalState` для показа локального процента и статуса `• В памяти` внутри вкладок «Каталог» и «Поиск», а подпись кнопки масштаба ОС уточнена на `(изменить)`.
  - В [`FontHelper.hasValidFontMagicHeader`](app/src/main/java/com/onyx/yandexbooks/core/typography/FontHelper.java) добавлена проверка заголовка SFNT (`0x00010000`, `OTTO`, `true`, `typ1`, `ttcf`) перед импортом пользовательского шрифта `.ttf` / `.otf`.
- **Точная двусторонняя CFI-синхронизация с официальным движком `ReaderV2` Яндекс Книг (подтверждено на реальной связке Onyx Boox Darwin 5 ↔ Xiaomi Pad 6) (`YandexBooksApiClient`, `EpubParser`, `ReaderActivity`, `DatabaseHelper`)**:
  - В [`YandexBooksApiClient.stripEpubCfiWrapper`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) исходящие пути EPUB CFI на границе отправки в облако Яндекса преобразуются из стандартного `!/4/...` в канонический формат официального `ReaderV2` (`!/2/4/...`, где `<html>`=/2, `<body>`=/4), а [`buildCanonicalCfiEndFromStart`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) больше не прибавляет слепые `+100` символов к концу диапазона (устранены ошибки `ReaderV2.JsError.ErrorDecodeCFI` и откат на начало главы в официальном приложении на Android/iOS).
  - В [`EpubParser.resolveCfiInEpub`](app/src/main/java/com/onyx/yandexbooks/core/epub/EpubParser.java) и [`YandexBooksApiClient.parseCfiPosition`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) добавлена симметричная поддержка входящего префикса `!/2/4/...` (наряду со стандартным `!/4/...`), а [`EpubParser.extractChapterDomBlocks`](app/src/main/java/com/onyx/yandexbooks/core/epub/EpubParser.java) корректно спускается во встроенные теги (`<em>`/`<span>`) в начале абзаца.
  - В [`ReaderActivity.applyCloudProgressIfNewer`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) расширена защита `cloudIsUntouchedBookStart` (исключён ложный диалог отката к `0%` на первых страницах длинной книги при `curPercent < 1.5%` или на «Главе 1» после титульной), а в диалогах подтверждения синхронизации теперь выводится реальное название главы вместо технического номера spine-файла.
  - В [`DatabaseHelper.ensureBookResetOverridesTable`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) проверка колонки `needs_cloud_reset` выполняется один раз через `PRAGMA table_info(...)` (устранён повторяющийся спам `duplicate column name` в системном логе SQLite).
- **Максимальный E-Ink контраст всего интерфейса, вкладок, «О программе» и окна «Содержание / Закладки / Цитаты» (`UiScaleHelper`, `ReaderActivity`, `MainActivity`, `AboutSupportDialogs`, `EinkNotice`, `AuthActivity`, `tab_eink_*.xml`, `colors.xml`)**:
  - Добавлен рекурсивный усилитель контраста [`UiScaleHelper.enhanceEinkContrast`](app/src/main/java/com/onyx/yandexbooks/core/ui/UiScaleHelper.java), автоматически переводящий тонкие 1px-штрихи `Roboto Regular` в плотный чёрный (`setFakeBoldText(true)`) и убирающий серые оттенки на всём UI приложения, строго не затрагивая `ReaderCanvasView` (текст самой книги остаётся под контролем настроек читателя).
  - В окне **«Содержание, закладки и цитаты»** ([`ReaderActivity.showTocDialog`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java)) текущая глава выделяется инвертированной чисто чёрной строкой (`Color.BLACK` + `Color.WHITE`), а заголовки глав, сниппеты и даты закладок, тексты цитат, пустые состояния и заметки (`Typeface.BOLD_ITALIC`) увеличены по кеглю и плотности; активные строки в выборе шрифта, зон нажатий и режима ридера также переведены на чёрно-белую инверсию.
  - Вкладки главного экрана (`Читаю / В планах / Прочитано / Мои файлы / Каталог / Поиск`) и карточки «О книге» переведены на инвертированную чёрную активную вкладку (`tab_eink_active.xml`) и контрастную чёрную рамку (`tab_eink_inactive.xml`), а в окне **«О программе»** удалены серые подложки и увеличен кегль основного текста (`13.5sp` с плотным начертанием).
- **Защита порядка полок (включая «Прочитано») и восстановление отправки прогресса/статистики в облако (`DatabaseHelper`, `YandexBooksApiClient`, `SyncManager`, `ReadingProgress`, `ReaderActivity`)**:
  - В [`DatabaseHelper.saveOrUpdateBookInternal`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) устранена повторная постановка уже синхронизированных (`localFullySynced`) и прочитанных (`done`) книг в `sync_queue`, а в `syncInitialCloudProgress` для книг без серверной метки времени вместо `System.currentTimeMillis()` записывается `0L` — нетронутые книги на полках «Читаю» и «Прочитано» больше не меняют порядок сортировки на сервере и устройстве.
  - В [`YandexBooksApiClient`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) получение `document_uuid` сначала опрашивает рабочие эндпоинты `/metadata/v4`, `/manifest` и `/books/{uuid}` (не подменяя `document_uuid` на `bookUuid`), приведён в соответствие с живым Bookmate API v5 контракт `PUT /profile/library_cards/{cardId}` (обёртка `{"lc": ...}`, статус `pending` для «В планах» вместо отклоняемого HTTP 422 `want_to_read`), в `GraphQL ProgressUpdated` передаётся чистый путь CFI без обёртки `epubcfi(...)` с корректной обработкой ответа `{"data":{"progressUpdated":null}}`, добавлен парсинг `accessed_at`, `is_uploaded` и range-CFI `/6/8!,/4/2/1:0,/4/2/1:1`, а для личных облачных цитат исправлена отправка (`{"quote":{"content","cfi","comment"}}`) и фильтрация по `book.uuid` (до внутреннего `item_uuid`).
  - В [`ReadingProgress`](app/src/main/java/com/onyx/yandexbooks/core/api/models/ReadingProgress.java), [`ReaderActivity`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) и [`SyncManager`](app/src/main/java/com/onyx/yandexbooks/core/sync/SyncManager.java) реализован учёт длительности чтения в сессии (`readingSessionId`, `readingStatsAnchorElapsedMs`, `timespentMs`) с кэшированием полученных `card_id` и `document_uuid` обратно в SQLite.
- **Стабилизация расчёта процента без скачков при чтении и смене шрифта (`ReaderActivity`)**:
  - В [`ReaderActivity.calculateCurrentGlobalPercent`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) и `calculateStablePercentForChapterPos` процент прочитанного теперь рассчитывается по инвариантному символьному смещению (`precedingChars + charOffset / totalBookLength`), а не по плавающему отношению страниц `globalPageIndex / totalBookPages`, включая 10-мс предпросмотр длинных глав (`firstScreenPage.endCharOffset`) и перетаскивание ползунка `SeekBar`.
  - Калибровка `updateCalibratedAvgCharsPerPage` выполняется только после достаточного объёма текста (`>= 4000` символов или `>= 6` страниц) в диапазоне `[350, 2200]`, исключая скачки счётчика страниц от коротких заглавных глав.
- **Открытие сброшенной книги строго с начала (`ReaderActivity`, `DatabaseHelper`, `MainActivity`)**:
  - В [`ReaderActivity.resolveInitialPositionAndOpen`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) при активном флаге ручного сброса (`resetOverrideTs > 0L && p == null`) книга гарантированно открывается на первой странице первой главы, игнорируя устаревшие `Intent`-поля и CFI прошлого прочтения.
  - В [`ReaderActivity.applyCloudProgressIfNewer`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) при активном `resetOverrideTs` блокируется прыжок в конец книги по старому облачному CFI при первом открытии (`local == null`), при `cloudPercent >= 95.0` / последней главе и в 60-секундном окне эха/рассинхрона часов после сброса (`resetOverrideTs + 60000L`, синхронизировано с `DatabaseHelper.saveOrUpdateBookInternal`).
  - В [`MainActivity.resetBookProgressAndMoveToPlans`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) дополнительно очищается поле `book.setCfi("")` в объекте книги в памяти.
- **Переключатель «Полный экран» и E-Ink навигация в панели «Формат» (`activity_reader.xml`, `ReaderActivity`)**:
  - Строка `row_toggle_fullscreen` («Полный экран») поднята на 3-ю позицию вкладки «Вид» (сразу после «Размер шрифта» и «Вид шрифта»), чтобы оставаться видимой без прокрутки даже при крупном масштабе интерфейса (`145%–180%`).
  - Для `reader_format_scroll` включена контрастная постоянная полоса прокрутки E-Ink (`scrollbarThumbVertical`, `fadeScrollbars="false"`, `scrollbarAlwaysDrawVerticalTrack="true"`) с привязкой высоты списка к целому числу строк, а панель `format_scroll_nav_bar` переработана в симметричную навигацию **«Выше» | `1 / 2 · ещё N` | «Ниже»** с векторными треугольниками (не зависящими от системных шрифтов Onyx Boox), мгновенной индикацией скрытых настроек, подсветкой доступного направления и поддержкой аппаратных кнопок листания.
  - Исправлена двусторонняя облачная синхронизация Bookmate v5 / GraphQL `ProgressUpdated` (`YandexBooksApiClient`, `ReaderActivity`, `DatabaseHelper`, `EpubParser`): `stripEpubCfiWrapper` теперь удаляет утверждения `[opfItemId]` (с которыми живой сервер Яндекс Книг молча отклонял обновления и оставлял смартфон на 1-й странице) и чинит пропущенный шаг `/1:offset`; `buildOutgoingCfiForOffset` всегда опирается на реальные DOM-блоки XHTML с нормализацией `EpubParser.normalizeForCfiMatch` и безопасным откатом к `/4/2/1:0` (устранён скачок процента до `92–98%` от несуществующего `/4/200`); `sendReadingProgress` сначала подтверждает статус карточки (`PUT`), затем записывает позицию в Reading Engine (`ProgressUpdated`); `DatabaseHelper.saveOrUpdateBookInternal` больше не затирает локальный `books.cfi`/`progress.cfi` устаревшим облачным `/6/2`, а `EpubParser.resolveCfiInEpub` корректно разбирает range-CFI `!,start,end`.
  - При переключении «Полный экран» пересчитывается высота панели `adjustFormatPanelHeight()`.
- **Двусторонняя облачная синхронизация отката с 100% и совместимость со смартфоном (`YandexBooksApiClient`, `DatabaseHelper`, `SyncManager`, `MainActivity`, `ReaderActivity`)**:
  - В [`YandexBooksApiClient`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) `fetchDocumentUuidSync` сначала запрашивает `textBook(uuid).document.uuid` через GraphQL и разбирает вложенные поля `metadata/v4`; `generateCfi` и `normalizeOutgoingCfi` формируют канонический `epubcfi(...)`; `isCardProgressAndStateMatchingResponse` проверяет не только `state`, но и фактический сброс `reading_progress >= 0.98`; при отказе сервера понизить застрявшую карточку `finished`/`100%` выполняется пересоздание `DELETE + POST + PUT` и повторная отправка `ProgressUpdated`, а провал GraphQL не маскируется пустым REST-ответом.
  - В [`DatabaseHelper.saveOrUpdateBookInternal`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) в очередь `sync_queue` (с сохранением `cfi` и `documentUuid`) теперь ставится не только прогресс больше облачного, но и откат с `100%`/`done` после сброса (`localRollbackOverCloudEnd`) и строго более свежее локальное чтение (`localStrictlyNewerRollback`), без перезаписи более свежего чтения со смартфона (`localReadAfterReset`).
  - В [`MainActivity`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) `btnSync` дожидается отправки выявленных при сверке с сервером обновлений и отложенных сбросов (`getBooksNeedingCloudReset`), а `resetBookProgressAndMoveToPlans` последовательно отправляет сброс `want_to_read` и `ProgressUpdated` без гонки потоков; в [`ReaderActivity`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) `syncCurrentPositionToCloud` честно сообщает итог подтверждения сервером.
- **Финальная предрелизная доработка качества (`TextPaginator`, `DatabaseHelper`, `ReaderActivity`, `AppUpdateManager`, `MainActivity`, модели и кэш)**:
  - В [`AppUpdateManager`](app/src/main/java/com/onyx/yandexbooks/core/update/AppUpdateManager.java) и [`MainActivity`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) добавлена автоматическая очистка устаревших установочных файлов (`yandex-books-lite*.apk*`, `yandex-books-update*.apk*`) из `/sdcard/Download`, кэшей приложения, системной БД `DownloadManager` и MTP-индекса при запуске приложения и перед новой загрузкой (с защитой чужих APK/файлов и активного файла отката), а прямые OTA-обновления теперь загружаются во временный кэш приложения, не захламляя публичную папку «Загрузки».
  - В [`ReaderActivity`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) добавлен безопасный планировщик `submitExecutorTask` (защита от `RejectedExecutionException` при закрытии или изменении размеров окна во время фоновой пагинации), а диалоги «Зоны касания экрана» и «Кастомная сетка тапов 3×3» обёрнуты в `EinkScrollView` с ограничением высоты `90%` экрана для альбомной ориентации и масштабов `180%–200%`.
  - В [`TextPaginator.StyleMeasurer.prepare`](app/src/main/java/com/onyx/yandexbooks/core/typography/TextPaginator.java) исключено повторное синтетическое утолщение и наклон при наличии явных файлов начертаний (`Merriweather-Bold`, `Merriweather-Italic`, `Merriweather-BoldItalic`), что выравнивает измерение ширины строк с реальным рендерингом.
  - В `TextPaginator.appendBionicPiece` бионическое выделение ограничено буквенными символами (`Character.isLetter`), поэтому числа, даты и номера глав больше не разбиваются жирным начертанием пополам.
  - В [`DatabaseHelper.saveOrUpdateBookInternal`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) при переносе ранее полностью синхронизированной книги на полку «В планах» на другом устройстве локальная полка обновляется корректно (`!localFullySynced`).
  - В модели [`Book`](app/src/main/java/com/onyx/yandexbooks/core/api/models/Book.java), [`Chapter`](app/src/main/java/com/onyx/yandexbooks/core/api/models/Chapter.java), [`Quote`](app/src/main/java/com/onyx/yandexbooks/core/api/models/Quote.java), [`ReadingProgress`](app/src/main/java/com/onyx/yandexbooks/core/api/models/ReadingProgress.java) и [`TypographyConfig`](app/src/main/java/com/onyx/yandexbooks/core/typography/TypographyConfig.java) добавлен `serialVersionUID = 1L`, а также устранены оставшиеся предупреждения компилятора `-Xlint:unchecked`.

## [v2.0.7] - 2026-11-21

**СТАБИЛЬНЫЙ РЕЛИЗ (исправления по реальным устройствам):** Устранены 4 проблемы, выявленные на физических E-Ink ридерах в `v2.0.6`: перекрытие экрана панелью «Формат» (с расширенной областью живого текста книги над панелью), самопроизвольный возврат сброшенных книг на 100% в «Прочитано», зависание и долгая подготовка при загрузке/отмене книги, а также потеря позиции после короткого чтения и повторного открытия книги.

### Fixed
- **Панель «Формат» не перекрывает экран, оставляет живой текст и закрывается без кнопки «Назад» (`activity_reader.xml`, `ReaderActivity`)**:
  - В [`activity_reader.xml`](app/src/main/res/layout/activity_reader.xml) верхняя панель (`reader_top_bar` + `reader_top_divider`) перенесена выше `reader_bottom_bar` по Z-порядку, чтобы нижнее меню «Формат» физически не могло наехать на шапку с кнопками `<`, «Сброс» и `X`.
  - В строку подвкладок «Формат» (`[ Вид ] [ Формат ] [ Между строк ]`) добавлена отдельная кнопка сворачивания `btn_close_format_panel` (`✕`, `Свернуть формат`).
  - При раскрытии панели «Формат» строка главы с кнопками `<<`/`>>` (`reader_chapter_row`) и ползунок страниц (`reader_seekbar_row`) временно скрываются (и возвращаются на место при сворачивании), а [`ReaderActivity.adjustFormatPanelHeight`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) гарантирует видимый зазор живого текста книги над панелью (`>= 28%` высоты экрана и не менее `110 dp`) даже на 6-дюймовых экранах и при крупном масштабе интерфейса (`145%–180%`), чтобы смена размера шрифта сразу была видна на странице.
- **Устранение самопроизвольного возврата книг на 100% в «Прочитано» (`DatabaseHelper`, `MainActivity`, `YandexBooksApiClient`, `ReaderActivity`)**:
  - В [`DatabaseHelper`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) добавлена постоянная таблица `book_reset_overrides`, которая фиксирует ручной сброс прогресса (`resetReadingProgress`) и перенос книги из «Прочитано» в «В планах» или «Читаю» (`updateBookShelf`), и снимается только при реальном прочтении до конца на устройстве или ручном выборе «Прочитано».
  - В `DatabaseHelper.saveOrUpdateBookInternal` устранено безусловное принудительное переключение в `"done"` при облачном ответе, блокируется перезапись локального чтения/планов устаревшим облачным `100%` / `"done"` (`cloudDoneBlockedByReset`, `cloudStaleFullOverLocal`).
  - В [`MainActivity.resetBookProgressAndMoveToPlans`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) при сбросе прогресса дополнительно отправляется обнуление позиции (`percent = 0.0`, начало книги) в облако Яндекса и фиксируется защита недавнего локального сохранения (`SyncManager.markBookSavedRecently`).
  - В [`YandexBooksApiClient.parseBookFromCard`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) карточки с явным статусом `want_to_read` / `reading` больше не переводятся автоматически в `"done"` из-за остаточного поля `percent >= 99.5`.
- **Быстрая и отменяемая загрузка и подготовка книг (`YandexBooksApiClient`, `CacheManager`, `MainActivity`)**:
  - В [`YandexBooksApiClient`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) добавлены отдельный HTTP-клиент загрузок с жёсткими таймаутами (`connect 15s / read 25s / write 20s`), тегирование всех запросов книги (`dl:<uuid>`) и метод `cancelBookDownloads(bookUuid)`; при сетевом таймауте пропущен лишний каскадный вызов `addBookToLibrary`, а отменённые запросы завершаются немедленно.
  - В [`MainActivity`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) диалог загрузки `showEinkLoadingDialog` принимает колбэк отмены, кнопка «Отмена» и таймаут реально прерывают загрузку OkHttp и игнорируют устаревшие колбэки.
  - В [`CacheManager`](app/src/main/java/com/onyx/yandexbooks/core/storage/CacheManager.java) добавлены дедупликация параллельных запросов на подготовку одной книги (`inFlightPrep`), выделенный пул потоков `bookPrepExecutor` (без конкуренции с загрузкой обложек) и асинхронный экспорт копии в `/sdcard/Books/YandexBooks/` уже после открытия книги во встроенном режиме.
- **Точное сохранение и восстановление позиции после короткого чтения (`ReaderActivity`, `MainActivity`)**:
  - В [`ReaderActivity.resolveInitialPositionAndOpen`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) при наличии локально сохранённой страницы (`targetPage > 0`) приоритетно открывается именно она (без перезаписи индексом DOM-узла из CFI и без потери первой главы `chapter == 0`), а при быстром повторном открытии блокируются устаревшие `intentPercent` и ранний сетевой ответ `getReadingProgress` (через `syncManager.runWhenIdle` и проверку `SyncManager.wasBookSavedRecently`).
  - В `ReaderActivity.applyCloudProgressIfNewer` локальный прогресс с `pageIndex > 0` при `percent <= 0.5%` больше не считается пустым, а в `MainActivity.launchReader` перед запуском всегда подчитывается свежая запись книги из SQLite.

## [v2.0.6] - 2026-11-21

**СТАБИЛЬНЫЙ РЕЛИЗ:** Комплексная стабилизация всех модулей (сеть и авторизация, SQLite и кэш, парсинг EPUB/CSS/CFI, пагинация и выделение текста, E-Ink рендер и OTA) + устранение сбоев двусторонней синхронизации и занижения процентов прочитанного из `2.0.4` (проверено 63 автотестами ядра, проблемными EPUB, на 5 эмуляторах Android `4.2.2–9.0` и углублённым E2E-прогоном).

### Fixed
- **Безопасность сети, TLS и авторизации (`HttpClientFactory`, `LocalAuthServer`, `DeviceCodeAuthManager`, `TokenStorage`, `AuthActivity`, `AuthWebViewActivity`)**:
  - В [`HttpClientFactory`](app/src/main/java/com/onyx/yandexbooks/core/network/HttpClientFactory.java) удалена небезопасная заглушка `hostnameVerifier`, используется строгая штатная проверка хостов OkHttp, подключён составной `getSharedTrustManager()` (системное хранилище + 148 публичных корневых сертификатов из `res/raw/ca_roots.crt` для Android 4.2–4.4), набор `ConnectionSpec.MODERN_TLS` с проверенными протоколами TLS и безопасной инициализацией Conscrypt.
  - В [`TokenStorage`](app/src/main/java/com/onyx/yandexbooks/core/auth/TokenStorage.java) добавлен монотонный `AUTH_SESSION_EPOCH` и синхронный `commit()` при очистке/сохранении токена; в [`DeviceCodeAuthManager`](app/src/main/java/com/onyx/yandexbooks/core/auth/DeviceCodeAuthManager.java) введены атомарная отмена активного опроса и лимит попыток; в [`LocalAuthServer`](app/src/main/java/com/onyx/yandexbooks/core/auth/LocalAuthServer.java) установлены `SO_TIMEOUT`, байтовый подсчёт `Content-Length`, гарантированное закрытие сокетов и безопасный разбор параметров URL.
  - В [`AuthWebViewActivity`](app/src/main/java/com/onyx/yandexbooks/ui/AuthWebViewActivity.java) и [`AuthActivity`](app/src/main/java/com/onyx/yandexbooks/ui/AuthActivity.java) добавлена валидация доверенных доменов и цепочек X.509/SAN при `onReceivedSslError` на API < 24, экранирование JS через `JSONObject.quote`, ограничение числа шагов `styleRunnable`, освобождение `WebView.destroy()`, корректное закрытие HTTP-ответов и обработка разрешений памяти на Android 6+.
- **Хранилище SQLite, кэш и очередь синхронизации (`DatabaseHelper`, `CacheManager`, `YandexBooksApiClient`, `SyncManager`)**:
  - Схема БД обновлена до `DATABASE_VERSION = 11` с миграцией полей `linked_audio_uuid`, `audio_percent` и `audio_updated_at` в таблицах `books` и `progress`; все курсоры закрываются в `finally`, операции сброса прогресса, скрытия книг и замены облачных цитат завёрнуты в транзакции.
  - В [`DatabaseHelper`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) сохраняются полки `"user_books"` и свежий статус `"done"`, резервное копирование переносит все 26 ключей настроек (включая `edge_frontlight_cold`/`edge_frontlight_warm`), а восстановление из бэкапа работает независимо от статуса авторизации.
  - В [`CacheManager`](app/src/main/java/com/onyx/yandexbooks/core/storage/CacheManager.java) проверяется непустой EPUB-файл (`length() > 500`) и целостность сохранённых глав, очищаются битые архивы и `footnotes.json`, а публичный экспорт добавляет `bookUuid` во избежание коллизий имён.
  - В [`YandexBooksApiClient`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) и [`SyncManager`](app/src/main/java/com/onyx/yandexbooks/core/sync/SyncManager.java) все HTTP-ответы закрываются в `finally`, убран ложный успех при HTTP 422, скачивание идёт через уникальные `.tmp`-файлы с проверкой `authEpoch`, а устаревшая сетевая ошибка больше не затирает более свежую запись в `sync_queue`.
- **DOM CFI, парсинг EPUB, CSS и сущности (`EpubParser`, `EpubFormatting`)**:
  - В [`EpubParser`](app/src/main/java/com/onyx/yandexbooks/core/epub/EpubParser.java) `resolveCfiInEpub` корректно обходит промежуточные шаги `[id]` как DOM-корни, `parseNavTree` ищем ссылки внутри `<nav>` с учётом вложенных инлайн-тегов, `findZipEntry` сверяет границы пути по `/`, парсинг OPF не зависит от порядка атрибутов и нормализует пути через `resolveZipPath`, сноски нарезаются строго в пределах разбитых фрагментов главы и разрешают контейнерные блоки вокруг `<a id>`/`<span id>`.
  - В [`EpubFormatting`](app/src/main/java/com/onyx/yandexbooks/core/epub/EpubFormatting.java) regex вырезания `@media` заменён на сбалансированный разбор скобок и кавычек `stripAtRulesWithBraces`, вложенный абзац внутри `<li><p>` не отрывается от маркера списка, декодирование `&amp;` выполняется последним этапом с поддержкой суррогатных Unicode-кодов (`> 0xFFFF`).
- **Пагинация, выделение текста и экран чтения (`FontHelper`, `TextPaginator`, `ReaderCanvasView`, `ReaderActivity`)**:
  - В [`FontHelper`](app/src/main/java/com/onyx/yandexbooks/core/typography/FontHelper.java) кэш шрифтов переведён на `ConcurrentHashMap` с унифицированным ключом пути.
  - В [`TextPaginator`](app/src/main/java/com/onyx/yandexbooks/core/typography/TextPaginator.java) реализован точный учёт `rawStart`/`rawEnd` по словам (включая переносы и URL) и явная передача шрифтовых начертаний в `StyleMeasurer`.
  - В [`ReaderCanvasView`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderCanvasView.java) исправлено выделение текста при движении пальца в обратную сторону (`anchorWordStart`/`anchorWordEnd`), разрешено длинное нажатие на краях экрана без ложного срабатывания слайдера яркости и добавлен дизеринг/апскейл обложки первой главы.
  - В [`ReaderActivity`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) устранена потеря облачного прогресса при первичном переразборе книги, добавлена отложенная фиксация границ глав и аудио-переходов в `pendingDeferredSave`, инкремент `paginationTaskId` при попадании в кэш и обновление подсветки в `onResume`.
- **Главный экран, масштаб интерфейса, E-Ink и OTA (`MainActivity`, `UiScaleHelper`, `EinkListView`, `EinkScrollView`, `EinkWebView`, `EpdController`, `CoverLoader`, `EinkNotice`, `AppUpdateManager`, `LocalFileProvider`)**:
  - [`UiScaleHelper`](app/src/main/java/com/onyx/yandexbooks/core/ui/UiScaleHelper.java) сохраняет исходные высоты View в `WeakHashMap` и корректно возвращает интерфейс к 100% через `wrapBaseContext`, `hasScaleDrifted` и `applyViewTreeScale`.
  - В [`EinkListView`](app/src/main/java/com/onyx/yandexbooks/core/eink/EinkListView.java) постраничное листание учитывает частично обрезанные карточки, в [`EinkScrollView`](app/src/main/java/com/onyx/yandexbooks/core/eink/EinkScrollView.java) и [`EinkWebView`](app/src/main/java/com/onyx/yandexbooks/core/eink/EinkWebView.java) остановлена холостая перерисовка в `computeScroll`, а в [`EpdController`](app/src/main/java/com/onyx/yandexbooks/core/eink/EpdController.java) поддержано цепочечное подключение `AbsListView.OnScrollListener`.
  - В [`CoverLoader`](app/src/main/java/com/onyx/yandexbooks/core/ui/CoverLoader.java) обложки загружаются через `.tmp` с проверкой декодирования, `WeakReference<ImageView>` и очисткой промежуточного битмапа.
  - В [`AppUpdateManager`](app/src/main/java/com/onyx/yandexbooks/core/update/AppUpdateManager.java) разделены потоки проверки и скачивания, добавлена проверка целостности APK (`AndroidManifest.xml`), сравнение pre-release по SemVer 2.0.0 и запрос прав установки для Android 8+.
  - В [`MainActivity`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) введены проверка `loadBooksSeqId` во всех вкладках (`Читаю`, `В планах`, `Прочитано`, `Мои файлы`, `Каталог`, `Поиск`), сохранение DPAD-навигации в поле поиска, `ViewHolder` и кэш статуса скачивания в `BooksAdapter`, очистка диалогов в `onDestroy` и скрытие верхних панелей при переходе из каталога/поиска в книгу.
- **DOM CFI и точная привязка абзацев (`EpubParser`, `YandexBooksApiClient`, `ReaderActivity`)**:
  - В [`EpubParser`](app/src/main/java/com/onyx/yandexbooks/core/epub/EpubParser.java) добавлены `CfiDomLocation`, `DomBlockStep`, `resolveCfiInEpub` и `extractChapterDomBlocks`, вычисляющие реальное дерево XHTML-элементов главы (`.titleblock`, `.section1`, `<span>`/`<em>`/`<strong>`) и сопоставляющие DOM-пути со смещением текста главы даже для многофрагментных файлов.
  - В [`YandexBooksApiClient`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) добавлены сериализованный `PROGRESS_SYNC_EXECUTOR`, `buildCanonicalCfiWithDomPath`, согласованный `buildCanonicalCfiEndFromStart` для `cfi.end` и поддержка инлайн-шагов `/2` перед текстовым узлом в `parseCfiPosition`.
  - В [`ReaderActivity`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) фоновое чтение и отправка CFI (`resolveCloudCfiTargetSync`, `buildOutgoingCfiForOffset`, 5-аргументный `navigateToResolvedProgress`) используют реальные DOM-шаги XHTML вместо эвристического линейного индекса; при совпадении позиции по CFI/абзацу экран не перелистывается из-за расхождения расчёта процентов на сервере.
- **Устранение потерь прогресса и фантомных удалений в синхронизации (`YandexBooksApiClient`, `DatabaseHelper`, `SyncManager`, `MainActivity`, `ReaderActivity`)**:
  - В `YandexBooksApiClient.sendReadingProgress` и `updateBookShelfState` пустое тело ответа при HTTP 200/204 больше не считается ошибкой совпадения полки (`DELETE` + пустой `POST` не срабатывают ложно); в `extractPositivePercentFromJson` доля `reading_progress` читается приоритетнее `percent` (исправлено завышение `< 1%` до `65–70%`), а `added_at` больше не подставляется вместо времени чтения.
  - В [`DatabaseHelper`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) разведены отметка прогресса и перестановка полки (`bestProgressTs` vs `books.last_read_timestamp`), свежий облачный прогресс (`cloudTimestamp > bestProgressTs + 2000L`) обходит 15-секундную блокировку, ответ карточки без CFI (`cloudProbablyEchoOfLocal`) не затирает точную локальную главу/страницу/CFI при возврате между книгами (`bestLocalCfi` и `keepExistingAnchor`), сохраняется статус `"done"` при `>= 99.9%`, а в `getUnsyncedProgressList` и `getPendingSyncQueue` передаются поля `cfi` и `document_uuid`.
  - В [`SyncManager`](app/src/main/java/com/onyx/yandexbooks/core/sync/SyncManager.java) добавлен счётчик активных сетевых отправок (`ACTIVE_CLOUD_SYNCS` и `runWhenIdle`), передаётся независимый снимок объекта прогресса, а после успешной отправки используется `markProgressSynced` и защищённый по timestamp `removeFromSyncQueue` без перезаписи более новой локальной позиции.
  - В [`MainActivity`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) введён `loadBooksSeqId` против гонки переключения вкладок, кнопка «Синхронизация» ждёт реального завершения `loadBooksWithCallback`, а `ensureBookOnReadingShelf` не трогает книги со статусом `"reading"`, `"done"` или `"user_books"`.
  - В [`ReaderActivity`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) перелистывание сохраняет позицию локально с 1500 мс отложенной отправкой (debounce), `resolveInitialPositionAndOpen` не подменяет точную локальную позицию голым `intentPercent` без главы в пределах `±3.5%`, а облачное обновление в фоне (`applyCloudProgressIfNewer`) сверяется с `lastInteractionTimestampMs` / `bookOpenSessionTsMs` и удаляет дублирующую логику внутри `saveProgress`.
- **Точный подсчёт процентов прочитанного (`ReaderActivity`, `EpubFormatting`)**: добавлена калибровка среднего объёма страницы по фактически размеченным главам (`updateCalibratedAvgCharsPerPage`) с пересчётом всех ещё не измеренных глав в `recalculateTotalBookPages()`, убрана одноглавная перезапись `avgCharsPerPage` в `displayChapterText`, добавлена синхронизация `syncPrepagCacheForRealCanvasDimsIfNeeded` с реальными размерами холста, маппинг долей по чистому тексту (`EpubFormatting.mapCleanFractionToRawOffset`), пометка `chapterPageExact` в `preloadAdjacentChapters` и сброс `avgCharsPerPage` при смене типографики в `repaginateCurrentChapterInternal`.
- **Сохранение масштаба интерфейса (`UiScaleHelper`, `MainActivity`, `ReaderActivity`)**: добавлены `wrapBaseContext` (API 17+ `createConfigurationContext` в `attachBaseContext`), `hasScaleDrifted` и повторное применение масштаба в `onResume` / `onConfigurationChanged`, устраняющие сброс масштаба на 100% при выходе из чтения в библиотеку.
- **Выделение текущей главы в оглавлении, заголовки, цитаты и E-Ink диалоги (`TextPaginator`, `ReaderActivity`)**: добавлены `findActiveTocNode`, `expandAncestorsOfNode`, контрастное выделение текущей строки и автопрокрутка `setSelectionFromTop` при открытии оглавления; в [`TextPaginator`](app/src/main/java/com/onyx/yandexbooks/core/typography/TextPaginator.java) усилена антисиротская защита для верхней виньетки + заголовка + нижней виньетки; аппаратные клавиши PageUp/PageDown в диалоге содержания прокручивают активный список (`listQuotesView` на вкладке цитат); подтверждение внешних HTTP-ссылок в `handleCanvasLinkTap` переведено на высококонтрастный `EinkNotice.showConfirm`.
- **Исправления по итогам полного сквозного E2E-тестирования (`EpubFormatting`, `MainActivity`, `DatabaseHelper`, `tools/emulator/`)**:
  - В [`EpubFormatting.extractInternalLinkPreview`](app/src/main/java/com/onyx/yandexbooks/core/epub/EpubFormatting.java) поддержаны ссылки-якори без имени файла вида `#anchor` (поиск целевого `id` по XHTML/HTML-главам EPUB-архива).
  - В [`MainActivity.updateShelfFooter`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) исправлен расчёт общего числа страниц полки (`allFitOnSinglePage` + `avgPitch` при частичном обрезании верхней карточки): индикатор корректно сохраняет `2/2` на больших экранах.
  - В [`DatabaseHelper.clearUserAccountDataOnLogout`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) после очистки таблиц добавлен `PRAGMA wal_checkpoint(TRUNCATE)` для немедленного сброса WAL-журнала SQLite при выходе из аккаунта.
  - Добавлен полный сквозной сценарий [`e2e_full_functional_verify.py`](tools/emulator/e2e_full_functional_verify.py) и стенд Android ART/Dalvik [`DeviceRuntimeHarness.java`](tools/emulator/DeviceRuntimeHarness.java) для проверки всех экранов, кнопок, вкладок, масштабов 100%–180%, оглавления, закладок, цитат (прямое/обратное выделение), сносок, ссылок и выхода на эмуляторах Android 4.2.2 и 9.0.
- **Совместимость отката:** авторизация и настройки сохраняются; при откате на версию `1.6.0` Android удаляет книги во внутреннем кэше.

## [v2.0.5] - 2026-11-20

**СТАБИЛЬНЫЙ РЕЛИЗ:** Доработка сквозной двусторонней синхронизации по итогам сверки архитектуры с `v1.6.0`, закрытие отложенного пункта аудита CSS для эпиграфов и оптимизация E-Ink форматирования окна уведомлений (проверено автотестами ядра, на проблемных EPUB и на 5 эмуляторах Android `4.2.2–9.0`; на физических устройствах с Android 10–14 рекомендуется контрольная проверка).

### Fixed
- **Сквозная синхронизация GraphQL CFI после перехода на платформу v1.7+/v2.0 (`YandexBooksApiClient`, `ReaderActivity`, `DatabaseHelper`)**:
  - В [`executeGraphQLWithFallbackSync`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) при получении JSON `errors` или пустого `data` (`textBook: null` / `progressUpdated: null`) с `api-gateway.bookmate.yandex.net` выполняется автоматический fallback на резервный веб-шлюз `books.yandex.ru`, работавший в `v1.6.0`.
  - В [`sendReadingProgress`](app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java) для `epubcfi(...)` теперь формируется согласованная каноническая граница `endCfi` через `buildCanonicalCfiEnd(...)` вместо старого `generateCfiEnd(...)`, а успех GraphQL-мутации засчитывается только при отсутствии `errors` и ненулевом `progressUpdated`.
  - В [`ReaderActivity`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) добавлен расчёт смещения символов строго относительно начала текущего абзаца (`calculateLocalOffsetInParagraph`) для `saveProgress`, `markBookCompletedAtEnd` и `saveSelectedQuote` вместо передачи смещения от начала всей главы внутрь `/1:<offset>`.
  - В [`resolveInitialPositionAndOpen`](app/src/main/java/com/onyx/yandexbooks/ui/ReaderActivity.java) добавлено чтение `book_paragraph` из Intent, исправлено смещение расчёта фракции смежной главы (`tcAcc`), а `intentChapter == 0` при `percent > 1.0` не блокирует процентное позиционирование; в [`DatabaseHelper.syncInitialCloudProgress`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) сохраняется поле `cfi`.
- **Явный `font-style: normal` внутри блоков-эпиграфов (`EpubFormatting`, `TextPaginator`, `CacheManager`)**: курсив эпиграфов/посвящений перенесён из безусловного `|| isEpigraph` в `TextPaginator` под управление `BlockStyle.italic` и `css.italic`, что позволяет CSS-правилу `font-style: normal` отменять курсив внутри блока `'E'`; флаг переиндексации кэша обновлён до `format_v205.flag`.
- **Форматирование уведомлений на E-Ink (`RELEASE_NOTES.md`, `version.json`)**: убраны символы меню-иконки (`☰`, превращавшейся в пустые скобки `()` в `stripEmojiChars`) и треугольников/разделителей, выровнены вложенные списки.
- **Исправления по итогам полного сквозного E2E-тестирования (`EpubFormatting`, `MainActivity`, `DatabaseHelper`, `tools/emulator/`)**:
  - В [`EpubFormatting.extractInternalLinkPreview`](app/src/main/java/com/onyx/yandexbooks/core/epub/EpubFormatting.java) поддержаны ссылки-якори без имени файла вида `#anchor` (поиск целевого `id` по XHTML/HTML-главам EPUB-архива).
  - В [`MainActivity.updateShelfFooter`](app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java) исправлен расчёт общего числа страниц полки (`allFitOnSinglePage` + `avgPitch` при частичном обрезании верхней карточки): индикатор корректно сохраняет `2/2` на больших экранах.
  - В [`DatabaseHelper.clearUserAccountDataOnLogout`](app/src/main/java/com/onyx/yandexbooks/core/storage/DatabaseHelper.java) после очистки таблиц добавлен `PRAGMA wal_checkpoint(TRUNCATE)` для немедленного сброса WAL-журнала SQLite при выходе из аккаунта.
  - Добавлен полный сквозной сценарий [`e2e_full_functional_verify.py`](tools/emulator/e2e_full_functional_verify.py) и стенд Android ART/Dalvik [`DeviceRuntimeHarness.java`](tools/emulator/DeviceRuntimeHarness.java) для проверки всех экранов, кнопок, вкладок, масштабов 100%–180%, оглавления, закладок, цитат (прямое/обратное выделение), сносок, ссылок и выхода на эмуляторах Android 4.2.2 и 9.0.
- **Совместимость отката:** авторизация и настройки сохраняются; при откате на версию `1.6.0` Android удаляет книги во внутреннем кэше.

## [v2.0.4] - 2026-11-20

**СТАБИЛЬНЫЙ РЕЛИЗ:** Полное устранение причин смещения оглавления и ссылок, лишних страниц под декоративные виньетки заголовков, задержек пересчёта страниц и сбоев двусторонней синхронизации по отзывам к `2.0.3-beta` (проверено автотестами ядра, на проблемных EPUB из отзывов и на 5 эмуляторах Android `4.2.2–9.0`; на физических устройствах с Android 10–14 рекомендуется контрольная проверка).

### Fixed
- **Смещение глав и переходов по оглавлению/ссылкам (`DatabaseHelper`, `CacheManager`, `ReaderActivity`)**: таблица `chapters` переведена с глобального `id TEXT PRIMARY KEY` (перезаписывавшего главы первой книги `0..N` при открытии другой книги) на составной ключ `PRIMARY KEY (book_uuid, chapter_index)` с миграцией `DATABASE_VERSION = 10`, строгой проверкой последовательности глав (`isChapterCacheValid`) и флагом сброса кэша `format_v204.flag`; нормализован поиск ссылок в `findTocNodeByTargetHref` (сначала точный путь, затем имя файла и якорь).
- **Декоративные виньетки и рамки заголовков (`EpubFormatting`, `CacheManager`, `TextPaginator`, `ReaderCanvasView`, `ReaderActivity`)**: добавлено предчтение габаритов изображений (`inJustDecodeBounds`) через `warmupImageDimensionsFromEpub` / `getImageDimensionsFromEpub` и встроенная строчная отрисовка невысоких графических элементов (`destH <= 40%` высоты экрана) без разрыва страницы до и после каждого заголовка; сохраняется антисиротская связка верхней виньетки, заголовка, нижней виньетки и первого абзаца текста.
- **Удобство древовидного оглавления (`ReaderActivity`)**: расширена визуальная метка раскрытия (`▶`/`▼` шириной 32 dp); короткое нажатие по всей строке папки раскрывает или сворачивает подраздел на месте с сохранением позиции прокрутки (`setSelectionFromTop`), короткое нажатие по конечной главе сразу переходит к ней, а долгое нажатие на любой строке (включая свёрнутые папки) открывает соответствующий раздел.
- **Скорость подготовки, пагинации и переходов по главам (`TextPaginator`, `ReaderActivity`)**: добавлен облегчённый отменяемый подсчёт страниц `countPagesOnlyCancellable` с общим `StyleMeasurer` без создания лишних `WordBox`/`LineRun` в фоновом проходе по всем главам; предзагрузка сносок перенесена с потока активной пагинации на `prepaginationExecutor`, `preloadAdjacentChapters` поддерживает мгновенную отмену при перепрыгивании через главы, а быстрый показ первой видимой страницы включён для всех глав крупнее 8 КБ (включая переходы между главами).
- **Двусторонняя синхронизация прогресса (`YandexBooksApiClient`, `SyncManager`, `DatabaseHelper`, `DeviceCodeAuthManager`, `MainActivity`, `ReaderActivity`)**: исправлен парсинг глубоких CFI (`epubcfi(/6/48[id]!/4/2/34/1:12)`) с пропуском промежуточного `<div>`-обёртки `/2`, убрана подмена пустой серверной даты на `System.currentTimeMillis()`, устранён преждевременный срез списка карточек до 100 штук (добавлена пагинация до 15 страниц), закрыт утекавший HTTP `Response` в `DeviceCodeAuthManager`; предотвращена гонка перезаписи свежезакрытой книги при возврате в `MainActivity.onResume()`, а кнопка «Синхронизировать» в книге проверяет обе стороны и при расхождении предлагает выбор.
- **Совместимость отката:** авторизация и настройки переходят автоматически; при откате на версию `1.6.0` система Android удаляет кэш книг во внутренней памяти — потребуется повторный вход и загрузка книг.

## [v2.0.3-beta] - 2026-11-20

**СТАТУС BETA:** Тестовый корректирующий выпуск по отзывам пользователей к версии `2.0.2-beta`. В этом обновлении **должны быть устранены** следующие замечания (проверено программными тестами ядра, на реальных тестовых EPUB и на эмуляторах Android `4.2.2–9.0`; на физических устройствах требуется контрольная проверка):

### Fixed
- **Сплошной курсив в книгах с CSS-селекторами потомков (`EpubFormatting`, `CacheManager`)**: устранена потеря контекста предков в CSS-парсере — селекторы потомков вроде `.wrap_pict .b`, `.wrap_pict p`, `.epigraph p` больше не упрощаются до базовых правил `.b` или `p` для всего документа, а применяются строго при наличии соответствующего предка в стеке HTML-элементов; комбинаторные правила (`br+p`) и псевдоклассы не затрагивают обычные абзацы; обновлён флаг переиндексации кэша до `format_v203.flag` и добавлено кэширование разбора повторяющихся inline-блоков `<style>`.
- **Ложное завершение книги (100% / «Прочитано») при загрузке в Lite-режиме (`activity_reader.xml`, `ReaderActivity`, `MainActivity`)**: индикатор подготовки книги перехватывает касания по всей области экрана, методы перелистывания (`flipPageForward`/`flipPageBackward`) и завершения книги (`markBookCompletedAtEnd`) заблокированы до окончания загрузки глав и пагинации первой страницы; в диалоге подготовки в главном меню отключено случайное закрытие нажатием мимо окна и увеличен таймаут до 60 секунд для крупных сборников.
- **Скорость подготовки книг и пересчёта страниц (`EpubParser`, `CacheManager`, `TextPaginator`, `DatabaseHelper`, `Chapter`)**: в `EpubParser` внедрён быстрый индекс оглавления `TocLookupIndex` ($O(T+C)$ вместо $O(T \times C)$), предкомпилированные шаблоны сносок и буферизованное чтение/запись потоков EPUB; добавлен кэш ширин слов в `TextPaginator.StyleMeasurer` для ускорения пагинации; исправлена пропорциональная оценка длины глав через фактическое число текстовых символов `char_count` (таблица `chapters`, `DATABASE_VERSION = 9`) вместо удвоенного размера UTF-8 файла, что устраняет двукратное завышение счётчика страниц (например, 3106 в сборнике на 265 глав).
- **Полные категории, жанры и динамические полки каталога (`YandexBooksApiClient`)**: в заголовки запросов добавлен `Accept-Language: ru-RU,ru`, расширен загрузчик `getCatalogCategories` для подгрузки актуальных витринных подборок, тематических полок (`/topics/PNZcAxtW/bookshelves`) и полного дерева жанров/поджанров из `/api/v5/catalog` с 30-минутным кэшированием в памяти и каскадной загрузкой `/topics/{uuid}/books` с безопасным фоллбэком без ошибок 404.
- **Цветные обложки в списке книг (`AppSettings`, `DatabaseHelper`)**: дизеринг обложек `KEY_DITHER_COVERS` по умолчанию выключен (`false`), возвращая цветные обложки на цветных E-Ink экранах (при необходимости чёрно-белый дизеринг можно включить обратно в настройках).
- **Точность синхронизации прогресса (`ReaderActivity`)**: при получении более высокого серверного процента с полки без индекса главы сбрасывается устаревший локальный абзац/глава, а в `navigateToResolvedProgress` при `cloudChapter == 0` без CFI используется пропорциональный расчёт позиции по проценту.
- **Ссылки в оглавлении и максимальный размер шрифта (`EpubParser`, `ReaderActivity`, `TypographyConfig`)**: исправлен расчёт смещений в HTML (`estimateAnchorCharOffsetFast`) и диапазоны фрагментов при делении крупных XHTML-файлов (`rawHtmlStartOffset`/`rawHtmlEndOffset`), а также масштабирование номеров страниц в `calculateTocPageNumbers` и прямые переходы по внутренним ссылкам оглавления (`handleCanvasLinkTap`); максимальный размер шрифта расширен до `60 sp` в настройках и на ползунке (`seekbarFontSize` с плавным предпросмотром Apple Books при перетаскивании).

## [v2.0.2-beta] - 2026-11-19

**СТАТУС BETA:** Тестовый корректирующий выпуск по замечаниям пользователей к версии `2.0.1-beta`. В этом обновлении **должны быть устранены** следующие замечания (проверено программными тестами ядра и на эмуляторах Android `4.2.2–9.0`; на физических устройствах требуется контрольная проверка):

### Fixed
- **Каталог и выбор полок (`YandexBooksApiClient`, `MainActivity`, `activity_main.xml`)**: устранены устаревшие 404-идентификаторы полок; по умолчанию загружается динамическая витрина подборок `/api/v5/popular_searches/ru` с автоматическим фоллбэком на подтверждённые рабочие полки Яндекс Книг (`ySg3hPn4` и др.); кнопка категории обновлена на «Категория: Популярное ▼», а при сетевой ошибке выводится информативный диалог с возможностью повтора без ложного сообщения «Нет подключения к интернету».
- **Читаемость и контраст всплывающих окон сносок и цитат (`EinkNotice`, `ReaderActivity`)**: устранён неконтрастный серый цвет текста (`Color.DKGRAY` заменён на глубокий чёрный `#000000`), кегль основного текста увеличен до 15.5–20 sp с динамическим масштабированием под размер шрифта книги, уменьшены пустые поля диалогов (10–11 dp вместо 16 dp) и расширена область окна (до 94% ширины экрана); кнопки действий увеличены до 14.5 sp (жирный шрифт, высота 40 dp), убрано дублирование кавычек (`««...»`), добавлено полное аппаратное обновление экрана E-Ink при показе и закрытии окна для устранения артефактов.
- **Мгновенное изменение размера шрифта по концепции Apple Books (`TextPaginator`, `ReaderActivity`)**: переработан алгоритм изменения кегля — теперь видимая пользователю страница отрисовывается мгновенно (~5–15 мс) непосредственно из оперативной памяти с сохранением точного якоря позиции чтения через метод `paginateSinglePageFromOffset`; фоновый пересчёт остального текста главы запускается с задержкой 260 мс (debounce) без блокировки интерфейса, а полный подсчёт общего количества страниц книги выполняется в низкоприоритетном потоке (`Thread.MIN_PRIORITY`) с последующим мягким обновлением нижнего колонтитула; внедрено кэширование начертаний `Typeface` и ширин слов в `StyleMeasurer`, снизившее число вызовов `Paint.measureText` в 2.5–3 раза.
- **Ускорение открытия книг в Lite-режиме (`EpubParser`, `CacheManager`, `ReaderActivity`)**: устранён квадратичный алгоритм повторного разбора HTML при расчёте смещений якорей оглавления (метод `estimateAnchorCharOffsetFast` и оптимизированный поиск идентификаторов); ускорена загрузка глав с накопителя прямым чтением через байтовый буфер вместо построчного `BufferedReader`; отложен фоновый пре-подсчёт страниц всей книги на 1200 мс после открытия первой страницы; для глав размером более 12 КБ реализована мгновенная отрисовка первого экрана.

## [v2.0.1-beta] - 2026-11-18

**СТАТУС BETA:** Тестовый корректирующий выпуск на основе отзывов пользователей по версии `2.0.0`. В этом обновлении **должны быть устранены** перечисленные ниже ошибки (работоспособность проверена в модульных тестах и на эмуляторах Android `4.2.2–9.0`; на отдельных моделях физических устройств пользователей может потребоваться дополнительная проверка).

### Fixed
- **Сплошной курсив и смещение вёрстки в книгах (`EpubFormatting`, `CacheManager`)**: контейнеры (`div`, `section`, `article`, `header`, `footer`, `aside`) с классами вида `chapter`/`title`/`header`/`subtitle` больше не получают роль эпиграфа (`role = 'E'`); обновлён флаг переиндексации кэша до `format_v201.flag`.
- **Отсутствующая красная строка (`EpubFormatting`)**: абзацы `<p>` с CSS `text-indent: 0` больше не переводятся принудительно в роль `'N'`, сохраняя выбранный пользователем отступ и масштабирование основного текста.
- **Выравнивание текста по ширине (`AppSettings`, `TypographyConfig`, `TextPaginator`, `ReaderActivity`, `activity_reader.xml`)**: добавлен 3-позиционный переключатель «Выравнивание» (`По ширине` / `По левому` / `Как в книге`) и скорректирован порог дотяжки строк (`0.55f`).
- **Переполнение строк, зависания и падения при изменении размера шрифта `+`/`-` (`TextPaginator`, `ReaderCanvasView`, `ReaderActivity`)**: `StyleMeasurer` теперь корректно копирует все флаги кисти (`Paint`), вычитает защитный запас ширины `2f` и включает принудительный посимвольный перенос сверхдлинных неразрывных фрагментов; добавлены атомарная подмена конфигурации после пересчёта главы, защита через `buildPaintForConfig`, debounce быстрых нажатий `+`/`-` (`160 мс` / `650 мс`) и пересчёт общего количества страниц после фоновой пре-пагинации.
- **Переносы по одной букве (`TeXHyphenator`, `activity_reader.xml`)**: запрещён перенос, оставляющий менее 2 букв или безгласную часть слова с любой стороны, запрещён разрыв перед `ь`/`ъ`/`й`, корректно обрабатывается пунктуация и уже дефисные слова; надпись в настройках упрощена до «Переносы слов».
- **Чужие цитаты в разделе «Цитаты» (`YandexBooksApiClient`, `DatabaseHelper`, `AppSettings`, `ReaderActivity`)**: переключён запрос на личные цитаты (`/profile/quotes` и `/users/{login}/quotes`) с фильтрацией по владельцу и книге, добавлена однократная очистка старых синхронизированных цитат `v2.0.0` (`purgeLegacyCloudQuotesIfNeeded`).
- **Прогресс 99% и полка «Прочитано» (`YandexBooksApiClient`, `ReaderActivity`, `MainActivity`, `activity_main.xml`)**: добавлена 6-я вкладка **«Прочит.»** в верхнюю панель; значения `99.5%+` / статус `finished` корректно приводятся к `100%` и полке `done`, а при достижении конца книги в приложении для чтения и при отметке «Прочитано» в карточке книги фиксируются `100%`.
- **Пустая полка «Файлы» (`YandexBooksApiClient`)**: устаревший 404-эндпоинт `/profile/user_books` заменён на каскад актуальных эндпоинтов `/profile/uploads` -> `/profile/books` -> `/users/{login}/books`.
- **Ограничение в 20 книг на полках (`YandexBooksApiClient`)**: пагинация `/profile/library_cards` больше не обрывается из-за серверного лимита `per_page`, а отслеживает `seenUuids` и `meta.total` до 40 страниц.
- **Категории в разделе «Каталог» (`YandexBooksApiClient`, `MainActivity`, `activity_main.xml`)**: добавлена панель и диалог выбора категорий и подборок Яндекс Книг (`Новинки`, `Суперхиты`, жанровые подборки).
- **Пользовательские шрифты из `/Fonts` на Android 14 / Bigme B6 (`FontHelper`, `ReaderCanvasView`, `ReaderActivity`)**: добавлено сканирование `/storage/emulated/0/Fonts`, `/sdcard/Fonts`, `/Books/Fonts` с группировкой начертаний, а также кнопка `+ Добавить шрифт` в окне выбора шрифта через системный проводник (`OPEN_DOCUMENT`).
- **Невозможность смены аккаунта (`AndroidManifest.xml`, `DatabaseHelper`, `AuthActivity`, `AuthWebViewActivity`, `MainActivity`)**: отключён системный `android:allowBackup="false"`, добавлен параметр `&force_confirm=yes`, при выходе очищаются таблицы БД, токены, файлы резервной копии в `/sdcard/Books/YandexBooks/backup/` и cookie/WebStorage; в меню добавлено отображение логина текущего аккаунта.
- **Медленная «Подготовка книги к чтению» (`EpubFormatting`, `EpubParser`)**: вынесена компиляция всех регулярных выражений в `static final Pattern` и добавлен кэш разобранных CSS-таблиц стилей в рамках парсинга книги.
- **Регулировка тёплой/холодной подсветки краем экрана на Onyx Boox Darwin 5 (`EpdController`, `ReaderActivity`)**: добавлен 3-уровневый драйвер управления подсветкой с поддержкой раннего Onyx SDK (`android.onyx.hardware.DeviceController`), современного `BrightnessController` и `/sys/class/backlight/*` + чтение текущего уровня перед свайпом.

## [v2.0.0] - 2026-11-15

Крупный выпуск без пометки `[BETA]`, объединяющий все запланированные доработки со времён версии `1.6.0`.

> **Область проверки и откат версий:** Весь функционал (вёрстка EPUB, подсчёт страниц, цитаты и заметки, сетка тап-зон 3×3, полка «Мои файлы», OTA и откат) проверен на эмуляторах Android `4.2.2–9.0` (`758×1024` и `1072×1448`); полная проверка на всём парке физических ридеров и физических Android `10–14` автором не проводилась. Сборки `1.6.1+` (`1.6.3+`) восстанавливают авторизацию и настройки из резервной копии автоматически; при откате на `1.6.0` автовосстановления нет и Android очищает внутренний кэш — потребуется повторный вход в Яндекс ID, повторная загрузка книг и перенастройка локальных параметров/несинхронизированных цитат.

### Changed
- **Финализация релиза `2.0.0` (`versionCode 63`)**: сняты маркеры `[BETA]` из заголовка главного экрана (`activity_main.xml`), меню статуса (`MainActivity.java`), манифеста и `version.json`.
- **Консолидация всех модулей со времён `1.6.0`**: гибридный движок вёрстки EPUB и переключатель «Шрифт книги (EPUB)», кликабельные внутренние сноски и внешние ссылки, чистый сквозной колонтитул «Стр. X из Y (Z%)», цитаты и заметки с экспортом в `.md` и облачной синхронизацией, встроенные словари, программируемая сетка тап-зон 3×3 и полноэкранный режим, полка «Мои файлы» (`user_books`), канонический EPUB CFI через мобильный GraphQL Gateway, офлайн-очередь прогресса, светлый высококонтрастный E-Ink UI и системный `EpdController` (A2/GC16).
- **Обновлена пользовательская документация**: полностью актуализировано руководство [`docs/guides/user_guide.md`](docs/guides/user_guide.md), [`README.md`](README.md), [`RELEASE_NOTES.md`](RELEASE_NOTES.md) и [`CHECKSUMS.md`](CHECKSUMS.md).

## [v1.7.0-beta] - 2026-11-15

**ВАЖНОЕ ОБЪЯВЛЕНИЕ (СТАТУС BETA):** Данный выпуск является тестовой **BETA-версией**. В процессе её использования могут встречаться ошибки и недочёты, в том числе в функциях, которые ранее работали стабильно. Если перечисленные в этом выпуске нововведения и исправления для вас не критичны, мы не рекомендуем пока обновляться до тестовой BETA-сборки и советуем оставаться на стабильной версии **1.6.0**.
**Проверенный откат версий:** механизм отката проверен на реальных эмуляторах Android 4.2.2–9.0; сборки `1.6.1+` автоматически восстанавливают базу, авторизацию и все 21 настроек из резервной копии. **Важно про 1.6.0 (и более ранние сборки):** `1.6.0` НЕ подтянет авторизацию и настройки автоматически, а внутренний кэш книг удаляется системой Android при удалении приложения — после установки `1.6.0` потребуется заново войти в аккаунт Яндекса и скачать нужные книги повторно.

### Added
- **Гибридный движок книжного форматирования EPUB (`EpubFormatting`, `EpubParser`, `TextPaginator`, `ReaderCanvasView`)**:
  - Однопроходный токенизатор HTML и разбор CSS (`CssSheet` + inline `style` + `align` + классы) с сохранением компактных управляющих маркеров `U+E000..U+E01F`: поддержка заголовков `h1`–`h6`, **жирного**, *курсива*, `подчёркивания`, `зачёркивания`, `моноширинного` шрифта, выравнивания (`left`/`center`/`right`/`justify`), цитат (`blockquote`) с вертикальной E-Ink линией, эпиграфов, вертикальных отбивок и принудительных разрывов страниц (`page-break-before` / `after`).
  - Автоматическая однократная переиндексация уже скачанных книг из локального `book.epub` (`format_v170.flag`) без повторного обращения к сети.
- **Опциональный переключатель «Шрифт книги (EPUB)» (`KEY_USE_EPUB_FONTS`, `CacheManager`, `ReaderActivity`)**:
  - Извлекает встроенные в EPUB шрифты (`.ttf`/`.otf`) с определением начертаний (`regular`, `bold`, `italic`, `bold_italic`); по умолчанию отключён (используется шрифт/размер из настроек Lite + полная структурная разметка книги).
- **Кликабельные подчёркнутые ссылки (`TextPaginator`, `ReaderCanvasView`, `ReaderActivity`, `EpubFormatting`)**:
  - Все ссылки (`<a href>` и bare `https://...`) подчёркиваются и перехватывают короткое нажатие: внутренние ссылки EPUB открывают предпросмотр цели в модальном окне `EinkNotice` **без ухода с текущей страницы**, внешние URL — через диалог подтверждения перед запуском системного браузера.
- **Выделение текста, цитаты и заметки (`Quote`, `WordBox`, `ReaderCanvasView`, `ReaderActivity`, `DatabaseHelper`, `YandexBooksApiClient`)**:
  - Долгое нажатие и протяжка по словам на странице выделяют фрагмент с сохранением в локальную таблицу SQLite `quotes`, синхронизацией с облаком (`/books/{uuid}/quotes`), добавлением заметок и копированием в буфер обмена.
  - В диалоге «Содержание, закладки и цитаты» добавлена 3-я вкладка **«Цитаты»** с переходом к месту в книге, удалением и экспортом всех цитат в Markdown (`/sdcard/Books/YandexBooks/Quotes/*.md`).
- **Настраиваемая сетка тап-зон 3×3 и полноэкранное чтение (`AppSettings`, `ReaderCanvasView`, `ReaderActivity`)**:
  - Режим тап-зон `TAP_ZONE_CUSTOM` с визуальным конструктором матрицы 3×3 (`Назад`, `Вперёд`, `Меню`, `Оглавление`, `Закладка`, `Обновить экран`, `Ничего`) и быстрыми пресетами «Правша» / «Левша».
  - Переключатель **«Во весь экран»** (`KEY_FULLSCREEN_READER`) в настройках вида книги для скрытия системного статус-бара Android при чтении.
- **Полка «Мои файлы» / User Uploads (`Book`, `DatabaseHelper`, `YandexBooksApiClient`, `CacheManager`, `MainActivity`)**:
  - Добавлена 5-я вкладка **«Файлы»** и пункт меню «Мои файлы» с загрузкой пользовательских книг (`/api/v5/profile/user_books`) и приоритетным скачиванием по прямому `file_url`.

### Changed
- **Мобильный GraphQL Gateway и канонический EPUB CFI (`YandexBooksApiClient`, `EpubParser`, `Chapter`, `CacheManager`, `DatabaseHelper`, `ReaderActivity`)**:
  - Внедрён приоритетный транспорт `https://api-gateway.bookmate.yandex.net/graphql` с мобильными заголовками `X-App-*` и прозрачным fallback на веб-маршрут `p-graphql`.
  - Сохраняются реальный `original_opf_spine_index` и `opf_item_id` из `.opf` книги; генерируется и точно резолвится стандартный EPUB CFI `epubcfi(/6/2*(idx+1)[idref]!/4/...)` даже для многотомных омнибусов.
- **Чистый и стабильный сквозной счётчик страниц книги (`ReaderCanvasView`, `ReaderActivity`, `CacheManager`)**:
  - Из нижнего колонтитула полностью убрана сбивающая подпись глав (`Гл. X/Y`); отображается только общий счётчик всей книги (`Стр. X из Y (Z%)`).
  - Введена фоновая точная пре-пагинация книги (`prepaginateBookInBackground`) с дисковым кэшем `page_counts.json` по сигнатуре параметров экрана, полностью исключающая колебания общего числа страниц при чтении.
- **Масштабируемая красная строка для E-Ink 300 DPI (`TypographyConfig.getEffectiveParagraphIndentPx`)**:
  - Абзацный отступ адаптирован под плотность экрана устройства (Darwin 6/7) и автоматически обнуляется для заголовков, центрированных блоков, цитат, эпиграфов и абзацев с `text-indent: 0`.
- **Резервное копирование (`AppSettings`, `DatabaseHelper`)**: добавлены ключи настроек `use_epub_fonts`, `custom_tap_zones`, `fullscreen_reader` и учёт таблицы `quotes` (`quotes_count`).

## [v1.6.7-beta] - 2026-11-15

**ВАЖНОЕ ОБЪЯВЛЕНИЕ (СТАТУС BETA):** Данный выпуск является тестовой **BETA-версией**. В процессе её использования могут встречаться ошибки и недочёты, в том числе в функциях, которые ранее работали стабильно. Если перечисленные в этом выпуске нововведения и исправления для вас не критичны, мы не рекомендуем пока обновляться до тестовой BETA-сборки и советуем оставаться на стабильной версии **1.6.0**.
**Проверенный откат версий:** механизм отката (удаление текущей сборки и установка APK из папки «Загрузки») проверен на реальных эмуляторах Android 4.2.2–9.0; сборки `1.6.1+` автоматически восстанавливают базу, авторизацию и все 20 настроек из резервной копии. **Важно про 1.6.0 (и более ранние сборки):** `1.6.0` НЕ подтянет авторизацию и настройки автоматически, а внутренний кэш книг удаляется системой Android при удалении приложения — после установки `1.6.0` потребуется заново войти в аккаунт Яндекса и скачать нужные книги повторно.

### Added
- **Дизеринг Флойда — Стейнберга для 16-градационных экранов E-Ink (`EinkDitherer`, `CoverLoader`, `CacheManager`)**:
  - Устраняет цветовые «ступеньки» (бандинг) на обложках и иллюстрациях при помощи однопроходного 16-уровневого дизеринга с минимальной нагрузкой на память старых устройств Android 4.2–4.4.
  - Опция `KEY_DITHER_COVERS` вкл/выкл в окне «Масштаб интерфейса и шрифта» (включена по умолчанию).
- **Всплывающие сноски без потери текущей страницы (`EpubParser`, `CacheManager`, `ReaderCanvasView`, `ReaderActivity`)**:
  - Парсинг определений сносок в EPUB 2/3 (`<aside epub:type="footnote">`, `<p|div|li|dd|section id="...">`, включая перекрёстные `notes.xhtml`) и кэширование в `footnotes.json` с привязкой к номеру главы.
  - Интерактивные подчёркнутые маркеры `[1]`, `[*]` и перехват короткого нажатия по сноске ДО зон листания: текст сноски открывается в модальном окне `EinkNotice` без перелистывания и без потери позиции.
- **Бесконфликтные вертикальные жесты подсветки по краям экрана (`ReaderCanvasView`, `ReaderActivity`, `EpdController`)**:
  - Активируются **только** при отчётливом вертикальном скольжении (`|dy| >= 24dp`, `|dy| > |dx| * 1.8`) внутри узкой внешней кромки (левые 10% экрана — Тёплый свет, правые 10% — Холодный свет; на обычных Android-планшетах — яркость окна).
  - Не конфликтуют с короткими нажатиями (в том числе в режиме «Для левшей» / «Верх/Низ») и горизонтальными свайпами перелистывания; опция `KEY_EDGE_BRIGHTNESS_SWIPE` может быть отключена в меню `Формат → Вид → Подсветка по краям`.
- **Опциональная аудио-текстовая синхронизация (`Book`, `ReadingProgress`, `YandexBooksApiClient`, `ReaderActivity`)**:
  - Пункт меню `Синхр. с аудио` (`row_toggle_audio_sync`) и предложение перехода к позиции прослушивания появляются **строго только для книг, у которых в API присутствует связанная аудиоверсия** (`linkedAudioUuid`). Для обычных текстовых книг меню скрыто полностью (`View.GONE`).

### Changed
- **Архитектурное решение по Onyx SDK:** вместо встраивания тяжёлых внешних JAR (~1.8 МБ, зависимости minSdk 21+) сохранена проверенная защищённая рефлексия в `EpdController.java` для 100% совместимости с Dalvik на Android 4.2.2 (API 17) и Android 4.4.4 (API 19).
- **Резервное копирование (`AppSettings`, `DatabaseHelper`):** в бэкап и восстановление включены все 20 ключей настроек (`KEY_DITHER_COVERS`, `KEY_EDGE_BRIGHTNESS_SWIPE`, `KEY_AUDIO_SYNC_ENABLED`).

## [v1.6.6-beta] - 2026-11-15

**ВАЖНОЕ ОБЪЯВЛЕНИЕ (СТАТУС BETA):** Данный выпуск является тестовой **BETA-версией**. В процессе её использования могут встречаться ошибки и недочёты, в том числе в функциях, которые ранее работали стабильно. Если перечисленные в этом выпуске нововведения и исправления для вас не критичны, мы не рекомендуем пока обновляться до тестовой BETA-сборки и советуем оставаться на стабильной версии **1.6.0**. При откате на стабильную версию `1.6.0` (через удаление текущей BETA-версии и установку APK из «Загрузок») версия `1.6.0` не подтянет авторизацию и настройки из резервной копии автоматически, а скачанные книги из внутреннего кэша самой программы будут удалены системой — после установки `1.6.0` потребуется войти в аккаунт Яндекса заново и скачать нужные книги повторно.

### Fixed
- **Исправлен сбой `DocumentsUI` при открытии «Загрузок» на Android 8–9 (`AppUpdateManager.openDownloadsFolder`)**:
  - В реальном E2E-тесте на эмуляторе Android 9.0 (API 28) выявлено, что передача URI `content://com.android.externalstorage.documents/document/primary%3ADownload` с `ACTION_VIEW` вызывала `IllegalArgumentException: Invalid URI` в системном процессе `com.android.documentsui/.files.FilesActivity` (`DocumentsContract.getRootId`).
  - Исправлен порядок открытия папки «Загрузки»: после проверки штатного диспетчера файлов (`resource/folder`) приоритетно запускается `DownloadManager.ACTION_VIEW_DOWNLOADS` (с проверкой регистрации APK в `DownloadProvider`), а в качестве резервного URI для API 26+ используется `content://com.android.providers.downloads.documents/root/downloads`.
- **Поддержка всех 4 нативных ABI (`build_apk.sh`, `app/build.gradle`)**:
  - В пакет APK добавлены 64-битные библиотеки Conscrypt (`arm64-v8a` и `x86_64`) вместе с `armeabi-v7a` и `x86`.
- **Docker-инфраструктура реального Android-эмулятора (`tools/emulator/`, `AGENTS.md`)**:
  - Настроен изолированный Docker-контейнер на базе KVM с образами Android 6.0 (API 23, профиль Onyx Boox Darwin 5 `758x1024`) и Android 9.0 (API 28, профиль Onyx Boox Darwin 7 `1072x1448`).

## [v1.6.5-beta] - 2026-11-15

**ВАЖНОЕ ОБЪЯВЛЕНИЕ (СТАТУС BETA):** Данный выпуск является тестовой **BETA-версией**. В процессе её использования могут встречаться ошибки и недочёты, в том числе в функциях, которые ранее работали стабильно. Если перечисленные в этом выпуске нововведения и исправления для вас не критичны, мы не рекомендуем пока обновляться до тестовой BETA-сборки и советуем оставаться на стабильной версии **1.6.0**. При откате на стабильную версию `1.6.0` (через удаление текущей BETA-версии и установку APK из «Загрузок») версия `1.6.0` не подтянет авторизацию и настройки из резервной копии автоматически, а скачанные книги из внутреннего кэша самой программы будут удалены системой — после установки `1.6.0` потребуется войти в аккаунт Яндекса заново и скачать нужные книги повторно.

### Fixed
- **Окончательное устранение пустого окна «Загрузки» при откате версий (`AndroidManifest.xml`, `AppUpdateManager`)**:
  - Установлена и устранена истинная причина пустого экрана «Загрузки» («Ничего нет») на Android 6.0 (Onyx Boox Darwin 5): вызов `DownloadManager.addCompletedDownload(..., showNotification=false)` без объявления `android.permission.DOWNLOAD_WITHOUT_NOTIFICATION` выбрасывал `SecurityException` в `DownloadProvider`, который тихо подавлялся и не вносил APK в системную базу загрузок.
  - В `AndroidManifest.xml` добавлено разрешение `DOWNLOAD_WITHOUT_NOTIFICATION`.
  - В `AppUpdateManager.registerApkInSystemDownloads()` основной вызов теперь передаёт `showNotification=true` (видимая запись в «Загрузках»), добавлен запасной вызов с `getCanonicalPath()`, удалён слепой кэш `ota_dm_registry`, а проверка наличия файла выполняется напрямую через `DownloadManager.Query` (`queryDownloadManagerHasFile()`).
  - В `openDownloadsFolder()` перед открытием `ACTION_VIEW_DOWNLOADS` проверяется реальное наличие файла в `DownloadProvider` — при отказе системного провайдера на конкретной прошивке пользователь получает явный путь `/sdcard/Download/` для открытия в диспетчере файлов Onyx.

## [v1.6.4-beta] - 2026-11-15

**ВАЖНОЕ ОБЪЯВЛЕНИЕ (СТАТУС BETA):** Данный выпуск является тестовой **BETA-версией**. В процессе её использования могут встречаться ошибки и недочёты, в том числе в функциях, которые ранее работали стабильно. Если перечисленные в этом выпуске нововведения и исправления для вас не критичны, мы не рекомендуем пока обновляться до тестовой BETA-сборки и советуем оставаться на стабильной версии **1.6.0**. При откате на стабильную версию `1.6.0` (через удаление текущей BETA-версии и установку APK из «Загрузок») версия `1.6.0` не подтянет авторизацию и настройки из резервной копии автоматически, а скачанные книги из внутреннего кэша самой программы будут удалены системой — после установки `1.6.0` потребуется войти в аккаунт Яндекса заново и скачать нужные книги повторно.

### Fixed
- **Чистое форматирование текста во всех уведомлениях E-Ink (`RELEASE_NOTES.md`, `AppUpdateManager`, `EinkNotice`)**:
  - Из `RELEASE_NOTES.md`, `version.json` и `buildDowngradeRestoreNotice()` полностью исключены конструкции `> [!WARNING]`, `> ###`, `---` и эмодзи `⚠️`, которые старые клиенты (`v1.6.0` и `v1.6.1-beta`) выводили в диалоге обновления в сыром виде.
  - В `AppUpdateManager.formatReleaseNotesRich()` улучшена визуальная иерархия на E-Ink: заголовки разделов выделяются масштабом `1.14x` с автоматическим межстрочным интервалом, а `notesView` получил чистые отступы.
  - В `EinkNotice.show()` и `EinkNotice.showConfirm()` добавлена единая обработка текста через `EinkNotice.formatNotificationMessage()`, чтобы жирные акценты `**...**` и списки отображались корректно во всех системных уведомлениях без сырых символов Markdown.

## [v1.6.3-beta] - 2026-11-15

> **⚠️ ВАЖНОЕ ОБЪЯВЛЕНИЕ (СТАТУС BETA):** Данный выпуск является тестовой **BETA-версией**. В процессе её использования могут встречаться ошибки и недочёты, в том числе в функциях, которые ранее работали стабильно. Если перечисленные в этом выпуске нововведения и исправления для вас не критичны, мы не рекомендуем пока обновляться до тестовой BETA-сборки и советуем оставаться на стабильной версии **1.6.0**. При откате на стабильную версию `1.6.0` (через удаление текущей BETA-версии и установку APK из «Загрузок») версия `1.6.0` не подтянет авторизацию и настройки из резервной копии автоматически, а скачанные книги из внутреннего кэша самой программы будут удалены системой — после установки `1.6.0` потребуется войти в аккаунт Яндекса заново и скачать нужные книги повторно.

### Fixed
- **Устранение пустого окна «Загрузки» при откате версий (`AppUpdateManager`)**:
  - Скачанный для отката APK теперь регистрируется в системной базе `DownloadManager.addCompletedDownload(...)` на Android `< 10` (через `ota_dm_registry` без дубликатов), помимо индексации `MediaScannerConnection`.
  - В `openDownloadsFolder()` добавлено приоритетное открытие реальной папки `/sdcard/Download/` в диспетчере файлов (`resource/folder` или `DocumentsUI` на Android 8+) с запасным переходом в `DownloadManager.ACTION_VIEW_DOWNLOADS` и информативным диалогом.
  - В `downloadAndInstallDowngradeApk()` добавлено гарантированное закрытие потоков `OkHttp` в блоке `finally`.
- **Полное резервное копирование всех 17 настроек ПО и ранний restore (`DatabaseHelper`, `MainActivity`)**:
  - В `exportBackupWithSummary()` и `restoreBackupFromPublicStorageIfNeeded()` добавлены ранее не сохранявшиеся 9 настроек `AppSettings`: `margin_mode`, `reader_orientation`, `line_spacing_mult`, `paragraph_indent_px`, `hyphenation_enabled`, `bold_text_enabled`, `contrast_mode`, `vertical_margin_mode`, `night_mode_enabled`.
  - В `MainActivity.onCreate()` вызов `restoreBackupFromPublicStorageIfNeeded()` перенесён до `UiScaleHelper.applyScale()` и `setContentView()`, чтобы восстановленный масштаб интерфейса применялся сразу на первом экране.

## [v1.6.2-beta] - 2026-11-14

> **⚠️ ВАЖНОЕ ОБЪЯВЛЕНИЕ (СТАТУС BETA):** Данный выпуск является тестовой **BETA-версией**. В процессе её использования могут встречаться ошибки и недочёты, в том числе в функциях, которые ранее работали стабильно. Если перечисленные в этом выпуске нововведения и исправления для вас не критичны, мы не рекомендуем пока обновляться до тестовой BETA-сборки и советуем оставаться на стабильной версии **1.6.0**. При откате на стабильную версию `1.6.0` (через удаление текущей BETA-версии и установку APK из «Загрузок») версия `1.6.0` не подтянет авторизацию и настройки из резервной копии автоматически, а скачанные книги из внутреннего кэша самой программы будут удалены системой — после установки `1.6.0` потребуется войти в аккаунт Яндекса заново и скачать нужные книги повторно.

### Added
- **Раздел настроек интерфейса ПО («Внешний вид и интерфейс ПО»)**:
  - В `AppSettings`, `MainActivity` и меню приложения добавлена независимая визуальная настройка элементов интерфейса: размер панелей и кнопок (`compact`, `comfortable`, `large`, `xlarge`), плотность списка книг (`compact`, `normal`, `large`), глобальный масштаб (`100%..200%`) и отступ часов от нижней кромки (`6..48 dp`).
  - Настройки внешнего вида автоматически сохраняются и восстанавливаются в составе резервной копии (`DatabaseHelper.exportBackupWithSummary` / `restoreBackupFromPublicStorageIfNeeded`) при сохранении обратной совместимости со стабильной версией `1.6.0`.
- **Настройка нижнего отступа часов в ридере**:
  - В `TypographyConfig` добавлен параметр `footerBottomOffsetDp` (по умолчанию `16 dp`, диапазон `6..48 dp`), а в панель «Формат $\to$ Между строк» (`activity_reader.xml`, `ReaderActivity`) добавлен переключатель **«Отступ снизу (часы)»**.

### Changed
- **Увеличение базовой эргономики панелей для Onyx Boox Darwin 5**:
  - В `activity_main.xml` и `MainActivity.applyMainVisualPreferences()` увеличены стандартные размеры шапки (`44 dp`), кнопки «Меню» (`minWidth="74dp"`, высота `34 dp`) и нижней полосы состояния/версий (`46 dp`, текст `12.5 sp`).
- **Упрощённый и верифицированный откат версий (Downgrade UX)**:
  - В `AppUpdateManager` удалена нерабочая на уровне Android кнопка «Установить поверх» при понижении `versionCode`, добавлено отображение точной сводки сохраненной резервной копии (`booksCount`, `bookmarksCount`, `userLogin`), повторное использование уже скачанного APK в `/sdcard/Download/` без лишней загрузки, индексация через `MediaScannerConnection` и прямые кнопки **«Показать в Загрузках»** (`DownloadManager.ACTION_VIEW_DOWNLOADS`) и **«Удалить и откатить»**.

### Fixed
- **Нижний статус-бар часов и батареи в режиме Lite (`ReaderCanvasView`)**:
  - Устранено скрытие нижней строки часов и заряда за пластиковым бортиком корпуса на Darwin 5: строка поднята от кромки на настраиваемый `dp`-отступ с сохранением защитной зоны текста (`screenLimitY` и `TextPaginator` корректно резервируют место).
  - В `ReaderActivity.cloneTypographyConfig()` исправлена ошибка, при которой смена вертикальных отступов перетирала `paddingBottomPx`.
- **Удаление сырой Markdown-разметки из уведомлений об обновлении (`AppUpdateManager`)**:
  - Исправлен парсер `cleanReleaseNotes()` (включая заголовки внутри цитат вида `> ### **...**` и блоки `> [!WARNING]`) и добавлен `formatReleaseNotesRich()` со `SpannableStringBuilder` для чистого отображения заголовков и акцентов без символов `#`, `**` и `---`.

## [v1.6.1-beta] - 2026-11-12

> **⚠️ ВАЖНОЕ ОБЪЯВЛЕНИЕ (СТАТУС BETA):** Данный выпуск является тестовой **BETA-версией**. В процессе её использования могут встречаться ошибки и недочёты, в том числе в функциях, которые ранее работали стабильно. Механизм автоматического отката на предыдущие стабильные версии по воздуху (OTA) в настоящий момент проходит открытое тестирование и ещё не проверен на всех моделях устройств. Если вам потребуется гарантированно вернуться на более раннюю стабильную версию, необходимо вручную удалить текущее приложение с устройства и заново скачать и установить APK-файл нужной версии (как при первой установке).

### Added
- **Архив версий и механизм отката ПО (Version Rollback / Downgrade)**:
  - В `AppUpdateManager` и главное меню приложения добавлен раздел **«Архив версий и откат ПО»**, загружающий до 50 опубликованных релизов с GitHub (`releases?per_page=50`).
  - Реализована полноценная поддержка SemVer с предрелизами (суффикс `-beta` корректно считается ниже стабильного релиза `1.6.1`).
  - Реализовано автоматическое резервное копирование (Zero Data Loss) с принудительным сбросом WAL-журнала (`PRAGMA wal_checkpoint(FULL)`) базы данных SQLite (`yandex_books_lite.db`), OAuth-токена и настроек шрифта в общую директорию `/sdcard/Books/YandexBooks/backup/` перед откатом, при паузе (с троттлингом раз в 5 минут) и при выходе (`DatabaseHelper.exportBackupToPublicStorage()`).
  - При первом запуске после переустановки более старой версии метод `DatabaseHelper.restoreBackupFromPublicStorageIfNeeded()` (с корректной отложенной обработкой после ответа на runtime-разрешение памяти `onRequestPermissionsResult`) автоматически восстанавливает сессию, книги и прогресс чтения, а `DatabaseHelper.onDowngrade()` гарантирует работу без падений при понижении версии схемы.
- **Полная совместимость с Android 7–14 (Onyx Boox Go 10.3, Bigme B6 и др.)**:
  - В `AndroidManifest.xml` и `app/build.gradle` параметр `targetSdkVersion` повышен с `19` до **`28`** (при сохранении `minSdkVersion="17"` для Android 4.2.2 Darwin 1). Устранена блокировка установщика Android 14 (`INSTALL_FAILED_DEPRECATED_SDK_VERSION`).
  - Добавлен нуль-зависимый `LocalFileProvider` (`com.onyx.yandexbooks.fileprovider`) с поддержкой `content://` URI, благодаря чему устранено исключение `FileUriExposedException` на Android 7–14 при OTA-установке APK и передаче EPUB во внешние приложения.
  - В `build_apk.sh` активирована тройная подпись **APK Signature Scheme v1 + v2 + v3** (`--v3-signing-enabled true`).
  - В `AppUpdateManager.resolveWritableDownloadDir()` добавлен выбор гарантированно доступной на запись директории для скачивания APK на Android 10–14.
- **Прямое переключение и интеграция с AlReader и NeoReader**:
  - Верхний переключатель режима чтения теперь работает по циклу: **`Lite`** $\to$ **`NeoReader`** $\to$ **`AlReader`** $\to$ **`Выбор`** (долгое нажатие открывает окно выбора).
  - В карточку книги («О книге») добавлена отдельная прямая кнопка **`[ AlReader ]`** рядом с `[ NeoReader ]` и `[ Ридер Lite ]`.
  - В `CacheManager` реализовано точное определение установленных пакетов AlReader (включая `com.neverland.alreaderxpro`) и NeoReader (`cn.onyxsdk.neoreader` и др.) через `PackageManager.queryIntentActivities`; при отсутствии AlReader приложение не подменяет его скрытно на NeoReader, а открывает системный диалог выбора.
  - Убран лишний сетевой запрос при наличии уже скачанного EPUB во внутреннем кэше; в `CacheManager.openInSystemReader` и `MainActivity.openInExternalReaderWithMode` добавлен автоматический откат на `LocalFileProvider` (`content://` URI с `FLAG_GRANT_READ_URI_PERMISSION`) при работе из внутреннего кэша или ошибке открытия `/sdcard/` на Android 7–14.
- **Эргономика тап-зон «Для левшей» и расширенный статус-бар в ридере**:
  - В настройки «Формат $\to$ Вид» добавлен переключатель **«Зоны касания экрана»**: `Стандарт`, `Для левшей` (левый край: верхние 30% и нижние 30% листают **Вперед**, центральные 40% слева листают **Назад**) и `Верх/Низ`.
  - В нижнем колонтитуле `ReaderCanvasView` слева выводятся время и заряд (`16:22 • 97%`), а справа — адаптивный вывод страницы главы, всей книги и процента с компактным режимом для узких экранов без наложения.

### Fixed
- **Устранение обрезки кнопок `Чита...` / `О кни...` и масштабирование на 10.3" экранах (Onyx Boox Go 10.3)**:
  - В `item_book.xml` жесткая ширина кнопок `64dp` заменена на `wrap_content` (`minWidth="74dp"`, отступы `10dp`), добавлено `android:ellipsize="end"` для заголовка в `activity_main.xml`.
  - В `AppSettings` и `UiScaleHelper` добавлены масштабы **`180%`** и **`200%`**.
  - Главное меню (`MainActivity.showMainMenuDialog`) помещено в `EinkScrollView` (для прокрутки на любых масштабах до 200%), добавлен крестик **`[ X ]`** в шапку, а внизу расположены две однозначные кнопки — **`[ Свернуть меню ]`** и **`[ Выйти из ПО ]`**.
- **Исправление парсинга многотомников и омнибусов EPUB («Всадники Перна» 4-в-1)**:
  - В `EpubParser.java` исправлена нормализация путей и сопоставление `findSpineIndex()` (предотвращено чтение якорных смещений одного тома из главы первого тома) и коллизия одноименных файлов из разных подпапок.
  - Расширено формирование составных заголовков вложенных глав (`Книга 4 • Глава 17`, `Prologue`, `Epilogue`, `Part`) с указанием тома.
  - В `ReaderActivity.findActiveTocTitle()` обеспечен монотонный поиск позиции `(spineIndex, charOffset)` без преждевременного обрыва; устранена излишняя обрезка вмещающихся заголовков в `ReaderCanvasView.onDraw()`.

## [v1.6.0] - 2026-11-01

### Added
- **Первый официальный стабильный релиз проекта (Stable Release)**:
  - Успешно завершен цикл открытого бета-тестирования `v1.5.11-beta` – `v1.5.20-beta`.
  - Удалены все плашки предварительного выпуска (Beta Notice) из интерфейса главного меню (`MainActivity`) и конфигурационных манифестов.
  - Присвоен стабильный номер версии `1.6.0` (versionCode `54`).
- **Сквозная архитектурная интеграция и стабилизация всех модулей**:
  - Аппаратный E-Ink стек Onyx Boox SDK (режим Regal, глубокая очистка GC16, двухканальная подсветка CTM).
  - Аппаратные боковые клавиши перелистывания (скан-коды 92/93, 104/109, полное подавление системного окна `VolumePanel` через ранний перехват `dispatchKeyEvent`).
  - Сетевой протокол облачной синхронизации «Яндекс Книги» на базе Apollo GraphQL v3 и адресации EPUB 3 CFI (`/6/spine!/4/elem:0`) с защитой от сдвига обложки `ch_0_cover`.
  - Сенсорная эргономика Full-Row Clickable Targets для экранов Carta Plus 300 DPI (Onyx Boox Darwin 7) с полным исключением утечек тач-событий на холст ридера.
  - Отказоустойчивая база данных SQLite v8 с самовосстановлением схемы `ensureSchemaMigration()` в `onOpen()` и 100% изоляцией UI потока.
  - Бесперебойная доставка обновлений по воздуху (мульти-стратегия поиска в GitHub Releases, CDN-манифест `version.json`, приемник событий сети `ConnectivityReceiver`, обход `FileUriExposedException` на Android 7–11).
- **Автотест `[ТЕСТ 47]` в `tools/verify_core_logic.py`**:
  - Комплексная проверка чистого стабильного статуса релиза, валидация бинарного APK-дистрибутива, проверка контрольных сумм в `SHA256SUMS` и `version.json`, сквозной аудит всех архитектурных вех эволюции v1.5.8 -> v1.6.0.

## [v1.5.20-beta] - 2026-11-01

### Fixed
- **Устранение аварийного завершения приложения («В приложении Яндекс книги произошла ошибка») при перелистывании страниц**:
  - Локализована и устранена фундаментальная причина сбоя: при листании страниц (как тапом по экрану, так и физическими боковыми кнопками корпуса ридера) флаг взаимодействия `userHasInteracted` переключался в `true`, и метод `saveProgress()` вызывал запись в таблицу SQLite `progress` с колонкой `cfi`. В версиях с `v1.5.15-beta` по `v1.5.19-beta` из-за вызова `ALTER TABLE` до создания таблицы в `createTables` и отсутствия инкремента `DATABASE_VERSION`, на устройствах отсутствовала колонка `cfi`, что приводило к выбросу `SQLiteException` в главном UI потоке.
  - В `DatabaseHelper.java` версия базы данных инкрементирована до `DATABASE_VERSION = 8`.
  - Все таблицы (`progress`, `sync_queue`, `books`, `bookmarks`) теперь создаются с полным набором актуальных колонок (`document_uuid TEXT`, `cfi TEXT`, `created_at INTEGER`, `timestamp INTEGER`).
  - Внедрен механизм **самовосстановления схемы (Self-Healing Schema Auto-Migration)**: в `onOpen()`, `onCreate()` и `onUpgrade()` вызывается метод `ensureSchemaMigration()`, динамически накатывающий недостающие поля без потери данных пользователя.
  - Методы `saveProgress()` и `enqueueOfflineProgress()` в `DatabaseHelper` защищены fallback-механизмом: при возникновении ошибки структуры БД схема автоматически обновляется и повторно фиксирует прогресс.
- **Тотальная изоляция UI потока ридера (Crash-Proof UI Thread)**:
  - В `ReaderActivity.java` методы `saveProgress()`, `renderCurrentPage()`, `flipPageForward()`, `flipPageBackward()`, `autoSaveRunnable` и `dispatchKeyEvent()` полностью изолированы защитными блоками `try-catch (Throwable t)`.
  - Ошибки записи в БД или сбои сетевой очереди больше ни при каких обстоятельствах не могут привести к аварийному завершению работы приложения.
- **Защита менеджера синхронизации `SyncManager.java`**:
  - Метод `saveAndSyncProgress()` обернут в защитный блок, предотвращающий падение приложения при кратковременных сбоях SQLite или сетевого стека.

### Added
- **Автотест `[ТЕСТ 46]` в `tools/verify_core_logic.py`**:
  - Физическая in-memory симуляция SQLite схемы, валидация DDL колонок `cfi` и `document_uuid`, проверка авто-миграции поврежденной схемы, проверка try-catch изоляции всех методов листания и прогресса, а также верификация версионирования `v1.5.20-beta` (versionCode 53).

## [v1.5.19-beta] - 2026-11-01

### Fixed
- **Бесперебойная доставка обновлений по воздуху (OTA) на электронные книги**:
  - Устранена фундаментальная причина, из-за которой новые версии не доставлялись по воздуху: GitHub API эндпоинт `/releases/latest` полностью игнорировал предрелизы и бета-сборки (`--prerelease`), возвращая устаревшие данные.
  - В `AppUpdateManager` реализован **мульти-стратегический поиск версий**:
    1. Первичный запрос к `releases?per_page=10` с парсингом всех доступных версий и выбором наивысшего SemVer с валидным APK-дистрибутивом.
    2. Надежный fallback на прямой статический CDN-манифест `version.json` на `raw.githubusercontent.com` (без лимитов запросов GitHub API).
    3. Дополнительный fallback на `/releases/latest`.
  - Устранено падение установщика на Android 7.0+ (Onyx Boox Darwin 7, Livingstone, Leaf, Page, Nova, Note): в `AppUpdateManager.installApk` добавлен безопасный обход `FileUriExposedException` через отключение строгой политики StrictMode и флаг `FLAG_GRANT_READ_URI_PERMISSION`.
  - Реализован отказоустойчивый выбор директории для загрузки APK (`DIRECTORY_DOWNLOADS` -> `getExternalFilesDir` -> `/sdcard/Download`).

### Added
- **Автоматическое обнаружение обновлений при подключении Wi-Fi**:
  - В `MainActivity` внедрен динамический приемник событий сети `ConnectivityManager.CONNECTIVITY_ACTION`. На электронных книгах E-Ink, где Wi-Fi отключается в спящем режиме для экономии батареи, при включении беспроводной сети автоматически запускается фоновая проверка обновлений и синхронизация очереди чтения.
  - Добавлена проверка обновлений в `MainActivity.onResume` при наличии подключения к интернету.
- **Поддержка современных версий Android (Android 8/9/10/11)**:
  - В `AndroidManifest.xml` добавлено системное разрешение `android.permission.REQUEST_INSTALL_PACKAGES`, необходимое для запуска диалога обновления на Android 8.0+.
- **Автотест `[ТЕСТ 45]` в `tools/verify_core_logic.py`**:
  - Комплексная валидация мульти-стратегического парсинга релизов (`parseReleaseFromJson`, `version.json`, assets), проверки сетевого ресивера `CONNECTIVITY_ACTION`, разрешения `REQUEST_INSTALL_PACKAGES`, обхода StrictMode и версионирования `v1.5.19-beta` (versionCode 52).

## [v1.5.18-beta] - 2026-11-01

### Fixed
- **Устранение ложных срабатываний и промахов по кнопкам на экранах высокой плотности (Onyx Boox Darwin 7 Carta Plus 300 DPI)**:
  - Решена проблема случайного срабатывания кнопок в панели настроек встроенного ридера (включая переключение жирности текста, переносов слов и шрифтов), когда пользователю приходилось нажимать до 10 раз из-за критически малого размера элементов (28dp).
  - Устранена утечка тач-событий на `readerCanvas`: контейнерам `reader_top_bar`, `reader_bottom_bar`, `reader_format_panel` и подвкладкам явно заданы свойства `android:clickable="true"` и `android:focusable="true"`. Ранее нажатия, попадавшие в паддинги или мимо крошечных кнопок, пробивали нижний слой и ошибочно закрывали меню или листали страницу.
  - Внедрена архитектура **Full-Row Clickable Targets**: теперь вся строка настройки (например, вся полоса «Жирность текста» или «Переносы слов») является единой зоной нажатия. Нажатие на текстовую метку, кнопку или любое пространство строки мгновенно активирует переключатель.

### Changed
- **Эргономическое увеличение зон касания интерфейса (Touch Targets)**:
  - Высота строк настроек формата увеличена с 32dp до 42dp.
  - Высота кнопок увеличена с 28dp до 36dp (с гарантированным `minHeight="36dp"` вместо `0dp`).
  - Увеличены кнопки перелистывания глав (`btn_prev_chapter`/`btn_next_chapter` до 48x36dp), слайдера страниц (`btn_slider_page_back`/`btn_slider_page_forward` до 44x36dp) и размера шрифта (`btn_font_decrease`/`btn_font_increase` до 44x36dp).
  - Высота вкладок нижнего меню увеличена до 44dp, подвкладок формата — до 40dp, кнопок верхней панели — до 38dp.
  - В диалоге прогресса чтения кнопки «Синхронизировать» и «Закрыть» увеличены до 42dp и 40dp соответственно.

### Added
- **Автотест `[ТЕСТ 44]` в `tools/verify_core_logic.py`**:
  - Полная валидация защиты от утечки тач-событий (`clickable="true"` / `focusable="true"` на всех контейнерах), контракта размеров строк и кнопок (>= 36-42dp), работы `setupRowClick` и версионирования `v1.5.18-beta` (versionCode 51).

## [v1.5.17-beta] - 2026-11-01

### Fixed
- **Исправление работы боковых аппаратных кнопок листания и устранение всплывающего ползунка громкости (VolumePanel)**:
  - В `ReaderActivity` и `MainActivity` внедрен ранний перехват оконных событий через `dispatchKeyEvent(KeyEvent event)`, перехватывающий аппаратные клавиши до уровня `PhoneWindow`.
  - Устранена ошибка версий `v1.5.15-beta` и `v1.5.16-beta`, из-за которой при нажатии на физические боковые кнопки корпуса устройства (`KEYCODE_VOLUME_DOWN` 25 / `KEYCODE_VOLUME_UP` 24) на экран выводилось системное окно регулировки громкости, перехватывающее фокус и блокирующее перелистывание страниц.
  - Добавлен вызов `event.startTracking()` при первом нажатии (`repeatCount == 0`), что восстановило работу долгого нажатия физических кнопок для принудительного глубокого обновления E-Ink экрана (`applyGCOnce`).
  - Во всех всплывающих диалогах (`showFontDialog`, `showTocDialog`, `showProgressDialog`, `EinkNotice.showConfirm`) обработка кнопок переведена на фасад `HardwareKeyHandler.isPageKey`, предотвращая утечку событий в аудиосервер Android.
  - В `HardwareKeyHandler` вызов `event.getScanCode()` защищен от возможных исключений на нестандартных прошивках.

### Added
- **Постраничная навигация по полкам библиотеки боковыми кнопками (`MainActivity.dispatchKeyEvent`)**:
  - На главном экране электронного ридера физические клавиши корпуса теперь листают списки полок (`scrollShelfBy(3)` / `scrollShelfBy(-3)`) без активации звукового меню.
- **Автотест `[ТЕСТ 43]` в `tools/verify_core_logic.py`**:
  - Комплексная валидация раннего перехвата `dispatchKeyEvent`, подавления `VolumePanel`, работы `startTracking()`, защиты от дребезга и версионирования `v1.5.17-beta` (versionCode 50).

## [v1.5.16-beta] - 2026-11-01

### Added
- **Аппаратная интеграция с Onyx Boox SDK (2026)**:
  - Поддержка аппаратных скан-кодов боковых кнопок листания ридера (`92` — назад, `93` — вперед) в `HardwareKeyHandler` с подавлением ложного автоповтора при удержании.
  - Внедрение класса `EpdController` с методами `isOnyxDevice()`, `enableRegalMode(View view)`, `applyGCOnce(View view)` и `setFrontlight(Context context, int cold, int warm)` с архитектурой Graceful Degradation через рефлексию (безопасно для сторонних Android-устройств и эмуляторов).
  - Активация аппаратного режима Regal (`EpdController.enableRegalMode(readerCanvas)`) в `ReaderActivity.onResume()` для устранения остаточных артефактов E-Ink без мерцания экрана.
  - Автоматический вызов глубокого обновления E-Ink экрана `EpdController.applyGCOnce(readerCanvas)` в `ReaderActivity.forceEpdRefresh()`.
- **Защита от случайного отката прогресса и умное разрешение конфликтов (Multi-Device Conflict Resolution)**:
  - Реализация алгоритма Last-Write-Wins (LWW) с валидацией направления прогресса на основе Blueprint Яндекс Книг (`YANDEX_BOOKS_ONYX_SYNC_REPORT.md`).
  - При обнаружении на другом устройстве более ранней позиции ридер не откатывает чтение назад автоматически, а запрашивает подтверждение через высококонтрастный диалог `EinkNotice.showConfirm` («Откатиться» / «Остаться»).
  - При обнаружении дальней позиции чтения во время активного сеанса ридер предлагает бесшовный переход («Перейти» / «Остаться»). При отказе от перехода текущий прогресс ридера отправляется на сервер.
- **Автотест `[ТЕСТ 42]` в `tools/verify_core_logic.py`**:
  - Полная верификация скан-кодов 92/93, методов `EpdController`, Regal режима в `onResume`, одиночного `applyGCOnce`, диалогов `showConfirm` и версионирования `v1.5.16-beta` (versionCode 49).

### Changed
- **Устранение сдвига на +1 главу при наличии искусственной обложки EPUB (`ch_0_cover`)**:
  - Внедрена сквозная трансляция `chapterIndexToSpineIndex` и `spineIndexToChapterIndex` в `ReaderActivity` для идеального соответствия структуры EPUB-манифеста в облаке и ридере.
- **Оптимизация порога синхронизации дельты прогресса**:
  - Снижен блокирующий порог дельты в `DatabaseHelper` и `ReaderActivity`, что гарантирует мгновенную фиксацию даже коротких сеансов чтения со смартфона.

## [v1.5.15-beta] - 2026-11-01

### Added
- **Двусторонняя синхронизация через официальный GraphQL EPUB 3 CFI (`GetTextbookProgress` & `ProgressUpdated`)**:
  - В `YandexBooksApiClient` внедрены запросы официального шлюза Яндекс Книг (`https://books.yandex.ru/node-api/p/p-graphql/`) с обязательным заголовком `Apollo-Require-Preflight: true`.
  - Реализованы алгоритмы `generateCfi(chapterIndex, paragraphIndex)`, `generateCfiEnd` и `parseCfiPosition(cfi)` для точного маппинга EPUB CFI селекторов (`/6/N!/4/M:0`).
  - Добавлена передача `documentUuid`, `sessionId`, `timezoneId` и `readAt` в формате ISO 8601 (с сохранением совместимости с Android 4.2.2 Jelly Bean API 17).
- **Точная абзацная навигация во встроенном ридере**:
  - В `ReaderActivity` добавлены методы `calculateCurrentParagraphIndex()`, `findParagraphOffset(rawText, targetParagraph)` и `loadChapterAtParagraph(chapterIndex, targetParagraph)`.
  - При сохранении прогресса (`saveProgress`) вычисляется точный абзац и генерируется CFI для передачи на смартфон.
  - При применении прогресса из облака (`applyCloudProgressIfNewer`) и первичном открытии (`resolveInitialPositionAndOpen`) ридер переходит ровно к тому абзацу, где читал пользователь на смартфоне.
- **Автотест `[ТЕСТ 41]` в `tools/verify_core_logic.py`**:
  - Полная верификация математической модели EPUB CFI, сетевых контрактов GraphQL, миграций `DatabaseHelper`, абзацной навигации `ReaderActivity`, фонового обновления `MainActivity.onResume` и версионирования v1.5.15-beta (versionCode 48).

### Changed
- **Фоновое обновление библиотеки при возврате на главный экран (`MainActivity.onResume`)**:
  - При возврате из режима чтения или внешних экранов в фоне вызывается `loadBooks(currentShelf)`, чтобы только что начатые на смартфоне книги появлялись на ридере сразу без перезапуска приложения и без мерцания индикатора загрузки.
- **Поддержка миграций `document_uuid` и `cfi` в SQLite (`DatabaseHelper`)**:
  - Таблицы `books`, `progress` и `sync_queue` дополнены колонками `document_uuid` и `cfi` для сквозного сохранения и офлайн-синхронизации точной позиции чтения.

### Fixed
- **Устранена проблема сброса книги на первую страницу при открытии на смартфоне**:
  - Смартфон теперь получает точный EPUB CFI текущего абзаца ридера через GraphQL `ProgressUpdated`, благодаря чему открывает именно то место, где остановился пользователь на ридере.
- **Устранена задержка появления начатых на смартфоне книг в разделе «Читаю»**:
  - В `parseBookFromCard` и `DatabaseHelper.saveOrUpdateBookInternal` книги с ненулевым прогрессом (`0.0 < percent < 99.0`) гарантированно определяются на полку `"reading"` («Читаю»), даже если на сервере карточка имела статус `"want_to_read"`.

## [v1.5.14-beta] - 2026-11-01

### Added
- **Высококонтрастные диалоги подтверждения `EinkNotice.showConfirm`**:
  - Все системные окна подтверждения («Выйти из аккаунта», «Удалить файл», «Сбросить чтение», «Убрать с полки», «Нет подключения к интернету») переведены на единый E-Ink компонент `EinkNotice.showConfirm` без серого дизеринга фона (`FLAG_DIM_BEHIND` отключен).
- **Автотест `[ТЕСТ 40]` в `tools/verify_core_logic.py`**:
  - Верификация отсутствия гонки стартового сохранения в `ReaderActivity`, точного маппинга главы по проценту со смартфона, сохранения текущей полки при скачивании и полной очистки очереди при сбросе прогресса.

### Changed
- **Двухэтапная синхронизация по кнопке «Синхронизация» в главном меню**:
  - Сначала выполняется гарантированная выгрузка офлайн-очереди на сервер (`SyncManager.flushOfflineQueue`), а сразу после завершения — загрузка свежих полок и прогресса со смартфона (`loadBooks`).
- **Независимое скачивание книг в память (`ensureBookSavedForDownload`)**:
  - Нажатие кнопки «Скачать» в карточке книги (а также фоновое пакетное скачивание полки) сохраняет книгу на её текущей полке (например, «В планах») без принудительного переноса в раздел «Читаю». Перевод в «Читаю» происходит именно при открытии книги для чтения.

### Fixed
- **Устранена гонка стартового сохранения в `ReaderActivity.renderCurrentPage()`**:
  - Убран преждевременный вызов `saveProgress()` при первой отрисовке страницы до листания пользователем (`!userHasInteracted`), который конкурировал с сетевым запросом `getReadingProgress()` и мог перезаписать облачный прогресс со смартфона стартовой позицией 1-й страницы.
- **Точный переход на главу и страницу при чтении со смартфона (`DatabaseHelper` и `ReaderActivity`)**:
  - В `DatabaseHelper.saveOrUpdateBookInternal` и `syncInitialCloudProgress` при получении нового глобального процента со смартфона сбрасывается устаревший локальный индекс главы, а в `ReaderActivity.resolveInitialPositionAndOpen()` и `applyCloudProgressIfNewer()` позиция чтения точно вычисляется по взвешенной длине глав книги.
- **Целостность сброса прогресса (`resetBookProgressAndMoveToPlans` и `DatabaseHelper.resetReadingProgress`)**:
  - Устранен повторный вызов `sendReadingProgress` после сброса, который возвращал статус книги на сервере обратно в `"reading"`.
  - В `resetReadingProgress` добавлена очистка `sync_queue` и фиксация `last_read_timestamp`, чтобы фоновый синк не откатывал сброшенную книгу обратно в «Читаю».

## [v1.5.13-beta] - 2026-10-31

### Added
- **Извлечение и привязка `LibraryCard.uuid` (`extractLibraryCardId`, `findMatchingLibraryCardInArray`, `findLibraryCardUuidForBookSync`)**:
  - Автоматическое извлечение реального идентификатора карточки библиотеки (`card.optString("uuid")`) из ответов `GET /api/v5/profile/library_cards` и сохранение в колонку `books.card_id` (`DatabaseHelper.updateBookCardId`).
  - Строгая фильтрация массива `library_cards` по совпадению `book.uuid == bookUuid` вместо слепого выбора `arr.getJSONObject(0)`.
- **Автотест `[ТЕСТ 39]` в `tools/verify_core_logic.py`**:
  - Проверка сквозной синхронизации `LibraryCard.uuid`, перевода книги из раздела «В планах» в «Читаю» при открытии, защиты от отката полки фоновым синком и конвертации Unix-секунд `updated_at` в миллисекунды.

### Changed
- **Атомарный перевод книги в раздел «Читаю» в облаке и на ридере**:
  - В `YandexBooksApiClient.updateBookShelfState` полка «В планах» маппится в канонический статус Bookmate API v5 `"want_to_read"`.
  - При переводе книги между полками (`updateBookShelfState`) и при отправке прогресса чтения (`sendReadingProgress`) выполняется обновление карточки по её `cardUuid` (`PUT`/`PATCH /profile/library_cards/{cardUuid}`), а если сервер оставил старый статус `"want_to_read"`, автоматически выполняется пересоздание карточки (`DELETE /profile/library_cards/{cardUuid}` + `POST /profile/library_cards` со `state: "reading"`).
  - В `MainActivity.ensureBookOnReadingShelf` при открытии книги (как из списка, так и из окна «О книге») активная вкладка и список немедленно переключаются на раздел «Читаю».
  - В `ReaderActivity` при первом открытии книги сразу фиксируется статус `"reading"` в БД и сохраняется стартовая точка чтения.

### Fixed
- **Полное устранение блокировки синхронизации и неперемещения книг в раздел «Читаю»**:
  - Исправлен баг в `YandexBooksApiClient.extractProgress`, из-за которого условие `(hasLastRead || card.has("library_card"))` блокировало чтение `reading_progress` (`0.0..1.0`) и `updated_at` (Unix-секунды) у 100% карточек из `GET /profile/library_cards`.
  - Исправлена гонка и недостижимое условие `bestLocalTs > effectiveTimestamp` в `DatabaseHelper.saveOrUpdateBookInternal`, из-за которых фоновый `getAllUserBooks()` перезаписывал только что открытую книгу обратно из `"reading"` в `"to_read"`.
  - Исправлен `DatabaseHelper.updateBookShelf` (теперь обновляет `last_read_timestamp`) и `DatabaseHelper.saveProgress` (автоматически переводит `shelf_type` книги в `"reading"` или `"done"`).
  - Исправлен `removeBookFromLibrary` / `executeDeleteLibraryCard`: удаление выполняется по `cardUuid`, а `404` при попытке удаления по `bookUuid` больше не считается ложным успехом.

## [v1.5.12-beta] - 2026-10-31

### Added
- **Высококонтрастные E-Ink уведомления (EinkNotice)**:
  - Разработан компонент `EinkNotice` со статическим методом показа диалоговых окон вместо стоковых системных `Toast`.
  - Уведомления не имеют автоматических таймеров закрытия и ожидают обязательного подтверждения пользователя по кнопке «ОК» («Ознакомился»).
  - Высококонтрастное оформление: сплошной белый фон `#FFFFFF`, четкая черная рамка 2.5dp (`dialog_notice_bg.xml`), разделитель 2dp `#000000`, крупный шрифт заголовка 15sp Bold и текста 13.5sp.
  - Кастомный `EinkScrollView` с ограничением высоты до 55% высоты экрана (`maxHeight`) для гарантированной видимости кнопки «ОК» в портретной и обеих ландшафтных ориентациях.
  - Полное аппаратное обновление E-Ink (`EpdController.requestFullRefresh`) при показе и скрытии уведомлений.
  - Поддержка закрытия уведомлений физическими клавишами Back, Enter, DPAD Center.

### Changed
- **Диалог обновления приложения (AppUpdateManager)**:
  - Фоновая проверка при старте приложения и ручная проверка через главное меню теперь открывают полноценный диалог обновления вместо быстро исчезавшего Toast'а.
  - Отключен флаг затемнения `FLAG_DIM_BEHIND`, устранен серый дизеринг фона на E-Ink.
  - Кнопка «Позже» заменена на «Ознакомился» с сохранением флага сессии `sUpdateNotifiedThisSession` для предотвращения повторных навязчивых показов.
  - Диалог отсутствия обновлений при ручной проверке выводится в виде четкого `EinkNotice` с кнопкой «ОК».
- **Комплексная замена Toast во всех модулях**:
  - Полная ликвидация `Toast.makeText` в `MainActivity`, `ReaderActivity`, `AuthActivity`, `AuthWebViewActivity` и `AppUpdateManager`.
  - Отключение `FLAG_DIM_BEHIND` и применение фона `dialog_notice_bg` во всех диалогах приложения (`showMainMenuDialog`, `showUiScaleDialog`, `showBatchDownloadDialog`, `showBookDetailsDialog`, `showTableOfContentsDialog`, `showProgressDialog`, `showEinkLoadingDialog`).

### Fixed
- **Исчезающие блеклые уведомления на E-Ink**:
  - Устранена проблема полупрозрачных оверлеев системных уведомлений Android, вызывавших грязную серую сетку дизеринга и не читавшихся до момента их автоматического исчезновения.

## [v1.5.11-beta] - 2026-10-31

### Added
- **Масштабирование интерфейса и шрифта приложения (UI & Font Scale)**:
  - Разработано ядро `UiScaleHelper` для масштабирования плотности пикселей (`density`), плотности шрифта (`scaledDensity`, `fontScale`) и экранных метрик (`densityDpi`).
  - Добавлены настройки `KEY_UI_SCALE` в `AppSettings` с пресетами масштабирования: 100%, 115%, 130%, 145%, 160%.
  - В главное меню добавлен модальный диалог выбора масштаба интерфейса с бесшовным перезапуском активности.
  - Поддержка масштабирования во всех экранах приложения (`MainActivity`, `ReaderActivity`, `AuthActivity`, `AuthWebViewActivity`).
- **Прямая синхронизация прогресса из карточки книги**:
  - В диалоге «О книге» отображается признак синхронизации («• Не синхр.») и кнопка мгновенной выгрузки текущей локальной позиции в облако.
- **Маркировка предварительного выпуска**:
  - Индикатор `[BETA]` в шапке главного окна и подробная пометка в главном меню.

### Changed
- **Сквозная синхронизация прогресса офлайн-чтения**:
  - Метод `SyncManager.flushOfflineQueue` переведен на подтвержденное удаление (`onSuccess`): записи из `sync_queue` не стираются вслепую при отсутствии интернета, а гарантированно сохраняются до восстановления соединения.
  - Добавлен метод `DatabaseHelper.getUnsyncedProgressList()`, объединяющий `sync_queue` и несинхронизированные записи `progress` (`is_synced == 0`).
  - Дедупликация очереди `sync_queue` по `book_uuid` в `enqueueOfflineProgress`.

### Fixed
- **Синхронизация книг, прочитанных офлайн, со смартфоном**:
  - Устранена ошибка, из-за которой книги, прочитанные при выключенном Wi-Fi, не синхронизировали место чтения в мобильное приложение Яндекс Книг на смартфоне.
  - Автоматический запуск выгрузки накопившейся офлайн-очереди в `MainActivity.onResume()` и `loadBooks()`.
  - Умное определение локального опережения в `saveOrUpdateBookInternal` (`bestLocalPercent > cloudPercent`) с автоматической постановкой в очередь синхронизации.

## [v1.5.10] - 2026-10-31

### Added
- **Режим «Обратный ландшафт» (Reverse Landscape)**:
  - Интеграция `ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE` в ядро настроек `AppSettings` и экран `ReaderActivity`.
  - Циклический переключатель ориентации экрана: «Портрет» $\to$ «Ландшафт» $\to$ «Обр. ландшафт» $\to$ «Портрет».
  - Поворот на 180° относительно базового ландшафта для комфортного удержания любой рукой и удобного чтения при зарядке.
- **Debounced автосохранение прогресса**:
  - Автоматическая отправка прогресса через 2.5 секунды после остановки на странице при листании книги, без задержек UI и без спама облачного API.
  - Мгновенный сброс очереди и очистка фоновых обработчиков в `onPause`, `onDestroy` и `onBackPressed`.

### Changed
- **Bookmate v5 API двусторонний протокол синхронизации**:
  - Полный переход с устаревших эндпоинтов на официальный протокол `PATCH /api/v5/profile/library_cards/bulk` и `POST /api/v5/profile/library_cards`.
  - Формирование расширенного JSON-пакета позиции (`reading_position`, `last_reading_position`, `position`, `chapter`, `paragraph`, `point`, `percent`, `reading_progress`, ISO-8601 даты `updated_at`, `last_read_at`).
  - Перегрузка метода смены полки `updateBookShelfState` с прямой передачей `cardIdHint` для минимизации лишних сетевых вызовов.

### Fixed
- **Двусторонняя синхронизация ридер $\leftrightarrow$ смартфон**:
  - Устранена ошибка, из-за которой чтение в онлайн-режиме на ридере не обновляло прогресс на смартфоне.
  - Добавлена автоматическая подгрузка `card_id` из базы данных SQLite для всех локальных объектов `ReadingProgress` и накопленной офлайн-очереди `getPendingSyncQueue`.
- **Удаление книг с полок («Убрать с полки»)**:
  - Устранена рассинхронизация полок, при которой снятая с полки на ридере книга оставалась в мобильном приложении смартфона.
  - Реализован двухэтапный поиск числового `card.id` с последующим удалением через `DELETE /profile/library_cards/{cardId}` и резервным откреплением через `PATCH` со статусом `state: "none"`.
- **Хранение `card_id` в SQLite**:
  - Автоматическая миграция схемы таблицы `books` через `ALTER TABLE books ADD COLUMN card_id TEXT`.

## [v1.5.9] - 2026-10-31

### Reverse Landscape, Bookmate v5 Cloud Bidirectional Sync & Debounced Progress Auto-Save

- **Режим «Обратный ландшафт» (Reverse Landscape)**:
  - Добавлена ориентация экрана «Обратный ландшафт» (`ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE`, альбомная ориентация с поворотом на 180°).
  - Позволяет комфортно держать ридер любой рукой (как левой, так и правой) без перекрытия кнопок корпуса, а также читать во время зарядки устройства.
  - Реализовано циклическое переключение ориентаций в меню настроек ридера: «Портрет» $\to$ «Ландшафт» $\to$ «Обр. ландшафт» $\to$ «Портрет».
  - Автоматическое адаптивное репагинирование и полноэкранная очистка E-Ink артефактов при любом повороте.
- **Двусторонняя синхронизация прогресса чтения (Bookmate v5 API)**:
  - Устранена критическая проблема, из-за которой позиция чтения на ридере не обновлялась на смартфоне в мобильном приложении Яндекс Книги.
  - Взамен устаревших эндпоинтов `/books/{uuid}/progress`, которые сервер Bookmate отклонял с кодом HTTP 404, внедрены официальные спецификации Bookmate v5 API:
    - Первичная отправка через `PATCH /api/v5/profile/library_cards/bulk` с полным массивом параметров позиции (`last_reading_position`, `reading_position`, `position`, `chapter`, `paragraph`, `point`, `percent`, `reading_progress`).
    - Многоуровневый каскад fallback: `POST /api/v5/profile/library_cards` $\to$ `PATCH /api/v5/profile/library_cards/{id}` $\to$ `PUT /api/v5/profile/library_cards/bulk`.
  - Внедрено debounced автосохранение прогресса во встроенном ридере: при листании страниц через 2.5 секунды после остановки на странице позиция автоматически отправляется в облако Яндекс Книг без спама сервера при быстром пролистывании.
  - Корректная отмена таймеров автосохранения при выходе или переходе в фон (`onPause`, `onDestroy`, `onBackPressed`) с мгновенным сбросом очереди в сеть.
- **Исправление удаления книг с полок («Убрать с полки» синхронно со смартфоном)**:
  - Устранена ошибка, при которой книги, убранные с полки на ридере, оставались в мобильном приложении на смартфоне.
  - Ранее запрос на удаление отправлялся на `DELETE /api/v5/profile/library_cards/{bookUuid}`, где сервер ожидал числовой ID карточки библиотеки (`card.id`), возвращая HTTP 404, который старый код ошибочно считал успешным.
  - Реализован двухэтапный безопасный механизм: определение числового `card.id` из локальной SQLite базы или предварительного запроса `GET /api/v5/profile/library_cards?book_uuid={uuid}`, после чего вызывается `DELETE /api/v5/profile/library_cards/{cardId}` с fallback на открепление книги от полок через `PATCH` со статусом `state: "none"`.
  - При удалении книги на ридере она гарантированно исчезает из полок в приложении на смартфоне.
- **Хранение `card_id` в SQLite и моделях данных**:
  - В таблицу `books` добавлена колонка `card_id TEXT` с автоматической миграцией `ALTER TABLE`.
  - Модели данных `Book` и `ReadingProgress` расширены методами `getLibraryCardId()` и `setLibraryCardId()`.
  - При парсинге карточек из Bookmate API числовой ID карточки сохраняется в локальной базе и передается в запросы синхронизации и удаления.

## [v1.5.8] - 2026-10-24

### Manifest uses-sdk & supports-screens Isolation, Memory Leak Prevention & Universal Dialog Key Suppression

- **Явное объявление `<uses-sdk>` и `<supports-screens>` в `AndroidManifest.xml`**:
  - Ранее при сборке пакета через `aapt` манифест не содержал явных тегов `<uses-sdk>` и `<supports-screens>`, из-за чего бинарный APK распознавался Android OS как устаревший (`targetSdkVersion < 4`).
  - Это приводило к навязыванию системой совместимого режима масштабирования экрана (`supports-any-density: false`) и инъекции неиспользуемого разрешения `READ_PHONE_STATE`.
  - На ридере Darwin 6 (Carta Plus 300 PPI, 1072×1448) и Darwin 1/3/5 (758×1024, density 1.33) это могло вызывать размытие при масштабировании тайлов.
  - Добавлены `<uses-sdk android:minSdkVersion="17" android:targetSdkVersion="19" />` и `<supports-screens android:smallScreens="true" android:normalScreens="true" android:largeScreens="true" android:xlargeScreens="true" android:anyDensity="true" />`.
- **Устранение риска утечки памяти (Memory Leak) в `EinkListView`**:
  - В `EinkListView` реализован метод `onDetachedFromWindow()` с обязательной отменой отложенного колбэка `fullRefreshRunnable` через `mainHandler.removeCallbacks()`.
  - Устранена потенциальная задержка освобождения Activity в памяти ридеров при закрытии диалогов оглавления и закладок.
- **Подавление автоповтора клавиш и всплытия ползунка громкости во всех диалогах `MainActivity`**:
  - В `showMainMenuDialog()` и `showBatchDownloadDialog()` добавлен `dialog.setOnKeyListener()` для перехвата клавиш регулировки громкости и листания.
  - В `MainActivity.onKeyDown()`, `AuthActivity.onKeyDown()` и `AuthWebViewActivity.dispatchKeyEvent()` добавлен барьер против залипания клавиш (`event.getRepeatCount() > 0`), защищающий E-Ink экран от лавинообразных перерисовок при удержании физических кнопок.
- **Безопасная автоконфигурация версии в `build_apk.sh`**:
  - Скрипт сборки теперь считывает актуальную версию напрямую из файла `VERSION` вместо хардкода 1.4.0.

## [v1.5.7] - 2026-10-24

### Fixed: AuthWebViewActivity — Full VolumePanel Suppression via dispatchKeyEvent (Darwin 1)

- **Устранена утечка события `ACTION_UP` для клавиш громкости в окне WebView-авторизации**:
  - В `AuthWebViewActivity` метод `dispatchKeyEvent()` ранее перехватывал `ACTION_DOWN` и возвращал `true` для page/volume-клавиш, но пропускал `ACTION_UP` в `super.dispatchKeyEvent()`.
  - Это приводило к тому, что Android Framework видел «отпускание кнопки громкости» и показывал ползунок регулировки громкости (`VolumePanel`) поверх QR-кода авторизации на Onyx Boox Darwin 1.
  - Исправлено: введён флаг `isPageOrVolume`, который поглощает **оба** события `ACTION_DOWN` и `ACTION_UP` для `KEYCODE_PAGE_DOWN/UP`, `KEYCODE_VOLUME_DOWN/UP`. Скролл выполняется только при `ACTION_DOWN`.
  - Теперь VolumePanel гарантированно не появляется при использовании QR/WebView авторизации на **всех** ридерах Onyx Boox Darwin.

## [v1.5.6] - 2026-10-24

### Multi-Device Orientation Isolation, Adaptive Landscape Dialog Ergonomics & Comprehensive Hardware Matrix Verification
- **Изоляция портретной ориентации библиотечных экранов на бездатчиковых устройствах**:
  - В `AndroidManifest.xml` для `MainActivity`, `AuthActivity` и `AuthWebViewActivity` явно зафиксирован атрибут `android:screenOrientation="portrait"`.
  - Устранена потенциальная утечка альбомной ориентации: на ридерах Onyx Boox Darwin 1, 3, 5 без встроенного акселерометра возврат из альбома в библиотеку или авторизацию гарантированно сохраняет вертикальную ориентацию полок и списков.
- **Адаптивная эргономика модальных диалогов в альбомном режиме (Landscape)**:
  - В `ReaderActivity` внедрено адаптивное ограничение максимальной ширины диалогов: выбора шрифтов (`Math.min(0.92 * width, 580 * density)`), оглавления (`Math.min(0.92 * width, 680 * density)`) и прогресса чтения (`Math.min(0.85 * width, 520 * density)`).
  - Устранено чрезмерное горизонтальное растягивание диалоговых окон на дисплеях шириной 1024 px (Darwin 1/3/5) и 1448 px (Darwin 6 Carta Plus), обеспечивая эстетичные поля и гармоничный баланс верстки.
- **Исчерпывающая 6-факторная матрица автоматизированного тестирования**:
  - Комплексный стенд `test_dual_configuration_matrix.py` расширен до тестирования 6 конфигураций: Darwin 1 Портрет/Ландшафт (758×1024 / 1024×758, API 17), Darwin 3/5 Портрет/Ландшафт (758×1024 / 1024×758, API 19) и Darwin 6 Портрет/Ландшафт (1072×1448 / 1448×1072, API 19).
  - Для каждого устройства и ориентации проверены все 4 режима боковых полей (8, 18, 32, 48px), полная симметрия левого и правого отступов, отсутствие клиппинга текста, 100% вмещение диалогов без прокрутки и корректность рендеринга дневного/ночного режимов.

## [v1.5.5] - 2026-10-24

### Specialized EinkListView, Margin Symmetry with Extra-Narrow (8px), Inglobal Font (Apache 2.0) & Landscape Orientation
- **Специализированный EinkListView для устранения частичной перерисовки при скролле пальцем на Darwin 1**:
  - Создан компонент [`EinkListView`](app/src/main/java/com/onyx/yandexbooks/core/eink/EinkListView.java), наследующий `android.widget.ListView` и решающий проблему частичной перерисовки тайлов 512×512 видеоконтроллера Rockchip RK3026 на Android 4.2.2 Jelly Bean.
  - Все перегрузки `invalidate()`, `invalidate(Rect)`, `invalidate(int, int, int, int)` и `invalidateViews()` принудительно вызывают `getRootView().invalidate(0, 0, width, height)` с границами полного окна.
  - Полностью отключены кэши скроллинга (`scrollingCacheEnabled=false`, `drawingCacheEnabled=false`), overscroll-эффекты и градиенты затухания.
  - Реализован дискретный постраничный скролл `pageScrollEink(boolean down)` для боковых аппаратных кнопок листания и отложенная EPD-очистка экрана (160 мс) по завершении жеста скроллинга пальцем (`ACTION_UP` / `ACTION_CANCEL`).
  - Оглавление ридера (`listChaptersView`), закладки (`listBookmarksView`) и книжная полка (`booksListView`) переведены на `EinkListView`.
- **Исправление геометрии боковых полей и режим «Сверх-узкие (8px)»**:
  - Синхронизированы фактические значения отступов: «Сверх-узкие (8)» — 8 px (максимальная полезная область экрана для комфортного чтения), «Узкие (18)» — 18 px, «Средние (32)» — 32 px (устранено расхождение, ранее в коде возвращалось 28 px), «Широкие (48)» — 48 px (ранее 42 px).
  - Скорректирован порог выравнивания строк по ширине (Justify threshold увеличен с 0.35 до 0.45), устраняющий асимметричные разрывы текста справа при средних и широких полях.
  - Добавлен защитный допуск при округлении координат (`maxAllowedX + 4f`), исключающий ложное отсечение последнего слова строки.
- **Внедрение бесплатного шрифта Inglobal (Apache 2.0)**:
  - Интегрирован высокоразборчивый рубленый шрифт `inglobal.ttf` (лицензия Apache 2.0, дизайнеры А. Кочетов, Д. Давыдов, Е. Юртаев).
  - Зарегистрирован в реестре [`FontHelper`](app/src/main/java/com/onyx/yandexbooks/core/typography/FontHelper.java), расширив выбор до 8 гарнитур (Literata, Charis SIL, PT Serif, PT Sans, Inglobal, Системный Serif, Системный Sans, Моноширинный).
  - Диалог выбора шрифта сохранен в сверхкомпактной Zero-Scroll архитектуре (~380dp) с полной поддержкой листания физическими кнопками.
- **Поддержка альбомной (ландшафтной) ориентации экрана**:
  - В меню ридера (подвкладка «Между строк») добавлен переключатель ориентации «Портрет» / «Ландшафт».
  - Настройка сохраняется в `AppSettings.KEY_ORIENTATION`.
  - Реализована динамическая адаптивная перепагинация текущей главы через `OnCanvasSizeChangeListener` и `onConfigurationChanged()`.

## [v1.5.4] - 2026-10-17

### Zero-Scroll Architecture for Font Dialog, Complete Volume Slider Suppression & Full Window Invalidation
- **Полное устранение появления системного ползунка громкости при использовании боковых кнопок листания**:
  - В диалоге выбора шрифта (`showFontSelectionDialog`), оглавлении (`showTocDialog`), карточке книги (`showBookDetailsDialog`), окне обновления (`AppUpdateManager`) и прогрессе чтения (`showProgressDialog`) обработчик `dialog.setOnKeyListener` теперь перехватывает и безусловно возвращает `true` как для `KeyEvent.ACTION_DOWN`, так и для `KeyEvent.ACTION_UP` для всех кодов клавиш `KEYCODE_VOLUME_DOWN`, `KEYCODE_VOLUME_UP`, `KEYCODE_PAGE_DOWN`, `KEYCODE_PAGE_UP`.
  - В `ReaderActivity`, `MainActivity`, `AuthActivity` и `AuthWebViewActivity` добавлены обязательные переопределения `onKeyUp()`, а в [`HardwareKeyHandler`](app/src/main/java/com/onyx/yandexbooks/core/eink/HardwareKeyHandler.java) реализован метод `handleKeyUp()`. Это гарантирует, что события отпускания физических клавиш больше никогда не передаются в системный `VolumePanel` Android.
- **Архитектура диалога выбора шрифта без прокрутки (Zero-Scroll E-Ink Architecture)**:
  - Устранена первопричина артефактов на Onyx Boox Darwin 1 (Android 4.2.2 Jelly Bean): контейнер `EinkScrollView` полностью удален из диалога выбора шрифта.
  - Все 7 встроенных E-Ink шрифтов (Literata, Charis SIL, PT Serif, PT Sans, Системный Serif, Системный Sans, Моноширинный) переведены на сверхкомпактный однострочный формат высотой всего 36dp с отображением названия в собственной гарнитуре, радио-меткой `●`/`○` и компактным описанием.
  - Высота всего окна диалога составляет ~370dp (менее 50% высоты экрана Darwin 1), благодаря чему диалог целиком помещается на дисплее с огромным запасом по высоте без какой-либо прокрутки (`mScrollY` строго равен 0).
  - Добавлена аппаратная навигация: нажатия физических кнопок листания/громкости в диалоге перемещают фокус выбора по списку шрифтов вверх/вниз без скроллинга, а нажатие центральной кнопки или тап по экрану мгновенно применяет выбранный шрифт.
- **Принудительная полноэкранная инвалидация для прокручиваемых контейнеров (Rockchip RK3026 Hardware Blit Fix)**:
  - Выявлен аппаратный сбой 2D-растеризатора Rockchip RK3026 (Darwin 1) в режиме `android:hardwareAccelerated="false"`: при передаче частичного прямоугольника (`Surface.lockCanvas(dirtyRect)`) драйвер RGA обновляет только первый тайл 512×512 в левом верхнем углу, оставляя остальную область экрана неперерисованной.
  - В [`EinkScrollView`](app/src/main/java/com/onyx/yandexbooks/core/eink/EinkScrollView.java) и [`EinkWebView`](app/src/main/java/com/onyx/yandexbooks/core/eink/EinkWebView.java) все вызовы `invalidate()`, `invalidate(Rect)` и `invalidate(l, t, r, b)` теперь принудительно вызывают `getRootView().invalidate(0, 0, width, height)` с координатами полного окна, заставляя SurfaceFlinger и контроллер экрана выполнять полное бесшовное обновление всей поверхности кадра.
  - В `EinkScrollView.onTouchEvent` добавлена проверка высоты содержимого: если дочерний макет целиком помещается на экране (как на экране авторизации `AuthActivity`), прокрутка блокируется, предотвращая паразитный сдвиг `mScrollY`.

## [v1.5.3] - 2026-10-11

### Fix Android 4.2.2 Jelly Bean (Onyx Darwin 1) Scroll Dirty-Rect Tearing, WebView Barcode Screen & Full API 17 Audit
- **Устранение бага частичной перерисовки только верхнего левого угла при прокрутке на Onyx Darwin 1 (Android 4.2.2, API 17)**:
  - Выявлена и устранена фундаментальная ошибка графической подсистемы Android 4.1/4.2 (`API 16/17`) при отключенном аппаратном ускорении (`android:hardwareAccelerated="false"`): стандартный метод `View.invalidate()` вычисляет грязный прямоугольник со смещением `(-mScrollX, -mScrollY, width - mScrollX, height - mScrollY)`, который при пересечении в `ViewGroup.invalidateChildInParent` обрезается до верхнего левого угла `[0, 0, width - mScrollX, height - mScrollY]`, оставляя остальную часть экрана неперерисованной («мешанина» из старых и новых кадров).
  - Разработаны специализированные E-Ink контейнеры [`EinkScrollView`](app/src/main/java/com/onyx/yandexbooks/core/eink/EinkScrollView.java) и [`EinkWebView`](app/src/main/java/com/onyx/yandexbooks/core/eink/EinkWebView.java), переопределяющие все перегрузки `invalidate()`, `onScrollChanged()`, `computeScroll()`, `onOverScrolled()` и `onTouchEvent()` с передачей компенсированных координат `(scrollX, scrollY, scrollX + width, scrollY + height)` и принудительным расширением `ViewRootImpl.mDirty` на весь корневой `DecorView`.
  - В [`EpdController`](app/src/main/java/com/onyx/yandexbooks/core/eink/EpdController.java) добавлены рекурсивная инвалидация дерева `invalidateViewTree()`, конфигуратор `configureEinkListView()` (отключение `scrollingCache`, `drawingCache`, `EdgeEffect` overscroll и градиентов затухания) и прямая рефлексивная поддержка драйвера контроллера экрана Rockchip RK3026 (`android.view.View$EINK_MODE.EPD_FULL` → `View.requestEpdMode`) для Onyx Boox Darwin 1.
- **Исправление экрана авторизации и считывания QR/штрих-кода (`AuthWebViewActivity` & `AuthActivity`)**:
  - Устранен конфликт промежуточного буфера `LAYER_TYPE_SOFTWARE` в `WebView` при прокрутке на Android 4.2.2 (переведен в `LAYER_TYPE_NONE` при глобальном софтверном рендеринге окна).
  - Исправлен циклический вызов `qr.scrollIntoView(...)` каждые 1.5 секунды, который на движке `AppleWebKit/534.30` (Android 4.2.2) сбрасывал пользовательскую прокрутку и вызывал частичную инвалидацию тайлов; центрирование QR-кода теперь выполняется строго однократно при загрузке (`data-eink-centered`).
  - Добавлена поддержка дискретного полистового перелистывания (`pageScrollEink`) боковыми аппаратными кнопками ридера во всех прокручиваемых окнах и диалогах (выбор шрифта, окно QR/браузера авторизации, оглавление и закладки, карточка книги, окно обновления).
- **Компактная компоновка диалога выбора шрифта и 100% чистота байткода `classes.dex` под API 17**:
  - Карточки 7 встроенных E-Ink шрифтов в `showFontSelectionDialog()` переведены на компактный двухстрочный макет, благодаря чему все 7 гарнитур полностью помещаются на один экран (758×1024 и 1072×1448) даже без необходимости прокрутки.
  - Ликвидированы все оставшиеся ссылки на методы API 19 в `classes.dex` (`WebView.evaluateJavascript`, `Throwable.addSuppressed` / `AutoCloseable` на `ZipFile`): теперь в байткоде APK ровно 0 вызовов методов выше API 17.

## [v1.5.2] - 2026-10-09

### Fix Android 4.2.2 Jelly Bean (Onyx Darwin 1) EPUB Extraction & Full Backward Compatibility
- **Устранение критической ошибки «Не удалось извлечь текст из книги» на Onyx Darwin 1**:
  - Ликвидирована несовместимость с Android 4.2.2 Jelly Bean (API 17): класс `java.nio.charset.StandardCharsets` был добавлен в Android только в API 19 (Android 4.4 KitKat).
  - При обращении к `StandardCharsets.UTF_8` в методе `EpubParser.readStreamToString()` и дисковом кэше `CacheManager` виртуальная машина Dalvik на устройствах с Android 4.2.2 выбрасывала исключение `NoClassDefFoundError: java.nio.charset.StandardCharsets`.
  - Все вызовы `StandardCharsets.UTF_8` переведены на универсальную строковую кодировку `"UTF-8"`, поддерживаемую всеми версиями Android начиная с API 1.
  - Теперь парсинг и чтение книг гарантированно работают на Onyx Darwin 1 (C67ML Carta), Darwin 2, Darwin 3, Vasco da Gama, Magellan и любых других устройствах с Android 4.2–4.4.
- **Автоматическое восстановление уже скачанных книг**:
  - При обновлении до версии 1.5.2 ранее сохраненные EPUB-файлы книг мгновенно парсятся и открываются при нажатии «Читать» без необходимости повторного скачивания из сети.

## [v1.5.1] - 2026-10-07

### High-Precision E-Ink Font Hinting, Download Connection Leak Prevention & Universal Documentation
- **Ликвидация зависаний при скачивании книг (Socket & Connection Pool Leak Prevention)**:
  - Устранена утечка сетевых сокетов в OkHttp 3 при нештатных или редиректных ответах API: добавлено обязательное закрытие `response.close()` во всех блоках `finally` и обработчиках ошибок, исключающее исчерпание пула соединений (`ConnectionPool`).
  - Оптимизированы сетевые таймауты (`HttpClientFactory`): увеличено время ожидания чтения (`readTimeout`) до 60 секунд и соединения до 20 секунд с активным пулом `ConnectionPool(10, 2, TimeUnit.MINUTES)`.
  - Включено автоматическое следование HTTP/HTTPS редиректам (`followRedirects(true)`, `followSslRedirects(true)`) и добавлена поддержка извлечения прямых URL на скачивание из JSON-ответов API.
  - В запросы добавления книги в библиотеку (`/profile/library_cards`) передается обязательное состояние `"state": "reading"`.
- **Идеальная четкость шрифтов на экранах E-Ink Carta (устранение размытия)**:
  - Включен аппаратный хинтинг FreeType (`Paint.HINTING_ON`) для основного текста, заголовков и колонтитулов, согласующий контуры глифов TrueType со структурой физических микрокапсул электронных чернил.
  - Устранено субпиксельное размытие: все координаты вывода строк и слов (`wordX`, `lineX`, `currentY`, `headerY`, `footerY`) принудительно округляются до целых физических пикселей экрана (`Math.round`), исключая межпиксельное сглаживание Skia.
  - Убран эффект размытого ореола (`stroke halo`): режим рисования зафиксирован на чистом заполнении (`Paint.Style.FILL`, `strokeWidth = 0f`), а базовые настройки контрастности и жирности приведены к естественным параметрам монохромной типографики (`contrastMode = "normal"`, `isBoldText = false`).
- **Корректный расчет и отображение книг на полках**:
  - Метод `isBookDownloaded` в `CacheManager` теперь проверяет фактическое наличие сохраненного файла книги на носителе (`length() > 500`), исключая ложные статусы нескачанной книги до момента парсинга глав в БД.
  - Пакетное скачивание полки (`startBatchDownloadCurrentShelf`) теперь напрямую опрашивает базу данных по текущей полке (`getBooksByShelf`), не обрезаясь поисковым фильтром или экранной пагинацией.
  - Добавлено немедленное отображение статуса подготовки и принудительное обновление интерфейса прогресс-бара (`postInvalidate()` и аппаратное обновление E-Ink).
- **Универсализация репозитория и документации**:
  - `README.md` приведен к универсальному виду: удалены устаревшие пономерные списки изменений, ссылки на релизы заменены на постоянные универсальные адреса (`releases/latest`), терминология синхронизирована на «ридер».

## [v1.5.0] - 2026-10-06

### Top E-Ink Carta Fonts, Interactive Selection Dialog & Shelf Downloader Overhaul
- **Встроенная коллекция эталонных шрифтов для E-Ink Carta (100% офлайн)**:
  - В APK бандл интегрированы лучшие типографские шрифты, признанные эталонами в профессиональных ридерах (KOReader, AlReader, Onyx NeoReader):
    - **Literata** (`literata.ttf`, 213 КБ) — специализированный шрифт Google, созданный специально для непрерывного чтения на электронных книгах с оптимизированным оптическим размером.
    - **Charis SIL** (`charis_sil.ttf`, 857 КБ) — культовый академический шрифт с безупречным хинтингом мелких деталей и отличной контрастностью на монохромных экранах Carta.
    - **PT Serif** (`pt_serif.ttf`, 351 КБ) — классический российский книжный шрифт с засечками от «ПараТайп», разработанный для эталонной кириллической типографики.
    - **PT Sans** (`pt_sans.ttf`, 433 КБ) — современный чистый рубленый шрифт от «ПараТайп» без засечек для любителей гротесков.
  - Все шрифты — статические TrueType (без использования Variable Fonts, не поддерживаемых в Android 4.4 KitKat и вызывавших падения Dalvik VM).
  - 100% полнота символов русской кириллицы (66/66 глифов, включая буквы «ё»/«Ё»).
  - Добавлена архитектура `FontHelper.java` со статическим LRU-кэшированием загруженных `Typeface`, предотвращающая нативные утечки памяти.
- **Интерактивный модальный диалог выбора шрифта**:
  - Вместо циклического переключения вслепую по клику одной кнопки реализован полноценный диалог со списком всех доступных гарнитур.
  - Каждая строка диалога отображает: название шрифта, описание его оптимизации для E-Ink, живой образец текста в начертании выбранного шрифта («В чащах юга жил-был цитрус? Да! 12345») и маркер активного шрифта `•`.
  - Выбор шрифта сохраняется в настройках и применяется мгновенно без перезагрузки книги.
- **Капитальный ремонт пакетного скачивания полок («Скачать полку»)**:
  - **Устранение зависания (deadlock)**: скачивание переведено на выделенный синхронный фоновый поток с прямым обновлением UI-прогресс-бара и текстового статуса; ликвидирована взаимная блокировка потоков `AsyncTask.THREAD_POOL_EXECUTOR` и `CountDownLatch`.
  - **Точный расчет и отображение метрик полки**:
    - Диалог теперь честно и прозрачно показывает статистику: `Всего на полке: M • В памяти: K • К загрузке: N`.
    - Если все книги полки уже скачаны, диалог сообщает: `Все книги полки (M) уже сохранены в памяти` с опцией `[ Перекачать все книги (M) ]`.
    - Если есть новые книги, пользователю предлагается выбор: `[ Скачать недостающие (N) ]` или `[ Скачать всю полку заново (M) ]`.
  - **Синхронный каскадный механизм загрузки**:
    - Добавлен метод `downloadBookEpubSync` с цепочкой синхронных резервных запросов: `/content/v4` -> `POST /profile/library_cards` -> повтор `/content/v4` -> `/content` -> `/file` с автоматическим переходом по редиректам Яндекс Диска/S3.
    - Добавлен метод `downloadBookSync` в `CacheManager`, гарантирующий распаковку и структурирование глав EPUB в кэш без зависимости от системного планировщика задач.
  - Отображение текущей загружаемой книги в диалоге (`Загрузка (X из N): «Название книги»`) в реальном времени.
- **Верификация и E-Ink тестирование**:
  - В `tools/verify_core_logic.py` добавлен тест №27, подтверждающий корректность таблиц `cmap` шрифтов, 100% кириллическое покрытие, синхронный каскад скачивания и метрики полок (все 27 тестов пройдены успешно).
  - В симулятор `tools/virtual_eink_test_suite.py` добавлен экран 26 (диалог выбора шрифта) и обновлен экран 25 (новый диалог пакетного скачивания); проверены все 26 экранов на соответствие канонам E-Ink Carta.

## [v1.4.9] - 2026-10-06

### Inverted Night Mode, Batch Offline Shelf Downloader & Legal Compliance
- **Инверсный ночной режим (Night / Dark Mode) для встроенного ридера Lite**:
  - Реализован высококонтрастный темный режим для ночного чтения на экранах E-Ink Carta.
  - При включении ночного режима холст книги заливается абсолютным черным цветом (`#000000`), а текст произведения, заголовки глав и нижний колонтитул рисуются безупречным белым цветом (`#FFFFFF`).
  - Переключатель темы добавлен в панель настроек форматирования («Формат» → «Цветовая тема: Светлая / Тёмная»).
  - Настройка сохраняется в `AppSettings` (`night_mode_enabled`) и автоматически восстанавливается при открытии любых произведений.
  - При смене темы вызывается аппаратное обновление матрицы E-Ink (`EpdController.requestFullRefresh`) для мгновенного устранения артефактов и остаточных следов чернил (ghosting).
- **Пакетное офлайн-скачивание полок («Скачать полку»)**:
  - В главное меню приложения добавлена функция **«Скачать полку»**, позволяющая в один клик сохранить все книги активного раздела («Читаю», «В планах» или «Прочитано») в локальную память для поездок и автономного чтения без Wi-Fi.
  - Автоматически выявляются книги, ещё не сохраненные на устройстве, отсекая уже скачанные произведения.
  - Отображается информативное E-Ink окно загрузки с горизонтальным прогресс-баром, счетчиком книг («Загрузка X из N: «Название»...») и кнопкой «Отмена».
  - Скачивание выполняется последовательно в фоновом потоке с таймаутом на книгу и моментальным обновлением статуса полок («• В памяти») без зависания интерфейса.
- **Правовая защита и юридический дисклеймер (Legal & DMCA Compliance)**:
  - В документацию проекта (`README.md`) и репозиторий добавлен исчерпывающий юридический дисклеймер, защищающий пользователя и автора от любых претензий правообладателей.
  - Четко зафиксировано, что проект является неофициальным клиентом для персонального использования подписчиками Яндекс Плюс, не содержит встроенных нелегальных материалов, не распространяет чужой контент и не обходит средства защиты.
- **Инспекция E-Ink и расширение тестовых комплексов**:
  - В `tools/verify_core_logic.py` добавлен 26-й верификационный тест для проверки цветовой схемы ночного режима и фильтрации очереди пакетного скачивания (26 из 26 тестов успешно пройдены).
  - В симулятор `tools/virtual_eink_test_suite.py` добавлены экраны 24 (ночной режим) и 25 (диалог пакетной загрузки); подтверждено 100% прохождение аудита всех 25 экранов без артефактов и обрезания надписей.

## [v1.4.8] - 2026-10-06

### Android 4.4 KitKat Font Glyphs & Typography Polish
- **Полное устранение пустых квадратов («тофу» / missing glyphs) на Android 4.4 KitKat**:
  - Диагностирована первопричина появления пустых квадратов (`□`): системные шрифты Android 4.4.4 KitKat (`Roboto-Regular.ttf`, `DroidSansFallback.ttf`) не содержат экзотических символов Unicode Dingbats, Mathematical Operators и эмодзи.
  - Из всех XML-макетов и Java-классов полностью удалены проблемные глифы и заменены на 100% совместимые стандартные символы:
    - Замена галочки `✓` на типографскую точку `•` в кнопках статуса полки (`• Читаю`, `• В планы`, `• Прочитано`) в `MainActivity.java`.
    - Замена крестика `✕` (U+2715) на стандартную латинскую `X` в кнопке закрытия оверлея (`activity_reader.xml`) и кнопке удаления закладки (`ReaderActivity.java`).
    - Замена стрелок сворачивания/разворачивания глав `▶` / `▽` на безопасные ASCII-символы `>` / `v` в оглавлении (`ReaderActivity.java`).
    - Удаление математического символа `∨` (U+2228) из названий кнопок форматирования (`Serif`, `Sans-Serif`, `Monospace`, `20 px`, `1.25x`, `Узкие (18)`, `Стандарт`).
  - Все надписи теперь рендерятся монохромно, четко и без единого артефакта или пустого квадрата на любых экранах E-Ink.
- **Интеграция виртуального E-Ink тестового конвейера**:
  - Обновлен симулятор E-Ink Carta (`tools/virtual_eink_test_suite.py`) с приведением всех тестовых экранов к эталонным безопасным шрифтам и символам.
  - Проверены все 23 экрана приложения: 0 пустых квадратов, 0 обрезанных надписей, 100% контрастность.

## [v1.4.7] - 2026-10-06

### Stability, E-Ink UI Polish & Update Dialog Fixes
- **Ликвидация критического вылета (NPE) при сбросе чтения и перемещении книг**:
  - Устранена первопричина вылета приложения при нажатии «Сбросить» или переключении полок: добавлена строгая проверка `if (callback == null) return;` и блок `try-catch (Throwable t)` в `postSuccess` и `postError` клиента `YandexBooksApiClient.java`. Исключен сбой главного UI-потока при доставке сетевых ответов.
  - Все операции мутации локального списка книг в `MainActivity.java` (`moveBookToShelf`, `removeBookFromLibraryAndDevice`, `resetBookProgressAndMoveToPlans`) защищены синхронизацией `synchronized (currentBooks)`.
  - Гарантировано предварительное сохранение карточки книги в SQLite до вызова сброса прогресса.
- **Исправление невидимого текста кнопки «Обновить»**:
  - В `AppUpdateManager.java` цвет текста кнопки установки обновления изменен на чистый черный (`btnInstall.setTextColor(Color.BLACK)`), устраняя белый текст на белом фоне.
  - Обнулены горизонтальные внутренние отступы (`setPadding(0, 0, 0, 0)`) и зафиксирован `setSingleLine(true)`.
- **Исправление геометрии и переполнения окна обновления ПО**:
  - Подключен слушатель `dialog.setOnShowListener` с вызовом `setLayout(targetW, targetH)` на показе окна, устраняющий баг Android с перезаписью размеров диалога после `dialog.show()`.
  - Описание релиза обернуто в прокручиваемый `ScrollView` с отступами, заголовки компактно сжаты, окно занимает 90% ширины и 85% высоты экрана.
- **Сокращение и адаптация надписей кнопок для E-Ink экранов**:
  - Все надписи кнопок в меню и диалогах сокращены до 1 слова либо емких формулировок без переносов:
    - `Встроенный ридер` → `Ридер Lite`, `Onyx Reader` → `NeoReader`.
    - `Сбросить чтение` → `Сбросить`, `Скачать EPUB` → `Скачать`, `Удалить файл` → `Удалить`, `Убрать с полки` → `Убрать`.
    - `Полка «Прочитано» (X)` → `Прочитано (X)`, `Синхронизировать полки` → `Синхронизация`, `Проверить обновление ПО` → `Обновление ПО`, `Очистить экран (E-Ink)` → `Очистить экран`.
    - `Синхронизировать сейчас` → `Синхронизировать`.
  - Установлены `setSingleLine(true)`, `setPadding(0, 0, 0, 0)` и устранены системные отступы Android, благодаря чему текст кнопок гарантированно помещается без обрезки на любых экранах E-Ink.

## [v1.4.6] - 2026-10-06

### Manual Shelf Persistence, Reading Progress Reset & Terminology Polish
- **Постоянное сохранение ручного распределения книг по полкам**:
  - Устранена первопричина принудительного возврата книг в раздел «Читаю»: ручное перемещение книги в раздел «В планах» (`to_read`) зафиксировано в SQLite как наивысший приоритет. Фоновая синхронизация с облаком больше не возвращает книгу в «Читаю» даже при наличии старого ненулевого процента прочитанного (`effectivePercent > 0`).
  - Устранено повторное «воскрешение» книг, удаленных пользователем с полки («Убрать с полки»): добавлена локальная таблица `hidden_books`, предотвращающая нежелательное повторное добавление удаленных книг из общего ответа облачной синхронизации.
  - Явные действия пользователя (открытие книги или добавление из каталога/поиска) автоматически снимают метку скрытия (`unhideBook`) и моментально возвращают книгу на выбранную полку.
- **Механизм полного сброса прочитанного («Сбросить чтение»)**:
  - В карточку книги (диалог деталей) добавлено отдельное действие **«Сбросить чтение»** с окном подтверждения.
  - При подтверждении прогресс чтения книги обнуляется до 0% (сбрасываются глава, абзац, таймстемп чтения), очищаются временные облачные закладки semi-sync, книга переносится в раздел «В планах» (`to_read`) и обновляется на сервере через API.
  - Позволяет в один клик очистить список ненужных книг, открытых во время тестирования или ознакомления.
- **Оптимизация сетки кнопок в карточке книги (High-Contrast 2×2 Grid)**:
  - Блок действий карточки книги реорганизован в гармоничную сетку 2×2 под E-Ink Carta:
    - Строка 3: `[ Скачать EPUB / Удалить файл ]` (50%) и `[ Сбросить чтение ]` (50%).
    - Строка 4: `[ Убрать с полки ]` (50%) и `[ Закрыть ]` (50%).
  - Все кнопки оформлены в высококонтрастном стиле E-Ink (`btn_eink`) без темных заливок и с четкими черными границами.
- **Исключение жаргонизмов из кода и интерфейса**:
  - Все устаревшие упоминания полностью удалены и заменены на корректные логические термины («ридер», «встроенный ридер», «устройство», «приложение для чтения»).

## [v1.4.5] - 2026-10-05

### Shelf Management, E-Ink UI Redesign & Cloud Semi-Sync
- **Управление полками («Читаю», «В планах», «Прочитано») и устранение рассинхронизации**:
  - Устранена ошибка возврата книг в «В планах»: фоновая синхронизация карточек с сервером Bookmate больше не перезаписывает локальный статус книги. Локальный выбор пользователя («Прочитано» / `done` или «Читаю» / `reading`) имеет наивысший приоритет над устаревшим серверным `to_read`.
  - Исправлен маппинг статуса полки для Bookmate API: локальный статус `done` корректно преобразуется в серверный `finished` (вместо некорректного `done`, вызывавшего ошибку 422 Unprocessable Entity).
  - Реализована надежная каскадная цепочка сетевых запросов: `PATCH /profile/library_cards/:id` → `PUT /profile/library_cards/:id` → `POST /profile/library_cards`, гарантирующая синхронизацию полок на всех типах эндпоинтов бэкенда.
  - При открытии книги из каталога или раздела «В планах» книга автоматически переводится в статус «Читаю» (`reading`), а при возврате в библиотеку активной становится вкладка «Читаю» с открытой книгой во главе списка.
  - При явной смене полки (например, «Отметить как прочитано») книга немедленно удаляется из текущего списка на экране и перемещается в целевую полку без необходимости перезагрузки приложения.
- **Редизайн кнопок интерфейса под E-Ink (ликвидация сплошных черных заливок)**:
  - Убраны контрастно-тяжелые черные заливки (`btn_eink_primary`, `tab_eink_active`), вызывавшие оптическую усталость глаз и остаточные артефакты (ghosting) на E-Ink экранах.
  - В соответствии с гайдлайнами Onyx E-Ink внедрен спокойный высококонтрастный дизайн: чистый белый фон (`#FFFFFF`), четкая черная рамка толщиной 2.5 dp (`stroke android:color="#000000"`), жирный черный текст (`Color.BLACK`, `Typeface.BOLD`) и мягкая визуальная инверсия при нажатии (`#D0D0D0`).
  - Все функциональные кнопки («Читаю», «В планах», «Прочитано», «Найти», «Каталог», «Синхронизировать сейчас», «Оглавление/Закладки») приведены к единому стилю, обеспечивая максимальную четкость шрифтов и абсолютную читаемость.
- **Полусинхронизация прогресса с другими устройствами (Cloud Semi-Sync Bookmarks)**:
  - Реализован механизм интеллектуальной полусинхронизации: при скачивании книги или её открытии во встроенном/внешнем ридере, если в облаке зафиксирован прогресс чтения с другого устройства (телефона, планшета), автоматически создается специальная системная закладка: `«Облако (XX%)»` с описанием `«Место с другого устройства: Гл. Y, XX%»`.
  - Встроенный ридер (`ReaderActivity`) при обнаружении более свежего облачного прогресса сразу открывает книгу на нужной главе и позиции, обновляет системную закладку и уведомляет читателя.
  - При открытии через внешние ридеры Onyx Boox (AIReaderX Pro, NeoReader) параметры прогресса (`percent`, `chapter`, `position`, `progress`) передаются через `Intent Extras`, позволяя внешнему ридеру сразу стартовать с актуального места.

## [v1.4.4] - 2026-10-05

### Bug Fixes & Reader Architecture Overhaul
- **Устранение критической ошибки потери текста глав (Nuclear Regex Fix)**:
  - В `EpubParser.java` ликвидировано деструктивное регулярное выражение очистки атрибутов, повреждавшее теги с классами и стилями (`<h1 class="...">` и `<p class="...">`). Это приводило к полному стиранию текста глав при очистке разметки, вызывая пустые экраны с одиночными заголовками в квадратных скобках (например, `[Ивон]`).
  - Разработан безопасный парсер разметки: теги стилей/скриптов удаляются целиком, блочные элементы трансформируются в переносы строк, а смысловой текст внутри всех тегов гарантированно сохраняется в 100% объема.
- **Мгновенное перелистывание без задержек и фризов (<5 мс)**:
  - Устранена первопричина зависаний при перелистывании: при обнаружении пустых файлов глав ридер больше не запускает тяжелый фоновый перепарсинг всего EPUB-архива, парализовавший поток пагинации на 5–10 секунд и приводивший к потере нажатий.
  - Внедрен двухсторонний LRU-кэш разбивки страниц (`chapterPagesMemoryCache`) и текста (`chapterTextMemoryCache`) с упреждающей фоновой пагинацией соседней следующей (+1) и предыдущей (-1) глав.
  - Переход между главами теперь происходит моментально (<5 мс) непосредственно из оперативной памяти без ожидания диска или пересчета.
  - Интеллектуальный сборщик памяти очищает кэш при удалении более чем на 2 главы (лимит памяти < 100 КБ, полная безопасность для устройств с 512 МБ RAM).
- **Синхронизация прогресса и номеров страниц**:
  - Расчет процента прочитанного приведен к математическому соответствию со сквозными номерами страниц: `(globalPageIndex / totalBookPages) * 100.0`.
  - Ликвидирован рассинхрон, когда при странице `16 из 189` отображалось `(17%)` или `(23%)`.
- **Подлинные названия глав в верхнем колонтитуле (Active TOC Matching)**:
  - Добавлено динамическое сопоставление позиции чтения с деревом оглавления книги (`cachedTocTree`) с учетом смещения символов (`charOffset`).
  - Верхний колонтитул отображает настоящее название смыслового раздела книги, а не служебные имена файлов вроде `ch_1` или фрагменты цитат.
  - Устранено искусственное форматирование заголовков в квадратные скобки.
- **Автоматическое самовосстановление кэша поврежденных книг**:
  - Добавлен валидатор целостности `CacheManager.isChapterCacheValid()`.
  - При открытии книги, которая ранее была ошибочно закэширована со сбитыми/пустыми главами, клиент автоматически восстанавливает и пересохраняет главы из локального EPUB без необходимости повторного скачивания.
- **Обновление логотипа и иконки приложения (Onyx E-Ink Launcher Branding)**:
  - По результатам визуального аудита на реальном экране Onyx Boox толщина внешней рамки и линий буквы «Я» увеличена в 3 раза (до 22–24 px на мастере 512×512, что соответствует 4–6 физическим пикселям экрана).
  - Плотность линий и вес контура теперь полностью соответствуют системным приложениям лаунчера («Калькулятор», «Браузер», «Email», «AIReaderX Pro») без размытия и блеклости на экранах E-Ink Carta.
  - Буква «Я» и надпись «КНИГИ» четко вписаны в контрастный сквиркл с глубокой черной границей.
  - Сгенерированы нативные ассеты для всех плотностей экранов (`mdpi`, `hdpi`, `xhdpi`, `xxhdpi`, `xxxhdpi` до 192×192 px) и мастер-ассет 512×512 px.
- **Очистка репозитория и наведение порядка в структуре проекта**:
  - Удалены все разрозненные файлы релизов (`release_notes_*.md`) из корня репозитория. Вся история версий централизована в `CHANGELOG.md` по стандарту Keep a Changelog.
  - Обновлен `.gitignore` для защиты от случайного попадания временных драфтов релизов в публичный репозиторий.

## [v1.4.3] - 2026-10-05

### Performance & Reader Stability
- **Мгновенное открытие книг (<50 мс)**:
  - Устранена многосекундная блокировка интерфейса: если главы книги сохранены в локальной базе данных SQLite, книга открывается мгновенно (<50 мс) без повторного ресурсоемкого парсинга EPUB-архива.
  - При первичной загрузке книги добавлен контрастный индикатор подготовки (`reader_loading_overlay`) вместо застывшего белого экрана.
- **Исправление жестов листания и свайпов**:
  - Полностью исправлен инвертированный свайп: смахивание справа налево (`deltaX < -35px`) теперь надежно перелистывает страницу вперед, слева направо (`deltaX > +35px`) — назад.
  - Ликвидирована «мертвая зона» между свайпами и тапами: касания продолжительностью <700 мс четко и без пропусков обрабатываются по зонам (левые 30% — назад, правые 30% — вперед, центр 40% — меню ридера).
- **Защита от гонок пагинации и зависания UI**:
  - Введен защитный барьер `isPaginating`: быстрые серии тапов и кликов больше не ломают индексы страниц и не вызывают рассинхронизацию глав.
  - Чтение файлов глав из кэша полностью перенесено из главного потока UI в фоновый рабочий поток `paginationExecutor`.
  - Добавлено подавление аппаратного автоповтора физических кнопок корпуса (`repeatCount > 0`), предотвращающее пролистывание пачками страниц на медленных E-Ink экранах.
  - Асинхронный перерасчет пагинации при смене шрифта (`repaginateCurrentChapter`) с сохранением точной относительной позиции в главе.
- **Оптимизация памяти (512 МБ RAM / Android 4.4)**:
  - Автоматическая очистка `rawHtmlCache` в `EpubParser` сразу после сопоставления якорей оглавления, защищающая от OutOfMemory на объемных книгах.
  - Отказоустойчивая обработка исключений при фоновой пагинации с гарантированным сбросом состояния интерфейса.

## [v1.4.2] - 2026-10-05

### Features & Graphics Engine
- **Отображение обложек и иллюстраций в онлайн-ридере**:
  - **Титульная обложка (Страница 0)**: автоматическое извлечение обложки из OPF манифеста EPUB (`<meta name="cover">`, `properties="cover-image"`, `<item id="cover">`) и гарантированный показ на странице 0 книги.
  - **Книжные иллюстрации и схемы**: теги `<img>` и SVG `<image>` больше не удаляются, а транслируются в нормализованные маркеры `[IMG:path]` с корректным разрешением относительных путей внутри архива.
  - **Дискретная пагинация графики**: пагинатор `TextPaginator` выделяет иллюстрации на отдельные страницы без искажений и наложений текста.
  - **Оптимизация под E-Ink Carta и 512MB RAM**: декодирование растра в `Bitmap.Config.RGB_565` с автоматическим `inSampleSize` и LRU-кэшем 6 МБ в `CacheManager`.
  - **Отрисовка на холсте**: `ReaderCanvasView` центрирует и масштабирует изображения (aspect-fit) с сохранением пропорций.

### Bug Fixes & Stability
- **Мгновенное открытие книг без UI-фризов**:
  - Метод `ensureBookOnReadingShelf` больше не блокирует интерфейс в ожидании ответа сети. Экран чтения открывается моментально, а фоновая синхронизация полки с сервером Bookmate выполняется асинхронно.
- **Гарантированный нулевой прогресс для новых книг (устранение ложных 14%)**:
  - Полностью ликвидирован ложный перескок в середину книги (14%, глава 2 или 3). Поле `percentage` каталожных карточек Bookmate (означающее скидку или триал) изолировано и больше не трактуется как прогресс чтения.
  - Прогресс извлекается строго из специализированных объектов позиции (`last_reading_position`) либо при подтвержденном времени `last_read_at`.
- **Ликвидация обрезки нижней строки на странице**:
  - Устранен преждевременный `break` в цикле отрисовки текста `ReaderCanvasView`, приводивший к потере последней строки страницы из-за субпиксельных округлений. Все строки страницы гарантированно отображаются целиком.
- **Миграция базы данных SQLite (v7)**:
  - Добавлена версия 7 с автоматической очисткой старых текстовых глав, что обеспечивает мгновенный автоматический перепарсинг книг с сохранением иллюстраций.

## [v1.4.1] - 2026-10-05

### Features & Library Management
- **Управление полками в деталях книги**:
  - В диалог сведений о книге добавлен ряд кнопок управления разделами: `[ Читаю ]`, `[ В планы ]`, `[ Прочитано ]`.
  - Текущая полка книги подсвечивается инверсным контрастным стилем с галочкой (например, `✓ Читаю`).
  - При нажатии книга мгновенно переносится на выбранную полку локально в SQLite и отправляется в облако Bookmate API (`PATCH`/`POST /profile/library_cards`).
- **Кнопка «Убрать с полки» и управление памятью устройства**:
  - Добавлена функция «Убрать с полки» с подтверждением: удаляет книгу из библиотеки на сервере (`DELETE /profile/library_cards/{uuid}`) и очищает локальную БД.
  - Добавлена кнопка «Удалить файл»: позволяет очистить загруженный EPUB и кэш глав для освобождения внутренней памяти устройства без удаления книги из списка чтения.
- **Автоматическое перемещение открытых книг в раздел «Читаю»**:
  - Открытие любой книги (из каталога, поиска или раздела «В планах») теперь автоматически переносит книгу на полку «Читаю» и синхронизирует статус с облаком Яндекса.

### Bug Fixes & Stability
- **Изоляция каталога и устранение ложного прогресса**:
  - Объект книги `bObj` полностью исключен из поиска пользовательского прогресса. Раньше поля книги из каталога ошибочно принимались за процент чтения (например, 14%, глава 3, стр. 27).
  - Каталожные и найденные книги теперь гарантированно открываются с нулевой позиции (Глава 0, Страница 0, 0%).
  - База данных SQLite обновлена до версии 6: при обновлении автоматически сбрасывается ложный прогресс у каталожных книг.
- **Устранение белого экрана и сообщения «Текст главы не найден»**:
  - Добавлено on-the-fly извлечение глав: если файл главы отсутствует или пуст (0 байт), `CacheManager` автоматически и мгновенно извлекает текст напрямую из `book.epub`.
  - Устранено падение и сбой рендера при открытии титульных листов или обложек без текста: `ReaderCanvasView` отображает центрированный заголовок и колонтитулы даже на пустых служебных страницах spine.
- **Каскадная загрузка книг (Fallback)**:
  - Улучшена обработка ошибок сети при скачивании EPUB: если сервер вернул невалидный ответ (JSON/HTML), загрузчик автоматически пытается использовать запасные эндпоинты `/content` и `/file`.

## [v1.4.0] - 2026-10-05

### Features & UI/UX Polish
- **Иерархическое древовидное оглавление в стиле Onyx NeoReader**:
  - Диалог оглавления переработан в интерактивное древовидное представление с поддержкой вложенных уровней (части, главы, подглавы).
  - Индикаторы раскрытия ветвей: треугольные маркеры `▽` (раскрыто) и `▶` (свернуто) для разделов с подпунктами.
  - Автоматическая нормализация заголовков: числовые метки (`1`, `2`, `IV`) преобразуются в полноценные названия («Глава 1», «Глава 2», «Глава IV»).
  - Справа от каждого пункта оглавления отображается расчетный сквозной номер страницы в книге.
  - Отступы элементов пропорциональны уровню вложенности (`level * 16dp`).

### Bug Fixes & Engine Improvements
- **Устранение артефактов HTML-тегов в тексте книги**:
  - Ликвидировано просачивание остаточных тегов и атрибутов (таких как `id="mh_toc_975">...`, `<h2` и т.д.), возникавших при ошибочном делении spine-файлов.
  - Книги сохраняются как непрерывные spine-разделы, а оглавление работает как навигационная модель с точными символьными смещениями (`charOffset`).
  - Метод `findAnchorOffset` гарантирует поиск открывающей скобки `<` тега, исключая половинчатый разрыв тегов.
- **Исправление синхронизации прогресса чтения и перескоков в конец книги**:
  - Введено отслеживание пользовательского взаимодействия (`userHasInteracted`): при открытии книги сетевой ответ от сервера Яндекс Книг больше не блокируется ранним завершением первичной локальной пагинации и корректно позиционирует книгу на место чтения с телефона.
  - Локальный прогресс главы 0 не отправляется на сервер при открытии книги и не перетирает свежий облачный прогресс со смартфона.
  - Устранена ошибка перескока в конец книги (на страницу тиража/выходных данных): для завершенных книг (прогресс >= 99.0%) ридер всегда открывает начало книги (Глава 0, Страница 0).
  - Устранено смещение индексов глав относительно облака: сохранено строгое соответствие 1:1 между элементами spine EPUB и главами ридера.
  - В `CacheManager` и `ReaderActivity` внедрена автоматическая миграция структуры оглавления v7 для фонового обновления существующих книг.

## [v1.3.9] - 2026-10-05

### Bug Fixes & Improvements
- **Персистентный модальный диалог отсутствия интернета**:
  - При попытке открыть каталог или выполнить поиск без включенного Wi-Fi/интернета вместо мгновенно исчезающего Toast теперь выводится постоянный контрастный диалог с заголовком «Нет подключения к интернету», описанием и кнопками «Повторить попытку» и «Закрыть».
  - Диалог гарантированно остается на экране до явного решения пользователя.
  - Полка каталога и экран поиска при отсутствии сети переключаются в понятное пустое состояние («Проверьте подключение Wi-Fi...»).
- **Аппаратная самоочистка экрана (EPD / E-Ink Refresh)**:
  - Модернизирован `EpdController`: динамическая рефлексия по всем поколениям Onyx SDK (Rockchip RK3026/RK3128 для Darwin 3 и Darwin 5, а также современные ревизии AlReader/NeoReader).
  - Внедрена рассылка системных широковещательных интентов аппаратного обновления дисплея (`action.screen.refresh`, `android.intent.action.FULL_SCREEN_REFRESH`, `onyx.intent.action.FULL_SCREEN_REFRESH`).
  - Экран ридера автоматически очищается от остаточных артефактов (ghosting) при открытии книги, закрытии меню настроек, закрытии диалогов «Содержание» и «Прогресс» и при выходе в библиотеку.
- **Подлинное якорное оглавление (TOC Anchors) и сохранение всех частей и глав**:
  - Устранена критическая ошибка парсера `EpubParser`, из-за которой отбрасывались элементы оглавления, ссылающиеся на один и тот же файл spine (`idx != lastFoundIndex`).
  - В книге про депрессию полностью восстановлена Часть 4 (ранее пропадавшая из-за размещения в общем файле с Частью 3).
  - В однофайловых книгах ликвидирована проблема «одной строчкой и все»: парсер теперь корректно нарезает текст по якорным меткам (`id="..."`, `name="..."`) и заголовкам `<h1>`/`<h2>`.
  - В `DatabaseHelper`, `CacheManager` и `ReaderActivity` внедрена автоматическая миграция v6 для мгновенного локального обновления оглавления ранее открытых книг из кэша.
- **Оптимизация нижнего отступа над строкой статуса (футером)**:
  - Суммарное резервирование нижней области сокращено с 64px до 26px (`paddingBottomPx = 6`, `footerReservedHeightPx = 20`).
  - Базовая линия футера скорректирована на `getHeight() - 8` px.
  - Устранена огромная пустая щель между последней строкой страницы и строкой статуса; естественный аккуратный зазор составляет 14–16px.

## [v1.3.8] - 2026-10-05

### Features & UI/UX Polish
- **Новый ярлык приложения и ребрендинг названия**:
  - Создана новая официальная иконка приложения: большая контрастная буква «Я» на верхние 2/3 площади, а в нижней части на всю ширину логотипа расположена черная плашка с четкой белой надписью «КНИГИ» (высотой ~1/3, не перекрывающая букву «Я»).
  - Сгенерированы пиксель-перфектные иконки под все плотности экранов Onyx Boox и Android (`mdpi`, `hdpi`, `xhdpi`, `xxhdpi`).
  - Официальное название приложения обновлено на «Яндекс Книги» (без приписки «Lite») в манифесте, строковых ресурсах (`strings.xml`) и диалоге OTA-обновлений.

### Bug Fixes & Engine Improvements
- **Подлинное оглавление TOC (NCX / NAV) и склейка фрагментов глав**:
  - В `EpubParser` интегрирован полноценный парсер оглавлений спецификаций EPUB 2 NCX (`toc.ncx`) и EPUB 3 NAV (`nav.xhtml`).
  - Ликвидирована проблема фрагментации файлов книги издателями (когда одна глава нарезалась на произвольные файлы по 50–100 КБ): все файлы `<spine>` теперь автоматически связываются и склеиваются в единый непрерывный текст главы по реальным границам оглавления книги.
  - В диалоге «Содержание» отображаются подлинные названия глав («Введение», «Глава 1: Не верь всему, что думаешь» и т.д.) вместо бессмысленных технических заглушек «Глава 14», «Глава 15».
  - Полностью решена проблема пустого экрана при изменении размера шрифта: текст главы больше не обрывается посреди предложения на границе технического файла spine, а плавно заполняет весь экран.
- **Очистка артефактов `[OBJ]` и битых символов**:
  - В `EpubParser` и `TextPaginator` внедрена тотальная санитарная очистка от артефактов `[OBJ]` (`\uFFFC` - Object Replacement Character), возникавших на месте тегов изображений и HTML-вставок, а также символов `\uFFFD`, `\uFEFF`, zero-width spaces (`\u200B`, `\u200C`, `\u200D`) и мягких переносов `\u00AD`.
- **Нормализация межабзацных интервалов и красная строка**:
  - Устранены гигантские двойные расстояния между абзацами. Обычные абзацы начинаются со следующей строки с красной строкой (отступом), а пустая строка разрешена строго для смысловых авторских разделителей (`<hr/>`, `* * *`).
  - В `ReaderCanvasView` пустые строки авторских разделителей отрисовываются с аккуратным уменьшенным интервалом (`lineHeight * 0.6f`).
- **Синхронизация прогресса и миграция БД на версию 5**:
  - Версия SQLite увеличена до `5`. При обновлении базы старые фрагментированные главы сбрасываются для мгновенного локального перепарсинга через кэш без сетевого трафика.
  - Устранена ошибка открытия не того места в книге по сравнению со смартфоном: сохранен процент чтения и обеспечен точный маппинг в подлинные главы книги.

## [v1.3.7] - 2026-10-05

### Bug Fixes & Improvements
- **Полное исправление сохранения прогресса в памяти и двусторонней синхронизации**:
  - В `YandexBooksApiClient`: внедрен корректный парсер временных меток ISO-8601 (`updated_at`, `last_read_at`, `timestamp`) в миллисекунды.
  - **Устранение затирания прогресса**: ликвидирована подмена отсутствующего серверного времени на `System.currentTimeMillis()`. Теперь карточки каталога и библиотеки без точного `timestamp` никогда не считаются «свежее» реального чтения читателя и не сбрасывают прочитанные главы в 0.
  - В `DatabaseHelper`: добавлена строгая проверка новизны облачных данных (`cloud.timestamp > local.timestamp`) и защита локального номера главы от сброса в 0. В `syncInitialCloudProgress` заблокировано затирание локальной таблицы `progress` нулевыми данными.
  - В `ReaderActivity`: реализована синхронная немедленная запись позиции в локальный SQLite `dbHelper.saveProgress(progress)` перед сетевыми вызовами, гарантирующая сохранность при выходе из ридера или отключении питания. В `applyCloudProgressIfNewer` заблокировано перебивание текущего чтения в процессе чтения (`!isInitialLoading`).
  - Обеспечена отправка на сервер всех поддерживаемых API полей прогресса (`percent`, `chapter_index`, `paragraph_index`, `point`, `timestamp`) с fallback на эндпоинт `/books/{uuid}/reading_position`.
- **Верхний колонтитул (Header) с названием главы**:
  - В `TypographyConfig` выделена область верхнего колонтитула (`headerReservedHeightPx = 28`).
  - В `TextPaginator` полезная высота страницы уменьшена на высоту верхнего колонтитула, гарантируя отсутствие наезжания текста на заголовок.
  - В `ReaderCanvasView` добавлена кисть `headerPaint` (Sans-Serif, 11sp). Название главы вынесено в верхний колонтитул страницы с автоматическим усечением многоточием при превышении ширины экрана.
- **Сквозная нумерация страниц книги от общего объема**:
  - Ликвидирована локальная нумерация по отдельным главам (ранее `1/7`).
  - В `ReaderActivity` реализован расчет и кэширование общего количества страниц книги (`totalBookPages`, `globalPageIndex`, `chapterPageCounts`).
  - В нижнем колонтитуле (Footer) теперь отображается единый сквозной счетчик: `Стр. X из Y (Z%)`.
  - Ползунок (SeekBar) и счетчик страниц в меню управления ридера переведены на сквозную нумерацию по всей книге.

## [v1.3.6] - 2026-10-05

### Bug Fixes & Improvements
- **Устранение критической ошибки при нажатии на «Содержание»**:
  - Версия базы данных SQLite (`DATABASE_VERSION`) повышена до `4`.
  - В методе `onUpgrade` и методах работы с закладками (`getBookmarks`, `addBookmark`, `deleteBookmark`) внедрено автосоздание таблицы `bookmarks` (`CREATE TABLE IF NOT EXISTS`) и тотальная защита `try-catch`, что полностью исключает сбой `SQLiteException: no such table: bookmarks` при обновлении приложения без переустановки.
  - Окно «Содержание» (`showTableOfContentsDialog`) полностью защищено от падений.
- **Устранение бага ложного 100% прогресса и закидывания в конец книги**:
  - Исправлен алгоритм `extractProgress` в `YandexBooksApiClient`: поле `progress` на корневой карточке библиотеки Bookmate (целочисленный статус) больше не интерпретируется как доля $1.0 = 100\%$.
  - Значение `1.0` теперь распознается как $1\%$ (первый процент книги), если статус не равен явно `finished`/`read`.
  - Поиск прогресса в первую очередь опрашивает специализированные вложенные объекты позиции (`last_reading_position`, `reading_position`, `position`).
  - Ликвидировано ошибочное переопределение полки в «Прочитано» и закидывание в главу 9 (последнюю страницу тиража/выходных данных) при открытии книги.
- **Исправление двусторонней облачной синхронизации позиции чтения**:
  - В `DatabaseHelper` устранено затирание прогресса: серверные данные со смартфона теперь имеют приоритет при более свежем `timestamp` или при обнаружении локально искаженного значения 100%.
  - При миграции базы данных на версию 4 автоматически очищаются ложные 100%-метки на не завершенных книгах.
  - В `ReaderActivity.resolveInitialPositionAndOpen` при наличии известного индекса главы (`targetChapter`) ридер открывает именно целевую главу и страницу, не пересчитывая ее приближенно через общий байтовый объем книги.
  - В `applyCloudProgressIfNewer` облачный индекс главы применяется напрямую.
  - При повторном открытии книги, прочитанной до конца, чтение начинается с Главы 1, а не со страницы выходных данных.
- **Коррекция типографики автора**:
  - В диалоге «О книге» ФИО автора переведено на обычный/тонкий шрифт (`Typeface.NORMAL`), обеспечивая визуальное разделение от жирного названия книги.

## [v1.3.5] - 2026-10-05

### Bug Fixes & Improvements
- **Точная синхронизация позиции чтения без ложных перескоков и затирания**:
  - Реализован взвешенный расчет общего прогресса по фактической длине глав в байтах/символах (`calculateChapterLengths`, `totalBookLength`) вместо наивного равномерного деления на количество элементов в оглавлении EPUB.
  - Ликвидирована ошибка, когда прогресс 51% из облака перескакивал на главу «Слова благодарности» в конце книги (составляющую лишь 1.5% объема) и сбрасывал прогресс до 40%.
  - Добавлен флаг `isInitialLoading`, блокирующий вызов `saveProgress()` при первичном открытии книги и отображении первой страницы до первого действия пользователя (листание или перемещение слайдера).
  - Позиция точно привязывается к странице через внутриглавное символьное смещение `anchorCharOffset`.
- **Типографика списков книг**:
  - ФИО автора книги теперь отображается нормальным/тонким шрифтом (`android:textStyle="normal"`), четко и гармонично отделяясь от жирного названия книги.
- **Трехсекционная панель форматирования в стиле Onyx NeoReader**:
  - Панель форматирования разделена на 3 подвкладки с просторной компоновкой, исключающей обрезку текста на экранах E-Ink:
    - `[ Вид ]`: ползунок размера шрифта (`—` [SeekBar] `+`, от 12 до 36 sp), выбор гарнитуры (`Serif ∨`, `Sans-Serif ∨`, `Monospace ∨`), настройка абзацного отступа (`0 px ∨`, `20 px ∨`, `32 px ∨`, `44 px ∨`).
    - `[ Формат ]`: переключатель жирности текста (`Жирный` / `Обычный`), слоговые переносы TeX (`Включены` / `Отключены`), режим контрастности E-Ink (`Высокий` / `Обычный`).
    - `[ Между строк ]`: межстрочный интервал (`1.00x ∨`, `1.25x ∨`, `1.50x ∨`, `1.75x ∨`), боковые поля (`Узкие (18) ∨`, `Средние (32) ∨`, `Широкие (48) ∨`), вертикальные поля (`Малые ∨`, `Стандарт ∨`, `Большие ∨`).
- **Полноценное оглавление и менеджер закладок**:
  - В окне «Содержание» реализованы 2 сегментированные вкладки: `[ Оглавление ]` и `[ Закладки ]`.
  - В `[ Оглавление ]`: перечень глав с подсветкой текущей читаемой главы (`▶ Глава X (читается)`).
  - В `[ Закладки ]`: кнопка `[ + Добавить текущую страницу в закладки ]`, список сохраненных мест с номером главы, страницы, цитатой (сниппетом текста), датой и временем создания, переходом по клику и кнопкой удаления `✕`.
  - В SQLite создана таблица `bookmarks` с сохранением закладок между сессиями.

## [v1.3.4] - 2026-10-05

### Bug Fixes & Improvements
- **Ликвидация зависания онлайн-ридера**:
  - В `EpubParser` ресурсоемкий системный `Html.fromHtml` (TagSoup) и тяжелые регулярные выражения заменены на быстрый потоковый $O(N)$ фильтр тегов и декодер HTML-сущностей.
  - Обернуты операции распаковки и чтения в блоки `catch (Throwable)` для перехвата любых Dalvik `OutOfMemoryError` на объемных книгах без краша фонового потока.
  - Фоновое скачивание книг в `CacheManager` переведено на пул потоков `AsyncTask.THREAD_POOL_EXECUTOR`.
  - Модальный диалог загрузки книги `showEinkLoadingDialog` снабжен кнопкой `[ Отмена ]` и 25-секундным таймером автозакрытия.
- **Двукратное уменьшение межстрочного интервала заголовков**:
  - В разметке `item_book.xml` уменьшены межстрочные интервалы (`lineSpacingMultiplier="0.9"`) и отключен лишний системный паддинг шрифта (`includeFontPadding="false"`).
  - Списки книг стали значительно компактнее, без избыточных пустот по вертикали.
- **Интерфейс онлайн-ридера в стиле Onyx NeoReader**:
  - Верхняя панель: кнопка «Назад» (`<`), заголовок книги, кнопка E-Ink обновления экрана `[ Сброс ]`, кнопка закрытия меню (`✕`).
  - Нижняя панель: название главы с кнопками смены глав (`<<`, `>>`), интерактивный слайдер страниц `SeekBar` с кнопками шага и индикатором `X/Y (Z%)`.
  - Вкладка `[ Содержание ]`: интерактивное оглавление с индикацией текущей читаемой главы.
  - Вкладка `[ Прогресс ]`: процент прочтения, глава, страница и кнопка синхронизации с облаком Яндекс.
  - Вкладка `[ Формат ]`: панель настройки кегля шрифта (`A-`/`A+`), полей, межстрочного интервала, переносов и жирности.
  - Обработка кнопки «Назад»: закрытие открытых панелей меню перед выходом из ридера.

## [v1.3.3] - 2026-10-05

### Bug Fixes & Improvements
- **Чтение книг из Каталога и Поиска без ошибок**:
  - Устранена ошибка HTTP 403 / 422 при открытии или скачивании книг из Каталога и Поиска благодаря автоматическому связыванию книги с профилем пользователя (`POST /profile/library_cards`) и сохранению метаданных в SQLite.
  - Исправлен заголовок запроса: `Accept: */*` теперь корректно замещает JSON-заголовок, устраняя отказ Bookmate CDN при отдаче EPUB-файлов.
  - Добавлен автоматический повторный запрос при получении 403/422 с предварительной регистрацией карточки библиотеки, а также резервные URL `/content` и `/file`.
- **100% полное отображение названий и авторов**:
  - Сняты ограничения `android:maxLines` и `android:ellipsize="end"` с заголовков и авторов во всех элементах списков (`item_book.xml`).
  - Текст любой длины переносится с комфортным межстрочным интервалом без обрезки и точек.
  - В модальном окне «О книге» заголовок отображается полностью.
- **Очистка элементов списка от аннотаций**:
  - Описание книги скрыто из строк списка (`android:visibility="gone"`), освобождая пространство для полных заголовков.
  - Подробная аннотация доступна через кнопку «О книге».
- **Сохранение списков в `onResume` и фильтрация поиска**:
  - Предотвращен сброс списков каталога и поиска при возврате из ридера.
  - Исключены аудиокниги (`AudioBook`) из выдачи глобального поиска.

## [v1.3.2] - 2026-10-04

### Features
- **Каталог рекомендаций и популярных книг**:
  - Вкладка `[ Каталог ]` с популярными книгами и кураторскими подборками Яндекс Книг (Bookmate API).
  - Прямое скачивание и чтение книг из каталога на E-Ink ридере.
- **Глобальный поиск книг через Bookmate GraphQL**:
  - Вкладка `[ Поиск ]` с компактной панелью поиска и поддержкой ввода с виртуальной клавиатуры.
  - Поиск по миллионам книг каталога по автору и названию.
- **Добавление книг в личные полки («В планы»)**:
  - Кнопка `[ В планы ]` в окне подробностей книги для результатов поиска и каталога.
  - Облачная привязка книги к аккаунту Яндекс ID через API карточек библиотеки (`/profile/library_cards`).
- **Эргономичный E-Ink интерфейс и организация меню**:
  - Реорганизация вкладок на 4 равных кнопки: `[ Читаю ]`, `[ В планах ]`, `[ Каталог ]`, `[ Поиск ]`.
  - Полка «Прочитано», синхронизация и настройки вынесены в модальное `[ Меню ]`.
  - Переименование ридера: «Онлайн» вместо «Lite». Переключатель в шапке: `[ Onyx ]` / `[ Онлайн ]`.
  - Тотальное удаление всех смайликов и эмодзи из кнопок, диалогов и экранов для максимальной четкости шрифтов на монохромных экранах.
- **Оптимизация диалога встроенного OTA-обновления**:
  - Очистка описания обновлений от Markdown-разметки (заголовки `#`, звездочки `**`, код, эмодзи).
  - Компактные кнопки `[ Обновить ]` и `[ Позже ]` без обрезания текста на экранах любого разрешения.

## [v1.3.1] - 2026-10-04

### Features
- **Фоновая асинхронная пагинация (Async Pagination)**:
  - Пагинация вынесена в фоновый `ExecutorService` с версионированием задач (`paginationTaskId`). UI-поток полностью разгружен, что исключает зависания и ошибку Android ANR («Приложение не отвечает»).
  - Оптимизирован алгоритм расчета ширины строк в `TextPaginator` до $O(N)$ (линейное суммирование ширины слов без повторного переизмерения строки).
  - Внедрен потокобезопасный LRU-кэш слоговых переносов в `TeXHyphenator` для частотных русских слов.
  - Сохранение точной позиции чтения (`startCharOffset`) при изменении размера шрифта или полей страницы.
- **Устранение остаточных артефактов E-Ink (Ghosting Fix)**:
  - Замена анимированных спиннеров загрузки `ProgressDialog` на статические E-Ink диалоги без 60fps круговой анимации.
  - Автоматический аппаратный сброс дисплея `EpdController.requestFullRefresh` при закрытии диалогов, в `onResume` и при открытии первой страницы книги.
- **Селектор цвета текста кнопок меню ридера (`btn_eink_text_color`)**:
  - При нажатии кнопок меню текст становится контрастно белым на черном фоне, исключая эффект залипания «черным-по-черному».
- **Защита от наложения текста на нижний колонтитул (Footer Margin Protection)**:
  - Резервирование высоты `footerReservedHeightPx = 44px` в `TypographyConfig` и жесткий барьер отрисовки `maxAllowedTextBottom` в `ReaderCanvasView`.
  - Гарантированный зазор между текстом книги и колонтитулом (номер страницы, глава, процент) составляет > 75 пикселей.

## [v1.3.0] - 2026-10-04

### Features
- **Встроенное обновление приложения с GitHub (OTA Self-Update)**:
  - Автоматическая и ручная проверка наличия свежих релизов в GitHub Releases (`litvaerickson-spec/onyx-yandex-books`)
  - Прямое скачивание APK с прогресс-баром и запуск системного PackageInstaller
  - Полное сохранение базы данных SQLite, авторизации, токенов и кэша скачанных книг при обновлении (без сброса сессии)
  - Кнопка `[ ⬆ Обн. ]` / `[ ⬆ vX.Y.Z ]` в шапке и кликабельный индикатор версии в нижней панели
- **Полная эргономическая переработка диалогового окна «О книге»**:
  - Диалог расширен до 92% ширины и 85% высоты дисплея
  - Аннотация книги занимает более 60% высоты окна (14-16 видимых строк вместо прежних 3) с комфортным межстрочным интервалом 1.2
  - Название книги и метаданные сжаты в аккуратную компактную шапку
  - Блок действий переведен в 2 компактные горизонтальные строки:
    - Строка 1: кнопки чтения бок о бок (50% / 50%): `[ 📖 Onyx Reader ]` и `[ ⚡ Ридер Lite ]`
    - Строка 2: кнопки скачивания/статуса и закрытия: `[ 📥 Скачать EPUB ]` / `✔ В памяти` и `[ ✕ Закрыть ]`

## [v1.2.9] - 2026-10-04

### Features
- **Полноценная облачная синхронизация прогресса с телефона**:
  - Комплексный парсинг Bookmate API (`/profile/library_cards`, `last_reading_position`, `reading_position`, `position`, `percent`, `progress` на карточках и объектах книг)
  - Автоматическое сохранение прочитанного процента, номера главы и параграфа в таблицы SQLite `books` и `progress`
  - Точное возобновление чтения книги с актуального места, где пользователь остановился на смартфоне
- **Редизайн меню ридера Lite по стандартам E-Ink**:
  - Замена сплюснутого ряда из 4 узких кнопок на гармоничную сетку 2×2 с контрастным стилем `@drawable/btn_eink`
  - Высота кнопок 38dp, крупный читаемый шрифт 12sp bold, отсутствие вертикального переноса слов по слогам
  - Добавлены кнопки быстрого закрытия меню и прямого возврата в библиотеку `[📚 В библиотеку]`
- **Эргономичное модальное окно «О книге»**:
  - Полноразмерный вертикальный стек действий: `[📖 Читать в Onyx (NeoReader)]`, `[⚡ Читать в ридере Lite]`, `[📥 Скачать EPUB в память]`, `[✕ Закрыть]`
  - Полное устранение горизонтального сжатия и наложения кнопок диалога на узких экранах ридеров
  - Скроллируемая аннотация с комфортным межстрочным интервалом

### Bug Fixes
- Устранена проблема открытия книги с нулевой главы при наличии облачного или локального прогресса чтения
- Исправлено наложение статуса `• ☁ Сеть` и кнопок действий в карточках списка книг
- Исправлена многоступенчатая выборка позиции чтения из API при сетевых задержках

## [v1.2.8] - 2026-10-04

### Features
- Добавлена постоянная нижняя статус-панель полок (Footer Bar: 30dp) со счетчиком книг `📚 Книг: X`, индикатором страниц и кнопками постраничного перехода `[ ◀ Стр ]` / `[ Стр ▶ ]` — полностью устранена «пустота внизу экрана»
- Поддержка физических кнопок перелистывания Darwin (`PAGE_UP`/`PAGE_DOWN`, `VOLUME_UP`/`VOLUME_DOWN`) для постраничной прокрутки списка книг на главном экране
- Обновлена карточка книги: обложка 62×90dp, аннотация расширена до 3 строк с приятным межстрочным интервалом 1.15, статус книги компактно форматируется в одну строку без обрезки
- Шапка приложения и вкладки сжаты до 58dp (28dp заголовок + 28dp вкладки), устраняя избыточные вертикальные поля

### Bug Fixes
- Устранена вертикальная обрезка текста в кнопках «← Назад», «Клавиатура», «Ввод текста» в шапке браузера авторизации
- Исправлено позиционирование QR-кода в Яндекс ID: периодическая CSS-инъекция и зум 70% скрывают веб-футер, сжимают громоздкие заголовки и центрируют QR-код на экране 758×1024 без скролла
- Устранено усечение бейджа памяти книги до `• ☁ В с...`

## [v1.2.7] - 2026-10-04

### Features
- Полная интеграция со штатным ридером Onyx Boox (NeoReader, AlReader, OReader) через системный Intent и автоматическую регистрацию в MediaScanner
- Переключатель ридера по умолчанию в шапке приложения: `[📖 Onyx ▾]` / `[⚡ Lite ▾]`
- Раздельные кнопки открытия в модальном окне «О книге»: «📖 В Onyx (NeoReader)» и «⚡ В ридере Lite», плюс прямая кнопка скачивания EPUB
- Регулировка полей в меню чтения: переключатель «Поля: Узкие (18px) / Средние (28px) / Широкие (42px)»
- Ультракомпактная верхняя панель и вкладки (уменьшены в 2 раза по высоте, подняты к верхней кромке экрана)
- Полный парсинг ФИО авторов (Имя, Отчество, Фамилия) из всех структур данных Bookmate API

### Bug Fixes
- Устранено обнуление прогресса чтения: локальная БД защищена от перезаписи нулевыми значениями из облака
- Исправлена облачная синхронизация: корректная нормализация процентов (0.0..1.0) и автоматическая фоновая отправка позиции на сервер Яндекса
- Устранено набегание/пересечение текста главы и номера страниц в нижнем колонтитуле
- Исправлено отображение QR-кода на экране авторизации: масштабирование WebView и CSS-инъекция гарантируют свободное размещение QR-кода на экране
- Исправлен вертикальный перенос статуса книги по буквам в карточках полок

## [v1.2.6] - 2026-10-04

### Features
- Deep black monochrome rendering via Software Skia (`hardwareAccelerated="false"`) matching Regal E-Ink mode
- Contrast toggle in reader settings menu: `[ Контраст: Высокий / Обычный ]`
- Automatic bidirectional reading progress synchronization with Yandex Cloud API
- Detailed reader footer displaying current chapter title (`Гл. X/Y • Название`) and global reading percentage (`Стр. P/N (Z%)`)
- Two-line book annotations and offline memory tags (`✔ В памяти` / `☁ В сети`) in shelf cards
- Modal dialog «О книге» with full scrollable annotation, metadata, and actions

### Bug Fixes
- Fixed text clipping on the right edge by matching pagination measurement font metrics with Canvas drawing Paint (Serif Bold)
- Increased physical margins to comfortable 42px on left/right and 36px/44px top/bottom
- Optimized auth screen layout and resized QR code to 170dp, preventing vertical scroll on 758x1024 screens
- Fixed chapter position recovery on initial opening of in-progress books

## [v1.2.5] - 2026-10-02

### Features
- Native EPUB streaming and offline downloading from Bookmate/Yandex Books API (`/content/v4`)
- Lightweight `EpubParser` using `java.util.zip.ZipFile` with OPF spine ordering
- Automatic export to `/sdcard/Books/YandexBooks/` for integration with Onyx system library
- High-contrast E-Ink Carta UI styling with dark active tab markers and 2px borders
- Async cover loader `CoverLoader` with disk and memory caching

### Bug Fixes
- Fixed multi-page user library loading (`per_page=100`)
- Fixed author name parsing from JSON object arrays

## [v1.2.4] - 2026-10-02

### Features
- Multi-channel auth: in-reader browser (Granny/Domik mode), QR code, cloud bridge (ntfy.sh), local Wi-Fi, manual token input
- Custom `Tls12SocketFactory` and X509TrustManager for Android 4.4 KitKat TLS 1.2/1.3 compatibility

## [v1.2.0] - 2026-10-01

### Features
- Initial release of Yandex Books Lite for Onyx Boox Darwin (3, 5, 6)
- Native Canvas rendering engine with low memory footprint (~15-20 MB RAM)
- TeX Hyphenation (Franklin-Liang algorithm) for Russian and English
- Justified text layout without word spacing artifacts
- Hardware page turn key interception for Onyx Boox Darwin
- EPD anti-ghosting waveform refresh control
