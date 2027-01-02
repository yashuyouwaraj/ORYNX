package com.orynx.orchestrator.notification;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tenant-scoped notifications with deduplication.
 * External Slack/webhook adapters provide at-least-once delivery (never claims exactly-once).
 */
@Service
public class NotificationService {

    public record NotificationItem(
            String notificationId,
            Long userId,
            Long orgRefId,
            String dedupKey,
            String severity,
            String title,
            String body,
            Long readAt,
            long createdAt
    ) {}

    private final Map<String, NotificationItem> store = new ConcurrentHashMap<>();
    private final Set<String> seenDedupKeys = ConcurrentHashMap.newKeySet();

    public NotificationItem emit(Long userId, Long orgRefId, String dedupKey, String severity, String title, String body) {
        if (dedupKey != null && !dedupKey.isBlank()) {
            String scoped = userId + ":" + dedupKey.trim();
            if (!seenDedupKeys.add(scoped)) {
                return store.values().stream()
                        .filter(n -> Objects.equals(n.userId(), userId) && dedupKey.trim().equals(n.dedupKey()))
                        .findFirst().orElse(null);
            }
        }
        String id = "ntf-" + UUID.randomUUID().toString().substring(0, 12);
        NotificationItem item = new NotificationItem(
                id, userId, orgRefId, dedupKey,
                severity != null ? severity.toUpperCase(Locale.ROOT) : "INFO",
                title, body, null, System.currentTimeMillis()
        );
        store.put(id, item);
        return item;
    }

    public List<NotificationItem> listForUser(Long userId) {
        requireUser(userId);
        return store.values().stream()
                .filter(n -> Objects.equals(n.userId(), userId))
                .sorted(Comparator.comparingLong(NotificationItem::createdAt).reversed())
                .toList();
    }

    public NotificationItem markRead(Long userId, String notificationId) {
        requireUser(userId);
        NotificationItem item = store.get(notificationId);
        if (item == null) {
            throw new NoSuchElementException("Notification not found: " + notificationId);
        }
        if (!Objects.equals(item.userId(), userId)) {
            throw new UnauthorizedException("Access denied for notification: " + notificationId);
        }
        NotificationItem updated = new NotificationItem(
                item.notificationId(), item.userId(), item.orgRefId(), item.dedupKey(),
                item.severity(), item.title(), item.body(), System.currentTimeMillis(), item.createdAt()
        );
        store.put(notificationId, updated);
        return updated;
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
    }
}
