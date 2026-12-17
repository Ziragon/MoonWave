# MoonWave - межсервисные контракты и события

Документ фиксирует правила маршрутизации, заголовки доверенного контура, формат токенов, единую структуру ошибок REST API, а также контракты gRPC и Kafka между Go- и Java-сервисами.

---

## 1. Маршрутизация запросов (Edge Proxy и API Gateway)

### 1.1. Внешние маршруты Caddy (`xcaddy`)

| Префикс | Назначение | Проверка на уровне Caddy |
| :--- | :--- | :--- |
| `/api/*` | REST API микросервисов -> `API Gateway` | Проксирование без модификации, передача `Cookie` и `Authorization` |
| `/tracks/{trackId}/*` | Раздача HLS-плейлистов и `.ts`-сегментов -> MinIO (`hls`) | Кастомный Go-плагин: проверка подписи и `exp` куки `stream_token`, наличие `{trackId}` в `claims.tracks` |
| `/public/*` | Чтение обложек и аватаров (`GET`, `HEAD`) -> MinIO (`public`) | Открытый доступ на чтение |
| `/public/*` (`PUT`) | Прямая загрузка обложек и аватаров -> MinIO (`public`) | Ограничение `max_size 5MB`, проверка подписи S3 Presigned PUT на стороне MinIO |
| `/raw/*` (`PUT`) | Прямая загрузка исходных аудиофайлов -> MinIO (`raw`) | Ограничение `max_size 100MB`, проверка подписи S3 Presigned PUT на стороне MinIO |

### 1.2. Маршрутизация внутри `API Gateway`

| Префикс REST API | Целевой сервис | Требования к доступу |
| :--- | :--- | :--- |
| `/api/v1/auth/*` | `user-service` | Публичный (`login`, `register`, `refresh`), авторизованный для `logout*` |
| `/api/v1/users/*` | `user-service` | Авторизованный (`ROLE_USER`, `ROLE_ADMIN`) |
| `/api/v1/admin/users/*` | `user-service` | Только `ROLE_ADMIN` |
| `/api/v1/artists/*`, `/api/v1/albums/*`, `/api/v1/tracks/*`, `/api/v1/genres/*`, `/api/v1/search` | `catalog-service` | `GET` доступен гостям; мутации требуют авторизации (права `OWNER`/`MANAGER` проверяет `catalog-service`) |
| `/api/v1/library/*`, `/api/v1/playlists/*`, `/api/v1/recommendations/*` | `catalog-service` | Авторизованный (чтение плейлистов `PUBLIC` / `BY_LINK` доступно без владения) |
| `/api/v1/admin/catalog/*` | `catalog-service` | Только `ROLE_ADMIN` (верификация, жанры, блокировка контента) |
| `/api/v1/tracks/{id}/stream`, `/api/v1/playback/*` | `streaming-service` | Строго авторизованный (`ROLE_USER`, `ROLE_ADMIN`) |
| `/api/v1/admin/processing-jobs/*` | `processing-service` | Только `ROLE_ADMIN` (список задач и ручной `retry`) |

---

## 2. Токены и заголовки доверенного контура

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

### 2.2. Stream Token (`Cookie: stream_token`)

Выпускается в `streaming-service` (`Path=/tracks/; HttpOnly; SameSite=Lax`), проверяется плагином `xcaddy` в памяти. Срок жизни: `max(10m, durationSec * 1.5)`. Массив `tracks` содержит не более 2 UUID (текущий и предзагружаемый трек).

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

Внутренние сервисы отклоняют любые HTTP-запросы без валидного `X-Gateway-Secret` (кроме локальных проб `/healthz`, `/readyz`, `/metrics`). Клиентские заголовки с префиксом `X-User-*` при входе на Gateway принудительно очищаются.

| Заголовок | Пример значения | Описание |
| :--- | :--- | :--- |
| `X-Request-Id` | `0193d5a4-3f20-7111-9222-1a2b3c4d5e6f` | Сквозной идентификатор запроса для логов и ответов с ошибками |
| `X-Gateway-Secret` | `<shared-internal-secret>` | Подтверждение того, что запрос прошёл через `API Gateway` |
| `X-User-Id` | `1050` | `BIGINT` ID пользователя (отсутствует для гостевых запросов) |
| `X-User-Roles` | `ROLE_USER,ROLE_ADMIN` | Глобальные роли через запятую (единый формат с Spring Security) |

---

## 3. Единый формат ошибок REST API

Все сервисы (Java и Go), включая ошибки на уровне `API Gateway`, возвращают ошибки в единой JSON-структуре:

```json
{
  "timestamp": "2026-12-17T14:30:00Z",
  "status": 400,
  "code": "VALIDATION_ERROR",
  "message": "Размер файла превышает допустимый лимит 100 МБ",
  "path": "/api/v1/tracks",
  "requestId": "0193d5a4-3f20-7111-9222-1a2b3c4d5e6f",
  "details": {
    "contentLength": "Максимум 104857600 байт"
  }
}
```

