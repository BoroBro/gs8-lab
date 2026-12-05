# Приборка и HUD на GAC GS8: архитектура, возможности, план

> Рабочие заметки по реверсу прошивки (ГУ 2023, V3.1-20230925, Android 9) + практика из чата.
> Разобраны модули: MeterController, ZHLogic, ZHCanService, HUR 4.0.0.

> ⚠️ **Разделы ниже до «РЕВИЗИЯ 05.12.2026» содержат два опровергнутых вывода**
> (источник манёвров и адресат `bindService`). Актуальная картина — в разделе РЕВИЗИЯ в конце файла.

## TL;DR (с поправками к ранним выводам)

- **HUD управляется ГУ** (ранее ошибочно писал «не управляется»). Есть отдельная
  подсистема AR-HUD в ZHLogic + ZHCanService — она и рисует стрелку манёвра на стекле.
- **Контент манёвра на ОБА дисплея идёт от штатной «Карты»/NDrive** через приватный
  AIDL, привязанный жёстко к пакету `com.kartatech.kartaauto.roctec.gac60ui`.
- **Броадкасты AutoNavi/Cld — только СТАТУС навигации** (идёт/стоп/фон), НЕ контент.
  Стрелку на дисплей броадкастом не нарисовать.
- Поэтому **вывод навигации Android Auto на приборку/HUD без рута невозможен.**

## Два независимых тракта (оба — от «Карты»)

| Дисплей | Путь | Привязка |
|---|---|---|
| **AR-HUD** (стекло) | Карта → ZHLogic `LuoTeNaviManager` (AIDL `com.ndrive.common.services.aidl.INaviInterface`) → ZHCanService `ArHudSender` → CAN → AR-HUD | пакет `com.kartatech...gac60ui` |
| **Приборка** | Карта → `com.zhonghong.navi_client` (`INaviStateInterface`+`INaviStateCallback`) → MeterController `MapProcessor`→`MapBus` → `MeterCanBus` → CAN 0x33E/0x339/0x38F/0x351 | тот же пакет |

Оба `bindService` зашиты на пакет «Карты» — внешнему приложению туда не встать.

## HUD / AR-HUD

- `ZHLogic/.../logic/model/navi/LuoTeNaviManager.java` биндится к NDrive AIDL «Карты»,
  получает манёвры и кормит AR-HUD через `ZHCanService/.../can/sender/arhud/ArHudSender`.
- `ArHudInfo` / `IArHudSet` — это **конфиг/статус HUD** (вкл/выкл, яркость, высота,
  угол, флаг NAV, ADAS Cruise/TSR), НЕ контент манёвра.
- `MeterController/bridge/HudBus.java` — пустая заглушка; это НЕ канал HUD.
  Настоящий канал HUD — ZHLogic → ArHudSender (отдельно от MeterController).

## Приборка (cluster)

- `MapProcessor` (MeterController) подписывается `INaviStateCallback`, транзакции:
  `onDestinationInfoCallback`(1), `onCurrentManeuverCallback`(2),
  `onNextManeuverCallback`(3), `onNearbySchoolCallback`(4),
  `onNextSpeedCameraCallback`(5), `onNextSpeedSignCallback`(6),
  `onNextLaneInfoCallback`(7), `onMapScreenVisibilityChanged`(8).
- Переводит их в `MapBus.sendNaviXxx()` → CAN. Гейт: `sys.gis_status` + `isNavigationRunning()`.

### Что приборка умеет показать (CAN-поля)
- Навигация: статус; иконка манёвра TBT (`MapIcon.getTBTValue`); иконка кольца;
  дистанция до манёвра + прогресс-бар + единицы; дистанция до цели + единицы;
  ETA часы/минуты; флаг смены дороги; **название дороги текстом** (0x38F,
  до 6 символов unicode за кадр); статус GPS-сигнала; полосность; камеры; знаки скорости.
- Медиа/телефон/источник — отдельные шины (MediaBus/PhoneBus/PanelSourceBus).

## Броадкаст-навигаторы (AutoNavi/CareLand) — только статус

- `ZHLogic/.../navi/NaviHandlerFactory` по умолчанию даёт `AutoNaviHandler`
  (или `CldNaviHandler`, если `naviType == CLD_NAVI`).
- `BaseNaviBroadcastHandler` слушает `AUTONAVI_STANDARD_BROADCAST_SEND`, но
  `AutoNaviHandler.onNaviBroadcastReceiver` достаёт только `KEY_TYPE==10019`
  (`EXTRA_STATE`: 8=старт ведения, 9=стоп, 13/14=звук, 2/3/4=exit/front/bg).
  **Контент манёвра (иконка/дистанция) из броадкаста НЕ берётся.**
