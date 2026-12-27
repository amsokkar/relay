import type { Perspective } from '@/lib/perspective';

export function Logo() {
  return (
    <svg viewBox="0 0 40 40" width="36" height="36" aria-hidden="true">
      <path fill="var(--accent)" d="M2 22 15 3h15L17 22z" />
      <path fill="currentColor" d="M10 37 23 18h15L25 37z" />
    </svg>
  );
}

interface HeaderProps {
  perspective: Perspective;
  onSwitch: (next: Perspective) => void;
  onGuide: () => void;
  /** Provided only for David when the API offers demo controls. */
  onScenarios?: () => void;
}

/** Evergreen header: logo, company, DEMO tag, role switcher, Demo guide. */
export function Header({ perspective, onSwitch, onGuide, onScenarios }: HeaderProps) {
  return (
    <header>
      <div className="flex">
        <div className="brand">
          <Logo />
          Relay
        </div>
        <span className="company">Pacific Coast Construction</span>
        <span className="demo cap">Demo</span>
      </div>
      <div className="flex">
        <div className="role" role="group" aria-label="View as">
          <button
            type="button"
            aria-pressed={perspective === 'PREPARER'}
            onClick={() => onSwitch('PREPARER')}
          >
            Sarah<span> · Preparer</span>
          </button>
          <button
            type="button"
            aria-pressed={perspective === 'APPROVER'}
            onClick={() => onSwitch('APPROVER')}
          >
            David<span> · Approver</span>
          </button>
        </div>
        <button type="button" onClick={onGuide}>
          Demo guide
        </button>
        {onScenarios !== undefined && (
          <button type="button" className="sim" onClick={onScenarios}>
            Demo scenarios
          </button>
        )}
      </div>
    </header>
  );
}