Базовые коды `code`: `VALIDATION_ERROR` (`400`), `UNAUTHORIZED` (`401`), `USER_BLOCKED` (`403`), `FORBIDDEN` (`403`), `RESOURCE_NOT_FOUND` (`404`), `CONFLICT` (`409`), `PAYLOAD_TOO_LARGE` (`413`), `UNSUPPORTED_MEDIA_TYPE` (`415`), `RATE_LIMITED` (`429`), `INTERNAL_ERROR` (`500`), `SERVICE_UNAVAILABLE` (`503`).

---

## 4. Контракт прямой загрузки файлов (Presigned PUT)

Используется в `catalog-service` (исходники аудио, обложки альбомов и плейлистов, аватары артистов) и `user-service` (аватары пользователей).

1. **Запрос ссылки:** клиент передаёт `contentType` и точный `contentLength` файла в байтах.
2. **Ограничения:**
   * Аудио (`raw`): `audio/mpeg`, `audio/flac`, `audio/wav`, `audio/mp4`, `audio/ogg`; `contentLength <= 104857600` (100 МБ).
   * Изображения (`public`): `image/jpeg`, `image/png`, `image/webp`; `contentLength <= 5242880` (5 МБ).
3. **Подпись S3:** сервис формирует Presigned PUT с коротким TTL (10 минут), включая `content-type` и `content-length` в `X-Amz-SignedHeaders`. Клиент обязан передать те же значения заголовков в `PUT`-запросе к MinIO.

---

## 5. Внутренний gRPC-контракт (`Streaming` -> `Catalog`)

Вызывается из `streaming-service` только при промахе кэша `track:avail:{trackId}` в Redis. Трек считается доступным (`available = true`) только если сам трек, его альбом и основной исполнитель имеют `publication_status = PUBLISHED`, а `processing_status = READY`.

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
  string hls_prefix = 3; // "tracks/{trackId}/"
}
```

---

## 6. События Apache Kafka

Для сохранения порядка обработки сообщений по одной сущности ключом сообщения (`message key`) всегда выступает строковый UUID основного объекта (`trackId` или `albumId`).

| Топик | Продюсер | Консьюмер | Ключ | Назначение |
| :--- | :--- | :--- | :--- | :--- |
| `upload.completed` | MinIO (`raw`) | `processing-service` | S3 key | Стандартное S3 Bucket Notification (`s3:ObjectCreated:Put`) с ключом `{trackId}.audio` и `eTag` объекта |
| `processing.completed` | `processing-service` | `catalog-service` | `trackId` | Завершение транскодирования: перевод трека в `READY`, запись `duration_sec` и `hls_prefix` |
| `processing.failed` | `processing-service` | `catalog-service` | `trackId` | Ошибка валидации или FFmpeg после исчерпания попыток: перевод трека в `FAILED` |
| `catalog.track.available` | `catalog-service` | `streaming-service` | `trackId` | Трек опубликован или разблокирован: прогрев или обновление кэша `track:avail:{trackId}` |
| `catalog.track.blocked` | `catalog-service` | `streaming-service` | `trackId` | Трек снят с публикации или заблокирован (в том числе при бане альбома/артиста): удаление `track:avail:{trackId}` из Redis |
| `catalog.release.published` | `catalog-service` | Подписчики (Этап 7) | `albumId` | Публикация нового релиза (`albumId`, `primaryArtistId`, `artistIds`, `title`) |
| `playback.events` | `streaming-service` | `catalog-service` | `trackId` | Подтверждённый факт прослушивания или скипа для обновления `play_count` и `user_track_scores` |

### Схемы основных JSON-сообщений

#### `processing.completed`
```json
{
  "eventId": "0193d5b0-1111-7000-8000-000000000001",
  "occurredAt": "2026-12-17T14:32:10Z",
  "jobId": "0193d5af-0000-7000-8000-000000000099",
  "trackId": "0193d5a0-7c10-7000-8000-000000000001",
  "durationSec": 214,
  "hlsPrefix": "tracks/0193d5a0-7c10-7000-8000-000000000001/"
}
```

#### `processing.failed`
```json
{
  "eventId": "0193d5b0-2222-7000-8000-000000000002",
  "occurredAt": "2026-12-17T14:32:15Z",
  "jobId": "0193d5af-0000-7000-8000-000000000099",
  "trackId": "0193d5a0-7c10-7000-8000-000000000001",
  "errorReason": "UNSUPPORTED_AUDIO_CODEC"
}
```

#### `catalog.track.available` / `catalog.track.blocked`
```json
{
  "eventId": "0193d5b5-3333-7000-8000-000000000003",
  "occurredAt": "2026-12-17T14:35:00Z",
  "trackId": "0193d5a0-7c10-7000-8000-000000000001",
  "available": false,
  "durationSec": 214,
  "hlsPrefix": "tracks/0193d5a0-7c10-7000-8000-000000000001/"
}
```

#### `playback.events`
```json
{
  "eventId": "0193d5c0-4444-7000-8000-000000000004",
  "occurredAt": "2026-12-17T14:40:00Z",
  "playSessionId": "0193d5bd-5555-7000-8000-000000000010",
  "userId": 1050,
  "trackId": "0193d5a0-7c10-7000-8000-000000000001",
  "eventType": "PLAY_CONFIRMED",
  "listenedSec": 142
}
```
