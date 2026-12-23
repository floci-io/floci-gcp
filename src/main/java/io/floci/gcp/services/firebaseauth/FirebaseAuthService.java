package io.floci.gcp.services.firebaseauth;

import io.floci.core.json.CoreJackson;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.firebaseauth.model.ProviderUserInfo;
import io.floci.gcp.services.firebaseauth.model.StoredUser;
import io.floci.gcp.services.firebaseauth.model.UploadAccountRequest;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static io.floci.gcp.services.firebaseauth.FirebaseAuthException.badRequest;
import static io.floci.gcp.services.firebaseauth.FirebaseAuthException.check;
import static io.floci.gcp.services.firebaseauth.FirebaseAuthException.invalidArgument;

/**
 * Identity Toolkit v1 emulation, wire-compatible with the official Firebase Auth emulator
 * (local/google/firebase-tools/src/emulator/auth). Tokens are unsigned JWTs; passwords are
 * stored as the emulator's literal fakeHash strings — this service is a dev fixture, not
 * a security boundary.
 */
@ApplicationScoped
public class FirebaseAuthService {

    private static final Logger LOG = Logger.getLogger(FirebaseAuthService.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final String ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final int PASSWORD_MIN_LENGTH = 6;
    /** Base64 of {@code REDACTED}. */
    private static final String REDACTED_PASSWORD_HASH = "UkVEQUNURUQ=";
    private static final long TOKEN_EXPIRES_IN_SECONDS = 3600;
    private static final long SESSION_COOKIE_MIN_VALID_DURATION = 5 * 60;
    private static final long SESSION_COOKIE_MAX_VALID_DURATION = 14 * 24 * 60 * 60;
    static final String CUSTOM_TOKEN_AUDIENCE =
            "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit";
    private static final Set<String> RESERVED_CLAIMS = Set.of(
            "iss", "aud", "sub", "iat", "exp", "nbf", "jti", "nonce", "azp", "acr", "amr",
            "cnf", "auth_time", "firebase", "at_hash", "c_hash");

    private static final int LOCK_STRIPES = 256;

    // Striped locks keyed by project, because an email, a phone number or a provider identity must be unique
    // across all accounts of a project. Every operation that writes an account holds one lock from its first
    // read to its last write and takes no other lock.
    private final Object[] accountLocks = createLocks();

    private final StorageBackend<String, String> userStore;
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;

    @Inject
    public FirebaseAuthService(StorageFactory storageFactory,
                               ServiceRegistry serviceRegistry,
                               EmulatorConfig config) {
        this.userStore = storageFactory.createGlobal("firebaseauth", "firebaseauth-users.json",
                new TypeReference<Map<String, String>>() {});
        this.serviceRegistry = serviceRegistry;
        this.config = config;
    }

    FirebaseAuthService(StorageBackend<String, String> userStore, EmulatorConfig config) {
        this.userStore = userStore;
        this.serviceRegistry = null;
        this.config = config;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("firebaseauth")
                .enabled(config.services().firebaseauth().enabled())
                .storageKey("firebaseauth")
                .protocol(ServiceProtocol.REST)
                .resourceClasses(FirebaseAuthController.class, SecureTokenController.class,
                        FirebaseAuthEmulatorController.class)
                .api("identitytoolkit.googleapis.com", "Identity Toolkit API")
                .usageAdapter(new FirebaseAuthServiceUsageAdapter(config.defaultProjectId()))
                .build());
    }

    // ── signUp ────────────────────────────────────────────────────────────────

    public Map<String, Object> signUp(String project, Map<String, Object> body, boolean privileged) {
        synchronized (accountLock(project)) {
            return signUpLocked(project, body, privileged);
        }
    }

