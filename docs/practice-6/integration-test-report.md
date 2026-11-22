## 1. Граница уровней и сравнение с H2

### Что осталось в unit-тестах

Unit-уровень проверяет бизнес-решения без инфраструктуры: статусы и срок действия карты,
недостаточный баланс, выбор причины отказа, обработку ошибок HTTP-клиентов, маршрутизацию по BIN,
действия Switch при неудачной публикации, изменение модели карты при резервировании.
Например, в [AuthServiceImplTest](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java)
`upsertLimitUsage` подменён Mockito и возвращает заранее заданные `1` или `0`.
Это проверяет реакцию `AuthServiceImpl` на результат, но не корректность SQL и commit.

### Что проверяется на интеграционном уровне

- [CardRepositoryIT](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java)
  вызывает настоящий persistence-адаптер, MapStruct-маппер, JPA и PostgreSQL после Flyway V5.1–V5.8.
- [LimitUsageRepositoryIT](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java)
  выполняет настоящий `upsertLimitUsage`: `gen_random_uuid()`, `DATE_TRUNC` и
  `INSERT ... ON CONFLICT ... DO UPDATE ... WHERE` исполняются PostgreSQL.
  Проверяются число изменённых строк, накопленные суммы, отсутствие дубликата и неизменность записи при отказе.
- [PoisonMessageIT](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/PoisonMessageIT.java)
  проверяет настоящий AMQP-протокол, отбраковку сообщения, DLX/DLQ, listener и сохранение в PostgreSQL.
  Ограничение исходной конфигурации конвертера описано в разделе 4.
- [AuthorizationChainIT](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/integration/AuthorizationChainIT.java)
  проверяет один успешный проход через настоящие Switch, Authorization, Card Management и Transaction Logger.
  Кроме HTTP-ответа проверяются внутренние данные трёх сервисов и состояние очередей.

Таким образом, пример из задания реализован буквально по смыслу: мок `upsertLimitUsage` остаётся в unit-тесте,
а работоспособность самого нативного запроса проверяет отдельный интеграционный тест с реальной СУБД.

### Почему H2 это не поймал бы

Локальное сравнение с H2 2.3.232 выполнено во временной программе с настоящим адаптером карт.
Без Flyway, со схемой Hibernate (`ddl-auto=create-drop`), round-trip прошёл,
а дубликат активного PAN вызвал `PanCollisionException`. Создание новой карты с PAN удалённой
тоже было отклонено: Hibernate берёт из `CardEntity` уникальность PAN для всей таблицы.
В PostgreSQL индекс V5.8 исключает строки `DELETED`, поэтому разрешает такое переиспользование.
При применении исходных миграций к H2 версии V5.1–V5.7 прошли, а V5.8 завершилась ошибкой
`42000` на `WHERE` в `CREATE UNIQUE INDEX`. Значит, успешные round-trip и проверка дубликата
на H2 ещё не подтверждают соответствие рабочей схеме.

## 2. Persistence-checklist

| Проверка | Где и что проверяется |
|---|---|
| Round-trip | `CardRepositoryIT.shouldCommitAndReadEveryCardFieldAfterAllMigrations`: UUID, PAN/BIN, имя, `YearMonth`, статус, валюта, оба лимита, баланс, issuerId, createdAt сравниваются после commit и повторного чтения. Денежные значения сравниваются по числовому значению |
| Дубликат активного PAN | `shouldRejectDuplicateActivePanWithoutChangingCommittedCard`: второй UUID с тем же PAN вызывает `PanCollisionException`; после rollback неудачной вставки остаётся ровно первая карта |
| Частичный уникальный индекс | `shouldReuseDeletedPanBecauseUniqueIndexIsPartial`: две физические строки с одним PAN, одна `DELETED`, другая `ACTIVE`; ORM возвращает новую активную карту. Удалённая строка дополнительно проверяется нативным SQL |
| Миграции на чистой БД | Свежий PostgreSQL-контейнер без volume; Card Management использует `ddl-auto=validate`. Дополнительно проверяется список успешных SQL-миграций Flyway: ровно V5.1–V5.8. Ошибка миграции не позволит поднять контекст |
| Первый upsert | `LimitUsageRepositoryIT.shouldInsertFirstUsageAndReturnOne`: возвращается `1`, появляется одна запись с обеими суммами `125` |
| Повторный upsert | `shouldIncrementBothAmountsWithoutCreatingDuplicate`: `125 + 75 = 200` для дневной и месячной суммы, число строк остаётся `1`, UUID не меняется |
| Дневная граница | `shouldAcceptExactDailyLimitAndRejectOverflowWithoutChangingRow`: сумма ровно `1000` разрешена, следующая единица даёт `0`; вся запись, включая UUID и timestamp, остаётся прежней |
| Месячная граница | `shouldCarryMonthlyUsageToNextDayAndRejectMonthlyOverflow`: предыдущий день `900`, новый день `100`, месячный итог `1000`; следующая единица отклоняется, дневная сумма остаётся `100` |
| Отказ при первой вставке | `shouldNotInsertFirstUsageAboveEitherLimit`: два параметризованных запуска — превышение дневного и месячного лимитов; возвращается `0`, таблица остаётся пустой |
| Транзакционность | Arrange, Act и Assert разделены. Данные читаются после настоящего commit; неудачная вставка проверяется из новой транзакции. Автоматическая транзакция `@DataJpaTest` отключена через `Propagation.NOT_SUPPORTED` |
| Следы транзакции | `AuthorizationChainIT`: `daily_amount=1000`, `monthly_amount=1000`, резерв `RESERVED` на `1000`, баланс `50000 → 49000`, запись Logger с теми же PAN/STAN/RRN и суммой `1000`, комиссия WireMock `25` |
| Брокер и дальнейшая работа consumer | `PoisonMessageIT`: poison попадает в DLQ; следующая валидная транзакция появляется в БД, основной и dead-letter потоки остаются свободными, health возвращает HTTP 200 |

