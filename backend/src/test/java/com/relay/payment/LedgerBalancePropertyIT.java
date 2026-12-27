package com.relay.payment;

import com.relay.ledger.LedgerRepository;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Properties 9 and 10 (Requirements 5.1-5.3, 6.1-6.3) run against the real derived-balance SQL in
 * {@link LedgerRepository} on a Flyway-migrated PostgreSQL 16, one container shared by all tries.
 * Each try builds a fresh session and applies a generated sequence of guarded reserve, settle,
 * release and inflow operations; an in-memory fold of the same operations is the oracle.
 */
class LedgerBalancePropertyIT {
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"))
                    .withDatabaseName("relay").withUsername("relay").withPassword("relay");
    private static final JdbcTemplate JDBC;
    private static final LedgerRepository LEDGER;

    static {
        POSTGRES.start();
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(ds).load().migrate();
        JDBC = new JdbcTemplate(ds);
        LEDGER = new LedgerRepository(JdbcClient.create(ds));
    }

    /** kind 0 reserve(amount), 1 settle, 2 release, 3 post inflow; pick selects an open reservation. */
    record Op(int kind, BigDecimal amount, int pick) {
    }

    @Provide
    Arbitrary<List<Op>> ops() {
        Arbitrary<Op> op = Arbitraries.integers().between(0, 3).flatMap(kind ->
                Arbitraries.longs().between(1, 6_000_000).map(c -> new BigDecimal(c).movePointLeft(2))
                        .flatMap(a -> Arbitraries.integers().between(0, 20).map(p -> new Op(kind, a, p))));
        return op.list().ofMinSize(1).ofMaxSize(25);
    }

    /** Properties 9 and 10. */
    @Property(tries = 100)
    void sqlBalanceMatchesTheModelIsNeverNegativeAndSettlementLeavesItUnchanged(@ForAll("ops") List<Op> ops) {
        UUID session = UUID.randomUUID();
        JDBC.update("INSERT INTO demo_session (id, last_activity_at) VALUES (?, now())", session);
        JDBC.update("INSERT INTO cash_position (session_id) VALUES (?)", session);
        JDBC.update("INSERT INTO ledger_entry (session_id, entry_type, amount) VALUES (?, 'OPENING', 85000.00)", session);
        BigDecimal model = new BigDecimal("85000.00");
        boolean inflow = false;
        List<Long> open = new ArrayList<>();
        List<BigDecimal> openAmounts = new ArrayList<>();
        for (Op op : ops) {
            BigDecimal before = LEDGER.availableBalance(session);
            switch (op.kind()) {
                case 0 -> {
                    if (model.compareTo(op.amount()) >= 0) {   // the approval guard: affordable only
                        long id = JDBC.queryForObject(
                                "INSERT INTO payment_request (session_id, status) VALUES (?, 'PROCESSING') RETURNING id",
                                Long.class, session);
                        LEDGER.reserve(session, id, op.amount());
                        model = model.subtract(op.amount());
                        open.add(id);
                        openAmounts.add(op.amount());
                    }
                }
                case 1, 2 -> {
                    if (!open.isEmpty()) {
                        int i = op.pick() % open.size();
                        if (op.kind() == 1) {
                            LEDGER.settle(session, open.get(i));
                            assertEquals(0, before.compareTo(LEDGER.availableBalance(session)),
                                    "settlement must not change the available balance");
                        } else {
                            LEDGER.release(session, open.get(i));
                            model = model.add(openAmounts.get(i));
                        }
                        open.remove(i);
                        openAmounts.remove(i);
                    }
                }
                default -> {
                    if (!inflow) {
                        LEDGER.postInflow(session, new BigDecimal("40000.00"));
                        model = model.add(new BigDecimal("40000.00"));
                        inflow = true;
                    }
                }
            }
            BigDecimal sql = LEDGER.availableBalance(session);
            assertEquals(0, model.compareTo(sql), "model " + model + " vs sql " + sql);
            assertTrue(sql.signum() >= 0, "balance went negative: " + sql);
        }
    }
}
