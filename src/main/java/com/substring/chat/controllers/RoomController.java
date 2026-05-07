package com.substring.chat.controllers;

import com.substring.chat.entities.ModerationAlert;
import com.substring.chat.entities.Message;
import com.substring.chat.entities.Room;
import com.substring.chat.entities.User;
import com.substring.chat.playload.RoomMemberResponse;
import com.substring.chat.playload.SocketEventPayload;
import com.substring.chat.repositories.RoomRepository;
import com.substring.chat.repositories.UserRepository;
import com.substring.chat.services.SessionAuthService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@RestController
@RequestMapping("/api/v1/rooms")
@CrossOrigin(originPatterns = {
        "http://localhost:5173",
        "https://front-chat-vert.vercel.app",
        "https://*.vercel.app"
})
public class RoomController {

    private final RoomRepository roomRepository;
    private final UserRepository userRepository;
    private final SessionAuthService sessionAuthService;
    private final SimpMessagingTemplate template;

    public RoomController(RoomRepository roomRepository,
                          UserRepository userRepository,
                          SessionAuthService sessionAuthService,
                          SimpMessagingTemplate template) {
        this.roomRepository = roomRepository;
        this.userRepository = userRepository;
        this.sessionAuthService = sessionAuthService;
        this.template = template;
    }

    @PostMapping("/create")
    public ResponseEntity<?> createRoom(@RequestBody Map<String, String> data) {

        String teacherEmail = normalizeEmail(data.get("email"));
        String roomName = safeText(data.get("roomName"));
        String sessionToken = safeText(data.get("sessionToken"));

        User teacher = sessionAuthService.requireAuthenticatedUser(teacherEmail, sessionToken);

        if (!"TEACHER".equalsIgnoreCase(teacher.getRole())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body("Only teachers can create class");
        }

        if (roomName.isBlank()) {
            return ResponseEntity.badRequest().body("Class name is required");
        }

        Room room = new Room();
        room.setRoomId(generateRoomCode(roomName));
        room.setRoomName(roomName);
        room.setTeacherEmail(teacherEmail);
        room.setStudents(new ArrayList<>());
        room.setAllowedStudents(new ArrayList<>());
        room.setPendingStudents(new ArrayList<>());
        room.setMessages(new ArrayList<>());
        room.setPrivateMessages(new ArrayList<>());
        room.setBlockedStudents(new ArrayList<>());
        room.setModerationAlerts(new ArrayList<>());
        room.setActive(true);
        room.setMeetingActive(false);
        room.setMeetingLink(null);

        roomRepository.save(room);

        return ResponseEntity.status(HttpStatus.CREATED).body(room);
    }

    @GetMapping("/{roomId}")
    public ResponseEntity<?> getRoom(@PathVariable String roomId,
                                     @RequestHeader(value = "X-User-Email", required = false) String requesterEmail,
                                     @RequestHeader(value = "X-Session-Token", required = false) String sessionToken) {

        User requester = sessionAuthService.requireAuthenticatedUser(requesterEmail, sessionToken);
        Room room = getRoomOrThrow(roomId);

        if (!canAccessRoomMetadata(room, requester.getEmail())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied");
        }

        return ResponseEntity.ok(room);
    }

