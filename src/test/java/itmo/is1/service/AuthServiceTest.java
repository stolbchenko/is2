package itmo.is1.service;

import itmo.is1.entity.User;
import itmo.is1.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mindrot.jbcrypt.BCrypt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AuthServiceTest {
    private InMemoryPersonRepository repository;
    private DirectTransactionRunner transactions;
    private AuthService service;
    private final List<String> issuedTokens = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() {
        repository = new InMemoryPersonRepository();
        transactions = new DirectTransactionRunner();
        service = new AuthService();
        service.repository = repository;
        service.transactions = transactions;
        service.jwtService = new JwtService() {
            @Override
            public String issue(String username) {
                issuedTokens.add(username);
                return "token:" + username;
            }
        };
    }

    @Test
    void registrationUsesReadCommittedAndStoresHashedPassword() {
        assertEquals("token:alice", service.register("alice", "secret1"));

        assertEquals(1, transactions.readCommittedCalls);
        assertEquals(0, transactions.calls);
        User user = repository.findUserByUsername("alice");
        assertNotNull(user);
        assertFalse(user.isAdmin());
        assertNotEquals("secret1", user.getPasswordHash());
        assertTrue(BCrypt.checkpw("secret1", user.getPasswordHash()));
    }

    @Test
    void duplicateRegistrationDoesNotOverwritePasswordOrIssueAToken() {
        service.register("alice", "secret1");
        String originalHash = repository.findUserByUsername("alice").getPasswordHash();

        ApiException e = assertThrows(ApiException.class, () -> service.register("alice", "secret2"));

        assertEquals(400, e.getStatus());
        assertEquals("username", e.getField());
        assertEquals("Пользователь с таким именем уже существует", e.getMessage());
        assertEquals(1, repository.users.size());
        assertEquals(originalHash, repository.findUserByUsername("alice").getPasswordHash());
        assertEquals(List.of("alice"), issuedTokens);
    }

    @Test
    void concurrentRegistrationReturnsOneTokenAndOneBusinessError() throws Exception {
        CountDownLatch bothInserting = new CountDownLatch(2);
        repository = new InMemoryPersonRepository() {
            @Override
            public boolean insertUserIfAbsent(String username, String passwordHash) {
                bothInserting.countDown();
                try {
                    if (!bothInserting.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("оба запроса должны дойти до вставки");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return super.insertUserIfAbsent(username, passwordHash);
            }
        };
        service.repository = repository;
        var executor = Executors.newFixedThreadPool(2);
        try {
            var a = executor.submit(this::registerOutcome);
            var b = executor.submit(this::registerOutcome);
            List<String> results = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertEquals(1, Collections.frequency(results, "token:alice"));
            assertEquals(1, Collections.frequency(results, "duplicate:username"));
            assertEquals(1, repository.users.size());
            assertEquals(List.of("alice"), issuedTokens);
        } finally {
            executor.shutdownNow();
        }
    }

    private String registerOutcome() {
        try {
            return service.register("alice", "secret1");
        } catch (ApiException e) {
            assertEquals(400, e.getStatus());
            return "duplicate:" + e.getField();
        }
    }

    @Test
    void invalidCredentialsAreRejectedBeforeStartingATransaction() {
        assertThrows(ApiException.class, () -> service.register(" ", "secret1"));
        assertThrows(ApiException.class, () -> service.register("alice", "short"));
        assertEquals(0, transactions.readCommittedCalls);
        assertTrue(repository.users.isEmpty());
        assertTrue(issuedTokens.isEmpty());
    }

    @Test
    void registeredUserCanLogInAndWrongPasswordIsRejected() {
        service.register("alice", "secret1");
        assertEquals("token:alice", service.login("alice", "secret1"));
        assertEquals("credentials", assertThrows(ApiException.class,
                () -> service.login("alice", "secret2")).getField());
        assertEquals("credentials", assertThrows(ApiException.class,
                () -> service.login("unknown", "secret1")).getField());
    }

    @Test
    void tokenIsNotIssuedIfTheTransactionFailsToCommit() {
        service.transactions = new DirectTransactionRunner() {
            @Override
            public <T> T readCommitted(java.util.function.Supplier<T> work) {
                work.get();
                throw new IllegalStateException("коммит не выполнен");
            }
        };

        assertThrows(IllegalStateException.class, () -> service.register("alice", "secret1"));
        assertTrue(issuedTokens.isEmpty());
    }
}
