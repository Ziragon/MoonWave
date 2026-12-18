# MoonWave - межсервисные контракты и события

Документ фиксирует правила маршрутизации, заголовки доверенного контура, формат токенов, единую структуру ошибок REST API, правила работы с S3 через Caddy, а также контракты gRPC и Kafka между Go- и Java-сервисами.

---

## 1. Маршрутизация запросов (Edge Proxy и API Gateway)

### 1.1. Внешние маршруты Caddy (`xcaddy`)

| Префикс | Назначение | Обработка на уровне Caddy |
| :--- | :--- | :--- |
| `/api/*` | REST API микросервисов -> `API Gateway` | Проксирование с сохранением `Cookie` (`refresh_token`, `stream_token`) и `Authorization` |
| `/tracks/{trackId}/{jobId}/*` (`GET`, `HEAD`) | Раздача `master.m3u8`, профильных `.m3u8` и `.ts`-сегментов -> MinIO (`hls`) | Go-плагин `xcaddy`: 1) проверка `stream_token` и `{trackId}` в `claims.tracks`; 2) rewrite пути в `/hls/tracks/{trackId}/{jobId}/*`, установка `r.Host` на хост MinIO, очистка клиентских `Cookie`/`Authorization`, установка `X-Amz-Content-Sha256: UNSIGNED-PAYLOAD`; 3) подпись AWS SigV4 сервисными read-only ключами; 4) `reverse_proxy` без перезаписи `Host` |
| `/public/*` (`GET`, `HEAD`) | Чтение обложек и аватаров -> MinIO (`public`) | Открытый доступ на чтение, кэширование по иммутабельным UUID-ключам |
| `/public/*` (`PUT`, `OPTIONS`) | Прямая загрузка обложек и аватаров -> MinIO (`public`) | Ответ на CORS `OPTIONS`, лимит `max_size 5MB`, сохранение оригинального заголовка `Host` (`header_up Host {http.request.host}`) для схождения подписи S3 Presigned PUT |
| `/raw/*` (`PUT`, `OPTIONS`) | Прямая загрузка исходных аудиофайлов -> MinIO (`raw`) | Ответ на CORS `OPTIONS`, лимит `max_size 100MB`, сохранение оригинального заголовка `Host` для проверки подписи S3 Presigned PUT |

### 1.2. Маршрутизация внутри `API Gateway`

| Префикс REST API | Целевой сервис | Требования к доступу |
| :--- | :--- | :--- |
| `/api/v1/auth/*` | `user-service` | Публичный (`login`, `register`, `refresh`), авторизованный для `logout*` |
| `/api/v1/users/*` | `user-service` | Авторизованный (`ROLE_USER`, `ROLE_ADMIN`) |
| `/api/v1/admin/users/*` | `user-service` | Только `ROLE_ADMIN` |
| `/api/v1/artists/*`, `/api/v1/albums/*`, `/api/v1/tracks/*`, `/api/v1/genres/*`, `/api/v1/search` | `catalog-service` | Публичный `GET`: выдаёт строго `PUBLISHED` контент (доступно гостям и авторизованным пользователям) |
| `/api/v1/studio/*` | `catalog-service` | Строго авторизованный: кабинет менеджера артиста для чтения своих `DRAFT` / `UNPUBLISHED` / `PROCESSING` / `FAILED` релизов и треков, CRUD контента и управления со-менеджерами (права `OWNER`/`MANAGER` проверяет `catalog-service`) |
| `/api/v1/library/*`, `/api/v1/playlists/*`, `/api/v1/recommendations/*` | `catalog-service` | Авторизованный (чтение плейлистов `PUBLIC` и `BY_LINK` доступно по правилам видимости) |
| `/api/v1/admin/catalog/*` | `catalog-service` | Только `ROLE_ADMIN` (создание/верификация артистов, справочник жанров, блокировка контента) |
| `/api/v1/tracks/{id}/stream`, `/api/v1/playback/*` | `streaming-service` | Строго авторизованный (`ROLE_USER`, `ROLE_ADMIN`) |
| `/api/v1/admin/processing-jobs/*` | `processing-service` | Только `ROLE_ADMIN` (просмотр задач и ручной `retry`) |

---

## 2. Токены, Handshake стриминга и внутренние заголовки

### 2.1. Access JWT (`Authorization: Bearer`)

Подписывается в `user-service` алгоритмом **RS256**. Публичный ключ раздаётся по внутреннему JWKS-эндпоинту для `gateway-service`.

```json
{
  "sub": "1050",
  "roles": ["ROLE_USER"],
  "iat": 1766000000,
  "exp": 1766000900
}
```