    @PostMapping("/join")
    public ResponseEntity<?> joinRoom(@RequestBody Map<String, String> data) {

        String roomId = safeText(data.get("roomId"));
        String email = normalizeEmail(data.get("email"));
        String sessionToken = safeText(data.get("sessionToken"));

        User user = sessionAuthService.requireAuthenticatedUser(email, sessionToken);
        Room room = getRoomOrThrow(roomId);

        initializeRoomCollections(room);

        if (containsEmail(room.getBlockedStudents(), email)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body("You are blocked from this class");
        }

        if (normalizeEmail(room.getTeacherEmail()).equals(email)) {
            return ResponseEntity.ok(room);
        }

        if (!"STUDENT".equalsIgnoreCase(user.getRole())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body("Only students can join classes");
        }

        if (containsEmail(room.getStudents(), email)) {
            return ResponseEntity.ok(room);
        }

        if (containsEmail(room.getAllowedStudents(), email)) {
            room.getPendingStudents().removeIf(candidate -> email.equals(normalizeEmail(candidate)));
            room.getStudents().add(email);
            roomRepository.save(room);
            return ResponseEntity.ok(room);
        }

        if (!containsEmail(room.getPendingStudents(), email)) {
            room.getPendingStudents().add(email);
            roomRepository.save(room);
            publishPendingJoinRequest(room, user);
        }

        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                "status", "PENDING_APPROVAL",
                "message", "Join request sent to the teacher. Ask them to approve it.",
                "roomId", room.getRoomId(),
                "roomName", room.getRoomName()
        ));
    }

    @PostMapping("/addStudent")
    public ResponseEntity<?> addStudent(@RequestBody Map<String, String> data) {

        String roomId = safeText(data.get("roomId"));
        String teacherEmail = normalizeEmail(data.get("teacherEmail"));
        String studentEmail = normalizeEmail(data.get("studentEmail"));
        String sessionToken = safeText(data.get("sessionToken"));

        Room room = getRoomOrThrow(roomId);
        ensureTeacherAccess(room, teacherEmail, sessionToken);

        initializeRoomCollections(room);

        if (!containsEmail(room.getAllowedStudents(), studentEmail)) {
            room.getAllowedStudents().add(studentEmail);
        }

        room.getBlockedStudents().removeIf(email -> Objects.equals(normalizeEmail(email), studentEmail));
        room.getPendingStudents().removeIf(email -> Objects.equals(normalizeEmail(email), studentEmail));

        if (!containsEmail(room.getStudents(), studentEmail)) {
            room.getStudents().add(studentEmail);
        }

        roomRepository.save(room);
        publishJoinDecision(room, studentEmail, true, false);

        return ResponseEntity.ok("Student added successfully");
    }

    @PostMapping("/approve-request")
    public ResponseEntity<?> approveStudentRequest(@RequestBody Map<String, String> data) {

        String roomId = safeText(data.get("roomId"));
        String teacherEmail = normalizeEmail(data.get("teacherEmail"));
        String studentEmail = normalizeEmail(data.get("studentEmail"));
        String sessionToken = safeText(data.get("sessionToken"));

        Room room = getRoomOrThrow(roomId);
        ensureTeacherAccess(room, teacherEmail, sessionToken);
        initializeRoomCollections(room);

        if (!containsEmail(room.getPendingStudents(), studentEmail)) {
            return ResponseEntity.badRequest().body("No pending request found for this student");
        }

        room.getPendingStudents().removeIf(email -> Objects.equals(normalizeEmail(email), studentEmail));
        if (!containsEmail(room.getAllowedStudents(), studentEmail)) {
            room.getAllowedStudents().add(studentEmail);
        }
        if (!containsEmail(room.getStudents(), studentEmail)) {
            room.getStudents().add(studentEmail);
        }

        roomRepository.save(room);
        publishJoinDecision(room, studentEmail, true, true);
        return ResponseEntity.ok("Student approved");
    }

    @PostMapping("/reject-request")
    public ResponseEntity<?> rejectStudentRequest(@RequestBody Map<String, String> data) {

        String roomId = safeText(data.get("roomId"));
        String teacherEmail = normalizeEmail(data.get("teacherEmail"));
        String studentEmail = normalizeEmail(data.get("studentEmail"));
        String sessionToken = safeText(data.get("sessionToken"));

        Room room = getRoomOrThrow(roomId);
        ensureTeacherAccess(room, teacherEmail, sessionToken);
        initializeRoomCollections(room);

        room.getPendingStudents().removeIf(email -> Objects.equals(normalizeEmail(email), studentEmail));
        roomRepository.save(room);
        publishJoinDecision(room, studentEmail, false, true);
        return ResponseEntity.ok("Join request rejected");
    }

    @PostMapping("/activate")
    public ResponseEntity<?> activateStudent(@RequestBody Map<String, String> data) {

        String roomId = safeText(data.get("roomId"));
        String teacherEmail = normalizeEmail(data.get("teacherEmail"));
        String studentEmail = normalizeEmail(data.get("studentEmail"));
        String sessionToken = safeText(data.get("sessionToken"));

        Room room = getRoomOrThrow(roomId);
        ensureTeacherAccess(room, teacherEmail, sessionToken);

        User student = userRepository.findByEmail(studentEmail).orElse(null);
        if (student == null) {
            return ResponseEntity.badRequest().body("Student not found");
        }

        initializeRoomCollections(room);

        room.getBlockedStudents().removeIf(email -> Objects.equals(normalizeEmail(email), studentEmail));
        if (!containsEmail(room.getAllowedStudents(), studentEmail)) {
            room.getAllowedStudents().add(studentEmail);
        }
        if (!containsEmail(room.getStudents(), studentEmail)) {
            room.getStudents().add(studentEmail);
        }

        student.setBlocked(false);

        userRepository.save(student);
        roomRepository.save(room);
        publishRoomBlockEvent(room, teacherEmail, studentEmail, false);

        return ResponseEntity.ok("Student activated successfully in this class");
    }

    @PostMapping("/block")
    public ResponseEntity<?> blockStudent(@RequestBody Map<String, String> data) {

        String roomId = safeText(data.get("roomId"));
        String teacherEmail = normalizeEmail(data.get("teacherEmail"));
        String studentEmail = normalizeEmail(data.get("studentEmail"));
        String sessionToken = safeText(data.get("sessionToken"));

        Room room = getRoomOrThrow(roomId);
        ensureTeacherAccess(room, teacherEmail, sessionToken);

        User student = userRepository.findByEmail(studentEmail).orElse(null);
        if (student == null) {
            return ResponseEntity.badRequest().body("Student not found");
        }

        initializeRoomCollections(room);

        if (!containsEmail(room.getBlockedStudents(), studentEmail)) {
            room.getBlockedStudents().add(studentEmail);
        }

        room.getStudents().removeIf(email -> Objects.equals(normalizeEmail(email), studentEmail));
        room.getPendingStudents().removeIf(email -> Objects.equals(normalizeEmail(email), studentEmail));

        if (room.getModerationAlerts() != null) {
            room.getModerationAlerts().stream()
                    .filter(alert -> studentEmail.equalsIgnoreCase(alert.getSenderEmail()))
                    .forEach(alert -> alert.setResolved(true));
        }

        student.setBlocked(true);

        userRepository.save(student);
        roomRepository.save(room);
        publishRoomBlockEvent(room, teacherEmail, studentEmail, true);

        return ResponseEntity.ok("Student blocked successfully in this class");
    }

    @PostMapping("/resolve-alert")
    public ResponseEntity<?> resolveModerationAlert(@RequestBody Map<String, String> data) {
        String roomId = safeText(data.get("roomId"));
        String teacherEmail = normalizeEmail(data.get("teacherEmail"));
        String alertId = safeText(data.get("alertId"));
        String sessionToken = safeText(data.get("sessionToken"));

        Room room = getRoomOrThrow(roomId);
        ensureTeacherAccess(room, teacherEmail, sessionToken);
        initializeRoomCollections(room);

        boolean updated = false;
        for (ModerationAlert alert : room.getModerationAlerts()) {
            if (Objects.equals(alert.getId(), alertId)) {
                alert.setResolved(true);
                updated = true;
                break;
            }
        }

        if (!updated) {
            return ResponseEntity.badRequest().body("Moderation alert not found");
        }

        roomRepository.save(room);
        return ResponseEntity.ok("Moderation alert dismissed");
    }

    @GetMapping("/teacher/{email}")
    public ResponseEntity<?> getTeacherClasses(@PathVariable String email,
                                               @RequestHeader(value = "X-User-Email", required = false) String requesterEmail,
                                               @RequestHeader(value = "X-Session-Token", required = false) String sessionToken) {

        User requester = requireSelfSession(email, requesterEmail, sessionToken);

        if (!"TEACHER".equalsIgnoreCase(requester.getRole())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body("Access denied");
        }

        List<Room> rooms = roomRepository.findByTeacherEmail(normalizeEmail(email));

        return ResponseEntity.ok(rooms);
    }

    @GetMapping("/student/{email}")
    public ResponseEntity<?> getStudentClasses(@PathVariable String email,
                                               @RequestHeader(value = "X-User-Email", required = false) String requesterEmail,
                                               @RequestHeader(value = "X-Session-Token", required = false) String sessionToken) {

        User requester = requireSelfSession(email, requesterEmail, sessionToken);

        if (!"STUDENT".equalsIgnoreCase(requester.getRole())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied");
        }

        String normalizedEmail = normalizeEmail(email);

        List<Room> rooms = roomRepository.findAll()
                .stream()
                .filter(r -> containsEmail(r.getStudents(), normalizedEmail))
                .collect(Collectors.toList());

        return ResponseEntity.ok(rooms);
    }

    @GetMapping("/{roomId}/messages")
    public ResponseEntity<?> getMessages(@PathVariable String roomId,
                                         @RequestHeader(value = "X-User-Email", required = false) String requesterEmail,
                                         @RequestHeader(value = "X-Session-Token", required = false) String sessionToken) {

        User requester = sessionAuthService.requireAuthenticatedUser(requesterEmail, sessionToken);
        Room room = getRoomOrThrow(roomId);

        if (!canAccessLiveRoom(room, requester.getEmail())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied");
        }

        initializeRoomCollections(room);
        return ResponseEntity.ok(room.getMessages());
    }

    @GetMapping("/{roomId}/private-messages")
    public ResponseEntity<?> getPrivateMessages(@PathVariable String roomId,
                                                @RequestParam String userEmail,
                                                @RequestParam String peerEmail,
                                                @RequestHeader(value = "X-User-Email", required = false) String requesterEmail,
                                                @RequestHeader(value = "X-Session-Token", required = false) String sessionToken) {

        User requester = requireSelfSession(userEmail, requesterEmail, sessionToken);
        String normalizedUserEmail = normalizeEmail(requester.getEmail());
        String normalizedPeerEmail = normalizeEmail(peerEmail);

        Room room = getRoomOrThrow(roomId);
        initializeRoomCollections(room);

        boolean isTeacher = normalizeEmail(room.getTeacherEmail()).equals(normalizedUserEmail);
        boolean isTeacherPeer = normalizeEmail(room.getTeacherEmail()).equals(normalizedPeerEmail);
        boolean validParticipantPair = (isTeacher && containsEmail(room.getStudents(), normalizedPeerEmail))
                || (isTeacherPeer && containsEmail(room.getStudents(), normalizedUserEmail));

        if (!validParticipantPair) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body("Private messaging is only allowed between the teacher and active class students");
        }

        List<Message> privateMessages = room.getPrivateMessages().stream()
                .filter(message -> sameConversation(message, normalizedUserEmail, normalizedPeerEmail))
                .collect(Collectors.toList());

        return ResponseEntity.ok(privateMessages);
    }

    @GetMapping("/{roomId}/members")
    public ResponseEntity<?> getRoomMembers(@PathVariable String roomId,
                                            @RequestHeader(value = "X-User-Email", required = false) String requesterEmail,
                                            @RequestHeader(value = "X-Session-Token", required = false) String sessionToken) {

        User requester = sessionAuthService.requireAuthenticatedUser(requesterEmail, sessionToken);
        Room room = getRoomOrThrow(roomId);

        if (!canAccessLiveRoom(room, requester.getEmail())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied");
        }

        initializeRoomCollections(room);
        return ResponseEntity.ok(buildMemberResponses(room));
    }

    @GetMapping("/{roomId}/pending")
    public ResponseEntity<?> getPendingRequests(@PathVariable String roomId,
                                                @RequestHeader(value = "X-User-Email", required = false) String requesterEmail,
                                                @RequestHeader(value = "X-Session-Token", required = false) String sessionToken) {

        User requester = sessionAuthService.requireAuthenticatedUser(requesterEmail, sessionToken);
        Room room = getRoomOrThrow(roomId);

        if (!normalizeEmail(room.getTeacherEmail()).equals(normalizeEmail(requester.getEmail()))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Only the class teacher can view pending requests");
        }

        initializeRoomCollections(room);
        return ResponseEntity.ok(buildPendingResponses(room));
    }

    private List<RoomMemberResponse> buildMemberResponses(Room room) {
        List<RoomMemberResponse> responses = new ArrayList<>();

        for (String email : room.getStudents()) {
            responses.add(toMemberResponse(email, false, "ACTIVE"));
        }

        for (String email : room.getBlockedStudents()) {
            if (responses.stream().noneMatch(item -> normalizeEmail(item.getEmail()).equals(normalizeEmail(email)))) {
                responses.add(toMemberResponse(email, true, "BLOCKED"));
            }
        }

        return responses;
    }

    private List<RoomMemberResponse> buildPendingResponses(Room room) {
        return room.getPendingStudents().stream()
                .map(email -> toMemberResponse(email, false, "PENDING"))
                .collect(Collectors.toList());
    }

    private RoomMemberResponse toMemberResponse(String email, boolean blocked, String status) {
        User user = userRepository.findByEmail(normalizeEmail(email)).orElse(null);
        return RoomMemberResponse.builder()
                .email(normalizeEmail(email))
                .name(user != null && user.getUserName() != null && !user.getUserName().isBlank()
                        ? user.getUserName().trim()
                        : normalizeEmail(email))
                .role(user != null ? user.getRole() : "STUDENT")
                .blocked(blocked)
                .status(status)
                .build();
    }

    private void publishPendingJoinRequest(Room room, User student) {
        SocketEventPayload payload = SocketEventPayload.builder()
                .type("ROOM_JOIN_REQUESTED")
                .roomId(room.getRoomId())
                .roomName(room.getRoomName())
                .senderEmail(student.getEmail())
                .studentEmail(student.getEmail())
                .title("Join request")
                .message((student.getUserName() == null || student.getUserName().isBlank()
                        ? student.getEmail()
                        : student.getUserName()) + " requested to join " + room.getRoomName())
                .build();

        template.convertAndSend("/topic/room-requests/" + room.getRoomId(), payload);
        template.convertAndSend("/topic/notifications/" + topicKey(room.getTeacherEmail()), payload);
    }

    private void publishJoinDecision(Room room, String studentEmail, boolean approved, boolean fromPendingRequest) {
        SocketEventPayload payload = SocketEventPayload.builder()
                .type(approved ? "ROOM_JOIN_APPROVED" : "ROOM_JOIN_REJECTED")
                .roomId(room.getRoomId())
                .roomName(room.getRoomName())
                .studentEmail(studentEmail)
                .title(approved ? "Join approved" : "Join rejected")
                .message(approved
                        ? "Your join request for " + room.getRoomName() + " was approved."
                        : "Your join request for " + room.getRoomName() + " was rejected.")
                .build();

        template.convertAndSend("/topic/notifications/" + topicKey(studentEmail), payload);

        if (fromPendingRequest) {
            template.convertAndSend("/topic/room-requests/" + room.getRoomId(), payload);
        }
    }

    private void publishRoomBlockEvent(Room room, String actorEmail, String studentEmail, boolean blocked) {
        SocketEventPayload roomEvent = SocketEventPayload.builder()
                .type(blocked ? "ROOM_MEMBER_BLOCKED" : "ROOM_MEMBER_UNBLOCKED")
                .roomId(room.getRoomId())
                .roomName(room.getRoomName())
                .senderEmail(actorEmail)
                .studentEmail(studentEmail)
                .blocked(blocked)
                .title(blocked ? "Student blocked" : "Student activated")
                .message(blocked
                        ? studentEmail + " was blocked in " + room.getRoomName()
                        : studentEmail + " was reactivated in " + room.getRoomName())
                .build();

        template.convertAndSend("/topic/room-events/" + room.getRoomId(), roomEvent);
        template.convertAndSend("/topic/notifications/" + topicKey(studentEmail), roomEvent);
        template.convertAndSend("/topic/notifications/" + topicKey(room.getTeacherEmail()), roomEvent);
    }

    private void ensureTeacherAccess(Room room, String teacherEmail, String sessionToken) {
        User teacher = sessionAuthService.requireAuthenticatedUser(teacherEmail, sessionToken);

        if (!"TEACHER".equalsIgnoreCase(teacher.getRole())) {
            throw new ResponseStatusException(FORBIDDEN, "Only teacher can perform this action");
        }

        if (!normalizeEmail(room.getTeacherEmail()).equals(normalizeEmail(teacher.getEmail()))) {
            throw new ResponseStatusException(FORBIDDEN, "Only class teacher can perform this action");
        }
    }

    private User requireSelfSession(String email, String requesterEmail, String sessionToken) {
        String normalizedPathEmail = normalizeEmail(email);
        String normalizedRequesterEmail = normalizeEmail(requesterEmail);

        if (!normalizedPathEmail.equals(normalizedRequesterEmail)) {
            throw new ResponseStatusException(UNAUTHORIZED, "Session email mismatch");
        }

        return sessionAuthService.requireAuthenticatedUser(requesterEmail, sessionToken);
    }

    private boolean canAccessRoomMetadata(Room room, String email) {
        String normalizedEmail = normalizeEmail(email);
        return normalizeEmail(room.getTeacherEmail()).equals(normalizedEmail)
                || containsEmail(room.getStudents(), normalizedEmail)
                || containsEmail(room.getBlockedStudents(), normalizedEmail)
                || containsEmail(room.getPendingStudents(), normalizedEmail);
    }

    private boolean canAccessLiveRoom(Room room, String email) {
        String normalizedEmail = normalizeEmail(email);
        return normalizeEmail(room.getTeacherEmail()).equals(normalizedEmail)
                || containsEmail(room.getStudents(), normalizedEmail);
    }

    private Room getRoomOrThrow(String roomId) {
        return roomRepository.findByRoomId(roomId)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Room not found"));
    }

    private void initializeRoomCollections(Room room) {
        if (room.getStudents() == null) {
            room.setStudents(new ArrayList<>());
        }

        if (room.getAllowedStudents() == null) {
            room.setAllowedStudents(new ArrayList<>());
        }

        if (room.getPendingStudents() == null) {
            room.setPendingStudents(new ArrayList<>());
        }

        if (room.getBlockedStudents() == null) {
            room.setBlockedStudents(new ArrayList<>());
        }

        if (room.getMessages() == null) {
            room.setMessages(new ArrayList<>());
        }

        if (room.getPrivateMessages() == null) {
            room.setPrivateMessages(new ArrayList<>());
        }

        if (room.getModerationAlerts() == null) {
            room.setModerationAlerts(new ArrayList<>());
        }
    }

    private boolean containsEmail(List<String> emails, String email) {
        if (emails == null || email == null) {
            return false;
        }

        String normalizedEmail = normalizeEmail(email);
        return emails.stream()
                .filter(Objects::nonNull)
                .map(this::normalizeEmail)
                .anyMatch(normalizedEmail::equals);
    }

    private boolean sameConversation(Message message, String userEmail, String peerEmail) {
        String sender = normalizeEmail(message.getSender());
        String recipient = normalizeEmail(message.getRecipient());

        return (sender.equals(userEmail) && recipient.equals(peerEmail))
                || (sender.equals(peerEmail) && recipient.equals(userEmail));
    }

    private String generateRoomCode(String roomName) {
        String prefix = roomName == null ? "" : roomName.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        if (prefix.isBlank()) {
            prefix = "CLASS";
        }

        prefix = prefix.length() > 6 ? prefix.substring(0, 6) : prefix;

        String roomCode;
        do {
            roomCode = prefix + "-" + randomAlphaNumeric(6);
        } while (roomRepository.existsByRoomId(roomCode));

        return roomCode;
    }

    private String randomAlphaNumeric(int length) {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder builder = new StringBuilder(length);
        ThreadLocalRandom random = ThreadLocalRandom.current();

        for (int index = 0; index < length; index++) {
            builder.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }

        return builder.toString();
    }

    private String normalizeEmail(String email) {
        return sessionAuthService.normalizeEmail(email);
    }

    private String topicKey(String email) {
        return normalizeEmail(email).replaceAll("[^a-z0-9]", "_");
    }

    private String safeText(String value) {
        return value == null ? "" : value.trim();
    }
}
