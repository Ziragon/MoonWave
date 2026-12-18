# MoonWave - схема баз данных и хранилищ

Хранение данных организовано по принципу **Database per Service**: сервисы используют единый инстанс PostgreSQL 17 с разделением на 4 изолированные логические базы данных (`user_db`, `catalog_db`, `processing_db`, `streaming_db`). Межсервисные связи являются логическими (по ID) без физических `FOREIGN KEY` между базами. Для корректной работы между JVM и Go-сервисами все временные метки хранятся в `TIMESTAMPTZ` (UTC).

Документ описывает схему данных для контура `Must Have` и `Should Have`. Опциональные расширения уровня `Could Have` (подписки, уведомления, аудит) вынесены за рамки базовой схемы.

---

## 1. User Service Database (`user_db`)

Ответственность: учётные записи, глобальные роли, сессии (refresh-токены) и блокировки.

### `users`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `BIGINT` | `PK` (sequence, inc=50) | Уникальный ID пользователя (`sub` в JWT) |
| `email` | `VARCHAR(255)` | `NOT NULL`, partial `UNIQUE` (`WHERE deleted_at IS NULL`) | Логин пользователя |
| `password_hash` | `VARCHAR(255)` | `NOT NULL` | Хэш пароля |
| `username` | `VARCHAR(50)` | `NOT NULL` | Отображаемое имя пользователя |
| `avatar_url` | `VARCHAR(512)` | `NULL` | Подтверждённая ссылка на аватар в MinIO (бакет `public`) |
| `blocked_until` | `TIMESTAMPTZ` | `NULL` | Дата окончания блокировки (`NULL` - активен) |
| `deleted_at` | `TIMESTAMPTZ` | `NULL` | Отметка мягкого удаления аккаунта |
| `version` | `BIGINT` | `NOT NULL DEFAULT 0` | Версия записи для оптимистичной блокировки |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата регистрации |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата обновления |

### `roles` и `user_roles`

* `roles`: `id` (`SERIAL PK`), `name` (`VARCHAR(32) UNIQUE NOT NULL` - значения `ROLE_USER`, `ROLE_ADMIN`).
* `user_roles`: составной `PK (user_id, role_id)` с `FK` на `users.id` и `roles.id`.

### `tokens`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `BIGSERIAL` | `PK` | ID записи |
| `user_id` | `BIGINT` | `FK -> users.id`, `NOT NULL`, `INDEX` | Владелец сессии (индекс для выборки и массового отзыва сессий) |
| `family_id` | `UUID` | `NOT NULL`, `INDEX` | Идентификатор цепочки ротации refresh-токенов |
| `token_hash` | `VARCHAR(64)` | `UNIQUE NOT NULL` | SHA-256 хэш refresh-токена |
| `ip_address` | `VARCHAR(255)` | `NULL` | IP-адрес клиента |
| `device_info` | `VARCHAR(255)` | `NULL` | User-Agent / устройство |
| `expires_at` | `TIMESTAMPTZ` | `NOT NULL` | Срок жизни токена |
| `consumed_at` | `TIMESTAMPTZ` | `NULL` | Время использования при ротации |
| `revoked_at` | `TIMESTAMPTZ` | `NULL` | Время принудительного отзыва |
| `last_used_at` | `TIMESTAMPTZ` | `NULL` | Последняя активность сессии |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата создания |

---

## 2. Catalog Service Database (`catalog_db`)

Ответственность: метаданные каталога, права менеджеров артистов, полнотекстовый поиск (GIN), личная медиатека, рекомендации и гарантии доставки событий каталога.

### 2.1. Контент и управление артистами

#### `artists`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `UUID` | `PK` (UUIDv7) | Публичный ID исполнителя |
| `name` | `VARCHAR(120)` | `NOT NULL`, `INDEX` | Сценическое имя |
| `slug` | `VARCHAR(140)` | `UNIQUE NOT NULL` | ЧПУ-идентификатор |
| `bio` | `TEXT` | `NULL` | Описание исполнителя |
| `avatar_url` | `VARCHAR(512)` | `NULL` | Подтверждённая ссылка на аватар в MinIO (бакет `public`) |
| `publication_status` | `VARCHAR(20)` | `NOT NULL DEFAULT 'DRAFT'` | `DRAFT`, `PUBLISHED`, `UNPUBLISHED`, `BLOCKED` |
| `is_verified` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | Признак верификации карточки администратором |
| `search_vector` | `TSVECTOR` | `GIN INDEX` | Вектор для полнотекстового поиска по исполнителям |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата создания |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата обновления |

