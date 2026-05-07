package com.substring.chat.controllers;

import com.substring.chat.entities.User;
import com.substring.chat.repositories.UserRepository;
import com.substring.chat.services.OtpService;
import com.substring.chat.services.EmailService;
import com.substring.chat.services.SessionAuthService;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/auth")
@CrossOrigin(originPatterns = {
        "http://localhost:5173",
        "https://front-chat-vert.vercel.app",
        "https://*.vercel.app"
})
public class AuthController {

    private final OtpService otpService;
    private final UserRepository userRepository;
    private final EmailService emailService;
    private final SessionAuthService sessionAuthService;
    private final String teacherAccessCode;

    public AuthController(OtpService otpService,
                          UserRepository userRepository,
                          EmailService emailService,
                          SessionAuthService sessionAuthService,
                          @Value("${app.teacher.access-code:DEMO-TEACHER-2026}") String teacherAccessCode) {
        this.otpService = otpService;
        this.userRepository = userRepository;
        this.emailService = emailService;
        this.sessionAuthService = sessionAuthService;
        this.teacherAccessCode = teacherAccessCode;
    }

    // ================= SEND OTP =================
    @PostMapping("/send-otp")
    public ResponseEntity<?> sendOtp(@RequestParam String email,
                                     @RequestParam String role,
                                     @RequestParam(required = false) String userName,
                                     @RequestParam(required = false) String teacherAccessCode) {

        String normalizedEmail = normalizeEmail(email);
        String normalizedRole = normalizeRole(role);

        if (!"STUDENT".equals(normalizedRole) && !"TEACHER".equals(normalizedRole)) {
            return ResponseEntity.badRequest().body("Invalid role");
        }

        if ("TEACHER".equals(normalizedRole) && !this.teacherAccessCode.equals(teacherAccessCode)) {
            return ResponseEntity.status(403).body("Invalid teacher access code");
        }

        User user = userRepository.findByEmail(normalizedEmail).orElse(null);

        if (user == null) {
            user = new User();
            user.setEmail(normalizedEmail);
            user.setRole(normalizedRole);
            user.setVerified(false);
            user.setBlocked(false);
        } else if (user.getRole() != null && !normalizedRole.equalsIgnoreCase(user.getRole())) {
            return ResponseEntity.status(403).body("This email is already registered with a different role");
        }

        if (userName != null && !userName.isBlank()) {
            user.setUserName(userName.trim());
        }

        userRepository.save(user);

        String otp = otpService.generateOtp(normalizedEmail);

        boolean sent = emailService.sendOtp(normalizedEmail, otp);

        if(!sent){
            return ResponseEntity.badRequest().body("Failed to send OTP");
        }

        return ResponseEntity.ok("OTP Sent Successfully");
    }

    // ================= VERIFY OTP =================
    @PostMapping("/verify-otp")
    public ResponseEntity<?> verifyOtp(@RequestParam String email,
                                       @RequestParam String otp) {

        String normalizedEmail = normalizeEmail(email);
        User user = userRepository.findByEmail(normalizedEmail).orElse(null);

        if (user == null) {
            return ResponseEntity.badRequest().body("User not found");
        }

        if (!otpService.verifyOtp(normalizedEmail, otp)) {
            return ResponseEntity.badRequest().body("Invalid OTP");
        }

        user.setVerified(true);
        userRepository.save(user);

        String sessionToken = sessionAuthService.issueSession(user);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("message", "Verified Successfully");
        payload.put("email", user.getEmail());
        payload.put("role", user.getRole());
        payload.put("userName", user.getUserName());
        payload.put("sessionToken", sessionToken);
        payload.put("sessionExpiresAt", user.getSessionExpiresAt());

        return ResponseEntity.ok(payload);
    }

    // ================= CHECK VERIFIED =================
    @GetMapping("/check-verified")
    public ResponseEntity<Boolean> checkVerified(@RequestParam String email) {

        User user = userRepository.findByEmail(normalizeEmail(email)).orElse(null);

        return ResponseEntity.ok(user != null && user.isVerified());
    }

    @GetMapping("/session")
    public ResponseEntity<?> validateSession(@RequestParam String email,
                                             @RequestHeader(value = "X-Session-Token", required = false) String sessionToken) {

        if (!sessionAuthService.isSessionValid(email, sessionToken)) {
            return ResponseEntity.status(401).body("Session expired");
        }

        User user = userRepository.findByEmail(normalizeEmail(email)).orElse(null);
        if (user == null) {
            return ResponseEntity.status(404).body("User not found");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("email", user.getEmail());
        payload.put("role", user.getRole());
        payload.put("userName", user.getUserName());
        payload.put("verified", user.isVerified());
        payload.put("sessionExpiresAt", user.getSessionExpiresAt());
        return ResponseEntity.ok(payload);
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(@RequestParam String email,
                                    @RequestHeader(value = "X-Session-Token", required = false) String sessionToken) {
        sessionAuthService.clearSession(email, sessionToken);
        return ResponseEntity.ok("Logged out");
    }

    private String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeRole(String role) {
        return role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
    }
}
