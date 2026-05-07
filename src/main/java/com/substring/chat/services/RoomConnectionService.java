package com.substring.chat.services;

import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class RoomConnectionService {

    private final Map<String, Map<String, Set<String>>> roomUserSessions = new ConcurrentHashMap<>();
    private final Map<String, PresenceRecord> sessionPresence = new ConcurrentHashMap<>();

    public Set<String> connectUser(String roomId, String email, String sessionId) {
        if (roomId == null || roomId.isBlank() || email == null || email.isBlank() || sessionId == null || sessionId.isBlank()) {
            return Collections.emptySet();
        }

        roomUserSessions
                .computeIfAbsent(roomId, key -> new ConcurrentHashMap<>())
                .computeIfAbsent(email, key -> ConcurrentHashMap.newKeySet())
                .add(sessionId);

        sessionPresence.put(sessionId, new PresenceRecord(roomId, email));

        return getUsersInRoom(roomId);
    }

    public PresenceSnapshot disconnectSession(String sessionId) {
        PresenceRecord record = sessionPresence.remove(sessionId);
        if (record == null) {
            return null;
        }

        Map<String, Set<String>> userSessions = roomUserSessions.get(record.roomId());
        if (userSessions == null) {
            return new PresenceSnapshot(record.roomId(), Collections.emptySet());
        }

        Set<String> sessions = userSessions.get(record.email());
        if (sessions != null) {
            sessions.remove(sessionId);
            if (sessions.isEmpty()) {
                userSessions.remove(record.email());
            }
        }

        if (userSessions.isEmpty()) {
            roomUserSessions.remove(record.roomId());
        }

        return new PresenceSnapshot(record.roomId(), getUsersInRoom(record.roomId()));
    }

    public Set<String> getUsersInRoom(String roomId) {
        Map<String, Set<String>> users = roomUserSessions.get(roomId);
        if (users == null) {
            return Collections.emptySet();
        }

        return Set.copyOf(users.keySet());
    }

    public record PresenceSnapshot(String roomId, Set<String> users) {
    }

    private record PresenceRecord(String roomId, String email) {
    }
}
