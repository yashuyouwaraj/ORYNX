package com.orynx.orchestrator.notification;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "user_notifications",
        uniqueConstraints = @UniqueConstraint(name = "uk_user_notif_id", columnNames = {"notification_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class NotificationEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "notification_id", nullable = false, length = 64, updatable = false)
    private String notificationId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "dedup_key", length = 128)
    private String dedupKey;

    @Column(name = "severity", nullable = false, length = 16)
    private String severity;

    @Column(name = "title", nullable = false, length = 200)
    private String title;

    @Column(name = "body", nullable = false, length = 1000)
    private String body;

    @Column(name = "external_delivery_status", nullable = false, length = 24)
    private String externalDeliveryStatus;

    @Column(name = "read_at")
    private Long readAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;
}
