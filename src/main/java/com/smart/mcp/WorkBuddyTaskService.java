package com.smart.mcp;

import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "workbuddy.business-enabled", havingValue = "true")
final class WorkBuddyTaskService {
    private static final Duration RETENTION = Duration.ofMinutes(15);
    private static final int MAX_TASKS = 128;
    private final Map<Key, Task> tasks = new HashMap<>();
    private final ObjectMapper mapper;
    private final Path directory;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16));

    WorkBuddyTaskService(ObjectMapper mapper, @Value("${workbuddy.task-directory:./workbuddy-tasks}") String directory) throws IOException {
        this.mapper = mapper;
        this.directory = Files.createDirectories(Path.of(directory).toAbsolutePath());
        try (var files = Files.newDirectoryStream(this.directory, "*.json")) {
            for (Path file : files) {
                Stored stored = mapper.readValue(file.toFile(), Stored.class);
                Task task = new Task(stored.requestHash(), null);
                task.snapshot = stored.snapshot();
                task.finishedAt = stored.finishedAt();
                if (task.finishedAt == null) complete(stored.key(), task, "STREAM_INTERRUPTED", null);
                tasks.put(stored.key(), task);
            }
        }
        expire();
    }

    synchronized Snapshot submit(SmartAiChatClient.UserCredential credential, String requestId,
            Request request, Function<Cancellation, SmartAiChatClient.Reply> operation) {
        if (requestId.length() > 128) throw new IllegalArgumentException("Request ID exceeds 128 characters");
        if (request.question().isBlank() || request.question().length() > 4000)
            throw new IllegalArgumentException("Invalid question length");
        expire();
        Owner owner = owner(credential);
        Key key = new Key(owner, requestId);
        String requestHash = hash(mapper.valueToTree(request).toString());
        Task previous = tasks.get(key);
        if (previous != null) {
            if (!previous.requestHash.equals(requestHash)) throw new IllegalArgumentException("Request ID already used");
            return previous.snapshot;
        }
        if (tasks.size() >= MAX_TASKS) throw new java.util.concurrent.RejectedExecutionException();
        if (request.conversationId() != null && tasks.entrySet().stream().anyMatch(entry ->
                owner.equals(entry.getKey().owner()) && entry.getValue().finishedAt == null
                        && request.conversationId().equals(entry.getValue().conversationId))) {
            throw new java.util.concurrent.RejectedExecutionException();
        }
        Task task = new Task(requestHash, request.conversationId());
        task.work = () -> run(key, task, operation);
        persist(key, task);
        try {
            workers.execute(task.work);
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            delete(task);
            throw busy;
        }
        tasks.put(key, task);
        return task.snapshot;
    }

    synchronized Snapshot status(SmartAiChatClient.UserCredential credential, String taskId) {
        return find(credential, taskId).snapshot;
    }

    Snapshot cancel(SmartAiChatClient.UserCredential credential, String taskId) {
        Task task;
        synchronized (this) {
            var entry = findEntry(credential, taskId);
            task = entry.getValue();
            if (task.finishedAt != null || task.cancellation.requested) return task.snapshot;
            if ("QUEUED".equals(task.snapshot.status())) {
                workers.remove(task.work);
                task.work = null;
                complete(entry.getKey(), task, "CANCELLED", null);
                return task.snapshot;
            }
            task.cancellation.requested = true;
            task.snapshot = new Snapshot(taskId, "CANCEL_REQUESTED", null);
        }
        Thread.startVirtualThread(task.cancellation::closeResponse);
        return status(credential, taskId);
    }

    private Task find(SmartAiChatClient.UserCredential credential, String taskId) {
        return findEntry(credential, taskId).getValue();
    }

    private Map.Entry<Key, Task> findEntry(SmartAiChatClient.UserCredential credential, String taskId) {
        expire();
        Owner owner = owner(credential);
        return tasks.entrySet().stream().filter(entry -> owner.equals(entry.getKey().owner()))
                .filter(entry -> taskId.equals(entry.getValue().snapshot.taskId()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Task unavailable"));
    }

    private void run(Key key, Task task, Function<Cancellation, SmartAiChatClient.Reply> operation) {
        synchronized (this) {
            if (task.finishedAt != null) return;
            task.snapshot = new Snapshot(task.snapshot.taskId(), "RUNNING", null);
        }
        SmartAiChatClient.Reply reply = null;
        try {
            reply = operation.apply(task.cancellation);
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("WorkBuddy task {} failed ({})",
                    task.snapshot.taskId(), failure.getClass().getSimpleName());
        } finally {
            synchronized (this) {
                String status = reply == null ? "FAILED" : reply.result().status();
                if (task.cancellation.requested && (reply == null || "STREAM_INTERRUPTED".equals(status))) {
                    status = "STREAM_INTERRUPTED";
                }
                complete(key, task, status, reply);
                task.work = null;
            }
        }
    }

    @Scheduled(fixedDelay = 60_000)
    synchronized void expire() {
        Instant cutoff = Instant.now().minus(RETENTION);
        tasks.values().removeIf(task -> {
            if (task.finishedAt == null || !task.finishedAt.isBefore(cutoff)) return false;
            delete(task);
            return true;
        });
    }

    private Owner owner(SmartAiChatClient.UserCredential credential) {
        return new Owner(credential.tenantId(), credential.identityId(), hash(credential.token()));
    }

    private String hash(String value) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private void complete(Key key, Task task, String status, SmartAiChatClient.Reply reply) {
        task.snapshot = new Snapshot(task.snapshot.taskId(), status, reply);
        task.finishedAt = Instant.now();
        persist(key, task);
    }

    private void persist(Key key, Task task) {
        Path target = file(task);
        Path temporary = directory.resolve(task.snapshot.taskId() + ".tmp");
        try {
            mapper.writeValue(temporary.toFile(), new Stored(key, task.requestHash, task.snapshot, task.finishedAt));
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not store WorkBuddy task", failure);
        }
    }

    private Path file(Task task) {
        return directory.resolve(UUID.fromString(task.snapshot.taskId()) + ".json");
    }

    private void delete(Task task) {
        try {
            Files.deleteIfExists(file(task));
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not expire WorkBuddy task", failure);
        }
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }

    record Request(String conversationId, String question, SmartAiChatClient.Selection selection) {}
    record Snapshot(String taskId, String status, SmartAiChatClient.Reply reply) {}
    private record Owner(String tenant, String identity, String tokenHash) {}
    private record Key(Owner owner, String requestId) {}
    private record Stored(Key key, String requestHash, Snapshot snapshot, Instant finishedAt) {}

    private static final class Task {
        private final String requestHash;
        private final String conversationId;
        private Snapshot snapshot = new Snapshot(UUID.randomUUID().toString(), "QUEUED", null);
        private Instant finishedAt;
        private Runnable work;
        private final Cancellation cancellation = new Cancellation();

        private Task(String requestHash, String conversationId) {
            this.requestHash = requestHash;
            this.conversationId = conversationId;
        }
    }

    static final class Cancellation {
        private volatile boolean requested;
        private volatile Runnable close;

        void check() {
            if (requested) throw new java.util.concurrent.CancellationException();
        }

        void attach(Runnable closeResponse) {
            close = closeResponse;
            if (requested) {
                detach();
                check();
            }
        }

        void detach() {
            close = null;
        }

        void closeResponse() {
            Runnable action = close;
            if (action != null) action.run();
        }
    }
}
