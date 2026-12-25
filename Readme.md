# Лабораторная работа по информационным системам

Настройки EclipseLink и Infinispan для текущей версии описаны в [отчёте по L2-кэшу](L2Cache.md).

## Подключение к PostgreSQL через HikariCP

В приложении добавлен пул JDBC-соединений HikariCP 6.3.3. HikariCP открывает физические соединения с PostgreSQL, выдаёт их по запросу и повторно использует после возврата. Это ограничивает число сессий приложения в PostgreSQL и позволяет избежать создания нового соединения для каждой операции.

### Как подключён пул

```text
Репозитории → JPA (EclipseLink) → Is1HikariDS → Jakarta Connectors (WildFly) → HikariCP → PostgreSQL
```

EclipseLink использует JTA datasource `java:jboss/datasources/Is1HikariDS`. Datasource публикуется адаптером `is1-hikari.rar`. При запуске адаптера создаётся один экземпляр `HikariDataSource`. Когда WildFly создаёт управляемое JDBC-соединение, адаптер получает соединение у HikariCP. При освобождении управляемого соединения WildFly оно возвращается в HikariCP. При снятии адаптера с развёртывания пул закрывается.

Адаптер поддерживает `LocalTransaction` для одной базы PostgreSQL. WildFly включает соединение в JTA-транзакцию и выполняет коммит или откат. Уровень изоляции задаётся для каждой операции существующим `TransactionRunner`, поэтому в приложении используются как `READ COMMITTED`, так и `SERIALIZABLE`.

### Параметры HikariCP

Настройки находятся в [`HikariPool.java`](src/hikariAdapter/java/itmo/is1/db/HikariPool.java).

| Параметр | Значение | Назначение |
| --- | --- | --- |
| `poolName` | `IS1-PostgreSQL` | Имя пула в журнале WildFly. |
| `driverClassName` | `org.postgresql.Driver` | JDBC-драйвер PostgreSQL. |
| `jdbcUrl`, `username`, `password` | `IS1_DB_JDBC_URL`, `IS1_DB_USER`, `IS1_DB_PASSWORD` | Параметры подключения из окружения процесса WildFly. |
| `maximumPoolSize` | `12` | Верхняя граница числа физических соединений. Размер выбран для лабораторного стенда с группами по 10 параллельных пользователей. |
| `minimumIdle` | `2` | Целевое число свободных соединений, пока в пуле есть место. Ускоряет обслуживание новых запросов после простоя. |
| `connectionTimeout` | `5 000 мс` | Время ожидания свободного соединения от HikariCP. При исчерпании пула запрос завершается ошибкой после этого интервала. |
| `validationTimeout` | `2 000 мс` | Предельное время проверки соединения через JDBC `Connection.isValid`. |
| `idleTimeout` | `300 000 мс` | Через 5 минут простоя HikariCP может убрать лишние свободные соединения сверх `minimumIdle`. |
| `maxLifetime` | `1 500 000 мс` | Через 25 минут соединение заменяется. Если оно занято, закрытие откладывается до возврата в пул. |
| `initializationFailTimeout` | `5 000 мс` | Дополнительный интервал для подтверждения первого подключения при запуске. Ошибка запуска видна при развёртывании адаптера. |
| `tcpKeepAlive` | `true` | Включает TCP keepalive в драйвере PostgreSQL. |
| `ApplicationName` | `IS1-HikariCP` | Отмечает сессии приложения в представлении `pg_stat_activity`. |

У WildFly есть собственный кэш управляемых JDBC-обёрток. В [`ironjacamar.xml`](src/hikariAdapter/resources/META-INF/ironjacamar.xml) для него заданы минимум `0`, максимум `12`, ожидание до `5 500 мс` и порог простоя `1 минута`. Обёртка удерживает выданное HikariCP соединение до своего освобождения. Пока оно выдано, HikariCP учитывает его в лимите 12. Таймер простоя HikariCP действует после возврата соединения.

При повторной выдаче обёртки IronJacamar выполняет `validate-on-match`. В [HikariManagedConnectionFactory.java](src/hikariAdapter/java/itmo/is1/db/HikariManagedConnectionFactory.java) для этой проверки задан `JDBC4ValidConnectionChecker` с `pingTimeOut=2` секунды. Он вызывает `Connection.isValid(2)`. Это позволяет WildFly отбраковать соединение после обрыва связи даже при повторной выдаче обёртки без обращения за новым соединением к HikariCP.

