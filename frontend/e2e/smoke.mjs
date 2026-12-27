// Relay Increment-3 smoke journey. Run it with the docker command in README.md; it needs `playwright`
// installed ad hoc (it is intentionally NOT a project dependency).
//
// Env: BASE_URL (default http://host.docker.internal:5173), SHOT_DIR (default /shots).
// A fresh browser context is a fresh demo session, so the journey starts from the seeded scenario.
import { chromium } from 'playwright';
import { mkdirSync } from 'node:fs';

const BASE_URL = process.env.BASE_URL ?? 'http://host.docker.internal:5173';
const SHOT_DIR = process.env.SHOT_DIR ?? '/shots';
mkdirSync(SHOT_DIR, { recursive: true });

const results = [];
let page;

async function step(name, fn) {
  try {
    await fn();
    results.push({ name, ok: true });
    console.log(`PASS  ${name}`);
  } catch (error) {
    results.push({ name, ok: false, error: String(error.message ?? error).split('\n')[0] });
    console.log(`FAIL  ${name}\n      ${String(error.message ?? error).split('\n').slice(0, 3).join('\n      ')}`);
    await shot(`FAILED-${name.replace(/\W+/g, '-')}`).catch(() => {});
    throw error;
  }
}

const shot = (name) => page.screenshot({ path: `${SHOT_DIR}/${name}.png` });
const T = 30_000;

async function expectText(text, scope = page.locator('body'), timeout = T) {
  await scope.getByText(text, { exact: false }).first().waitFor({ state: 'visible', timeout });
}
const summary = () => page.getByRole('region', { name: 'Summary' });
const row = (text) => page.locator('button.item', { hasText: text });
const tab = (label) => page.getByRole('navigation', { name: 'Payment views' }).getByRole('button', { name: label });
const dialog = () => page.getByRole('dialog');
const switchTo = (name) => page.getByRole('group', { name: 'View as' }).getByRole('button', { name }).click();

async function available(expected) {
  await expectText(expected, summary());
}

// A first visit opens the "Which payments can wait?" guide; screenshot it once, then explore as David.
async function dismissGuide(shotName) {
  await dialog().getByRole('heading', { name: 'Which payments can wait?' }).waitFor({ timeout: T });
  if (shotName) await shot(shotName);
  await dialog().getByRole('button', { name: 'Explore as David' }).click();
  await dialog().waitFor({ state: 'detached', timeout: T });
}

async function openScenarios() {
  await page.getByRole('button', { name: 'Demo scenarios' }).click();
  await dialog().getByRole('heading', { name: 'Demo scenarios' }).waitFor();
}

async function chooseScenario(name) {
  await openScenarios();
  await dialog().getByLabel(name).check();
  await dialog().getByRole('button', { name: 'Apply to next approval' }).click();
  await dialog().waitFor({ state: 'detached' }).catch(() => {});
}

async function approveRow(text) {
  await tab('Needs approval').click();
  await row(text).first().click();
  await page.getByRole('button', { name: 'Approve & send' }).first().click();
  await dialog().getByRole('button', { name: 'Approve & send' }).click();
}

