package com.gocavgo.delivary.controller.credential;

import com.gocavgo.delivary.dto.credential.input.BindPackageCredentialInput;
import com.gocavgo.delivary.dto.credential.input.VoidPackageCredentialInput;
import com.gocavgo.delivary.dto.credential.output.PackageCredentialBindingResult;
import com.gocavgo.delivary.dto.credential.output.PackageCredentialView;
import com.gocavgo.delivary.security.SecurityUtils;
import com.gocavgo.delivary.service.credential.PackageCredentialBindingService;
import com.gocavgo.delivary.service.idempotency.IdempotencyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import java.util.UUID;

/**
 * Physical-credential GraphQL boundary.
 *
 * <p>There is deliberately no unauthenticated route here. {@code publicTracking}
 * stays privacy-safe and cannot bind, void, or inspect credentials.
 */
@Controller
@RequiredArgsConstructor
public class PackageCredentialResolver {

    private final PackageCredentialBindingService bindingService;
    private final IdempotencyService idempotencyService;

    @MutationMapping
    @PreAuthorize("hasAnyRole('WORKER','DRIVER')")
    public PackageCredentialBindingResult bindPackageCredential(
            @Argument @Valid BindPackageCredentialInput input) {
        Long actorId = SecurityUtils.getCurrentUserId();
        var role = SecurityUtils.getCurrentUserRole();

        var cached = idempotencyService.getCachedResponse(
                input.idempotencyKey(), actorId, "bindPackageCredential",
                PackageCredentialBindingResult.class);
        if (cached.isPresent()) return cached.get();

        var result = bindingService.bind(actorId, role, input);
        idempotencyService.recordResponse(
                input.idempotencyKey(), actorId, "bindPackageCredential", result);
        return result;
    }

    @MutationMapping
    @PreAuthorize("hasAnyRole('WORKER','DRIVER','ADMIN','SUPER_ADMIN')")
    public PackageCredentialBindingResult voidPackageCredential(
            @Argument @Valid VoidPackageCredentialInput input) {
        Long actorId = SecurityUtils.getCurrentUserId();
        var role = SecurityUtils.getCurrentUserRole();
        return bindingService.voidCredential(actorId, role, input);
    }

    @QueryMapping
    @PreAuthorize("hasAnyRole('WORKER','DRIVER','ADMIN','SUPER_ADMIN')")
    public PackageCredentialView packageCredential(@Argument UUID packageId) {
        return bindingService.viewForPackage(packageId);
    }
}