- Вывод: AUTONAVI-broadcast годится лишь как сигнал «навигация идёт», не как источник стрелки.

## AIDL-контракты (задел под рутовый вариант)

- HUD: `com.ndrive.common.services.aidl.INaviInterface` / `INaviStateProvider`.
- Приборка: `com.zhonghong.navi_client.INaviStateInterface` + `INaviStateCallback`
  (транзакции см. выше).
- Конфиг HUD: `IArHudSet` (`setHUD_NAV/OffSt/BrightnessSt/AngleSt/HeightSt/ADAS...`).

## Практика из чата сообщества (Telegram, GAC GS8 gen2)

- **Нав на приборке/HUD = штатная функция встроенного GIS (amap/«Карта»), есть только
  на «ПИ»-прошивке (параллельный импорт с карплеем/HUR). На дилерских (ОД) — нет вообще.**
- Приборка имеет несколько **режимов экрана, переключаемых кнопкой `VIEW` на руле**
  (стандарт / круиз / визуализация авто / нав-вид).
- **2ГИС** заявляет проецирование маршрута на HUD и на цифровую приборку через
  Apple CarPlay и Android Auto — но на практике в чате это ещё не отлажено (вопросы без ответа).
- Инженерное меню приборки (QNX):
  - старое: экран «Расход топлива» → быстро ~10× `OK` → пароль `10110000` (вверх=0, вниз=1);
  - новое (окт-2026): экран пробега → зажать `VIEW` (долгое +1 c) → быстро `ВВЕРХ→ВНИЗ→VIEW` за 5 c.
  Это для конфигурации иконок/параметров, НЕ для включения карты.

## Эмпирика (29.11.2026, в машине)

- Компоненты на месте: «Карта» `com.kartatech...gac60ui` ✓, `MeterService` (priv-app) ✓.
- Запустили штатную «Карту»: **на HUD появилась стрелка манёвра ✓**, на приборке — нет.
  Причина вероятно: не было GPS-фикса/маршрута (под крышей) и/или не выбран нав-режим приборки (`VIEW`).

## Как проверить без неба — фиктивный GPS (mock location)

- gs8-lab (v0.3) умеет работать **mock-провайдером** `GPS_PROVIDER` и «везти» фиктивный
  маршрут. Тогда штатная «Карта» строит маршрут и ведёт по фиктиву → приборка/HUD показывают нав.
- Включить: Настройки → Для разработчиков → «Приложение для фиктивных местоположений» → gs8-lab.
- Ограничение: если «Карта» читает GPS не через Android LocationManager, а напрямую из HAL, mock может не подхватиться — проверяем эмпирически.

## Вывод по «Android Auto → приборка/HUD»

- **Без рута — нельзя:** контент манёвра завязан на AIDL «Карты» (зашитый пакет), а
  броадкаст-путь даёт только статус.
- **С рутом:** поднять сервис с теми же AIDL (NDrive для HUD, navi_client для приборки)
  и кормить его из `NAVIGATION_UPDATE` HUR. Контракты известны.
- **Без рута практично:** штатная «Карта» для приборки/HUD + Android Auto отдельно;
  либо попробовать **2ГИС** как заявленный путь AA → HUD/Cluster.

## Обновление (29.11.2026): mock-GPS и почему приборку не включить с ГУ

Эмпирика через mock-GPS (gs8-lab v0.3 как провайдер `GPS_PROVIDER`):
- Штатная «Карта» подхватила фиктивный фикс и повела маршрут (манёвр, дистанция, ETA).
- **HUD показал стрелку манёвра ✓. Приборка — нет**, даже при переключении режимов кнопкой `VIEW`.

Почему приборку не включить со стороны ГУ (из кода):
- И приборка (MeterController `navi_client`), и HUD (ZHLogic `LuoTeNaviManager`) биндятся к
  **одному** нав-сервису «Карты» через `com.ndrive.common.services.aidl.INaviInterface` и
  вызывают **`setWidgetStateControl(provider)`** — это **один слушатель**: кто
  зарегистрировался последним, тот и получает манёвры. Сейчас их забирает HUD.
