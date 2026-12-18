# MoonWave - архитектура системы

Документ описывает серверную архитектуру платформы потокового аудиостриминга **MoonWave**. Система построена по микросервисной архитектуре с разделением **Control Plane** (метаданные, права доступа, авторизация) и **Data Plane** (прямая загрузка файлов и раздача медиасегментов в обход бизнес-сервисов).

---

## 1. Общая схема компонентов

```mermaid
---
config:
  layout: elk
---
flowchart TB
    Client["Web Client<br/>(Frontend / hls.js)"]

    subgraph Edge["Edge Layer"]
        Caddy["Caddy (xcaddy)<br/>JWT Cookie + SigV4 Plugin"]
    end

    subgraph Control["Microservices (Control Plane)"]
        GW["API Gateway<br/>(Go / chi)"]
        User["User Service<br/>(Java 25 / Spring)"]
        Catalog["Catalog Service<br/>(Java 25 / Spring)"]
        Stream["Streaming Service<br/>(Go)"]
        Proc["Processing Service<br/>(Go / FFmpeg)"]
    end

    subgraph Infra["Infrastructure & Data Plane"]
        MinIO[("MinIO S3<br/>raw / hls / public")]
        Kafka[["Apache Kafka<br/>(KRaft)"]]
        PG[("PostgreSQL 17<br/>4 logical DBs")]
        Redis[("Redis<br/>Cache / RL / Blacklist")]
    end

    Client -->|"REST / HLS / PUT"| Caddy

    Caddy -->|"/api/*"| GW
    Caddy -->|"/tracks/*<br/>(stream_token + SigV4 -> hls)"| MinIO
    Caddy -->|"/public/* (GET)<br/>/raw/* & /public/* (Presigned PUT)"| MinIO

    GW -->|"HTTP"| User
    GW -->|"HTTP"| Catalog
    GW -->|"HTTP"| Stream
    GW -->|"HTTP (Admin only)"| Proc
    GW -.->|"RL & Blacklist"| Redis

    Stream -->|"gRPC<br/>(fallback)"| Catalog
    User -.->|"Presigned PUT & HeadObject (public)"| MinIO
    Catalog -.->|"Presigned PUT & HeadObject (raw / public)"| MinIO

    MinIO -.->|"upload.completed"| Kafka
    Kafka -.->|"upload.completed"| Proc
    Proc -->|"GET raw /<br/>PUT hls"| MinIO
    Proc -.->|"processing.status"| Kafka
    Kafka -.->|"processing.status<br/>playback.events"| Catalog
    Catalog -.->|"catalog.track.availability<br/>catalog.release.published"| Kafka
    Kafka -.->|"catalog.track.availability"| Stream
    Stream -.->|"playback.events"| Kafka

    User --> PG
    Catalog --> PG
    Proc --> PG
    Stream --> PG

    User --> Redis
    Catalog -.->|"Metadata Cache"| Redis
    Stream --> Redis
```

---

## 2. Состав сервисов и обоснование разделения

Система состоит из **Edge-прокси** и **5 микросервисов** на полиглотном стеке (**Java 25 + Go 1.26**):

