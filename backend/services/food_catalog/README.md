# Food Catalog

[Инварианты, ошибки и решения](../../../docs/architecture/food-catalog.md) · [OpenAPI](../../../contracts/openapi/public/food_catalog.yaml)

Карточка по строковому коду через Product API v3.6. Владельца определяет только
подписанный JWT. До и после чтения проверяется блокировка аккаунта.
Данные OFF в PostgreSQL не пишутся. Redis выделен каталогу. Ключи карточек
имеют префикс off:v1:card и TTL 3600 секунд.

Локально запустить make food-catalog-up. Gateway слушает только 127.0.0.1:8087.
Без контакта исходящие запросы закрыты. Для разрешённого испытания нужен
COOKIE_OFF_CONTACT и явное начальное provisioning бюджета после проверки
исходящего адреса, простоя не менее 60 секунд и истечения прежних cooldown.
Установить SET off:{local}:initialized v1 NX на выделенном Redis с AOF always
и noeviction. При потере состояния закрыть доступ до сверки. Не инициализировать
автоматически при рестарте. Production требует выделенных TLS endpoints,
секретов и отдельных ACL. Runtime не управляет JetStream. Для COOKIE_OFF_JOURNAL
требуется COOKIE_OFF_EXCLUSIVE_IP=true, одна VM и общий каталог с budget.lock
и файлами product и search. Первая строка нового журнала после безопасного окна
«v1 0 0 0 false». Смена режима во время сбоя запрещена.

Применить Flyway с COOKIE_CATALOG_MODE=migrate, затем ops/runtime-grants.sql
в транзакции владельца. Роли food_catalog_runtime и food_catalog_maintenance
создаются отдельно. Для обслуживания удалять записи inbox_events и
message_quarantine старше 30 дней под maintenance. Откат закрывает маршрут,
оставляет БД и durable. До восстановления подтвердить непрерывность истории
JetStream и применить backlog. При подозрении на разрыв нужна сверка.

Поиск POST Search-a-licious. До 100 кандидатов за один запрос. Снимок
rank1 живёт 600 секунд, 20 позиций на страницу. Курсор HMAC связан с запросом.
При потере кэша первая страница без продолжения возможна лишь при независимом
бюджете одной VM. Карточка и продолжение закрываются. Ограничения на группу
NAT за скользящие 60 секунд составляют 6 поисков и 12 карточек, одновременно
до двух обращений к каждому источнику. [Методика](quality/method.md).

В production задать cookie.catalog.durable-created-at точным временем создания проверенного durable (UTC). Другой экземпляр durable закрывает readiness. После простоя за retention сверка обязательна.
