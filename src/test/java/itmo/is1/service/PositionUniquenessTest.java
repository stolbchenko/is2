package itmo.is1.service;

import itmo.is1.dto.PersonImportRecord;
import itmo.is1.dto.PersonRequest;
import itmo.is1.dto.PersonRequest.CoordinatesRequest;
import itmo.is1.dto.PersonRequest.LocationRequest;
import itmo.is1.entity.Color;
import itmo.is1.entity.Coordinates;
import itmo.is1.entity.Location;
import itmo.is1.entity.Person;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PositionUniquenessTest {
    private ServiceFixture f;

    @BeforeEach
    void setUp() {
        f = new ServiceFixture();
        f.as(f.alice);
    }

    private Person create(String name, String x, String y, Location location) {
        return f.service.create(request(name, x, y, location, null));
    }

    private PersonRequest request(String name, String x, String y, Location location, Integer version) {
        return new PersonRequest(name, null, new CoordinatesRequest(x, y), null, Color.BLACK,
                location.getId(), null, "170", null, version);
    }

    private Person shareCoordinates(String name, Coordinates coordinates, Location location) {
        return f.service.create(new PersonRequest(name, coordinates.getId(), null, null, Color.BLACK,
                location.getId(), null, "170", null, null));
    }

    @Test
    void threePeopleCanShareALocationWhenCoordinatePairsDiffer() {
        Location location = f.repository.addLocation(3, 3, 3);
        Person a = create("A", "1", "1", location);
        Person b = create("B", "1", "2", location);
        Person c = create("C", "2", "1", location);

        assertEquals(3, f.repository.persons.size());
        assertSame(location, a.getLocation());
        assertSame(location, b.getLocation());
        assertSame(location, c.getLocation());
        ApiException e = assertThrows(ApiException.class, () -> create("D", "1.0", "2,0", location));
        assertEquals(409, e.getStatus());
        assertEquals("coordX", e.getField());
        assertTrue(e.getMessage().contains("уже заняты в локации (3; 3; 3)"));
        assertEquals(3, f.repository.persons.size());
    }

    @Test
    void duplicateNewLocationIsRejectedAndExplicitBindingSucceeds() {
        Person a = f.service.create(new PersonRequest("A", null, new CoordinatesRequest("1", "1"),
                null, Color.BLACK, null, new LocationRequest("3", "3", "3"), "170", null, null));
        PersonRequest duplicate = new PersonRequest("B", null, new CoordinatesRequest("2", "2"),
                null, Color.BLACK, null, new LocationRequest("3.0", "3", "3,0"), "170", null, null);

        ApiException e = assertThrows(ApiException.class, () -> f.service.create(duplicate));
        assertEquals(409, e.getStatus());
        assertEquals("locX", e.getField());
        assertTrue(e.getMessage().contains("выберите её из списка существующих"));
        assertSame(a.getLocation(), create("B", "2", "2", a.getLocation()).getLocation());
        assertEquals(1, f.repository.locations.size());
    }

    @Test
    void sameCoordinatesCanBeEnteredOrSelectedInAnotherLocation() {
        Location first = f.repository.addLocation(3, 3, 3);
        Location second = f.repository.addLocation(3, 3, 4);
        Location third = f.repository.addLocation(3, 4, 3);
        Person a = create("A", "1", "2", first);
        Person b = create("B", "1.0", "2,0", second);
        Person c = shareCoordinates("C", a.getCoordinates(), third);

        assertNotEquals(a.getCoordinates().getId(), b.getCoordinates().getId());
        assertSame(a.getCoordinates(), c.getCoordinates());
        assertEquals(3, f.repository.persons.size());
    }

    @Test
    void differentReferenceIdsCannotBypassPositionUniqueness() {
        Location location = f.repository.addLocation(3, 3, 3);
        create("A", "0", "0", location);
        Location duplicateLocation = f.repository.addLocation(3, 3, 3);
        Coordinates duplicateCoordinates = f.repository.addCoordinates(-0.0f, -0.0);
        f.as(f.bob);

        assertEquals(409, assertThrows(ApiException.class,
                () -> shareCoordinates("B", duplicateCoordinates, duplicateLocation)).getStatus());
    }

    @Test
    void updateAllowsKeepingOrChangingAFreePositionButRejectsAnOccupiedOne() {
        Location location = f.repository.addLocation(3, 3, 3);
        Person a = create("A", "1", "1", location);
        Person b = create("B", "2", "2", location);
        f.service.update(b.getId(), request("B", "2.0", "2", location, b.getVersion()));
        f.service.update(b.getId(), request("B", "1", "2", location, b.getVersion()));

        assertEquals(409, assertThrows(ApiException.class,
                () -> f.service.update(b.getId(), request("B", "1", "1", location, b.getVersion())))
                .getStatus());
        assertEquals(1f, b.getCoordinates().getX());
        assertEquals(2.0, b.getCoordinates().getY());
        assertEquals(1.0, a.getCoordinates().getY());
    }

    @Test
    void rollbackCannotRestoreAPositionTakenByAnotherPerson() {
        Location location = f.repository.addLocation(3, 3, 3);
        Person a = create("A", "1", "1", location);
        Coordinates original = a.getCoordinates();
        f.service.update(a.getId(), request("A", "2", "2", location, a.getVersion()));
        Integer changeId = f.log.changes.inOrder().get(1).getId();
        shareCoordinates("B", original, location);
        int logSize = f.log.changes.inOrder().size();
        f.as(f.admin);

        assertEquals(409, assertThrows(ApiException.class,
                () -> f.service.rollback(a.getId(), changeId, RollbackTarget.BEFORE)).getStatus());
        assertEquals(2f, a.getCoordinates().getX());
        assertEquals(logSize, f.log.changes.inOrder().size());
    }

    @Test
    void coordinateReassignmentCannotOccupyAnotherPersonsPosition() {
        Location first = f.repository.addLocation(1, 1, 1);
        Location second = f.repository.addLocation(2, 2, 2);
        Person deleted = create("Deleted", "1", "1", first);
        Person dependent = shareCoordinates("Dependent", deleted.getCoordinates(), second);
        Person occupied = create("Occupied", "2", "2", second);

        assertDeleteConflict(deleted, occupied.getCoordinates().getId(), null);
        assertSame(deleted.getCoordinates(), dependent.getCoordinates());
    }

    @Test
    void locationReassignmentCannotOccupyAnotherPersonsPosition() {
        Location first = f.repository.addLocation(1, 1, 1);
        Location second = f.repository.addLocation(2, 2, 2);
        Person deleted = create("Deleted", "1", "1", first);
        Person dependent = create("Dependent", "2", "2", first);
        create("Occupied", "2", "2", second);

        assertDeleteConflict(deleted, null, second.getId());
        assertSame(first, dependent.getLocation());
    }

    @Test
    void combinedReassignmentDetectsCollisionsBetweenAffectedPeople() {
        Location first = f.repository.addLocation(1, 1, 1);
        Location second = f.repository.addLocation(2, 2, 2);
        Person deleted = create("Deleted", "1", "1", first);
        Person a = shareCoordinates("A", deleted.getCoordinates(), second);
        Person b = create("B", "2", "2", first);

        assertDeleteConflict(deleted, b.getCoordinates().getId(), second.getId());
        assertSame(deleted.getCoordinates(), a.getCoordinates());
        assertSame(first, b.getLocation());
    }

    @Test
    void validCombinedReassignmentPreservesDistinctPositions() {
        Location first = f.repository.addLocation(1, 1, 1);
        Location second = f.repository.addLocation(2, 2, 2);
        Location target = f.repository.addLocation(3, 3, 3);
        Coordinates coordinates = f.repository.addCoordinates(4, 4);
        Person deleted = create("Deleted", "1", "1", first);
        Person a = shareCoordinates("A", deleted.getCoordinates(), second);
        Person b = create("B", "2", "2", first);

        f.service.delete(deleted.getId(), coordinates.getId(), target.getId(), deleted.getVersion());

        assertEquals(List.of(a, b), f.repository.persons);
        assertSame(coordinates, a.getCoordinates());
        assertSame(second, a.getLocation());
        assertSame(target, b.getLocation());
        assertFalse(f.repository.locations.contains(first));
        assertNull(f.repository.findCoordinates(deleted.getCoordinates().getId()));
    }

    private void assertDeleteConflict(Person deleted, Integer coordinatesTarget, Integer locationTarget) {
        int personsBefore = f.repository.persons.size();
        int logSize = f.log.changes.inOrder().size();
        int eventsBefore = f.events.fired.size();
        ApiException e = assertThrows(ApiException.class,
                () -> f.service.delete(deleted.getId(), coordinatesTarget, locationTarget, deleted.getVersion()));
        assertEquals(409, e.getStatus());
        assertEquals("coordX", e.getField());
        assertSame(deleted, f.repository.find(deleted.getId()));
        assertEquals(personsBefore, f.repository.persons.size());
        assertEquals(logSize, f.log.changes.inOrder().size());
        assertEquals(eventsBefore, f.events.fired.size());
    }

    private PersonImportRecord record(String name, String x, String lx) {
        return new PersonImportRecord(name, new CoordinatesRequest(x, "0"), null, Color.BLACK,
                new LocationRequest(lx, "3", "3"), "170", null);
    }

    @Test
    void importAllowsRepeatedCoordinatesInDifferentNewLocations() {
        create("Existing", "0", "0", f.repository.addLocation(1, 1, 1));
        List<Person> imported = f.service.importAll(List.of(record("A", "-0.0", "2"), record("B", "0", "3")));

        assertEquals(2, imported.size());
        assertEquals(3, f.repository.persons.size());
    }

    @Test
    void importRejectsDuplicatePositionsInsideTheFileBeforeSaving() {
        ImportException e = assertThrows(ImportException.class,
                () -> f.service.importAll(List.of(record("A", "-0.0", "3"), record("B", "0", "3"))));

        assertTrue(e.getErrors().contains(
                "Запись №2: координаты (0; 0) в локации (3; 3; 3) уже заняты в записи №1"));
        assertEquals(0, f.repository.saveAllCalls);
    }

    @Test
    void importRejectsExistingLocationEvenWhenPositionIsFree() {
        f.repository.addLocation(3, 3, 3);

        ImportException e = assertThrows(ImportException.class,
                () -> f.service.importAll(List.of(record("A", "1", "3"))));

        assertEquals(1, e.getErrors().size());
        assertTrue(e.getErrors().get(0).contains("выберите её из списка существующих"));
        assertEquals(0, f.repository.saveAllCalls);
    }
}
