package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Authentication", description = "User registration, login, and JWT identity")
public class AuthController {

    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthController(UserRepository userRepository,
                          RestaurantRepository restaurantRepository,
                          RiderRepository riderRepository,
                          PasswordEncoder passwordEncoder,
                          JwtService jwtService) {
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    public record RegisterRequest(
            @NotBlank @Email String email,
            @NotBlank @Size(min = 6, max = 128) String password,
            @NotBlank String name,
            @NotNull Role role,
            @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @DecimalMin("-180.0") @DecimalMax("180.0") Double lng,
            @Min(1) @Max(20) Integer capacity
    ) {}

    public record LoginRequest(
            @NotBlank @Email String email,
            @NotBlank String password
    ) {}

    @PostMapping("/register")
    @Transactional
    @Operation(summary = "Register a customer, restaurant, rider, or admin and issue a JWT")
    public ResponseEntity<Map<String, Object>> register(@Valid @RequestBody RegisterRequest req) {
        if (userRepository.existsByEmailIgnoreCase(req.email())) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_EXISTS", "An account with this email already exists");
        }

        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        UserEntity user = new UserEntity(
                id,
                req.email().trim().toLowerCase(),
                passwordEncoder.encode(req.password()),
                req.name().trim(),
                req.role(),
                now
        );
        userRepository.save(user);

        if (req.role() == Role.RESTAURANT) {
            double lat = req.lat() != null ? req.lat() : 12.9716;
            double lng = req.lng() != null ? req.lng() : 77.5946;
            restaurantRepository.save(new RestaurantEntity(id, user.getName(), lat, lng, 15, now));
        } else if (req.role() == Role.RIDER) {
            int cap = req.capacity() != null ? req.capacity() : 2;
            riderRepository.save(new RiderEntity(id, user.getName(), cap, false, null, now));
        }

        String token = jwtService.generateToken(user);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", user.getId());
        resp.put("email", user.getEmail());
        resp.put("name", user.getName());
        resp.put("role", user.getRole().name().toLowerCase());
        resp.put("token", token);
        return ResponseEntity.status(HttpStatus.CREATED).body(resp);
    }

    @PostMapping("/login")
    @Operation(summary = "Authenticate with email and password to obtain a JWT")
    public ResponseEntity<Map<String, Object>> login(@Valid @RequestBody LoginRequest req) {
        UserEntity user = userRepository.findByEmailIgnoreCase(req.email().trim())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password"));

        if (!passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }

        String token = jwtService.generateToken(user);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", user.getId());
        resp.put("email", user.getEmail());
        resp.put("name", user.getName());
        resp.put("role", user.getRole().name().toLowerCase());
        resp.put("token", token);
        return ResponseEntity.ok(resp);
    }

    @GetMapping("/me")
    @Operation(summary = "Return the currently authenticated actor")
    public ResponseEntity<Map<String, Object>> me() {
        AuthenticatedUser user = SecurityContextHelper.requireCurrentUser();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", user.id());
        resp.put("email", user.email());
        resp.put("name", user.name());
        resp.put("role", user.role().name().toLowerCase());
        return ResponseEntity.ok(resp);
    }
}
