package dos.catalogserver.Service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import dos.catalogserver.Exception.BookNotFoundException;
import dos.catalogserver.Exception.CatalogFailure;
import dos.catalogserver.Model.CatalogProtocol.Ack;
import dos.catalogserver.Model.CatalogProtocol.Apply;
import dos.catalogserver.Model.CatalogProtocol.CacheSession;
import dos.catalogserver.Model.CatalogProtocol.Epoch;
import dos.catalogserver.Model.CatalogProtocol.Fence;
import dos.catalogserver.Model.CatalogProtocol.Mutation;
import dos.catalogserver.Model.CatalogProtocol.ReadState;
import dos.catalogserver.Model.CatalogProtocol.Registration;
import dos.catalogserver.Repository.CatalogJournal;
import dos.catalogserver.Repository.CatalogJournal.BookState;
import dos.catalogserver.Repository.CatalogJournal.Entry;
import dos.catalogserver.Repository.CatalogJournal.Phase;
import dos.catalogserver.config.CatalogSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.client.RestClientException;

import static dos.catalogserver.Model.CatalogProtocol.*;

@Service
public class CatalogWrites {
    private static final Logger log = LoggerFactory.getLogger(CatalogWrites.class);
    private static final int MAX_RECOVERY_ATTEMPTS = 3;
    private record Intent(Mutation mutation, Fence fence) { }

    // Only the coordinator uses this gate. Forwarding and peer application never hold it.
    private final ReentrantLock gate = new ReentrantLock(true);
    private final Map<UUID, Intent> intents = new LinkedHashMap<>();
    private final Map<UUID, Integer> recoveryAttempts = new HashMap<>();
    private final CatalogSettings settings;
    private final CatalogJournal journal;
    private final CatalogPeer peer;

    public CatalogWrites(CatalogSettings settings, CatalogJournal journal, CatalogPeer peer) {
        this.settings = settings;
        this.journal = journal;
        this.peer = peer;
    }

    public ResponseEntity<?> write(Mutation mutation, boolean forwarded) {
        long started = System.nanoTime();
        UUID key = mutation.key();
        if (settings.secondary()) {
            if (forwarded) {
                throw CatalogFailure.pending(key, false);
            }
            log.info("service=catalog replica={} operationId={} stage=forward bookId={}",
                    settings.id(), key, mutation.bookId());
            return peer.forward(mutation);
        }
        acquire(key);
        try {
            var entry = reconcile(mutation);
            recoveryAttempts.remove(key);
            if (entry.phase() == Phase.ABORTED) {
                log.info("service=catalog replica={} operationId={} action=decrement bookId={} outcome=rejected",
                        settings.id(), key, mutation.bookId());
                throw new CatalogFailure(HttpStatus.CONFLICT, "OUT_OF_STOCK", "Item out of stock", key);
            }
            log.info("service=catalog replica={} operationId={} stage=write_ack elapsedNanos={}",
                    settings.id(), key, System.nanoTime() - started);
            return bookResponse(key, new BookState(entry.book(), entry.version(), false));
        } catch (BookNotFoundException ex) {
            throw new CatalogFailure(HttpStatus.NOT_FOUND, "BOOK_NOT_FOUND", ex.getMessage(), key);
        } catch (RestClientException ex) {
            log.warn("service=catalog replica={} operationId={} outcome=pending failure={}",
                    settings.id(), key, ex.getClass().getSimpleName());
            throw CatalogFailure.pending(key, CatalogPeer.timedOut(ex));
        } catch (DataAccessException | TransactionException ex) {
            log.error("service=catalog replica={} operationId={} stage=database outcome=pending", settings.id(), key, ex);
            throw CatalogFailure.pending(key, false);
        } finally {
            gate.unlock();
        }
    }

    private Entry reconcile(Mutation mutation) {
        UUID key = mutation.key();
        var entry = journal.entry(key);
        var intent = intents.get(key);
        Mutation recorded = entry != null ? entry.mutation() : intent == null ? null : intent.mutation();
        if (recorded != null && !recorded.equals(mutation)) {
            throw CatalogFailure.conflict(key, "Idempotency key already identifies another Catalog write");
        }
        if (entry == null) {
            entry = startMutation(mutation, intent);
        }
        intents.remove(key);
        return finish(entry);
    }

