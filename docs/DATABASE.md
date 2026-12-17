# MoonWave - схема баз данных и хранилищ

Хранение данных организовано по принципу **Database per Service**: сервисы используют единый инстанс PostgreSQL 17 с разделением на 4 изолированные логические базы данных (`user_db`, `catalog_db`, `processing_db`, `streaming_db`). Межсервисные связи являются логическими (по ID) без физических `FOREIGN KEY` между базами.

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
| `avatar_url` | `VARCHAR(512)` | `NULL` | Ссылка на аватар в MinIO (бакет `public`) |
| `blocked_until` | `TIMESTAMP` | `NULL` | Дата окончания блокировки (`NULL` - активен) |
| `deleted_at` | `TIMESTAMP` | `NULL` | Отметка мягкого удаления аккаунта |
| `version` | `BIGINT` | `NOT NULL DEFAULT 0` | Версия записи для оптимистичной блокировки |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата регистрации |
| `updated_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата обновления |

### `roles` и `user_roles`

* `roles`: `id` (`SERIAL PK`), `name` (`VARCHAR(32) UNIQUE NOT NULL` - значения `ROLE_USER`, `ROLE_ADMIN`).
* `user_roles`: составной `PK (user_id, role_id)` с `FK` на `users.id` и `roles.id`.

### `tokens`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `BIGSERIAL` | `PK` | ID записи |
| `user_id` | `BIGINT` | `FK -> users.id`, `NOT NULL` | Владелец сессии |
| `family_id` | `UUID` | `NOT NULL`, `INDEX` | Идентификатор цепочки ротации refresh-токенов |
| `token_hash` | `VARCHAR(64)` | `UNIQUE NOT NULL` | SHA-256 хэш refresh-токена |
| `ip_address` | `VARCHAR(255)` | `NULL` | IP-адрес клиента |
| `device_info` | `VARCHAR(255)` | `NULL` | User-Agent / устройство |
| `expires_at` | `TIMESTAMP` | `NOT NULL` | Срок жизни токена |
| `consumed_at` | `TIMESTAMP` | `NULL` | Время использования при ротации |
| `revoked_at` | `TIMESTAMP` | `NULL` | Время принудительного отзыва |
| `last_used_at` | `TIMESTAMP` | `NULL` | Последняя активность сессии |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата создания |

---

## 2. Catalog Service Database (`catalog_db`)

Ответственность: метаданные каталога, права менеджеров артистов, полнотекстовый поиск (GIN), личная медиатека и рекомендации.

### 2.1. Контент и управление артистами

#### `artists`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `UUID` | `PK` (UUIDv7) | Публичный ID исполнителя |
| `name` | `VARCHAR(120)` | `NOT NULL`, `INDEX` | Сценическое имя |
| `slug` | `VARCHAR(140)` | `UNIQUE NOT NULL` | ЧПУ-идентификатор |
| `bio` | `TEXT` | `NULL` | Описание исполнителя |
| `avatar_url` | `VARCHAR(512)` | `NULL` | Ссылка на аватар в MinIO (бакет `public`) |
| `publication_status` | `VARCHAR(20)` | `NOT NULL DEFAULT 'DRAFT'` | `DRAFT`, `PUBLISHED`, `UNPUBLISHED`, `BLOCKED` |
| `is_verified` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | Признак верификации карточки администратором |
| `search_vector` | `TSVECTOR` | `GIN INDEX` | Вектор для полнотекстового поиска по исполнителям |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата создания |
| `updated_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата обновления |

#### `artist_managers`

