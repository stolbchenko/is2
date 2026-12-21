# Лабораторная работа по информационным системам. Кэш JPA второго уровня

## Реализация

JPA-провайдер — EclipseLink 4.0.2. [`InfinispanSessionCustomizer`](src/main/java/itmo/is1/cache/InfinispanSessionCustomizer.java) настраивает общую карту идентичности `Person` для persistence unit `is1PU`. [`InfinispanIdentityMap`](src/main/java/itmo/is1/cache/InfinispanIdentityMap.java) использует Infinispan 14.0.24.Final из WildFly как хранилище записей этой карты. EclipseLink управляет блокировками, обновлением записей после коммита, вытеснением и сроком их действия. PostgreSQL подключён через datasource `Is1HikariDS`.

Кэш хранит состояние `Person` по идентификатору и доступен разным контекстам JPA в одном процессе WildFly. При холодном чтении карточки EclipseLink загружает состояние из PostgreSQL и сохраняет запись в Infinispan. Повторный запрос может получить оттуда состояние `Person`. Для некэшируемых связанных сущностей могут выполняться отдельные SQL-запросы.

## Настройки и хранение

Подключение адаптера задано в [`persistence.xml`](src/main/resources/META-INF/persistence.xml). Параметры хранения находятся в [`InfinispanL2Store`](src/main/java/itmo/is1/cache/InfinispanL2Store.java) и `InfinispanSessionCustomizer`. Кэш-менеджер принадлежит persistence unit и закрывается при завершении её сессии.

| Параметр | Значение | Влияние |
| --- | --- | --- |
| `shared-cache-mode` | `ENABLE_SELECTIVE` | Общий кэш применяется к `Person`, помеченному `@Cacheable`. Результаты списков и фильтров отдельно не сохраняются. |
| Изоляция EclipseLink | `PROTECTED` | Состояние `Person` используется в нескольких контекстах JPA. Связанные некэшируемые сущности, включая `User`, остаются изолированными. |
| Режим и уровень хранения Infinispan | `LOCAL`, `HEAP`, `application/x-java-object` | Записи хранятся как Java-объекты в heap текущего процесса. Файловое хранилище и кластерная передача отсутствуют. |
| Размер `CacheIdentityMap` EclipseLink | `1000` | EclipseLink вытесняет давно не использованные записи при заполнении карты. |
| `TimeToLiveCacheInvalidationPolicy` | `600000` мс | Через 10 минут после загрузки состояния EclipseLink считает запись устаревшей и при следующем чтении обновляет её из базы. |
| `maxCount`, `lifespan`, `maxIdle` Infinispan | `-1` | Самостоятельное вытеснение и истечение срока в Infinispan отключены. Записи содержат данные блокировок EclipseLink, поэтому срок действия и удаление контролирует EclipseLink. Отдельного тайм-аута простоя нет. |
| Статистика региона Infinispan | Включена | Infinispan считает попадания и промахи при чтении записей карты, включая внутренние обращения EclipseLink. |

Перед редактированием, удалением и откатом карточка загружается с обходом L2, чтобы проверить актуальную версию строки. EclipseLink обновляет или удаляет записи L2 при изменениях через JPA. SQL-правки `Person` в обход JPA могут оставить ранее прочитанное состояние в кэше до истечения срока. Роли пользователей читаются из таблицы `app_user` при проверке прав.

