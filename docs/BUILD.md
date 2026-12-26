# Сборка и проверка Androksi

[О проекте](../README.md) · [Релизы](https://github.com/VovanichYTV/Androksi/releases) · [Политика конфиденциальности](../PRIVACY.md)

## Среда

Выпуск 2.1.0 проверен с JDK 25, Android SDK Platform 37.1 и Gradle 9.6.0 из репозитория. Для приложения нужны Android 7.0 (API 24) или новее. Используется `targetSdk 37`. В проекте один модуль `app` и встроенная поддержка Kotlin в Android Gradle Plugin.

Укажите `ANDROID_HOME` или путь к SDK в локальном `local.properties`. Используйте Gradle Wrapper из корня проекта. Для первой загрузки зависимостей требуется интернет. В Linux и macOS замените `.\gradlew.bat` на `./gradlew`.

```powershell
git clone https://github.com/VovanichYTV/Androksi.git
cd Androksi
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintRelease
```

Отладочный файл находится в `app/build/outputs/apk/debug/app-debug.apk`. У него другой сертификат подписи. Для проверки на устройстве с установленным официальным выпуском используйте отдельное тестовое устройство или эмулятор.

## Где искать код

| Каталог или класс | Задача |
| --- | --- |
| [MainActivity и ProxyManager](../app/src/main/java/com/androksi/) | Передача ссылки выбранному клиенту, состояние службы, восстановление сеанса |
| [UI](../app/src/main/java/com/androksi/ui/) | Экраны Jetpack Compose, диагностика, мастер Worker и обновления |
| [ProxyCore](../app/src/main/java/com/androksi/core/ProxyCore.kt) | Локальный порт, проверка секрета, двусторонняя передача |
| [RoutePlanner](../app/src/main/java/com/androksi/core/RoutePlanner.kt) | Выбор маршрута для каждого DC и типа трафика |
| [TelegramProbe](../app/src/main/java/com/androksi/core/TelegramProbe.kt) | Проверка технического ответа и одноразового значения запроса |
| [update](../app/src/main/java/com/androksi/update/) | Формат релиза, загрузка, проверка файла и передача установщику |
| [ProjectLinks](../app/src/main/java/com/androksi/ProjectLinks.kt) | Адрес репозитория, ссылки автора и поддержки |

При смене основной сети служба пересматривает маршруты. Пул WebSocket хранит готовые подключения. Проверочные запросы можно повторить, пользовательские пакеты после начала передачи на другой сервер автоматически не пересылаются. Повтором управляет клиент Telegram.

## Тесты

Обычный запуск проверяет локальную передачу, обработку кадров, протоколы, конфигурацию и правила обновлений. В `MediaRelayTest` одна из проверок передаёт по 16 пакетов с полезной нагрузкой 512 КиБ в каждом направлении при неответившем основном маршруте. Результат этого теста не измеряет скорость мобильного интернета.

Сетевые тесты включаются отдельно. Они обращаются к внешним серверам без учётной записи Telegram. Для теста с независимым клиентом нужны Python 3 и пакет `cryptography`. Путь к интерпретатору можно указать в `PYTHON`. Выполните в отдельной сессии PowerShell

```powershell
$env:LIVE_TELEGRAM = "1"
$env:DD_ORACLE = "1"
.\gradlew.bat :app:testDebugUnitTest --rerun-tasks
```

Тесты на Robolectric проверяют поведение после перезапуска, разбор ответов GitHub, адреса внешних ссылок и отрисовку экранов.

```powershell
.\gradlew.bat -PrenderUi :app:testDebugUnitTest --tests "*RenderTest" --tests "*ReleaseMetadataTest"
```

Изображения сохраняются в `app/build/screens/`. Для `connected-sample.png` используются тестовые данные. Результаты проверок находятся в `app/build/reports/` и `app/build/test-results/`.

## Подписанная сборка

Без `keystore.properties` задача `:app:assembleRelease` создаёт неподписанную сборку. Для собственной подписи создайте вне репозитория хранилище ключей. Только локально в корне проекта задайте в `keystore.properties` свойства `storeFile`, `storePassword`, `keyAlias` и `keyPassword`. Не добавляйте файл и ключи в Git.

```powershell
.\gradlew.bat :app:assembleRelease :app:lintRelease :app:testDebugUnitTest
Get-FileHash .\app\build\outputs\apk\release\app-release.apk -Algorithm SHA256
```

## Что ожидает встроенная проверка обновлений

1. Увеличьте оба значения в [app/build.gradle.kts](../app/build.gradle.kts) — `versionCode` и `versionName`. Формат версии — три целых числа через точку.
2. Проверьте APK с помощью `apksigner verify --verbose --print-certs`. Сертификат для обновления должен совпадать с уже установленным.
3. Подготовьте стабильный релиз с тегом `vX.Y.Z` и ровно одним файлом с именем `Androksi-X.Y.Z.apk`. Приложите также `SHA256SUMS.txt` для ручной проверки.
4. После загрузки проверьте, что [API последнего релиза](https://api.github.com/repos/VovanichYTV/Androksi/releases/latest) сообщает `state=uploaded`, правильный размер и `digest` в формате `sha256:…`. Черновики и предварительные версии не участвуют в проверке. Ограничение загрузки — 96 МиБ.

При публикации собственного форка измените адреса в `ProjectLinks` и соответствующие тесты. Подпись форка не совпадёт с подписью официальной версии.
