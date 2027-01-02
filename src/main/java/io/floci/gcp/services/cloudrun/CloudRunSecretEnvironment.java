package io.floci.gcp.services.cloudrun;

import com.google.cloud.run.v2.EnvVar;
import com.google.cloud.run.v2.Revision;
import com.google.cloud.run.v2.SecretKeySelector;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.services.iam.IamPrincipal;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.authorization.IamAuthorizationService;
import io.floci.gcp.services.iam.model.StoredServiceAccount;
import io.floci.gcp.services.secretmanager.SecretManagerService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@ApplicationScoped
class CloudRunSecretEnvironment {

    private static final Set<String> PLATFORM_NAMES = Set.of("PORT", "K_SERVICE", "K_REVISION", "K_CONFIGURATION");
    private static final Pattern SECRET = Pattern.compile(
            "(projects/(?:[0-9]+|[a-z][a-z0-9.:-]*)/secrets/)?[a-zA-Z0-9_-]{1,255}");
    private final ProjectRegistry projects;
    private final SecretManagerService secrets;
    private final IamService accounts;
    private final IamAuthorizationService authorization;

    @Inject
    CloudRunSecretEnvironment(ProjectRegistry projects, SecretManagerService secrets,
                              IamService accounts, IamAuthorizationService authorization) {
        this.projects = projects;
        this.secrets = secrets;
        this.accounts = accounts;
        this.authorization = authorization;
    }

    static void validateVariables(List<EnvVar> variables) {
        Map<String, EnvVar> seen = new HashMap<>();
        for (EnvVar variable : variables) {
            String name = variable.getName();
            // Docker splits NAME=value at the first '=' even for literal neighbors of a secret.
            if (name.contains("=") || name.indexOf(0) >= 0) {
                throw GcpException.invalidArgument("Invalid Cloud Run environment variable name");
            }
            EnvVar previous = seen.put(name, variable);
            if (previous != null && (previous.hasValueSource() || variable.hasValueSource())) {
                throw GcpException.invalidArgument("Cloud Run secret environment variable names must be unique");
            }
            if (variable.hasValueSource()) {
                validate(variable);
            }
        }
    }

    static void validate(EnvVar env) {
        String name = env.getName();
        if (name.isBlank() || name.codePointCount(0, name.length()) > 32768
                || name.startsWith("X_GOOGLE_") || PLATFORM_NAMES.contains(name)) {
            throw GcpException.invalidArgument("Invalid Cloud Run secret environment variable name");
        }
        if (!env.getValueSource().hasSecretKeyRef()) {
            throw GcpException.invalidArgument("Cloud Run execution requires valueSource.secretKeyRef");
        }
        SecretKeySelector selector = env.getValueSource().getSecretKeyRef();
        if (!SECRET.matcher(selector.getSecret()).matches()) {
            throw GcpException.invalidArgument("Invalid Cloud Run secretKeyRef.secret");
        }
        if (!selector.getVersion().matches("latest|[1-9][0-9]*")) {
            throw GcpException.invalidArgument("Cloud Run secretKeyRef.version must be a positive integer or latest");
        }
    }

    void checkAccess(String project, Revision revision, EnvVar env) {
        RuntimeAccount account = runtimeAccount(project, revision);
        authorization.requireActAs(account.resource());
        secrets.checkVersionAccess(versionName(project, env), account.principal());
    }

    String resolve(String project, Revision revision, EnvVar env) {
        byte[] bytes = secrets.accessSecretPayload(versionName(project, env), runtimeAccount(project, revision).principal());
        try {
            String value = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (value.indexOf(0) < 0) {
                return value;
            }
        } catch (CharacterCodingException ignored) {
            // Binary payloads cannot be represented faithfully in a Docker environment.
        }
        throw GcpException.failedPrecondition("Secret environment values must be UTF-8 without NUL");
    }

    private String versionName(String project, EnvVar env) {
        SecretKeySelector selector = env.getValueSource().getSecretKeyRef();
        String secret = selector.getSecret();
        if (!secret.contains("/")) {
            secret = "projects/" + project + "/secrets/" + secret;
        }
        return projects.canonicalResourceName(secret) + "/versions/" + selector.getVersion();
    }

    private RuntimeAccount runtimeAccount(String project, Revision revision) {
        String number = ProjectRegistry.isNumber(project) ? project : ProjectNumbers.of(project);
        String defaultEmail = number + "-compute@developer.gserviceaccount.com";
        String email = revision.getServiceAccount();
        if (email.isEmpty() || email.equals(defaultEmail)) {
            // The emulator does not provision the implicit Compute Engine account in IAM.
            return new RuntimeAccount(project, defaultEmail);
        }
        if (email.isBlank()) {
            throw GcpException.invalidArgument("Invalid Cloud Run service account");
        }
        if (!authorization.enabled()) {
            return new RuntimeAccount(project, email);
        }
        StoredServiceAccount account = accounts.findServiceAccount(email)
                .filter(stored -> email.equals(stored.getEmail()) && !stored.isDisabled())
                .orElseThrow(() -> GcpException.permissionDenied("Cloud Run service account is unavailable"));
        return new RuntimeAccount(account.getProjectId(), account.getEmail());
    }

    private record RuntimeAccount(String project, String email) {
        IamResource resource() {
            String name = "projects/" + project + "/serviceAccounts/" + email;
            return IamResource.projectChild("iam.googleapis.com", "ServiceAccount", name, name);
        }

        IamPrincipal principal() {
            return IamPrincipal.serviceAccount(email);
        }
    }
}