#### `artist_managers`

Связывает пользователей с карточками исполнителей для проверки прав в кабинете менеджера (`/api/v1/studio/*`).

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `artist_id` | `UUID` | `FK -> artists.id` | Исполнитель |
| `user_id` | `BIGINT` | `NOT NULL`, `INDEX` | Логическая ссылка на `user_db.users.id` |
| `access_role` | `VARCHAR(20)` | `NOT NULL` | `OWNER` (управляет контентом и со-менеджерами) или `MANAGER` (управляет контентом) |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата назначения |
| **PK** | `(artist_id, user_id)` | | Составной первичный ключ |

#### `albums`

Владение и права доступа к альбому определяются строго через `primary_artist_id`. Соавторы совместных релизов хранятся в связующей таблице `album_artists`.

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `UUID` | `PK` (UUIDv7) | ID альбома |
| `primary_artist_id` | `UUID` | `FK -> artists.id`, `NOT NULL`, `INDEX` | Основной исполнитель-владелец релиза (проверка прав `OWNER`/`MANAGER`) |
| `title` | `VARCHAR(150)` | `NOT NULL` | Название релиза |
| `type` | `VARCHAR(20)` | `NOT NULL DEFAULT 'ALBUM'` | `SINGLE`, `EP`, `ALBUM` |
| `release_date` | `DATE` | `NULL` | Дата выхода |
| `cover_url` | `VARCHAR(512)` | `NULL` | Подтверждённая ссылка на обложку в MinIO (бакет `public`) |
| `publication_status` | `VARCHAR(20)` | `NOT NULL DEFAULT 'DRAFT'` | `DRAFT`, `PUBLISHED`, `UNPUBLISHED`, `BLOCKED` |
| `search_vector` | `TSVECTOR` | `GIN INDEX` | Вектор для полнотекстового поиска по альбомам |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата создания |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата обновления |

#### `tracks`

Доступные битрейты HLS не дублируются в БД: единственным источником правды по профилям качества выступает `master.m3u8`. Поле `hls_prefix` включает `jobId` (`tracks/{trackId}/{jobId}/`), что делает переключение на новую версию аудиофайла атомарным без перезаписи старых сегментов.

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `UUID` | `PK` (UUIDv7) | ID трека |
| `album_id` | `UUID` | `FK -> albums.id`, `NOT NULL`, `INDEX` | Привязка к альбому |
| `title` | `VARCHAR(150)` | `NOT NULL` | Название трека |
| `disc_number` | `INT` | `NOT NULL DEFAULT 1` | Номер диска |
| `track_number` | `INT` | `NOT NULL` | Порядковый номер в альбоме |
| `duration_sec` | `INT` | `NULL` | Длительность в секундах (заполняется после `ffprobe`) |
| `explicit` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | Признак explicit content |
| `hls_prefix` | `VARCHAR(255)` | `NULL` | Версионированный префикс HLS в бакете `hls` (`tracks/{trackId}/{jobId}/`) |
| `processing_status` | `VARCHAR(20)` | `NOT NULL DEFAULT 'PENDING_UPLOAD'` | `PENDING_UPLOAD`, `PROCESSING`, `READY`, `FAILED` |
| `publication_status` | `VARCHAR(20)` | `NOT NULL DEFAULT 'DRAFT'` | `DRAFT`, `PUBLISHED`, `UNPUBLISHED`, `BLOCKED` |
| `play_count` | `BIGINT` | `NOT NULL DEFAULT 0` | Счётчик подтверждённых прослушиваний |
| `search_vector` | `TSVECTOR` | `GIN INDEX` | Вектор для полнотекстового поиска по трекам |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата создания |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата обновления |

#### Связующие таблицы каталога

* `album_artists`: `PK (album_id, artist_id)` с `FK` на `albums.id` и `artists.id`, `INDEX (artist_id)`, `display_order` (`INT NOT NULL DEFAULT 0`). Определяет всех исполнителей альбома (основного и соавторов) для кредитов и дискографии без выдачи соавторам прав управления релизом.
* `track_artists`: `PK (track_id, artist_id)` с `FK` на `tracks.id` и `artists.id`, `INDEX (artist_id)`, `artist_type` (`MAIN`, `FEATURED`, `REMIXER`), `display_order` (`INT NOT NULL DEFAULT 0`).
* `genres`: `id` (`SERIAL PK`), `name` (`VARCHAR(50) UNIQUE NOT NULL`), `slug` (`VARCHAR(60) UNIQUE NOT NULL`). Редактируется только `ROLE_ADMIN`.
* `track_genres`: `PK (track_id, genre_id)` с `FK` на `tracks.id` и `genres.id`, `INDEX (genre_id)`. Привязка выполняется менеджерами основного исполнителя альбома.

