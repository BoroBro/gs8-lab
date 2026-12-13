# Лимит скорости (TSR) на HUD: офлайн-анализ прошивки (2026-12-13)

Источник: `D:\ClaudeADB_Shell\fw_apks\GAC_decompiled_sources.zip` (ZHCanService/ZHLogic/ZHLauncher) и строки
`MeterController.apk` (V3.1-20230925). Только чтение, на устройствах ничего не менялось.

## Что установлено по коду

1. **У штатной «Карты» нет пути «лимит скорости → HUD/приборка».**
   - `MapBus` (MeterController) умеет только: sendNaviSt/Status, NaviIconTBT/RC/WS, NaviDist(+Unit, +Bar),
     NaviDestDistInfo(+Unit), NaviHours/Minitue, Current/NextRoadName, RoadChangeFlag, GpsSignalStatus.
     Методов про лимит/камеры/знаки нет. Кадры: 0x339/0x33E/0x351/0x381/0x38F/0x399/0x3B1.
   - `onNextSpeedSignCallback(int)` (INaviStateProvider) в `ZHLauncher.NaviStateService` — пустой метод;
     в MeterController это только лог-строка `onNextSpeedSignCallback...speedLimit=`.
   => штатная навигация сама лимит на HUD не выводит; в gs8-lab «знаки скорости: не встретились».
2. **Знак лимита на HUD/приборке рисуется по данным камеры (IFC).** Статус идёт ОТ камеры по head 931
   (`IfcInfo.parserCanInfo1`): TSR_SpdLimit (бит 35/5), SpdLimitUnit, OperatingSt, Enable, VisualWarn,
   TSR_SpdLimType. ГУ их только читает (`onTSR_SpdLimit` никто в ГУ не использует).
3. **Что пишем мы — другое.** `setCanData(5,10,…)` → cmd 510 → `Acu2ABImp.IFC_SpeedLimit` →
   `sendCanNoCacheData(24, 8, v)` в кадр модуля `ACU_2_AB` (33288 = 0x8208), направление ГУ → камера
   (настройка/вход камеры, а не отображаемый результат). Остальные: 511 type (32,2), 512 unit (34,2),
   513 zone (36,3), 531 TSR_SwitchReq (12,2).
4. **Ошибка в нашей последовательности.** `NoCache` = кадр из нулевого буфера + ТОЛЬКО это поле
   (`SendModule.convertCanData`). `setTsrSpeedLimitFull` шлёт 5 отдельных кадров; последний (лимит) несёт
   switch=0, zone=0, type=0, unit=0 — каждый следующий кадр обнуляет остальные поля. Если камера
   смотрит на кадр целиком, TSR выключен именно в момент лимита. Плюс длина поля лимита на стороне ГУ
   8 бит (0..255), а в NavTBox комментарий «5 бит / перебор 0..31» — это поле ПРИЁМА (head 931), не отправки.
5. **Гейт самого HUD.** В `ArHudSender`/`AcuIBImpl` есть `setHUDADASTSRDisReq` (cmd 1519, бит 48/2) —
   включение показа ADAS-TSR на HUD; состояние читается из head 996, бит 15 (`HUD_ADASTSRDisEnable`).
   NavTBox эту команду не шлёт и состояние не читает.

## Гипотеза причины (по убыванию вероятности)

- **A. Архитектурная:** HUD показывает только TSR камеры (head 931). Наше поле — вход камеры (слияние с
  картой/настройка), и камера не обязана отображать его без собственного распознавания/режима.
- **B. Ошибка кадра:** switch/zone/type/unit обнуляются соседними NoCache-кадрами, TSR для камеры выключен.
- **C. Гейт HUD:** HUD_ADASTSRDisEnable=0, знак TSR на HUD выключен настройкой.
- **D. Приоритет шины:** даже при приёме камера может не отдавать значение в 931 без своего условия.

## План проверки (поэтапно, согласовывать с Alex)

0. Только чтение (без риска): в CanBridge логировать кадры head 931 и head 996 (подписка уже есть):
   TSR_SpdLimit/Enable/OperatingSt/Type и бит 15 HUD_ADASTSRDisEnable. Проехать мимо реального знака:
   видно, рисует ли HUD знак камеры, и включён ли показ. Если знак камеры не виден на HUD при Enable=1 —
   дело в настройке HUD (пункт C).
1. Если HUD_ADASTSRDisEnable=0: с согласия Alex отправить `setCanData(15,19,2,1)` (cmd 1519) и посмотреть
   на HUD (не меняет авто-функции, только показ).
2. Одним кадром ACU_2_AB: собрать буфер [00 82 08 + 8 байт] с switch=1, zone, type, unit и лимитом
   сразу (через CanProxy raw/sendCanDataToMcu, как MapBus), вместо 5 кадров. Писать при этом наблюдение
   head 931: меняется ли TSR_SpdLimit/OperatingSt после записи (это единственный честный индикатор
   «приняла ли камера»).
3. Только если 0–2 не дали эффекта: спуфинг статуса камеры (кадр 931) — высокий риск (двойной
   отправитель, ADAS-функции), отдельное решение Alex, сначала снифинг реального 931.

Ограничение: MeterController не декомпилирован (нет jadx), `MapProcessor`/`MapBus` разобраны по строкам dex
и прежним заметкам. Для окончательного вывода по 0x351/0x399/0x3B1 нужен декомпилят MeterController.
