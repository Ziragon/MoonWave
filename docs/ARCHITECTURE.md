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
    Client["Web Client<br/>(Frontend / HLS)"]

    subgraph Edge["Edge Layer"]
        Caddy["Caddy (xcaddy)<br/>JWT Cookie Plugin"]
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
    Caddy -->|"/tracks/*<br/>(stream_token -> hls)"| MinIO
    Caddy -->|"/public/* (GET)<br/>/raw/* & /public/* (Presigned PUT)"| MinIO

    GW -->|"HTTP"| User
    GW -->|"HTTP"| Catalog
    GW -->|"HTTP"| Stream
    GW -->|"HTTP (Admin only)"| Proc
    GW -.->|"RL & Blacklist"| Redis

    Stream -->|"gRPC<br/>(fallback)"| Catalog
    User -.->|"Presigned URL (avatars)"| MinIO
    Catalog -.->|"Presigned URL (raw / covers)"| MinIO

    MinIO -.->|"upload.completed"| Kafka
    Kafka -.->|"upload.completed"| Proc
    Proc -->|"GET raw /<br/>PUT hls"| MinIO
    Proc -.->|"processing.*"| Kafka
    Kafka -.->|"processing.*<br/>playback.events"| Catalog
    Catalog -.->|"catalog.track.*<br/>catalog.release.*"| Kafka
    Kafka -.->|"catalog.track.*"| Stream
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
| **Edge Proxy** | Caddy (`xcaddy` + Go-плагин) | Единая точка входа. Проксирует `/api/*` на Gateway, прямые загрузки по Presigned PUT в MinIO (`raw`, `public`), раздаёт публичную статику (`public`) и проверяет `stream_token` в памяти перед раздачей HLS-сегментов из приватного бакета `hls`. |
| **API Gateway** | Go 1.26 (`chi`) | Маршрутизация, валидация Access JWT (RS256/JWKS), Rate Limiting и проверка блокировок в Redis, Circuit Breaker, проброс заголовков контекста (`X-User-Id`, `X-User-Roles`, `X-Gateway-Secret`), агрегация Swagger UI. |
| **User Service** | Java 25, Spring Boot, Liquibase | Регистрация, вход, выпуск JWT (RS256), ротация refresh-токенов (token family + Redis grace period), управление сессиями, профиль и Presigned URL для аватаров, глобальные роли (`ROLE_USER`, `ROLE_ADMIN`), блокировка пользователей. |
| **Catalog Service** | Java 25, Spring Boot, Liquibase | Артисты, права менеджеров (`OWNER`/`MANAGER`), альбомы, треки, справочник жанров, полнотекстовый поиск (PostgreSQL GIN), медиатека (реакции, плейлисты), рекомендации, модерация, выдача Presigned URLs для аудио и обложек. |
| **Processing Service** | Go 1.26, FFmpeg / `ffprobe` | Event-driven воркер без публичного пользовательского API. Валидация исходников, транскодирование в многопрофильный HLS, выгрузка в бакет `hls`, идемпотентность задач и закрытый admin REST-контур для просмотра и перезапуска упавших задач. |
| **Streaming Service** | Go 1.26 | Авторизация старта воспроизведения, кэш доступности треков в Redis (fallback по gRPC в Catalog + инвалидация по Kafka), выпуск `stream_token` и `X-Play-Session-Id`, отдача `master.m3u8`, приём событий прогресса и история прослушиваний. |

### Обоснование архитектуры и стека