---

### 2.2. Личная медиатека

#### `user_track_reactions`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `user_id` | `BIGINT` | `NOT NULL` | Логическая ссылка на `user_db.users.id` |
| `track_id` | `UUID` | `FK -> tracks.id`, `INDEX` | Трек |
| `reaction` | `VARCHAR(16)` | `NOT NULL` | `LIKE` или `DISLIKE` |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата реакции |
| **PK** | `(user_id, track_id)` | | Гарантирует идемпотентность реакций |

#### `playlists`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `UUID` | `PK` (UUIDv7) | ID плейлиста |
| `owner_user_id` | `BIGINT` | `NOT NULL`, `INDEX` | Владелец плейлиста (`user_db.users.id`) |
| `title` | `VARCHAR(150)` | `NOT NULL` | Название плейлиста |
| `description` | `TEXT` | `NULL` | Описание плейлиста |
| `cover_url` | `VARCHAR(512)` | `NULL` | Подтверждённая ссылка на обложку в MinIO (бакет `public`) |
| `visibility` | `VARCHAR(20)` | `NOT NULL DEFAULT 'PRIVATE'` | `PRIVATE`, `PUBLIC`, `BY_LINK` |
| `version` | `BIGINT` | `NOT NULL DEFAULT 0` | Версия для оптимистичной блокировки |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата создания |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата обновления |

