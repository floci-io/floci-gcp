package io.floci.gcp.services.tasks;

import com.google.cloud.tasks.v2.AppEngineHttpRequest;
import com.google.cloud.tasks.v2.HttpMethod;
import com.google.cloud.tasks.v2.HttpRequest;
import com.google.cloud.tasks.v2.Task;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import io.floci.gcp.services.tasks.model.StoredTask;

import java.time.Instant;
import java.util.Map;

/** Proto and model mapping for Cloud Tasks tasks, shared by the gRPC and REST transports. */
final class TaskMapper {

    private TaskMapper() {}

    /** Creates the task in {@code queueName} from the request's {@code Task}; its name only supplies the id. */
    static StoredTask create(CloudTasksService service, String queueName, Task t) {
        String taskId = lastSegment(t.getName());

        String taskType;
        String httpMethod = null;
        String url = null;
        Map<String, String> headers = null;
        byte[] body = null;
        String appEngineHttpMethod = null;
        String relativeUri = null;
        String scheduleTime = null;

        if (t.hasHttpRequest()) {
            taskType = "HTTP";
            HttpRequest hr = t.getHttpRequest();
            httpMethod = hr.getHttpMethod().name();
            url = hr.getUrl();
            headers = hr.getHeadersMap();
            body = hr.getBody().toByteArray();
        } else if (t.hasAppEngineHttpRequest()) {
            taskType = "APP_ENGINE";
            AppEngineHttpRequest ae = t.getAppEngineHttpRequest();
            appEngineHttpMethod = ae.getHttpMethod().name();
            relativeUri = ae.getRelativeUri();
            headers = ae.getHeadersMap();
            body = ae.getBody().toByteArray();
        } else {
            taskType = "HTTP";
        }

        if (t.hasScheduleTime()) {
            scheduleTime = Instant.ofEpochSecond(
                    t.getScheduleTime().getSeconds(), t.getScheduleTime().getNanos()).toString();
        }

        return service.createTask(queueName, taskId, taskType,
                httpMethod, url, headers, body, appEngineHttpMethod, relativeUri, scheduleTime);
    }

    static Task toProto(StoredTask stored) {
        Task.Builder builder = Task.newBuilder()
                .setName(stored.getName())
                .setCreateTime(toTimestamp(stored.getCreateTime()))
                .setScheduleTime(toTimestamp(stored.getScheduleTime()))
                .setDispatchCount(stored.getDispatchCount())
                .setResponseCount(stored.getResponseCount());

        if ("APP_ENGINE".equals(stored.getTaskType())) {
            AppEngineHttpRequest.Builder ae = AppEngineHttpRequest.newBuilder();
            if (stored.getAppEngineHttpMethod() != null) {
                ae.setHttpMethod(httpMethod(stored.getAppEngineHttpMethod()));
            }
            if (stored.getRelativeUri() != null) {
                ae.setRelativeUri(stored.getRelativeUri());
            }
            if (stored.getHeaders() != null) {
                ae.putAllHeaders(stored.getHeaders());
            }
            if (stored.getBody() != null && stored.getBody().length > 0) {
                ae.setBody(ByteString.copyFrom(stored.getBody()));
            }
            builder.setAppEngineHttpRequest(ae.build());
        } else {
            HttpRequest.Builder hr = HttpRequest.newBuilder();
            if (stored.getUrl() != null) {
                hr.setUrl(stored.getUrl());
            }
            if (stored.getHttpMethod() != null) {
                hr.setHttpMethod(httpMethod(stored.getHttpMethod()));
            }
            if (stored.getHeaders() != null) {
                hr.putAllHeaders(stored.getHeaders());
            }
            if (stored.getBody() != null && stored.getBody().length > 0) {
                hr.setBody(ByteString.copyFrom(stored.getBody()));
            }
            builder.setHttpRequest(hr.build());
        }

        return builder.build();
    }

    private static Timestamp toTimestamp(String isoTime) {
        if (isoTime == null) {
            return Timestamp.getDefaultInstance();
        }
        try {
            Instant instant = Instant.parse(isoTime);
            return Timestamp.newBuilder()
                    .setSeconds(instant.getEpochSecond())
                    .setNanos(instant.getNano())
                    .build();
        } catch (Exception e) {
            return Timestamp.getDefaultInstance();
        }
    }

    private static HttpMethod httpMethod(String name) {
        try {
            return HttpMethod.valueOf(name);
        } catch (IllegalArgumentException e) {
            return HttpMethod.HTTP_METHOD_UNSPECIFIED;
        }
    }

    static String lastSegment(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        int idx = name.lastIndexOf('/');
        return idx >= 0 ? name.substring(idx + 1) : name;
    }
}
