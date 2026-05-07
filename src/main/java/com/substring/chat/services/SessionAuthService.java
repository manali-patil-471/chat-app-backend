package com.substring.chat.services;

import com.substring.chat.entities.User;
import com.substring.chat.repositories.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.Locale;
import java.util.UUID;

import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@Service
public class SessionAuthService {

    private static final int SESSION_EXPIRY_HOURS = 12;

    private final UserRepository userRepository;

    public SessionAuthService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public String issueSession(User user) {
        String token = UUID.randomUUID() + "-" + UUID.randomUUID();
        user.setSessionToken(token);
        user.setSessionExpiresAt(LocalDateTime.now().plusHours(SESSION_EXPIRY_HOURS));
        userRepository.save(user);
        return token;
    }

    public User requireAuthenticatedUser(String email, String sessionToken) {
        String normalizedEmail = normalizeEmail(email);

        User user = userRepository.findByEmail(normalizedEmail)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "User not found"));

        if (!user.isVerified()) {
            throw new ResponseStatusException(UNAUTHORIZED, "Verify your email first");
        }

        if (sessionToken == null || sessionToken.isBlank()) {
            throw new ResponseStatusException(UNAUTHORIZED, "Session expired. Verify OTP again");
        }

        if (user.getSessionToken() == null || !user.getSessionToken().equals(sessionToken)) {
            throw new ResponseStatusException(UNAUTHORIZED, "Invalid session. Verify OTP again");
        }

        if (user.getSessionExpiresAt() == null || user.getSessionExpiresAt().isBefore(LocalDateTime.now())) {
            user.setSessionToken(null);
            user.setSessionExpiresAt(null);
            userRepository.save(user);
            throw new ResponseStatusException(UNAUTHORIZED, "Session expired. Verify OTP again");
        }

        return user;
    }

    public boolean isSessionValid(String email, String sessionToken) {
        try {
            requireAuthenticatedUser(email, sessionToken);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public void clearSession(String email, String sessionToken) {
        User user = requireAuthenticatedUser(email, sessionToken);
        user.setSessionToken(null);
        user.setSessionExpiresAt(null);
        userRepository.save(user);
    }

    public String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }
}