**Схема Authorization:** таблицу `limit_usage`, её колонки, индексы и уникальность `(pan, usage_date)`
создаёт Hibernate с `spring.jpa.hibernate.ddl-auto=update`, как в приложении.
Flyway Authorization управляет только sequence `rrn_seq`, используя собственную таблицу истории
`authorization_schema_history`. Здесь проверяется совместимость entity и нативного запроса
с PostgreSQL

## 3. Стратегия изоляции

**Жизненный цикл контейнеров.** Каждый тестовый класс использует собственные `static @Container`:
они запускаются один раз перед методами класса и останавливаются Testcontainers после его завершения.
Это сокращает время запуска и разделяет состояние между классами.

**Очистка данных.** В `@BeforeEach` таблицы тестируемого сервиса очищаются через
`TRUNCATE ... RESTART IDENTITY CASCADE`, очереди RabbitMQ — через purge.
В сквозном тесте также сбрасываются настройки и журнал запросов WireMock.
Очистка перед тестом обеспечивает исходное состояние даже после падения предыдущего.
История Flyway и исходные справочные данные сохраняются.

**Уникальные ключи.** Репозиторные и poison-тесты создают новый PAN со случайным суффиксом и новые UUID;
в сквозном тесте PAN выдаёт Card Management при создании карты через API.
STAN генерируется из шести цифр, RRN в poison-тесте — из двенадцати.
Это снижает риск конфликтов по уникальным ограничениям.
В сквозной цепочке RRN выдаёт Authorization через `rrn_seq`: тест получает его из ответа
и использует для проверки резерва и лога. Sequence между методами не сбрасывается,
чтобы работающий генератор не выдавал повторные значения.

## 4. Диаграмма сквозной цепочки и границы зависимостей

```mermaid
flowchart LR
    T["AuthorizationChainIT"] -->|"POST /api/internal/route"| S["Switch · настоящий сервис"]
    S -->|"POST /api/internal/authorize"| A["Authorization · настоящий сервис"]
    A -->|"HTTP get card / reserve"| C["Card Management · настоящий сервис"]
    A -->|"GET /api/bin/400000"| B["BIN lookup · unmanaged · WireMock"]
    S -->|"POST /api/simulator/merchant/fee"| M["Merchant Acquirer · unmanaged · WireMock"]
    S -->|"smp.transactions / transaction.log"| R["RabbitMQ · managed · Testcontainers"]
    R -->|"transaction-log"| L["Transaction Logger · настоящий сервис"]
    C -->|"cards / reservations / outbox"| P["PostgreSQL · managed · Testcontainers"]
    A -->|"limit_usage / rrn_seq"| P
    L -->|"transactions"| P
    T -.->|"Assert: JDBC, AMQP, WireMock journal"| P
    T -.-> R
```

PostgreSQL и RabbitMQ — managed-зависимости: поднимаются настоящие экземпляры
`postgres:16-alpine` и `rabbitmq:3.13-management-alpine`.
Четыре сервиса запускаются из собранных Maven boot JAR в `eclipse-temurin:21-jre-alpine`.
Один инстанс PostgreSQL используется сервисами совместно; каждый сервис работает
со своими таблицами, а тест проверяет внутренние данные через JDBC.

BIN Lookup и Merchant Acquirer — unmanaged HTTP-зависимости.
Их заменяет контейнер `wiremock/wiremock:3.9.1` с двумя контрактами:
`GET /api/bin/400000 → {bin, issuerId, issuerName}` и
`POST /api/simulator/merchant/fee → {acquirerFee: 25}`.
WireMock позволяет задать ответы внешних сервисов и проверить обращения к ним.

`AuthorizationChainIT` проверяет успешный проход операции через показанную цепочку.

Тест обращается к существующему входу Switch — `POST /api/internal/route`.
Адрес `/api/internal/authorize`, указанный в задании, в этом проекте принадлежит Authorization:
его вызывает Switch при дальнейшей обработке запроса.

Для сценария тест создаёт через API Card Management активную карту с балансом 50000 копеек
и отправляет операцию на 1000 копеек с новым STAN. В ответе ожидаются `APPROVED`, код `00`,
исходный STAN и RRN из двенадцати цифр. Затем проверяются дневная и месячная суммы `1000`
по PAN и дате, резерв `RESERVED` на ту же сумму по PAN/RRN и остаток `49000` на карте.
Через Awaitility тест ждёт запись Logger с теми же PAN, STAN, RRN и суммой,
а также комиссией `25`, которую возвращает Merchant Acquirer в WireMock.
Журнал WireMock должен содержать по одному обращению за BIN и комиссией.
Вызов BIN проверяется отдельно, поскольку его недоступность допускает продолжение авторизации.
