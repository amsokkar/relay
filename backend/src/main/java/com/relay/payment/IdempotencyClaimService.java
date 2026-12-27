package com.relay.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Conflict-safe idempotent claim shared by every mutating command (design: Idempotency, replays,
 * and declines). It MUST be called inside the command's own transaction under READ COMMITTED and
 * BEFORE any domain mutation:
 *
 * <ol>
 *   <li>{@link #claim} runs {@code INSERT ... ON CONFLICT (session_id, operation_key) DO NOTHING}.
 *       The row is inserted with a NULL outcome and the workspace generation read from the session
 *       row in the same statement, binding the command to the generation of the original action.</li>
 *   <li>A claimed row means this transaction owns the operation; it performs the domain mutation
 *       and then calls {@link #complete} on the same row, so claim, mutation, and stored outcome
 *       commit atomically or not at all.</li>
 *   <li>Zero rows inserted means another transaction owns the key. PostgreSQL's conflict handling
 *       waits for that owner to commit or abort before the DO NOTHING decision is made, so by the
 *       time the follow-up SELECT runs (a fresh READ COMMITTED snapshot) the owner's row is
 *       committed and its outcome is non-null. If the owner aborted instead, the insert succeeds
 *       and this transaction becomes the owner. A committed row with a NULL outcome therefore
 *       indicates a programming error and is asserted against.</li>
 * </ol>
 *
 * Request identity: {@code request_hash = SHA-256(kind + "\n" + targetId + "\n" + canonicalBody)},
 * so replay under the same key with a different kind, target, or payload is a conflict.
 */
@Service
public class IdempotencyClaimService {

    /** Result of attempting to claim an operation key. */
    public sealed interface ClaimResult permits Claimed, Replay, Conflict, SessionMissing, MissingGeneration {
    }

    /** This transaction owns the operation and must now mutate and then {@link #complete}. */
    public record Claimed(int generation) implements ClaimResult {
    }

    /** A committed identical operation exists; replay its stored outcome verbatim. */
    public record Replay(int generation, String outcomeCode, int status, JsonNode body) implements ClaimResult {
    }

    /** The key was used with a different kind, target, or payload; nothing may execute. */
    public record Conflict() implements ClaimResult {
    }

    /** The session row does not exist (nothing was claimed). */
    public record SessionMissing() implements ClaimResult {
    }

    /**
     * A new command (no stored outcome for its key) did not carry a positive integer
     * {@code generation}; nothing was claimed or stored. {@code outcomeBody} is the 400 body.
     */
    public record MissingGeneration(ObjectNode outcomeBody) implements ClaimResult {
    }

    // Exact BigDecimals keep stored amounts such as 100.00 byte-for-byte on replay.
    private static final ObjectMapper READER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));

    private final JdbcClient jdbc;

    // @Lazy: resolved on first use so the context still loads when no DataSource exists
    // (RelayApplicationTests excludes the datasource auto-configurations).
    @Autowired
    public IdempotencyClaimService(@Lazy JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Request hash over kind, target resource id ('' when none), and canonical JSON body. */
    public static String requestHash(String kind, String targetId, String canonicalBody) {
        String material = kind + "\n" + (targetId == null ? "" : targetId) + "\n" + canonicalBody;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Generation binding (Requirements 2.6-2.7, 6.x): a mutating request may carry the workspace
     * generation of the client action in its body ({@code generation}). When present and different
     * from the session's current generation the command is stale and must not mutate. Returns the
     * STALE_WORKSPACE error body, or null when the request is current (or carries no generation).
     */
    public static ObjectNode staleWorkspaceOrNull(JsonNode body, int currentGeneration) {
        JsonNode node = body == null ? null : body.get("generation");
        if (node == null || node.isNull()) {
            return null;
        }
        Long claimed = node.isIntegralNumber() && node.canConvertToLong() ? Long.valueOf(node.asLong())
                : node.isTextual() && node.asText().trim().matches("\\d{1,9}")
                        ? Long.valueOf(node.asText().trim()) : null;
        if (claimed != null && claimed == currentGeneration) {
            return null;
        }
        return PaymentErrorEnvelope.error("STALE_WORKSPACE",
                "The workspace was reset after this action started. Refresh and try again.", null,
                java.util.Map.of("currentGeneration", currentGeneration));
    }

    /** The session's current generation. Call after the command's session lock so reset cannot interleave. */
    @Transactional(propagation = Propagation.MANDATORY)
    public int currentGeneration(UUID sessionId) {
        return jdbc.sql("SELECT generation FROM demo_session WHERE id = :session")
                .param("session", sessionId).query(Integer.class).single();
    }

    /**
     * Generation check for first executions, run AFTER the command's session lock (cash-position
     * row, shared or exclusive) and BEFORE any domain mutation: reset holds that row FOR UPDATE
     * while it bumps the generation, so the value read here cannot change before this
     * transaction commits. Returns the STALE_WORKSPACE body, or null when current.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ObjectNode staleUnderLock(UUID sessionId, JsonNode body) {
        return staleWorkspaceOrNull(body, currentGeneration(sessionId));
    }

    /** True when the body carries a positive integer {@code generation} (number or digit string). */
    public static boolean hasGeneration(JsonNode body) {
        JsonNode node = body == null ? null : body.get("generation");
        if (node == null) {
            return false;
        }
        if (node.isIntegralNumber()) {
            return node.bigIntegerValue().signum() > 0;
        }
        return node.isTextual() && node.asText().trim().matches("\\d+")
                && new java.math.BigInteger(node.asText().trim()).signum() > 0;
    }

    /**
     * Claims the key. A key that already has a stored outcome replays (or conflicts) regardless of
     * the request's generation. Otherwise a body without a positive integer {@code generation} is
     * rejected as {@link MissingGeneration} before anything is inserted, so the key is not consumed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ClaimResult claim(UUID sessionId, String operationKey, String kind, String requestHash,
                             JsonNode body) {
        if (!hasGeneration(body) && !operationExists(sessionId, operationKey)) {
            return new MissingGeneration(PaymentErrorEnvelope.error("VALIDATION_ERROR",
                    "The workspace generation is required.",
                    java.util.Map.of("generation", "A positive integer generation is required.")));
        }
        int inserted = jdbc.sql("""
                        INSERT INTO idempotent_operation
                            (session_id, operation_key, operation_kind, request_hash, generation,
                             outcome_code, stored_response)
                        SELECT s.id, :key, :kind, :hash, s.generation, NULL, NULL
                          FROM demo_session s
                         WHERE s.id = :session
                        ON CONFLICT (session_id, operation_key) DO NOTHING
                        """)
                .param("key", operationKey)
                .param("kind", kind)
                .param("hash", requestHash)
                .param("session", sessionId)
                .update();
        if (inserted == 1) {
            int generation = jdbc.sql("SELECT generation FROM idempotent_operation "
                            + "WHERE session_id = :session AND operation_key = :key")
                    .param("session", sessionId)
                    .param("key", operationKey)
                    .query(Integer.class)
                    .single();
            return new Claimed(generation);
        }
        Optional<StoredRow> stored = jdbc.sql("""
                        SELECT operation_kind, request_hash, generation, outcome_code,
                               stored_response::text AS stored_response
                          FROM idempotent_operation
                         WHERE session_id = :session AND operation_key = :key
                        """)
                .param("session", sessionId)
                .param("key", operationKey)
                .query((rs, n) -> new StoredRow(rs.getString("operation_kind"), rs.getString("request_hash"),
                        rs.getInt("generation"), rs.getString("outcome_code"), rs.getString("stored_response")))
                .optional();
        if (stored.isEmpty()) {
            // Zero rows inserted and no stored row: the session row does not exist.
            return new SessionMissing();
        }
        StoredRow row = stored.get();
        if (!row.requestHash().equals(requestHash)) {
            return new Conflict();
        }
        if (row.outcomeCode() == null || row.storedResponse() == null) {
            throw new IllegalStateException("Idempotent operation " + operationKey
                    + " is committed without a stored outcome; claim, mutation, and outcome must be atomic");
        }
        try {
            JsonNode envelope = READER.readTree(row.storedResponse());
            return new Replay(row.generation(), row.outcomeCode(), envelope.get("status").asInt(),
                    envelope.get("body"));
        } catch (Exception e) {
            throw new IllegalStateException("Stored idempotent response is unreadable", e);
        }
    }

    private boolean operationExists(UUID sessionId, String operationKey) {
        return jdbc.sql("SELECT count(*) FROM idempotent_operation WHERE session_id = :session "
                        + "AND operation_key = :key")
                .param("session", sessionId).param("key", operationKey).query(Long.class).single() > 0;
    }

    /** Records the outcome on the row this transaction claimed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(UUID sessionId, String operationKey, String outcomeCode, int status, JsonNode body) {
        var envelope = READER.createObjectNode();
        envelope.put("status", status);
        envelope.set("body", body);
        int updated = jdbc.sql("""
                        UPDATE idempotent_operation
                           SET outcome_code = :outcome, stored_response = CAST(:response AS jsonb)
                         WHERE session_id = :session AND operation_key = :key
                        """)
                .param("outcome", outcomeCode)
                .param("response", envelope.toString())
                .param("session", sessionId)
                .param("key", operationKey)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("Claimed idempotent row vanished before completion");
        }
    }

    private record StoredRow(String kind, String requestHash, int generation, String outcomeCode,
                             String storedResponse) {
    }
}