    private Map<String, Object> signUpLocked(String project, Map<String, Object> body, boolean privileged) {
        String email = str(body.get("email"));
        String password = str(body.get("password"));
        String idToken = str(body.get("idToken"));
        String requestedLocalId = str(body.get("localId"));

        String provider = null;
        StoredUser existing = null;
        if (privileged) {
            if (idToken != null) {
                check(requestedLocalId == null, "UNEXPECTED_PARAMETER : User ID");
                existing = parseIdToken(project, idToken);
            } else if (requestedLocalId != null) {
                check(getUser(project, requestedLocalId) == null, "DUPLICATE_LOCAL_ID");
            }
        } else {
            check(requestedLocalId == null, "UNEXPECTED_PARAMETER : User ID");
            if (idToken != null || password != null || email != null) {
                check(email != null, "MISSING_EMAIL");
                check(password != null, "MISSING_PASSWORD");
                provider = "password";
            } else {
                provider = "anonymous";
            }
            if (idToken != null) {
                existing = parseIdToken(project, idToken);
            }
        }

        if (email != null) {
            check(isValidEmail(email), "INVALID_EMAIL");
            email = canonicalizeEmail(email);
            StoredUser byEmail = findByEmail(project, email);
            check(byEmail == null || (existing != null && byEmail.getLocalId().equals(existing.getLocalId())),
                    "EMAIL_EXISTS");
        }
        if (password != null) {
            check(password.length() >= PASSWORD_MIN_LENGTH,
                    "WEAK_PASSWORD : Password should be at least 6 characters");
        }

        String nowMs = String.valueOf(Instant.now().toEpochMilli());
        StoredUser user = existing != null ? existing : new StoredUser();
        if (existing == null) {
            user.setLocalId(requestedLocalId != null ? requestedLocalId : randomId(28));
            user.setCreatedAt(nowMs);
            user.setLastLoginAt(nowMs);
        }
        boolean anonymous = "anonymous".equals(provider);
        if (!anonymous) {
            if (email != null) {
                user.setEmail(email);
            }
            if (body.get("displayName") != null) {
                user.setDisplayName(str(body.get("displayName")));
            }
            if (body.get("photoUrl") != null) {
                user.setPhotoUrl(str(body.get("photoUrl")));
            }
        }
        if (privileged) {
            user.setEmailVerified(bool(body.get("emailVerified")));
            if (body.get("disabled") != null) {
                user.setDisabled(bool(body.get("disabled")));
            }
            String phoneNumber = str(body.get("phoneNumber"));
            if (phoneNumber != null) {
                check(phoneNumber.startsWith("+"), "INVALID_PHONE_NUMBER : Invalid format.");
                check(findByPhoneNumber(project, phoneNumber) == null, "PHONE_NUMBER_EXISTS");
                user.setPhoneNumber(phoneNumber);
            }
        } else if (existing == null) {
            user.setEmailVerified(false);
        }
        if (password != null) {
            setPassword(user, password);
        }
        putUser(project, user);
        LOG.debugf("firebaseauth signUp project=%s localId=%s provider=%s", project, user.getLocalId(), provider);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "identitytoolkit#SignupNewUserResponse");
        response.put("localId", user.getLocalId());
        if (user.getDisplayName() != null) {
            response.put("displayName", user.getDisplayName());
        }
        if (user.getEmail() != null) {
            response.put("email", user.getEmail());
        }
        if (provider != null) {
            response.putAll(issueTokens(project, user, provider, Map.of()));
        }
        return response;
    }

    // ── signInWithPassword ────────────────────────────────────────────────────

    public Map<String, Object> signInWithPassword(String project, Map<String, Object> body) {
        synchronized (accountLock(project)) {
            return signInWithPasswordLocked(project, body);
        }
    }

    private Map<String, Object> signInWithPasswordLocked(String project, Map<String, Object> body) {
        String email = str(body.get("email"));
        String password = str(body.get("password"));
        check(email != null, "MISSING_EMAIL");
        check(isValidEmail(email), "INVALID_EMAIL");
        check(password != null && !password.isEmpty(), "MISSING_PASSWORD");

        StoredUser user = findByEmail(project, canonicalizeEmail(email));
        check(user != null, "EMAIL_NOT_FOUND");
        check(!user.isDisabled(), "USER_DISABLED");
        check(user.getPasswordHash() != null && user.getSalt() != null, "INVALID_PASSWORD");
        check(user.getPasswordHash().equals(hashPassword(password, user.getSalt())), "INVALID_PASSWORD");

        user.setLastLoginAt(String.valueOf(Instant.now().toEpochMilli()));
        putUser(project, user);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "identitytoolkit#VerifyPasswordResponse");
        response.put("registered", true);
        response.put("localId", user.getLocalId());
        response.put("email", user.getEmail());
        response.putAll(issueTokens(project, user, "password", Map.of()));
        return response;
    }

    // ── signInWithCustomToken ─────────────────────────────────────────────────

    public Map<String, Object> signInWithCustomToken(String project, Map<String, Object> body) {
        synchronized (accountLock(project)) {
            return signInWithCustomTokenLocked(project, body);
        }
    }

    private Map<String, Object> signInWithCustomTokenLocked(String project, Map<String, Object> body) {
        String token = str(body.get("token"));
        check(token != null && !token.isEmpty(), "MISSING_CUSTOM_TOKEN");

        Map<String, Object> payload;
        if (token.trim().startsWith("{")) {
            try {
                payload = MAPPER.readValue(token, new TypeReference<Map<String, Object>>() {});
            } catch (Exception e) {
                throw badRequest("INVALID_CUSTOM_TOKEN : "
                        + "((Auth Emulator only accepts strict JSON or JWTs as fake custom tokens.))");
            }
        } else {
            payload = FirebaseJwt.decodePayload(token);
            check(payload != null, "INVALID_CUSTOM_TOKEN : Invalid assertion format");
            check(CUSTOM_TOKEN_AUDIENCE.equals(payload.get("aud")),
                    "INVALID_CUSTOM_TOKEN : ((Invalid aud (audience) in custom token.))");
        }

        String localId = str(payload.get("uid") != null ? payload.get("uid") : payload.get("user_id"));
        check(localId != null && !localId.isEmpty(), "MISSING_IDENTIFIER");

        Map<String, Object> extraClaims = Map.of();
        if (payload.containsKey("claims")) {
            extraClaims = validateCustomClaims(payload.get("claims"));
        }

        StoredUser user = getUser(project, localId);
        boolean isNewUser = user == null;
        if (user == null) {
            user = new StoredUser();
            user.setLocalId(localId);
            user.setCreatedAt(String.valueOf(Instant.now().toEpochMilli()));
        } else {
            check(!user.isDisabled(), "USER_DISABLED");
        }
        user.setCustomAuth(true);
        user.setLastLoginAt(String.valueOf(Instant.now().toEpochMilli()));
        putUser(project, user);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "identitytoolkit#VerifyCustomTokenResponse");
        response.put("isNewUser", isNewUser);
        response.putAll(issueTokens(project, user, "custom", extraClaims));
        return response;
    }

    // ── lookup ────────────────────────────────────────────────────────────────

    public Map<String, Object> lookup(String project, Map<String, Object> body, boolean privileged,
            boolean redactPasswords) {
        List<StoredUser> users = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (privileged) {
            for (String localId : strList(body.get("localId"))) {
                addUser(users, seen, getUser(project, localId));
            }
            for (String email : strList(body.get("email"))) {
                addUser(users, seen, findByEmail(project, canonicalizeEmail(email)));
            }
            for (String phone : strList(body.get("phoneNumber"))) {
                addUser(users, seen, findByPhoneNumber(project, phone));
            }
            for (ProviderUserInfo federatedUserId : parseFederatedUserIds(body.get("federatedUserId"))) {
                if (hasText(federatedUserId.getProviderId()) && hasText(federatedUserId.getRawId())) {
                    addUser(users, seen, findByProvider(project, federatedUserId));
                }
            }
        } else {
            String idToken = str(body.get("idToken"));
            check(idToken != null, "MISSING_ID_TOKEN");
            addUser(users, seen, parseIdToken(project, idToken));
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "identitytoolkit#GetAccountInfoResponse");
        if (!users.isEmpty()) {
            response.put("users", redactPasswords ? redact(users) : users);
        }
        return response;
    }

    private static List<ProviderUserInfo> parseFederatedUserIds(Object value) {
        if (value == null) {
            return List.of();
        }
        List<ProviderUserInfo> federatedUserIds;
        try {
            federatedUserIds = MAPPER.convertValue(value, new TypeReference<List<ProviderUserInfo>>() {});
        } catch (JacksonException e) {
            LOG.debugf(e, "firebaseauth lookup federatedUserId is malformed");
            throw invalidArgument("Invalid JSON payload received.");
        }
        if (federatedUserIds.stream().anyMatch(Objects::isNull)) {
            throw invalidArgument("Invalid JSON payload received.");
        }
        return federatedUserIds;
    }

    // ── update (setAccountInfo) ───────────────────────────────────────────────

    public Map<String, Object> update(String project, Map<String, Object> body, boolean privileged,
            boolean redactPasswords) {
        synchronized (accountLock(project)) {
            return updateLocked(project, body, privileged, redactPasswords);
        }
    }

    private Map<String, Object> updateLocked(String project, Map<String, Object> body, boolean privileged,
            boolean redactPasswords) {
        String idToken = str(body.get("idToken"));
        StoredUser user;
        String signInProvider = null;
        if (privileged) {
            String localId = str(body.get("localId"));
            check(localId != null, "MISSING_LOCAL_ID");
            user = getUser(project, localId);
            check(user != null, "USER_NOT_FOUND");
        } else {
            check(idToken != null, "INVALID_REQ_TYPE : Unsupported request parameters.");
            check(body.get("customAttributes") == null, "INSUFFICIENT_PERMISSION");
            check(body.get("disableUser") == null, "OPERATION_NOT_ALLOWED");
            check(body.get("linkProviderUserInfo") == null,
                    "UNEXPECTED_PARAMETER : link_provider_user_info is not allowed with ID token.");
            user = parseIdToken(project, idToken);
            signInProvider = user.getPasswordHash() != null ? "password"
                    : Boolean.TRUE.equals(user.getCustomAuth()) ? "custom" : "anonymous";
        }

        boolean revokesTokens = false;

        String email = str(body.get("email"));
        if (email != null) {
            check(isValidEmail(email), "INVALID_EMAIL");
            email = canonicalizeEmail(email);
            if (!email.equals(user.getEmail())) {
                StoredUser byEmail = findByEmail(project, email);
                check(byEmail == null, "EMAIL_EXISTS");
                user.setEmail(email);
                user.setEmailVerified(false);
                revokesTokens = true;
            }
        }
        String password = str(body.get("password"));
        if (password != null) {
            check(password.length() >= PASSWORD_MIN_LENGTH,
                    "WEAK_PASSWORD : Password should be at least 6 characters");
            setPassword(user, password);
            signInProvider = "password";
            revokesTokens = true;
        }
        // Any caller may trigger revocation (validSince = now); only privileged callers
        // may copy a literal validSince value — mirrors the emulator's fieldsToCopy split.
        if (body.get("validSince") != null) {
            revokesTokens = true;
        }
        if (revokesTokens) {
            user.setValidSince(String.valueOf(Instant.now().getEpochSecond()));
        }
        if (body.get("displayName") != null) {
            user.setDisplayName(str(body.get("displayName")));
        }
        if (body.get("photoUrl") != null) {
            user.setPhotoUrl(str(body.get("photoUrl")));
        }
        if (privileged) {
            if (body.get("disableUser") != null) {
                user.setDisabled(bool(body.get("disableUser")));
            }
            if (body.get("emailVerified") != null) {
                user.setEmailVerified(bool(body.get("emailVerified")));
            }
            if (body.get("customAttributes") != null) {
                String serialized = str(body.get("customAttributes"));
                validateSerializedCustomClaims(serialized);
                user.setCustomAttributes(serialized);
            }
            String phoneNumber = str(body.get("phoneNumber"));
            if (phoneNumber != null && !phoneNumber.equals(user.getPhoneNumber())) {
                check(phoneNumber.startsWith("+"), "INVALID_PHONE_NUMBER : Invalid format.");
                check(findByPhoneNumber(project, phoneNumber) == null, "PHONE_NUMBER_EXISTS");
                user.setPhoneNumber(phoneNumber);
            }
            if (body.get("validSince") != null) {
                user.setValidSince(str(body.get("validSince")));
            }
        }
        for (String attribute : strList(body.get("deleteAttribute"))) {
            switch (attribute) {
                case "DISPLAY_NAME" -> user.setDisplayName(null);
                case "PHOTO_URL" -> user.setPhotoUrl(null);
                case "EMAIL" -> user.setEmail(null);
                case "PASSWORD" -> {
                    user.setPasswordHash(null);
                    user.setSalt(null);
                }
                default -> { }
            }
        }
        for (String providerId : strList(body.get("deleteProvider"))) {
            if ("password".equals(providerId)) {
                user.setEmail(null);
                user.setPasswordHash(null);
                user.setSalt(null);
            } else if ("phone".equals(providerId)) {
                user.setPhoneNumber(null);
            }
            if (user.getProviderUserInfo() != null) {
                user.setProviderUserInfo(user.getProviderUserInfo().stream()
                        .filter(p -> !providerId.equals(p.getProviderId()))
                        .toList());
            }
        }
        if (body.get("linkProviderUserInfo") != null) {
            linkProvider(project, user, parseProviderLink(body.get("linkProviderUserInfo")));
        }
        putUser(project, user);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "identitytoolkit#SetAccountInfoResponse");
        response.put("localId", user.getLocalId());
        if (user.getEmail() != null) {
            response.put("email", user.getEmail());
        }
        if (user.getDisplayName() != null) {
            response.put("displayName", user.getDisplayName());
        }
        if (user.getPhotoUrl() != null) {
            response.put("photoUrl", user.getPhotoUrl());
        }
        if (user.getEmailVerified() != null) {
            response.put("emailVerified", user.getEmailVerified());
        }
        if (user.getProviderUserInfo() != null) {
            response.put("providerUserInfo", user.getProviderUserInfo());
        }
        if (user.getPasswordHash() != null) {
            response.put("passwordHash", redactPasswords ? REDACTED_PASSWORD_HASH : user.getPasswordHash());
        }
        if (revokesTokens && signInProvider != null) {
            response.putAll(issueTokens(project, user, signInProvider, Map.of()));
        }
        return response;
    }

    private static ProviderUserInfo parseProviderLink(Object value) {
        try {
            return MAPPER.convertValue(value, ProviderUserInfo.class);
        } catch (JacksonException e) {
            LOG.debugf(e, "firebaseauth update linkProviderUserInfo is malformed");
            throw invalidArgument("Invalid JSON payload received.");
        }
    }

    private void linkProvider(String project, StoredUser user, ProviderUserInfo link) {
        check(hasText(link.getProviderId()) && hasText(link.getRawId()),
                "MISSING_IDENTIFIER : providerId & rawId are both required for provider linking");
        check(!isPasswordOrPhone(link), "INVALID_PROVIDER_ID");
        StoredUser owner = findByProvider(project, link);
        check(owner == null || owner.getLocalId().equals(user.getLocalId()), "FEDERATED_USER_ID_ALREADY_LINKED");
        link.setFederatedId(link.getRawId());

        List<ProviderUserInfo> providers = new ArrayList<>(
                user.getProviderUserInfo() == null ? List.of() : user.getProviderUserInfo());
        addOrReplaceProvider(providers, link);
        user.setProviderUserInfo(providers);
    }

    private static void addOrReplaceProvider(List<ProviderUserInfo> providers, ProviderUserInfo info) {
        int index = providers.stream().map(ProviderUserInfo::getProviderId).toList().indexOf(info.getProviderId());
        if (index < 0) {
            providers.add(info);
        } else {
            providers.set(index, info);
        }
    }

    // ── delete ────────────────────────────────────────────────────────────────

    public Map<String, Object> delete(String project, Map<String, Object> body, boolean privileged) {
        synchronized (accountLock(project)) {
            return deleteLocked(project, body, privileged);
        }
    }

    private Map<String, Object> deleteLocked(String project, Map<String, Object> body, boolean privileged) {
        StoredUser user;
        if (privileged && body.get("localId") != null) {
            user = getUser(project, str(body.get("localId")));
            check(user != null, "USER_NOT_FOUND");
        } else {
            String idToken = str(body.get("idToken"));
            check(idToken != null, "MISSING_ID_TOKEN");
            user = parseIdToken(project, idToken);
        }
        userStore.delete(userKey(project, user.getLocalId()));
        LOG.debugf("firebaseauth delete project=%s localId=%s", project, user.getLocalId());
        return Map.of("kind", "identitytoolkit#DeleteAccountResponse");
    }

    // ── batchCreate (uploadAccount) ───────────────────────────────────────────

    public Map<String, Object> batchCreate(String project, Map<String, Object> body) {
        synchronized (accountLock(project)) {
            return batchCreateLocked(project, body);
        }
    }

    private Map<String, Object> batchCreateLocked(String project, Map<String, Object> body) {
        UploadAccountRequest request = parseUploadRequest(body);
        List<UploadAccountRequest.Account> uploads = request.users();
        check(!uploads.isEmpty(), "MISSING_USER_ACCOUNT");
        checkUploadDuplicates(request);

        Map<String, StoredUser> accounts = new HashMap<>();
        listUsers(project).forEach(user -> accounts.put(user.getLocalId(), user));
        List<Map<String, Object>> errors = new ArrayList<>();
        for (int i = 0; i < uploads.size(); i++) {
            try {
                StoredUser user = importAccount(uploads.get(i), request, accounts);
                putUser(project, user);
                accounts.put(user.getLocalId(), user);
            } catch (FirebaseAuthException e) {
                errors.add(Map.of("index", i, "message", uploadErrorMessage(e.getMessage())));
            }
        }
        LOG.debugf("firebaseauth batchCreate project=%s users=%d errors=%d",
                project, uploads.size(), errors.size());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "identitytoolkit#UploadAccountResponse");
        response.put("error", errors);
        return response;
    }

    private static UploadAccountRequest parseUploadRequest(Map<String, Object> body) {
        UploadAccountRequest request;
        try {
            request = MAPPER.convertValue(body, UploadAccountRequest.class);
        } catch (JacksonException e) {
            LOG.debugf(e, "firebaseauth batchCreate body does not fit UploadAccountRequest");
            throw invalidArgument("Invalid JSON payload received.");
        }
        boolean hasNullEntry = request.users().stream()
                .anyMatch(upload -> upload == null || upload.providerUserInfo().stream().anyMatch(Objects::isNull));
        if (hasNullEntry) {
            throw invalidArgument("Invalid JSON payload received.");
        }
        return request;
    }

    /** Duplicates inside the request fail the whole request, unlike duplicates of stored accounts. */
    private static void checkUploadDuplicates(UploadAccountRequest request) {
        if (request.sanityCheck()) {
            Set<String> emails = new HashSet<>();
            for (UploadAccountRequest.Account upload : request.users()) {
                check(!hasText(upload.email()) || emails.add(upload.email()),
                        "DUPLICATE_EMAIL : " + upload.email());
            }
            Set<List<String>> rawIds = new HashSet<>();
            for (UploadAccountRequest.Account upload : request.users()) {
                for (ProviderUserInfo info : upload.providerUserInfo()) {
                    check(rawIds.add(Arrays.asList(info.getProviderId(), info.getRawId())),
                            "DUPLICATE_RAW_ID : Provider id(" + info.getProviderId()
                                    + "), Raw id(" + info.getRawId() + ")");
                }
            }
        }
        if (!request.allowOverwrite()) {
            Set<String> localIds = new HashSet<>();
            for (UploadAccountRequest.Account upload : request.users()) {
                String localId = upload.localId() == null ? "" : upload.localId();
                check(localIds.add(localId), "DUPLICATE_LOCAL_ID : " + localId);
            }
        }
    }

    private StoredUser importAccount(UploadAccountRequest.Account upload, UploadAccountRequest request,
                                     Map<String, StoredUser> accounts) {
        check(hasText(upload.localId()), "localId is missing");
        check(!hasText(upload.tenantId()), "Tenant id in userInfo does not match the tenant id in request.");
        Instant uploadTime = Instant.now();
        StoredUser user = new StoredUser();
        user.setLocalId(upload.localId());
        user.setDisplayName(upload.displayName());
        user.setPhotoUrl(upload.photoUrl());
        user.setEmailVerified(upload.emailVerified());
        user.setDisabled(upload.disabled());
        user.setValidSince(String.valueOf(uploadTime.getEpochSecond()));
        user.setCreatedAt(isEpochMillis(upload.createdAt())
                ? upload.createdAt() : String.valueOf(uploadTime.toEpochMilli()));
        user.setLastLoginAt(isEpochMillis(upload.lastLoginAt()) ? upload.lastLoginAt() : null);

        if (hasText(upload.passwordHash())) {
            user.setPasswordHash(upload.passwordHash());
            user.setSalt(upload.salt());
            user.setPasswordUpdatedAt(uploadTime.toEpochMilli());
        } else if (hasText(upload.rawPassword())) {
            user.setSalt(hasText(upload.salt()) ? upload.salt() : randomSalt());
            user.setPasswordHash(hashPassword(upload.rawPassword(), user.getSalt()));
            user.setPasswordUpdatedAt(uploadTime.toEpochMilli());
        }

        if (hasText(upload.customAttributes())) {
            validateSerializedCustomClaims(upload.customAttributes());
            user.setCustomAttributes(upload.customAttributes());
        }

        List<ProviderUserInfo> providers = importProviders(upload, accounts);

        if (hasText(upload.phoneNumber())) {
            check(upload.phoneNumber().startsWith("+"), "phone number format is invalid");
            user.setPhoneNumber(upload.phoneNumber());
        }

        if (hasText(upload.email())) {
            check(isValidEmail(upload.email()), "email is invalid");
            String email = canonicalizeEmail(upload.email());
            check(accounts.values().stream().noneMatch(other -> email.equals(other.getEmail())
                            && !other.getLocalId().equals(upload.localId())),
                    request.sanityCheck()
                            ? "email exists in other account in database"
                            : "((Auth Emulator does not support importing duplicate email: "
                                    + upload.email() + "))");
            user.setEmail(email);
        }
        check(upload.mfaInfo().isEmpty(), "Second factor not supported.");
        check(request.allowOverwrite() || !accounts.containsKey(upload.localId()),
                "localId belongs to an existing account - can not overwrite.");

        user.setProviderUserInfo(providers);
        return user;
    }

    private static List<ProviderUserInfo> importProviders(UploadAccountRequest.Account upload,
                                                          Map<String, StoredUser> accounts) {
        List<ProviderUserInfo> providers = new ArrayList<>();
        for (ProviderUserInfo info : upload.providerUserInfo()) {
            if (isPasswordOrPhone(info)) {
                continue;
            }
            if (!hasText(info.getProviderId()) || !hasText(info.getRawId())) {
                throw badRequest(hasText(info.getFederatedId())
                        ? "((Parsing federatedId is not implemented in Auth Emulator; "
                                + "please specify providerId AND rawId as a workaround.))"
                        : "federatedId or (providerId & rawId) is required");
            }
            check(accounts.values().stream().noneMatch(other -> hasProvider(other, info)
                            && !other.getLocalId().equals(upload.localId())),
                    "raw id exists in other account in database");
            addOrReplaceProvider(providers, info);
        }
        return providers;
    }

    private static boolean isPasswordOrPhone(ProviderUserInfo info) {
        return "password".equals(info.getProviderId()) || "phone".equals(info.getProviderId());
    }

    private static boolean hasProvider(StoredUser user, ProviderUserInfo wanted) {
        return user.getProviderUserInfo() != null && user.getProviderUserInfo().stream()
                .anyMatch(info -> wanted.getProviderId().equals(info.getProviderId())
                        && wanted.getRawId().equals(info.getRawId()));
    }

    private static String uploadErrorMessage(String message) {
        if (message.startsWith("FORBIDDEN_CLAIM")) {
            return "Custom claims provided include a reserved claim.";
        }
        return switch (message) {
            case "INVALID_CLAIMS" -> "Invalid custom claims provided.";
            case "CLAIMS_TOO_LARGE" -> "Custom claims provided are too large.";
            default -> message;
        };
    }

    private static boolean isEpochMillis(String value) {
        return value != null && value.matches("\\d{1,18}");
    }

    // ── batchGet / batchDelete ────────────────────────────────────────────────

    public Map<String, Object> batchGet(String project, int maxResults, String nextPageToken,
            boolean redactPasswords) {
        int effectiveMax = maxResults <= 0 ? 20 : Math.min(maxResults, 1000);
        List<StoredUser> all = listUsers(project).stream()
                .filter(u -> nextPageToken == null || nextPageToken.isEmpty()
                        || u.getLocalId().compareTo(nextPageToken) > 0)
                .toList();
        List<StoredUser> page = all.stream().limit(effectiveMax).toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "identitytoolkit#DownloadAccountResponse");
        if (!page.isEmpty()) {
            response.put("users", redactPasswords ? redact(page) : page);
        }
        if (page.size() >= effectiveMax) {
            response.put("nextPageToken", page.get(page.size() - 1).getLocalId());
        }
        return response;
    }

    private static List<StoredUser> redact(List<StoredUser> users) {
        return users.stream().map(user -> {
            StoredUser redacted = MAPPER.convertValue(user, StoredUser.class);
            redacted.setPasswordHash(user.getPasswordHash() == null ? null : REDACTED_PASSWORD_HASH);
            redacted.setSalt(null);
            return redacted;
        }).toList();
    }

    public Map<String, Object> batchDelete(String project, Map<String, Object> body) {
        synchronized (accountLock(project)) {
            return batchDeleteLocked(project, body);
        }
    }

    private Map<String, Object> batchDeleteLocked(String project, Map<String, Object> body) {
        List<String> localIds = strList(body.get("localIds"));
        check(!localIds.isEmpty() && localIds.size() <= 1000, "LOCAL_ID_LIST_EXCEEDS_LIMIT");
        boolean force = Boolean.TRUE.equals(bool(body.get("force")));

        List<Map<String, Object>> errors = new ArrayList<>();
        for (int i = 0; i < localIds.size(); i++) {
            StoredUser user = getUser(project, localIds.get(i));
            if (user == null) {
                continue;
            }
            if (!force && !user.isDisabled()) {
                errors.add(Map.of(
                        "index", i,
                        "localId", user.getLocalId(),
                        "message", "NOT_DISABLED : Disable the account before batch deletion."));
                continue;
            }
            userStore.delete(userKey(project, user.getLocalId()));
        }
        Map<String, Object> response = new LinkedHashMap<>();
        if (!errors.isEmpty()) {
            response.put("errors", errors);
        }
        return response;
    }

    // ── session cookies ───────────────────────────────────────────────────────

    public Map<String, Object> createSessionCookie(String project, Map<String, Object> body) {
        String idToken = str(body.get("idToken"));
        check(idToken != null && !idToken.isEmpty(), "MISSING_ID_TOKEN");

        double validDuration = sessionCookieDuration(body.get("validDuration"));
        check(validDuration >= SESSION_COOKIE_MIN_VALID_DURATION
                && validDuration <= SESSION_COOKIE_MAX_VALID_DURATION, "INVALID_DURATION");

        Map<String, Object> payload = new LinkedHashMap<>(verifyIdToken(project, idToken).payload());
        long iat = Instant.now().getEpochSecond();
        payload.put("iat", iat);
        payload.put("exp", iat + (long) validDuration);
        payload.put("iss", "https://session.firebase.google.com/" + str(payload.get("aud")));

        LOG.debugf("firebaseauth createSessionCookie project=%s localId=%s validDuration=%s",
                project, payload.get("user_id"), validDuration);
        return Map.of("sessionCookie", FirebaseJwt.sign(payload));
    }

    /**
     * The emulator computes {@code Number(validDuration) || SESSION_COOKIE_MAX_VALID_DURATION},
     * so anything coercing to {@code NaN} or {@code 0} — absent, {@code null}, {@code false},
     * {@code ""}, {@code "3600s"} — falls back to the maximum, while any other value is passed
     * through to the range check and rejected there if out of bounds.
     */
    private static double sessionCookieDuration(Object validDuration) {
        double coerced = JsNumber.of(validDuration);
        return Double.isNaN(coerced) || coerced == 0 ? SESSION_COOKIE_MAX_VALID_DURATION : coerced;
    }

    // ── securetoken grantToken ────────────────────────────────────────────────

    public Map<String, Object> grantToken(String project, String grantType, String refreshToken) {
        synchronized (accountLock(project)) {
            return grantTokenLocked(project, grantType, refreshToken);
        }
    }

    private Map<String, Object> grantTokenLocked(String project, String grantType, String refreshToken) {
        check(grantType != null && !grantType.isEmpty(), "MISSING_GRANT_TYPE");
        check("refresh_token".equals(grantType), "INVALID_GRANT_TYPE");
        check(refreshToken != null && !refreshToken.isEmpty(), "MISSING_REFRESH_TOKEN");

        Map<String, Object> record;
        try {
            // Space is never valid Base64; restore '+' mangled by unescaped form transport.
            record = MAPPER.readValue(Base64.getDecoder().decode(refreshToken.replace(' ', '+')),
                    new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw badRequest("INVALID_REFRESH_TOKEN");
        }
        check(record.containsKey("_AuthEmulatorRefreshToken"), "INVALID_REFRESH_TOKEN");
        check(project.equals(record.get("projectId")), "INVALID_REFRESH_TOKEN");

        StoredUser user = getUser(project, str(record.get("localId")));
        check(user != null, "INVALID_REFRESH_TOKEN");
        check(!user.isDisabled(), "USER_DISABLED");

        @SuppressWarnings("unchecked")
        Map<String, Object> extraClaims = record.get("extraClaims") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        Map<String, Object> tokens = issueTokens(project, user, str(record.get("provider")), extraClaims);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id_token", tokens.get("idToken"));
        response.put("access_token", tokens.get("idToken"));
        response.put("expires_in", tokens.get("expiresIn"));
        response.put("refresh_token", tokens.get("refreshToken"));
        response.put("token_type", "Bearer");
        response.put("user_id", user.getLocalId());
        response.put("project_id", ProjectNumbers.of(project));
        return response;
    }

    // ── emulator management ───────────────────────────────────────────────────

    public void deleteAllAccounts(String project) {
        String prefix = "projects/" + project + "/users/";
        synchronized (accountLock(project)) {
            for (String key : List.copyOf(userStore.keys())) {
                if (key.startsWith(prefix)) {
                    userStore.delete(key);
                }
            }
        }
    }

    // ── tokens ────────────────────────────────────────────────────────────────

    Map<String, Object> issueTokens(String project, StoredUser user, String provider,
                                    Map<String, Object> extraClaims) {
        user.setLastRefreshAt(Instant.now().toString());
        putUser(project, user);

        Map<String, Object> refreshRecord = new LinkedHashMap<>();
        refreshRecord.put("_AuthEmulatorRefreshToken", "DO NOT MODIFY");
        refreshRecord.put("localId", user.getLocalId());
        refreshRecord.put("provider", provider);
        refreshRecord.put("extraClaims", extraClaims);
        refreshRecord.put("projectId", project);
        String refreshToken;
        try {
            refreshToken = Base64.getEncoder().encodeToString(
                    MAPPER.writeValueAsBytes(refreshRecord));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encode refresh token", e);
        }

        Map<String, Object> tokens = new LinkedHashMap<>();
        tokens.put("idToken", generateIdToken(project, user, provider, extraClaims));
        tokens.put("refreshToken", refreshToken);
        tokens.put("expiresIn", String.valueOf(TOKEN_EXPIRES_IN_SECONDS));
        return tokens;
    }

    private String generateIdToken(String project, StoredUser user, String provider,
                                   Map<String, Object> extraClaims) {
        long iat = Instant.now().getEpochSecond();
        Map<String, Object> payload = new LinkedHashMap<>();
        if (user.getDisplayName() != null) {
            payload.put("name", user.getDisplayName());
        }
        if (user.getPhotoUrl() != null) {
            payload.put("picture", user.getPhotoUrl());
        }
        if (user.getCustomAttributes() != null) {
            try {
                payload.putAll(MAPPER.readValue(user.getCustomAttributes(),
                        new TypeReference<Map<String, Object>>() {}));
            } catch (Exception ignored) {
                // stored attributes were validated on write
            }
        }
        payload.putAll(extraClaims);
        if (user.getEmail() != null) {
            payload.put("email", user.getEmail());
            payload.put("email_verified", Boolean.TRUE.equals(user.getEmailVerified()));
        }
        if (user.getPhoneNumber() != null) {
            payload.put("phone_number", user.getPhoneNumber());
        }
        if ("anonymous".equals(provider)) {
            payload.put("provider_id", "anonymous");
        }
        payload.put("auth_time", authTimeSeconds(user));
        payload.put("user_id", user.getLocalId());

        Map<String, Object> identities = new LinkedHashMap<>();
        if (user.getEmail() != null) {
            identities.put("email", List.of(user.getEmail()));
        }
        if (user.getProviderUserInfo() != null) {
            for (ProviderUserInfo info : user.getProviderUserInfo()) {
                if (!"password".equals(info.getProviderId()) && info.getRawId() != null) {
                    identities.put(info.getProviderId(), List.of(info.getRawId()));
                }
            }
        }
        Map<String, Object> firebase = new LinkedHashMap<>();
        firebase.put("identities", identities);
        firebase.put("sign_in_provider", provider);
        payload.put("firebase", firebase);

        payload.put("iat", iat);
        payload.put("exp", iat + TOKEN_EXPIRES_IN_SECONDS);
        payload.put("aud", project);
        payload.put("iss", "https://securetoken.google.com/" + project);
        payload.put("sub", user.getLocalId());
        return FirebaseJwt.sign(payload);
    }

    record VerifiedIdToken(StoredUser user, Map<String, Object> payload) {}

    StoredUser parseIdToken(String project, String idToken) {
        return verifyIdToken(project, idToken).user();
    }

    VerifiedIdToken verifyIdToken(String project, String idToken) {
        Map<String, Object> payload = FirebaseJwt.decodePayload(idToken);
        check(payload != null, "INVALID_ID_TOKEN");
        StoredUser user = getUser(project, str(payload.get("user_id")));
        check(user != null, "USER_NOT_FOUND");
        if (user.getValidSince() != null && payload.get("iat") instanceof Number iat) {
            check(iat.longValue() >= Long.parseLong(user.getValidSince()), "TOKEN_EXPIRED");
        }
        check(!user.isDisabled(), "USER_DISABLED");
        return new VerifiedIdToken(user, payload);
    }

    // ── claims validation ─────────────────────────────────────────────────────

    private void validateSerializedCustomClaims(String serialized) {
        check(serialized.length() <= 1000, "CLAIMS_TOO_LARGE");
        Object parsed;
        try {
            parsed = MAPPER.readValue(serialized, Object.class);
        } catch (Exception e) {
            throw badRequest("INVALID_CLAIMS");
        }
        validateCustomClaims(parsed);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> validateCustomClaims(Object claims) {
        check(claims instanceof Map, "INVALID_CLAIMS");
        Map<String, Object> map = (Map<String, Object>) claims;
        for (String key : map.keySet()) {
            check(!RESERVED_CLAIMS.contains(key), "FORBIDDEN_CLAIM : " + key);
        }
        return map;
    }

    // ── user store helpers ────────────────────────────────────────────────────

    private Object accountLock(String project) {
        return accountLocks[Math.floorMod(project.hashCode(), accountLocks.length)];
    }

    private static Object[] createLocks() {
        Object[] stripes = new Object[LOCK_STRIPES];
        Arrays.setAll(stripes, ignored -> new Object());
        return stripes;
    }

    StoredUser getUser(String project, String localId) {
        if (localId == null) {
            return null;
        }
        return userStore.get(userKey(project, localId)).map(this::parseUser).orElse(null);
    }

    private void putUser(String project, StoredUser user) {
        syncPasswordAndPhoneProviders(user);
        try {
            userStore.put(userKey(project, user.getLocalId()), MAPPER.writeValueAsString(user));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize user", e);
        }
    }

    StoredUser findByEmail(String project, String email) {
        return listUsers(project).stream()
                .filter(u -> email.equals(u.getEmail()))
                .findFirst()
                .orElse(null);
    }

    private StoredUser findByPhoneNumber(String project, String phoneNumber) {
        return listUsers(project).stream()
                .filter(u -> phoneNumber.equals(u.getPhoneNumber()))
                .findFirst()
                .orElse(null);
    }

    private StoredUser findByProvider(String project, ProviderUserInfo wanted) {
        return listUsers(project).stream()
                .filter(u -> hasProvider(u, wanted))
                .findFirst()
                .orElse(null);
    }

    private List<StoredUser> listUsers(String project) {
        String prefix = "projects/" + project + "/users/";
        return userStore.scan(k -> k.startsWith(prefix)).stream()
                .map(this::parseUser)
                .sorted(Comparator.comparing(StoredUser::getLocalId))
                .toList();
    }

    private StoredUser parseUser(String json) {
        try {
            return MAPPER.readValue(json, StoredUser.class);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse stored user", e);
        }
    }

    private static String userKey(String project, String localId) {
        return "projects/" + project + "/users/" + localId;
    }

    // ── small helpers ─────────────────────────────────────────────────────────

    private void setPassword(StoredUser user, String password) {
        String salt = randomSalt();
        user.setSalt(salt);
        user.setPasswordHash(hashPassword(password, salt));
        user.setPasswordUpdatedAt(Instant.now().toEpochMilli());
        user.setValidSince(String.valueOf(Instant.now().getEpochSecond()));
    }

    private static void syncPasswordAndPhoneProviders(StoredUser user) {
        List<ProviderUserInfo> providers = new ArrayList<>(
                user.getProviderUserInfo() == null ? List.of() : user.getProviderUserInfo());
        providers.removeIf(FirebaseAuthService::isPasswordOrPhone);
        if (user.getEmail() != null && user.getPasswordHash() != null) {
            providers.add(ProviderUserInfo.password(user.getEmail(), user.getDisplayName(), user.getPhotoUrl()));
        }
        if (user.getPhoneNumber() != null) {
            providers.add(ProviderUserInfo.phone(user.getPhoneNumber()));
        }
        user.setProviderUserInfo(providers.isEmpty() ? null : providers);
    }

    private static String randomSalt() {
        return "fakeSalt" + randomId(20);
    }

    private static String hashPassword(String password, String salt) {
        return "fakeHash:salt=" + salt + ":password=" + password;
    }

    private static long authTimeSeconds(StoredUser user) {
        if (user.getLastLoginAt() != null) {
            return Long.parseLong(user.getLastLoginAt()) / 1000;
        }
        if (user.getLastRefreshAt() != null) {
            return Instant.parse(user.getLastRefreshAt()).getEpochSecond();
        }
        return Instant.now().getEpochSecond();
    }

    private static boolean isValidEmail(String email) {
        return email.matches("^[^@]+@[^@]+$");
    }

    private static String canonicalizeEmail(String email) {
        return email.toLowerCase();
    }

    static String randomId(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHANUMERIC.charAt(RANDOM.nextInt(ALPHANUMERIC.length())));
        }
        return sb.toString();
    }

    private static void addUser(List<StoredUser> users, Set<String> seen, StoredUser user) {
        if (user != null && seen.add(user.getLocalId())) {
            users.add(user);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isEmpty();
    }

    private static String str(Object value) {
        if (value == null) {
            return null;
        }
        return value instanceof String s ? s : String.valueOf(value);
    }

    private static Boolean bool(Object value) {
        if (value == null) {
            return false;
        }
        return value instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(value));
    }

    @SuppressWarnings("unchecked")
    private static List<String> strList(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            return list.stream().map(FirebaseAuthService::str).toList();
        }
        return List.of(str(value));
    }
}
