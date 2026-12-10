package org.example.frontendservice.Service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class CacheWriteCoordinator {
    public enum Result { ACCEPTED, CONFLICT, UNAVAILABLE }
    public enum Outcome { COMMITTED, ABORTED }
    public record Fence(int id, UUID operationId, long baseVersion) { }
    public record Completion(Outcome outcome, long version) { }

    private final BookInfoCache cache;
    private final boolean enabled;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private Session session;

    public CacheWriteCoordinator(BookInfoCache cache,
                                 @Value("${cache.consistency-enabled:false}") boolean enabled) {
        this.cache = cache;
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    void install(UUID epoch, List<Fence> pending) {
        Session next = new Session(epoch);
        for (Fence fence : pending) {
            if (fence.id() <= 0 || fence.operationId() == null || fence.baseVersion() < 0
                    || next.operations.putIfAbsent(fence.operationId(), new Operation(fence, null)) != null) {
                throw new IllegalArgumentException("Invalid Catalog pending snapshot");
            }
            Book book = next.books.computeIfAbsent(fence.id(), id -> new Book());
            book.pending++;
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

    public Result invalidate(UUID epoch, Fence fence) {
        var lock = lifecycle.readLock();
        lock.lock();
        try {
            if (!enabled || session == null) {
                return Result.UNAVAILABLE;
            }
            if (!session.epoch.equals(epoch)) {
                return Result.CONFLICT;
            }
            Book book = session.books.computeIfAbsent(fence.id(), id -> new Book());
            synchronized (book) {
                Operation current = session.operations.get(fence.operationId());
                if (current != null) {
                    return current.fence().equals(fence) ? Result.ACCEPTED : Result.CONFLICT;
                }
                if (fence.baseVersion() < book.minimumVersion) {
                    return Result.CONFLICT;
                }
                current = session.operations.putIfAbsent(fence.operationId(), new Operation(fence, null));
                if (current != null) {
                    return Result.CONFLICT;
                }
                book.pending++;
                book.generation = new Object();
                cache.remove(fence.id());
                return Result.ACCEPTED;
            }
        } finally {
            lock.unlock();
        }
    }

    public Result complete(UUID epoch, int id, UUID operationId, Completion completion) {
        var lock = lifecycle.readLock();
        lock.lock();
        try {
            if (!enabled || session == null) {
                return Result.UNAVAILABLE;
            }
            Operation known = session.operations.get(operationId);
            if (!session.epoch.equals(epoch) || known == null || known.fence().id() != id) {
                return Result.CONFLICT;
            }
            Book book = session.books.get(id);
            synchronized (book) {
                Operation current = session.operations.get(operationId);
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
                session.operations.put(operationId, new Operation(current.fence(), completion));
                book.pending--;
                book.minimumVersion = Math.max(book.minimumVersion, completion.version());
                return Result.ACCEPTED;
            }
        } finally {
            lock.unlock();
        }
    }

    private static final class Session {
        final UUID epoch;
        final ConcurrentHashMap<Integer, Book> books = new ConcurrentHashMap<>();
        final ConcurrentHashMap<UUID, Operation> operations = new ConcurrentHashMap<>();

        Session(UUID epoch) {
            this.epoch = epoch;
        }
    }

    private static final class Book {
        Object generation = new Object();
        long minimumVersion;
        int pending;
    }

    private record Operation(Fence fence, Completion completion) { }
}
