# Relay | Selected Kiro exchanges

Pacific Coast Construction’s accountant, Sarah, prepares vendor payments. David, the owner, decides when to release funds. These excerpts show how that division of responsibility shaped the requirements, the data model and the review process.

## How to read this record

The excerpts come from Kiro’s native export of the main spec session on 26 December 2026. Times are UTC. Turn numbers follow the order of the user messages. Each time is the timestamp of the source message, rounded down to the second. Line wrapping and whitespace have been normalized. Each block quotes a continuous excerpt. Headings and context were added afterward.

“Project prompt” identifies text submitted to Kiro, including AI-assisted wording. Kiro’s responses describe what it reported at the time. See [the collaboration record](README.md) for the capture method and limitations.

## 1. Should Sarah see the account balance?

**Project prompt · Turn 1 · 05:34:22 UTC**

> Today, this process might involve emails, spreadsheets, and verbal confirmations. Sarah has limited visibility into whether her requests have been acted upon, and David needs to maintain control over outgoing payments without becoming a bottleneck.

**Kiro · Turn 1 · 05:35:04 UTC**

> **Sarah has no balance visibility.** This is the most questionable decision. A preparer who is blind to funds will produce requests that predictably fail at approval, which re-creates the exact friction the product claims to remove (Sarah wondering why her request "didn't go through").

**Project prompt · Turn 2 · 05:43:23 UTC**

> I do disagree with you on Sarah's balance visibility, though. Sarah's responsibility is to communicate outstanding payment obligations. David's responsibility is to manage the company's liquidity. For example, Sarah might receive a $30,000 invoice that's due next Friday. The company might only have $12,000 available today, but David is expecting a large customer payment on Wednesday. I wouldn't want Sarah to hesitate to submit that invoice because of today's balance.

## 2. What could we cut, and what had to hold?

**Project prompt · Turn 3 · 05:45:47 UTC**

> I also agree with the proposed scope reductions. Drop CSV export, simplify the revision history presentation, and use a full-screen detail view on smaller screens if necessary.

**Project prompt · Turn 3 · 05:45:47 UTC**

> First, I'm not convinced that uniqueness on payment ID and entry type alone gives us the idempotency guarantees you described. It would prevent two reservations for the same payment, but it wouldn't prevent both a settlement and a release for that payment, since those are different entry types.

**Kiro · Turn 3 · 05:47:42 UTC**

> **Observable behavior only.** Every criterion is an EARS statement about what Relay does, with no locking, schema, or idempotency mechanics; Requirement 6 captures the guarantees you raised (collectively-unaffordable concurrent approvals, lost-response retries, and mutual exclusion of settlement and release) as required behavior, leaving strategy to design.

## 3. What happens if an invoice changes during approval?

**Project prompt · Turn 7 · 06:15:20 UTC**

> I don't think WebSockets are justified here. Ensure an approval confirmation remains tied to the revision David actually reviewed, even if newer data arrives while the confirmation dialog is open.

**Kiro · Turn 7 · 06:17:44 UTC**

> The approval dialog pins `revisionId` at open time and never rebinds, so newer data behind the dialog surfaces as the designed stale banner rather than a silently shifted confirmation.

## 4. Could a payment point to the wrong revision?

**Project prompt · Turn 12 · 07:28:14 UTC**

> The current-revision foreign key appears to enforce session ownership without enforcing payment ownership.

**Kiro · Turn 12 · 08:18:09 UTC**

> The gap was real. On the live database, a payment pointing at another payment's revision in the same session committed. V3 adds `UNIQUE (id, payment_id)` on `payment_revision` and a second deferred FK on `(current_revision_id, id)`. The session-scoped FK stays as well.

## 5. Which date counts as today?

**Project prompt · Turn 13 · 08:25:39 UTC**

> Use America/Los_Angeles as the business time zone, consistent across the application.

**Kiro · Turn 13 · 08:35:22 UTC**

> At `2030-06-15T02:30Z` the Los Angeles date is June 14. A due date of June 14 is `DUE_TODAY` in LA but would have been `OVERDUE` under UTC.

## 6. Does switching roles hide delayed notifications?

The final Codex review identified a late deposit notification that could reveal financial information after switching from David to Sarah. This brought the original visibility decision back into the release review.

**Project prompt · Turn 19 · 14:04:42 UTC**

> Prevent obsolete asynchronous callbacks from exposing information after role switches or workspace resets.

**Kiro · Turn 19 · 14:47:07 UTC**

> Every mutation and processing toast is tied to the role and workspace generation it started under; a role switch, reset or session recovery invalidates it. A late response now only refetches. Tests reproduce the review's delayed-deposit case and a delayed-approval case, and the live check confirmed Sarah sees nothing.
