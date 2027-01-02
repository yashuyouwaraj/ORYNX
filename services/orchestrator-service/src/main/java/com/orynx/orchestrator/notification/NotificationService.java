package com.orynx.orchestrator.notification;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Durable PostgreSQL-backed tenant-scoped notifications with multi-instance deduplication.
 * External Slack/webhook adapters provide at-least-once delivery (never claims exactly-once).
 */
@Service
@RequiredArgsConstructor
public class NotificationService {

    public record NotificationItem(
            String notificationId,
            Long userId,
            Long orgRefId,
            String dedupKey,
            String severity,
            String title,
            String body,
            String externalDeliveryStatus,
            Long readAt,
            long createdAt
    ) {}

    private final NotificationRepository notificationRepository;

    @Transactional
    public NotificationItem emit(Long userId, Long orgRefId, String dedupKey, String severity, String title, String body) {
        String normalizedDedup = (dedupKey != null && !dedupKey.isBlank()) ? dedupKey.trim() : null;
        if (normalizedDedup != null) {
            Optional<NotificationEntity> existing = notificationRepository.findByUserIdAndDedupKey(userId, normalizedDedup);
            if (existing.isPresent()) {
                return toItem(existing.get());
            }
        }
        String id = "ntf-" + UUID.randomUUID().toString().substring(0, 12);
        String safeSev = normalizeSeverity(severity);
        try {
            NotificationEntity saved = notificationRepository.saveAndFlush(NotificationEntity.builder()
                    .notificationId(id)
                    .userId(userId)
                    .orgRefId(orgRefId)
                    .dedupKey(normalizedDedup)
                    .severity(safeSev)
                    .title(title != null ? title : "")
                    .body(body != null ? body : "")
                    .externalDeliveryStatus("NONE")
                    .createdAt(System.currentTimeMillis())
                    .build());
            return toItem(saved);
        } catch (DataIntegrityViolationException ex) {
            if (normalizedDedup != null) {
                return notificationRepository.findByUserIdAndDedupKey(userId, normalizedDedup)
                        .map(NotificationService::toItem)
                        .orElseThrow(() -> ex);
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public List<NotificationItem> listForUser(Long userId) {
        requireUser(userId);
        return notificationRepository.findByUserIdOrderByCreatedAtDescIdDesc(userId).stream()
                .map(NotificationService::toItem)
                .toList();
    }

    @Transactional
    public NotificationItem markRead(Long userId, String notificationId) {
        requireUser(userId);
        NotificationEntity entity = notificationRepository.findByNotificationId(notificationId)
                .orElseThrow(() -> new NoSuchElementException("Notification not found: " + notificationId));
        if (!Objects.equals(entity.getUserId(), userId)) {
            throw new UnauthorizedException("Access denied for notification: " + notificationId);
        }
        if (entity.getReadAt() == null) {
            entity.setReadAt(System.currentTimeMillis());
            entity = notificationRepository.save(entity);
        }
        return toItem(entity);
    }

    private static String normalizeSeverity(String raw) {
        String s = raw != null ? raw.trim().toUpperCase(Locale.ROOT) : "INFO";
        return Set.of("INFO", "WARN", "ERROR", "CRITICAL").contains(s) ? s : "INFO";
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
    }

    private static NotificationItem toItem(NotificationEntity e) {
        return new NotificationItem(
                e.getNotificationId(), e.getUserId(), e.getOrgRefId(), e.getDedupKey(),
                e.getSeverity(), e.getTitle(), e.getBody(), e.getExternalDeliveryStatus(),
                e.getReadAt(), e.getCreatedAt()
        );
    }
}