| Компонент | Стек | Ответственность |
| :--- | :--- | :--- |
| **Edge Proxy** | Caddy (`xcaddy` + Go-плагин) | Единая точка входа. Проксирует `/api/*` на Gateway, прямые загрузки по Presigned PUT в MinIO (`raw`, `public`), раздаёт публичную статику (`public`), проверяет `stream_token` и подписывает запросы в приватный бакет `hls` по AWS SigV4. |
| **API Gateway** | Go 1.26 (`chi`) | Маршрутизация, валидация Access JWT (RS256/JWKS), Rate Limiting и проверка блокировок в Redis, Circuit Breaker, проброс заголовков контекста (`X-User-Id`, `X-User-Roles`, `X-Gateway-Secret`), агрегация Swagger UI. |
| **User Service** | Java 25, Spring Boot, Liquibase | Регистрация, вход, выпуск JWT (RS256), ротация refresh-токенов (`family_id` + Redis grace period), сессии, профиль и подтверждение загрузки аватаров (`HeadObject`), роли `ROLE_USER` / `ROLE_ADMIN`, блокировка пользователей. |
| **Catalog Service** | Java 25, Spring Boot, Liquibase | Публичный каталог и кабинет менеджера (`/api/v1/studio/*`), артисты, права `OWNER`/`MANAGER`, альбомы и соавторы, треки, жанры, поиск (PostgreSQL GIN), медиатека, рекомендации, модерация, Presigned URLs. |
| **Processing Service** | Go 1.26, FFmpeg / `ffprobe` | Event-driven воркер без пользовательского API. Валидация исходников, транскодирование в многопрофильный HLS, выгрузка в версионированный префикс бакета `hls`, восстановление зависших задач по lease-тикеру и admin REST-контур для ручного `retry`. |
| **Streaming Service** | Go 1.26 | Авторизация старта стрима (без обращения к S3), кэш доступности треков в Redis (fallback по gRPC в Catalog + обновление по Kafka), выпуск `stream_token` и `playSessionId`, возврат `manifestUrl`, учёт и история прослушиваний. |

### Обоснование архитектуры и стека

1. **Полное отделение Data Plane от Control Plane:** ни `Catalog Service`, ни `Streaming Service` не прокачивают через себя аудиофайлы и даже манифесты `master.m3u8` - весь медиатрафик идёт напрямую между клиентом, `xcaddy` и MinIO.
2. **Разделение профилей нагрузки и изоляция отказов:** ресурсоёмкие задачи FFmpeg изолированы в `Processing Service`; падение воркера на повреждённом файле или временная перезагрузка `Catalog Service` не прерывают стриминг опубликованных треков благодаря Redis-кэшу в `Streaming Service`.
3. **Распределение языков:** Java 25 и Spring Boot используются для богатой реляционной модели, транзакций и RBAC (`User`, `Catalog`), а Go 1.26 - для минимальных задержек на сетевом периметре, в стриминге и конкурентных воркерах (`Gateway`, `Streaming`, `Processing`, плагин `xcaddy`).

---

## 3. Ключевые архитектурные решения

### 3.1. Аутентификация, роли и мгновенная блокировка

* **Токены:** `Access JWT` передаётся в `Authorization: Bearer` (RS256). `Refresh Token` хранится в `HttpOnly` Cookie, хэшируется (SHA-256) в БД и ротируется с отслеживанием `family_id` и коротким grace period в Redis.
* **Проброс контекста:** `API Gateway` очищает входящие заголовки `X-User-*`, один раз проверяет JWT по JWKS и передаёт сервисам `X-Request-Id`, `X-User-Id`, `X-User-Roles` и `X-Gateway-Secret`.
* **Мгновенный отзыв доступа:** при блокировке пользователя `User Service` отзывает его refresh-токены и создаёт в Redis ключ `blocked:user:{userId}` с TTL access-токена. `API Gateway` проверяет этот ключ в одном пайплайне с Rate Limiting.
* **Владение контентом и кабинет менеджера:**
  * Публичные эндпоинты каталога отдают только `PUBLISHED` контент. Для работы менеджеров (`OWNER` / `MANAGER`) со своими черновиками (`DRAFT`, `UNPUBLISHED`) и задачами в статусе `PENDING_UPLOAD` / `PROCESSING` / `FAILED` выделен отдельный защищённый контур `/api/v1/studio/*`.
  * Права на альбом и все его треки проверяются строго по основному владельцу `albums.primary_artist_id`. Соавторы релиза указываются в `album_artists`: альбом появляется в их дискографии, но редактировать или удалять его могут только менеджеры `primary_artist_id` и `ROLE_ADMIN`.

### 3.2. Изоляция бакетов MinIO, Presigned PUT и подтверждение статики

