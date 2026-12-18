# Финальная тестовая стратегия: СМП

## 1. Контекст и цель тестирования

СМП принимает платёж в Gateway, маршрутизирует его через Switch, принимает решение в Authorization, резервирует средства в Card Management и сохраняет асинхронный след в Transaction Logger и Notification Service. В [стратегии практики 2](../practice-2/test-strategy.md) приоритет получили корректность решения, баланс и лимиты. К концу семестра эти требования проверяются на четырёх уровнях. Для пяти E2E-сценариев зафиксированы ожидания по ответу, состоянию данных и асинхронному следу. Штатный поток покупок проверяется отдельным нагрузочным smoke.

На ветке `practice-8` успешно завершился отдельный прогон контрактных API-тестов. [Запуск API contract tests][api8].

## 2. Карта покрытия

| Требование / сервис | Unit | API | Интеграционные | E2E | Нагрузка |
|---|---|---|---|---|---|
| Gateway и Switch: валидация, маршрутизация и обработка сбоя downstream | [TransactionRequestValidatorTest][gateway-unit], [RouteServiceTest][switch-unit] | [AuthorizationApiTest][auth-api], [InternalRouteAuthorizeApiTest][internal-api] | [AuthorizationChainIT][chain] | [SC-001][sc1] | [Покупки через Gateway][load] |
| Authorization: одобрение, отказ `51`, лимиты и отказ `61` | [AuthServiceImplTest][auth-unit] | [AuthorizationApiTest][auth-api] | [LimitUsageRepositoryIT][limit-it], [AuthorizationChainIT][chain] | [SC-001][sc1], [SC-002][sc2], [SC-003][sc3] | [Одобрение при запасе средств и лимитов][load] |
| Card Management: создание, статусы и резервирование | [CardTest][card-unit], [LuhnValidatorTest][luhn] | [CardManagementContractApiTest][card-api] | [CardRepositoryIT][card-it], [AuthorizationChainIT][chain] | [SC-001][sc1], [SC-002][sc2], [SC-003][sc3] | [Покупки на подготовленных ACTIVE-картах][load] |
| Card Management: однократный возврат по RRN | [ReservationTest][reservation] | | | [SC-004][sc4] | |
| Transaction Logger: поиск, сохранение отказов, повторная доставка и DLQ | [LoggerClientTest][logger-unit] | [LoggerApiTest][logger-api] | [AuthorizationChainIT][chain], [PoisonMessageIT][poison-it] | [SC-001][sc1], [SC-002][sc2], [SC-003][sc3], [SC-005][sc5] | [Доставка журнала и глубина очередей][load] |
| Notification Service: события резерва и возврата из outbox | | [NotificationApiTest][notification-api] | | [SC-001][sc1], [SC-004][sc4] | |
| Bin Lookup: поиск эмитента по BIN | [BinIssuerServiceImplTest][bin-unit] | [BinLookupApiTest][bin-api] | | [BinLookupE2eTest][bin-e2e] | |
| Симуляторы и Web Dashboard: запуск сценариев, сводка и недавние операции | | [SimulatorAndDashboardApiTest][simulator-api], [WebSocketContractTest][ws-api] | | | [Непрерывный режим Terminal Simulator][load] |

## 3. Карта рисков

