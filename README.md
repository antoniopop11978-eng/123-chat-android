# Приборка Kaptur (Android)

Цифровая приборная панель 1920×720 для Renault Kaptur. Ветка `kaptur-dash-web`, к мессенджеру отношения не имеет.

- `app/src/main/assets/index.html` — приборка (спидометр, тахометр, машинка, P R N D, D1–D6, свет).
- `MainActivity.kt` — WebView + ELM327 по Bluetooth: скорость, обороты, температура ОЖ, топливо (бак 52 л, сглаживание 20 с), улица.
- Без ELM показывает демо.

## Как получить APK
Каждый push в ветку `kaptur-dash-web` собирает APK в GitHub Actions и выкладывает его в **Releases** (`kaptur-dash.apk`).

## Как пользоваться
1. Сопряги ELM327 в настройках Bluetooth телефона/магнитолы (имя с OBD / ELM / V-LINK / Vgate).
2. Запусти «Приборка Kaptur», разреши Bluetooth.
3. В углу появится «● OBD» — данные идут.

Только чтение: отправляются лишь стандартные OBD-запросы режима 01.