[Документация HikariCP по настройке](https://github.com/brettwooldridge/HikariCP/tree/HikariCP-6.3.3#-configuration-knobs-baby) · [Документация WildFly 31 по Jakarta Connectors](https://docs.wildfly.org/31/wildscribe/subsystem/resource-adapters/resource-adapter/connection-definitions/index.html)

### Сборка и запуск

`gradle war` собирает два архива. `build/libs/is1-hikari.rar` содержит адаптер, HikariCP и драйвер PostgreSQL. `build/libs/is1.war` содержит приложение.

Запустите WildFly 31 с модулем EclipseLink и переменными подключения. Сначала разверните `is1-hikari.rar`, затем `is1.war`. Команды для текущей версии приложения приведены в [SETUP.md](SETUP.md).

### Как читать журнал пула

При запуске адаптер пишет на уровне `INFO` строку «Пул IS1-PostgreSQL готов» с фактически применёнными лимитами и таймаутами в миллисекундах. Сводка содержит только числовые настройки и имя пула. При остановке HikariCP пишет `Shutdown initiated` и `Shutdown completed`. Если запрос адаптера к HikariCP завершается ошибкой, строка уровня `WARNING` показывает, сколько соединений занято, свободно и сколько потоков ждёт. Ошибка ожидания обёртки на уровне WildFly попадает в журнал IronJacamar.

Чтобы наблюдать за пулом под нагрузкой, добавьте категорию диагностики во время работы WildFly. Команда для стандартного профиля:

```bash
"$WILDFLY_HOME/bin/jboss-cli.sh" --connect \
  --command='/subsystem=logging/logger=com.zaxxer.hikari.pool.HikariPool:add(level=DEBUG)'
tail -f "$WILDFLY_HOME/standalone/log/server.log" | grep -E 'IS1-PostgreSQL|Is1HikariDS'
```

Если категория уже существует, используйте `write-attribute(name=level,value=DEBUG)` вместо `add(level=DEBUG)`. В строках статистики поле `total` показывает число физических соединений, `active` — сколько HikariCP выдал адаптеру, `idle` — сколько доступно для выдачи, `waiting` — сколько потоков ждёт внутри HikariCP. WildFly может удерживать обёртку между HTTP-запросами, поэтому `active` включает и такие соединения.

Фрагмент журнала тестового сервера после создания соединений под нагрузкой:

```text
IS1-PostgreSQL - Connection not added, stats (total=9/12, idle=4/2, active=5, waiting=0)
```

Из 12 разрешённых соединений открыто 9. Из них 5 выданы и 4 свободны при целевом минимуме 2. Очередь пула пуста.

Для возврата к обычному журналу переключите эту категорию на `INFO`:

```bash
"$WILDFLY_HOME/bin/jboss-cli.sh" --connect \
  --command='/subsystem=logging/logger=com.zaxxer.hikari.pool.HikariPool:write-attribute(name=level,value=INFO)'
```

Со стороны PostgreSQL число открытых сессий пула можно сверить таким запросом:

```sql
SELECT count(*) FROM pg_stat_activity WHERE application_name = 'IS1-HikariCP';
```

### Изменения в коде

- [`HikariResourceAdapter`](src/hikariAdapter/java/itmo/is1/db/HikariResourceAdapter.java) создаёт и закрывает пул вместе с адаптером. [`HikariManagedConnectionFactory`](src/hikariAdapter/java/itmo/is1/db/HikariManagedConnectionFactory.java) передаёт полученное из пула соединение в локальную транзакцию WildFly.
- [`build.gradle`](build.gradle) собирает RAR и WAR. [`persistence.xml`](src/main/resources/META-INF/persistence.xml) направляет EclipseLink на datasource адаптера.
- [`TransactionRunner`](src/main/java/itmo/is1/service/TransactionRunner.java) продолжает поиск SQLState по цепочке причин, если внешнее исключение JDBC не содержит код. Это сохраняет повтор транзакции при конфликте сериализации, даже если его обернул WildFly.

### Проверки

Тесты с реальным PostgreSQL запускаются с отдельной тестовой базой. Например, для локальной базы из `docker-compose.yml` команда выглядит так:

```bash
IS1_TEST_JDBC_URL=jdbc:postgresql://localhost:55432/studs \
IS1_TEST_DB_USER=is1 IS1_TEST_DB_PASSWORD=is1pass \
gradle test
```

[`HikariPoolTest`](src/test/java/itmo/is1/db/HikariPoolTest.java) занимает все 12 соединений и проверяет, что при попытке получить тринадцатое HikariCP возвращает ошибку по истечении времени ожидания. После возврата одного соединения тест получает его повторно и сверяет `pg_backend_pid()`. Второй тест проверяет, что закрытый пул перестаёт выдавать соединения. Сценарий JMeter проверяет приложение через настоящий datasource WildFly, включая конкурентные изменения и атомарность импорта.

**Результат на WildFly 31.0.1.Final и PostgreSQL 17.4.** Прошли все 199 Java-тестов, включая 7 с реальным PostgreSQL, без ошибок и пропусков. После развёртывания приложения в `pg_stat_activity` наблюдались две сессии `IS1-HikariCP`. JMeter выполнил подготовку, 15 рабочих групп и итоговые проверки. Всего 2 112 шагов и 0 ошибок проверок. После снятия RAR с развёртывания в `pg_stat_activity` осталось 0 сессий с `application_name = 'IS1-HikariCP'`.
