package itmo.is1.dto;

import itmo.is1.dto.PersonRequest.CoordinatesRequest;
import itmo.is1.dto.PersonRequest.LocationRequest;
import itmo.is1.entity.Color;
import itmo.is1.entity.Country;

public record PersonImportRecord(
        String name,
        CoordinatesRequest coordinates,
        Color eyeColor,
        Color hairColor,
        LocationRequest location,
        String height,
        Country nationality
) {
}
