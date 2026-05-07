package com.substring.chat.controllers;

import com.substring.chat.entities.Message;
import com.substring.chat.entities.Room;
import com.substring.chat.entities.User;
import com.substring.chat.playload.DeleteRequest;
import com.substring.chat.playload.EditRequest;
import com.substring.chat.playload.MessageRequest;
import com.substring.chat.playload.SocketEventPayload;
import com.substring.chat.repositories.RoomRepository;
import com.substring.chat.repositories.UserRepository;
import com.substring.chat.services.EmailService;
import com.substring.chat.services.ModerationService;
import com.substring.chat.services.RoomConnectionService;
import com.substring.chat.services.SessionAuthService;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Controller
public class ChatController {

    private final RoomRepository roomRepository;
    private final UserRepository userRepository;
    private final SimpMessagingTemplate template;
    private final EmailService emailService;
    private final ModerationService moderationService;
    private final SessionAuthService sessionAuthService;
    private final RoomConnectionService roomConnectionService;

    public ChatController(RoomRepository roomRepository,
                          UserRepository userRepository,
                          SimpMessagingTemplate template,
                          EmailService emailService,
                          ModerationService moderationService,
                          SessionAuthService sessionAuthService,
                          RoomConnectionService roomConnectionService) {
        this.roomRepository = roomRepository;
        this.userRepository = userRepository;
        this.template = template;
        this.emailService = emailService;
        this.moderationService = moderationService;
        this.sessionAuthService = sessionAuthService;
        this.roomConnectionService = roomConnectionService;
    }

    @MessageMapping("/sendMessage/{roomId}")
    public void sendMessage(@DestinationVariable String roomId,
                            MessageRequest request) {

        Room room = getRoom(roomId);
        User sender = sessionAuthService.requireAuthenticatedUser(request.getSender(), request.getSessionToken());

        initializeRoomCollections(room);
        assertCanParticipate(room, sender);

        boolean isPrivate = request.isPrivateMessage() || hasText(request.getRecipient());

        if (isPrivate) {
            handlePrivateMessage(room, sender, request);
            return;
        }

        Message message = buildMessage(request, null, false);
        room.getMessages().add(message);
        maybePublishModerationAlert(room, sender, message);

        roomRepository.save(room);
        template.convertAndSend("/topic/room/" + roomId, message);
    }

    @MessageMapping("/startMeeting/{roomId}")
    public void startMeeting(@DestinationVariable String roomId,
                             Map<String, Object> payload) {

        String teacherEmail = normalizeEmail(asString(payload.get("email")));
        String sessionToken = asString(payload.get("sessionToken"));
        User teacher = sessionAuthService.requireAuthenticatedUser(teacherEmail, sessionToken);
        Room room = getRoom(roomId);

        if (!"TEACHER".equalsIgnoreCase(teacher.getRole())
                || !normalizeEmail(room.getTeacherEmail()).equals(teacherEmail)) {
            throw new RuntimeException("Only teacher can start meeting");
        }

        String link = hasText(room.getMeetingLink())
                ? room.getMeetingLink()
                : "https://meet.jit.si/" + roomId + "-" + System.currentTimeMillis();

        room.setMeetingActive(true);
        room.setMeetingLink(link);
        roomRepository.save(room);

        if (room.getStudents() != null) {
            for (String studentEmail : room.getStudents()) {
                emailService.sendMeetingInvite(studentEmail, room.getRoomName(), link);
            }
        }

        template.convertAndSend("/topic/meeting/" + roomId, link);
    }

    @MessageMapping("/stopMeeting/{roomId}")
    public void stopMeeting(@DestinationVariable String roomId,
                            Map<String, Object> payload) {

        String teacherEmail = normalizeEmail(asString(payload.get("email")));
        String sessionToken = asString(payload.get("sessionToken"));
        User teacher = sessionAuthService.requireAuthenticatedUser(teacherEmail, sessionToken);
        Room room = getRoom(roomId);

        if (!"TEACHER".equalsIgnoreCase(teacher.getRole())
                || !normalizeEmail(room.getTeacherEmail()).equals(teacherEmail)) {
            throw new RuntimeException("Only teacher can stop meeting");
        }

        room.setMeetingActive(false);
        room.setMeetingLink(null);
        roomRepository.save(room);
        template.convertAndSend("/topic/meeting/" + roomId, "ENDED");
    }