| ID | Событие и последствие | Вероятность | Влияние | Обоснование | Чем закрыт |
|---|---|---|---|---|---|
| R-1 | Отказ `51` всё равно создаёт резерв, средства недоступны клиенту | Средняя | Критическое | Отказ и резерв проходят через разные сервисы, расхождение воспроизведено на учебной сборке. | [SC-002][sc2], [BR-001][br1] |
| R-2 | Отказ `61` расходует лимит, следующая допустимая покупка отклоняется | Средняя | Высокое | Решение и запись счётчиков выполняются разными операциями, их рассогласование воспроизведено в BR-002. | [SC-003][sc3], [BR-002][br2] |
| R-3 | Повтор rollback после сетевого сбоя возвращает средства дважды | Средняя | Критическое | Клиент может повторить запрос, когда первый возврат завершился, но ответ потерялся. | [SC-004][sc4], [BR-004][br4] для последовательного повтора |
| R-4 | При отказе `61` запись не попадает в журнал, оператор не может разобрать обращение | Средняя | Высокое | Асинхронная публикация выполняется отдельно от формирования ответа и пропуск уже воспроизведён. | [SC-003][sc3], [BR-003][br3] |
| R-5 | Невалидное сообщение задерживает обработку последующих событий и журнал отстаёт | Средняя | Высокое | Ошибка десериализации возникает до записи в БД, восстановление зависит от маршрута в DLQ. | [PoisonMessageIT][poison-it], [SC-005][sc5] |
| R-6 | Две покупки одной картой одновременно читают прежний остаток лимита и обе проходят | Средняя | Критическое | Обе операции обновляют один счётчик, а последовательные тесты не проверяют пересечение запросов на границе лимита. | Не закрыт |
| R-7 | После сбоя RabbitMQ или Logger накопившийся журнал восстанавливается с пропусками | Низкая | Высокое | Локальные проверки доставки и DLQ не моделируют перезапуск с очередью необработанных событий. | Не закрыт для восстановления после перезапуска |

## 4. Сводка дефектов

| Баг-репорт | Заголовок | Severity | Звено | Статус |
|---|---|---|---|---|
| [BR-001][br1] | Отказ `51` уменьшает баланс и создаёт резерв | Critical | Данные, асинхронный след | Воспроизведён 2/2 на `practice-7-bugs`, SC-002 прошёл 2/2 на обычной сборке |
| [BR-004][br4] | Повтор возврата по RRN зачисляет сумму второй раз | Critical | Ответ, данные, асинхронный след | Воспроизведён 2/2 на `practice-7-bugs`, SC-004 прошёл 2/2 на обычной сборке |
| [BR-002][br2] | Отказ `61` увеличивает использованные лимиты | Major | Данные | Воспроизведён 2/2 на `practice-7-bugs`, SC-003 прошёл 2/2 на обычной сборке |
| [BR-003][br3] | Отказ `61` отсутствует в журнале транзакций | Major | Асинхронный след | Воспроизведён 2/2 на `practice-7-bugs`, SC-003 прошёл 2/2 на обычной сборке |

В звене ответа обнаружен один дефект, в данных три, в асинхронном следе три. Один дефект может относиться к нескольким звеньям. BR-001 и BR-002 дают ожидаемые коды отказов, поэтому проверки HTTP и бизнес-кода пропустили бы изменения баланса и лимитов. BR-003 требует отдельного поиска записи в журнале.

## 5. Метрики

**Allure.** В успешном запуске Java-матрицы опубликованы отчёты по модулям. Всего прошли 130 unit-тестов: Gateway — 32, Switch — 47, Authorization — 20, Card Management — 31. В истории каждого из этих отчётов сохранён один запуск. [Запуск CI Pipeline][ci8], [Gateway][allure-gateway], [Switch][allure-switch], [Authorization][allure-authorization], [Card Management][allure-card].

![Allure Gateway из GitHub Actions, 32 успешных unit-теста](img/allure-gateway-ci.png)

Trend опубликованного отчёта E2E показывает запуски № 1 и № 2, по пять успешных сценариев в каждом. Внутри каждого запуска сценарии прошли в прямом и обратном порядке. [Первый прогон E2E][e2e-first], [второй прогон E2E][e2e-second], [артефакт Allure с историей][allure-e2e]. [Скриншот отдельной локальной проверки Trend для Switch](img/allure-trend-local.png).

![Allure E2E из GitHub Actions с двумя запусками в Trend](img/allure-e2e-trend-ci.png)

