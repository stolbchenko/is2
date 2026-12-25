# Лабораторная работа по информационным системам. Кэш JPA второго уровня

## Реализация

JPA-провайдер — EclipseLink 4.0.2. [`InfinispanSessionCustomizer`](src/main/java/itmo/is1/cache/InfinispanSessionCustomizer.java) настраивает карты идентичности `Person`, `Coordinates` и `Location` для persistence unit `is1PU`. [`InfinispanIdentityMap`](src/main/java/itmo/is1/cache/InfinispanIdentityMap.java) использует Infinispan 14.0.24.Final из WildFly для хранения записей каждой карты. EclipseLink управляет блокировками, обновлением записей после коммита, вытеснением и сроком их действия. PostgreSQL подключён через datasource `Is1HikariDS`.

Каждая карта хранит состояние объектов по идентификатору и доступна разным контекстам JPA в одном процессе WildFly. У разных карточек могут быть общие координаты или локация. После первого чтения EclipseLink может использовать их из L2 при загрузке другой карточки. Одинаковые ID разных типов относятся к разным регионам.

## Настройки и хранение

Подключение адаптера задано в [`persistence.xml`](src/main/resources/META-INF/persistence.xml). Параметры хранения находятся в [`InfinispanL2Store`](src/main/java/itmo/is1/cache/InfinispanL2Store.java) и `InfinispanSessionCustomizer`. Кэш-менеджер принадлежит persistence unit и закрывается при завершении её сессии.

| Параметр | Значение | Влияние |
| --- | --- | --- |
| `shared-cache-mode` | `ENABLE_SELECTIVE` | Аннотация `@Cacheable` включена для `Person`, `Coordinates` и `Location`. Запросы списков и фильтров выполняются в БД. |
| Изоляция EclipseLink | `PROTECTED` | Состояние трёх типов используется в нескольких контекстах JPA. Связанные некэшируемые сущности, включая `User`, остаются изолированными. |
| Режим и уровень хранения Infinispan | `LOCAL`, `HEAP`, `application/x-java-object` | Записи хранятся как Java-объекты в heap текущего процесса. Файловое хранилище и кластерная передача отсутствуют. |
| Размер `CacheIdentityMap` EclipseLink | `1000` на карту | EclipseLink вытесняет давно не использованные записи при заполнении каждой карты. Это размер в записях, а не объём в байтах. |
| `TimeToLiveCacheInvalidationPolicy` | `600000` мс | Через 10 минут после загрузки состояния EclipseLink считает запись устаревшей и при следующем чтении обновляет её из базы. |
| `maxCount`, `lifespan`, `maxIdle` Infinispan | `-1` | Самостоятельное вытеснение и истечение срока в Infinispan отключены. Записи содержат данные блокировок EclipseLink, поэтому срок действия и удаление контролирует EclipseLink. Отдельного тайм-аута простоя нет. |
| Статистика региона Infinispan | Включена | Infinispan считает попадания и промахи при чтении записей карты, включая внутренние обращения EclipseLink. |

Перед редактированием, удалением и откатом карточка загружается с обходом L2 для проверки версии. При выборе существующих координат и локаций для записи или перепривязки [репозиторий](src/main/java/itmo/is1/repository/PersonRepository.java) также использует `CacheRetrieveMode.BYPASS` и `CacheStoreMode.BYPASS`. EclipseLink обновляет или удаляет записи L2 при изменениях через JPA. Прямые SQL-правки кэшируемых сущностей могут оставить старое состояние до истечения срока. Роли пользователей читаются из `app_user` при проверке прав. `ImportOperation` и `PersonChange` также остаются вне L2.