### 2.2. Handshake стриминга и Stream Token (`Cookie: stream_token`)

Запрос: `GET /api/v1/tracks/{id}/stream?keepTrackId={prevId}`

* Ответ `200 OK` устанавливает куку `Set-Cookie: stream_token=<JWT>; Path=/; HttpOnly; SameSite=Lax` и возвращает JSON с путём к манифесту и идентификатором сессии прослушивания:
  ```json
  {
    "manifestUrl": "/tracks/0193d5a2-1b40-7000-8000-000000000002/0193d5af-0000-7000-8000-000000000099/master.m3u8",
    "playSessionId": "0193d5bd-5555-7000-8000-000000000010"
  }
  ```
* `Path=/` гарантирует, что браузер отправит текущую куку `stream_token` как на `/tracks/*`, так и на следующий вызов `/api/v1/tracks/{nextId}/stream?keepTrackId={id}` для валидации предзагрузки.
* Срок жизни `stream_token`: `max(10m, durationSec * 1.5)`. Массив `tracks` хранит до 2 UUID:
  ```json
  {
    "sub": "1050",
    "tracks": [
      "0193d5a0-7c10-7000-8000-000000000001",
      "0193d5a2-1b40-7000-8000-000000000002"
    ],
    "iat": 1766000100,
    "exp": 1766000700
  }
  ```

### 2.3. Внутренние заголовки `API Gateway` -> микросервисы

Внутренние сервисы отклоняют HTTP-запросы без валидного `X-Gateway-Secret` (кроме локальных проб `/healthz`, `/readyz`, `/metrics`). Клиентские заголовки `X-User-*` на входе в Gateway принудительно удаляются.

| Заголовок | Пример значения | Описание |
| :--- | :--- | :--- |
| `X-Request-Id` | `0193d5a4-3f20-7111-9222-1a2b3c4d5e6f` | Сквозной идентификатор запроса для логов и ответов с ошибками |
| `X-Gateway-Secret` | `<shared-internal-secret>` | Подтверждение того, что запрос прошёл через `API Gateway` |
| `X-User-Id` | `1050` | `BIGINT` ID пользователя (отсутствует для гостевых запросов) |
| `X-User-Roles` | `ROLE_USER,ROLE_ADMIN` | Глобальные роли через запятую (единый формат с Spring Security) |

---

## 3. Единый формат ошибок REST API

Все сервисы (Java и Go), включая `API Gateway`, возвращают ошибки в единой JSON-структуре:

```json
{
  "timestamp": "2026-12-18T06:00:00Z",
  "status": 400,
  "code": "VALIDATION_ERROR",
  "message": "Размер файла превышает допустимый лимит 100 МБ",
  "path": "/api/v1/studio/albums/0193d590-0000-7000-8000-000000000001/tracks",
  "requestId": "0193d5a4-3f20-7111-9222-1a2b3c4d5e6f",
  "details": {
    "contentLength": "Максимум 104857600 байт"
  }
}
```

Базовые коды `code`: `VALIDATION_ERROR` (`400`), `UNAUTHORIZED` (`401`), `USER_BLOCKED` (`403`), `FORBIDDEN` (`403`), `RESOURCE_NOT_FOUND` (`404`), `CONFLICT` (`409`), `PAYLOAD_TOO_LARGE` (`413`), `UNSUPPORTED_MEDIA_TYPE` (`415`), `RATE_LIMITED` (`429`), `INTERNAL_ERROR` (`500`), `SERVICE_UNAVAILABLE` (`503`).

---

## 4. Контракт прямой загрузки (Presigned PUT) и подтверждения изображений

1. **Запрос ссылки:** клиент передаёт `contentType` и точный `contentLength` файла в байтах.
2. **Лимиты и MIME-типы:**
   * Аудио (`raw/{trackId}.audio`): `audio/mpeg`, `audio/flac`, `audio/wav`, `audio/mp4`, `audio/ogg`; `contentLength <= 104857600` (100 МБ).
   * Изображения (`public`): `image/jpeg`, `image/png`, `image/webp`; `contentLength <= 5242880` (5 МБ).