Связывает пользователей с карточками исполнителей для проверки прав на управление контентом.

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `artist_id` | `UUID` | `FK -> artists.id` | Исполнитель |
| `user_id` | `BIGINT` | `NOT NULL`, `INDEX` | Логическая ссылка на `user_db.users.id` |
| `access_role` | `VARCHAR(20)` | `NOT NULL` | `OWNER` (управляет контентом и со-менеджерами) или `MANAGER` (управляет контентом) |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата назначения |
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
| `cover_url` | `VARCHAR(512)` | `NULL` | Ссылка на обложку в MinIO (бакет `public`) |
| `publication_status` | `VARCHAR(20)` | `NOT NULL DEFAULT 'DRAFT'` | `DRAFT`, `PUBLISHED`, `UNPUBLISHED`, `BLOCKED` |
| `search_vector` | `TSVECTOR` | `GIN INDEX` | Вектор для полнотекстового поиска по альбомам |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата создания |
| `updated_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата обновления |

#### `tracks`

Доступные битрейты HLS не дублируются в БД: единственным источником правды по профилям качества выступает `master.m3u8` в бакете `hls`.

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `UUID` | `PK` (UUIDv7) | ID трека |
| `album_id` | `UUID` | `FK -> albums.id`, `NOT NULL`, `INDEX` | Привязка к альбому |
| `title` | `VARCHAR(150)` | `NOT NULL` | Название трека |
| `disc_number` | `INT` | `NOT NULL DEFAULT 1` | Номер диска |
| `track_number` | `INT` | `NOT NULL` | Порядковый номер в альбоме |
| `duration_sec` | `INT` | `NULL` | Длительность в секундах (заполняется после `ffprobe`) |
| `explicit` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | Признак explicit content |
| `hls_prefix` | `VARCHAR(255)` | `NULL` | Префикс HLS-файлов в бакете `hls` (`tracks/{id}/`) |
| `processing_status` | `VARCHAR(20)` | `NOT NULL DEFAULT 'PENDING_UPLOAD'` | `PENDING_UPLOAD`, `PROCESSING`, `READY`, `FAILED` |
| `publication_status` | `VARCHAR(20)` | `NOT NULL DEFAULT 'DRAFT'` | `DRAFT`, `PUBLISHED`, `UNPUBLISHED`, `BLOCKED` |
| `play_count` | `BIGINT` | `NOT NULL DEFAULT 0` | Счётчик подтверждённых прослушиваний |
| `search_vector` | `TSVECTOR` | `GIN INDEX` | Вектор для полнотекстового поиска по трекам |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата создания |
| `updated_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата обновления |

#### Связующие таблицы каталога

* `album_artists`: `PK (album_id, artist_id)` с `FK` на `albums.id` и `artists.id`, `display_order` (`INT NOT NULL DEFAULT 0`). Определяет всех исполнителей альбома (включая основного и соавторов) для отображения кредитов и дискографии на страницах артистов, не предоставляя соавторам прав на редактирование релиза.
* `track_artists`: `PK (track_id, artist_id)` с `FK` на `tracks.id` и `artists.id`, `artist_type` (`MAIN`, `FEATURED`, `REMIXER`), `display_order` (`INT NOT NULL DEFAULT 0`).
* `genres`: `id` (`SERIAL PK`), `name` (`VARCHAR(50) UNIQUE NOT NULL`), `slug` (`VARCHAR(60) UNIQUE NOT NULL`). Редактируется только `ROLE_ADMIN`.
* `track_genres`: `PK (track_id, genre_id)` с `FK` на `tracks.id` и `genres.id`. Привязка выполняется менеджерами основного исполнителя альбома.

---

### 2.2. Личная медиатека

#### `user_track_reactions`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `user_id` | `BIGINT` | `NOT NULL` | Логическая ссылка на `user_db.users.id` |
| `track_id` | `UUID` | `FK -> tracks.id` | Трек |
| `reaction` | `VARCHAR(16)` | `NOT NULL` | `LIKE` или `DISLIKE` |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата реакции |
| **PK** | `(user_id, track_id)` | | Гарантирует идемпотентность реакций |

