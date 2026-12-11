package org.example.frontendservice.Service;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class CacheWriteCoordinator {
    public enum Result { ACCEPTED, CONFLICT, UNAVAILABLE }
    public enum Outcome { COMMITTED, ABORTED }
    public record Fence(int id, UUID operationId, long baseVersion) { }
    public record Completion(Outcome outcome, long version) { }

    private final BookInfoCache cache;
    private final boolean enabled;
    // Always acquire the lifecycle lock before a per-key compute. Neither covers HTTP.
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private volatile Session session;

    public CacheWriteCoordinator(BookInfoCache cache,
                                 @Value("${cache.consistency-enabled:false}") boolean enabled) {
        this.cache = cache;
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean ready() {
        return !enabled || session != null;
    }

    void install(UUID epoch, List<Fence> pending) {
        Session next = new Session(Objects.requireNonNull(epoch));
        long installedAt = System.nanoTime();
        for (Fence fence : pending) {
            if (fence.id() <= 0 || fence.operationId() == null || fence.baseVersion() < 0
                    || next.operations.putIfAbsent(fence.operationId(), new Operation(fence, null)) != null) {
                throw new IllegalArgumentException("Invalid Catalog pending snapshot");
            }
            next.books.computeIfAbsent(fence.id(), id -> new Book()).pending++;
            next.startedAt.put(fence.operationId(), installedAt);
        }
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            cache.clear();
            session = next;
        } finally {
            lock.unlock();
        }
    }

    boolean bootstrapNeeded(long recoveryAgeNanos) {
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            if (session == null) {
                return true;
            }
            long now = System.nanoTime();
            if (session.startedAt.values().stream().noneMatch(started -> now - started >= recoveryAgeNanos)) {
                return false;
            }
            // Timeout starts reconciliation. No cached read resumes before a new snapshot.
            session = null;
            cache.clear();
            return true;
        } finally {
            lock.unlock();
        }
    }

    ReadAttempt beginRead(int id, boolean useCache) {
        var lock = lifecycle.readLock();
        lock.lock();
        try {
            Session active = session;
            if (active == null) {
                return null;
            }
            return active.withBook(id, false, book -> {
                if (book != null && book.pending > 0) {
                    return null;
                }
                return new ReadAttempt(active, id, book == null ? null : book.generation,
                        useCache ? cache.get(id) : null);
            });
        } finally {
            lock.unlock();
        }
    }

    boolean finishRead(ReadAttempt attempt, ResponseEntity<?> response, boolean useCache) {
        var lock = lifecycle.readLock();
        lock.lock();
        try {
            if (session != attempt.session()) {
                return false;
            }
            return session.withBook(attempt.id(), false, book -> {
                Object current = book == null ? null : book.generation;
                if (current != attempt.generation() || (book != null && book.pending > 0)) {
                    return false;
                }
                if (useCache) {
                    cache.store(attempt.id(), response);
                }
                return true;
            });
        } finally {
            lock.unlock();
        }
    }

    public Result invalidate(UUID epoch, Fence fence) {
        long started = System.nanoTime();
        var lock = lifecycle.readLock();
        lock.lock();
        try {
            Session active = session;
            if (!enabled || active == null) {
                return Result.UNAVAILABLE;
            }
            if (!active.epoch.equals(epoch)) {
                return Result.CONFLICT;
            }
            return active.withBook(fence.id(), true, book -> {
                Operation current = active.operations.get(fence.operationId());
                if (current != null) {
                    if (current.fence().equals(fence)) {
                        cache.metrics().duplicateInvalidations.increment();
                        return Result.ACCEPTED;
                    }
                    return Result.CONFLICT;
                }
                if (fence.baseVersion() < book.minimumVersion) {
                    return Result.CONFLICT;
                }
                if (active.operations.putIfAbsent(fence.operationId(), new Operation(fence, null)) != null) {
                    return Result.CONFLICT;
                }
                book.pending++;
                book.generation = new Object();
                active.startedAt.put(fence.operationId(), System.nanoTime());
                cache.remove(fence.id());
                cache.metrics().invalidations.increment();
                cache.metrics().invalidationNanos.add(System.nanoTime() - started);
                return Result.ACCEPTED;
            });
        } finally {
            lock.unlock();
        }
    }

    public Result complete(UUID epoch, int id, UUID operationId, Completion completion) {
        var lock = lifecycle.readLock();
        lock.lock();
        try {
            Session active = session;
            if (!enabled || active == null) {
                return Result.UNAVAILABLE;
            }
            if (!active.epoch.equals(epoch)) {
                return Result.CONFLICT;
            }
            return active.withBook(id, false, book -> {
                Operation current = active.operations.get(operationId);
                if (book == null || current == null || current.fence().id() != id) {
                    return Result.CONFLICT;
                }
                if (current.completion() != null) {
                    return current.completion().equals(completion) ? Result.ACCEPTED : Result.CONFLICT;
                }
                long baseVersion = current.fence().baseVersion();
                boolean valid = completion.outcome() == Outcome.ABORTED
                        ? completion.version() == baseVersion
                        : completion.version() > baseVersion && completion.version() - baseVersion == 1;
                if (!valid) {
                    return Result.CONFLICT;
                }
                active.operations.put(operationId, new Operation(current.fence(), completion));
                active.startedAt.remove(operationId);
                book.pending--;
                book.minimumVersion = Math.max(book.minimumVersion, completion.version());
                return Result.ACCEPTED;
            });
        } finally {
            lock.unlock();
        }
    }

    record ReadAttempt(Session session, int id, Object generation, ResponseEntity<?> hit) { }

    private static final class Session {
        final UUID epoch;
        final ConcurrentHashMap<Integer, Book> books = new ConcurrentHashMap<>();
        final ConcurrentHashMap<UUID, Operation> operations = new ConcurrentHashMap<>();
        final ConcurrentHashMap<UUID, Long> startedAt = new ConcurrentHashMap<>();

        Session(UUID epoch) {
            this.epoch = epoch;
        }

        <T> T withBook(int id, boolean create, Function<Book, T> action) {
            var result = new AtomicReference<T>();
            books.compute(id, (key, existing) -> {
                Book book = existing == null && create ? new Book() : existing;
                result.set(action.apply(book));
                return book;
            });
            return result.get();
        }
    }

    private static final class Book {
        // Identity tokens are never reset in an epoch. Read-only IDs need no retained book state.
        Object generation = new Object();
        long minimumVersion;
        int pending;
    }

    private record Operation(Fence fence, Completion completion) { }
}
