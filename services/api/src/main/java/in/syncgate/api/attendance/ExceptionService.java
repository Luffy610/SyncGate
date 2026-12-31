package in.syncgate.api.attendance;

import in.syncgate.api.audit.AuditService;
import in.syncgate.api.common.ApiException;
import in.syncgate.api.common.AppClock;
import in.syncgate.api.common.Db;
import in.syncgate.api.common.Uuid7;
import in.syncgate.api.domain.Enums.ExceptionKind;
import in.syncgate.api.domain.Enums.ManualReason;
import in.syncgate.api.domain.Wire;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Things an admin should review before payroll (FR-RPT-06). */
@Service
public class ExceptionService {

    public record ExceptionRecord(UUID id, ExceptionKind kind, Instant at, UUID workerId, boolean resolved,
            UUID eventId, String actor, ManualReason reason, Instant inAt, Integer minutes, Integer count) {}

    private static final String COLUMNS =
            "id, kind, at, worker_id, resolved, event_id, actor, reason, in_at, minutes, event_count";

    private final JdbcClient jdbc;
    private final AppClock clock;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final boolean postgres;
    private final Object scanLock = new Object();

    public ExceptionService(JdbcClient jdbc, AppClock clock, AuditService audit, javax.sql.DataSource dataSource,
            org.springframework.transaction.PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.audit = audit;
        this.tx = new TransactionTemplate(txManager);
        boolean pg = false;
        try (var conn = dataSource.getConnection()) {
            pg = conn.getMetaData().getDatabaseProductName().toLowerCase().contains("postgres");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("Could not determine database product name", e);
        }
        this.postgres = pg;
    }

    public List<ExceptionRecord> all() {
        detectMissingOut();
        return jdbc.sql("SELECT " + COLUMNS + " FROM exceptions ORDER BY resolved, at DESC")
                .query((rs, i) -> map(rs)).list();
    }

    @Transactional
    public ExceptionRecord add(ExceptionRecord in) {
        UUID id = in.id() == null ? Uuid7.next() : in.id();
        if (jdbc.sql("SELECT COUNT(*) FROM exceptions WHERE id = :id").param("id", id).query(Integer.class).single() > 0) {
            return get(id);
        }
        jdbc.sql("""
                INSERT INTO exceptions (id, kind, at, worker_id, resolved, event_id, actor, reason, in_at, minutes,
                    event_count) VALUES (:id, :kind, :at, :w, FALSE, :ev, :actor, :reason, :inAt, :min, :cnt)""")
                .param("id", id).param("kind", Wire.of(in.kind())).param("at", Db.ts(clock.now()))
                .param("w", in.workerId()).param("ev", in.eventId()).param("actor", in.actor())
                .param("reason", in.reason() == null ? null : Wire.of(in.reason())).param("inAt", Db.ts(in.inAt()))
                .param("min", in.minutes()).param("cnt", in.count()).update();
        return get(id);
    }

    @Transactional
    public void resolve(UUID id, String actor) {
        ExceptionRecord record = get(id);
        if (record.resolved()) {
            return;
        }
        jdbc.sql("UPDATE exceptions SET resolved = TRUE WHERE id = :id").param("id", id).update();
        audit.record(actor, "exception.reviewed", Wire.of(record.kind()));
    }

    public ExceptionRecord get(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM exceptions WHERE id = :id").param("id", id)
                .query((rs, i) -> map(rs)).optional().orElseThrow(() -> ApiException.notFound("Exception"));
    }

    static final Duration MAX_SHIFT_PAIRING = Duration.ofHours(16);

    private volatile Instant lastScanNow;
    private volatile Instant lastScanCutoff;

    /**
     * An IN older than {@link #MAX_SHIFT_PAIRING} with no OUT (or later IN)
     * inside that window becomes a "missing OUT" exception (FR-SHF-06), once
     * per IN event. A watermark keeps scans proportional to new check-ins
     * instead of scanning all history (advancing only after commit), and the
     * unique index on (event_id, kind) prevents duplicates under concurrency.
     */
    @Scheduled(fixedDelayString = "PT15M", initialDelayString = "PT1M")
    public void detectMissingOut() {
        if (postgres) {
            tx.executeWithoutResult(status -> runMissingOutScan());
        } else {
            // Hold scanLock across transaction commit on H2 so concurrent scans cannot collide on the unique index.
            synchronized (scanLock) {
                tx.executeWithoutResult(status -> runMissingOutScan());
            }
        }
    }