- **Штатной настройки «навигация на приборке» в прошивке нет** (ни ключа, ни свойства).
- Режим/страницу приборки задаёт **сама приборка (QNX) кнопкой `VIEW`**: ГУ только читает
  `IcmInfo.DisplayID`/`DisplayTheme`/`ICM_DispButtonSt`, а `IIcmSet` (HU→приборка) содержит
  лишь конфиги (язык, единицы, предупреждения) — **сеттера нав-страницы нет**.
- Прошивка 2024 (`ZHLogic_v2`) нав-архитектуру не меняет: те же обработчики, тот же ICM-интерфейс.

**Вывод:** вывод навигации на приборку с ГУ «малой кровью» не включается — упирается в
конфиг/прошивку самого кластер-MCU (QNX) и в одиночный `setWidgetStateControl`. HUD даёт
стрелку манёвра и остаётся рабочим выводом.

**Инструмент:** gs8-lab v0.3 с mock-GPS — переиспользуемый стенд для нав-тестов без неба.

---

# РЕВИЗИЯ 05.12.2026 — тракт определён точно, две прежние версии опровергнуты

Перепроверено по дампу `DUMP_V3.1-20230925` (`system_a.bin`, debugfs → APK → androguard).
Разобраны `ZHLogic.apk`, `ZHCanService.apk`, `MeterController.apk`, **`ZHLauncher.apk`**.

## Что было неверно

1. **«Карта → ZHLogic `LuoTeNaviManager` → AR-HUD»** — неверно.
   `LuoTeNaviManager` биндится к «Карте» (`setPackage("com.kartatech.kartaauto.roctec.gac60ui")`),
   но вызывает **единственный** метод `setHeadlightState(boolean)` — это тема день/ночь карты.
   Манёвров он не передаёт.
2. **«MeterController биндится к пакету «Карты»»** — неверно.
   `NaviSubManager.initManager()` делает `setPackage("com.zhonghong.launcher")`.
   Посредник — **ZHLauncher**, а не «Карта».

## Действительный тракт

```
«Карта» automotive_roctec (com.kartatech.kartaauto.roctec.gac60ui, /system/priv-app)
    │   NDrive AIDL com.ndrive.common.services.aidl.INaviInterface
    │   ZHLauncher NaviManager → setWidgetStateControl(provider)
    ▼
ZHLauncher (com.zhonghong.launcher, sharedUserId=android.uid.system)
  com.zhonghong.cardbar.service.NaviStateService
    · implements com.ndrive.common.services.aidl.INaviStateProvider
    · addNaviStateProvider(this) в NaviManager
    · ВЕЕРНАЯ рассылка через RemoteCallbackList  ← не единственный слушатель
    · AIDL com.zhonghong.navi_client.INaviStateInterface
    · exported=true, permission ОТСУТСТВУЕТ, action com.zhonghong.navi_client_action
    ▼
MeterController  MapProcessor → MapBus → MeterCanBus → android.zhonghong.mcuservice.CanProxy
    ▼
CAN 0x339 / 0x33E / 0x351 / 0x38F / 0x381 / 0x399 / 0x3B1  →  приборка + AR-HUD
```

Поправка к прежнему выводу о «едином слушателе»: на участке ZHLauncher → клиенты стоит
`RemoteCallbackList`, то есть **подписчиков может быть много**. Наше подключение
не отбирает данные у MeterController. Единственный слушатель — только выше,
на участке «Карта» → ZHLauncher (`setWidgetStateControl`).

## Контракты

`INaviStateInterface` (дескриптор `com.zhonghong.navi_client.INaviStateInterface`):

| код | метод |
|---|---|
| 1 | `registerNaviStateCallback(INaviStateCallback)` |
| 2 | `unregisterNaviStateCallback(INaviStateCallback)` |
| 3 | `isNavigationRunning()` → boolean |

Сеттеров нет → **втолкнуть свои манёвры через этот интерфейс нельзя, только читать.**

`INaviStateCallback` (дескриптор `com.zhonghong.navi_client.INaviStateCallback`):

| код | метод |
|---|---|
| 1 | `onDestinationInfoCallback(String)` |
| 2 | `onCurrentManeuverCallback(String)` |
| 3 | `onNextManeuverCallback(String)` |
| 4 | `onNearbySchoolCallback(String)` |
| 5 | `onNextSpeedCameraCallback(String)` |
| 6 | `onNextSpeedSignCallback(int)` |
| 7 | `onNextLaneInfoCallback(String)` |
| 8 | `onMapScreenVisibilityChanged(boolean)` |

Порядок объявления в .aidl менять нельзя — коды транзакций назначаются по порядку.

## Схема данных (Gson-бины navi_client)

