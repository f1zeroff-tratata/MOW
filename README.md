# MOWprices — Сборка APK

## Способ 1: Облачная сборка через GitHub Actions (без установки SDK)
1. Создайте новый приватный репозиторий на GitHub.
2. Распакуйте все файлы из архива `MOWprices.zip` и загрузите их в корень репозитория (убедитесь, что скрытая папка `.github/workflows/build.yml` также загружена).
3. Перейдите во вкладку **Actions** в репозитории GitHub — сборка запустится автоматически.
4. Через 2–3 минуты откройте завершенную задачу и скачайте артефакт **MOWprices-debug** (внутри будет `app-debug.apk`).

## Способ 2: Локальная сборка на Windows 11 (Command Line Tools)
1. Установите JDK 17 и Android Command Line Tools, установите пакеты:
   `sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0"`
2. Откройте терминал в распакованной папке `MOWprices` и выполните:
   `gradle assembleDebug`
3. Готовый APK появится по пути: `app/build/outputs/apk/debug/app-debug.apk`.
