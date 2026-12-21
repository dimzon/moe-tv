# Реестр исправлений по багрепортам

Учёт пройденных краш-репортов и playback-жалоб: какая сигнатура чем закрыта. Запись добавляется
при разборе каждого нового репорта; письма после разбора кладутся в корзину Gmail.

Статусы: **исправлено** — фикс в main (указать коммит); **уже было** — репорт со сборки старше
фикса, код не нужен; **среда** — дефекта приложения нет (сеть провайдера, мёртвый стрим,
смерть system_server); **мониторинг** — единичный случай без приложения-фикса, смотреть повторы.

## МОЁ ТВ (этот репозиторий)

| Сигнатура / источник | Версии | Симптом | Коммит | Статус |
|---|---|---|---|---|
| `ad222285`, `3099ca05` | 1.20, 1.23 | Room: `Error code 21, connection is closed` в `prepare` (`countAll` у ad222285; `observeContextKeys` у 3099ca05, retrace по 1.23_201) | `89b7bd8` | исправлено |
| `fb43541b` (×4 дубля) | ≤1.23 | `SQLiteDatabaseLockedException` (code 5) в трекере | `6f0dded` (busy_timeout + recoverable) | исправлено |
| `a8fd04a7` | ≤1.23 | краш-цикл миграции из-за дрейфа схемы, лечился в `onOpen` после валидации | `6164e1a` | исправлено |
| lock-файл БД, `5ba37aa5` (1.20, Google TX5 userdebug) | ≤1.21 | `Unable to lock file: owntv.db.lck` (EACCES) при открытии базы | `a0a831a` | исправлено |
| `d43de05e` (1.13, Amlogic TX3Max) | 1.13 | downgrade миграции 11→10 не найден при установке старой сборки поверх | — (destructive fallback осознанно нет, recovery-экран) | уже было / по дизайну |
| `9e8ffbf1` (1.17, Amlogic W2 ATV) | 1.17 | тот же downgrade 11→10 (retrace по 1.17_162: Room `onMigrate` из `TriggerBasedInvalidationTracker.syncTriggers`, IO-поток); БД уже на v11 от старшей сборки, поставлена 1.17 (БД v10) | — (см. `d43de05e`; recovery-экран) | уже было / по дизайну |
| `14aabde3`, `03f96c45`, «1.2 (67)» (без сигнатуры, Allwinner H616) | 1.2, 1.18, 1.22 | NPE в `system_server` `completePauseLocked` при подтверждении паузы | `9d7e0dd`, `0e8fa94` (`SystemCrashFilter`) | исправлено |
| `205a28f2`, `b5338585` (1.16), `10003130` (1.18) | ≤1.19 | `DeadSystemException` в binder-вызовах при смерти system_server | `9d7e0dd` (семейство фильтра) | уже было / среда |
| RuTube signed URL → 404/410 до первого кадра | 1.23 | мгновенный терминал при живом бюджете открытия | `cee454a` (рунг `RESOLVE_FRESH`) | исправлено |
| Сброс соединения до первого кадра (`IO_NETWORK_CONNECTION_FAILED`) | 1.24 | то же, без HTTP-ответа | `e895e95` | исправлено |
| Malformed manifest (200 телом не-`#EXTM3U`) до первого кадра, SaluteTV «ТВОЙ КИНОТЕАТР» | 1.24 | мгновенный терминал за 555 мс | `183482b` | исправлено |
| Смерть декодера посреди стрима (Amlogic `setPortMode`) | 1.23 | reconnect переиспользовал заклинивший кодек и выгорал | `cee454a` (`rebuildDecoderAndRetry`) | исправлено |
| Аудио-столл открытия (Xiaomi «СПАС»: video=true, audio=false) | 1.24 | канал списывался за 4.2 с при бюджете 30 с | `89dfcbf` (`stalledOpenAudioIsDecoder`) | исправлено |
| Медленный старт декодера списывался как мёртвый (SEI Movix Pro) | ≤1.23 | `buffered but never started` при живом старте декодера | `815b1e7` | исправлено |
| Playback-лог 1.25 (Xiaomi MiTV-AFMU0, «Смайлик ТВ») | ≤1.23 (событие 2026-11-22) | `LIVE_NO_FALLBACK`: 16000 ms buffered, video=false audio=true за 4006 ms — тот же шаблон, что у Movix Pro; в экспорте 1.25 событие осталось старым персистентным (формат без url/снапшота, добавлены `a133074`/`7632e09`), свежая диагностика 2026-12-15 здорова (первый кадр 606 ms, READY, routine_stop) | `815b1e7` | уже было |
| Playback-лог 1.25 (TCL Smart TV Pro) | смешанные | группа `LIVE_NO_FALLBACK`: «never opened it (12s)» ×5, «no picture within 30s», buffered-not-started (НТВ), Realtek `setPortMode` (старые события 24.11…06.12, формат без url/снапшота); 15–16.12 «Первый канал» дважды за два дня: 12 с, buffered=0, декодер не создан, ошибки нет (байты были 3–4 с назад), плюс `RuTube play/options NETWORK retry 2/2` | `815b1e7` (buffered-not-started) | уже было / среда (сеть провайдера); 12-с открытие «Первого» без ошибки повторилось — мониторинг |
| Playback-логи: Vontar_X3_2101 (1.25) и MiTV-MOOQ1 (1.29/257) | 1.25, 1.29 | Vontar: «Кино и Жизнь» 404 после свежего resolve (мёртвый livestream); «Абакан 24»/«RUTUBE TV» и MiTV-MOOQ1 «Nickelodeon»: `ACodec … setPortMode failed` до первого кадра с `FAILED_RUNTIME_CHECK` и `IO_UNSPECIFIED` соответственно, decoderRebuilds=0 (код не считался декодерным отказом) | `291b928`, `20c53ee` (кодек в cause chain → REBUILD_DECODER при любом коде) | исправлено; 404 — среда |
| Playback-отчёты 1.25 (Sony BRAVIA 4K VH22) ×4 | 1.25 | пустые: только `stop() cause=background/routine_stop`, декодер не создавался, ни одного события об ошибке | — | не дефект (нет ошибок для разбора) |
| `5d811f3f` (1.13, Amlogic SELENGA_A4) | 1.13 | `ActivityNotFoundException` на явный intent `org.xbmc.kodi/org.xbmc.kodi.Splash` из vendor-прошивки (`PhoneWindow.onKeyUp`) через наш `MainActivity.startActivity`; приложение Kodi не запускает | — | среда (прошивка); кандидат на защитный catch в `startAsHandOff`/`startActivity` |
| Playback-лог 1.25 (Formuler-R S_TURBO_PRO, Android 7 / HiSilicon) | 1.25 | по `bl.rutube.ru`: «Россия 1» — HTTP 403 до первого кадра (15.12, одна запись), СТС/«Пятый» — mid-stream `PARSING_MANIFEST_MALFORMED` после 9/43 мин игры, «МИР» — `BEHIND_LIVE_WINDOW`; диагностика 2026-12-16 — `ERROR_CODE_IO_UNSPECIFIED` каждые ~15 с при рабочих fresh-resolve; старые события — `storeMetaDataInBuffers failed` декодера | `994742d` (malformed manifest mid-stream → reconnect/re-fetch); reconnect с fresh-resolve и immediate-rejoin при behind-live уже были в коде | malformed — исправлено; 403/IO-сбои — среда (edge провайдера), мониторинг |
| `5d811f3f` (1.13, Amlogic SELENGA_A4) | 1.13 | `ActivityNotFoundException` на явный intent `org.xbmc.kodi/org.xbmc.kodi.Splash`, запущенный из `PhoneWindow.onKeyUp` vendor-прошивки через `MainActivity.startActivity` (retrace по 1.13_139); в коде приложения запуска Kodi нет | `620b709` (startActivity ловит ActivityNotFoundException) | исправлено (источник — прошивка) |
| `4264d66a` (1.25, OnePlus 8 Pro) ×2 | 1.25 | `ActivityNotFoundException` на `tg://join?invite=…` из `NavigationBarView` вендорского фреймворка OnePlus («Mojito»); класса NavigationBarView в нашем APK нет (проверено по dex), intent уходит через наш `MainActivity.startActivity` | `620b709` | исправлено (источник — вендорский UI) |
| `8d60507e` (1.25, TCL G07) | 1.25 | `RemoteServiceException: startForegroundService() did not then call startForeground()` для `androidx.work.impl.foreground.SystemForegroundService`; платформенное исключение в main-handler, приложение его не ловит | — (`setForeground` у нас best-effort под `runCatching`) | мониторинг (гонка WorkManager, смотреть повторы) |
| `65c1459c` (1.25, TECNO KM4, Android 15) | 1.25 | `ForegroundServiceDidNotStopInTimeException`: foreground service type dataSync (`SystemForegroundService` WorkManager) не остановился за отведённое время; платформенный лимит Android 15, приложение исключение не ловит | — (та же семья, что `8d60507e`) | мониторинг (WorkManager FGS, смотреть повторы) |
| Playback-логи 1.25/1.27 (Xiaomi MiTV-AFMU0) | 1.25, 1.27 | Nickelodeon ×4: `ERROR_CODE_IO_UNSPECIFIED: Unable to bind a sample queue to TrackGroup with MIME type audio/mp4a-latm`; «Wasabi la chaine anime» malformed manifest до первого кадра (17.12, до фикса `994742d`); БСТ 404 | `994742d` (malformed; событие раньше фикса) | мониторинг (bind-ошибка повторяется на одном канале) / среда (404) |
| Playback-логи 1.25 (Xiaomi MiTV-AFMU0) ×2 дубля | 1.25 | «Первый канал» (c58f…292) `never opened it (12s)`: buffered=0, декодер не создан, resolveOutcome=none, байты шли 3.9 с назад — тот же канал, что у TCL; «БСТ» 404 ×3 (14–16.12); свежая диагностика 16.12 — штатное открытие каналов | `LiveExoWatchdog.OPEN_TIMEOUT_MS` (12 с) уже в коде | мониторинг (12-с открытие повторяется на «Первом») |
| БСТ (`92aa15b4…`), «Волга 24» (`e30732c0…`) 404 | 1.25–1.32 | CDN `bl.rutube.ru` периодически отвечает 404 на подписанный URL, иногда с 404 на сегменты; живая проверка 19.12 и 21.12 (Python, без прокси): play/options 200, манифест 200 `#EXTM3U` — каналы не мёртвы, 404 плавающий | `cee454a` (один fresh resolve на 404) | среда (CDN RuTube), мониторинг |
| Red Bull TV (`45b30eef…`), ТБН (`f0c302d2…`) 404 | 1.32 | живая проверка 21.12 (Python, без прокси): play/options 200 отдаёт URL, манифест на нём — 404 | — | среда (мёртвый/недоступный livestream) |
| `a037a25f` (1.18, Tanix W2) | 1.18 | downgrade миграции 11→10 не найден при установке старой сборки поверх | — (см. `d43de05e`) | уже было / по дизайну |
| `a8fd04a7` (1.22, Google W2 ×2) | 1.22 | «Migration didn't properly handle: channels» — дрейф индексов в схеме | `6164e1a` | уже было (исправлено) |
| «New submission» ×4 (пустые) | 1.25 | тело репорта пустое в самом письме | — | нечего разбирать |
| `570d341a` (1.11, Xiaomi MiTV4-ANSM0, Android 6 / API 23) | 1.11 | `TimeoutException: ThreadedRenderer.finalize() timed out after 10 seconds` на `FinalizerWatchdogDaemon` — платформенный баг финализатора RenderNode на старом устройстве | — (фильтр `CrashRecorder` переживает только main-поток) | среда (платформа); кандидат на отдельный фильтр для finalizer watchdog |
| Playback-лог 1.25 (TCL BeyondTV2, Realtek) | 1.25 | «Пятница» ×6 за 10–15.12: `never opened it (12s)`, декодер инициализирован (`OMX.realtek.video.decoder`), buffered всего 135–670 ms при идущих байтах (2–27 ms назад) — медленный edge, а не заклинивший кодек; позже канал открывается за 2–7 с | `LiveExoWatchdog.OPEN_TIMEOUT_MS` (12 с) — осознанный дедлайн | среда (медленный edge провайдера), мониторинг |
| Playback-лог 1.25 (Hi3751V560, HiSilicon) | 1.25 | в «last crash» — `fb43541b` (SQLite locked, уже закрыт `6f0dded`); «Пятница» 16.12: 12 с без кадра при инициализированном Hisi-декодере, buffered 775 ms, байты идут, resolve 2 с — тот же канал и тот же симптом, что у BeyondTV2 (третий девайс); «СТС» 13.12 — mid-stream `PARSING_MANIFEST_MALFORMED` после 13 мин, как у Formuler-R; в свежей диагностике быстрый zap и открытия за 1–3.5 с | `6f0dded` (краш БД), `994742d` (malformed manifest) | уже было / исправлено (malformed); медленное открытие «Пятницы» — мониторинг |
| Playback-лог 1.26 (TCL Smart TV Pro, MTK) | 1.26 | 17.12: 403-всплеск на `bl.rutube.ru` — «ТНТ» и «National Geographic» получили 403 на свежие signed URL в течение 10 с; NatGeo открылся по тому же URL через 6 с (сброс pre-buffer), «ТНТ» списан за 3.8 с из 30. Ещё: «ТНТ» 14 с без кадра и ошибки (19:03), сетевые сбои edge (`360p` load_error −1, `RuTube play/options NETWORK`) | `e0ea5f1` (403 → один RESOLVE_FRESH) | исправлено (403); сетевые сбои edge — среда |
| Playback-лог 1.27 (254) Ugoos-AM3 (Amlogic, Android 7.1.2) | 1.27 | «РБК» ×6 (17.12 18:21, 21:47): buffered-but-never-started 8–12 с, video=true (metadata type5), аудио не отчитался, Amlogic-декодер, один rebuild; форум подтвердил на 1.26/1.27 и что повторный tune канал оживляет; «СТС» 14.12: mid-stream malformed после 13 мин + всплеск 9 попыток за ~13 с, каждый раз свежий signed URL с телом не-`#EXTM3U`; то же 13.12 у «ЛУЧШИЕ ЭКШН ФИЛЬМЫ»/«ТВОЙ КИНОТЕАТР»; Red Bull TV 404; «Первый канал» 12 с; `RuTube play/options NETWORK` | `fb26338` (одно переоткрытие перед списанием), `994742d` (mid-stream malformed; отчёт старше фикса) | исправлено (stall) / среда (edge отдаёт не-HLS) |
| D-pad по умолчанию листал как список (−1 вверх) | 1.24 | направление обращено относительно CH+/CH− | `89dfcbf` (откат `9a0d00f`) | исправлено |
| `finish()` в RESUMED при выходе ронял Allwinner H616 | ≤1.19 | краш при выходе из приложения | `2fc1608`, `5367c29` (HOME + finish в `onStop`) | исправлено |
| `a7994295` (1.25, UGOOS X4Q) | 1.25 | NPE `getClass()` внутри Media3 `HlsSampleQueue`, фреймов приложения нет | — | мониторинг |
| `600212bb` (1.18, Realtek), `272f7b3f` (1.12, Hartens, Android 9 lowRam) | 1.12, 1.18 | SQLite не открыл БД на `PRAGMA journal_mode`: code 14 (`CantOpen`) и `SQLITE_IOERR_SHMSIZE` (disk I/O error 4874) | — | среда (хранилище/файловая система) |
| `1b29ae20` (1.32/272, Google W2) | 1.32 | `IllegalStateException: attempt to re-open an already-closed object: SQLiteDatabase` в Room invalidation tracker; отчёт помечен `survived` — фильтр `isRecoverableRoomConnectionCrash` пережил его, приложение продолжило работу | `89b7bd8` (семья) | уже было (фильтр отработал) |
| `88952356` (nubia NX709S, Android 9), `dde70cd4` (TWD Projector) | 1.12 | `SecurityException` («no ACCESS_NETWORK_STATE») и `DeadSystemException` на `ConnectivityManager.getActiveNetwork` из `NetworkCallback.onAvailable`/main — connectivity-запрос упал по причинам системы; текущий код ловит обе формы в `isOnlineNow` | `019fbc5` | уже было (исправлено) |
| `98db7c69` (1.28/255, Xiaomi MIBOX4, Android 12) ×2 | 1.28 | `ClassCastException` при рекомпозиции `MyOwnTVShell` (retrace по 1.28_255: `MyOwnTVShell.kt:224`, слот `remember { mutableStateOf(false) }`); явных кастов в файле нет — рассинхрон слотов Compose; у устройства 342 MiB свободной RAM | — | мониторинг (нужен репро) |
| Кластеры 404 у Xiaomi (Лахта Центр, ГТРК Самара, ТОЛК и др.) | 1.24 | свежий resolve тоже 404 — мёртвые livestream-id в каталоге | `cee454a`/`e895e95` уже отработали | среда (каталог провайдера) |
| Tanix W2: variant-фронт `salam-mkl-cps-38` недоступен | 1.24 | `status=-1` на всех вариантах после свежего resolve | — | среда (CDN-edge сети пользователя) |
| Сканирование LAN находит само себя и предлагает PIN-спаривание | dev (sync2) | `classify()` не отсекал собственный `deviceId` | `29edd85` | исправлено |
| D-pad не выходил из текстовых полей sync2 | dev (sync2) | фокус залипал в полях адреса/PIN | `21b2703`, `29edd85` | исправлено |