**Тренд покрытия ветвей.** Из `jacoco.xml` каждого артефакта взят счётчик `BRANCH` на уровне отчёта. В скобках указано число покрытых ветвей и их общее число.

| Запуск CI | Gateway | Switch | Authorization | Card Management |
|---|---:|---:|---:|---:|
| [№ 43302199871 · 12.11][ci5] | 32,53% (54/166) | 75,00% (54/72) | 16,67% (18/108) | 20,09% (44/219) |
| [№ 45059640364 · 22.11][ci6] | 32,53% (54/166) | 75,00% (54/72) | 16,67% (18/108) | 20,09% (44/219) |
| [№ 47197530174 · 03.12][ci7] | 32,53% (54/166) | 75,00% (54/72) | 16,67% (18/108) | 20,09% (44/219) |
| [№ 50160460190 · 18.12 мск][ci8] | 32,53% (54/166) | 75,00% (54/72) | 16,67% (18/108) | 20,09% (44/219) |

За четыре CI-прогона покрытие unit-ветвей стабильно. В Switch у `AuthorizationClient` пройдены 2 из 18 ветвей, у `CircuitBreakerFilter` Gateway не пройдены все 14, у `CardManagementClientImpl` в Authorization все 36, у `CardServiceImpl` все 32. Приоритет имеют ветви с бизнес-последствиями, например обработка таймаута и отказа при резервировании. По закону Гудхарта рост процента сам по себе не доказывает качества проверок. Поздние интеграционные и E2E-проверки добавили свидетельства о состоянии БД и брокере, хотя эти unit-отчёты их не отражают.

В строке `Total` отчёта Gateway указано `112 of 166` в столбце `Missed Branches`. Значит, покрыты 54 из 166 ветвей. В HTML показаны целые 32%, в таблице приведено 32,53% по счётчикам XML. [Артефакт JaCoCo Gateway][jacoco-gateway].

![JaCoCo Gateway из GitHub Actions, 112 из 166 ветвей пропущено](img/jacoco-gateway-ci.png)

**Нагрузочный smoke.** При заданных 5 RPS через Gateway прошли 1 523 покупки за 305 секунд после отдельного разогрева. p95 клиента и Gateway составил 37,0 мс, доля ошибок 0%, фактический поток 4,993 RPS. В Logger найдены все записи, Ready и Unacked оставались нулевыми в замерах. Признаков деградации при этом профиле не обнаружено. [Профиль, результаты и интерпретация][load].

## 6. Что осталось непроверенным

| Пробел | Почему | Остаточный риск |
|---|---|---|
| Параллельные покупки на границе дневного лимита по одному PAN | Пограничные API-сценарии последовательно расходуют лимит, а smoke использует случайные карты с запасом. | R-6. Возможны потерянное обновление и превышение лимита. |
| Одновременный повтор rollback с одним RRN | SC-004 повторяет запрос после ответа на первый. | R-3. Два конкурирующих запроса могут оба пройти проверку на существующий возврат. |
| Восстановление Logger и RabbitMQ после остановки с backlog | Проверена обработка невалидного события, штатный smoke идёт при работающих компонентах. | R-7. После восстановления возможны потеря записи и дубли. |
| Длительная работа, пики и предел пропускной способности | Практика проверяет короткое окно штатной нагрузки на локальном стенде. | Утечки ресурсов и рост задержки на продолжительной или пиковой нагрузке остаются неизвестными. |

## 7. Рекомендации

1. **R-6.** Запустить две синхронизированные покупки по одной карте, когда остатка дневного лимита хватает только на одну. Сверить коды, баланс, резерв и `limit_usage`, чтобы обнаружить потерянное обновление.
2. **R-3.** Дополнить SC-004 двумя конкурентными запросами по одному RRN. Проверить один успешный возврат, одну запись и одно событие, чтобы обнаружить двойное зачисление при гонке.
3. **R-7.** В интеграционном тесте приостановить Logger, отправить известный набор STAN и возобновить потребление. Сверка STAN, дублей и опустевшей очереди покажет, восстановился ли журнал целиком.
4. **Ветки ошибок резервирования.** Проверить в `CardManagementClientImpl` таймаут и бизнес-отказ клиента с утверждениями по разным результатам авторизации и неизменности баланса. Это даст адресный сигнал о регрессиях вместо общего роста JaCoCo.

