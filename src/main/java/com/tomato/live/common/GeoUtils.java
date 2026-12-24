package com.tomato.live.common;

public final class GeoUtils {

    private static final double EARTH_RADIUS_KM = 6371.0088;
    public static final double URBAN_ROAD_FACTOR = 1.3;
    public static final double DEFAULT_SPEED_KMH = 25.0;
    public static final double MIN_SPEED_KMH = 12.0;
    public static final double MAX_SPEED_KMH = 45.0;
    public static final int PICKUP_BUFFER_SECONDS = 120;

    private GeoUtils() {}

    /**
     * Great-circle distance in kilometers using the Haversine formula.
     */
    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    /**
     * Approximate urban road distance by multiplying straight-line Haversine distance by 1.3.
     */
    public static double roadDistanceKm(double lat1, double lng1, double lat2, double lng2) {
        return haversineKm(lat1, lng1, lat2, lng2) * URBAN_ROAD_FACTOR;
    }

    /**
     * Clamp reported/derived speed to realistic urban delivery speed bounds.
     */
    public static double clampSpeedKmh(Double speedKmh) {
        if (speedKmh == null || Double.isNaN(speedKmh) || speedKmh <= 0.5) {
            return DEFAULT_SPEED_KMH;
        }
        return Math.max(MIN_SPEED_KMH, Math.min(MAX_SPEED_KMH, speedKmh));
    }

    /**
     * Travel time in seconds for a road segment.
     */
    public static int travelTimeSeconds(double roadKm, double speedKmh) {
        double clamped = clampSpeedKmh(speedKmh);
        return Math.max(30, (int) Math.round((roadKm / clamped) * 3600.0));
    }

    /**
     * Cosine similarity of two displacement vectors (used for collinear route batching).
     * Returns value in [-1, 1]; values >= 0.7 indicate destinations lie along a compatible heading.
     */
    public static double directionCosineSimilarity(
            double origLat1, double origLng1, double destLat1, double destLng1,
            double origLat2, double origLng2, double destLat2, double destLng2) {
        double avgLatRad = Math.toRadians((origLat1 + origLat2) / 2.0);
        double cosLat = Math.cos(avgLatRad);

        double dx1 = (destLng1 - origLng1) * cosLat;
        double dy1 = destLat1 - origLat1;
        double dx2 = (destLng2 - origLng2) * cosLat;
        double dy2 = destLat2 - origLat2;

        double mag1 = Math.hypot(dx1, dy1);
        double mag2 = Math.hypot(dx2, dy2);
        if (mag1 < 1e-6 || mag2 < 1e-6) {
            return 1.0; // Very short dropoff near restaurant: trivially batchable
        }
        return (dx1 * dx2 + dy1 * dy2) / (mag1 * mag2);
    }

    /**
     * Lightweight ~5km spatial grid cell key for surge tracking (0.045 deg lat/lng ~ 5 km).
     */
    public static String surgeZoneKey(double lat, double lng) {
        long latCell = Math.round(lat / 0.045);
        long lngCell = Math.round(lng / 0.045);
        return latCell + ":" + lngCell;
    }
}
