package com.orynx.auth.security;

import com.orynx.auth.auth.AuthSigningKeyManager;
import com.orynx.auth.common.response.ApiResponse;
import com.orynx.auth.user.User;
import com.orynx.auth.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AdminConsoleEndpointsTest {

    @Test
    void adminSummaryUsersAndRoleAudits_returnSafeDataWithoutPasswords() {
        UserRepository userRepo = mock(UserRepository.class);
        AuthRoleAuditRepository auditRepo = mock(AuthRoleAuditRepository.class);
        TokenRevocationService revSvc = mock(TokenRevocationService.class);
        AuthSigningKeyManager keyMgr = mock(AuthSigningKeyManager.class);

        when(userRepo.count()).thenReturn(5L);
        when(userRepo.countByRoleIgnoreCase("ADMIN")).thenReturn(1L);
        when(auditRepo.count()).thenReturn(2L);
        when(keyMgr.getKeyMetadata()).thenReturn(Map.of(
                "activeKeyId", "orynx-key-1",
                "verificationKeys", List.of(Map.of("kid", "orynx-key-1"))
        ));

        User admin = User.builder().id(1L).email("admin@orynx.dev").password("$2a$10$secretHash").role("ADMIN").enabled(true).build();
        User member = User.builder().id(2L).email("user@orynx.dev").password("$2a$10$otherHash").role("USER").enabled(true).build();
        when(userRepo.findAll(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(admin, member)));
        when(userRepo.findByEmailContainingIgnoreCase(eq("admin"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(admin)));

        AuthRoleAudit audit = AuthRoleAudit.builder()
                .id(10L).targetUserId(1L).targetEmail("admin@orynx.dev")
                .previousRole("NONE").newRole("ADMIN").initiatedBy("bootstrap")
                .action("BOOTSTRAP_ADMIN").reason("Initial admin").createdAt(Instant.now())
                .build();
        when(auditRepo.findTop50ByOrderByCreatedAtDesc()).thenReturn(List.of(audit));

        AdminAuthController controller = new AdminAuthController(userRepo, auditRepo, revSvc);
        ReflectionTestUtils.setField(controller, "signingKeyManager", keyMgr);

        ApiResponse<Map<String, Object>> summary = controller.getAdminSummary();
        assertThat(summary.isSuccess()).isTrue();
        assertThat(summary.getData())
                .containsEntry("totalUsers", 5L)
                .containsEntry("adminCount", 1L)
                .containsEntry("userCount", 4L)
                .containsEntry("activeKeyId", "orynx-key-1")
                .containsEntry("keyCount", 1);

        ApiResponse<Page<AdminAuthController.AdminUserSummary>> allUsers = controller.listUsers(null, 0, 20);
        assertThat(allUsers.getData().getContent()).hasSize(2);
        assertThat(allUsers.getData().getContent().get(0).email()).isEqualTo("admin@orynx.dev");
        assertThat(allUsers.getData().getContent().get(0).role()).isEqualTo("ADMIN");

        ApiResponse<Page<AdminAuthController.AdminUserSummary>> filtered = controller.listUsers("admin", 0, 20);
        assertThat(filtered.getData().getContent()).hasSize(1);

        ApiResponse<List<AuthRoleAudit>> audits = controller.listRecentRoleAudits();
        assertThat(audits.getData()).hasSize(1);
        assertThat(audits.getData().get(0).getAction()).isEqualTo("BOOTSTRAP_ADMIN");
    }

    @Test
    void adminBootstrap_isIdempotent_andRefusesToElevateExistingUser() {
        AuthSecurityProperties props = new AuthSecurityProperties();
        props.getBootstrap().setEnabled(true);
        props.getBootstrap().setEmail("admin@orynx.dev");
        props.getBootstrap().setPassword("StrongAdminPass!2026");

        UserRepository userRepo = mock(UserRepository.class);
        AuthRoleAuditRepository auditRepo = mock(AuthRoleAuditRepository.class);
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
        PasswordPolicyValidator validator = new PasswordPolicyValidator(props);
        AdminBootstrapService service = new AdminBootstrapService(
                props, userRepo, auditRepo, encoder, validator, null
        );

        // 1. First run creates ADMIN
        when(userRepo.findByEmail("admin@orynx.dev")).thenReturn(Optional.empty());
        when(userRepo.saveAndFlush(any(User.class))).thenAnswer(inv -> {
            User u = inv.getArgument(0);
            u.setId(99L);
            return u;
        });
        assertThat(service.runBootstrapIfEnabled()).isTrue();
        verify(auditRepo, times(1)).saveAndFlush(any(AuthRoleAudit.class));

        // 2. Second run is idempotent no-op (never overwrites existing ADMIN password)
        User existingAdmin = User.builder().id(99L).email("admin@orynx.dev").role("ADMIN").password("existing-hash").build();
        when(userRepo.findByEmail("admin@orynx.dev")).thenReturn(Optional.of(existingAdmin));
        assertThat(service.runBootstrapIfEnabled()).isFalse();
        verify(userRepo, times(1)).saveAndFlush(any(User.class));

        // 3. Existing USER is never silently elevated
        User existingUser = User.builder().id(100L).email("admin@orynx.dev").role("USER").build();
        when(userRepo.findByEmail("admin@orynx.dev")).thenReturn(Optional.of(existingUser));
        assertThatThrownBy(service::runBootstrapIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-ADMIN");
    }
}
