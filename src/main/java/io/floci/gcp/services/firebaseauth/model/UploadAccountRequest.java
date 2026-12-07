package io.floci.gcp.services.firebaseauth.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * Identity Toolkit v1 UploadAccountRequest. The hash parameters (hashAlgorithm, signerKey, rounds, ...)
 * are left out because the Auth emulator ignores them.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record UploadAccountRequest(List<Account> users, boolean sanityCheck, boolean allowOverwrite) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Account(String localId,
                          String tenantId,
                          String email,
                          boolean emailVerified,
                          String displayName,
                          String photoUrl,
                          String phoneNumber,
                          boolean disabled,
                          String passwordHash,
                          String salt,
                          String rawPassword,
                          String customAttributes,
                          String createdAt,
                          String lastLoginAt,
                          List<ProviderUserInfo> providerUserInfo,
                          List<Map<String, Object>> mfaInfo) {

        public Account {
            providerUserInfo = providerUserInfo == null ? List.of() : providerUserInfo;
            mfaInfo = mfaInfo == null ? List.of() : mfaInfo;
        }
    }

    public UploadAccountRequest {
        users = users == null ? List.of() : users;
    }
}
