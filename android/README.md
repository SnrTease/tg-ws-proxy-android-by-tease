# TG WS Proxy для Android

Нативный Android-порт **TG WS Proxy**: локальный MTProto-прокси на телефоне, который
пускает трафик Telegram через WebSocket (`kwsN.web.telegram.org`), а при недоступности —
через Cloudflare Proxy / Cloudflare Worker / прямой TCP. Логика ядра перенесена с
Python-версии (`proxy/`) на Kotlin один в один и проверена тестами против оригинала.

```
Telegram (Android) → MTProto-прокси 127.0.0.1:1443 → WebSocket (TLS) → Telegram DC
                                                   ↘ CF Worker / CF Proxy / TCP (fallback)
```

## Возможности

- Прокси работает в **foreground-сервисе** с уведомлением (активные соединения, трафик, кнопки «Остановить» и «Telegram»).
- **Подключить в Telegram** одной кнопкой (`tg://proxy?...`) или скопировать ссылку.
- Пул WebSocket-соединений к DC, domain fronting, fallback через CF Proxy (автосписок доменов с GitHub или свои домены), CF Worker и TCP — как в десктопной версии.
- Настройки как в десктопном трее: IP/порт/ключ, DC → IP, CF Proxy, CF Worker, отключение TLS, размер пула, буфер, тестовые DC, подробный лог.
- В отличие от десктопа, CF-домены перебираются не строго по одному, а параллельно (до 3 сразу, со сдвигом 1 с), а сбойные домены на 5 минут уходят в конец очереди. Так fallback укладывается в 1–2 с и Telegram не считает прокси недоступным.
- Кнопки **«Тест»** для проверки доступности CF-доменов и Worker.
- Экран **логов** (с цензурой доменов, как в оригинале), «Поделиться» и «Очистить».
- Плитка в **быстрых настройках**, **автозапуск** при включении телефона, опция wake lock.
- Интерфейс на русском и английском (по языку системы; на Android 13+ можно выбрать язык приложения в настройках системы).

Не перенесено (функции для серверного развёртывания, на телефоне не нужны):
Fake TLS (`ee`-ключи), PROXY protocol, HTTP/2-мультиплексирование медиа через Cloudflare
(медиа в этом случае идёт через обычный CF WebSocket fallback), проверка обновлений.

## Установка и использование

1. Установите APK (нужен Android 8.0+). Разрешите установку из неизвестных источников, если система попросит.
2. Откройте приложение → **Запустить**. На Android 13+ разрешите уведомления.
3. Нажмите **Подключить в Telegram** — Telegram предложит включить прокси.
   Вручную: Telegram → Настройки → Данные и память → Прокси → Добавить прокси → MTProto,
   сервер `127.0.0.1`, порт `1443`, ключ — `dd…` с главного экрана приложения.
4. Нажмите **Отключить оптимизацию** в карточке «Работа в фоне», чтобы Android не усыплял прокси.

Если не грузятся фото/видео — в настройках DC → IP оставьте только `4:149.154.167.220`
или очистите поле. Подробнее о своих доменах и Worker: [CfProxy.md](../docs/RU/CfProxy.md),
[CfWorker.md](../docs/RU/CfWorker.md).

## Сборка

Требуется JDK 17+ и Android SDK (platform 36). Из папки `android/`:

```bash
./gradlew assembleRelease
```

APK: `app/build/outputs/apk/release/app-release.apk` (debug: `app/build/outputs/apk/debug/app-debug.apk`).

Release-сборка для удобства подписана debug-ключом (`app/build.gradle.kts`). Перед
публикацией где-либо замените `signingConfig` на свой ключ.

## Тесты

```bash
./gradlew test          # паритет с Python-ядром + WebSocket-фрейминг
./gradlew test -Pe2e    # end-to-end: настоящий req_pq_multi к серверам Telegram через прокси
```

Тестовые векторы (`app/src/test/resources/vectors.json`) генерируются из оригинального
Python-кода: `python android/tools/gen_test_vectors.py` (из корня репозитория, нужны
зависимости Python-версии).

## Соответствие модулей

| Python (`proxy/`)      | Kotlin (`app/src/main/java/com/tgwsproxy/android/core/`) |
|------------------------|-----------------------------------------------------------|
| `tg_ws_proxy.py`       | `ProxyServer.kt`, `Obfuscation.kt`                         |
| `bridge.py`            | `Bridge.kt`, `MsgSplitter` в `Obfuscation.kt`              |
| `raw_websocket.py`     | `RawWebSocket.kt`                                          |
| `pool.py`              | `Pools.kt`                                                 |
| `config.py`, `balancer.py` | `ProxyConfig.kt`, `CfDomains.kt`                       |
| `utils.py`, `stats.py` | `Constants.kt`, `Stats.kt`, `ProxyLog.kt`                  |
| `ui/connectivity.py`   | `Connectivity.kt`                                          |

Android-часть: `service/` (foreground-сервис, плитка, автозапуск), `data/` (настройки),
`ui/` (Jetpack Compose).