    private Entry startMutation(Mutation mutation, Intent intent) {
        UUID key = mutation.key();
        int id = mutation.bookId();
        var current = journal.book(id);
        if (current.pending() || (intent == null && intents.values().stream().anyMatch(other -> other.fence().id() == id))) {
            throw CatalogFailure.pending(key, false);
        }
        if (settings.frontend() != null) {
            UUID epoch = activeEpoch(key);
            // An ACK can disappear after the Frontend installed the fence. Keep the same intent
            // until a durable journal entry takes over, or a new session drops it after a crash.
            var fence = intent == null ? new Fence(id, key, current.version()) : intent.fence();
            intents.put(key, new Intent(mutation, fence));
            long started = System.nanoTime();
            peer.invalidate(fence, epoch);
            log.info("service=catalog replica={} operationId={} stage=fenced bookId={} baseVersion={} elapsedNanos={}",
                    settings.id(), key, id, fence.baseVersion(), System.nanoTime() - started);
        }
        var entry = journal.mutate(mutation, current.version());
        log.info("service=catalog replica={} operationId={} stage=local_journal bookId={} phase={} version={}",
                settings.id(), key, id, entry.phase(), entry.version());
        return entry;
    }

    private Entry finish(Entry entry) {
        Phase phase = entry.phase();
        var mutation = entry.mutation();
        UUID key = mutation.key();
        if (phase == Phase.APPLIED) {
            if (settings.peer() != null) {
                long started = System.nanoTime();
                peer.replicate(key, entry.snapshot());
                log.info("service=catalog replica={} operationId={} stage=peer_ack bookId={} version={} elapsedNanos={}",
                        settings.id(), key, mutation.bookId(), entry.version(), System.nanoTime() - started);
            }
            journal.mark(key, Phase.REPLICATED);
            phase = Phase.REPLICATED;
        }
        if (phase == Phase.REPLICATED || phase == Phase.ABORTING) {
            boolean aborted = phase == Phase.ABORTING;
            if (settings.frontend() != null) {
                UUID epoch = activeEpoch(key);
                long started = System.nanoTime();
                peer.complete(mutation.bookId(), key, epoch, aborted, entry.version());
                log.info("service=catalog replica={} operationId={} stage=cache_released bookId={} outcome={} elapsedNanos={}",
                        settings.id(), key, mutation.bookId(), aborted ? "ABORTED" : "COMMITTED", System.nanoTime() - started);
            }
            phase = aborted ? Phase.ABORTED : Phase.DONE;
            journal.mark(key, phase);
            log.info("service=catalog replica={} operationId={} action={} bookId={} outcome={} version={}",
                    settings.id(), key, mutation.update() == null ? "decrement" : "update", mutation.bookId(),
                    phase, entry.version());
        }
        return new Entry(mutation, entry.baseVersion(), entry.version(), entry.book(), phase);
    }

    @Scheduled(fixedDelayString = "${CATALOG_RECOVERY_DELAY_MS:2000}",
            initialDelayString = "${CATALOG_RECOVERY_DELAY_MS:2000}")
    void recover() {
        if (settings.secondary() || !gate.tryLock()) {
            return;
        }
        try {
            // One attempt per tick, so a slow peer doesn't hold the gate across the whole pending set.
            for (var fence : pendingFences()) {
                UUID key = fence.operationId();
                int attempts = recoveryAttempts.getOrDefault(key, 0);
                if (attempts == MAX_RECOVERY_ATTEMPTS) {
                    continue;
                }
                try {
                    var entry = journal.entry(key);
                    reconcile(entry == null ? intents.get(key).mutation() : entry.mutation());
                    recoveryAttempts.remove(key);
                    log.info("service=catalog replica={} operationId={} stage=recovery outcome=settled", settings.id(), key);
                } catch (CatalogFailure | RestClientException | DataAccessException | TransactionException ex) {
                    recoveryAttempts.put(key, attempts + 1);
                    log.warn("service=catalog replica={} operationId={} stage=recovery attempt={} operatorActionRequired={}",
                            settings.id(), key, attempts + 1, attempts + 1 == MAX_RECOVERY_ATTEMPTS);
                }
                break;
            }
        } finally {
            gate.unlock();
        }
    }

