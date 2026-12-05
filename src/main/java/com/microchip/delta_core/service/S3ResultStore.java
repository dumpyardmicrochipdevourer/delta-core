package com.microchip.delta_core.service;

import com.microchip.delta_core.config.DeltaProperties;
import com.microchip.delta_core.domain.Job;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;

/**
 * Stores public Delta results in an isolated S3 prefix. Telegram results stay on disk because
 * the local Bot API server consumes filesystem paths. If S3 is temporarily unavailable, public
 * results also remain local so a storage outage does not turn a successful download into a loss.
 */
@Component
public class S3ResultStore {

    private static final Logger log = LoggerFactory.getLogger(S3ResultStore.class);
    private static final String SCHEME = "s3://";
    private static final String PREFIX = "delta/results/";

    private S3Client client;
    private final String bucket;
    private final long maxBytes;
    private final Map<String, Long> jobBytes = new ConcurrentHashMap<>();
    private long usedBytes;

    public S3ResultStore(DeltaProperties properties) {
        DeltaProperties.S3 config = properties.s3();
        this.bucket = config.bucket();
        this.maxBytes = config.maxBytes();
        if (!config.enabled()) {
            client = null;
            return;
        }
        if (config.endpoint().isBlank() || bucket.isBlank()) {
            throw new IllegalStateException("Delta S3 is enabled but endpoint or bucket is empty");
        }
        client = S3Client.builder()
                .endpointOverride(URI.create(config.endpoint()))
                .region(Region.of(config.region()))
                .credentialsProvider(DefaultCredentialsProvider.create())
                .forcePathStyle(true)
                .serviceConfiguration(c -> c.chunkedEncodingEnabled(false))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofMinutes(2)))
                .build();
        try {
            client.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(bucket).prefix(PREFIX).build())
                    .contents().forEach(object -> {
                        String relative = object.key().substring(PREFIX.length());
                        String job = relative.split("/", 2)[0];
                        jobBytes.merge(job, object.size(), Long::sum);
                        usedBytes += object.size();
                    });
            log.info("Delta S3 result storage ready: {} bytes used of {}", usedBytes, maxBytes);
        } catch (RuntimeException e) {
            log.warn("Delta S3 inventory unavailable; keeping results on local disk", e);
            client.close();
            client = null;
        }
    }

    public synchronized Job.Result store(String jobId, Job.Result result) {
        if (client == null || result.archive()) {
            return result;
        }
        List<java.nio.file.Path> files = new ArrayList<>();
        try {
            java.nio.file.Path file = java.nio.file.Path.of(result.file());
            files.add(file);
            if (result.thumb() != null) files.add(java.nio.file.Path.of(result.thumb()));
            if (result.cover() != null) files.add(java.nio.file.Path.of(result.cover()));
            if (result.collage() != null) files.add(java.nio.file.Path.of(result.collage()));
            long total = files.stream().distinct().mapToLong(p -> {
                try { return java.nio.file.Files.size(p); }
                catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            }).sum();
            if (total > maxBytes - usedBytes) {
                log.warn("{}: Delta S3 quota reached; keeping result on local disk", jobId);
                return result;
            }
            String prefix = PREFIX + jobId + "/";
            Map<java.nio.file.Path, String> refs = new java.util.HashMap<>();
            for (java.nio.file.Path path : files.stream().distinct().toList()) {
                String key = prefix + path.getFileName();
                client.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromFile(path));
                refs.put(path, SCHEME + key);
            }
            long stored = total;
            usedBytes += stored;
            jobBytes.put(jobId, stored);
            return new Job.Result(refs.get(java.nio.file.Path.of(result.file())), result.fileName(), result.sizeBytes(),
                    result.width(), result.height(), result.duration(), ref(refs, result.thumb()), result.artist(),
                    ref(refs, result.cover()), result.deliverAs(), result.files(), ref(refs, result.collage()),
                    result.archive());
        } catch (RuntimeException e) {
            log.warn("{}: failed to place result in S3; keeping local copy", jobId, e);
            try {
                deletePrefix(PREFIX + jobId + "/");
            } catch (RuntimeException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
                log.warn("{}: could not clean partial S3 upload", jobId, cleanupFailure);
            }
            return result;
        }
    }

    public boolean isRemote(String ref) {
        return ref != null && ref.startsWith(SCHEME);
    }

    public ResponseInputStream<GetObjectResponse> open(String ref, String range) {
        String key = ref.substring(SCHEME.length());
        GetObjectRequest.Builder request = GetObjectRequest.builder().bucket(bucket).key(key);
        if (range != null) request.range(range);
        return client.getObject(request.build());
    }

    public byte[] read(String ref) throws IOException {
        try (InputStream input = open(ref, null)) {
            return input.readAllBytes();
        }
    }

    public synchronized void delete(Job.Result result) {
        if (result == null || !isRemote(result.file())) return;
        String prefix = PREFIX + result.file().substring((SCHEME + PREFIX).length()).split("/", 2)[0] + "/";
        deletePrefix(prefix);
        String jobId = prefix.substring(PREFIX.length(), prefix.length() - 1);
        usedBytes -= jobBytes.getOrDefault(jobId, 0L);
        jobBytes.remove(jobId);
    }

    public synchronized void reconcile(Collection<Job> jobs) {
        if (client == null) return;
        Set<String> live = jobs.stream()
                .filter(job -> job.getState() == com.microchip.delta_core.domain.JobState.DONE)
                .filter(job -> job.getResult() != null && isRemote(job.getResult().file()))
                .map(Job::getId)
                .collect(Collectors.toSet());
        for (String jobId : List.copyOf(jobBytes.keySet())) {
            if (!live.contains(jobId)) {
                deletePrefix(PREFIX + jobId + "/");
                usedBytes -= jobBytes.getOrDefault(jobId, 0L);
                jobBytes.remove(jobId);
                log.info("{}: removed orphaned Delta S3 result", jobId);
            }
        }
    }

    private void deletePrefix(String prefix) {
        if (client == null) return;
        client.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).build())
                .contents().forEach(object -> client.deleteObject(r -> r.bucket(bucket).key(object.key())));
    }

    private static String ref(Map<java.nio.file.Path, String> refs, String path) {
        return path == null ? null : refs.get(java.nio.file.Path.of(path));
    }

    @PreDestroy
    void close() {
        if (client != null) client.close();
    }
}