    @MessageMapping("/edit/{roomId}")
    public void edit(@DestinationVariable String roomId,
                     EditRequest req) {

        User requester = sessionAuthService.requireAuthenticatedUser(req.getUserEmail(), req.getSessionToken());
        Room room = getRoom(roomId);
        initializeRoomCollections(room);

        Message roomMessage = findMessage(room.getMessages(), req.getMessageId());
        if (roomMessage != null) {
            assertMessageOwner(roomMessage, requester.getEmail());
            roomMessage.setContent(req.getContent());
            roomMessage.setEdited(true);
            roomRepository.save(room);
            template.convertAndSend("/topic/edit/" + roomId, roomMessage);
            return;
        }

        Message privateMessage = findMessage(room.getPrivateMessages(), req.getMessageId());
        if (privateMessage != null) {
            assertMessageOwner(privateMessage, requester.getEmail());
            privateMessage.setContent(req.getContent());
            privateMessage.setEdited(true);
            roomRepository.save(room);
            notifyPrivateParticipants(room, privateMessage, "PRIVATE_MESSAGE_UPDATED",
                    "Private message updated", "A private message was edited.");
            return;
        }

        throw new RuntimeException("Message not found");
    }

    @MessageMapping("/delete/{roomId}")
    public void delete(@DestinationVariable String roomId,
                       DeleteRequest request) {

        User requester = sessionAuthService.requireAuthenticatedUser(request.getUserEmail(), request.getSessionToken());
        Room room = getRoom(roomId);
        initializeRoomCollections(room);

        Message roomMessage = findMessage(room.getMessages(), request.getMessageId());
        if (roomMessage != null) {
            assertMessageOwner(roomMessage, requester.getEmail());
            room.getMessages().removeIf(m -> Objects.equals(m.getId(), request.getMessageId()));
            roomRepository.save(room);
            template.convertAndSend("/topic/delete/" + roomId, request.getMessageId());
            return;
        }

        Message privateMessage = findMessage(room.getPrivateMessages(), request.getMessageId());
        if (privateMessage != null) {
            assertMessageOwner(privateMessage, requester.getEmail());
            room.getPrivateMessages().removeIf(m -> Objects.equals(m.getId(), request.getMessageId()));
            roomRepository.save(room);
            notifyPrivateParticipants(room, privateMessage, "PRIVATE_MESSAGE_DELETED",
                    "Private message deleted", "A private message was removed.");
            return;
        }

        throw new RuntimeException("Message not found");
    }

    @MessageMapping("/typing/{roomId}")
    public void typing(@DestinationVariable String roomId,
                       Map<String, Object> payload) {
        String userEmail = normalizeEmail(asString(payload.get("user")));
        String sessionToken = asString(payload.get("sessionToken"));

        User user = sessionAuthService.requireAuthenticatedUser(userEmail, sessionToken);
        Room room = getRoom(roomId);
        assertCanParticipate(room, user);

        template.convertAndSend("/topic/typing/" + roomId, Map.of(
                "user", userEmail,
                "typing", asBoolean(payload.get("typing"))
        ));
    }

    @MessageMapping("/privateTyping/{roomId}")
    public void privateTyping(@DestinationVariable String roomId,
                              Map<String, Object> payload) {

        Room room = getRoom(roomId);

        String senderEmail = normalizeEmail(asString(payload.get("sender")));
        String recipientEmail = normalizeEmail(asString(payload.get("recipient")));
        String sessionToken = asString(payload.get("sessionToken"));
        boolean typing = asBoolean(payload.get("typing"));

        sessionAuthService.requireAuthenticatedUser(senderEmail, sessionToken);
        validatePrivateParticipants(room, senderEmail, recipientEmail);

        SocketEventPayload event = SocketEventPayload.builder()
                .type("PRIVATE_TYPING")
                .roomId(roomId)
                .senderEmail(senderEmail)
                .recipientEmail(recipientEmail)
                .peerEmail(senderEmail)
                .typing(typing)
                .build();

        template.convertAndSend("/topic/notifications/" + topicKey(recipientEmail), event);
    }

    @MessageMapping("/join/{roomId}")
    public void join(@DestinationVariable String roomId,
                     Map<String, Object> payload,
                     SimpMessageHeaderAccessor headerAccessor) {

        String email = normalizeEmail(asString(payload.get("email")));
        String sessionToken = asString(payload.get("sessionToken"));
        String sessionId = headerAccessor.getSessionId();

        User user = sessionAuthService.requireAuthenticatedUser(email, sessionToken);
        Room room = getRoom(roomId);
        assertCanParticipate(room, user);

        template.convertAndSend(
                "/topic/online/" + roomId,
                roomConnectionService.connectUser(roomId, email, sessionId)
        );
    }

