package com.tomato.live.locations;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.UUID;

public final class LocationDtos {

    private LocationDtos() {}

    public record LocationPingRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") @JsonAlias({"latitude"}) Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") @JsonAlias({"lon", "longitude"}) Double lng,
            @JsonAlias({"speed", "speedKmh"}) @DecimalMin("0.0") @DecimalMax("150.0") Double speedKmh,
            @DecimalMin("0.0") @DecimalMax("360.0") Double heading,
            @DecimalMin("0.0") Double accuracyM,
            Instant timestamp
    ) {}

    public record LocationPingResponse(
            UUID riderId,
            double lat,
            double lng,
            double speedKmh,
            Double heading,
            boolean online,
            int activeOrdersNotified,
            Instant updatedAt
    ) {}

    public record NearbyRider(
            UUID riderId,
            double distanceKm
    ) {}
}
