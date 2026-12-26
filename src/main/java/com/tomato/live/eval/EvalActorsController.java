package com.tomato.live.eval;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.live.auth.*;
import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProperties;
import com.tomato.live.locations.LocationRedisKeys;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval Test Hooks", description = "Flag-gated test harness endpoints for automated evaluation")
public class EvalActorsController {

    private final AppProperties properties;
    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final JwtService jwtService;
    private final StringRedisTemplate redisTemplate;
    private final String cachedEvalPasswordHash;

    public EvalActorsController(AppProperties properties,
                                UserRepository userRepository,
                                RestaurantRepository restaurantRepository,
                                RiderRepository riderRepository,
                                PasswordEncoder passwordEncoder,
                                JwtService jwtService,
                                StringRedisTemplate redisTemplate) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.jwtService = jwtService;
        this.redisTemplate = redisTemplate;
        // Pre-hash once at startup so bulk creation of 100+ eval actors takes milliseconds
        this.cachedEvalPasswordHash = passwordEncoder.encode("eval-actor-password");
    }

    public record NearPoint(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") @JsonAlias({"latitude"}) Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") @JsonAlias({"lon", "longitude"}) Double lng
    ) {}

    public record EvalActorsRequest(
            @Min(0) @Max(5000) Integer riders,
            @Min(0) @Max(5000) Integer restaurants,
            @Min(0) @Max(5000) Integer customers,
            @Valid NearPoint near,
            @Min(1) @Max(50) @JsonAlias({"riderCapacity", "capacity"}) Integer riderCapacity
    ) {}

    public record RiderActor(UUID id, String token, int capacity) {}
    public record SimpleActor(UUID id, String token) {}

    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<SimpleActor> restaurants,
            List<SimpleActor> customers
    ) {}

    @PostMapping("/actors")
    @Transactional
    @Operation(summary = "Bulk-create riders, restaurants, and customers near a coordinate with JWT tokens")
    public ResponseEntity<EvalActorsResponse> createActors(@Valid @RequestBody(required = false) EvalActorsRequest rawReq) {
        if (!properties.getEval().isEnabled()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "EVAL_HOOKS_DISABLED", "Eval hooks are disabled on this deployment");
        }

        EvalActorsRequest req = rawReq != null ? rawReq : new EvalActorsRequest(0, 0, 0, null, 2);
        int riderCount = req.riders() != null ? req.riders() : 0;
        int restaurantCount = req.restaurants() != null ? req.restaurants() : 0;
        int customerCount = req.customers() != null ? req.customers() : 0;
        int capacity = req.riderCapacity() != null ? req.riderCapacity() : 2;
        double baseLat = req.near() != null ? req.near().lat() : 12.9716;
        double baseLng = req.near() != null ? req.near().lng() : 77.5946;

        Instant now = Instant.now();
        long nowMs = now.toEpochMilli();
        long offlineTtl = properties.getLocation().getOfflineTimeoutSeconds();
        String batchTag = UUID.randomUUID().toString().substring(0, 8);

        List<UserEntity> usersToSave = new ArrayList<>(riderCount + restaurantCount + customerCount);
        List<RestaurantEntity> restaurantsToSave = new ArrayList<>(restaurantCount);
        List<RiderEntity> ridersToSave = new ArrayList<>(riderCount);

        List<RiderActor> riderActors = new ArrayList<>(riderCount);
        List<SimpleActor> restaurantActors = new ArrayList<>(restaurantCount);
        List<SimpleActor> customerActors = new ArrayList<>(customerCount);
        List<double[]> riderCoords = new ArrayList<>(riderCount);

        ThreadLocalRandom rnd = ThreadLocalRandom.current();

        for (int i = 0; i < riderCount; i++) {
            UUID id = UUID.randomUUID();
            String email = "rider-" + batchTag + "-" + i + "@eval.tomato.live";
            String name = "Eval Rider " + (i + 1);
            usersToSave.add(new UserEntity(id, email, cachedEvalPasswordHash, name, Role.RIDER, now));
            ridersToSave.add(new RiderEntity(id, name, capacity, true, now, now));

            // Small realistic jitter (~50m to 450m) around `near` so riders are immediately inside dispatch radius
            double lat = clampLat(baseLat + rnd.nextDouble(-0.004, 0.004));
            double lng = clampLng(baseLng + rnd.nextDouble(-0.004, 0.004));
            riderCoords.add(new double[]{lat, lng});

            String token = jwtService.generateToken(id, Role.RIDER, email, name);
            riderActors.add(new RiderActor(id, token, capacity));
        }

        for (int i = 0; i < restaurantCount; i++) {
            UUID id = UUID.randomUUID();
            String email = "restaurant-" + batchTag + "-" + i + "@eval.tomato.live";
            String name = "Eval Restaurant " + (i + 1);
            usersToSave.add(new UserEntity(id, email, cachedEvalPasswordHash, name, Role.RESTAURANT, now));

            double lat = clampLat(baseLat + rnd.nextDouble(-0.003, 0.003));
            double lng = clampLng(baseLng + rnd.nextDouble(-0.003, 0.003));
            restaurantsToSave.add(new RestaurantEntity(id, name, lat, lng, 12, now));

            String token = jwtService.generateToken(id, Role.RESTAURANT, email, name);
            restaurantActors.add(new SimpleActor(id, token));
        }

        for (int i = 0; i < customerCount; i++) {
            UUID id = UUID.randomUUID();
            String email = "customer-" + batchTag + "-" + i + "@eval.tomato.live";
            String name = "Eval Customer " + (i + 1);
            usersToSave.add(new UserEntity(id, email, cachedEvalPasswordHash, name, Role.CUSTOMER, now));

            String token = jwtService.generateToken(id, Role.CUSTOMER, email, name);
            customerActors.add(new SimpleActor(id, token));
        }

        userRepository.saveAll(usersToSave);
        if (!restaurantsToSave.isEmpty()) restaurantRepository.saveAll(restaurantsToSave);
        if (!ridersToSave.isEmpty()) riderRepository.saveAll(ridersToSave);

        // Seed all created riders into Redis GEO + Heartbeat + Online TTL in one pipeline
        if (!riderActors.isEmpty()) {
            byte[] geoKey = LocationRedisKeys.RIDERS_GEO.getBytes(StandardCharsets.UTF_8);
            byte[] hbKey = LocationRedisKeys.RIDERS_HEARTBEAT.getBytes(StandardCharsets.UTF_8);
            redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
                for (int i = 0; i < riderActors.size(); i++) {
                    String riderId = riderActors.get(i).id().toString();
                    double lat = riderCoords.get(i)[0];
                    double lng = riderCoords.get(i)[1];
                    byte[] member = riderId.getBytes(StandardCharsets.UTF_8);

                    connection.geoCommands().geoAdd(geoKey, new Point(lng, lat), member);
                    connection.zSetCommands().zAdd(hbKey, nowMs, member);
                    connection.stringCommands().setEx(
                            LocationRedisKeys.riderOnline(riderId).getBytes(StandardCharsets.UTF_8),
                            offlineTtl,
                            "1".getBytes(StandardCharsets.UTF_8)
                    );
                    byte[] metaKey = LocationRedisKeys.riderMeta(riderId).getBytes(StandardCharsets.UTF_8);
                    Map<byte[], byte[]> meta = new HashMap<>();
                    meta.put("lat".getBytes(StandardCharsets.UTF_8), String.valueOf(lat).getBytes(StandardCharsets.UTF_8));
                    meta.put("lng".getBytes(StandardCharsets.UTF_8), String.valueOf(lng).getBytes(StandardCharsets.UTF_8));
                    meta.put("speed_kmh".getBytes(StandardCharsets.UTF_8), "25.0".getBytes(StandardCharsets.UTF_8));
                    meta.put("updated_at".getBytes(StandardCharsets.UTF_8), String.valueOf(nowMs).getBytes(StandardCharsets.UTF_8));
                    connection.hashCommands().hMSet(metaKey, meta);
                }
                return null;
            });
        }

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new EvalActorsResponse(riderActors, restaurantActors, customerActors));
    }

    private double clampLat(double lat) {
        return Math.max(-85.0, Math.min(85.0, lat));
    }

    private double clampLng(double lng) {
        return Math.max(-180.0, Math.min(180.0, lng));
    }
}
