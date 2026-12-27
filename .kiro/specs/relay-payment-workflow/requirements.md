# Requirements Document

## Introduction

Relay is a fintech application that improves how a small business manages outgoing payments. It addresses the split responsibility between an employee who prepares vendor payments and a business owner who authorizes them. In the reference scenario, Sarah prepares, corrects, and tracks Payment Requests for Pacific Coast Construction without visibility into company funds, and David reviews and authorizes those requests with full financial context. David requests corrections and makes authorization decisions; he never modifies submitted payment content, financial or non-financial. Corrections are made solely by Sarah.

Relay replaces email, spreadsheet, and verbal-confirmation workflows with a single workspace: requests carry status, history, and next steps; approval atomically reserves funds in a minimal simulated financial core; and simulated payment processing distinguishes confirmed success, confirmed failure, and uncertain outcomes. No real money moves; all payment processing is simulated, and all data is synthetic.

This document captures observable behavior only. Implementation choices such as locking strategy, transaction isolation, persistence schema, and idempotency mechanics are deliberately deferred to the design phase.

## Glossary

- **Relay**: The application described by this document, including its backend services and user interface.
- **Payment Request**: A request to pay a Preapproved Vendor a stated amount by a chosen Payment Rail, prepared by the Preparer and subject to Approver authorization.
- **Preparer**: The employee role (Sarah in the demo scenario) that prepares, revises, resubmits, and withdraws Payment Requests. The Preparer has no access to company financial information and is the only role that may modify payment content.
- **Approver**: The business-owner role (David in the demo scenario) that reviews Payment Requests and approves, requests changes to, or rejects them. The Approver is the sole approver, holds all financial visibility, and never modifies submitted payment content.
- **Workspace**: The single shared payment workspace for a Demo Session, presenting the same Payment Requests and ledger through role-specific perspectives.
- **Demo Session**: An isolated environment, created per visitor, that owns its payments, ledger, and demo state.
- **Preapproved Vendor**: A vendor on the seeded, read-only vendor list. Only Preapproved Vendors can be paid in the MVP.
- **Payment Rail**: The simulated execution channel for a payment: domestic wire or ACH. Rails differ in Payment Fee and simulated processing time.
- **Payment Fee**: The simulated fee charged per payment ($25 per wire, $0.50 per ACH), displayed to both roles and included in all reservation and settlement amounts.
- **Total Commitment**: A payment's amount plus its Payment Fee, displayed to both roles before they take their respective actions.
- **Revision**: One submitted version of a Payment Request. Revisions are preserved; only one Revision is current. A Payment Request keeps a single identity across all its Revisions.
- **Normalized Invoice Number**: The invoice number trimmed of surrounding whitespace and compared case-insensitively, with leading zeros and punctuation preserved.
- **Duplicate Invoice Warning**: A non-blocking warning, shown before submission is finalized, when a vendor and Normalized Invoice Number match an existing Payment Request in the same Workspace.
- **Pending Approval**: The state of a submitted Payment Request that is awaiting an Approver decision.
- **Changes Requested**: The state of a Payment Request returned to the Preparer for correction, preserving the payment's identity.
- **Reservation**: The Total Commitment held against Available Balance when an approval commits.
- **Ledger Entry**: One append-only record of a financial mutation: opening balance, inflow posted, reservation, settlement, or release.
- **Available Balance**: Opening balance plus posted inflows, minus settled debits, minus active Reservations. It is derived from Ledger Entries and never includes unposted Expected Inflows.
- **Expected Inflow**: A known future deposit that is visible to the Approver but excluded from Available Balance until posted.
- **Projected Available Balance**: The Available Balance that would remain if a selected Payment Request were approved, including its Payment Fee.
- **Role Perspective**: The role (Preparer or Approver) active in a given browser tab viewing a Demo Session's Workspace. Perspectives are per-tab selections within one shared session.
- **Simulated Processing**: The simulated execution of an approved payment on its Payment Rail, ending in Confirmed Success, Confirmed Failure, or Uncertain Outcome.
- **Confirmed Success**: A processing outcome that settles the payment's Reservation as a final debit.
- **Confirmed Failure**: A processing outcome that releases the payment's Reservation back to Available Balance.
- **Uncertain Outcome**: A processing outcome whose result is not yet known. The Reservation remains held until a Verification Action retrieves the simulated result.
- **Verification Action**: The single explicit user action that retrieves the simulated result of an Uncertain Outcome, resolving it to Confirmed Success or Confirmed Failure.
- **Terminal State**: A state from which no further lifecycle action is permitted: Withdrawn, Rejected, Completed, or Failed.
- **Overdue Invoice**: An invoice whose due date is earlier than the current business date at the time payments are classified or displayed. Overdue Invoices may be submitted and are clearly identified as overdue.
- **Due Today**: An outstanding invoice whose due date equals the current business date at the time payments are classified or displayed.
- **Due Soon**: An outstanding invoice whose due date falls within the seven calendar days after the current business date at the time payments are classified or displayed.
- **Outcome Control**: A demo control on the demo surface that deterministically configures the processing outcome of the next approved payment.
- **Reset**: The demo action that restores a Demo Session to its seeded scenario.
- **Historical Payment**: A seeded Payment Request in a Terminal State (Completed, Failed, Rejected, Withdrawn) or in Changes Requested that represents activity preceding the Demo Session's opening-balance snapshot. A Historical Payment has no Ledger Entries and no processing job.
- **Demo Scenarios Panel**: The single panel opened by the Approver's "Demo scenarios" button that groups the Demo Deposit Control, the Next Payment Simulation, and Reset, visually separate from payment decisions.
- **Next Payment Simulation**: The Outcome Control choice applied to the next successful approval: Normal processing (default), Payment failure, Lost confirmation → succeeded, or Lost confirmation → failed.
- **Confirmation pending**: The customer-facing display label for the Uncertain Outcome status; backend enumeration names and API contracts keep the existing UNCERTAIN naming.
- **Demo guide**: The reopenable, role-safe introduction to the demo that describes only functionality available in the current build.