#### `playlist_tracks`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `playlist_id` | `UUID` | `FK -> playlists.id` | ID плейлиста |
| `track_id` | `UUID` | `FK -> tracks.id`, `INDEX` | ID трека |
| `position` | `INT` | `NOT NULL` | Порядковый номер трека в плейлисте |
| `added_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата добавления |
| **PK** | `(playlist_id, track_id)` | | Индекс `INDEX (playlist_id, position)` для быстрой сортировки состава |

---

### 2.3. Рекомендации и контур надёжности (`Should Have`, Этап 5)

#### `user_track_scores`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `user_id` | `BIGINT` | `NOT NULL` | ID пользователя (`user_db.users.id`) |
| `track_id` | `UUID` | `FK -> tracks.id`, `INDEX` | ID трека |
| `explicit_score` | `REAL` | `NOT NULL DEFAULT 0` | Явные сигналы (лайк, дизлайк, добавление в плейлист) |
| `implicit_score` | `REAL` | `NOT NULL DEFAULT 0` | Неявные сигналы (подтверждённые прослушивания, скипы; clamped) |
| `is_disliked` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | Жёсткий фильтр исключения из рекомендаций |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата пересчёта |
| **PK** | `(user_id, track_id)` | | Составной первичный ключ |

#### `track_similarities`

Предрасчитанная матрица item-to-item близости (косинусная близость по `user_track_scores`).

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `track_id` | `UUID` | `FK -> tracks.id` | Исходный трек |
| `similar_track_id` | `UUID` | `FK -> tracks.id` | Похожий трек |
| `score` | `REAL` | `NOT NULL` | Коэффициент близости `(0..1]` |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Дата расчёта |
| **PK** | `(track_id, similar_track_id)` | | Индекс по `(track_id, score DESC)` |

#### Служебные таблицы консистентности событий (Этап 5)

* `outbox_events`: `id` (`UUID PK`), `topic` (`VARCHAR(100) NOT NULL`), `partition_key` (`VARCHAR(64) NOT NULL`), `payload` (`JSONB NOT NULL`), `created_at` (`TIMESTAMPTZ NOT NULL DEFAULT NOW()`), `published_at` (`TIMESTAMPTZ NULL`), partial `INDEX (created_at) WHERE published_at IS NULL`. Обеспечивает атомарную запись изменений статуса публикации/блокировки и событий `catalog.track.availability` без потери сообщений при падении сервиса.
* `processed_events`: `event_id` (`UUID PK`), `processed_at` (`TIMESTAMPTZ NOT NULL DEFAULT NOW()`). Защищает консьюмер `playback.events` от двойного инкремента `play_count` и `user_track_scores` при повторной доставке из Kafka.

---

## 3. Processing Service Database (`processing_db`)

Ответственность: идемпотентность воркеров транскодирования, аренда задач (`locked_until`), хранение результата для повторной публикации статуса без Outbox и диагностика ошибок.

### `processing_jobs`

* Уникальность `(track_id, source_etag)` отличает дубликаты `upload.completed` от загрузки новой версии файла.
* Поля `duration_sec` и `hls_prefix` сохраняются в одной транзакции с `status = 'COMPLETED'`. Воркер коммитит offset Kafka только после отправки события `processing.status`: если процесс упал между коммитом в БД и отправкой в Kafka, при передоставке сообщения воркер читает готовые `duration_sec` и `hls_prefix` из строки БД и досылает событие без повторного транскодирования.
* Фоновый sweeper-тикер (раз в минуту, `FOR UPDATE SKIP LOCKED`) находит зависшие задачи (`status = 'PROCESSING' AND locked_until < NOW()`) после аварийного завершения пода (например, OOM) и перезапускает их либо переводит в `FAILED` при исчерпании `retry_count`.

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `UUID` | `PK` (UUIDv7) | ID задачи (используется в `hls_prefix`: `tracks/{trackId}/{jobId}/`) |
| `track_id` | `UUID` | `NOT NULL`, `INDEX` | Логическая ссылка на `catalog_db.tracks.id` |
| `source_bucket` | `VARCHAR(100)` | `NOT NULL` | Исходный бакет MinIO (`raw`) |
| `source_key` | `VARCHAR(255)` | `NOT NULL` | Ключ исходного аудиофайла (`{trackId}.audio`) |
| `source_etag` | `VARCHAR(64)` | `NOT NULL` | ETag объекта S3 для идемпотентности загрузки |
| `status` | `VARCHAR(20)` | `NOT NULL` | `PENDING`, `PROCESSING`, `COMPLETED`, `FAILED` |
| `retry_count` | `INT` | `NOT NULL DEFAULT 0` | Счётчик попыток обработки |
| `locked_until` | `TIMESTAMPTZ` | `NULL` | Срок аренды задачи активным воркером (`NOW() + 5m`) |
| `duration_sec` | `INT` | `NULL` | Рассчитанная длительность трека (для идемпотентной досылки в Kafka) |
| `hls_prefix` | `VARCHAR(255)` | `NULL` | Сформированный префикс в бакете `hls` (`tracks/{trackId}/{jobId}/`) |
| `worker_pod` | `VARCHAR(100)` | `NULL` | Имя инстанса/пода воркера |
| `error_message` | `TEXT` | `NULL` | Безопасное описание причины ошибки |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Время постановки задачи |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Время последнего обновления |
| **UNIQUE** | `(track_id, source_etag)` | | Индекс `INDEX (status, locked_until)` для минутного sweeper-тикера |

---

## 4. Streaming Service Database (`streaming_db`)

Ответственность: сессионный журнал прослушиваний с обновлением прогресса (`UPSERT` по `play_session_id`) для истории воспроизведения и функции "Продолжить слушать".

### `playback_history`

События прогресса в рамках одной сессии обновляют `listened_sec`, `last_position_sec`, `completion_type` и `updated_at` по `ON CONFLICT (play_session_id) DO UPDATE`.

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `BIGSERIAL` | `PK` | ID записи |
| `play_session_id` | `UUID` | `UNIQUE NOT NULL` | Ключ сессии воспроизведения (выдаётся при старте стрима) |
| `user_id` | `BIGINT` | `NOT NULL` | Логическая ссылка на `user_db.users.id` |
| `track_id` | `UUID` | `NOT NULL`, `INDEX` | Логическая ссылка на `catalog_db.tracks.id` |
| `listened_sec` | `INT` | `NOT NULL` | Накопленное время прослушивания в сессии (сек) |
| `last_position_sec` | `INT` | `NOT NULL DEFAULT 0` | Последняя позиция в треке (для "Продолжить слушать") |
| `completion_type` | `VARCHAR(20)` | `NOT NULL` | `PAUSED`, `CONFIRMED`, `COMPLETED`, `SKIPPED` |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Время начала сессии |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | Время последнего обновления позиции |

Индексы `playback_history`:
* `INDEX (user_id, updated_at DESC)` - выборка недавней истории прослушиваний пользователя;
* `INDEX (user_id, track_id)` - быстрый поиск последней позиции по конкретному треку.

---

## 5. Бакеты MinIO (S3) и ключи Redis

### 5.1. Бакеты MinIO

| Бакет | Режим доступа | Содержимое и жизненный цикл |
| :--- | :--- | :--- |
| `public` | Публичный read-only, запись по Presigned PUT | Иммутабельные ключи с UUID: аватары (`avatars/users/{userId}/{uuid}.ext`, `avatars/artists/{artistId}/{uuid}.ext`) и обложки (`covers/albums/{albumId}/{uuid}.ext`, `covers/playlists/{playlistId}/{uuid}.ext`). Ссылка сохраняется в БД только после `PATCH` с проверкой префикса и `HeadObject`. |
| `raw` | Приватный, запись по Presigned PUT | Исходные аудиофайлы (`{trackId}.audio`). Доступен на чтение только `Processing Service`. Старые исходники очищаются по MinIO Lifecycle Policy (через 14 дней), сохраняя возможность ручного `retry`. |
| `hls` | Приватный | Готовые HLS-плейлисты (`master.m3u8`, профильные `.m3u8`) и аудиосегменты (`.ts`) по версионированному пути `tracks/{trackId}/{jobId}/*`. Доступен на чтение только сервисному аккаунту `xcaddy` (подпись AWS SigV4 после проверки куки `stream_token`). |

### 5.2. Ключи Redis

| Паттерн ключа | Сервис | Назначение и TTL |
| :--- | :--- | :--- |
| `blocked:user:{userId}` | User -> Gateway | Мгновенный отзыв доступа при блокировке пользователя (TTL равен сроку жизни Access JWT) |
| `ratelimit:{scope}:{key}` | Gateway | Счётчики Rate Limiting по IP или `userId` |
| `refresh:grace:{tokenHash}` | User | Grace period при конкурентном обновлении пары токенов |
| `track:avail:{trackId}` | Streaming | Кэш доступности, `hls_prefix` и длительности трека (обновляется и инвалидируется по топику `catalog.track.availability`) |
| `play_session:{sessionId}` | Streaming | Redis Hash активной сессии (`userId`, `trackId`, `durationSec`, `startedAt`; TTL около 2 ч). Поле `counted` при создании **не записывается** и выставляется атомарно через `HSETNX play_session:{sessionId} counted 1` при достижении порога прослушивания. |
| `catalog:cache:{entity}:{id}` | Catalog | Опциональный кэш горячих метаданных публичного каталога (этап оптимизации `Should Have`) |

---

## 6. ER-диаграммы по базам данных

### 6.1. `user_db` (BIGINT)

```mermaid
---
config:
  layout: elk
---
erDiagram
    direction LR
    USERS ||--o{ USER_ROLES : "has"
    ROLES ||--o{ USER_ROLES : "assigned"
    USERS ||--o{ TOKENS : "owns sessions"
```

### 6.2. `catalog_db` (UUIDv7)

```mermaid
---
config:
  layout: elk
---
erDiagram
    direction LR
    ARTISTS ||--o{ ARTIST_MANAGERS : "managed by"
    ARTISTS ||--o{ ALBUMS : "owns (primary_artist_id)"
    ARTISTS ||--o{ ALBUM_ARTISTS : "credited on"
    ALBUMS ||--|{ ALBUM_ARTISTS : "credits"
    ALBUMS ||--o{ TRACKS : "contains"
    ARTISTS ||--o{ TRACK_ARTISTS : "performs"
    TRACKS ||--|{ TRACK_ARTISTS : "performed by"
    GENRES ||--o{ TRACK_GENRES : "classifies"
    TRACKS ||--o{ TRACK_GENRES : "tagged with"
    PLAYLISTS ||--o{ PLAYLIST_TRACKS : "contains"
    TRACKS ||--o{ PLAYLIST_TRACKS : "included in"
    TRACKS ||--o{ USER_TRACK_REACTIONS : "receives"
    TRACKS ||--o{ USER_TRACK_SCORES : "scored in"
    TRACKS ||--o{ TRACK_SIMILARITIES : "similar to"
```

### 6.3. `processing_db` и `streaming_db` (логические связи)

```mermaid
---
config:
  layout: elk
---
erDiagram
    direction LR
    "TRACKS (catalog_db)" ||--o{ PROCESSING_JOBS : "processed by"
    "USERS (user_db)" ||--o{ PLAYBACK_HISTORY : "listens"
    "TRACKS (catalog_db)" ||--o{ PLAYBACK_HISTORY : "played in"
```
