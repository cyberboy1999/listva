# Листва

Локальные заметки и чек-листы для Android 13 и новее. В приложении есть поиск, архив, корзина, совместное редактирование текстовых блоков и вложений, календарь, напоминания, виджеты, локальные копии и зашифрованный сейф. Интерфейс доступен на русском и английском, со светлой, тёмной и AMOLED-темами.

## Сборка

Нужны JDK 21, Android SDK Platform 37 и Platform Tools. Укажите путь к SDK через ANDROID_HOME или в локальном local.properties. На Windows выполните `gradlew.bat assembleDebug`. На Linux и macOS выполните `./gradlew assembleDebug`.

Debug APK находится в app/build/outputs/apk/debug. Задачи assembleRelease и bundleRelease создают APK и AAB. Локальная тестовая подпись настраивается файлом private/test.jks с псевдонимом listva и паролем из private/key.properties.secret. Для публикации нужен отдельный ключ.

Для установки через ADB найдите серийный номер устройства командой adb devices -l. Выполните adb -s SERIAL install -r APK, заменив SERIAL и APK. Отладочная и релизная сборки имеют разные идентификаторы.

[Резервное копирование и восстановление](docs/backup.md) · [Результаты проверок](TEST_REPORT.md) · [Ограничения](KNOWN_LIMITATIONS.md)
