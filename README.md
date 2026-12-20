# QARMAQSHY QALQAN

Android-приложение (Kotlin) и сервер (FastAPI) для защиты от мошенников в Казахстане.
Проект сделан на основе «Щит KZ» 2.5.12. Логика проверок осталась прежней, поменялись
название, значок и оформление.

- **Приложение:** `kz.qarmaqshy.qalqan`, версия 1.0.0. Ставится рядом со старым «Щит KZ»,
  не заменяя его. Нужен Android 8.0 или новее; `compileSdk` и `targetSdk` равны 34.
- **Оформление:** тёмно-синяя шапка, золотые акценты, белые карточки на тёплом светлом фоне.
  Есть светлая и тёмная тема, язык переключается между РУС и ҚАЗ.

## Что умеет

1. **Номер на спам и мошенничество.** Номер сначала оценивается на телефоне по базе, префиксам
   и одноразовым номерам. Потом его проверяет сервер (`/check-number`, `/check-disposable`,
   `/check-getcontact`).
2. **Ссылки.** Проверяются на телефоне и на сервере (`/check-url`). Можно «Поделиться» ссылкой
   из любого приложения.
3. **QR-коды.** Сканер ZXing, адрес из кода уходит на проверку ссылки.
4. **Фразы мошенников в тексте, СМС и WhatsApp** (RU + KZ). Работает на телефоне
   (`LocalAnalyzer.kt`) и на сервере (`/check-text`, `text_analyzer.py`).
5. **Чеки Kaspi и других банков.** Фото, скриншот, PDF или ссылка на чек
   (`/check-receipt`, `/check-receipt-url`).
6. **История звонков.** Каждый номер можно отметить как «Мошенник» или «Проверенный».
   Есть чёрный список.
7. **Фото и видео, созданные нейросетью.** Модель ONNX на телефоне и проверка на сервере
   (`/check-media`).
8. **Голосовые из WhatsApp и Telegram.** Приложение проверяет, не сгенерирован ли голос ИИ.
   Файл передаётся через «Поделиться» (`/check-voice-note`). Есть и проверка голоса во время
   звонка (`/voice-live/score`, `/analyze-audio`).
9. **Роль «Определитель номера и защита от спама».** Через `CallScreeningService`.
   Приложение никогда не сбрасывает звонок само. При росте риска телефон вибрирует.
10. **Автопоиск живого сервера.** Приложение получает адрес туннеля через подписанный
    ECDSA канал ntfy (`AutoServer.kt`). Если адрес не пришёл, есть запасной сервер.
    Адрес можно задать и вручную в «Настройках».

## Сборка приложения

```bash
cd android
cp channel.properties.example channel.properties   # topic и pubkey канала автоадреса (не публиковать)
./gradlew assembleRelease     # или assembleDebug
```

- **Модели `.onnx`** в `app/src/main/assets/models/` не входят в репозиторий, потому что весят
  больше 500 МБ. Их нужно положить туда отдельно.
- **Библиотеки для офлайн-сборки** (onnxruntime) хранятся в локальном Maven `android/localrepo`.
- **Ключ подписи release** лежит вне проекта, в `~/.secrets/shield_release.properties` или
  в файле из переменной `SHIELD_SIGNING_PROPS`. Если ключа нет, release-сборка получится
  неподписанной.
- **Снимки экранов** делает `./gradlew testDebugUnitTest --tests 'kz.shield.app.ScreenshotLight'`
  и складывает их в `app/build/screenshots`.

## Сервер

```bash
cd server
python -m venv .venv && . .venv/bin/activate
pip install -r requirements.txt
uvicorn app.main:app --host 0.0.0.0 --port 8000
```

`GET /health` показывает, жив ли сервер и загружены ли модели. Ключи (`JOJ_API_KEY`,
VirusTotal и другие) задаются только переменными окружения и в репозиторий не попадают.

## Структура

```
android/   приложение (Kotlin, экраны строятся кодом, стиль в Ui.kt и res/values*/colors.xml)
server/    сервер FastAPI (app/), тесты (tests/)
docs/      README и история изменений «Щит KZ» 2.5.12
```

Названия пакетов в исходниках (`kz.shield.app`) оставлены прежними, чтобы не переписывать
файлы. Отдельная установка обеспечена новым `applicationId`.

## Экраны

<img src="docs/screenshots/main_light.png" width="260"> <img src="docs/screenshots/history_light.png" width="260"> <img src="docs/screenshots/main_dark.png" width="260">

## Скачать приложение (Android APK)

- [**Скачать полную версию (614 МБ)**](https://github.com/beknurssss25-bit/QarmaqshyQalqan/releases/download/v1.0.0/QARMAQSHY_QALQAN.apk) — полная подписанная сборка со встроенными офлайн ИИ-моделями (проверка фото, видео и голосовых работает и без интернета).
- [**Скачать упрощённую версию (83 МБ)**](https://github.com/beknurssss25-bit/QarmaqshyQalqan/releases/download/v1.0.0/QARMAQSHY_QALQAN_lite.apk) — облегчённая сборка без встроенных офлайн-моделей (проверки идут через сервер).

Все файлы также доступны на [странице релиза v1.0.0](https://github.com/beknurssss25-bit/QarmaqshyQalqan/releases/tag/v1.0.0).
