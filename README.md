# MoonWave

Серверная часть микросервисной платформы потокового аудиостриминга с адаптивной доставкой HLS.

![Java](https://img.shields.io/badge/Java-25-ED8B00?style=flat&logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-6DB33F?style=flat&logo=spring&logoColor=white)
![Go](https://img.shields.io/badge/Go-1.26-00ADD8?style=flat&logo=go&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-17-336791?style=flat&logo=postgresql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-DC382D?style=flat&logo=redis&logoColor=white)
![Kafka](https://img.shields.io/badge/Apache_Kafka-KRaft-231F20?style=flat&logo=apachekafka&logoColor=white)
![MinIO](https://img.shields.io/badge/MinIO-S3-C72E49?style=flat&logo=minio&logoColor=white)
![Caddy](https://img.shields.io/badge/Caddy-xcaddy-1F88C0?style=flat&logo=caddy&logoColor=white)

## О проекте

**MoonWave** построен на разделении **Control Plane** (авторизация, метаданные каталога, права доступа, аналитика прослушиваний) и **Data Plane** (прямая загрузка медиафайлов в S3 и раздача HLS-сегментов через edge-прокси в обход бизнес-сервисов).

Ключевые инженерные задачи проекта:
- защита аудиопотока от несанкционированного скачивания без проксирования трафика через микросервисы (кастомный Go-плагин `xcaddy` и короткоживущая кука `stream_token` со скользящим окном для бесшовной предзагрузки следующего трека);
- изоляция тяжёлой фоновой обработки аудио (`ffprobe` + транскодирование FFmpeg в многопрофильный HLS) от чтения каталога и стриминга через событийный контур Kafka;
- полиглотная микросервисная архитектура: доменная логика и RBAC на **Java 25 / Spring Boot**, сетевой периметр, стриминг и медиа-воркеры на **Go 1.26**;
- экспериментальное сравнение производительности прямой edge-доставки HLS (`xcaddy` + MinIO) против проксирования сегментов через сервис стриминга под нагрузкой (`k6` + Prometheus + Grafana).

---

## Состав системы

| Компонент | Технологии | Назначение |
| :--- | :--- | :--- |
| **Edge Proxy** | Caddy (`xcaddy` + Go-плагин) | Входной периметр, проверка `stream_token` и подпись AWS SigV4 для раздачи приватного HLS, маршрутизация API и S3 Presigned PUT |
| **API Gateway** | Go 1.26 (`chi`) | Проверка Access JWT (RS256/JWKS), Redis Rate Limiting, мгновенная блокировка сессий, Circuit Breaker |
| **User Service** | Java 25, Spring Boot, Liquibase | Учётные записи, ротация refresh-токенов (`family_id` + grace period), сессии, профиль, роли `ROLE_USER` / `ROLE_ADMIN` |
| **Catalog Service** | Java 25, Spring Boot, Liquibase | Исполнители, менеджеры (`OWNER` / `MANAGER`), альбомы и совместные релизы, треки, поиск (PostgreSQL GIN), плейлисты, рекомендации, модерация |
| **Processing Service** | Go 1.26, FFmpeg | Идемпотентная валидация исходников из бакета `raw`, транскодирование в HLS (бакет `hls`), admin API для перезапуска сбойных задач |
| **Streaming Service** | Go 1.26 | Авторизация старта воспроизведения (без обращения к S3), кэш доступности треков в Redis (fallback по gRPC), выпуск `stream_token` и `manifestUrl`, учёт и история прослушиваний |

Хранение данных разделено по принципу **Database per Service** (4 изолированные БД в PostgreSQL 17), объектное хранилище MinIO сегментировано на бакеты `public` (обложки и аватары), `raw` (исходники аудио) и `hls` (приватные HLS-плейлисты и чанки).

---

## Документация

| Документ | Содержание |
| :--- | :--- |
| **[Требования (MoSCoW)](docs/MOSCOW.md)** | Функциональные и нефункциональные требования, границы проекта |
| **[Архитектура](docs/ARCHITECTURE.md)** | Схема компонентов, архитектурные решения, sequence-диаграммы загрузки и HLS-стриминга |
| **[Базы данных и хранилища](docs/DATABASE.md)** | Схемы таблиц PostgreSQL, структура бакетов MinIO, ключи Redis и ER-диаграммы |
| **[Контракты и события](docs/CONTRACTS.md)** | Таблица маршрутизации, структура JWT, внутренние заголовки, формат ошибок, схемы gRPC и Kafka |
| **[Roadmap](docs/ROADMAP.md)** | Поэтапный план разработки от инфраструктуры и MVP до нагрузочного исследования в Kubernetes |

## License

[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue?style=flat)](LICENSE)

Licensed under the [GNU AGPLv3](LICENSE). Copyright (C) 2026 Ziragon.