`InstructionInfo` — манёвр (`onCurrentManeuverCallback` / `onNextManeuverCallback`):
`direction` (String), `distance_to_instruction` (float, м), `instruction` (String),
`street_name` (String), `exit_number` (int), `show_exit_number` (bool),
`is_checkpoint` (bool), `is_destination` (bool).

`DestinationInfo` — цель (`onDestinationInfoCallback`):
`destination_name`, `distance_to_destination`, `remaining_time`, `arrival_time` (все String).

## instruction → код иконки TBT на CAN (MeterController `MapIcon`)

Эмпирика 05.12.2026 (сниффер на живом ГУ): в JSON манёвра приходят **два** поля —
`instruction` со значениями вида `GoLeft` и `direction` с грубой стороной `LEFT`/`RIGHT`.
Ключом таблицы ниже служит **`instruction`**; подтверждено по байткоду:
`MapProcessor$1.onCurrentManeuverCallback` вызывает `getTBTValue(p7.getInstruction())`.
Пример реального кадра:

```json
{"instruction":"GoLeft","direction":"LEFT","is_destination":false,
 "is_checkpoint":false,"show_exit_number":false,"exit_number":1,
 "street_name":"Зверинецкая улица","distance_to_instruction":65.475204}
```

`onDestinationInfoCallback` приходит дважды — сперва только с именем цели, затем полностью:

```json
{"destination_name":"Измайловское шоссе","distance_to_destination":"1928.9175",
 "arrival_time":"15:16","remaining_time":"5мин"}
```

Дистанция до цели — строка в метрах, время — локализованная строка.


| direction | TBT | direction | TBT |
|---|---|---|---|
| GoBackRight / GoBackWhenPossibleRight | 1 | GoRRoundaboutRight | 19 |
| GoSharpRight | 2 | GoRRoundaboutAhead | 21 |
| GoRight | 3 | GoRRoundaboutLeft | 23 |
| GoSoftRight | 4 | GoBackRRoundabout | 25 |
| GoAhead / GoAheadOnto / KeepAhead / KeepAheadOnto | 5 | ExitFerry | 26 |
| GoSoftLeft | 6 | Destination | 30 |
| GoLeft | 7 | EnterRRoundabout | 99 |
| GoSharpLeft | 8 | EnterLRoundabout | 120 |
| GoBackLeft / GoBackWhenPossibleLeft | 9 | GoLRoundaboutLeft | 132 |
| GoBifurcationRight | 11 | GoLRoundaboutAhead | 133 |
| GoBifurcationLeft | 12 | GoLRoundaboutRight | 134 |
|  |  | GoBackLRoundabout | 135 |

Неизвестный `direction` → `getTBTValue` возвращает 0.

## Бонус: управление навигацией из обычного приложения (ЗАПИСЬ)

`NaviStateService.onStartCommand` принимает `action=com.zhonghong.navi_client_action`
и `putExtra("cmd", N)` — без permission, без рута:

| cmd | действие |
|---|---|
| 10044 | `launchNavi()` — открыть штатную навигацию |
| 10045 | если нав-приложение сверху — уйти на домашний экран |
| 10046 | `stopNavigation()` — прекратить ведение |
| 10047 | `searchHome()` — маршрут «домой» |
| 10048 | стоп + поиск АЗС рядом |

## Вывод по задаче «манёвры бокса на HUD»

- **Читать штатный поток манёвров — можно без рута и без permission.** Это и делает сниффер.
- **Втолкнуть свои манёвры в штатный тракт без рута — нельзя:** `INaviStateInterface`
  не имеет сеттеров, а выше ZHLauncher биндится к «Карте» по жёстко заданному пакету.
- **Рабочий путь без рута:** штатная «Карта» получает позицию от нашего mock-GPS
  (то есть от бокса) и сама кормит HUD. Эмпирика 29.11 это подтвердила — стрелка на HUD была.
  Остаётся вопрос постановки цели в «Карте»; `cmd 10047` (домой) и `10044` доступны.
- **С рутом:** поднять сервис с AIDL `INaviStateProvider` и зарегистрировать его
  в `NaviManager` вместо «Карты», либо подменить пакет «Карты». Контракты выше.

## Сниффер (gs8-lab v0.4)

`NaviSniffer` + реконструированные .aidl. Только чтение: `bindService` к
`com.zhonghong.launcher` / `com.zhonghong.navi_client_action`, `registerNaviStateCallback`,
журнал всех восьми колбэков с разбором полей и вычислением кода TBT.
Параллельно пишет броадкасты HUR `NAVIGATION_UPDATE` и `AUTONAVI_STANDARD_BROADCAST_SEND` —
чтобы сопоставить штатный поток с потоком из бокса по времени.

