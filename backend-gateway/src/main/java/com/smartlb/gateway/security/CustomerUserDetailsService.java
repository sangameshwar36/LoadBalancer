package com.smartlb.gateway.security;

import com.smartlb.gateway.repository.CustomerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class CustomerUserDetailsService implements UserDetailsService {

    private final CustomerRepository customerRepository;

    /** Used by the login flow (username == email). */
    @Override
    @Transactional(readOnly = true)
    public CustomerPrincipal loadUserByUsername(String email) {
        return customerRepository.findByEmailIgnoreCase(email.trim())
                .map(CustomerPrincipal::from)
                .orElseThrow(() -> new UsernameNotFoundException("Customer not found"));
    }

    /** Used by the JWT filter (token subject == customer id). */
    @Transactional(readOnly = true)
    public Optional<CustomerPrincipal> loadById(UUID id) {
        return customerRepository.findById(id).map(CustomerPrincipal::from);
    }
}