[gateway-unit]: ../../services/gateway/src/test/java/com/processing/gateway/validation/TransactionRequestValidatorTest.java
[switch-unit]: ../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java
[auth-unit]: ../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java
[card-unit]: ../../services/card-management/src/test/java/com/processing/cardmanagement/models/CardTest.java
[luhn]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/LuhnValidatorTest.java
[reservation]: ../../services/card-management/src/test/java/com/processing/cardmanagement/models/ReservationTest.java
[bin-unit]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/BinIssuerServiceImplTest.java
[logger-unit]: ../../services/switch/src/test/java/com/processing/service/LoggerClientTest.java
[auth-api]: ../../services/api-tests/src/test/java/com/processing/api/AuthorizationApiTest.java
[card-api]: ../../services/api-tests/src/test/java/com/processing/api/CardManagementContractApiTest.java
[internal-api]: ../../services/api-tests/src/test/java/com/processing/api/InternalRouteAuthorizeApiTest.java
[logger-api]: ../../services/api-tests/src/test/java/com/processing/api/LoggerApiTest.java
[bin-api]: ../../services/api-tests/src/test/java/com/processing/api/BinLookupApiTest.java
[notification-api]: ../../services/api-tests/src/test/java/com/processing/api/NotificationApiTest.java
[simulator-api]: ../../services/api-tests/src/test/java/com/processing/api/SimulatorAndDashboardApiTest.java
[ws-api]: ../../services/api-tests/src/test/java/com/processing/api/WebSocketContractTest.java
[chain]: ../../services/transaction-logger/src/test/java/com/processing/transactionlogger/integration/AuthorizationChainIT.java
[poison-it]: ../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/PoisonMessageIT.java
[limit-it]: ../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java
[card-it]: ../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java
[bin-e2e]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BinLookupE2eTest.java
[sc1]: ../practice-7/e2e-report.md#sc-001-покупка-approved
[sc2]: ../practice-7/e2e-report.md#sc-002-отказ-51--недостаточно-средств
[sc3]: ../practice-7/e2e-report.md#sc-003-отказ-61--превышен-дневной-лимит
[sc4]: ../practice-7/e2e-report.md#sc-004-возврат-и-повторный-возврат-по-тому-же-rrn
[sc5]: ../practice-7/e2e-report.md#sc-005-повреждённое-сообщение-в-dlq
[br1]: ../practice-7/e2e-report.md#br-001-отказ-51-уменьшает-баланс-и-создаёт-резерв
[br2]: ../practice-7/e2e-report.md#br-002-отказ-61-увеличивает-использованные-лимиты
[br3]: ../practice-7/e2e-report.md#br-003-отказ-61-отсутствует-в-журнале-транзакций
[br4]: ../practice-7/e2e-report.md#br-004-повтор-возврата-по-тому-же-rrn-зачисляет-сумму-второй-раз
[load]: load-report.md
[ci5]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/43302199871
[ci6]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/45059640364
[ci7]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/47197530174
[ci8]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50160460190
[api8]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50158620876
[allure-gateway]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50160460190/artifacts/17165432536
[allure-switch]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50160460190/artifacts/17165771820
[allure-authorization]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50160460190/artifacts/17163419566
[allure-card]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50160460190/artifacts/17166221099
[jacoco-gateway]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50160460190/artifacts/17165527530
[e2e-first]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50158621111
[e2e-second]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50160460227
[allure-e2e]: https://github.com/LektonSoftwareTestingCourse/PracticMariaGerilovich/actions/runs/50160460227/artifacts/17163614696
