package itmo.is1.service;

import itmo.is1.dto.DecimalParser;
import itmo.is1.entity.Coordinates;
import itmo.is1.entity.Location;
import itmo.is1.entity.Person;
import itmo.is1.repository.PersonRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Уникальность имени, новой локации и позиции внутри локации проверяется в бизнес-логике. */
@ApplicationScoped
public class UniquenessRules {

    @Inject
    PersonRepository repository;

    public void requireUniqueName(String name, Integer selfId) {
        if (name == null || cleanName(name).isEmpty()) {
            return;
        }
        repository.findByNormalizedName(normalizeName(name)).stream()
                .filter(p -> !p.getId().equals(selfId))
                .findFirst()
                .ifPresent(p -> {
                    throw ApiException.conflict("name", nameTaken(name, p));
                });
    }

    public void requireUniquePosition(Coordinates coordinates, Location location, Integer selfId) {
        if (repository.hasPersonAt(coordinates, location, selfId)) {
            throw positionTaken(coordinates, location);
        }
    }

    public record Position(Coordinates coordinates, Location location) {
    }

    /** Проверяем итоговые позиции всей перепривязки до изменения управляемых JPA-сущностей. */
    public void requireUniqueReassignments(Map<Person, Position> replacements, Integer deletedId) {
        List<Integer> excludedIds = new ArrayList<>();
        excludedIds.add(deletedId);
        replacements.keySet().forEach(person -> excludedIds.add(person.getId()));
        Set<PositionKey> positions = new HashSet<>();
        replacements.forEach((person, position) -> {
            Coordinates c = position.coordinates();
            Location l = position.location();
            if (!positions.add(PositionKey.of(c, l))
                    || repository.hasPersonAtExcept(c, l, excludedIds)) {
                throw positionTaken(c, l);
            }
        });
    }

    public void requireUniqueLocation(Location location) {
        List<Location> existing =
                repository.findLocationsByValue(location.getX(), location.getY(), location.getZ());
        if (!existing.isEmpty()) {
            throw ApiException.conflict("locX", locationTaken(location, existing.get(0)));
        }
    }


    public void checkImport(Map<Integer, Person> persons, BiConsumer<Integer, String> errors) {
        Map<String, Integer> names = new HashMap<>();
        Map<PositionKey, Integer> positions = new HashMap<>();
        Map<LocationKey, Integer> locations = new HashMap<>();

        persons.forEach((recordNo, person) -> {
            Integer sameName = names.putIfAbsent(normalizeName(person.getName()), recordNo);
            if (sameName != null) {
                errors.accept(recordNo, "имя «" + cleanName(person.getName())
                        + "» уже задано в записи №" + sameName + ", имена должны быть уникальны");
            } else {
                runCheck(recordNo, errors, () -> requireUniqueName(person.getName(), null));
            }

            Coordinates c = person.getCoordinates();
            Location l = person.getLocation();
            Integer samePosition = positions.putIfAbsent(PositionKey.of(c, l), recordNo);
            if (samePosition != null) {
                errors.accept(recordNo, "координаты " + format(c) + " в локации " + format(l)
                        + " уже заняты в записи №" + samePosition);
            } else {
                runCheck(recordNo, errors, () -> requireUniquePosition(c, l, null));
            }

            Integer sameLocation = locations.putIfAbsent(LocationKey.of(l), recordNo);
            if (sameLocation != null) {
                errors.accept(recordNo, "локация " + format(l) + " уже задана в записи №" + sameLocation
                        + ", локации должны быть уникальны");
            } else {
                runCheck(recordNo, errors, () -> requireUniqueLocation(l));
            }
        });
    }

    private static void runCheck(Integer recordNo, BiConsumer<Integer, String> errors, Runnable check) {
        try {
            check.run();
        } catch (ApiException e) {
            errors.accept(recordNo, e.getMessage());
        }
    }


    public static String cleanName(String name) {
        if (name == null) {
            return null;
        }
        int start = 0;
        int end = name.length();
        while (start < end && isInvisible(name.codePointAt(start))) {
            start += Character.charCount(name.codePointAt(start));
        }
        while (end > start && isInvisible(name.codePointBefore(end))) {
            end -= Character.charCount(name.codePointBefore(end));
        }
        return name.substring(start, end);
    }

    private static boolean isInvisible(int codePoint) {
        return Character.isWhitespace(codePoint)
                || Character.isSpaceChar(codePoint)
                || Character.isISOControl(codePoint)
                || Character.getType(codePoint) == Character.FORMAT;
    }

    static String normalizeName(String name) {
        return cleanName(name).toLowerCase(Locale.ROOT);
    }

    private static String nameTaken(String name, Person existing) {
        return "Человек с именем «" + cleanName(name) + "» уже существует (ID " + existing.getId()
                + "), имена должны быть уникальны";
    }

    private static ApiException positionTaken(Coordinates coordinates, Location location) {
        return ApiException.conflict("coordX", "Координаты " + format(coordinates)
                + " уже заняты в локации " + format(location));
    }

    private static String locationTaken(Location value, Location existing) {
        return "Локация " + format(value) + " уже существует (ID " + existing.getId()
                + ") — выберите её из списка существующих";
    }

    private static String format(Coordinates c) {
        return "(" + DecimalParser.format(c.getX()) + "; " + DecimalParser.format(c.getY()) + ")";
    }

    private static String format(Location l) {
        return "(" + DecimalParser.format(l.getX()) + "; " + l.getY() + "; " + DecimalParser.format(l.getZ()) + ")";
    }

    private record CoordinatesKey(float x, double y) {
        static CoordinatesKey of(Coordinates c) {
            return new CoordinatesKey(c.getX() + 0.0f, c.getY() + 0.0);
        }
    }

    private record PositionKey(CoordinatesKey coordinates, LocationKey location) {
        static PositionKey of(Coordinates c, Location l) {
            return new PositionKey(CoordinatesKey.of(c), LocationKey.of(l));
        }
    }

    private record LocationKey(double x, long y, double z) {
        static LocationKey of(Location l) {
            return new LocationKey(l.getX() + 0.0, l.getY(), l.getZ() + 0.0);
        }
    }
}
