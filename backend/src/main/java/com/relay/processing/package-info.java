/**
 * Polls persisted jobs and settles or releases reservations for confirmed results.
 * Uncertain payments retain their reservations until the Approver requests verification.
 */
package com.relay.processing;