## Requirements

### Requirement 1: Payment preparation and submission

**User Story:** As the Preparer, I want to prepare and submit a Payment Request against a Preapproved Vendor, with clear totals and honest invoice dates, so that the Approver can review and authorize it without email or spreadsheet coordination.

#### Acceptance Criteria

1.1 WHEN the Preparer submits a Payment Request with all required fields completed (Preapproved Vendor, invoice number, amount, invoice due date, and Payment Rail), THE Relay system SHALL create the Payment Request in Pending Approval.

1.2 IF a required field is missing or a field value is invalid, THEN THE Relay system SHALL reject the submission with field-specific validation errors and preserve the Preparer's entered values.

1.3 THE Relay system SHALL validate that the payment amount is a positive USD value with no more than two decimal places and that the invoice number is not blank, and SHALL accept an optional note.

1.4 THE Relay system SHALL restrict Payment Requests to vendors on the seeded Preapproved Vendor list and SHALL offer no vendor creation in the MVP.

1.5 WHEN the Preparer selects a Payment Rail, THE Relay system SHALL display the Payment Fee for that rail and the resulting Total Commitment before the submission is finalized.

1.6 WHERE the payment's Total Commitment is shown to the Approver during review, THE Relay system SHALL display the amount, the Payment Fee, and the Total Commitment together before any authorization action.

1.7 WHEN a Payment Request is prepared whose invoice due date is earlier than the current date, THE Relay system SHALL accept the submission and clearly identify the payment as an Overdue Invoice to both roles.

1.8 THE Relay system SHALL treat the invoice due date as informational only, and SHALL never schedule payment execution from the due date.

1.9 THE Relay system SHALL seed exactly twelve Preapproved Vendors: Pacific Equipment, West Coast Materials, Coastal Logistics, Summit Electrical, Harbor Concrete, Vista Plumbing, Canyon Steel, Mesa Surveying, Union Supply, Atlas Crane, Mission Glass, and Northstar Electric.

1.10 WHEN the Preparer opens the new payment form, THE Relay system SHALL present the vendor field with no vendor preselected and SHALL require an explicit vendor selection before submission.

1.11 WHEN the Preparer prepares a new Payment Request, THE Relay system SHALL present fields for vendor, invoice reference, amount, invoice due date, Payment Rail, and an optional note; due-date shortcuts for Today, Tomorrow, and In 7 days; and the Payment Fee and Total Commitment for the selected Payment Rail.

1.12 THE Relay system SHALL submit a Payment Request only through the explicit submission action and SHALL provide no draft saving.

1.13 WHEN the Preparer inspects an existing request from the Duplicate Invoice Warning or chooses Go back, THE Relay system SHALL preserve every value the Preparer entered in the new payment form.

### Requirement 2: Duplicate invoice detection

**User Story:** As the Approver, I want Relay to surface potential duplicate invoices before submission and during review, so that duplicate payments are caught before authorization without blocking legitimate repeats.