    @MessageMapping("/seen/{roomId}")
    public void seen(@DestinationVariable String roomId,
                     Map<String, Object> payload) {

        String userEmail = normalizeEmail(asString(payload.get("user")));
        String sessionToken = asString(payload.get("sessionToken"));
        sessionAuthService.requireAuthenticatedUser(userEmail, sessionToken);

        Room room = getRoom(roomId);
        initializeRoomCollections(room);

        String messageId = asString(payload.get("messageId"));

        Message roomMessage = findMessage(room.getMessages(), messageId);
        if (roomMessage != null) {
            if (!canAccessLiveRoom(room, userEmail)) {
                throw new RuntimeException("Access denied");
            }

            roomMessage.setSeen(true);
            roomRepository.save(room);
            template.convertAndSend("/topic/seen/" + roomId, Map.of(
                    "messageId", messageId,
                    "user", userEmail
            ));
            return;
        }

        Message privateMessage = findMessage(room.getPrivateMessages(), messageId);
        if (privateMessage != null) {
            validatePrivateParticipants(room, privateMessage.getSender(), privateMessage.getRecipient());
            if (!isPrivateParticipant(privateMessage, userEmail)) {
                throw new RuntimeException("Access denied");
            }

            privateMessage.setSeen(true);
            roomRepository.save(room);

            SocketEventPayload event = SocketEventPayload.builder()
                    .type("PRIVATE_MESSAGE_SEEN")
                    .roomId(roomId)
                    .senderEmail(userEmail)
                    .recipientEmail(otherParticipant(privateMessage, userEmail))
                    .peerEmail(userEmail)
                    .messageId(messageId)
                    .chatMessage(privateMessage)
                    .build();

            template.convertAndSend("/topic/notifications/" + topicKey(privateMessage.getSender()), event);
            template.convertAndSend("/topic/notifications/" + topicKey(privateMessage.getRecipient()), event);
        }
    }

    @EventListener
    public void handleDisconnect(SessionDisconnectEvent event) {
        RoomConnectionService.PresenceSnapshot snapshot =
                roomConnectionService.disconnectSession(event.getSessionId());

        if (snapshot != null) {
            template.convertAndSend("/topic/online/" + snapshot.roomId(), snapshot.users());
        }
    }

    private void handlePrivateMessage(Room room, User sender, MessageRequest request) {
        initializeRoomCollections(room);

        String recipientEmail = normalizeEmail(request.getRecipient());
        User recipient = getUser(recipientEmail);

        validatePrivateParticipants(room, sender.getEmail(), recipient.getEmail());

        Message message = buildMessage(request, recipient.getEmail(), true);
        room.getPrivateMessages().add(message);
        maybePublishModerationAlert(room, sender, message);

        roomRepository.save(room);
        notifyPrivateParticipants(room, message, "PRIVATE_MESSAGE",
                "New private message",
                sender.getEmail() + " sent a private message.");
    }

    private void maybePublishModerationAlert(Room room, User sender, Message message) {
        if (!"TEXT".equalsIgnoreCase(message.getType())) {
            return;
        }

        moderationService.analyze(message.getContent(), sender).ifPresent(alert -> {
            room.getModerationAlerts().add(0, alert);

            template.convertAndSend("/topic/moderation/" + room.getRoomId(), alert);

            SocketEventPayload teacherNotification = SocketEventPayload.builder()
                    .type("MODERATION_ALERT")
                    .roomId(room.getRoomId())
                    .roomName(room.getRoomName())
                    .senderEmail(sender.getEmail())
                    .title("Moderation alert")
                    .message(alert.getReason())
                    .severity(alert.getSeverity())
                    .moderationAlert(alert)
                    .chatMessage(message)
                    .build();

            template.convertAndSend("/topic/notifications/" + topicKey(room.getTeacherEmail()), teacherNotification);

            if (!normalizeEmail(sender.getEmail()).equals(normalizeEmail(room.getTeacherEmail()))) {
                SocketEventPayload senderNotification = SocketEventPayload.builder()
                        .type("MODERATION_WARNING")
                        .roomId(room.getRoomId())
                        .roomName(room.getRoomName())
                        .senderEmail(sender.getEmail())
                        .title("Message flagged")
                        .message(alert.getReason())
                        .severity(alert.getSeverity())
                        .moderationAlert(alert)
                        .chatMessage(message)
                        .build();

                template.convertAndSend("/topic/notifications/" + topicKey(sender.getEmail()), senderNotification);
            }
        });
    }

    private void notifyPrivateParticipants(Room room, Message message, String type, String title, String body) {
        SocketEventPayload senderEvent = SocketEventPayload.builder()
                .type(type)
                .roomId(room.getRoomId())
                .roomName(room.getRoomName())
                .senderEmail(message.getSender())
                .recipientEmail(message.getRecipient())
                .peerEmail(message.getRecipient())
                .title(title)
                .message(body)
                .messageId(message.getId())
                .chatMessage(message)
                .build();

        SocketEventPayload recipientEvent = SocketEventPayload.builder()
                .type(type)
                .roomId(room.getRoomId())
                .roomName(room.getRoomName())
                .senderEmail(message.getSender())
                .recipientEmail(message.getRecipient())
                .peerEmail(message.getSender())
                .title(title)
                .message(body)
                .messageId(message.getId())
                .chatMessage(message)
                .build();

        template.convertAndSend("/topic/notifications/" + topicKey(message.getSender()), senderEvent);
        template.convertAndSend("/topic/notifications/" + topicKey(message.getRecipient()), recipientEvent);
    }

