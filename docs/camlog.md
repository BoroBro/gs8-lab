# Лог камеры заднего вида (lab 0.19, только чтение)

Зачем: на ГУ GS8 иногда пропадает картинка всех камер (на экране только прозрачное окно), лечит только
перезагрузка ГУ. Нужны данные из самого сбойного момента, а штатный лог ядра/системы быстро затирается.

## Что делает
- Фоновый сервис (`CamLogService`, значок в шторке) держит кольцевой `logcat -b all` в файлах
  `ring.log*` (8 файлов по 4 МБ, шум CAN-тегов отфильтрован). Это ~4-5 часов истории.
- Раз в 0,5 с смотрит признаки: `Settings.System car_back_state`, `zh_avm_display_state`,
  свойства `sys.mcuserver.backcar`, `runtime.backcar.status`. При любом изменении пишет `events.txt` и снимки
  `snap_*.txt` сразу, через 4 с и через 12 с; плюс базовый снимок каждые 20 минут и при старте.
- Снимок: свойства, память/нагрузка/температура, процессы avm/backcar/mcu, окно в фокусе, слои SurfaceFlinger,
  состояние сервиса avmplayer, наличие проекции Android Auto от бокса (Headunit Revived: процесс и окно AapProjectionActivity), последние 400 строк logcat. Хранится не более 60 снимков.
- Ничего не пишет в CAN, настройки и систему, камеру не трогает.

## Установка и права (без root)
```
adb install -r gs8lab-v0.19-bNN.apk
adb shell pm grant com.gs8.lab android.permission.READ_LOGS
adb shell pm grant com.gs8.lab android.permission.DUMP
adb shell am force-stop com.gs8.lab
```
Дальше в лабе: группа «ЛОГ КАМЕРЫ» → «Включить лог камеры». Флаг сохраняется, после загрузки ГУ сервис
стартует сам (лабу один раз нужно открыть после установки). Без READ_LOGS виден только собственный лог,
без DUMP не снимается dumpsys.

## Как забрать
`adb pull /sdcard/Android/data/com.gs8.lab/files/camlog/` (или `adb shell ls` этой папки).
Папка удаляется вместе с приложением. Важно: при сбое не перезагружать ГУ сразу, а сначала снять папку.

## Как читать
1. `events.txt`: когда менялись признаки (задний ход, запрос показа камеры).
2. Сравнить `snap_*change*` рабочего случая с плохим: `runtime.backcar.status`, слои SurfaceFlinger,
   процессы avm/backcar, хвост logcat.
3. В `ring.log*` искать `AVM init fail`, `CAR_EVENT_AVMBC`, `back car change`, `Process died`, `ANR`.
Ограничение: dmesg приложению недоступен, его снимает только adb-shell на ПК.