#### Acceptance Criteria

2.1 WHEN the Preparer finalizes a submission whose Preapproved Vendor and Normalized Invoice Number match an existing Payment Request in the same Workspace, THE Relay system SHALL present the Duplicate Invoice Warning before the submission is committed, and SHALL allow the Preparer to inspect the existing request, go back without submitting, or continue anyway.

2.2 WHEN the Approver reviews a Payment Request that matches another payment on Preapproved Vendor and Normalized Invoice Number, THE Relay system SHALL present the Duplicate Invoice Warning during review.

2.3 WHEN a Duplicate Invoice Warning is displayed, THE Relay system SHALL allow the submission to proceed when the user chooses to continue.

2.4 THE Relay system SHALL normalize invoice numbers for duplicate matching by trimming surrounding whitespace and comparing case-insensitively while preserving leading zeros and punctuation.

2.5 THE Relay system SHALL scope duplicate matching to the vendor and Workspace of the submitted payment, and SHALL exclude the submitted payment's own prior Revisions from matching.

2.6 THE Relay system SHALL distinguish the identity of a submission operation from the payment content it carries, and SHALL not use content equality alone to collapse submissions into one request.

2.7 WHEN a single submission operation is repeated, such as a double-click of the submit action or a retry after a lost response, THE Relay system SHALL create only one Payment Request for that operation.

2.8 WHEN the Preparer deliberately initiates a new submission whose details are identical to an existing payment and chooses to continue past the Duplicate Invoice Warning, THE Relay system SHALL create the new Payment Request.

2.9 WHEN the Preparer chooses Submit anyway on the Duplicate Invoice Warning, THE Relay system SHALL treat the action as the same user-initiated submission operation, SHALL use a new operation identity only when the Preparer deliberately starts a new submission, and SHALL reuse the original operation identity for every unresolved retry of that submission.

2.10 WHEN the Approver views a Pending Approval payment that matches another payment on Preapproved Vendor and Normalized Invoice Number, THE Relay system SHALL display a "Possible duplicate invoice" indicator identifying the matching payments, using matches supplied by the workspace API.

### Requirement 3: Payment lifecycle and permitted actions

**User Story:** As either role, I want every payment's lifecycle to be explicit and final where it should be final, so that no action is ambiguous and closed matters never reopen.

#### Acceptance Criteria

3.1 THE Relay system SHALL permit exactly these lifecycle transitions and no others: Pending Approval to Approved, Changes Requested, Withdrawn, or Rejected; Changes Requested to Pending Approval upon resubmission; Approved to Completed, Failed, or Uncertain Outcome during Simulated Processing; and Uncertain Outcome to Completed or Failed via the Verification Action.

3.2 WHEN the Approver requests changes to a Payment Request, THE Relay system SHALL require a reason, record it in the payment's history, and move the payment to Changes Requested while preserving its identity.

3.3 WHEN the Preparer resubmits a payment in Changes Requested, THE Relay system SHALL create a new Revision on the same Payment Request, supersede the prior Revision, and preserve all prior Revisions in the payment's history.

3.4 WHEN the Approver rejects a Payment Request, THE Relay system SHALL require a reason, record it, and move the payment to Rejected.

3.5 WHEN the Preparer withdraws a Payment Request that is Pending Approval, THE Relay system SHALL move it to Withdrawn, remove it from the Approver's pending queue, and create no Ledger Entry.

3.6 THE Relay system SHALL treat Withdrawn, Rejected, Completed, and Failed as Terminal States permitting no further lifecycle actions.

3.7 IF a lifecycle action is requested that is not valid for the payment's current state, THEN THE Relay system SHALL reject it at the backend with an explanation, regardless of what the user interface offers.

3.8 IF a lifecycle action is requested by a role not permitted to perform it, THEN THE Relay system SHALL reject it at the backend, regardless of what the user interface offers.

3.9 WHEN the Approver records a review decision (approval, rejection, or request for changes), THE Relay system SHALL apply the decision to exactly the Revision the Approver reviewed.

3.10 IF a review decision references a Revision that is no longer current, THEN THE Relay system SHALL reject the decision as stale with an understandable message, create no financial or lifecycle mutation, and direct the Approver to review the payment's current Revision.

3.11 IF a request-changes or rejection reason is blank or longer than 500 characters, THEN THE Relay system SHALL reject the decision with a field-specific validation error and create no mutation.

3.12 WHEN the Approver requests changes or rejects a payment, THE Relay system SHALL collect the reason in a multiline field, and WHEN the Approver rejects, THE Relay system SHALL state that rejection is final and that a new request would be required.

