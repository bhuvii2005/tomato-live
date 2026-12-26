package com.tomato.live.auth;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import org.springframework.data.domain.Persistable;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "restaurants")
public class RestaurantEntity implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private double lat;

    @Column(nullable = false)
    private double lng;

    @Column(name = "avg_prep_minutes", nullable = false)
    private int avgPrepMinutes = 15;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Transient
    private boolean isNewEntity = true;

    public RestaurantEntity() {}

    public RestaurantEntity(UUID id, String name, double lat, double lng, int avgPrepMinutes, Instant createdAt) {
        this.id = id;
        this.name = name;
        this.lat = lat;
        this.lng = lng;
        this.avgPrepMinutes = avgPrepMinutes;
        this.createdAt = createdAt;
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public double getLat() { return lat; }
    public void setLat(double lat) { this.lat = lat; }
    public double getLng() { return lng; }
    public void setLng(double lng) { this.lng = lng; }
    public int getAvgPrepMinutes() { return avgPrepMinutes; }
    public void setAvgPrepMinutes(int avgPrepMinutes) { this.avgPrepMinutes = avgPrepMinutes; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    @Override
    @JsonIgnore
    public boolean isNew() { return isNewEntity; }

    @PostLoad
    @PostPersist
    void markNotNew() { this.isNewEntity = false; }
}
