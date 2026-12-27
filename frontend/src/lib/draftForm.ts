import type { Payment, PaymentDraft, Rail } from './types';

/** Raw form values, kept as strings so every keystroke is preserved. */
export interface FormValues {
  vendorCode: string;
  invoiceNumber: string;
  amount: string;
  dueDate: string;
  rail: Rail;
  note: string;
}

export type FormErrors = Partial<Record<'vendorCode' | 'invoiceNumber' | 'amount' | 'dueDate' | 'rail' | 'note', string>>;

export function emptyFormValues(defaultDueDate: string): FormValues {
  return { vendorCode: '', invoiceNumber: '', amount: '', dueDate: defaultDueDate, rail: 'ACH', note: '' };
}

/** Prefill the correction form from the payment's current revision. */
export function valuesFromPayment(payment: Payment): FormValues {
  return {
    vendorCode: payment.vendorCode,
    invoiceNumber: payment.invoiceNumber,
    amount: payment.amount.toFixed(2),
    dueDate: payment.dueDate,
    rail: payment.rail,
    note: payment.note ?? '',
  };
}

const AMOUNT_PATTERN = /^\d{1,12}(\.\d{1,2})?$/;

/** Parse a positive USD amount with at most two decimals; null when invalid. */
export function parseAmount(raw: string): number | null {
  const trimmed = raw.trim();
  if (!AMOUNT_PATTERN.test(trimmed)) return null;
  const value = Number(trimmed);
  return value > 0 ? value : null;
}

/** Client-side field checks; the API remains the authority (400 fieldErrors). */
export function validateForm(values: FormValues): { draft: PaymentDraft | null; errors: FormErrors } {
  const errors: FormErrors = {};
  if (values.vendorCode === '') errors.vendorCode = 'Select an approved vendor.';
  const invoice = values.invoiceNumber.trim();
  if (invoice === '') errors.invoiceNumber = 'Enter the invoice reference.';
  else if (invoice.length > 64) errors.invoiceNumber = 'Use 64 characters or fewer.';
  const amount = parseAmount(values.amount);
  if (amount === null) errors.amount = 'Enter an amount greater than $0.00, with up to two decimals.';
  if (values.dueDate === '') errors.dueDate = 'Choose the invoice due date.';
  if (values.note.length > 250) errors.note = 'Use 250 characters or fewer.';
  if (Object.keys(errors).length > 0 || amount === null) return { draft: null, errors };
  return {
    draft: {
      vendorCode: values.vendorCode,
      invoiceNumber: invoice,
      amount,
      rail: values.rail,
      dueDate: values.dueDate,
      note: values.note.trim(),
    },
    errors,
  };
}

/** Map API field names onto form fields. */
export function mapFieldErrors(fieldErrors: Record<string, string>): FormErrors {
  const errors: FormErrors = {};
  for (const [key, message] of Object.entries(fieldErrors)) {
    if (
      key === 'vendorCode' ||
      key === 'invoiceNumber' ||
      key === 'amount' ||
      key === 'dueDate' ||
      key === 'rail' ||
      key === 'note'
    ) {
      errors[key] = message;
    }
  }
  return errors;
}