[Кэширование в EclipseLink 4](https://eclipse.dev/eclipselink/documentation/4.0/concepts/concepts.html) · [API карты идентичности EclipseLink](https://eclipse.dev/eclipselink/api/4.0/org.eclipse.persistence.core/org/eclipse/persistence/internal/identitymaps/CacheIdentityMap.html)

## Управление логированием

[`@LogL2Cache`](src/main/java/itmo/is1/cache/LogL2Cache.java) связывает методы `PersonResource` с [CDI-перехватчиком](src/main/java/itmo/is1/cache/L2CacheLoggingInterceptor.java). При включённом журналировании он открывает [счётчики вызова](src/main/java/itmo/is1/cache/L2CallStatistics.java) в `ThreadLocal` текущего рабочего потока. Контекст закрывается и очищается при выходе из метода, в том числе при исключении. При вложенном вызове восстанавливается контекст внешнего метода. Один вызов даёт три строки уровня `INFO` с общим `callId`. Для методов с ID карточки в пути указывается `personId`.

| Поле журнала | Что измеряется |
| --- | --- |
| `EclipseLink за вызов` | [Перехватчик карты EclipseLink](src/main/java/itmo/is1/cache/EclipseLinkCacheInterceptor.java) учитывает поиски `getCacheKey` в общих картах трёх сущностей. Попадание означает, что ключ найден, содержит объект и действителен по политике EclipseLink. Отсутствующий ключ, пустая или устаревшая запись дают промах. Поиски с `forMerge=true` и обращения к изолированным картам пропускаются. |
| `Infinispan всего` | Накопленные обращения к региону текущего экземпляра приложения, включая внутренние операции EclipseLink. Попадание означает, что Infinispan нашёл ключ. |

При параллельной работе каждый поток учитывает свои поиски. Общие значения могут включать обращения других потоков. [`JpaCacheStatistics`](src/main/java/itmo/is1/cache/JpaCacheStatistics.java) возвращает через API именно счётчики Infinispan. Поля `hits` и `misses` содержат сумму по трём типам, поле `entities` — разбивку по типам.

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

3. Выполните два отдельных HTTP-запроса к одной карточке. Если все три объекта холодные, при первом чтении вырастут `misses` по каждому типу. При повторном чтении вырастет `hits` у `Person`. Для сравнения результатов двух запросов смотрите поля `callId`, `personId` и `EclipseLink за вызов`.

   ```bash
   curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null
   curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null
   curl -fsS "$api/cache/statistics" -H "$auth"
   ```

   При повторном чтении той же карточки EclipseLink может использовать уже загруженные связи без отдельного поиска ключей `Coordinates` и `Location`. Для демонстрации попаданий по этим типам откройте две другие карточки. Одна должна использовать те же координаты в другой локации, вторая — ту же локацию с другими координатами.

4. Выключите журналирование и прочитайте карточку ещё раз. В ответе API `loggingEnabled` станет `false`, а `hits` вырастет. Новых строк CDI для этого чтения в журнале не будет.

   ```bash
   curl -fsS -X PUT "$api/cache/statistics" -H "$auth" \
     -H 'Content-Type: application/json' -d '{"loggingEnabled":false}'
   curl -fsS "$api/persons/$TEST_PERSON_ID" -H "$auth" -o /dev/null
   curl -fsS "$api/cache/statistics" -H "$auth"
   ```

## Проверки

- Сборка и развёртывание выполняются по [SETUP.md](SETUP.md). `gradle test` проверяет приложение. [`InfinispanIdentityMapTest`](src/test/java/itmo/is1/cache/InfinispanIdentityMapTest.java) проверяет хранение записей в Infinispan и вытеснение в карте EclipseLink. При наличии `IS1_TEST_JDBC_URL` также проверяются конкурентные операции через EclipseLink и PostgreSQL.
- [`check_l2_cache.py`](src/test/check_l2_cache.py) проверяет холодное и повторное чтение, переключение журналирования, ограничения доступа и согласованность после изменения и удаления. Скрипту нужны токены `IS1_TEST_ADMIN_TOKEN` и `IS1_TEST_USER_TOKEN`, URL API, ID отдельной ещё не прочитанной карточки и путь к текущему журналу WildFly. Тест меняет и удаляет эту карточку. Для параллельной проверки передайте второй ID через `--cold-person-id`. Вторая карточка должна быть непрочитанной и иметь собственные координаты и локацию.

  ```bash
  python3 src/test/check_l2_cache.py http://localhost:8080/is1/api "$TEST_PERSON_ID" \
    "$WILDFLY_HOME/standalone/log/server.log" --cold-person-id "$COLD_PERSON_ID"
  ```

**Результат проверки.** На локальном стенде прошли 256 Java-тестов без ошибок и пропусков. [L2CallStatisticsTest](src/test/java/itmo/is1/cache/L2CallStatisticsTest.java) проверяет просроченные и пустые записи, пропуск `merge`, изолированные карты, вложенные вызовы и повторное использование потока. В тесте одновременного чтения два потока синхронизируются до и после поиска ключа.

HTTP-тест проверил 12 строк CDI для четырёх чтений. Два первых запроса прогрели карточку №11. Затем два потока одновременно запросили карточки №11 и №12. Логи приведены с сокращёнными идентификаторами вызовов.

```text
JPA L2 cache | Person | PersonResource.byId | callId=4ed9082c-… | personId=11 | EclipseLink за вызов hits=1, misses=0 | Infinispan всего hits=22, misses=36
JPA L2 cache | Person | PersonResource.byId | callId=1f53f285-… | personId=12 | EclipseLink за вызов hits=0, misses=2 | Infinispan всего hits=22, misses=36
```

У обоих запросов совпали общие значения Infinispan. Промахи по холодной карточке №12 отражены только в её вызове. После отключения журнала ещё одно чтение увеличило общий счётчик попаданий `Person`, новых строк CDI не появилось. Обычный пользователь получил HTTP 403 при чтении и изменении настройки. После правки карточки API вернул новую версию, повторная правка со старой версией дала 409, чтение после удаления — 404.

На этой же сборке с включённым логированием прошли три сценария отказов при импорте и полный план JMeter. Все 2142 проверки завершились без ошибок. В журнале полного прогона проверены 1727 уникальных `callId`. Для каждого вызова записано ровно три строки с одним методом и тремя разными типами сущностей. Сверка PostgreSQL и SeaweedFS подтвердила 21 успешный импорт, 9 ожидаемых отказов, 42 объекта `Person`, 21 файл с тегом `COMMITTED` и пустой журнал `pending_import_file`. Сценарии описаны в [Defense2PC.md](Defense2PC.md) и [Concurrent2PC.md](Concurrent2PC.md).

## Сравнение числа SQL-запросов

Сравнивались два WAR на WildFly 31.0.1.Final, Java 17 и PostgreSQL 17.4. Исходная сборка из коммита `8a1eca6` кэшировала только `Person`. В новой сборке добавлены `Coordinates` и `Location`. Каждый прогон начинался с новой БД и пустого L2. В обоих случаях использовались HikariCP, одинаковые данные и последовательные HTTP-запросы от администратора. После добавления счётчиков вызова повторный замер дал те же 77 SELECT.

В отдельной тестовой БД созданы 10 карточек одного владельца. Они используют две пары координат и пять локаций. Каждая комбинация встречается ровно один раз. Сначала прочитана первая карточка, затем выполнено 10 повторных запросов к ней. После этого по одному разу прочитаны остальные девять карточек и повторно все десять.

| Чтения через `GET /is1/api/persons/{id}` | Только Person | Три сущности | Сэкономлено SELECT |
| --- | ---: | ---: | ---: |
| Первая карточка, холодный кэш | 5 | 5 | 0 |
| 10 повторных чтений первой карточки | 40 | 20 | 20 |
| 9 других карточек с общими связями | 45 | 32 | 13 |
| Повторное чтение всех 10 карточек | 40 | 20 | 20 |
| **Итого за 30 запросов** | **130** | **77** | **53 (40,8%)** |

| Таблица | До | После |
| --- | ---: | ---: |
| `person` | 10 | 10 |
| `coordinates` | 30 | 2 |
| `location` | 30 | 5 |
| `app_user` | 60 | 60 |

При повторном чтении прогретой карточки остаются два запроса к `app_user`. Один загружает владельца по ID, второй проверяет права текущего пользователя по имени. Обращения к координатам и локациям сокращены с 60 до 7. Результат относится к указанному сценарию чтения карточек.

### Как повторить измерение

В отдельной тестовой БД с установленной схемой зарегистрируйте двух пользователей `fixtureuser` и `fixtureadmin`. Назначьте второму роль администратора. В пустых таблицах с начальными значениями последовательностей выполните:

```sql
UPDATE app_user SET role = 'ADMIN' WHERE username = 'fixtureadmin';
INSERT INTO coordinates(x,y) VALUES (10,20),(11,20);
INSERT INTO location(x,y,z) SELECT 4,i,6 FROM generate_series(1,5) i;
INSERT INTO person(name,coordinates_id,creation_date,hair_color,location_id,height,owner_id)
SELECT 'fixture-' || i, 1 + i % 2, now(), 'BLACK', 1 + i / 2, 170, u.id
FROM app_user u, generate_series(0,9) i
WHERE u.username = 'fixtureuser'
RETURNING id;
```

Запустите локальный PostgreSQL с параметрами `log_statement=all` и `log_line_prefix=%a:`. Для подсчёта берите только выполненные `SELECT` с меткой `IS1-HikariCP` из журнала PostgreSQL. В измерение входят только запросы чтения карточек. Регистрация, загрузка фикстур и обращения к API статистики выполняются вне измеряемых интервалов. На каждом прогоне используйте свежий экземпляр WildFly и токен администратора.

```bash
api=http://localhost:8080/is1/api
read_card() {
  curl -fsS -H "Authorization: Bearer $ADMIN_TOKEN" "$api/persons/$1" -o /dev/null
}
start=$(wc -l < "$PG_LOG")
read_card 1
for i in {1..10}; do read_card 1; done
for i in {2..10}; do read_card "$i"; done
for i in {1..10}; do read_card "$i"; done
tail -n "+$((start + 1))" "$PG_LOG" | grep -Ei 'IS1-HikariCP:.*(execute [^:]+|statement): SELECT ' | wc -l
```

Здесь `PG_LOG` — путь к журналу отдельного тестового PostgreSQL. Включайте подробный SQL-журнал только для тестовых данных, поскольку в нём могут сохраняться параметры запросов.

### Пример статистики после 30 чтений

```json
{
  "loggingEnabled": true,
  "hits": 33,
  "misses": 44,
  "entities": {
    "Person": {"hits": 20, "misses": 30},
    "Coordinates": {"hits": 8, "misses": 4},
    "Location": {"hits": 5, "misses": 10}
  }
}
```

При первом чтении четвёртой карточки её координаты и локация уже были загружены через другие карточки. В журнале CDI наблюдались следующие значения.

```text
JPA L2 cache | Person | PersonResource.byId | callId=039607a4-… | personId=4 | EclipseLink за вызов hits=0, misses=2 | Infinispan всего hits=10, misses=12
JPA L2 cache | Coordinates | PersonResource.byId | callId=039607a4-… | personId=4 | EclipseLink за вызов hits=1, misses=0 | Infinispan всего hits=2, misses=4
JPA L2 cache | Location | PersonResource.byId | callId=039607a4-… | personId=4 | EclipseLink за вызов hits=1, misses=0 | Infinispan всего hits=2, misses=4
```

Один промах по объекту может вызвать несколько внутренних поисков ключа в EclipseLink. Поэтому счётчики Infinispan и количество SQL-запросов измеряются отдельно.