    private void runMissingOutScan() {
        Instant now = clock.now();
        Instant cutoff = now.minus(MAX_SHIFT_PAIRING);
        Instant previousNow = lastScanNow;
        Instant previousCutoff = lastScanCutoff;
        // Reset watermark if the clock moved backwards (e.g. in tests).
        Instant since = (previousNow != null && !now.isBefore(previousNow) && previousCutoff != null)
                ? previousCutoff.minus(Duration.ofMinutes(5))
                : null;
        var sql = since == null
                ? """
                        SELECT e.id, e.worker_id, e.at FROM attendance_events e
                        WHERE e.direction = 'checkIn' AND e.at < :cutoff
                          AND NOT EXISTS (SELECT 1 FROM exceptions x WHERE x.event_id = e.id AND x.kind = 'missingOut')
                        ORDER BY e.at"""
                : """
                        SELECT e.id, e.worker_id, e.at FROM attendance_events e
                        WHERE e.direction = 'checkIn' AND e.at >= :since AND e.at < :cutoff
                          AND NOT EXISTS (SELECT 1 FROM exceptions x WHERE x.event_id = e.id AND x.kind = 'missingOut')
                        ORDER BY e.at""";
        var spec = jdbc.sql(sql).param("cutoff", Db.ts(cutoff));
        if (since != null) {
            spec = spec.param("since", Db.ts(since));
        }
        var openIns = spec.query((rs, i) -> new Object[] {
            Db.uuid(rs, "id"), Db.uuid(rs, "worker_id"), Db.instant(rs, "at")}).list();
        for (Object[] row : openIns) {
            UUID eventId = (UUID) row[0];
            UUID workerId = (UUID) row[1];
            Instant inAt = (Instant) row[2];
            Instant windowEnd = inAt.plus(MAX_SHIFT_PAIRING);
            boolean closed = jdbc.sql("""
                    SELECT COUNT(*) FROM attendance_events
                    WHERE worker_id = :w AND at > :inAt AND at <= :end""")
                    .param("w", workerId).param("inAt", Db.ts(inAt)).param("end", Db.ts(windowEnd))
                    .query(Integer.class).single() > 0;
            if (closed) {
                continue;
            }
            if (postgres) {
                jdbc.sql("""
                        INSERT INTO exceptions (id, kind, at, worker_id, resolved, event_id, in_at)
                        VALUES (:id, 'missingOut', :at, :w, FALSE, :ev, :inAt)
                        ON CONFLICT (event_id, kind) DO NOTHING""")
                        .param("id", Uuid7.next()).param("at", Db.ts(now))
                        .param("w", workerId).param("ev", eventId).param("inAt", Db.ts(inAt))
                        .update();
            } else {
                jdbc.sql("""
                        INSERT INTO exceptions (id, kind, at, worker_id, resolved, event_id, in_at)
                        SELECT :id, 'missingOut', :at, :w, FALSE, :ev, :inAt
                        WHERE NOT EXISTS (
                            SELECT 1 FROM exceptions WHERE event_id = :ev AND kind = 'missingOut')""")
                        .param("id", Uuid7.next()).param("at", Db.ts(now))
                        .param("w", workerId).param("ev", eventId).param("inAt", Db.ts(inAt))
                        .update();
            }
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    lastScanNow = now;
                    lastScanCutoff = cutoff;
                }
            });
        } else {
            lastScanNow = now;
            lastScanCutoff = cutoff;
        }
    }

    private static ExceptionRecord map(java.sql.ResultSet rs) throws java.sql.SQLException {
        String reason = rs.getString("reason");
        return new ExceptionRecord(Db.uuid(rs, "id"), Wire.parse(ExceptionKind.class, rs.getString("kind")),
                Db.instant(rs, "at"), Db.uuid(rs, "worker_id"), rs.getBoolean("resolved"), Db.uuid(rs, "event_id"),
                rs.getString("actor"), reason == null ? null : Wire.parse(ManualReason.class, reason),
                Db.instant(rs, "in_at"), Db.integer(rs, "minutes"), Db.integer(rs, "event_count"));
    }
}
