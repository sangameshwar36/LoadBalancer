package com.smartlb.gateway.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

/**
 * Issues and verifies HS256-signed JWTs. Subject = customer UUID; extra claims: email, role.
 */
@Service
public class JwtService {

    public static final String CLAIM_EMAIL = "email";
    public static final String CLAIM_ROLE = "role";

    private final JwtProperties props;
    private final SecretKey key;
    private final JwtParser parser;

    public JwtService(JwtProperties props) {
        this.props = props;
        if (props.secret().contains("${")) { // property placeholder left unresolved, e.g. ${JWT_SECRET} in prod
            throw new IllegalStateException("JWT_SECRET is not set. The postgres (production) profile has no "
                    + "default signing key; generate one with: openssl rand -base64 48");
        }
        byte[] keyBytes = Decoders.BASE64.decode(props.secret());
        if (keyBytes.length < 32) {
            throw new IllegalStateException("smartlb.security.jwt.secret must decode to at least 256 bits");
        }
        this.key = Keys.hmacShaKeyFor(keyBytes);
        this.parser = Jwts.parser()
                .verifyWith(key)
                .requireIssuer(props.issuer())
                .clockSkewSeconds(30)
                .build();
    }

    public IssuedToken issue(CustomerPrincipal principal) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(props.expiration());
        String token = Jwts.builder()
                .id(UUID.randomUUID().toString())
                .issuer(props.issuer())
                .subject(principal.id().toString())
                .claim(CLAIM_EMAIL, principal.email())
                .claim(CLAIM_ROLE, principal.role().name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        return new IssuedToken(token, expiresAt, props.expiration().toSeconds());
    }

    /**
     * @return the customer id in the token's subject, or empty if the token is malformed, tampered or expired.
     */
    public Optional<UUID> validateAndGetCustomerId(String token) {
        try {
            Claims claims = parser.parseSignedClaims(token).getPayload();
            return Optional.of(UUID.fromString(claims.getSubject()));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public record IssuedToken(String token, Instant expiresAt, long expiresInSeconds) {
    }
}
