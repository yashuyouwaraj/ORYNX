package com.orynx.orchestrator.notification;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationService notificationService;

    @GetMapping
    public ResponseEntity<List<NotificationService.NotificationItem>> list() {
        return ResponseEntity.ok(notificationService.listForUser(requireUser()));
    }

    @PostMapping("/{notificationId}/read")
    public ResponseEntity<NotificationService.NotificationItem> markRead(@PathVariable String notificationId) {
        try {
            return ResponseEntity.ok(notificationService.markRead(requireUser(), notificationId));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.notFound().build();
        }
    }

    private Long requireUser() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
