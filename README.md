# Карта тривог (Android TV)

Власна векторна карта повітряних тривог і загроз України: темний плаский стиль, межі областей і районів, кольорові тривоги, мітки загроз, плавне керування пультом. Дані — від NEPTUN (https://neptun.in.ua). Застосунок неофіційний.

## Дані й ліцензії

- **Тривоги та загрози:** відкритий API NEPTUN без ключів (https://neptun.in.ua/developers, умови https://neptun.in.ua/api-terms): WebSocket `wss://neptun.in.ua/api/v1/stream` (живий потік), а як резерв REST `/api/v1/alerts` і `/api/v1/threats` не частіше ніж раз на 30 с (ліміт умов — 5 с). Потрібна атрибуція: вона завжди видна внизу екрана. Застосунок відрекомендовується власним User-Agent `KartaTryvog/1.0`; Cloudflare-перевірок він не обходить.
- **Межі:** `oblasts.geojson` і `raions.geojson`, на які посилається документація API (ключі збігаються з ключами тривог). Окремої ліцензії на межі NEPTUN не вказує, тому файли не вкладені в репозиторій: застосунок завантажує їх і кешує на пристрої (оновлення раз на добу, далі працює офлайн з кешу).
- Бібліотеки: OkHttp (Apache-2.0), AndroidX (Apache-2.0). Логотип NEPTUN не використовується. Те саме є в меню «Про застосунок і ліцензії».
- NEPTUN — агрегатор, не офіційна система оповіщення; дані можуть бути неточними чи запізнюватися.

## Керування

| Кнопка | Дія |
| --- | --- |
| Стрілки | плавний зсув (чим довше тримаєте, тим швидше; одне натискання — невеликий крок) |
| CH▲/CH▼, Page Up/Down, +/− (також VOL▲/▼, якщо пульт їх віддає застосунку) | масштаб (утримання — плавний) |
| OK (коротко) | наблизити ×5 / повернутися до огляду |
| OK (довго) або Menu | меню |
| Back | вся Україна, далі подвійний Back — вихід |
| 0, Play/Pause, червона, Info | швидко «вся Україна» |

Хрестик у центрі — курсор: зліва вгорі показано область/район під ним і статус тривоги. Назви областей з'являються від ×1.5, районів від ×3.2, підписи загроз від ×2.4. Меню містить резервну веб-карту NEPTUN (офіційний embed), якщо власна не може завантажити дані.

## Збірка

```sh
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Background alerts for Львівська область
- `AlertsService` (foreground service, silent minimal notification) keeps the NEPTUN WebSocket alive; started on boot, after the app is updated and whenever the app is opened.
- On a new Lviv alert / level change it shows a full-screen overlay over any app (`SYSTEM_ALERT_WINDOW`); OK/Back dismiss, "Відбій" when it ends. Alarm-stream sound, switch in Menu.
- One-time grants (adb): `appops set ua.webtv.alerts SYSTEM_ALERT_WINDOW allow`, `dumpsys deviceidle whitelist +ua.webtv.alerts`.
- Debug build test: `adb shell am broadcast -a ua.webtv.alerts.DEBUG_ALERT --es level red|yellow|none|off`.
- VOL zoom: AccessibilityService, `settings put secure enabled_accessibility_services ua.webtv.alerts/ua.webtv.alerts.KeyService` + `accessibility_enabled 1`.

## Siren sound credits
`app/src/main/res/raw/siren.mp3` is a 14 s excerpt (trimmed, mono, loudness-normalised, MP3) of
"Air Raid Alert - Ukraine during russian invasion 2022" by Lystopad, Wikimedia Commons, licence CC BY-SA 4.0
(https://creativecommons.org/licenses/by-sa/4.0), source:
https://commons.wikimedia.org/wiki/File:Air_Raid_Alert_-_Ukraine_during_russian_invasion_2022.ogg
The excerpt stays under CC BY-SA 4.0. Plays on the alarm stream only for a new Lviv alert / level change; "Відбій" uses a short tone.
