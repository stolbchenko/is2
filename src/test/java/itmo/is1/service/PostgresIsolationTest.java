package itmo.is1.service;

import itmo.is1.dto.PersonRequest;
import itmo.is1.dto.PersonRequest.CoordinatesRequest;
import itmo.is1.dto.PersonRequest.LocationRequest;
import itmo.is1.entity.Color;
import itmo.is1.entity.Coordinates;
import itmo.is1.entity.Location;
import itmo.is1.entity.Person;
import itmo.is1.entity.PersonChange;
import itmo.is1.repository.PersonChangeRepository;
import itmo.is1.repository.PersonRepository;
import itmo.is1.security.CurrentUser;
import itmo.is1.security.JwtService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Persistence;
import jakarta.transaction.Status;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** Реальные SQL и EclipseLink с локальными транзакциями. Каждому тесту выделяется своя схема. */
@EnabledIfEnvironmentVariable(named = "IS1_TEST_JDBC_URL", matches = "jdbc:postgresql:.*")
class PostgresIsolationTest {
    private String schema;
    private String url;
    private String username;
    private String password;
    private EntityManagerFactory factory;

    @BeforeEach
    void setUp() throws Exception {
        schema = "is1_test_" + UUID.randomUUID().toString().replace("-", "");
        String baseUrl = System.getenv("IS1_TEST_JDBC_URL");
        username = System.getenv().getOrDefault("IS1_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("IS1_TEST_DB_PASSWORD", "");
        try (Connection connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        url = baseUrl + (baseUrl.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        try (Connection connection = connection(); var statement = connection.createStatement();
             var resource = getClass().getResourceAsStream("/schema.sql")) {
            assertNotNull(resource);
            String sql = new String(resource.readAllBytes(), StandardCharsets.UTF_8)
                    .replaceAll("(?m)--[^\\r\\n]*", "");
            for (String command : sql.split(";")) {
                if (!command.isBlank()) statement.execute(command);
            }
        }
        factory = Persistence.createEntityManagerFactory("is1TestPU", Map.of(
                "jakarta.persistence.jdbc.driver", "org.postgresql.Driver",
                "jakarta.persistence.jdbc.url", url,
                "jakarta.persistence.jdbc.user", username,
                "jakarta.persistence.jdbc.password", password));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (factory != null) factory.close();
        if (url != null) {
            try (Connection connection = connection(); var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private Connection connection() throws Exception {
        return DriverManager.getConnection(url, username, password);
    }

    private int number(String sql) throws Exception {
        try (Connection connection = connection(); var statement = connection.createStatement();
             var result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private static void injectEm(Object target, Class<?> declaringClass, EntityManager em) throws Exception {
        var field = declaringClass.getDeclaredField("em");
        field.setAccessible(true);
        field.set(target, em);
    }

    private static void meet(CountDownLatch barrier) {
        barrier.countDown();
        try {
            assertTrue(barrier.await(10, TimeUnit.SECONDS), "оба запроса должны дойти до проверки");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static List<String> race(Callable<String> a, Callable<String> b) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(a);
            var second = executor.submit(b);
            return List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static String outcome(Callable<?> operation) throws Exception {
        try {
            operation.call();
            return "ok";
        } catch (ApiException e) {
            return e.getStatus() + ":" + e.getField();
        }
    }

    private class Session implements AutoCloseable {
        final EntityManager em = factory.createEntityManager();
        final List<String> isolation = new ArrayList<>();
        Runnable beforeInsert = () -> {};
        Runnable afterFind = () -> {};
        Runnable afterPositionCheck = () -> {};
        final AtomicBoolean firstFind = new AtomicBoolean(true);
        final AtomicBoolean firstPositionCheck = new AtomicBoolean(true);
        final PersonRepository repository = new PersonRepository() {
            @Override
            public boolean insertUserIfAbsent(String username, String hash) {
                beforeInsert.run();
                return super.insertUserIfAbsent(username, hash);
            }

            @Override
            public Person findForWrite(Integer id) {
                Person result = super.findForWrite(id);
                if (firstFind.getAndSet(false)) afterFind.run();
                return result;
            }

            @Override
            public boolean hasPersonAtExcept(Coordinates c, Location l, List<Integer> excludedIds) {
                boolean result = super.hasPersonAtExcept(c, l, excludedIds);
                if (firstPositionCheck.getAndSet(false)) afterPositionCheck.run();
                return result;
            }
        };
        final TransactionRunner transactions = new TransactionRunner() {
            @Override
            void useReadCommittedIsolation() {
                super.useReadCommittedIsolation();
                isolation.add((String) em.createNativeQuery("SHOW transaction_isolation").getSingleResult());
            }

            @Override
            void useSerializableIsolation() {
                super.useSerializableIsolation();
                isolation.add((String) em.createNativeQuery("SHOW transaction_isolation").getSingleResult());
            }
        };
        final AuthService auth = new AuthService();
        final PersonService persons = new PersonService();
        final ChangeLogService journal = new ChangeLogService();

        Session() throws Exception {
            injectEm(repository, PersonRepository.class, em);
            transactions.em = em;
            transactions.transaction = new UserTransaction() {
                @Override public void begin() {
                    em.clear(); // Как новый transaction-scoped persistence context в контейнере.
                    em.getTransaction().begin();
                }
                @Override public void commit() { em.getTransaction().commit(); }
                @Override public void rollback() { em.getTransaction().rollback(); em.clear(); }
                @Override public void setRollbackOnly() { em.getTransaction().setRollbackOnly(); }
                @Override public int getStatus() {
                    return em.getTransaction().isActive() ? Status.STATUS_ACTIVE : Status.STATUS_NO_TRANSACTION;
                }
                @Override public void setTransactionTimeout(int seconds) {}
            };
            auth.repository = repository;
            auth.transactions = transactions;
            auth.jwtService = new JwtService() {
                @Override public String issue(String username) { return "token:" + username; }
            };
            CurrentUser currentUser = new CurrentUser();
            currentUser.setUsername("alice");
            UniquenessRules rules = new UniquenessRules();
            rules.repository = repository;
            PersonChangeRepository changes = new PersonChangeRepository();
            injectEm(changes, PersonChangeRepository.class, em);
            journal.changes = changes;
            journal.personRepository = repository;
            journal.currentUser = currentUser;
            persons.repository = repository;
            persons.currentUser = currentUser;
            persons.transactions = transactions;
            persons.uniqueness = rules;
            persons.journal = journal;
            persons.changes = new PersonServiceUniquenessTest.RecordingEvent();
        }

        @Override public void close() {
            if (em.getTransaction().isActive()) em.getTransaction().rollback();
            em.close();
        }
    }

    private Person seed() throws Exception {
        try (Session session = new Session()) {
            session.auth.register("alice", "secret1");
            return session.persons.create(new PersonRequest("Анна", null, new CoordinatesRequest("9", "9"),
                    null, Color.BLACK, null, new LocationRequest("3", "3", "3"), "170", null, null));
        }
    }

    @Test
    void simultaneousRegistrationUsesReadCommittedAndCreatesOnlyOneAccount() throws Exception {
        CountDownLatch barrier = new CountDownLatch(2);
        try (Session a = new Session(); Session b = new Session()) {
            a.beforeInsert = () -> meet(barrier);
            b.beforeInsert = () -> meet(barrier);
            List<String> outcomes = race(() -> outcome(() -> a.auth.register("alice", "secret1")),
                    () -> outcome(() -> b.auth.register("alice", "secret2")));

            assertEquals(1, Collections.frequency(outcomes, "ok"));
            assertEquals(1, Collections.frequency(outcomes, "400:username"));
            assertEquals(List.of("read committed"), a.isolation);
            assertEquals(List.of("read committed"), b.isolation);
            assertEquals(1, number("SELECT count(*) FROM app_user WHERE username = 'alice'"));
        }
    }

    @Test
    void concurrentOrdinaryEditsRejectTheStaleVersionAndLogOnlyTheWinner() throws Exception {
        Person person = seed();
        CountDownLatch barrier = new CountDownLatch(2);
        try (Session a = new Session(); Session b = new Session()) {
            a.afterFind = () -> meet(barrier);
            b.afterFind = () -> meet(barrier);
            List<String> outcomes = race(() -> outcome(() -> a.persons.update(person.getId(),
                            ServiceFixture.withSame(person, person.getName(), "180"))),
                    () -> outcome(() -> b.persons.update(person.getId(),
                            ServiceFixture.withSame(person, person.getName(), "190"))));

            assertEquals(1, Collections.frequency(outcomes, "ok"));
            assertEquals(1, Collections.frequency(outcomes, "409:version"));
            assertTrue(a.isolation.stream().allMatch("read committed"::equals));
            assertTrue(b.isolation.stream().allMatch("read committed"::equals));
            assertEquals(person.getVersion() + 1, number("SELECT version FROM person"));
            assertEquals(1, number("SELECT count(*) FROM person_change WHERE action = 'UPDATED'"));
        }
    }

    @Test
    void failureToWriteJournalRollsBackOrdinaryEditAndVersion() throws Exception {
        Person person = seed();
        try (Session session = new Session()) {
            session.journal.changes = new PersonChangeRepository() {
                @Override public PersonChange save(PersonChange change) {
                    throw new IllegalStateException("журнал недоступен");
                }
            };

            assertThrows(IllegalStateException.class, () -> session.persons.update(person.getId(),
                    ServiceFixture.withSame(person, person.getName(), "180")));

            assertEquals(List.of("read committed"), session.isolation);
            assertEquals(170, number("SELECT height::integer FROM person"));
            assertEquals(person.getVersion(), number("SELECT version FROM person"));
            assertEquals(1, number("SELECT count(*) FROM person_change"));
        }
    }

    @Test
    void renamingUsesANewSerializableTransactionAndKeepsUniqueness() throws Exception {
        Person person = seed();
        try (Session session = new Session()) {
            session.persons.update(person.getId(), ServiceFixture.withSame(person, "Анна Новая", "180"));

            assertEquals(List.of("read committed", "serializable"), session.isolation);
            assertEquals(person.getVersion() + 1, number("SELECT version FROM person"));
            assertEquals(1, number("SELECT count(*) FROM person_change WHERE action = 'UPDATED'"));
        }
    }

    @Test
    void concurrentCreatesAtOnePositionRemainSerializableAndOnlyOneSucceeds() throws Exception {
        Person seed = seed();
        CountDownLatch barrier = new CountDownLatch(2);
        try (Session a = new Session(); Session b = new Session()) {
            a.afterPositionCheck = () -> meet(barrier);
            b.afterPositionCheck = () -> meet(barrier);
            List<String> outcomes = race(() -> outcome(() -> a.persons.create(atSamePosition("A", seed))),
                    () -> outcome(() -> b.persons.create(atSamePosition("B", seed))));

            assertEquals(1, Collections.frequency(outcomes, "ok"));
            assertEquals(1, Collections.frequency(outcomes, "409:coordX"));
            assertTrue(a.isolation.stream().allMatch("serializable"::equals));
            assertTrue(b.isolation.stream().allMatch("serializable"::equals));
            assertEquals(2, number("SELECT count(*) FROM person"));
            assertEquals(2, number("SELECT count(*) FROM person_change"));
        }
    }

    private PersonRequest atSamePosition(String name, Person seed) {
        return new PersonRequest(name, null, new CoordinatesRequest("1", "1"), null, Color.BLACK,
                seed.getLocation().getId(), null, "170", null, null);
    }
}
