package com.printforge.auth.security;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.security.SignatureException;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class JwtServiceTest {

    private static final String EMAIL = "student@example.com";
    private static final long ONE_HOUR = 3_600_000;

    private final JwtService service = serviceWith("test-secret-one-test-secret-one-", ONE_HOUR);

    private static JwtService serviceWith(String secret, long expiration) {
        JwtService service = new JwtService();
        ReflectionTestUtils.setField(service, "secretKey",
                Base64.getEncoder().encodeToString(secret.getBytes()));
        ReflectionTestUtils.setField(service, "expiration", expiration);
        return service;
    }

    @Test
    void tokenIsValidForItsOwnerOnly() {
        String token = service.generateToken(EMAIL, "STUDENT");

        assertEquals(EMAIL, service.extractEmail(token));
        assertTrue(service.isTokenValid(token, EMAIL));
        assertFalse(service.isTokenValid(token, "someone-else@example.com"));
    }

    @Test
    void expiredTokenIsRejected() {
        String token = serviceWith("test-secret-one-test-secret-one-", -1000).generateToken(EMAIL, "STUDENT");

        assertThrows(ExpiredJwtException.class, () -> service.isTokenValid(token, EMAIL));
    }

    @Test
    void tokenSignedWithAnotherSecretIsRejected() {
        String token = serviceWith("test-secret-two-test-secret-two-", ONE_HOUR).generateToken(EMAIL, "ADMIN");

        assertThrows(SignatureException.class, () -> service.isTokenValid(token, EMAIL));
    }
}
