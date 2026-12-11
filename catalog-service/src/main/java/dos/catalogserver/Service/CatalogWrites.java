package dos.catalogserver.Service;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import dos.catalogserver.Exception.BookNotFoundException;
import dos.catalogserver.Exception.CatalogFailure;
import dos.catalogserver.Model.CatalogProtocol.Ack;
import dos.catalogserver.Model.CatalogProtocol.Apply;
import dos.catalogserver.Model.CatalogProtocol.Mutation;
import dos.catalogserver.Model.CatalogProtocol.ReadState;
import dos.catalogserver.Repository.CatalogJournal;
import dos.catalogserver.Repository.CatalogJournal.BookState;
import dos.catalogserver.Repository.CatalogJournal.Phase;
import dos.catalogserver.config.CatalogSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.client.RestClientException;

import static dos.catalogserver.Model.CatalogProtocol.*;

@Service
public class CatalogWrites {
    private static final Logger log = LoggerFactory.getLogger(CatalogWrites.class);
    private final ReentrantLock gate = new ReentrantLock(true);
    private final CatalogSettings settings;
    private final CatalogJournal journal;
    private final CatalogPeer peer;

    public CatalogWrites(CatalogSettings settings, CatalogJournal journal, CatalogPeer peer) {
        this.settings = settings;
        this.journal = journal;
        this.peer = peer;
    }

    public ResponseEntity<?> write(Mutation mutation, boolean forwarded) {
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
            var entry = journal.entry(key);
            if (entry == null) {
                var current = journal.book(mutation.bookId());
                if (current.pending()) {
                    throw CatalogFailure.pending(key, false);
                }
                entry = journal.mutate(mutation, current.version());
            } else if (!entry.mutation().equals(mutation)) {
                throw CatalogFailure.conflict(key, "Idempotency key already identifies another Catalog write");
            }
            if (entry.phase() == Phase.ABORTED) {
                log.info("service=catalog replica={} operationId={} action=decrement bookId={} outcome=rejected",
                        settings.id(), key, mutation.bookId());
                throw new CatalogFailure(HttpStatus.CONFLICT, "OUT_OF_STOCK", "Item out of stock", key);
            }
            if (entry.phase() == Phase.APPLIED) {
                if (settings.peer() != null) {
                    peer.replicate(key, entry.snapshot());
                }
                journal.mark(key, Phase.DONE);
                log.info("service=catalog replica={} operationId={} action={} bookId={} outcome=committed version={}",
                        settings.id(), key, mutation.update() == null ? "decrement" : "update", mutation.bookId(), entry.version());
            }
            return bookResponse(key, new BookState(entry.book(), entry.version(), false));
        } catch (BookNotFoundException ex) {
            throw new CatalogFailure(HttpStatus.NOT_FOUND, "BOOK_NOT_FOUND", ex.getMessage(), key);
        } catch (RestClientException ex) {
            log.warn("service=catalog replica={} operationId={} stage=replicate outcome=pending", settings.id(), key);
            throw CatalogFailure.pending(key, CatalogPeer.timedOut(ex));
        } catch (DataAccessException | TransactionException ex) {
            log.error("service=catalog replica={} operationId={} stage=database outcome=pending", settings.id(), key, ex);
            throw CatalogFailure.pending(key, false);
        } finally {
            gate.unlock();
        }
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
