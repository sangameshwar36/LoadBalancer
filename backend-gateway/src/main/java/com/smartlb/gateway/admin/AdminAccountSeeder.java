package com.smartlb.gateway.admin;

import com.smartlb.gateway.domain.Customer;
import com.smartlb.gateway.domain.Role;
import com.smartlb.gateway.repository.CustomerRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

/**
 * Creates the bootstrap {@code ADMIN} account on startup if it does not exist yet. An existing account with the
 * same email is never modified: it is not promoted to ADMIN (someone could have self-registered that address) and
 * its password is not reset.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminAccountSeeder implements ApplicationRunner {

    static final String DEV_DEFAULT_PASSWORD = "AdminChangeMe123!";
    static final int MIN_PASSWORD_LENGTH = 8;

    private final AdminProperties props;
    private final CustomerRepository customers;
    private final PasswordEncoder passwordEncoder;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        seed();
    }

    /** @return true if an admin account was created by this call. */
    @Transactional
    public boolean seed() {
        if (!props.configured()) {
            log.info("Admin seeding skipped: set SMARTLB_ADMIN_EMAIL and SMARTLB_ADMIN_PASSWORD to create one");
            return false;
        }
        if (props.password().length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalStateException("smartlb.admin.password (SMARTLB_ADMIN_PASSWORD) must be at least "
                    + MIN_PASSWORD_LENGTH + " characters");
        }
        String email = props.email().trim().toLowerCase(Locale.ROOT);
        var existing = customers.findByEmailIgnoreCase(email);
        if (existing.isPresent()) {
            if (existing.get().getRole() != Role.ADMIN) {
                log.warn("Admin seeding skipped: {} already exists as a {} account and is not promoted",
                        email, existing.get().getRole());
            }
            return false;
        }
        Customer admin = new Customer(props.name(), email, passwordEncoder.encode(props.password()));
        admin.setRole(Role.ADMIN);
        try {
            customers.saveAndFlush(admin);
        } catch (DataIntegrityViolationException e) { // another gateway instance seeded it concurrently
            return false;
        }
        if (DEV_DEFAULT_PASSWORD.equals(props.password())) {
            log.warn("Created platform admin {} with the DEFAULT password. Set SMARTLB_ADMIN_PASSWORD outside "
                    + "local development.", email);
        } else {
            log.info("Created platform admin {}", email);
        }
        return true;
    }
}