Хранилище S3 разделено на три бакета:
* `public` (публичный read-only) - обложки и аватары по иммутабельным ключам с UUID (`covers/albums/{albumId}/{uuid}.webp`, `avatars/users/{userId}/{uuid}.webp`), исключающим проблемы с кэшем браузера.
* `raw` (приватный) - исходные аудиофайлы (`{trackId}.audio`), очищаемые через 14 дней по MinIO Lifecycle Policy.
* `hls` (приватный) - готовые HLS-плейлисты и `.ts`-сегменты по версионированному пути `tracks/{trackId}/{jobId}/*`. Бакет полностью закрыт от анонимного чтения; доступ имеет только сервисная учётная запись `xcaddy` по подписи AWS SigV4.

**Нюансы работы Presigned PUT через Caddy:**
1. В AWS SigV4 заголовок `Host` входит в подпись. Поэтому `Catalog Service` и `User Service` подписывают Presigned PUT на **публичный `Host`** (внешний адрес Caddy), включая в `X-Amz-SignedHeaders` заголовки `host`, `content-type` и точный `content-length`. Caddy проксирует `PUT /raw/*` и `PUT /public/*` в MinIO без перезаписи `Host` (`header_up Host {http.request.host}`) и обслуживает `OPTIONS` (CORS preflight).
2. Для исключения битых ссылок в `public` при обрыве соединения URL изображения не пишется в БД в момент выдачи Presigned URL. После `200 OK` от MinIO клиент вызывает `PATCH` профиля/карточки, а сервис проверяет префикс ключа (принадлежность конкретному `{userId}` / `{albumId}`) и выполняет `HeadObject` в MinIO перед сохранением ссылки.

### 3.3. Жизненный цикл контента, версионирование HLS и консистентность

* Единый статус публикации `publication_status` у артистов, альбомов и треков: `DRAFT`, `PUBLISHED`, `UNPUBLISHED`, `BLOCKED`.
* Статус обработки трека `processing_status`: `PENDING_UPLOAD` -> `PROCESSING` -> `READY` | `FAILED`. Все переходы доставляются через **единый топик `processing.status`** с ключом `trackId`, что сохраняет строгий порядок состояний.
* Переходы доступности трека для стриминга (публикация, снятие менеджером в `UNPUBLISHED`, блокировка/разблокировка админом, включая веерную рассылку при бане или снятии альбома/артиста) публикуются в **единый топик `catalog.track.availability`** с ключом `trackId` (на Этапе 5 - через Transactional Outbox `outbox_events` в `catalog_db`).
* Префикс `hls_prefix` включает идентификатор задачи `tracks/{trackId}/{jobId}/`: повторная загрузка аудиофайла не затирает сегменты предыдущей версии на лету и переключается атомарно при обновлении `hls_prefix`.

---

## 4. Ключевые потоки взаимодействия

### 4.1. Загрузка, обработка и восстановление задач без Outbox в воркере

