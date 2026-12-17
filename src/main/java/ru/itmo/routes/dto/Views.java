package ru.itmo.routes.dto;

import ru.itmo.routes.model.*;
import java.util.List;

public final class Views {
    private Views() {
    }

    public record Coordinate(String id, float x, Float y, String version) {
        public static Coordinate of(Coordinates value) {
            return new Coordinate(value.getId().toString(), value.getX(), value.getY(),
                    Long.toString(value.getVersion()));
        }
    }

    public record Place(String id, Float x, float y, int z, String name, String version) {
        public static Place of(Location value) {
            return value == null ? null : new Place(value.getId().toString(), value.getX(), value.getY(),
                    value.getZ(), value.getName(), Long.toString(value.getVersion()));
        }
    }

    public record RouteView(String id, String name, Coordinate coordinates, String creationDate,
                            Place from, Place to, Float distance, float rating, String version) {
        public static RouteView of(Route value) {
            return new RouteView(value.getId().toString(), value.getName(), Coordinate.of(value.getCoordinates()),
                    value.getCreationDate().toString(), Place.of(value.getFrom()), Place.of(value.getTo()),
                    value.getDistance(), value.getRating(), Long.toString(value.getVersion()));
        }
    }

    public record Page<T>(List<T> items, long total, int page, int size) {
    }

    public record Average(Double value) {
    }

    /** Строка истории импорта; added и fileAvailable заполнены только для успешных операций. */
    public record ImportView(String id, String status, String username, Integer added, String message,
                             String createdAt, String fileName, boolean fileAvailable) {
        public static ImportView of(ImportRecord value) {
            return new ImportView(value.getId().toString(), value.getStatus(), value.getUsername(),
                    value.getAddedCount(), value.getMessage(), value.getCreatedAt().toString(),
                    value.getFileName(), value.hasFile());
        }
    }

    /** Состояние логирования и накопленная статистика L2 JPA Cache. */
    public record CacheStatsView(boolean enabled, long hits, long misses, long puts) {
    }
}