#### `playlists`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `UUID` | `PK` (UUIDv7) | ID плейлиста |
| `owner_user_id` | `BIGINT` | `NOT NULL`, `INDEX` | Владелец плейлиста (`user_db.users.id`) |
| `title` | `VARCHAR(150)` | `NOT NULL` | Название плейлиста |
| `description` | `TEXT` | `NULL` | Описание плейлиста |
| `cover_url` | `VARCHAR(512)` | `NULL` | Ссылка на обложку в MinIO (бакет `public`) |
| `visibility` | `VARCHAR(20)` | `NOT NULL DEFAULT 'PRIVATE'` | `PRIVATE`, `PUBLIC`, `BY_LINK` |
| `version` | `BIGINT` | `NOT NULL DEFAULT 0` | Версия для оптимистичной блокировки |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата создания |
| `updated_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата обновления |

#### `playlist_tracks`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `playlist_id` | `UUID` | `FK -> playlists.id` | ID плейлиста |
| `track_id` | `UUID` | `FK -> tracks.id` | ID трека |
| `position` | `INT` | `NOT NULL` | Порядковый номер трека в плейлисте |
| `added_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата добавления |
| **PK** | `(playlist_id, track_id)` | | Составной первичный ключ |

---

### 2.3. Рекомендации

#### `user_track_scores`

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `user_id` | `BIGINT` | `NOT NULL` | ID пользователя (`user_db.users.id`) |
| `track_id` | `UUID` | `FK -> tracks.id` | ID трека |
| `explicit_score` | `REAL` | `NOT NULL DEFAULT 0` | Явные сигналы (лайк, дизлайк, добавление в плейлист) |
| `implicit_score` | `REAL` | `NOT NULL DEFAULT 0` | Неявные сигналы (подтверждённые прослушивания, скипы; clamped) |
| `is_disliked` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | Жёсткий фильтр исключения из рекомендаций |
| `updated_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата пересчёта |
| **PK** | `(user_id, track_id)` | | Составной первичный ключ |

#### `track_similarities`

Предрасчитанная матрица item-to-item близости (косинусная близость по `user_track_scores`).

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `track_id` | `UUID` | `FK -> tracks.id` | Исходный трек |
| `similar_track_id` | `UUID` | `FK -> tracks.id` | Похожий трек |
| `score` | `REAL` | `NOT NULL` | Коэффициент близости `(0..1]` |
| `updated_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Дата расчёта |
| **PK** | `(track_id, similar_track_id)` | | Индекс по `(track_id, score DESC)` |

---

## 3. Processing Service Database (`processing_db`)

Ответственность: идемпотентность воркеров транскодирования, отслеживание сбоев и диагностика для ручного перезапуска (`retry`) через admin API.

### `processing_jobs`