1. **Разделение профилей нагрузки:** `Processing Service` изолирует ресурсоёмкие CPU/IO-задачи транскодирования FFmpeg и масштабируется независимо; `Streaming Service` обслуживает высокочастотные старты стримов и события плеера отдельно от тяжёлых поисковых и транзакционных запросов каталога.
2. **Изоляция отказов (Fault Isolation):** сбой воркера на битом аудиофайле не затрагивает каталог и воспроизведение готовых треков, а временная недоступность `Catalog Service` не останавливает стриминг за счёт кэша доступности треков в Redis.
3. **Распределение языков:** Java 25 и Spring Boot закрывают сложную доменную модель, транзакции и RBAC (`User`, `Catalog`), а Go 1.26 используется для сетевого проксирования, конкурентных воркеров и минимальных задержек (`Gateway`, `Streaming`, `Processing`, плагин `xcaddy`).

---

## 3. Ключевые архитектурные решения

### 3.1. Аутентификация, роли и мгновенная блокировка

* **Токены:** `Access JWT` передаётся в `Authorization: Bearer` и подписывается асимметричным ключом (**RS256**). `Refresh Token` передаётся в `HttpOnly` Cookie, хранится в БД в виде SHA-256 хэша и ротируется с отслеживанием `family_id` и коротким grace period в Redis для параллельных запросов с одной вкладки.
* **Проброс контекста:** `API Gateway` проверяет подпись JWT по публичному ключу (JWKS) и передаёт внутренним сервисам заголовки `X-Request-Id`, `X-User-Id`, `X-User-Roles` (`ROLE_USER`, `ROLE_ADMIN`) и `X-Gateway-Secret`.
* **Мгновенный отзыв доступа:** при бане пользователя `User Service` отзывает все его refresh-токены и записывает в Redis ключ `blocked:user:{userId}` с TTL, равным сроку жизни access-токена. `API Gateway` проверяет этот ключ в одном Redis-пайплайне с Rate Limiting.
* **Модель владения контентом и совместные релизы:**
  * Пользователи связываются с карточками исполнителей через `artist_managers` с ролями `OWNER` (управляет контентом и составом менеджеров) и `MANAGER` (управляет контентом).
  * У каждого альбома задаётся основной исполнитель-владелец `primary_artist_id`, по которому строго проверяются права на редактирование релиза, загрузку треков/обложек и публикацию. Соавторы совместного альбома указываются в `album_artists` (и `track_artists` на уровне треков): релиз отображается в их дискографии, но права управления остаются только у менеджеров `primary_artist_id` и `ROLE_ADMIN`.
  * Управление глобальным справочником жанров и перезапуск задач в `Processing Service` доступны только `ROLE_ADMIN`.
  * Гости могут просматривать опубликованный каталог и поиск, но потоковое воспроизведение доступно только авторизованным пользователям.

### 3.2. Изоляция бакетов MinIO и контроль прямой загрузки

Хранилище S3 разделено на три бакета по уровню доступа:
* `public` (публичный read-only) - только обложки альбомов/плейлистов и аватары пользователей/артистов.
* `raw` (приватный) - сырые аудиофайлы, доступные на чтение только воркерам `Processing Service`. Старые исходники удаляются по MinIO Lifecycle Policy (через 14 дней), что позволяет перезапускать упавшие задачи без повторной загрузки файла клиентом.
* `hls` (приватный) - транскодированные плейлисты и `.ts`-сегменты, раздаваемые наружу исключительно через плагин `xcaddy` при валидной куке `stream_token`.

Для защиты прямой загрузки по **Presigned PUT** клиент передаёт в запросе на получение ссылки `contentType` и `contentLength`. Сервис проверяет белый список MIME-типов и верхний предел размера (например, до 100 МБ для аудио и до 5 МБ для изображений), после чего включает `Content-Type` и точный `Content-Length` в подписанные заголовки S3 URL. Любая попытка загрузить файл иного размера или с подменённым заголовком отклоняется MinIO с `403 SignatureDoesNotMatch`, дополнительно на Caddy действует ограничение `request_body.max_size`.

### 3.3. Жизненный цикл контента и инвалидация кэша