3.13 WHEN the Preparer withdraws a payment, THE Relay system SHALL require a confirmation stating that withdrawal is final and that the request cannot be resubmitted.

3.14 WHEN the Preparer opens a payment in Changes Requested for correction, THE Relay system SHALL display the Approver's reason within the correction form, the current and next Revision as "Version n → Version n+1", and the preserved payment identity, and SHALL keep prior Revisions available in expandable history.

3.15 WHEN a review or withdrawal dialog is open, THE Relay system SHALL bind its decision to the Revision displayed when the dialog opened, and IF the decision is rejected as stale or as invalid for the current state, THEN THE Relay system SHALL leave the payment unchanged and refresh the display to the current Revision.

### Requirement 4: Role permissions and financial visibility

**User Story:** As the business owner, I want the Approver to hold all financial information and the Preparer to hold none, so that liquidity decisions stay with the owner and request preparation is never influenced by today's balance.

#### Acceptance Criteria

4.1 THE Relay system SHALL grant the Approver role review-only authority: the Approver may change a payment's approval state but never modify any submitted payment content, financial or non-financial.

4.2 WHILE the Preparer perspective is active, THE Relay system SHALL not expose Ledger Entries, Reservations or reserved balances, the Available Balance, Expected Inflows, Projected Available Balance, aggregate funding shortfalls, company liquidity projections, or any insufficient-funds reason through any API response, history entry, or user-interface element, while continuing to expose individual payment amounts and Payment Fees.

4.3 WHEN an approval attempt is declined for insufficient funds, THE Relay system SHALL record a history event stating the financial reason and make that event visible to the Approver.

4.4 WHEN an approval attempt is declined for insufficient funds, THE Relay system SHALL continue to show the payment to the Preparer as Pending Approval with no indication of the financial reason.

4.5 WHEN the role switcher changes perspective within a Demo Session, THE Relay system SHALL present the same Workspace's payments through the selected role's permissions without requiring registration or credentials.

4.6 WHEN different browser tabs within the same active Demo Session hold different Role Perspectives, THE Relay system SHALL allow each tab to act under its own active role concurrently without changing the other tab's Role Perspective.

4.7 WHEN a new browser tab opens a Demo Session, THE Relay system SHALL default that tab to the Approver (David) perspective and SHALL display both role choices in the header at all times.

4.8 WHEN the user switches Role Perspective, THE Relay system SHALL close open dialogs, clear the payment selection and other role-specific interface state, and preserve the per-tab perspective.

4.9 WHILE the Preparer perspective is active, THE Relay system SHALL expose through history entries only the event kinds SUBMITTED, REVISED, WITHDRAWN, CHANGES_REQUESTED, REJECTED, APPROVED, COMPLETED, and FAILED, and SHALL omit each event's detail payload.

### Requirement 5: Approval and atomic reservation

**User Story:** As the Approver, I want approving a payment to commit funds atomically and to fail safely when funds are short, so that approvals never over-commit the company's money and never force the Preparer to resubmit on my behalf.

#### Acceptance Criteria

5.1 WHEN the Approver approves a Payment Request and the Available Balance covers the Total Commitment, THE Relay system SHALL atomically create the Reservation and move the payment to Approved.

5.2 WHEN the Approver approves a Payment Request whose Total Commitment exceeds the Available Balance, THE Relay system SHALL leave the payment Pending Approval, create no Reservation, and record the declined-approval history event described in Requirement 4.3.

5.3 THE Relay system SHALL derive the Available Balance from Ledger Entries as opening balance plus posted inflows, minus settled debits, minus active Reservations.

5.4 WHERE a Payment Request is Pending Approval, THE Relay system SHALL require an explicit Approver confirmation that states approval is final and that the payment cannot be withdrawn or canceled afterward.

5.5 WHEN the Approver opens the approval confirmation, THE Relay system SHALL list the vendor, invoice reference, Revision, Payment Rail, Payment Fee, Total Commitment, and the funds remaining after approval.

### Requirement 6: Concurrency and idempotency

**User Story:** As the Approver, I want concurrent actions and retried requests to be handled safely, so that Relay never over-commits funds, executes a payment twice, or moves a payment backward, whatever the timing.

#### Acceptance Criteria

6.1 WHEN approval attempts for two different payments commit concurrently against the same Available Balance, and each payment is individually affordable but both together exceed the Available Balance, THE Relay system SHALL allow at most one approval to create its Reservation and SHALL apply the insufficient-funds behavior of Requirement 5.2 to the other.