[Кэширование в EclipseLink 4](https://eclipse.dev/eclipselink/documentation/4.0/concepts/concepts.html) · [API карты идентичности EclipseLink](https://eclipse.dev/eclipselink/api/4.0/org.eclipse.persistence.core/org/eclipse/persistence/internal/identitymaps/CacheIdentityMap.html)

## Управление логированием

[`@LogL2Cache`](src/main/java/itmo/is1/cache/LogL2Cache.java) связывает REST-методы работы с `Person` с [`L2CacheLoggingInterceptor`](src/main/java/itmo/is1/cache/L2CacheLoggingInterceptor.java). При включённом журналировании CDI-перехватчик снимает счётчики Infinispan до и после вызова и пишет одну строку уровня `INFO`. Она содержит имя сущности, метод, прирост попаданий и промахов за интервал вызова и накопленные значения. `hits` означает, что при поиске ключа Infinispan нашёл запись в общей карте EclipseLink, `misses` — что записи по ключу не оказалось. Проверку актуальности найденной записи отдельно выполняет EclipseLink.

Счётчики относятся ко всему кэшу `Person` в данном экземпляре приложения. Один запрос может обращаться к карте несколько раз. Если запросы выполняются одновременно, в прирост за интервал могут попасть обращения других потоков.

При запуске логирование выключено. Администратор читает статистику через `GET /is1/api/cache/statistics` и меняет настройку через `PUT` по тому же адресу. Настройка действует сразу. При выключенной записи кэш работает и счётчики продолжают расти. Оба метода доступны только администратору.

### Как показать промах, попадание и переключение на защите

1. На отдельном стенде возьмите ID существующей карточки. Для холодного чтения подойдёт карточка, сохранённая до запуска текущего экземпляра приложения, если с момента запуска её ещё не загружали. Создание через JPA тоже может заполнить кэш. В отдельном терминале откройте журнал:

   ```bash
   tail -n 0 -f "$WILDFLY_HOME/standalone/log/server.log" | grep 'JPA L2 cache'
   ```

2. Задайте `ADMIN_TOKEN` и `TEST_PERSON_ID`, затем включите журналирование:

   ```bash
   api=http://localhost:8080/is1/api
   auth="Authorization: Bearer $ADMIN_TOKEN"
   curl -fsS -X PUT "$api/cache/statistics" -H "$auth" \
     -H 'Content-Type: application/json' -d '{"loggingEnabled":true}'
   ```

3. Выполните два отдельных HTTP-запроса к одной карточке. В первой строке журнала должен увеличиться `misses`, во второй — `hits`. Поле «всего» можно сверить с ответом API. Для наглядного сравнения выполните шаг без параллельной нагрузки.

   ```bash
   curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null
   curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null
   curl -fsS "$api/cache/statistics" -H "$auth"
   ```

4. Выключите журналирование и прочитайте карточку ещё раз. В ответе API `loggingEnabled` станет `false`, а `hits` вырастет. Новая строка CDI для этого чтения в журнале не появится.

   ```bash
   curl -fsS -X PUT "$api/cache/statistics" -H "$auth" \
     -H 'Content-Type: application/json' -d '{"loggingEnabled":false}'
   curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null
   curl -fsS "$api/cache/statistics" -H "$auth"
   ```

## Проверки

- Сборка и развёртывание выполняются по [SETUP.md](SETUP.md). `gradle test` проверяет приложение. [`InfinispanIdentityMapTest`](src/test/java/itmo/is1/cache/InfinispanIdentityMapTest.java) проверяет хранение записей в Infinispan и вытеснение в карте EclipseLink. При наличии `IS1_TEST_JDBC_URL` также проверяются конкурентные операции через EclipseLink и PostgreSQL.
- [`check_l2_cache.py`](src/test/check_l2_cache.py) проверяет холодное и повторное чтение, переключение журналирования, ограничения доступа и согласованность после изменения и удаления. Скрипту нужны токены `IS1_TEST_ADMIN_TOKEN` и `IS1_TEST_USER_TOKEN`, URL API, ID отдельной ещё не прочитанной карточки и путь к текущему журналу WildFly. Тест меняет и удаляет эту карточку.

  ```bash
  python3 src/test/check_l2_cache.py http://localhost:8080/is1/api "$TEST_PERSON_ID" \
    "$WILDFLY_HOME/standalone/log/server.log"
  ```

**Результат проверки на WildFly 31.0.1.Final и PostgreSQL 17.4.** Прошли все 199 Java-тестов без пропусков. В отдельном HTTP-тесте при холодном чтении появился один промах. При повторном запросе той же карточки появился один хит. Ниже строки из журнала CDI без служебного префикса WildFly.

```text
JPA L2 cache | Infinispan/Person | PersonResource.byId | за интервал hits=+0, misses=+1 | всего hits=0, misses=1
JPA L2 cache | Infinispan/Person | PersonResource.byId | за интервал hits=+1, misses=+0 | всего hits=1, misses=1
```

Тест сверил приращения и итоговые значения в обеих строках с ответами API. После отключения журнала третье чтение дало ещё один хит, число строк осталось равным двум. Обычный пользователь получил `403` и при чтении статистики, и при попытке изменить настройку. После правки карточки API вернул новую версию, повторная правка со старой версией дала `409`, чтение после удаления — `404`.

В отдельном нагрузочном прогоне JMeter выполнил 2 112 шагов без ошибок. Результат приведён в [отчёте по пулу соединений](Readme.md).