const browser = await chromium.launch();
try {
  // ---------------------------------------------------------------- desktop 1440x900
  const desktop = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  page = await desktop.newPage();

  await step('seed figures for David', async () => {
    await page.goto(BASE_URL);
    await dismissGuide('00-first-visit-guide');
    await expectText('$85,000.00', summary());
    await expectText('$92,550.50', summary());
    await expectText('+$40,000.00', summary());
    await expectText('$7,550.50');
    await page.getByRole('button', { name: /All payments/ }).click();
    await expectText('27', tab('All payments'));
    await shot('01-david-seed');
  });

  await step('Sarah duplicate invoice: warning then continue', async () => {
    await switchTo(/Sarah/);
    await page.getByRole('button', { name: /New payment/ }).click();
    await dialog().getByLabel('Approved vendor').selectOption({ label: 'Pacific Equipment' });
    await dialog().getByLabel('Invoice reference').fill('PE-2024-0142');
    await dialog().getByLabel('Amount (USD)').fill('100.00');
    const due = new Date(Date.now() + 30 * 86_400_000).toISOString().slice(0, 10);
    await dialog().getByLabel('Invoice due date').fill(due);
    await dialog().getByLabel('Payment method').selectOption('ACH');
    await dialog().getByRole('button', { name: 'Submit for approval' }).click();
    await dialog().getByRole('heading', { name: 'Possible duplicate payment' }).waitFor({ timeout: T });
    await shot('02-sarah-duplicate-warning');
    await dialog().getByRole('button', { name: 'Submit anyway' }).click();
    await dialog().waitFor({ state: 'detached', timeout: T });
    await expectText('4', tab('Pending approval'));
    await shot('03-sarah-submitted');
  });

  await step('David approves Pacific Equipment: Processing, then Completed, available stays $34,975.00', async () => {
    await switchTo(/David/);
    await approveRow('$50,000.00');
    await available('$34,975.00');
    await tab('Processing').click();
    await row('Pacific Equipment').first().waitFor({ timeout: T });
    await shot('04-pacific-processing');
    await tab('Completed').click();
    await row('$50,000.00').first().waitFor({ timeout: 40_000 });
    await available('$34,975.00');
    await shot('05-pacific-completed');
  });

  await step('insufficient funds blocks the next approval', async () => {
    await approveRow('Coastal Logistics');
    await available('$4,974.50');
    await tab('Needs approval').click();
    await row('West Coast Materials').first().click();
    await page.getByRole('button', { name: 'Approve & send' }).first().waitFor();
    if (!(await page.getByRole('button', { name: 'Approve & send' }).first().isDisabled())) {
      throw new Error('Approve & send should be disabled when funds are insufficient');
    }
    await expectText('$7,550.50');
    await shot('06-insufficient-funds');
  });

  await step('deposit posts exactly once', async () => {
    await openScenarios();
    await dialog().getByRole('button', { name: /Post .*deposit/ }).click();
    await expectText('posted', dialog());
    if ((await dialog().getByRole('button', { name: /Post .*deposit/ }).count()) !== 0) {
      throw new Error('deposit button still offered after posting');
    }
    await shot('07-deposit-posted');
    await dialog().getByRole('button', { name: 'Close' }).click();
    await available('$44,974.50');
  });

  await step('Payment failure scenario: Failed, funds released', async () => {
    await chooseScenario('Payment failure');
    await expectText('Demo scenario set for the next approval');
    await approveRow('WCM-0117');
    await available('$32,449.50');
    await tab('Exceptions').click();
    await row('WCM-0117').first().waitFor({ timeout: 40_000 });
    await expectText('Failed', row('WCM-0117').first());
    await available('$44,974.50');
    await shot('08-payment-failed-funds-released');
  });

  await step('Lost confirmation: Confirmation pending, Check payment status resolves once', async () => {
    await chooseScenario('Lost confirmation · Payment failed');
    await approveRow('$100.00');
    await tab('Exceptions').click();
    const pending = row('$100.00');
    await expectText('Confirmation pending', pending.first(), 40_000);
    await pending.first().click();
    await shot('09-confirmation-pending');
    await page.getByRole('button', { name: 'Check payment status' }).first().click();
    await dialog().getByRole('button', { name: 'Check payment status' }).click();
    await dialog().waitFor({ state: 'detached', timeout: T });
    await expectText('Failed', row('$100.00').first());
    await available('$44,974.50');
    if ((await page.getByRole('button', { name: 'Check payment status' }).count()) !== 0) {
      throw new Error('Check payment status still offered after resolution');
    }
    await shot('10-uncertain-resolved');
  });

  await step('Reset with confirmation: 27 payments and $85,000.00', async () => {
    await openScenarios();
    await page.getByRole('dialog', { name: 'Demo scenarios' }).getByRole('button', { name: 'Reset demo' }).click();
    const confirm = page.getByRole('dialog', { name: 'Reset demo?' });
    await confirm.waitFor();
    await shot('11-reset-confirm');
    await confirm.getByRole('button', { name: 'Reset demo' }).click();
    await page.getByRole('dialog').first().waitFor({ state: 'detached', timeout: T });
    await available('$85,000.00');
    await available('$92,550.50');
    await tab('All payments').click();
    await expectText('27', tab('All payments'));
    await shot('12-after-reset');
  });
  await desktop.close();

  // ---------------------------------------------------------------- mobile 390x844
  const mobile = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
  page = await mobile.newPage();

  await step('mobile: seed, detail, scenarios, Sarah form', async () => {
    await page.goto(BASE_URL);
    await dismissGuide();
    await expectText('$85,000.00', summary());
    await shot('m1-david-seed');
    await tab('Needs approval').click();
    await row('Pacific Equipment').first().click();
    await page.getByRole('button', { name: 'Approve & send' }).first().waitFor();
    await shot('m2-detail');
    await page.getByRole('button', { name: /Payments/ }).first().click();
    await openScenarios();
    await shot('m3-scenarios');
    await dialog().getByRole('button', { name: 'Close' }).click();
    await switchTo(/Sarah/);
    await page.getByRole('button', { name: /New payment/ }).click();
    await dialog().getByRole('heading', { name: 'New payment' }).waitFor();
    await shot('m4-sarah-form');
  });
  await mobile.close();
} catch {
  // the failing step is already reported
} finally {
  await browser.close();
}

const failed = results.filter((r) => !r.ok);
console.log(`\n${results.length - failed.length}/${results.length} steps passed; screenshots in ${SHOT_DIR}`);
process.exit(failed.length === 0 ? 0 : 1);
