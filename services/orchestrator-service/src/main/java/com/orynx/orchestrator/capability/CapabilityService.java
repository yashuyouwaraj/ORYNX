package com.orynx.orchestrator.capability;

import com.orynx.orchestrator.capability.dto.CapabilityResponse;
import com.orynx.orchestrator.capability.dto.DeprecateCapabilityRequest;
import com.orynx.orchestrator.capability.dto.RegisterCapabilityRequest;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class CapabilityService {

    private static final int MAX_PAGE_SIZE = 100;

    private final CapabilityRepository capabilityRepository;

    @Transactional
    public CapabilityResponse registerCapability(RegisterCapabilityRequest request, Long userId) {
        String key = CapabilitySchemaValidator.normalizeAndValidateKey(request.getCapabilityKey());
        String version = CapabilitySchemaValidator.normalizeAndValidateVersion(request.getVersion());
        String category = CapabilitySchemaValidator.normalizeAndValidateToken(request.getCategory(), "category");
        String executionType = CapabilitySchemaValidator.normalizeAndValidateToken(request.getExecutionType(), "executionType");
        String displayName = request.getDisplayName() != null ? request.getDisplayName().trim() : "";
        if (displayName.isEmpty()) {
            throw new CapabilityValidationException("displayName must not be blank");
        }
        String description = request.getDescription() != null ? request.getDescription().trim() : null;
        if (description != null && description.isEmpty()) {
            description = null;
        }

        String inputSchemaJson = CapabilitySchemaValidator.validateJsonObject(
                request.getInputSchemaJson(), "inputSchemaJson", CapabilitySchemaValidator.MAX_SCHEMA_BYTES);
        String outputSchemaJson = CapabilitySchemaValidator.validateJsonObject(
                request.getOutputSchemaJson(), "outputSchemaJson", CapabilitySchemaValidator.MAX_SCHEMA_BYTES);
        String metadataJson = CapabilitySchemaValidator.validateJsonObject(
                request.getMetadataJson(), "metadataJson", CapabilitySchemaValidator.MAX_METADATA_BYTES);

        if (capabilityRepository.existsByCapabilityKeyAndVersion(key, version)) {
            throw new CapabilityConflictException(
                    "Capability '" + key + "' version '" + version + "' is already registered"
            );
        }

        long now = System.currentTimeMillis();
        Capability entity = Capability.builder()
                .capabilityKey(key)
                .version(version)
                .displayName(displayName)
                .description(description)
                .category(category)
                .executionType(executionType)
                .inputSchemaJson(inputSchemaJson)
                .outputSchemaJson(outputSchemaJson)
                .metadataJson(metadataJson)
                .status(CapabilityStatus.ACTIVE)
                .createdByUserId(userId)
                .createdAt(now)
                .updatedAt(now)
                .build();

        try {
            return CapabilityResponse.fromEntity(capabilityRepository.saveAndFlush(entity));
        } catch (DataIntegrityViolationException ex) {
            throw new CapabilityConflictException(
                    "Capability '" + key + "' version '" + version + "' is already registered"
            );
        }
    }

    @Transactional(readOnly = true)
    public Page<CapabilityResponse> listCapabilities(
            CapabilityStatus status,
            String category,
            String query,
            Pageable pageable
    ) {
        String normalizedCategory = (category != null && !category.isBlank())
                ? CapabilitySchemaValidator.normalizeAndValidateToken(category, "category")
                : null;
        String normalizedQuery = (query != null && !query.isBlank())
                ? query.trim().toLowerCase(Locale.ROOT)
                : null;

        int page = pageable != null ? Math.max(0, pageable.getPageNumber()) : 0;
        int size = pageable != null ? Math.min(MAX_PAGE_SIZE, Math.max(1, pageable.getPageSize())) : 20;
        Sort sort = (pageable != null && pageable.getSort().isSorted())
                ? pageable.getSort()
                : Sort.by(Sort.Order.asc("capabilityKey"), Sort.Order.desc("createdAt"), Sort.Order.desc("id"));
        Pageable bounded = PageRequest.of(page, size, sort);

        Specification<Capability> spec = (root, cq, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (normalizedCategory != null) {
                predicates.add(cb.equal(root.get("category"), normalizedCategory));
            }
            if (normalizedQuery != null) {
                String escaped = escapeLike(normalizedQuery);
                String pattern = "%" + escaped + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("capabilityKey")), pattern, '\\'),
                        cb.like(cb.lower(root.get("displayName")), pattern, '\\')
                ));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };

        return capabilityRepository.findAll(spec, bounded).map(CapabilityResponse::fromEntity);
    }

    @Transactional(readOnly = true)
    public CapabilityResponse getLatestActiveCapability(String rawKey) {
        String key = CapabilitySchemaValidator.normalizeAndValidateKey(rawKey);
        List<Capability> activeVersions = capabilityRepository.findByCapabilityKeyAndStatus(key, CapabilityStatus.ACTIVE);
        Capability latest = activeVersions.stream()
                .max(Comparator.comparing(Capability::getVersion, CapabilitySchemaValidator::compareSemver)
                        .thenComparing(Capability::getCreatedAt)
                        .thenComparing(Capability::getId))
                .orElseThrow(() -> new CapabilityNotFoundException(
                        "No ACTIVE capability found for key '" + key + "'"
                ));
        return CapabilityResponse.fromEntity(latest);
    }

    @Transactional(readOnly = true)
    public CapabilityResponse getCapabilityVersion(String rawKey, String rawVersion) {
        String key = CapabilitySchemaValidator.normalizeAndValidateKey(rawKey);
        String version = CapabilitySchemaValidator.normalizeAndValidateVersion(rawVersion);
        Capability entity = capabilityRepository.findByCapabilityKeyAndVersion(key, version)
                .orElseThrow(() -> new CapabilityNotFoundException(
                        "Capability '" + key + "' version '" + version + "' not found"
                ));
        return CapabilityResponse.fromEntity(entity);
    }

    @Transactional
    public CapabilityResponse deprecateCapability(String rawKey, String rawVersion, DeprecateCapabilityRequest request) {
        String key = CapabilitySchemaValidator.normalizeAndValidateKey(rawKey);
        String version = CapabilitySchemaValidator.normalizeAndValidateVersion(rawVersion);
        String reason = request != null && request.getReason() != null ? request.getReason().trim() : "";
        if (reason.isEmpty()) {
            throw new CapabilityValidationException("reason must not be blank");
        }

        Capability entity = capabilityRepository.findByCapabilityKeyAndVersion(key, version)
                .orElseThrow(() -> new CapabilityNotFoundException(
                        "Capability '" + key + "' version '" + version + "' not found"
                ));

        if (entity.getStatus() == CapabilityStatus.DEPRECATED) {
            throw new CapabilityConflictException(
                    "Capability '" + key + "' version '" + version + "' is already DEPRECATED"
            );
        }

        long now = System.currentTimeMillis();
        entity.setStatus(CapabilityStatus.DEPRECATED);
        entity.setDeprecatedReason(reason);
        entity.setDeprecatedAt(now);
        entity.setUpdatedAt(now);

        return CapabilityResponse.fromEntity(capabilityRepository.save(entity));
    }

    private static String escapeLike(String input) {
        return input
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }
}
