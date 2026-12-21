package itmo.is1.service;

import itmo.is1.dto.PersonRequest;
import itmo.is1.entity.Color;
import itmo.is1.entity.Coordinates;
import itmo.is1.entity.Country;
import itmo.is1.entity.Location;
import itmo.is1.entity.Person;
import itmo.is1.entity.PersonChange;
import itmo.is1.repository.PersonChangeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class PersonUpdateIsolationTest {
    private ServiceFixture f;
    private Person person;
    private RecordingTransactions transactions;
    private final List<String> uniquenessChecks = new ArrayList<>();
    private final List<String> journalTransactions = new ArrayList<>();

    private static class RecordingTransactions extends DirectTransactionRunner {
        final List<String> log = new ArrayList<>();
        String active;
        Runnable beforeSerializable = () -> {};

        @Override
        public <T> T readCommitted(Supplier<T> work) {
            return run("RC", work);
        }

        @Override
        public <T> T serializable(Supplier<T> work) {
            assertNull(active, "транзакции не должны быть вложенными");
            beforeSerializable.run();
            return run("SERIALIZABLE", work);
        }

        private <T> T run(String isolation, Supplier<T> work) {
            assertNull(active);
            active = isolation;
            log.add("begin " + isolation);
            try {
                T result = work.get();
                log.add("commit " + isolation);
                return result;
            } catch (RuntimeException e) {
                log.add("rollback " + isolation);
                throw e;
            } finally {
                active = null;
            }
        }
    }

    @BeforeEach
    void setUp() {
        f = new ServiceFixture();
        person = f.create(f.alice, "Анна");
        transactions = new RecordingTransactions();
        f.service.transactions = transactions;
        UniquenessRules rules = new UniquenessRules() {
            @Override
            public void requireUniqueName(String name, Integer selfId) {
                assertEquals("SERIALIZABLE", transactions.active);
                uniquenessChecks.add("name");
                super.requireUniqueName(name, selfId);
            }

            @Override
            public void requireUniquePosition(Coordinates coordinates, Location location, Integer selfId) {
                assertEquals("SERIALIZABLE", transactions.active);
                uniquenessChecks.add("position");
                super.requireUniquePosition(coordinates, location, selfId);
            }
        };
        rules.repository = f.repository;
        f.service.uniqueness = rules;
        f.service.journal.changes = new PersonChangeRepository() {
            @Override
            public PersonChange save(PersonChange change) {
                assertNotNull(transactions.active, "журнал записывается до завершения транзакции изменения");
                journalTransactions.add(transactions.active);
                return f.log.changes.save(change);
            }
        };
    }

    private PersonRequest ordinary(String height) {
        return new PersonRequest(person.getName(), person.getCoordinates().getId(), null, Color.BLUE,
                Color.ORANGE, person.getLocation().getId(), null, height, Country.FRANCE, person.getVersion());
    }

    @Test
    void ordinaryEditUsesOnlyReadCommittedAndLogsInTheSameTransaction() {
        f.service.update(person.getId(), ordinary("180"));

        assertEquals(List.of("begin RC", "commit RC"), transactions.log);
        assertEquals(List.of("RC"), journalTransactions);
        assertTrue(uniquenessChecks.isEmpty());
        assertEquals(180f, person.getHeight());
        assertEquals(Color.BLUE, person.getEyeColor());
        assertEquals(Color.ORANGE, person.getHairColor());
        assertEquals(Country.FRANCE, person.getNationality());
        assertEquals(2, person.getVersion());
        assertEquals(2, f.log.changes.saved.size());
    }

    @Test
    void renamingRestartsInSerializableBeforeAnyMutation() {
        PersonRequest request = ServiceFixture.withSame(person, "Анна Новая", "181");
        transactions.beforeSerializable = () -> {
            assertEquals("Анна", person.getName());
            assertEquals(170f, person.getHeight());
            assertEquals(1, person.getVersion());
            assertEquals(1, f.log.changes.saved.size());
            assertEquals(1, f.events.fired.size());
        };

        f.service.update(person.getId(), request);

        assertEquals(List.of("begin RC", "rollback RC", "begin SERIALIZABLE", "commit SERIALIZABLE"),
                transactions.log);
        assertEquals(List.of("name", "position"), uniquenessChecks);
        assertEquals(List.of("SERIALIZABLE"), journalTransactions);
        assertEquals("Анна Новая", person.getName());
        assertEquals(2, person.getVersion());
    }

    @Test
    void movingToAnotherLocationStillUsesSerializable() {
        Location location = f.repository.addLocation(9, 9, 9);
        PersonRequest request = new PersonRequest(person.getName(), person.getCoordinates().getId(), null,
                null, Color.BLACK, location.getId(), null, "170", null, person.getVersion());

        f.service.update(person.getId(), request);

        assertEquals(List.of("name", "position"), uniquenessChecks);
        assertEquals(List.of("SERIALIZABLE"), journalTransactions);
        assertSame(location, person.getLocation());
    }

    @Test
    void newCoordinatesStillUseSerializableEvenIfValuesAreUnchanged() {
        PersonRequest request = new PersonRequest(person.getName(), null,
                new PersonRequest.CoordinatesRequest("1", "1"), null, Color.BLACK,
                person.getLocation().getId(), null, "170", null, person.getVersion());

        f.service.update(person.getId(), request);

        assertEquals(List.of("name", "position"), uniquenessChecks);
        assertEquals("commit SERIALIZABLE", transactions.log.get(3));
    }

    @Test
    void staleOrdinaryEditIsRejectedBeforeSavingOrLogging() {
        PersonRequest request = ordinary("180");
        InMemoryPersonRepository.setField(person, "version", 2);

        ApiException e = assertThrows(ApiException.class, () -> f.service.update(person.getId(), request));

        assertEquals("version", e.getField());
        assertEquals(409, e.getStatus());
        assertEquals(List.of("begin RC", "rollback RC"), transactions.log);
        assertEquals(170f, person.getHeight());
        assertTrue(journalTransactions.isEmpty());
    }

    @Test
    void unauthorizedOrdinaryEditStillFails() {
        f.as(f.bob);

        assertEquals(403, assertThrows(ApiException.class,
                () -> f.service.update(person.getId(), ordinary("180"))).getStatus());
        assertTrue(journalTransactions.isEmpty());
        assertEquals(170f, person.getHeight());
    }

    @Test
    void versionIsCheckedAgainAfterSwitchingTransactions() {
        PersonRequest request = ServiceFixture.withSame(person, "Анна Новая", "180");
        transactions.beforeSerializable = () -> InMemoryPersonRepository.setField(person, "version", 2);

        ApiException e = assertThrows(ApiException.class, () -> f.service.update(person.getId(), request));

        assertEquals(409, e.getStatus());
        assertEquals("version", e.getField());
        assertEquals("Анна", person.getName());
        assertTrue(journalTransactions.isEmpty());
        assertTrue(uniquenessChecks.isEmpty());
    }

    @Test
    void objectIsReadAgainAfterSwitchingTransactions() {
        PersonRequest request = ServiceFixture.withSame(person, "Анна Новая", "180");
        transactions.beforeSerializable = () -> f.repository.persons.remove(person);

        assertEquals(404, assertThrows(ApiException.class,
                () -> f.service.update(person.getId(), request)).getStatus());
        assertTrue(journalTransactions.isEmpty());
    }
}