3. **Подпись S3:** сервис генерирует Presigned PUT (TTL 10 минут) на **публичный адрес (Host) Caddy**, включая `host`, `content-type` и `content-length` в `X-Amz-SignedHeaders`.
4. **Подтверждение загрузки изображений в `public`:**
   * Ключи изображений иммутабельны и включают UUID: `avatars/users/{userId}/{uuid}.ext`, `avatars/artists/{artistId}/{uuid}.ext`, `covers/albums/{albumId}/{uuid}.ext`, `covers/playlists/{playlistId}/{uuid}.ext`.
   * После получения `200 OK` от MinIO клиент передаёт загруженный `objectKey` в `PATCH`-запросе к соответствующему сервису (`user-service` или `catalog-service`).
   * Сервис проверяет, что `objectKey` строго начинается с разрешённого префикса данной сущности (защита от привязки чужого файла), проверяет наличие файла в MinIO через `HeadObject` и только затем обновляет `avatar_url` / `cover_url` в БД.

---

## 5. Внутренний gRPC-контракт (`Streaming` -> `Catalog`)

Вызывается из `streaming-service` при промахе кэша `track:avail:{trackId}` в Redis. Поле `available = true` возвращается только если сам трек, его альбом и основной исполнитель (`primary_artist_id`) имеют `publication_status = PUBLISHED`, а `processing_status = READY`.

```protobuf
syntax = "proto3";

package moonwave.catalog.v1;

service TrackAvailabilityService {
  rpc GetTrackAvailability (GetTrackAvailabilityRequest) returns (GetTrackAvailabilityResponse);
}

message GetTrackAvailabilityRequest {
  string track_id = 1; // UUIDv7
}

message GetTrackAvailabilityResponse {
  bool available = 1;
  int32 duration_sec = 2;
  string hls_prefix = 3; // "tracks/{trackId}/{jobId}/"
}
```

---

## 6. События Apache Kafka

Для сохранения строгого порядка переходов состояния по одной сущности однотипные переходы объединены в общие топики с ключом партиционирования `trackId` (или `albumId`).

| Топик | Продюсер | Консьюмер | Ключ | Назначение |
| :--- | :--- | :--- | :--- | :--- |
| `upload.completed` | MinIO (`raw`) | `processing-service` | S3 key | S3 Bucket Notification (`s3:ObjectCreated:Put`) с ключом `{trackId}.audio` и `eTag` объекта |
| `processing.status` | `processing-service` | `catalog-service` | `trackId` | Все этапы обработки трека в строгом порядке: `PROCESSING`, `COMPLETED` (с `durationSec` и `hlsPrefix`), `FAILED` (с `errorReason`) |
| `catalog.track.availability` | `catalog-service` | `streaming-service` | `trackId` | Единый поток изменений доступности трека (`available: true/false`) при публикации, снятии менеджером (`UNPUBLISHED`) и блокировке/разблокировке админом (включая fan-out по трекам альбома/артиста) |
| `catalog.release.published` | `catalog-service` | Подписчики (Этап 7) | `albumId` | Событие публикации нового релиза (`albumId`, `primaryArtistId`, `artistIds`, `title`) |
| `playback.events` | `streaming-service` | `catalog-service` | `trackId` | Подтверждённое прослушивание или скип (идемпотентная обработка по `eventId` через `processed_events` на Этапе 5) |

### Схемы JSON-сообщений

#### `processing.status`
```json
{
  "eventId": "0193d5b0-1111-7000-8000-000000000001",
  "occurredAt": "2026-12-18T06:02:10Z",
  "jobId": "0193d5af-0000-7000-8000-000000000099",
  "trackId": "0193d5a0-7c10-7000-8000-000000000001",
  "status": "COMPLETED",
  "durationSec": 214,
  "hlsPrefix": "tracks/0193d5a0-7c10-7000-8000-000000000001/0193d5af-0000-7000-8000-000000000099/",
  "errorReason": null
}
```
*(Для `status = "PROCESSING"` поля `durationSec`, `hlsPrefix`, `errorReason` равны `null`; для `status = "FAILED"` заполняется `errorReason`.)*

#### `catalog.track.availability`
```json
{
  "eventId": "0193d5b5-3333-7000-8000-000000000003",
  "occurredAt": "2026-12-18T06:05:00Z",
  "trackId": "0193d5a0-7c10-7000-8000-000000000001",
  "available": true,
  "durationSec": 214,
  "hlsPrefix": "tracks/0193d5a0-7c10-7000-8000-000000000001/0193d5af-0000-7000-8000-000000000099/"
}
```

#### `playback.events`
```json
{
  "eventId": "0193d5c0-4444-7000-8000-000000000004",
  "occurredAt": "2026-12-18T06:10:00Z",
  "playSessionId": "0193d5bd-5555-7000-8000-000000000010",
  "userId": 1050,
  "trackId": "0193d5a0-7c10-7000-8000-000000000001",
  "eventType": "PLAY_CONFIRMED",
  "listenedSec": 142
}
```