```mermaid
sequenceDiagram
    autonumber
    actor Manager as Менеджер артиста
    participant Caddy as Edge Proxy (Caddy)
    participant GW as API Gateway (Go)
    participant Catalog as Catalog Service (Java)
    participant S3 as MinIO (raw / hls)
    participant Kafka as Apache Kafka
    participant Worker as Processing Service (Go)

    rect rgb(30, 45, 65)
    Note over Manager,Catalog: 1. Создание трека в кабинете и выдача Presigned PUT на публичный Host
    Manager->>Caddy: POST /api/v1/studio/albums/{albumId}/tracks (метаданные, contentType, contentLength)
    Caddy->>GW: Проксирование
    GW->>Catalog: POST (X-User-Id, X-Gateway-Secret)
    Catalog->>Catalog: Проверка OWNER/MANAGER по primary_artist_id, проверка лимитов
    Catalog->>Catalog: INSERT track (PENDING_UPLOAD / DRAFT), подпись Host + Content-Type + Content-Length
    Catalog-->>Manager: 201 Created (trackId, presignedPutUrl)
    end

    rect rgb(60, 50, 30)
    Note over Manager,S3: 2. Прямая загрузка исходника с сохранением заголовка Host
    Manager->>Caddy: PUT /raw/{trackId}.audio (Host, Content-Type, Content-Length)
    Caddy->>S3: Проксирование PUT в "raw" (сохранение оригинального Host)
    S3-->>Manager: 200 OK (ETag)
    end

    rect rgb(30, 55, 45)
    Note over S3,Worker: 3. Идемпотентное транскодирование с арендой locked_until
    S3-)Kafka: Bucket Notification: upload.completed (key, eTag)
    Kafka-)Worker: Consume upload.completed
    Worker->>Worker: UPSERT processing_jobs по (track_id, source_etag), locked_until = NOW() + 5m
    Worker-)Kafka: Publish: processing.status (PROCESSING)
    Kafka-)Catalog: Consume -> UPDATE processing_status = PROCESSING

    Worker->>S3: GET raw/{trackId}.audio
    Worker->>Worker: Валидация через ffprobe

    alt Файл валиден
        Worker->>Worker: FFmpeg -> multi-bitrate HLS (master.m3u8 + варианты .m3u8 + .ts)
        Worker->>S3: PUT hls/tracks/{trackId}/{jobId}/*
        Worker->>Worker: UPDATE processing_jobs (COMPLETED, duration_sec, hls_prefix), очистка /tmp
        Worker-)Kafka: Publish: processing.status (COMPLETED, durationSec, hlsPrefix)
        Worker->>Kafka: Commit offset
        Kafka-)Catalog: Consume -> UPDATE processing_status = READY, duration_sec, hls_prefix
    else Ошибка валидации или исчерпан лимит попыток
        Worker->>Worker: UPDATE processing_jobs (FAILED, error_message), очистка /tmp
        Worker-)Kafka: Publish: processing.status (FAILED, errorReason)
        Worker->>Kafka: Commit offset
        Kafka-)Catalog: Consume -> UPDATE processing_status = FAILED
    end
    end
```

* **Защита от падения воркера (OOM) и потери статуса без Outbox:**
  1. Если воркер упал после `UPDATE processing_jobs SET status = 'COMPLETED'`, но до отправки в Kafka и коммита offset, при передоставке `upload.completed` воркер видит готовую запись `(track_id, source_etag)` и повторно отправляет `processing.status` из сохранённых в `processing_jobs` полей `duration_sec` и `hls_prefix`.
  2. Если воркер умер во время работы FFmpeg, а ребаланс Kafka произошёл раньше истечения `locked_until`, минутный sweeper-тикер внутри `Processing Service` подбирает записи `status = 'PROCESSING' AND locked_until < NOW()` и перезапускает их из `raw` (либо переводит в `FAILED` с отправкой `processing.status`).

---

### 4.2. Авторизованный HLS-стриминг, `manifestUrl` и подпись SigV4 в `xcaddy`

Эндпоинт старта стрима не читает файлы из S3, а возвращает клиенту JSON `{ manifestUrl, playSessionId }` и устанавливает куку `stream_token` с **`Path=/`**. Благодаря `Path=/` браузер прикладывает текущую куку и к запросам за HLS-манифестами/чанками (`/tracks/*`), и к следующему handshake-запросу `/api/v1/tracks/{nextId}/stream?keepTrackId={prevId}`, а `hls.js` корректно резолвит все относительные ссылки внутри `master.m3u8` относительно `/tracks/{id}/{jobId}/`.

**Порядок обработки запроса `GET /tracks/{trackId}/{jobId}/*` в Go-плагине `xcaddy`:**
1. Проверить подпись и `exp` куки `stream_token`, убедиться, что `{trackId}` из URL входит в `claims.tracks` (окно до 2 треков).
2. Переписать `r.URL.Path` на `/hls/tracks/{trackId}/{jobId}/...`, выставить `r.Host` равным внутреннему хосту MinIO, удалить клиентские заголовки `Cookie` и `Authorization`, установить `X-Amz-Content-Sha256: UNSIGNED-PAYLOAD`.
3. Подписать модифицированный запрос через AWS SigV4 (`v4.NewSigner()`) сервисными read-only ключами Caddy.
4. Передать запрос стандартному `reverse_proxy` Caddy без перезаписи подписанного заголовка `Host`.

