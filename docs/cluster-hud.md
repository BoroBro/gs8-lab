# Приборка и HUD на GAC GS8: архитектура, возможности, план

> Рабочие заметки по реверсу прошивки (ГУ 2023, V3.1-20230925, Android 9) + практика из чата.
> Разобраны модули: MeterController, ZHLogic, ZHCanService, HUR 4.0.0.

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
