package com.orynx.orchestrator.notification;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface NotificationRepository extends JpaRepository<NotificationEntity, Long> {

    Optional<NotificationEntity> findByNotificationId(String notificationId);

    Optional<NotificationEntity> findByUserIdAndDedupKey(Long userId, String dedupKey);

    List<NotificationEntity> findByUserIdOrderByCreatedAtDescIdDesc(Long userId);
}