6.2 WHEN a withdrawal and an approval for the same payment race, THE Relay system SHALL allow exactly one of the two actions to succeed, SHALL provide the unsuccessful user an understandable explanation, and SHALL leave financial state consistent with the successful action alone.

6.3 WHEN two competing review decisions (approval, rejection, change request, or withdrawal) for the same payment race, THE Relay system SHALL allow exactly one decision to commit and SHALL inform the losing actor of the payment's resulting state.

6.4 WHEN an approval request is retried after its original response was lost, THE Relay system SHALL create no second Reservation and no second execution, SHALL return the payment's current state, and SHALL never regress the payment from a later state, even where processing has completed or failed.

6.5 THE Relay system SHALL permit at most one Reservation per payment and at most one settlement-or-release entry per payment, and SHALL never record both a settlement and a release for the same payment.

6.6 THE Relay system SHALL reject a duplicate execution trigger for a payment that has already started or completed Simulated Processing.

6.7 WHEN approval attempts for different payments commit concurrently and the Available Balance covers both payments' Total Commitments, THE Relay system SHALL allow both approvals to succeed.

6.8 THE Relay system SHALL apply idempotent handling to every mutating operation exposed by its API, replaying the stored outcome when the same operation identity is repeated and creating no duplicate effect.

6.9 WHEN an approval attempt that was declined for insufficient funds is retried under its original operation identity after funds change, THE Relay system SHALL replay the original declined outcome without authorizing the payment, and SHALL require a new Approver decision to approve it.

### Requirement 7: Simulated processing and outcome model

**User Story:** As the Approver, I want approved payments to move through visibly different simulated rails with honest outcomes, so that I can trust the status Relay shows me.

#### Acceptance Criteria

7.1 WHEN a payment is approved, THE Relay system SHALL start Simulated Processing for that payment with timing that reflects its Payment Rail, completing wire in approximately three seconds and ACH in approximately eight seconds.

7.2 WHEN Simulated Processing ends in Confirmed Success, THE Relay system SHALL record the success, settle the payment's Reservation as a final debit, and display the payment as Completed.

7.3 WHEN Simulated Processing ends in Confirmed Failure, THE Relay system SHALL record the failure, release the payment's Reservation back into the Available Balance, and display the payment as Failed with its failure recorded in history.

7.4 THE Relay system SHALL model exactly three Simulated Processing outcomes: Confirmed Success, Confirmed Failure, and Uncertain Outcome.

7.5 THE Relay system SHALL exclude post-settlement returns from the MVP.

7.6 WHEN a payment's Simulated Processing outcome is an Uncertain Outcome, THE Relay system SHALL display an unknown-outcome status and offer exactly one next step: the Verification Action.

7.7 WHEN the Verification Action retrieves the simulated result, THE Relay system SHALL apply the retrieved result and SHALL not offer the Approver any choice of financial outcome.

### Requirement 8: Uncertain outcome resolution

**User Story:** As the Approver, I want an unknown payment outcome to hold its funds until its result is retrieved, so that Relay never spends or releases money on an assumption.

#### Acceptance Criteria

8.1 WHILE a payment's outcome is an Uncertain Outcome, THE Relay system SHALL hold the payment's Reservation and SHALL continue to count that Reservation against the Available Balance.

8.2 WHEN the Approver performs the Verification Action for a payment with an Uncertain Outcome, THE Relay system SHALL resolve the payment to either Confirmed Success or Confirmed Failure and SHALL apply the corresponding settlement or release exactly once.

8.3 WHILE a payment's outcome is an Uncertain Outcome, THE Relay system SHALL present no action that withdraws, cancels, or re-initiates that payment.

8.4 THE Relay system SHALL restrict the Verification Action to the Approver role.

8.5 WHEN a payment has an Uncertain Outcome, THE Relay system SHALL display it as "Confirmation pending" in all customer-facing interface elements and list it under Exceptions.

8.6 WHEN the Approver chooses "Check payment status" for a Confirmation pending payment, THE Relay system SHALL retrieve the existing simulated result exactly once and SHALL initiate no further payment.

### Requirement 9: Demo scenario, controls, and session persistence

**User Story:** As a demo visitor, I want a seeded, interactive scenario with deterministic controls and a stable session, so that I can experience the full workflow, including every outcome and the funds shortfall, in minutes and reliably.

#### Acceptance Criteria

