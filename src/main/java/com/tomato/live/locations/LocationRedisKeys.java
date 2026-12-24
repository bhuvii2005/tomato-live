package com.tomato.live.locations;

public final class LocationRedisKeys {

    public static final String RIDERS_GEO = "riders:geo";
    public static final String RIDERS_HEARTBEAT = "riders:heartbeat";

    private LocationRedisKeys() {}

    public static String riderOnline(String riderId) {
        return "rider:online:" + riderId;
    }

    public static String riderMeta(String riderId) {
        return "rider:meta:" + riderId;
    }

    public static String riderActiveOrders(String riderId) {
        return "rider:active_orders:" + riderId;
    }
}