## SmartRuTube (репозиторий `dimzon/SmartRuTube`, для справки)

| Сигнатура / источник | Версии | Симптом | Коммит | Статус |
|---|---|---|---|---|
| MapDB `EBADF` при сохранении позиции (MiTV) | beta 1.0.712 | `DBException$VolumeIOError` на main-потоке ронял приложение | `3d90e75c` | исправлено |
| `NetworkOnMainThreadException` в `setupProxy` | 1.0.730 | резолв хоста прокси при создании клиента в `Application.onCreate` | `74549117` (2026-11-22) | уже было |
| `StoryboardManager.findSegment` NPE (`List.size/get` на null) | ≤1.0.878 | список вариантов обнулялся между проверкой и чтением | `4fe97885` (2026-11-25) | уже было |
| `DeadSystemException` в `buildAudioRenderers` | beta | system_server умер при создании плеера | — | среда (смерть системы) |
| `ed8727f1` (Ру-Тубыч 1.0.1039, alps E01, Android 5.1 / API 22) ×2 | 1.0.1039 | NPE `Rect.set` в `View.invalidateInternal` из `ViewRootImpl$InvalidateOnAnimationRunnable` — гонка инвалидации фреймворка | — | среда (платформа API 22) |
| `a94b352d` (Ру-Тубыч 1.0.1022, Google W2, Android 11) ×4 + `bac12c1d` (1.0.969, ZTE B861RE) + флуд 1.0.668/1.0.878 | 1.0.1022, 1.0.668, 1.0.878, 1.0.969 | `OutOfMemoryError` (heap ~512 MiB исчерпан) на `FinalizerWatchdogDaemon`; в флуде обёрнут в RxJava `UndeliverableException` (аллокация 536 870 928 B); в `bac12c1d` — «OOM while throwing OOM», без стека | — | среда (память) |
| `e18a669f` (Ру-Торчик 0.1.1 (25), Google W2, Android 11) | 0.1.1 | `IllegalArgumentException: Unexpected char 0xe4 ... in Referer value` — в Referer попал не-ASCII символ из имени торрента (`leberkäsjunkie`), OkHttp требует ASCII | — | другой репозиторий — мониторинг там |
| `5c26408d` (Ру-Торчик 0.1.13 (65), Dolamee_D5, Android 6) | 0.1.13 | `InflateException: Error inflating class TextView` из `Toast.makeText` в `Activity.onKeyDown` | — | другой репозиторий (платформенный inflate тоста) |
| `e281b130` (Ру-Тубыч 1.0.1039, Eltex NV501, Android 4.4 / API 19) | 1.0.1039 | NPE в ExoPlayer2 `BaseRenderer.disable` из `StandaloneMediaClock.getPositionUs` на ExoPlayerImplInternal-потоке | — | среда (старый ExoPlayer2 на API 19) |
| Пустые репорты 1.0.878 / Ру-Тубыч (×8) | 1.0.878 | тело репорта пустое в самом письме | — | нечего разбирать |

## Прочие приложения (только учёт писем)

| Источник | Симптом | Статус |
|---|---|---|
| Ру-Торчик 0.1.14 diagnostic | все сетевые пробы тайматятся (8 с) — сеть устройства | среда |
| Ру-Торчик 0.1.13 (65) diagnostic (OSCAL MARINE 2, Android 15) | декодирован gzip+base64: все 54 пробы к зеркалам rutor.* таймаутят/ConnectException, ни одна стратегия не прошла | среда (сеть устройства) |
| Ру-Торчик 0.1.13 (65) crash `21289ef8` ×2 (TCL UnionTV, Android 9) | `Resources$NotFoundException: String resource ID #0x0` в `TextView.setText` при `Fragment.onStart` | другой репозиторий — мониторинг там |
| Playback-логи без ошибок (Xiaomi 1.24, 1.26/252 MiTV-AFKR0 и др.) | только `routine_stop`/`background`, открытия за 1–2 с, воспроизведение шло | не дефект |