9.1 WHEN a Demo Session is created, THE Relay system SHALL seed an opening balance of $85,000, an Expected Inflow of $40,000, and three Payment Requests Pending Approval attributed to the Preparer: Pacific Equipment $50,000 by wire, West Coast Materials $12,500 by wire, and Coastal Logistics $30,000 by ACH, together with the further Payment Requests described in 9.14.

9.2 WHEN a Demo Session is seeded, THE Relay system SHALL display to the Approver that approving all three seeded payments requires $92,550.50 including Payment Fees against an Available Balance that excludes the unposted Expected Inflow, producing a shortfall of $7,550.50.

9.3 WHILE the Expected Inflow is unposted, THE Relay system SHALL display it to the Approver as pending and SHALL exclude it from the Available Balance.

9.4 WHEN the Demo Deposit Control is triggered, THE Relay system SHALL post the Expected Inflow exactly once and atomically increase the Available Balance by $40,000.

9.5 THE Relay system SHALL default the Simulated Processing outcome of approved payments to Confirmed Success when no Outcome Control is active.

9.6 WHEN an Outcome Control is set to Confirmed Failure or Uncertain Outcome, THE Relay system SHALL apply that outcome to the next successfully approved payment only, consume the setting once upon that successful approval, retain the setting when an approval attempt is declined or an approval dialog is cancelled, and predetermine the retrieved result that an Uncertain Outcome resolves to.

9.7 WHEN Reset is invoked, THE Relay system SHALL restore the Demo Session to its seeded scenario, including an unposted Expected Inflow and the exact 27-payment seeded set described in 9.14, with the three seeded Payment Requests Pending Approval unchanged.

9.8 WHEN Reset is invoked, THE Relay system SHALL prevent outstanding processing events from the prior session state from affecting payments or balances in the restored scenario.

9.9 WHEN the browser is refreshed, an additional tab is opened within the same active Demo Session, or the role perspective is switched, THE Relay system SHALL preserve that session's Workspace state.

9.10 WHEN a visitor returns through the same browser within 24 hours of a Demo Session's most recent activity, THE Relay system SHALL reconnect the visitor to that existing Demo Session with its Workspace state intact.

9.11 WHEN a visitor returns after a Demo Session has been inactive for 24 hours, THE Relay system SHALL create a fresh Demo Session and inform the visitor that the previous workspace has expired.

9.12 THE Relay system SHALL present demo controls on a visually separated demo surface that is clearly distinct from the product user interface.

9.13 WHILE the Preparer perspective is active, THE Relay system SHALL not expose the Demo Deposit Control, the Outcome Control, or Reset through any user-interface element or API response available to that perspective.

9.14 WHEN a Demo Session is seeded, THE Relay system SHALL create 27 Payment Requests: the three Pending Approval payments of 9.1, two Changes Requested payments each with a useful correction reason, fifteen Completed payments, three Rejected payments each with a reason, two Failed payments, and two Withdrawn payments, all using Preapproved Vendors and due dates computed deterministically relative to the current business date.

9.15 WHEN a Demo Session is seeded or reset, THE Relay system SHALL create no processing jobs and no Reservations.

9.16 WHEN a Demo Session is seeded, THE Relay system SHALL treat Historical Payments as activity preceding the opening-balance snapshot, SHALL treat the $85,000 opening entry as the balance after that history, and SHALL create no Ledger Entries and no processing jobs for Historical Payments, recording their outcomes only as history events.

9.17 THE Relay system SHALL apply the ledger and processing requirements 5.1-5.3, 6.5, 7.2, and 7.3 to in-session financial activity only, and SHALL not require Historical Payments to carry Reservation, settlement, or release entries.

9.18 WHERE the Approver perspective is active, THE Relay system SHALL provide a single "Demo scenarios" button in the header that opens the Demo Scenarios Panel, and the panel SHALL explain that only the simulator controls these responses and SHALL remain separate from payment decisions.

9.19 WHEN the Approver triggers the deposit in the Demo Scenarios Panel, THE Relay system SHALL post the Expected Inflow immediately and once only.

9.20 WHEN the Approver opens the Demo Scenarios Panel, THE Relay system SHALL offer the Next Payment Simulation choices Normal processing (default), Payment failure, Lost confirmation → succeeded, and Lost confirmation → failed.

9.21 WHEN the Approver chooses Reset, THE Relay system SHALL require an explicit confirmation before restoring the seeded scenario.

9.22 WHILE a Lost confirmation simulation is pending verification, THE Relay system SHALL show the predetermined result only inside the Demo Scenarios Panel and not in the payment's status, history, or detail.

