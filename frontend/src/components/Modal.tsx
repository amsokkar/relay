import { useEffect, useRef, type ReactNode } from 'react';

interface ModalProps {
  labelledBy?: string;
  label?: string;
  onClose: () => void;
  children: ReactNode;
  id?: string;
}

/**
 * Native <dialog> shown modally (as in the prototype). Escape asks the owner
 * to close it; the previously focused element regains focus on unmount.
 */
export function Modal({ labelledBy, label, onClose, children, id }: ModalProps) {
  const ref = useRef<HTMLDialogElement>(null);
  const closeRef = useRef(onClose);
  closeRef.current = onClose;

  useEffect(() => {
    const dialog = ref.current;
    if (dialog === null) return undefined;
    const previous = document.activeElement as HTMLElement | null;
    if (!dialog.open) dialog.showModal();
    return () => {
      if (dialog.open) dialog.close();
      if (previous !== null && previous.isConnected) previous.focus();
    };
  }, []);

  return (
    <dialog
      ref={ref}
      id={id}
      aria-labelledby={labelledBy}
      aria-label={label}
      onCancel={(event) => {
        event.preventDefault();
        closeRef.current();
      }}
    >
      {children}
    </dialog>
  );
}
