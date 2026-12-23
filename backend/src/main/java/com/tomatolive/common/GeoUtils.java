package com.tomatolive.common;

public final class GeoUtils {
    private static final double EARTH_RADIUS_METERS = 6_371_000.0;
    private static final double URBAN_ROAD_TORTUOSITY_FACTOR = 1.35;

    private GeoUtils() {}

    public static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_METERS * c;
    }

    public static int estimateEtaSeconds(double roadDistanceMeters, double speedKmh, int bufferSeconds) {
        double effectiveSpeedKmh = Math.max(8.0, Math.min(60.0, speedKmh));
        double metersPerSecond = (effectiveSpeedKmh * 1000.0) / 3600.0;
        return (int) Math.round(roadDistanceMeters / metersPerSecond) + bufferSeconds;
    }

    public static double toRoadDistanceMeters(double straightMeters) {
        return straightMeters * URBAN_ROAD_TORTUOSITY_FACTOR;
    }

    public static String zoneIdFor(double lat, double lng) {
        // ~2km grid cell for surge tracking
        int latBucket = (int) Math.floor(lat * 50.0);
        int lngBucket = (int) Math.floor(lng * 50.0);
        return latBucket + ":" + lngBucket;
    }
}
