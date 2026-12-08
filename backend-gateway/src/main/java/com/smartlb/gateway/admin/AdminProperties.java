package com.smartlb.gateway.admin;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Bootstrap platform administrator, created on startup by {@link AdminAccountSeeder} when no account with
 * {@code email} exists yet.
 *
 * @param seedEnabled turn the seeder off entirely
 * @param email       admin login; blank skips seeding (the production profile default)
 * @param password    initial password; blank skips seeding. Change it after the first login.
 * @param name        display name
 */
@ConfigurationProperties(prefix = "smartlb.admin")
public record AdminProperties(Boolean seedEnabled, String email, String password, String name) {

    public AdminProperties {
        seedEnabled = seedEnabled == null ? Boolean.TRUE : seedEnabled;
        name = name == null || name.isBlank() ? "Platform Admin" : name.trim();
    }

    boolean configured() {
        return seedEnabled && email != null && !email.isBlank() && password != null && !password.isBlank();
    }
}
