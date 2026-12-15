package io.floci.gcp.core.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.protobuf.Any;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Maps {@link GcpException} to the canonical GCP REST error shape:
 * <pre>
 * {"error": {"code": 404, "message": "...", "status": "NOT_FOUND",
 *            "errors": [{"message": "...", "domain": "global", "reason": "notFound"}]}}
 * </pre>
 * The nested {@code errors[]} array (with {@code domain} and {@code reason}) mirrors the
 * legacy Google JSON API error format that some SDK retry/handling logic inspects.
 *
 * <p>Errors flagged with {@link GcpException#asPlainText()} skip that shape and carry the bare
 * message as {@code text/plain}, matching the few responses real GCS serves that way.
 */
@Provider
public class GcpExceptionMapper implements ExceptionMapper<GcpException> {

    /** Spelled out rather than built from {@link MediaType}, which drops the space and upper cases the charset. */
    private static final String PLAIN_TEXT_CONTENT_TYPE = "text/plain; charset=utf-8";

    @Override
    public Response toResponse(GcpException ex) {
        if (ex.isPlainText()) {
            return Response.status(ex.getHttpStatus())
                    .header(HttpHeaders.CONTENT_TYPE, PLAIN_TEXT_CONTENT_TYPE)
                    .entity(ex.getMessage())
                    .build();
        }
        String reason = ex.getReason() != null ? ex.getReason() : reasonFor(ex.getGcpStatus());
        List<Map<String, Object>> details = details(ex);
        return Response.status(ex.getHttpStatus())
                .type(MediaType.APPLICATION_JSON)
                .entity(new ErrorWrapper(new ErrorDetail(
                        ex.getHttpStatus(), ex.getMessage(), ex.getGcpStatus(),
                        List.of(new ErrorItem(ex.getMessage(), "global", reason)), details.isEmpty() ? null : details)))
                .build();
    }

    /** The {@code error.details} of {@code ex}'s REST body: its ErrorInfo, then its other details, as JSON. */
    public static List<Map<String, Object>> details(GcpException ex) {
        List<Map<String, Object>> details = new ArrayList<>();
        if (ex.getErrorInfo() != null) {
            GcpException.ErrorInfoDetail info = ex.getErrorInfo();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("@type", "type.googleapis.com/google.rpc.ErrorInfo");
            detail.put("reason", info.reason());
            detail.put("domain", info.domain());
            detail.put("metadata", info.metadata());
            details.add(detail);
        }
        for (Any detail : ex.getDetails()) {
            details.add(ProtoJson.printAsMap(detail));
        }
        return details;
    }

    /** Legacy Google JSON API {@code reason} code for a canonical GCP status. */
    private static String reasonFor(String gcpStatus) {
        return switch (gcpStatus) {
            case "NOT_FOUND" -> "notFound";
            case "ALREADY_EXISTS" -> "alreadyExists";
            case "INVALID_ARGUMENT" -> "invalid";
            case "OUT_OF_RANGE" -> "outOfRange";
            case "FAILED_PRECONDITION" -> "failedPrecondition";
            case "CONDITION_NOT_MET" -> "conditionNotMet";
            case "ABORTED" -> "aborted";
            case "PERMISSION_DENIED" -> "forbidden";
			case "UNAUTHENTICATED" -> "authError";
            case "RESOURCE_EXHAUSTED" -> "rateLimitExceeded";
            case "UNIMPLEMENTED" -> "notImplemented";
            case "DEADLINE_EXCEEDED" -> "deadlineExceeded";
            case "UNAVAILABLE" -> "backendError";
            case "INTERNAL" -> "internalError";
            default -> "backendError";
        };
    }

    @RegisterForReflection
    public record ErrorWrapper(@JsonProperty("error") ErrorDetail error) {}

    @RegisterForReflection
    public record ErrorDetail(@JsonProperty("code") int code,
                              @JsonProperty("message") String message,
                              @JsonProperty("status") String status,
                              @JsonProperty("errors") List<ErrorItem> errors,
                              @JsonInclude(JsonInclude.Include.NON_NULL)
                              @JsonProperty("details") List<Map<String, Object>> details) {

        public ErrorDetail(int code, String message, String status, List<ErrorItem> errors) {
            this(code, message, status, errors, null);
        }

        /** Builds a detail with the matching legacy {@code errors[]} entry derived from {@code status}. */
        public static ErrorDetail of(int code, String message, String status) {
            return new ErrorDetail(code, message, status,
                    List.of(new ErrorItem(message, "global", reasonFor(status))));
        }
    }

    @RegisterForReflection
    public record ErrorItem(@JsonProperty("message") String message,
                            @JsonProperty("domain") String domain,
                            @JsonProperty("reason") String reason) {}
}