### Requirement 10: Demo isolation and hosting

**User Story:** As the application owner, I want each visitor to an isolated, publicly hosted demo environment, so that concurrent visitors cannot see or disturb each other's data and reviewers can reach the workflow without setup.

#### Acceptance Criteria

10.1 WHEN a visitor opens Relay without a valid existing Demo Session, THE Relay system SHALL create an isolated Demo Session whose payments, ledger, and demo controls are not visible to and not affected by any other visitor's actions.

10.2 WHEN Reset is invoked for one Demo Session, THE Relay system SHALL leave every other Demo Session unchanged.

10.3 THE Relay system SHALL be deployable to a publicly accessible hosted environment with isolated synthetic data as a release deliverable.

### Requirement 11: Workspace user experience

**User Story:** As the Preparer, I want the workspace to tell me instantly what needs my attention; and as the Approver, I want it to tell me instantly what my money situation is, so that both of us can act without hunting for context.

#### Acceptance Criteria

11.1 WHEN the payment list is displayed on a desktop viewport, THE Relay system SHALL present a scrollable payment list beside a sticky detail pane for the selected payment.

11.2 WHEN the workspace is displayed on a narrow viewport, THE Relay system SHALL present the selected payment's details in a full-screen detail view.

11.3 WHEN the user returns to the payment list after viewing a payment's details or switching perspective, THE Relay system SHALL preserve active filters and the list's scroll position, except that the Preparer's automatic landing on Changes requested (Requirement 11.29) opens that view with default filters and priority order. A search typed in one perspective but not yet applied SHALL NOT be applied after switching perspective.

11.4 WHEN a payment's details are displayed, THE Relay system SHALL show a status badge, the history of that payment with prior Revisions presented as a collapsed summary that can be expanded, and the next step available to the current role.

11.5 WHEN the Approver's workspace is displayed, THE Relay system SHALL summarize the Available Balance, total pending obligations, Expected Inflows, and any funding shortfall against those obligations, and SHALL show the Projected Available Balance for the selected Pending Approval payment.

11.6 WHEN payment state changes for any reason, including Simulated Processing outcomes or actions taken from another tab or window sharing the session, THE Relay system SHALL update the affected perspective without requiring a manual refresh, using lightweight polling only while processing or uncertain outcomes are active.

11.7 WHEN the Preparer's workspace is displayed, THE Relay system SHALL distinguish requests that need the Preparer's attention, requests awaiting approval, requests in Changes Requested, and outstanding requests that are Overdue, Due Today, or Due Soon, without presenting company liquidity information.

11.12 WHEN outstanding payments are displayed, THE Relay system SHALL classify Overdue, Due Today, and Due Soon against the current business date rather than the date the payment was prepared.

11.8 WHEN the user searches by vendor or invoice number or filters by payment status, THE Relay system SHALL apply the search or filter to the payment list within the current perspective.

11.9 WHEN a user completes, or fails to complete, a payment action, THE Relay system SHALL provide clear action feedback.

11.10 WHEN the Workspace is loading data, contains no payments matching the active filters, or fails to load data, THE Relay system SHALL present corresponding loading, empty, and error states.

11.11 THE Relay system SHALL exclude charts, bulk selection, CSV export, and additional dashboards or reporting beyond the summaries described in this requirement from the MVP workspace.

11.13 THE Relay system SHALL present the Workspace in the Evergreen visual design: navy header, mint logo, emerald actions, light background, a joined summary strip, vendor avatars, a selection state, status badges, and consistent typography and spacing, with no theme or layout selectors.

11.14 WHEN the Preparer perspective is displayed, THE Relay system SHALL default to the All payments view with Changes Requested payments first, and SHALL show clickable summary counts for Changes requested, Pending approval, Overdue (outstanding payments only), and Completed that open the corresponding view.

11.15 WHEN the Approver perspective is displayed, THE Relay system SHALL default to the Needs approval view.

11.16 THE Relay system SHALL offer status tabs of Needs approval, All payments, Changes requested, Processing, Completed, Exceptions, and Withdrawn to the Approver, and All payments, Changes requested, Pending approval, Processing, Completed, Exceptions, and Withdrawn to the Preparer, where Exceptions comprises Rejected, Failed, and Uncertain Outcome payments.

11.17 WHEN the user uses the list controls, THE Relay system SHALL support search by vendor, invoice, or payment reference; a method filter (ACH, Wire); a due filter (Overdue, Due today, Due soon); and sorting by Priority, Newest, Due first, Highest amount, and Lowest amount.