```mermaid
sequenceDiagram
    autonumber
    actor User as Слушатель (hls.js)
    participant Caddy as Caddy (xcaddy plugin)
    participant GW as API Gateway (Go)
    participant Stream as Streaming Service (Go)
    participant Redis as Redis
    participant Catalog as Catalog Service (Java)
    participant S3 as MinIO (hls)

    rect rgb(30, 45, 65)
    Note over User,Catalog: 1. Handshake: выдача manifestUrl, playSessionId и stream_token
    User->>Caddy: GET /api/v1/tracks/{id}/stream?keepTrackId={prevId} (Bearer JWT + Cookie stream_token)
    Caddy->>GW: Проксирование
    GW->>Stream: GET /api/v1/tracks/{id}/stream (X-User-Id, Cookie)

    Stream->>Redis: GET track:avail:{id}
    alt Cache Miss
        Stream->>Catalog: gRPC: GetTrackAvailability(trackId)
        Catalog-->>Stream: { available: true, durationSec, hlsPrefix }
        Stream->>Redis: SET track:avail:{id}
    end

    Stream->>Stream: Проверка keepTrackId по старой куке stream_token и track:avail:{prevId}
    Stream->>Redis: HSET play_session:{sessionId} (userId, trackId, durationSec, startedAt - без поля counted)
    Stream->>Stream: Генерация stream_token JWT { sub, tracks: [prevId, id], exp }
    Stream-->>User: 200 OK JSON { manifestUrl: "/tracks/{id}/{jobId}/master.m3u8", playSessionId }<br/>Set-Cookie: stream_token=JWT (Path=/, HttpOnly, SameSite=Lax)
    end

    rect rgb(60, 50, 30)
    Note over User,S3: 2. Прямая раздача master.m3u8, профилей и сегментов из приватного бакета hls
    User->>Caddy: GET /tracks/{id}/{jobId}/master.m3u8 (Cookie: stream_token)
    Note over Caddy: 1. Проверка stream_token и trackId<br/>2. Rewrite Path -> /hls/tracks/..., очистка Cookie, подпись AWS SigV4
    Caddy->>S3: GET /hls/tracks/{id}/{jobId}/master.m3u8 (Signed Host, AWS SigV4)
    S3-->>User: 200 OK (master.m3u8 с относительными путями 128k/playlist.m3u8)

    User->>Caddy: GET /tracks/{id}/{jobId}/128k/segN.ts (Cookie: stream_token)
    Note over Caddy: Проверка JWT в памяти + подпись AWS SigV4
    Caddy->>S3: GET /hls/tracks/{id}/{jobId}/128k/segN.ts
    S3-->>User: 200 OK (аудио-сегмент)
    end
```

* При отправке событий прогресса (`POST /api/v1/playback/events`) и достижении порога (30 сек или 50% длительности) `Streaming Service` выполняет атомарный `HSETNX play_session:{sessionId} counted 1`: событие `PLAY_CONFIRMED` уходит в Kafka ровно один раз (только при ответе `1`).

---

## 5. Наблюдаемость и нагрузочное исследование

* **Метрики (Prometheus + Grafana):**
  * Java-сервисы: `spring-boot-starter-actuator` + `micrometer-registry-prometheus`.
  * Go-сервисы: `prometheus/client_golang` (RPS, latency, активные и перезапущенные задачи воркеров).
  * Инфраструктура: `postgres_exporter`, `kafka-exporter` (consumer lag), встроенные метрики MinIO.
* **Трассировка:** OpenTelemetry + Grafana Tempo / Jaeger со сквозным пробросом `X-Request-Id` и W3C `traceparent` через HTTP, gRPC и заголовки Kafka.
* **Нагрузочное тестирование (k6):** воспроизводимое A/B-исследование в Kubernetes с записью метрик через Prometheus `remote-write` - сравнение проксирования HLS-сегментов через `Streaming Service` и прямой edge-раздачи через связку `xcaddy` (JWT + SigV4) + MinIO (`hls`).
