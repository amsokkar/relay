import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { ActionDialog } from './ActionDialog';
import { PaymentForm } from './PaymentForm';
const context = { actionId: 'a1', generation: 1 } as never;
const footer = (html: string) => /<div class="buttons form-footer">(.*?)<\/div>/s.exec(html)?.[1] ?? '';
describe('sticky form footer', () => {
  it('holds the New payment action buttons', () => {
    const html = renderToStaticMarkup(
      <QueryClientProvider client={new QueryClient()}>
        <PaymentForm
          dialog={{ kind: 'form', paymentId: null, baseRevisionId: null, payment: null, context }}
          businessDate="2026-12-26"
          zone="America/Los_Angeles"
          onClose={() => undefined}
          onSuccess={() => undefined}
          onStale={() => undefined}
        />
      </QueryClientProvider>,
    );
    expect(footer(html)).toContain('Cancel');
    expect(footer(html)).toContain('Submit for approval');
    expect(html.indexOf('form-footer')).toBeGreaterThan(html.indexOf('name="note"'));
  });
  it('holds the review dialog action buttons', () => {
    const html = renderToStaticMarkup(
      <ActionDialog
        dialog={{
          kind: 'review',
          action: 'REJECT',
          paymentId: 1,
          revisionId: 2,
          revisionNumber: 1,
          vendorName: 'Pacific Equipment',
          invoiceNumber: 'PE-1',
          rail: 'ACH',
          totalCommitment: 100,
          context,
        }}
        onClose={() => undefined}
        onSuccess={() => undefined}
        onStale={() => undefined}
      />,
    );
    expect(footer(html)).toContain('Cancel');
    expect(footer(html)).toContain('Reject');
  });
});