Журнал: `/sdcard/Android/data/com.gs8.lab/files/navisniff-<дата>.log`
(удаляется вместе с приложением). Кнопка «Журнал → logcat» дублирует файл в logcat
под тегом `GS8Sniff` — так его удобно снять мостом: `adb logcat -d -s GS8Sniff`.

---

# Эмпирика 05.12.2026 — снят живой поток штатной навигации

ГУ `full_ac8x_demo-userdebug 9 PI`, штатная «Карта» ведёт маршрут, сниффер gs8-lab
подписан на `NaviStateService`. Поездка ~5 минут по Измайлово, журнал 443 строки.

## Подписка работает без рута

```
bindService(com.zhonghong.launcher / com.zhonghong.navi_client_action) -> true
onServiceConnected: ComponentInfo{com.zhonghong.launcher/
                    com.zhonghong.cardbar.service.NaviStateService}
registerNaviStateCallback OK
```

Реконструированные .aidl приняты прошивкой: дескриптор совпал, коды транзакций верны —
каждый колбэк пришёл в свой канал с осмысленными полями.

## Темп потока (окно 290,6 с)

| канал | кадров | темп |
|---|---|---|
| `onCurrentManeuverCallback` | 207 | медиана интервала **1,02 с** |
| `onDestinationInfoCallback` | 208 | 1 Гц |
| `onNextManeuverCallback` | 17 | только при смене манёвра |
| `onNextLaneInfoCallback` | 3 | только где есть разметка |
| школы, камеры, знаки скорости | 0 | не встретились |

Провалов больше 3 с — 12 штук, максимум 14,1 с. То есть **1 Гц с редкими паузами**;
HUD штатно питается именно этим темпом, и визуально этого достаточно.

## Таблица иконок покрывает реальность полностью

За поездку встретились только `GoLeft` (118), `GoRight` (87), `GoSoftLeft` (7) —
все три есть в `MapIcon` (7, 3, 6). Остальные 12 кадров несли `instruction: null`.
Ни одного неизвестного значения.

## Пустые и частичные кадры — норма

Потребитель штатно получает и терпит:

- `instruction: null`, `street_name: null` — в моменты пересчёта маршрута;
- `instruction` есть, `street_name: null` — манёвр уже известен, улица ещё нет.

Это важно для возможной подстановки: заполнять все поля не обязательно.

## Полосность — массив, а не объект

`onNextLaneInfoCallback` отдаёт JSON-массив элементов двух типов:

```json
[{"lane_type":"lane","active_directions":[],"inactive_directions":["STRAIGHT"],
  "types":[],"forming_ending":[],"negative_flow":true},
 {"lane_type":"divider","divider":"SINGLE_SOLID_LINE","is_active":true},
 {"lane_type":"lane","active_directions":["RIGHT"],"inactive_directions":[],
  "types":[],"forming_ending":[],"negative_flow":false}]
```

`lane_type` — `lane` или `divider`; у разделителя `divider` принимает значения вида
`SINGLE_SOLID_LINE`, `INTERRUPTED_WITH_LONG_LINES`. Пустой массив `[]` — полосность снята.

## Смена манёвра

Дистанция считается вниз кадр за кадром, затем мгновенно переключается на следующий:

```
GoRight (TBT=3) через 52 м | Окружной проезд
GoRight (TBT=3) через 41 м
GoRight (TBT=3) через 24 м
GoRight (TBT=3) через 16 м
GoRight (TBT=3) через  9 м
GoRight (TBT=3) через 371 м | Измайловское шоссе   ← смена
```

## Попутные уточнения

- `sys.gis_status` пуст **даже когда ведение идёт** и HUD рисует стрелку.
  Прежняя догадка, что это гейт MapProcessor, не подтвердилась.
- `logcat` для съёма потока не годится: буфер забивается системой и прокручивается,
  за 3 минуты от 224 кадров уцелело 7. Файловый журнал приложения — единственный
  надёжный источник.
- Цель приходит дважды: сперва только `destination_name`, следом полный кадр.
- `distance_to_destination` — строка в метрах, `remaining_time` — локализованная
  строка вида `4мин`.

## Дополнение — прибытие и гашение вывода (вторая поездка 05.12.2026)

Доехали до реальной точки маршрута. Итоговая перепись `instruction` за обе поездки:

