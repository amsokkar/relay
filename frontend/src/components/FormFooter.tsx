import type { ReactNode } from 'react';
/**
 * Action buttons of a modal form. Pinned to the bottom edge of the dialog
 * (sticky, white, top border) so they stay visible while a tall body scrolls.
 */
export function FormFooter({ children }: { children: ReactNode }) {
  return <div className="buttons form-footer">{children}</div>;
}
