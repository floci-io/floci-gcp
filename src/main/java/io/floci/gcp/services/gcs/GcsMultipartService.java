package io.floci.gcp.services.gcs;

import io.floci.core.storage.StorageBackend;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.gcs.model.GcsMultipartUpload;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@ApplicationScoped
public class GcsMultipartService {
    private final GcsService gcs;
    private final StorageBackend<String, GcsMultipartUpload> uploads;
    @Inject
    public GcsMultipartService(GcsService gcs) {
        this.gcs = gcs;
        uploads = gcs.multipartUploads();
    }
    public GcsMultipartUpload initiate(String bucket, String object, String type, Map<String,String> metadata) {
        return gcs.withMultipartBucketLock(bucket, () -> {
            gcs.getBucket(bucket);
            GcsMultipartUpload upload = new GcsMultipartUpload();
            upload.id = UUID.randomUUID().toString(); upload.bucket = bucket; upload.object = object;
            upload.contentType = type; upload.metadata = metadata; upload.initiated = Instant.now().toString();
            uploads.put(upload.id, upload); uploads.checkpoint(); return upload;
        });
    }
    public GcsMultipartUpload get(String bucket, String object, String id) {
        return gcs.withMultipartBucketLock(bucket, () -> {
            gcs.getBucket(bucket);
            GcsMultipartUpload upload = uploads.get(id).orElseThrow(() -> GcpException.notFound("The specified upload does not exist").withReason("NoSuchUpload"));
            if (!upload.bucket.equals(bucket) || !upload.object.equals(object)) { throw GcpException.notFound("The specified upload does not exist").withReason("NoSuchUpload"); }
            return upload;
        });
    }
    public GcsMultipartUpload.Part putPart(String bucket, String object, String id, int number, byte[] bytes, String contentMd5) {
        return gcs.withMultipartBucketLock(bucket, () -> {
            if (number < 1 || number > 10000) { throw GcpException.invalidArgument("Part number must be between 1 and 10000"); }
            GcsMultipartUpload upload = get(bucket, object, id);
            byte[] digest = md5(bytes);
            if (contentMd5 != null && !contentMd5.equals(Base64.getEncoder().encodeToString(digest))) {
                throw GcpException.invalidArgument("Content-MD5 does not match").withReason("BadDigest");
            }
            GcsMultipartUpload.Part part = new GcsMultipartUpload.Part(number, "\"" + HexFormat.of().formatHex(digest) + "\"", Instant.now().toString(), bytes.clone());
            upload.parts.put(number, part); uploads.put(id, upload); uploads.checkpoint(); return part;
        });
    }
    public GcsObjectMeta complete(String bucket, String object, String id, List<Map<String,String>> requested, String baseUrl) {
        return complete(bucket, object, id, requested, baseUrl, null);
    }
    public GcsObjectMeta complete(String bucket, String object, String id, List<Map<String,String>> requested,
            String baseUrl, Runnable requireOverwritePermission) {
        return gcs.withMultipartBucketLock(bucket, () -> {
            GcsMultipartUpload upload = get(bucket, object, id);
            if (requested.isEmpty() || requested.size() > 10000) { throw GcpException.invalidArgument("A part list is required").withReason("MalformedXML"); }
            int previous = 0;
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            MessageDigest partDigests = md5Digest();
            for (int i = 0; i < requested.size(); i++) {
                Map<String,String> item = requested.get(i);
                int number;
                try { number = Integer.parseInt(item.getOrDefault("PartNumber", "")); }
                catch (NumberFormatException e) { throw GcpException.invalidArgument("Invalid PartNumber").withReason("InvalidPart"); }
                if (number <= previous) { throw GcpException.invalidArgument("Parts must be in increasing order").withReason("InvalidPartOrder"); }
                previous = number;
                GcsMultipartUpload.Part part = upload.parts.get(number);
                if (part == null || !unquoted(part.etag()).equals(unquoted(item.get("ETag")))) { throw GcpException.notFound("The requested upload part was not found.").withReason("NoSuchPart"); }
                if (i < requested.size() - 1 && part.data().length < 5 * 1024 * 1024) { throw GcpException.invalidArgument("Non-final parts must contain at least 5 MiB").withReason("InvalidArgument"); }
                data.writeBytes(part.data());
                partDigests.update(HexFormat.of().parseHex(unquoted(part.etag())));
            }
            // GCS writes the ETag of a multipart object the way S3 does.
            String etag = HexFormat.of().formatHex(partDigests.digest()) + "-" + requested.size();
            GcsObjectMeta meta = gcs.putXmlMultipartObject(bucket, object, upload.contentType,
                    data.toByteArray(), etag, upload.metadata, baseUrl, requireOverwritePermission);
            uploads.delete(id); uploads.checkpoint(); return meta;
        });
    }
    public void abort(String bucket, String object, String id) {
        gcs.withMultipartBucketLock(bucket, () -> {
            get(bucket, object, id); uploads.delete(id); uploads.checkpoint();
            return null;
        });
    }
    public List<GcsMultipartUpload> list(String bucket, String prefix) {
        return gcs.withMultipartBucketLock(bucket, () -> {
            gcs.getBucket(bucket);
            return uploads.scan(k -> true).stream().filter(u -> u.bucket.equals(bucket) && u.object.startsWith(prefix == null ? "" : prefix))
                    .sorted(Comparator.comparing((GcsMultipartUpload u) -> u.object).thenComparing(u -> u.id)).toList();
        });
    }
    public List<GcsMultipartUpload.Part> listParts(String bucket, String object, String id, int marker) {
        return gcs.withMultipartBucketLock(bucket, () -> get(bucket, object, id).parts.values().stream()
                .filter(part -> part.number() > marker)
                .sorted(Comparator.comparingInt(GcsMultipartUpload.Part::number)).toList());
    }
    // GCS accepts a part receipt with or without its quotes (probed live on 2026-10-29).
    private static String unquoted(String etag) { return etag == null ? null : etag.replace("\"", ""); }
    private static byte[] md5(byte[] data) { return md5Digest().digest(data); }
    private static MessageDigest md5Digest() {
        try { return MessageDigest.getInstance("MD5"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
