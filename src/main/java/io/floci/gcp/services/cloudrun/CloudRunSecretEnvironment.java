package io.floci.gcp.services.cloudrun;

import com.google.cloud.run.v2.EnvVar;
import com.google.cloud.run.v2.Revision;
import com.google.cloud.run.v2.SecretKeySelector;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.services.iam.IamPrincipal;
import io.floci.gcp.services.secretmanager.SecretManagerService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

@ApplicationScoped
class CloudRunSecretEnvironment {

    private static final Pattern SECRET = Pattern.compile(
            "(projects/(?:[0-9]+|[a-z][a-z0-9.:-]*)/secrets/)?[a-zA-Z0-9_-]{1,255}");
    private final ProjectRegistry projects;
    private final SecretManagerService secrets;

    @Inject
    CloudRunSecretEnvironment(ProjectRegistry projects, SecretManagerService secrets) {
        this.projects = projects;
        this.secrets = secrets;
    }

    static void validate(EnvVar env) {
        if (env.getName().isBlank() || env.getName().contains("=") || env.getName().indexOf(0) >= 0) {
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
        secrets.checkVersionAccess(versionName(project, env), identity(project, revision));
    }

    String resolve(String project, Revision revision, EnvVar env) {
        byte[] bytes = secrets.accessSecretPayload(versionName(project, env), identity(project, revision));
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

    private static IamPrincipal identity(String project, Revision revision) {
        String email = revision.getServiceAccount();
        if (email.isEmpty()) {
            String number = ProjectRegistry.isNumber(project) ? project : ProjectNumbers.of(project);
            email = number + "-compute@developer.gserviceaccount.com";
        }
        if (email.isBlank()) {
            throw GcpException.invalidArgument("Invalid Cloud Run service account");
        }
        return IamPrincipal.serviceAccount(email);
    }
}