| instruction | кадров | TBT |
|---|---|---|
| `GoRight` | 237 | 3 |
| `GoLeft` | 174 | 7 |
| `Destination` | 24 | 30 |
| `GoBackWhenPossibleLeft` | 13 | 9 |
| `GoSoftLeft` | 7 | 6 |

Все пять есть в `MapIcon`. Неизвестных значений не встретилось ни одного.

### Кадр цели

```json
{"instruction":"Destination","direction":"NONE","is_destination":true,
 "is_checkpoint":false,"show_exit_number":false,
 "street_name":"Фортунатовская улица","distance_to_instruction":110.18674}
```

Новое значение грубой стороны: `direction: "NONE"`. Флаг `is_destination` поднят.

### Сигнал прибытия = тройка пустых кадров

```
15:28:25.050  CUR   Destination  0.9 м
15:28:26.059  CUR   Destination  0.0 м
15:28:26.071  DEST  ост 0.0
15:28:28.235  CUR   instruction=null, distance=-1
15:28:28.271  DEST  все поля null
15:28:28.285  NEXT  instruction=null
```

**Отдельного сообщения «прибыл» в протоколе нет.** Дистанция доходит до нуля, после чего
по всем трём каналам приходят кадры с `null` — этим и гасится стрелка на HUD.
Для возможной подстановки это и есть способ снять вывод.

### Поведение после прибытия

Если продолжить движение, не сняв цель, «Карта» строит возврат к той же точке:

```
15:28:34.810  CUR   GoBackWhenPossibleLeft  6,9 м  side=LEFT
15:28:35.819  CUR   GoLeft                 46,8 м  side=LEFT
```

Это не дефект: цель остаётся активной, пока её не отменили. Так же объясняется
«перепрокладка маршрута» при проезде мимо точки.

---

# Почему HUR не отдавал манёвры (05.12.2026) — баг в HUR 4.0.0

За две поездки приёмник `com.andrerinas.headunitrevived.NAVIGATION_UPDATE` не получил
ни одного кадра. Причина не в навигаторе на боксе.

## Рассылка защищена permission

`HUR 4.0.0`, класс `com.andrerinas.openheadunit.aap.f`, метод `n`:

```java
this.a.getApplicationContext().sendBroadcast(
    new u1.c(/* distance, time, road, next_event, action_text, turn_side, ... */),
    "com.andrerinas.headunitrevived.permission.NAVIGATION_UPDATE");
```

Второй аргумент — `receiverPermission`: кадр получат только приложения,
которым это разрешение выдано.

## А разрешение не объявлено

Манифест HUR объявляет **другое** имя — под старым именем пакета:

| что | имя | уровень |
|---|---|---|
| объявлено в манифесте | `com.andrerinas.openheadunit.permission.NAVIGATION_UPDATE` | signature (0x2) |
| используется в коде | `com.andrerinas.headunitrevived.permission.NAVIGATION_UPDATE` | не объявлено нигде |

Проверено на устройстве:

```
$ pm list permissions | grep -i -e navigation_update -e andrerinas
permission:com.andrerinas.headunitrevived.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
permission:com.andrerinas.openheadunit.permission.NAVIGATION_UPDATE
```

Имени из кода в системе нет. Для неопределённого разрешения `checkPermission`
возвращает отказ всем, то есть **броадкаст манёвров HUR 4.0.0 не доходит ни до кого** —
это не наша специфика, а общий дефект версии. Похоже на незавершённое переименование
пакета `openheadunit` → `headunitrevived`.

## Обход без рута

Раз имя не объявлено ни одним пакетом, его может объявить наше приложение — тогда
система выдаёт разрешение ему же, и приёмник проходит проверку:

```xml
<permission
    android:name="com.andrerinas.headunitrevived.permission.NAVIGATION_UPDATE"
    android:protectionLevel="normal" />
<uses-permission android:name="com.andrerinas.headunitrevived.permission.NAVIGATION_UPDATE" />
```

Добавлено в gs8-lab 0.7 и GS8-Nav-TBox 1.3. Оговорка: если в будущей версии HUR
объявит это имя сама (тем более на уровне signature), владение определением будет
зависеть от порядка установки — тогда обход придётся пересмотреть.

Разрешение `...openheadunit...` объявлено на уровне signature, получить его сторонним
приложением нельзя; `uses-permission` для него добавлен на случай старых сборок HUR,
которые могли рассылать под тем именем, и безвреден, если не выдаётся.
