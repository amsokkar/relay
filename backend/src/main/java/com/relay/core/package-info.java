/**
 * Simulated banking core: transactional facade for reserve, settle, release, and post-inflow,
 * each locking the session cash-position row first and appending exactly one ledger entry.
 */
package com.relay.core;
