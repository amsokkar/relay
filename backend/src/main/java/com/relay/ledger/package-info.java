/**
 * Ledger module: the session-scoped append-only entry table, its uniqueness constraints, and the
 * derived-balance computation (opening plus posted inflows minus settled debits minus active
 * reservations). Only the banking core writes entries.
 */
package com.relay.ledger;