    public Epoch epoch() {
        requireCacheCoordinator();
        return new Epoch(journal.epoch());
    }

    public boolean coordinatorReady() {
        return !settings.secondary() || peer.ready(settings.coordinator());
    }

    public boolean writeAvailable() {
        if (settings.secondary()) {
            return peer.writeAvailable(settings.coordinator());
        }
        return peer.ready(settings.peer())
                && (settings.frontend() == null || (journal.epoch() != null && peer.ready(settings.frontend())));
    }

    public CacheSession register(Registration registration) {
        requireCacheCoordinator();
        if (!gate.tryLock()) {
            throw CatalogFailure.unavailable("Catalog coordinator is processing a write");
        }
        try {
            UUID current = journal.epoch();
            if (!registration.epoch().equals(current)) {
                if (!Objects.equals(registration.expectedEpoch(), current)) {
                    throw new CatalogFailure(HttpStatus.CONFLICT, "CACHE_EPOCH_CONFLICT",
                            "Catalog cache session changed", null);
                }
                journal.register(registration.epoch());
            }
            return new CacheSession(registration.epoch(), pendingFences());
        } finally {
            gate.unlock();
        }
    }

    private List<Fence> pendingFences() {
        var pending = new LinkedHashMap<UUID, Fence>();
        journal.pending().forEach(fence -> pending.put(fence.operationId(), fence));
        intents.forEach((key, intent) -> pending.putIfAbsent(key, intent.fence()));
        return List.copyOf(pending.values());
    }

    private void requireCacheCoordinator() {
        if (settings.secondary() || settings.frontend() == null) {
            throw CatalogFailure.unavailable("Cache session requires a configured Catalog coordinator");
        }
    }

    private UUID activeEpoch(UUID key) {
        UUID epoch = journal.epoch();
        if (epoch == null) {
            throw CatalogFailure.pending(key, false);
        }
        return epoch;
    }

    public ResponseEntity<?> info(int id) {
        requireBookId(id);
        log.info("service=catalog replica={} action=info bookId={}", settings.id(), id);
        var state = settled(id);
        if (settings.secondary() && peer.settledVersion(id) != state.version()) {
            throw CatalogFailure.unavailable("Catalog replica has a different book version");
        }
        return bookResponse(null, state);
    }

    public ReadState readState(int id) {
        requireBookId(id);
        if (settings.secondary()) {
            throw CatalogFailure.unavailable("Read-state validation requires the Catalog coordinator");
        }
        return new ReadState(settled(id).version());
    }

    public Ack apply(UUID key, Apply snapshot) {
        if (!settings.secondary()) {
            throw CatalogFailure.unavailable("Catalog apply requires the secondary");
        }
        journal.apply(key, snapshot);
        log.info("service=catalog replica={} operationId={} stage=apply bookId={} version={}",
                settings.id(), key, snapshot.bookId(), snapshot.version());
        return new Ack(key, "APPLIED");
    }

    private BookState settled(int id) {
        BookState state = journal.book(id);
        if (state.pending()) {
            throw CatalogFailure.unavailable("Catalog book has an unresolved write");
        }
        return state;
    }

    private void acquire(UUID key) {
        try {
            if (gate.tryLock(3, TimeUnit.SECONDS)) {
                return;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        throw CatalogFailure.pending(key, false);
    }

    private static ResponseEntity<?> bookResponse(UUID key, BookState state) {
        var result = ResponseEntity.ok().header(VERSION, Long.toString(state.version()));
        if (key != null) {
            result.header(KEY, key.toString());
        }
        return result.body(state.book());
    }
}
