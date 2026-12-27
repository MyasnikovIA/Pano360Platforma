# WebPano360

Статический веб-просмотрщик и редактор панорам и панорамных туров на Pannellum.

## Новый механизм туров

Каталог тура самодостаточен: внутри лежат JPEG, JSON sidecar к каждому снимку
и файл проекта `tour.json`. Точки перехода в JSON могут содержать в
`panorama_url` только имя файла — например `"PIC2.jpg"`. При просмотре такое
имя разрешается относительно каталога текущей панорамы, поэтому весь тур
работает после копирования каталога в другое место. Ссылки с каталогами и
абсолютные URL обрабатываются как раньше.

Пример `tour.json`:

```json
{
  "id": "tour_176...",
  "type": "panorama_tour",
  "version": 1,
  "name": "Прогулка",
  "description": "Комментарий к туру",
  "createdAt": "2026-12-27T10:00:00.000Z",
  "updatedAt": "2026-12-27T10:05:00.000Z",
  "start": { "panorama": "PIC1.jpg", "pitch": -5.0, "yaw": 10.0, "hfov": 100.0 },
  "scenes": [
    { "file": "PIC1.jpg", "json": "PIC1.json" },
    { "file": "PIC2.jpg", "json": "PIC2.json" }
  ],
  "links": []
}
```

### Стартовая страница `index.html`

* список **Туров** и список **Файлов** (из `/api/library`; на Android этот API
  отдаёт встроенный HTTP-сервер камеры);
* поиск, флажок «Только выбранный тур»;
* открытие тура по `tour.json` (стартовая панорама и положение головы берутся
  из `start`);
* кнопки **Параметры тура** и **Редактировать точки**;
* редактор создаёт/изменяет/удаляет переходы только внутри того же каталога и
  записывает в JSON имена файлов, без абсолютного пути.

Список берётся с `/api/library` (или с URL из параметра `library`). На чистом
статическом сервере без такого API можно открыть тур напрямую:
`index.html?project=img/tour_2026/tour.json`, `index.html?tour=img/tour_2026`
или `viewer.html?photo=img/tour_2026/PIC1.jpg`.

Страница работает и через веб-прокси сигнального сервера
`/web/<device>/<port>/`: API, файлы и JSON запрашиваются относительно текущего
пути, а логин/пароль из адресной строки не попадают в `fetch`.

### Параметры URL

| Параметр | Значение |
|---|---|
| `photo` | JPEG-панорама |
| `project` / `tour` | файл `tour.json` или каталог тура |
| `json` | JSON проекта или sidecar |
| `start` | универсальный стартовый файл: JPEG, JSON или каталог |
| `library` | URL списка файлов (если он не `/api/library`) |

Примеры:

```text
index.html?project=img/tour_2026/tour.json
index.html?tour=img/tour_2026
index.html?start=img/tour_2026/PIC1.jpg
viewer.html?photo=img/tour_2026/PIC1.jpg
```

Если указан только каталог, просмотрщик пробует `tour.json`, затем
`project.json`.

### Встраивание на других страницах

```html
<div id="pano" style="width:100%;height:600px"></div>
<script src="lib/app/embed.js"></script>
<script>
  // Внутри указанного DOM-элемента:
  PanoTour.mount('#pano', 'img/tour_2026/tour.json');
  // Без контейнера — на весь экран:
  // PanoTour.mount('img/tour_2026/PIC1.jpg');
</script>
```

Автозапуск через атрибут:

```html
<div data-pano-tour="img/tour_2026/tour.json"></div>
<script src="lib/app/embed.js"></script>
```

Если контейнер не указан, тур разворачивается на всю страницу. Стартовым
файлом может быть JPEG, `tour.json` или обычный JSON.

### Запись изменений

На Android `PUT /files/<path>.json` сохраняет JSON и обновляет XMP в
соответствующем JPEG. На статическом сервере без `PUT` браузер скачивает
изменённый JSON отдельным файлом.

## Старые страницы

* `viewer.html` — просмотр панорам из других источников;
* `edit.html` — старый редактор (экспорт/импорт JSON).

`viewer.html` по-прежнему понимает `?photo=<JPEG>`; для `project`/`tour`/`json`/
`start` он перенаправляет на `index.html`. Относительные переходы по имени
файла поддерживаются и в `panorama_player.js`.

## Интеграция с Android

В приложении `Huawei_CV60_Revers` файлы этого проекта копируются в
`app/src/main/assets/web360`, а встроенный HTTP-сервер отдаёт `index.html` по
корню `/`, статику — по `/lib/...` и `/web360/...`, файлы — по `/files/<path>`,
список — по `/api/library`.