11.18 THE Relay system SHALL display each payment reference in the format "RLY-" followed by the payment identifier.

11.19 WHEN an outstanding payment is displayed, THE Relay system SHALL distinguish Overdue (with the number of days), Due today, and Due within 7 days, computed from API-supplied business dates in the America/Los_Angeles time zone.

11.20 THE Relay system SHALL display every monetary amount in USD with thousands separators and two decimal places, formatted from parsed values and not from raw amount strings.

11.21 WHILE the detail pane is displayed on a short desktop viewport, THE Relay system SHALL keep the payment's actions reachable in a sticky action bar.

11.22 WHEN the full-screen detail view is displayed on a narrow viewport, THE Relay system SHALL provide back navigation to the payment list.

11.23 THE Relay system SHALL label the Uncertain Outcome status "Confirmation pending" in every customer-facing interface element.

11.24 WHEN a visitor first opens the Workspace, THE Relay system SHALL display a dismissible introduction, and THE Relay system SHALL provide a "Demo guide" control that reopens the guide, whose content is role-safe: financial content, demo controls, and funding explanations appear only for the Approver, and only functionality available in the current build is described.

11.25 WHEN the Workspace loads, THE Relay system SHALL initialize the Demo Session with a single GET /api/session request before issuing other requests.

11.26 WHILE an increment's backing APIs are not yet delivered, THE Relay system SHALL show only controls backed by working APIs: in Increment 1 no Approve action, available-balance card, shortfall or surplus banner, payment-impact projection, or Demo scenarios button, and an Approver summary limited to the awaiting-approval total including fees with its count and the unposted expected deposit.

11.27 WHERE the Approver financial interface is delivered, THE Relay system SHALL present three summary cards (Available balance, Awaiting approval, Expected deposit), a dynamic shortfall or surplus banner, and for the selected Pending Approval payment a projection labeled "Available after approval" or "Additional funds needed".

11.28 WHEN the Approver selects a Pending Approval payment that is unaffordable, AND the unposted Expected Inflow would cover that payment's shortfall, AND demo controls are available, THE Relay system SHALL show a secondary demo tip within the payment-impact section naming the Expected Inflow amount from the workspace and pointing to Demo scenarios, and SHALL hide it once the deposit is posted or the payment becomes affordable. An aggregate shortfall across pending payments alone SHALL NOT show the tip.

11.29 WHEN the Preparer perspective is entered (on first load of a tab with no explicit view in the URL, or by switching from the Approver), THE Relay system SHALL decide the landing from a workspace response completed after that entry, never from cached data, AND, if Changes Requested payments exist, SHALL open Changes requested with default filters and priority order and, on desktop, select its first payment by the server's priority order so the review reason is visible; otherwise it SHALL keep the current All payments view. THE Relay system SHALL apply the landing once per entry, SHALL cancel a pending landing as soon as the Preparer changes the view herself so a delayed response cannot override her navigation, SHALL NOT reapply it on refetches, polling, cross-tab signals, or reloads after the Preparer navigates explicitly, and SHALL NOT open the mobile detail view automatically.

11.30 WHEN a payment's detail is displayed, THE Relay system SHALL place the role's decision actions immediately after the payment figures and payment-impact section and before the payment history, without removing any financial figure.

## Scope boundaries

### Included in the MVP

- Preparation, revision, withdrawal, and terminal rejection of Payment Requests, with reasons, preserved Revisions, and an explicit lifecycle.
- Duplicate Invoice Detection as a non-blocking warning before submission and during review, plus idempotent handling of repeated submission operations.
- Sole-approver review with atomic reservation of the Total Commitment.
- Minimal append-only financial core with derived Available Balance, Expected Inflow posting, and Approver-only financial summaries.
- Simulated Processing with three deterministic-outcome paths and retrieval-based resolution of Uncertain Outcomes.
- Demo seeding, Demo Deposit Control, Outcome Controls, Reset, per-visitor isolation with session persistence, a role switcher over one shared Workspace, and a hosted demo release.

### Explicitly deferred (future enhancements)

- Multiple approvers, approval thresholds, and approval limits.
- Notifications by email or push.
- Vendor management user interface beyond the seeded Preapproved Vendor list.
- Post-settlement payment returns and compensating entries.
- Withdrawal or cancellation after approval.
- Invoice attachments.
- CSV export and reporting beyond the summaries in Requirement 11.
- Multi-currency support and payment rails beyond ACH and domestic wire.
