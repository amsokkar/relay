# How I built Relay with Kiro

One of my first decisions was who should see the bank balance. Sarah needs to report what the company owes, even when it cannot pay today. David needs to decide what can leave the account now. Kiro challenged that split early on. It came up again during release review when a delayed notification exposed a balance-related detail after a role switch.

[Read six selected exchanges](selected-exchanges.md) to follow that decision and the engineering tradeoffs behind it. The [session timeline](collaboration-log.md) covers the first 19 turns, including changes to the implementation plan.

## How I used AI

Kiro was my primary development environment. I used its spec workflow to refine the [requirements](../../.kiro/specs/relay-payment-workflow/requirements.md), review the [design](../../.kiro/specs/relay-payment-workflow/design.md) and implement the [tasks](../../.kiro/specs/relay-payment-workflow/tasks.md) in increments. I used ChatGPT for product discovery, prototypes, the logging scaffold, prompt refinement and documentation. I used Codex for independent code review, verification and release preparation. I evaluated the recommendations and made the final product and engineering decisions.

## What the records capture

I set up [Kiro hooks](../../.kiro/hooks/relay.json) and a [capture script](../../scripts/capture.mjs) to log prompts and completion events during development. The timeline and selected exchanges cover the first 19 development turns through 14:47 UTC on December 26, 2026. The timeline uses timestamped messages and hook invocation records from Kiro’s native export. The quoted replies come from that export too.

The hooks captured 18 of those prompts and their matching stops. The first prompt appears only in the export because the local Node runtime could not load a library.

On December 27 UTC, four more prompts covered documentation, usability improvements, independent review feedback and fixes. The log contains three stops for those four prompts, so one prompt has no recorded stop. These follow-up exchanges are outside the exported timeline.

In total, the log contains 47 events through December 27 at 07:33 UTC. That includes 22 development prompts, 21 development stops and two prompt-and-stop pairs from setup checks. Stop events contain no reply text.

I kept the raw files private because they contain local paths, session identifiers and tool output. The excerpts preserve the original wording with whitespace normalized. The headings and explanatory notes were added after development.