    private void validatePrivateParticipants(Room room, String senderEmail, String recipientEmail) {
        String normalizedTeacher = normalizeEmail(room.getTeacherEmail());
        String normalizedSender = normalizeEmail(senderEmail);
        String normalizedRecipient = normalizeEmail(recipientEmail);

        boolean teacherToStudent = normalizedTeacher.equals(normalizedSender)
                && containsEmail(room.getStudents(), normalizedRecipient);
        boolean studentToTeacher = normalizedTeacher.equals(normalizedRecipient)
                && containsEmail(room.getStudents(), normalizedSender);

        if (!(teacherToStudent || studentToTeacher)) {
            throw new RuntimeException("Private messaging is only allowed between the teacher and active class students");
        }
    }

    private void assertCanParticipate(Room room, User user) {
        initializeRoomCollections(room);

        if (!user.isVerified()) {
            throw new RuntimeException("Verify your email first");
        }

        if (normalizeEmail(room.getTeacherEmail()).equals(normalizeEmail(user.getEmail()))) {
            return;
        }

        if (containsEmail(room.getBlockedStudents(), user.getEmail())) {
            throw new RuntimeException("Blocked from this class");
        }

        if (!containsEmail(room.getStudents(), user.getEmail())) {
            throw new RuntimeException("You are not approved for this class yet");
        }
    }

    private void assertMessageOwner(Message message, String requesterEmail) {
        if (!normalizeEmail(message.getSender()).equals(normalizeEmail(requesterEmail))) {
            throw new RuntimeException("You can only modify your own messages");
        }
    }

    private Message buildMessage(MessageRequest request, String recipient, boolean isPrivate) {
        Message message = new Message();
        message.setId(UUID.randomUUID().toString());
        message.setSender(normalizeEmail(request.getSender()));
        message.setRecipient(hasText(recipient) ? normalizeEmail(recipient) : null);
        message.setPrivateMessage(isPrivate);
        message.setContent(request.getContent());
        message.setType(hasText(request.getType()) ? request.getType() : "TEXT");
        message.setFileUrl(request.getFileUrl());
        message.setReplyTo(request.getReplyTo());
        message.setTimeStamp(LocalDateTime.now());
        return message;
    }

    private void initializeRoomCollections(Room room) {
        if (room.getBlockedStudents() == null) {
            room.setBlockedStudents(new ArrayList<>());
        }

        if (room.getStudents() == null) {
            room.setStudents(new ArrayList<>());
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

    private Room getRoom(String roomId) {
        return roomRepository.findByRoomId(roomId)
                .orElseThrow(() -> new RuntimeException("Room not found"));
    }

    private User getUser(String email) {
        return userRepository.findByEmail(normalizeEmail(email))
                .orElseThrow(() -> new RuntimeException("User not found"));
    }

    private Message findMessage(List<Message> messages, String messageId) {
        if (messages == null || messageId == null) {
            return null;
        }

        return messages.stream()
                .filter(message -> Objects.equals(message.getId(), messageId))
                .findFirst()
                .orElse(null);
    }

    private String otherParticipant(Message message, String userEmail) {
        if (message == null) {
            return null;
        }

        String normalizedUser = normalizeEmail(userEmail);
        return normalizedUser.equals(normalizeEmail(message.getSender()))
                ? message.getRecipient()
                : message.getSender();
    }

    private boolean canAccessLiveRoom(Room room, String email) {
        String normalizedEmail = normalizeEmail(email);
        return normalizedEmail.equals(normalizeEmail(room.getTeacherEmail()))
                || containsEmail(room.getStudents(), normalizedEmail);
    }

    private boolean isPrivateParticipant(Message message, String email) {
        String normalizedEmail = normalizeEmail(email);
        return normalizedEmail.equals(normalizeEmail(message.getSender()))
                || normalizedEmail.equals(normalizeEmail(message.getRecipient()));
    }

    private boolean containsEmail(List<String> emails, String targetEmail) {
        if (emails == null || targetEmail == null) {
            return false;
        }

        String normalizedTarget = normalizeEmail(targetEmail);
        return emails.stream()
                .filter(Objects::nonNull)
                .map(this::normalizeEmail)
                .anyMatch(normalizedTarget::equals);
    }

    private String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String topicKey(String email) {
        return normalizeEmail(email).replaceAll("[^a-z0-9]", "_");
    }

    private String asString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private boolean asBoolean(Object value) {
        if (value instanceof Boolean booleanValue) {
            return booleanValue;
        }

        return Boolean.parseBoolean(asString(value));
    }
}
