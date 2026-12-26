package com.tomato.live.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Idempotently seeds 4 documented demo accounts (customer, restaurant, rider, admin)
 * so reviewers can log in immediately from /docs or curl without manual registration.
 * Demo rider stays offline in Redis GEO so it never interferes with automated dispatch tests.
 */
@Component
public class DemoAccountSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoAccountSeeder.class);

    public static final String DEMO_PASSWORD = "Password123!";

    private final boolean enabled;
    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;

    public DemoAccountSeeder(@Value("${app.seed-demo-accounts:true}") boolean enabled,
                             UserRepository userRepository,
                             RestaurantRepository restaurantRepository,
                             RiderRepository riderRepository,
                             PasswordEncoder passwordEncoder) {
        this.enabled = enabled;
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    @Transactional
    public void run(String... args) {
        if (!enabled) return;
        Instant now = Instant.now();
        String hash = null;

        if (!userRepository.existsByEmailIgnoreCase("customer@tomato.live")) {
            hash = passwordEncoder.encode(DEMO_PASSWORD);
            userRepository.save(new UserEntity(UUID.randomUUID(), "customer@tomato.live", hash, "Demo Customer", Role.CUSTOMER, now));
        }
        if (!userRepository.existsByEmailIgnoreCase("restaurant@tomato.live")) {
            if (hash == null) hash = passwordEncoder.encode(DEMO_PASSWORD);
            UUID id = UUID.randomUUID();
            userRepository.save(new UserEntity(id, "restaurant@tomato.live", hash, "Demo Biryani Kitchen", Role.RESTAURANT, now));
            restaurantRepository.save(new RestaurantEntity(id, "Demo Biryani Kitchen", 12.9716, 77.5946, 15, now));
        }
        if (!userRepository.existsByEmailIgnoreCase("rider@tomato.live")) {
            if (hash == null) hash = passwordEncoder.encode(DEMO_PASSWORD);
            UUID id = UUID.randomUUID();
            userRepository.save(new UserEntity(id, "rider@tomato.live", hash, "Demo Rider", Role.RIDER, now));
            riderRepository.save(new RiderEntity(id, "Demo Rider", 2, false, null, now));
        }
        if (!userRepository.existsByEmailIgnoreCase("admin@tomato.live")) {
            if (hash == null) hash = passwordEncoder.encode(DEMO_PASSWORD);
            userRepository.save(new UserEntity(UUID.randomUUID(), "admin@tomato.live", hash, "Demo Ops Admin", Role.ADMIN, now));
        }
        log.info("Demo test accounts ready (customer/restaurant/rider/admin @tomato.live)");
    }
}
