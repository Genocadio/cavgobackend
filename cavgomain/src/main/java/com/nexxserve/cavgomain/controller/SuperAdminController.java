package com.nexxserve.cavgomain.controller;

import com.nexxserve.cavgomain.dto.request.CompanyRequestDto;
import com.nexxserve.cavgomain.dto.response.CompanyAdminAccessRequestResponseDto;
import com.nexxserve.cavgomain.dto.response.CompanyResponseDto;
import com.nexxserve.cavgomain.dto.response.CompanyUserResponseDto;
import com.nexxserve.cavgomain.entity.CompanyUser;
import com.nexxserve.cavgomain.enums.CompanyStatus;
import com.nexxserve.cavgomain.repository.CompanyUserRepository;
import com.nexxserve.cavgomain.security.NexxauthClient;
import com.nexxserve.cavgomain.service.CompanyAdminAccessRequestService;
import com.nexxserve.cavgomain.service.CompanyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/main/super-admin")
@RequiredArgsConstructor
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class SuperAdminController {

    private final CompanyService companyService;
    private final CompanyAdminAccessRequestService adminAccessRequestService;
    private final NexxauthClient nexxauthClient;
    private final CompanyUserRepository companyUserRepository;

    @GetMapping("/companies")
    public List<CompanyResponseDto> listCompanies(@RequestParam(required = false) CompanyStatus status) {
        if (status != null) {
            return companyService.findByStatus(status);
        }
        return companyService.findAll(null);
    }

    @PostMapping("/companies")
    public CompanyResponseDto createCompany(@Valid @RequestBody CompanyRequestDto company) {
        return companyService.createCompany(company);
    }

    @PutMapping("/companies/{id}")
    public CompanyResponseDto updateCompany(@PathVariable Long id, @Valid @RequestBody CompanyRequestDto company) {
        return companyService.updateCompany(id, company);
    }

    @PutMapping("/companies/{id}/status")
    public CompanyResponseDto updateCompanyStatus(@PathVariable Long id, @RequestBody Map<String, String> body) {
        String statusName = body.get("status");
        if (statusName == null || statusName.isBlank()) {
            throw new IllegalArgumentException("status is required");
        }
        CompanyStatus status = CompanyStatus.valueOf(statusName.trim().toUpperCase(Locale.ROOT));
        return companyService.updateCompanyStatus(id, status);
    }

    /** Deletes a suspended company and its records. */
    @DeleteMapping("/companies/{id}")
    public ResponseEntity<?> deleteCompany(@PathVariable Long id) {
        try {
            companyService.deleteCompany(id);
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    /** Lists the organisation users that hold the global super admin role. */
    @GetMapping("/super-admins")
    public List<Map<String, Object>> listSuperAdmins() {
        return nexxauthClient.listUsers().stream()
                .filter(user -> user.roles() != null && user.roles().stream()
                        .anyMatch(role -> role != null && "super_admin".equalsIgnoreCase(role.trim())))
                .map(user -> Map.<String, Object>of(
                        "userId", user.id(),
                        "firstName", user.firstName() == null ? "" : user.firstName(),
                        "lastName", user.lastName() == null ? "" : user.lastName(),
                        "email", user.email() == null ? "" : user.email(),
                        "phone", user.phone() == null ? "" : user.phone(),
                        "enabled", user.enabled()
                ))
                .toList();
    }

    @GetMapping("/admin-access-requests")
    public List<CompanyAdminAccessRequestResponseDto> listPendingAdminAccessRequests() {
        return adminAccessRequestService.getAllPendingRequests();
    }

    @PostMapping("/admin-access-requests/{requestId}/approve")
    public ResponseEntity<?> approveAdminAccessRequest(@PathVariable Long requestId) {
        Long callerId = currentUserId();
        try {
            return ResponseEntity.ok(adminAccessRequestService.approveById(requestId, callerId));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    @PostMapping("/admin-access-requests/{requestId}/reject")
    public ResponseEntity<?> rejectAdminAccessRequest(
            @PathVariable Long requestId,
            @RequestBody(required = false) Map<String, String> body) {
        Long callerId = currentUserId();
        try {
            String reason = body == null ? null : body.get("reason");
            return ResponseEntity.ok(adminAccessRequestService.rejectById(requestId, callerId, reason));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    @PostMapping("/users/{userId}/super-admin")
    public ResponseEntity<?> grantSuperAdmin(@PathVariable Long userId) {
        try {
            var identity = nexxauthClient.getUser(userId);
            List<String> roles = mergeRole(identity.roles(), "super_admin");
            nexxauthClient.updateUserRoles(userId, roles);
            return ResponseEntity.ok(Map.of(
                    "userId", userId,
                    "roles", roles,
                    "email", identity.email() == null ? "" : identity.email(),
                    "phone", identity.phone() == null ? "" : identity.phone(),
                    "firstName", identity.firstName() == null ? "" : identity.firstName(),
                    "lastName", identity.lastName() == null ? "" : identity.lastName()
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    @DeleteMapping("/users/{userId}/super-admin")
    public ResponseEntity<?> revokeSuperAdmin(@PathVariable Long userId) {
        Long callerId = currentUserId();
        if (callerId != null && callerId.equals(userId)) {
            return ResponseEntity.badRequest().body(Map.of("message", "You cannot remove your own super administrator access"));
        }
        try {
            var identity = nexxauthClient.getUser(userId);
            List<String> roles = new ArrayList<>();
            if (identity.roles() != null) {
                identity.roles().stream()
                        .filter(role -> role != null && !"super_admin".equalsIgnoreCase(role.trim()))
                        .forEach(roles::add);
            }
            nexxauthClient.updateUserRoles(userId, roles);
            return ResponseEntity.ok(Map.of("userId", userId, "roles", roles));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    /**
     * Resolves a known Nexxauth user id and returns their local mirror (if any)
     * plus their Nexxauth identity. Useful when adding a super admin by id.
     */
    @GetMapping("/users/{userId}")
    public ResponseEntity<?> getUser(@PathVariable Long userId) {
        try {
            var identity = nexxauthClient.getUser(userId);
            CompanyUser local = companyUserRepository.findById(userId).orElse(null);
            return ResponseEntity.ok(Map.of(
                    "userId", userId,
                    "roles", identity.roles() == null ? List.of() : identity.roles(),
                    "email", identity.email() == null ? "" : identity.email(),
                    "phone", identity.phone() == null ? "" : identity.phone(),
                    "firstName", identity.firstName() == null ? "" : identity.firstName(),
                    "lastName", identity.lastName() == null ? "" : identity.lastName(),
                    "enabled", identity.enabled(),
                    "local", local == null ? null : CompanyUserResponseDto.fromEntity(local)
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    private List<String> mergeRole(List<String> existing, String roleToAdd) {
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (existing != null) {
            existing.stream()
                    .filter(role -> role != null && !role.isBlank())
                    .map(role -> role.trim().toLowerCase(Locale.ROOT))
                    .forEach(merged::add);
        }
        merged.add(roleToAdd.toLowerCase(Locale.ROOT));
        return new ArrayList<>(merged);
    }

    private Long currentUserId() {
        var request = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
        return (Long) request.getAttribute("nexxauthUserId");
    }
}