* Статус публикации `publication_status` един для артистов, альбомов и треков: `DRAFT`, `PUBLISHED`, `UNPUBLISHED`, `BLOCKED`.
* Трек дополнительно имеет статус обработки `processing_status`: `PENDING_UPLOAD` -> `PROCESSING` -> `READY` | `FAILED`. Доступные битрейты не дублируются в БД и определяются клиентом из `master.m3u8`.
* Публикация трека разрешена только при `processing_status == READY` и `publication_status != BLOCKED`.
* При блокировке трека, альбома или исполнителя администратором `Catalog Service` публикует события `catalog.track.blocked` по всем затронутым `trackId`, чтобы `Streaming Service` немедленно удалил записи `track:avail:{trackId}` из Redis.

---

## 4. Ключевые потоки взаимодействия

### 4.1. Загрузка и асинхронная обработка аудиофайла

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
    Note over Manager,Catalog: 1. Создание трека и выдача подписанного Presigned PUT
    Manager->>Caddy: POST /api/v1/tracks (метаданные, contentType, contentLength)
    Caddy->>GW: Проксирование
    GW->>Catalog: POST /api/v1/tracks (X-User-Id, X-Gateway-Secret)
    Catalog->>Catalog: Проверка прав по albums.primary_artist_id, валидация MIME и размера
    Catalog->>Catalog: INSERT track (PENDING_UPLOAD / DRAFT), подпись Content-Type и Content-Length
    Catalog-->>Manager: 201 Created (trackId, presignedPutUrl)
    end

    rect rgb(60, 50, 30)
    Note over Manager,S3: 2. Прямая загрузка исходника в приватный бакет raw
    Manager->>Caddy: PUT /raw/{trackId}.audio (Content-Type, Content-Length, бинарные данные)
    Caddy->>S3: Проксирование PUT в бакет "raw" (проверка подписи S3)
    S3-->>Manager: 200 OK (ETag)
    end

    rect rgb(30, 55, 45)
    Note over S3,Worker: 3. Валидация и транскодирование в приватный бакет hls
    S3-)Kafka: Bucket Notification: upload.completed (key, eTag)
    Kafka-)Worker: Consume upload.completed
    Worker->>Worker: Идемпотентная фиксация в processing_jobs по UNIQUE(track_id, source_etag)
    Worker->>S3: GET raw/{trackId}.audio
    Worker->>Worker: Валидация через ffprobe (формат, кодек, длительность)

    alt Файл валиден
        Worker->>Worker: FFmpeg -> multi-bitrate HLS (master.m3u8 + профильные .m3u8 + .ts)
        Worker->>S3: PUT hls/tracks/{trackId}/*
        Worker->>Worker: Очистка /tmp, статус COMPLETED
        Worker-)Kafka: Publish: processing.completed (trackId, durationSec, hlsPrefix)
        Kafka-)Catalog: Consume: processing.completed
        Catalog->>Catalog: UPDATE processing_status = READY, duration_sec, hls_prefix
    else Файл повреждён или ошибка FFmpeg
        Worker->>Worker: Очистка /tmp, запись диагностики, статус FAILED
        Worker-)Kafka: Publish: processing.failed (trackId, errorReason)
        Kafka-)Catalog: Consume: processing.failed
        Catalog->>Catalog: UPDATE processing_status = FAILED
    end
    end
```

---

### 4.2. Авторизованный HLS-стриминг и бесшовная предзагрузка

Кастомный HTTP-middleware плагин для Caddy (`xcaddy`) проверяет `HttpOnly` Cookie `stream_token` со **скользящим окном до 2 `trackId`** (текущий играющий трек + предзагружаемый следующий трек) и проксирует сегменты из приватного бакета `hls` в обход микросервисов.

Для защиты от подстановки чужого или неопубликованного идентификатора в параметр `?keepTrackId={prevId}` `Streaming Service` переносит `prevId` в новый `stream_token` **только при одновременном выполнении двух условий**:
1. В запросе уже присутствует валидная неистёкшая кука `stream_token`, внутри которой содержится этот `prevId`.
2. Трек `prevId` не заблокирован (проверка по кэшу `track:avail:{prevId}`).

```mermaid
sequenceDiagram
    autonumber
    actor User as Слушатель
    participant Caddy as Caddy (xcaddy plugin)
    participant GW as API Gateway (Go)
    participant Stream as Streaming Service (Go)
    participant Redis as Redis
    participant Catalog as Catalog Service (Java)
    participant S3 as MinIO (hls)

    rect rgb(30, 45, 65)
    Note over User,Catalog: 1. Handshake: проверка доступности и выдача stream_token
    User->>Caddy: GET /api/v1/tracks/{id}/stream?keepTrackId={prevId} (Bearer JWT + старый stream_token)
    Caddy->>GW: Проксирование
    GW->>Stream: GET /api/v1/tracks/{id}/stream (X-User-Id, Cookie)

    Stream->>Redis: GET track:avail:{id}
    alt Cache Miss
        Stream->>Catalog: gRPC: GetTrackAvailability(trackId)
        Catalog-->>Stream: { available: true, durationSec, hlsPrefix }
        Stream->>Redis: SET track:avail:{id}
    end

    Stream->>Stream: Валидация keepTrackId по старой куке stream_token и статусу в Redis
    Stream->>Redis: SET play_session:{sessionId} (userId, trackId, counted=false)
    Stream->>Stream: Генерация stream_token JWT { sub, tracks: [prevId, id], exp }
    Stream->>S3: GET hls/tracks/{id}/master.m3u8
    Stream-->>User: 200 OK (master.m3u8)<br/>X-Play-Session-Id: {sessionId}<br/>Set-Cookie: stream_token=JWT (Path=/tracks/, HttpOnly)
    end

    rect rgb(60, 50, 30)
    Note over User,S3: 2. Прямая раздача плейлистов и чанков из бакета hls
    User->>Caddy: GET /tracks/{id}/128k/playlist.m3u8 (Cookie: stream_token)
    Note over Caddy: Проверка подписи JWT, exp и<br/>наличия urlTrackId в claims.Tracks
    Caddy->>S3: GetObject: hls/tracks/{id}/128k/playlist.m3u8
    S3-->>User: 200 OK (playlist.m3u8)

    User->>Caddy: GET /tracks/{id}/128k/segN.ts (Cookie: stream_token)
    Note over Caddy: Проверка JWT в памяти
    Caddy->>S3: GetObject: hls/tracks/{id}/128k/segN.ts
    S3-->>User: 200 OK (аудио-сегмент)
    end
```

* Время жизни `stream_token` рассчитывается динамически от длительности трека: `max(10 мин, durationSec * 1.5)`.
* При истечении куки на долгой паузе (`401/403` на сегменте) плеер `hls.js` повторно запрашивает `/api/v1/tracks/{id}/stream` и прозрачно обновляет `stream_token`.

---

## 5. Наблюдаемость и нагрузочное исследование

* **Метрики (Prometheus + Grafana):**
  * Java-сервисы: `spring-boot-starter-actuator` + `micrometer-registry-prometheus`.
  * Go-сервисы: `prometheus/client_golang` (RPS, latency, активные задачи воркеров).
  * Инфраструктура: `postgres_exporter`, `kafka-exporter` (consumer lag), встроенные метрики MinIO.
* **Трассировка:** OpenTelemetry + Grafana Tempo / Jaeger со сквозным пробросом `X-Request-Id` и W3C `traceparent` через HTTP, gRPC и заголовки Kafka.
* **Нагрузочное тестирование (k6):** воспроизводимое A/B-исследование в Kubernetes с записью метрик через Prometheus `remote-write` - сравнение проксирования HLS-сегментов через `Streaming Service` и прямой edge-раздачи через связку `xcaddy` + MinIO (`hls`).