Уникальность пары `(track_id, source_etag)` позволяет отличать сетевые дубликаты Kafka-сообщений `upload.completed` от повторной загрузки нового аудиофайла менеджером в тот же `track_id`. При ручном `retry` администратором перезапускается существующая `FAILED`-запись с увеличением `retry_count`.

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `UUID` | `PK` (UUIDv7) | ID задачи |
| `track_id` | `UUID` | `NOT NULL`, `INDEX` | Логическая ссылка на `catalog_db.tracks.id` |
| `source_bucket` | `VARCHAR(100)` | `NOT NULL` | Исходный бакет MinIO (`raw`) |
| `source_key` | `VARCHAR(255)` | `NOT NULL` | Ключ исходного аудиофайла (`{trackId}.audio`) |
| `source_etag` | `VARCHAR(64)` | `NOT NULL` | ETag объекта S3 для идемпотентности загрузки |
| `status` | `VARCHAR(20)` | `NOT NULL` | `PENDING`, `PROCESSING`, `COMPLETED`, `FAILED` |
| `retry_count` | `INT` | `NOT NULL DEFAULT 0` | Счётчик попыток обработки |
| `worker_pod` | `VARCHAR(100)` | `NULL` | Имя инстанса/пода воркера |
| `error_message` | `TEXT` | `NULL` | Безопасное описание причины ошибки |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Время постановки задачи |
| `updated_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Время последнего обновления |
| **UNIQUE** | `(track_id, source_etag)` | | Защита от дублирующей обработки одной версии файла |

---

## 4. Streaming Service Database (`streaming_db`)

Ответственность: сессионный журнал прослушиваний с обновлением прогресса (`UPSERT` по `play_session_id`) для истории воспроизведения и функции "Продолжить слушать".

### `playback_history`

События прогресса в рамках одной сессии обновляют `listened_sec`, `last_position_sec` и `completion_type` по `ON CONFLICT (play_session_id) DO UPDATE`.

| Колонка | Тип | Ограничения | Описание |
| :--- | :--- | :--- | :--- |
| `id` | `BIGSERIAL` | `PK` | ID записи |
| `play_session_id` | `UUID` | `UNIQUE NOT NULL` | Ключ сессии воспроизведения (выдаётся при старте стрима) |
| `user_id` | `BIGINT` | `NOT NULL`, `INDEX` | Логическая ссылка на `user_db.users.id` |
| `track_id` | `UUID` | `NOT NULL`, `INDEX` | Логическая ссылка на `catalog_db.tracks.id` |
| `listened_sec` | `INT` | `NOT NULL` | Накопленное время прослушивания в сессии (сек) |
| `last_position_sec` | `INT` | `NOT NULL DEFAULT 0` | Последняя позиция в треке (для "Продолжить слушать") |
| `completion_type` | `VARCHAR(20)` | `NOT NULL` | `PAUSED`, `CONFIRMED`, `COMPLETED`, `SKIPPED` |
| `created_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Время начала сессии |
| `updated_at` | `TIMESTAMP` | `NOT NULL DEFAULT NOW()` | Время последнего обновления позиции |

---

## 5. Бакеты MinIO (S3) и ключи Redis

### 5.1. Бакеты MinIO

| Бакет | Режим доступа | Содержимое и жизненный цикл |
| :--- | :--- | :--- |
| `public` | Публичный read-only, запись по Presigned PUT | Аватары пользователей, аватары исполнителей, обложки альбомов и плейлистов. Раздаётся через Caddy без проверки токенов. |
| `raw` | Приватный, запись по Presigned PUT | Исходные аудиофайлы (`{trackId}.audio`). Доступен на чтение только `Processing Service`. Старые исходники очищаются по MinIO Lifecycle Policy (через 14 дней), сохраняя возможность ручного `retry`. |
| `hls` | Приватный | Готовые HLS-плейлисты (`master.m3u8`, профильные `.m3u8`) и аудиосегменты (`.ts`) по пути `tracks/{trackId}/*`. Раздаётся через `xcaddy` строго при валидной куке `stream_token`. |

### 5.2. Ключи Redis

| Паттерн ключа | Сервис | Назначение и TTL |
| :--- | :--- | :--- |
| `blocked:user:{userId}` | User -> Gateway | Мгновенный отзыв доступа при блокировке пользователя (TTL равен сроку жизни Access JWT) |
| `ratelimit:{scope}:{key}` | Gateway | Счётчики Rate Limiting по IP или `userId` |
| `refresh:grace:{tokenHash}` | User | Grace period при конкурентном обновлении пары токенов |
| `track:avail:{trackId}` | Streaming | Кэш доступности, `hls_prefix` и длительности трека (инвалидируется по событиям `catalog.track.*`) |
| `play_session:{sessionId}` | Streaming | Метаданные активной сессии воспроизведения (`userId`, `trackId`, `startedAt`, булев флаг `counted` для однократного зачёта `play_count`; TTL около 2 ч) |
| `catalog:cache:{entity}:{id}` | Catalog | Опциональный кэш горячих метаданных каталога (карточки артистов, альбомов, стартовые подборки; этап оптимизации `Should Have`) |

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
