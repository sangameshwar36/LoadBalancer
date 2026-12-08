package com.smartlb.gateway.auth;

import com.smartlb.gateway.auth.dto.AuthResponse;
import com.smartlb.gateway.auth.dto.CustomerResponse;
import com.smartlb.gateway.auth.dto.LoginRequest;
import com.smartlb.gateway.auth.dto.RegisterRequest;
import com.smartlb.gateway.common.exception.ConflictException;
import com.smartlb.gateway.common.exception.ResourceNotFoundException;
import com.smartlb.gateway.domain.Customer;
import com.smartlb.gateway.repository.CustomerRepository;
import com.smartlb.gateway.security.CustomerPrincipal;
import com.smartlb.gateway.security.JwtService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AuthService {

    private final CustomerRepository customerRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtService jwtService;

    @Transactional
    public AuthResponse register(RegisterRequest req) {
        String email = normalizeEmail(req.email());
        if (customerRepository.existsByEmailIgnoreCase(email)) {
            throw new ConflictException("An account with this email already exists");
        }
        Customer customer = new Customer(req.name().trim(), email, passwordEncoder.encode(req.password()));
        try {
            customer = customerRepository.saveAndFlush(customer);
        } catch (DataIntegrityViolationException e) { // concurrent registration race
            throw new ConflictException("An account with this email already exists");
        }
        return toAuthResponse(customer);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest req) {
        Authentication auth = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(normalizeEmail(req.email()), req.password()));
        CustomerPrincipal principal = (CustomerPrincipal) auth.getPrincipal();
        Customer customer = customerRepository.findById(principal.id())
                .orElseThrow(() -> new ResourceNotFoundException("Customer not found"));
        return toAuthResponse(customer);
    }

    @Transactional(readOnly = true)
    public CustomerResponse me(UUID customerId) {
        return customerRepository.findById(customerId)
                .map(CustomerResponse::from)
                .orElseThrow(() -> new ResourceNotFoundException("Customer not found"));
    }

    private AuthResponse toAuthResponse(Customer customer) {
        JwtService.IssuedToken token = jwtService.issue(CustomerPrincipal.from(customer));
        return new AuthResponse(token.token(), "Bearer", token.expiresInSeconds(), token.expiresAt(),
                CustomerResponse.from(customer));
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
