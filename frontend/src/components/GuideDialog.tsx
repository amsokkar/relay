import { guideContent } from '@/lib/guide';
import type { Perspective } from '@/lib/perspective';
import type { ApproverSummary } from '@/lib/types';
import { Modal } from './Modal';

interface GuideDialogProps {
  perspective: Perspective;
  /** David's API figures for the starting scenario. */
  summary?: ApproverSummary;
  demoControls?: boolean;
  onClose: () => void;
  onStart: (perspective: Perspective) => void;
}

/** First-visit introduction and reopenable Demo guide (prototype intro styling). */
export function GuideDialog({ perspective, summary, demoControls, onClose, onStart }: GuideDialogProps) {
  const content = guideContent(perspective, summary, demoControls);
  return (
    <Modal labelledBy="title" onClose={onClose}>
      <div className="wrap">
        <h2 id="title" className="sr-only">
          Welcome to Relay
        </h2>
        <div className="intro">
          <div className="between">
            <span className="cap">Relay &nbsp; / &nbsp; Interactive demo</span>
            <button type="button" aria-label="Close" onClick={onClose}>
              ×
            </button>
          </div>
          <h2>{content.heading}</h2>
        </div>
        <p>{content.lead}</p>
        {content.roleNote !== null && (
          <div className="guide">
            <b>{content.roleNote.title}</b>
            <p>{content.roleNote.body}</p>
          </div>
        )}
        {content.scenario !== null && (
          <div className="guide">
            <b>{content.scenario.title}</b>
            <p>{content.scenario.body}</p>
            {content.scenario.hint !== null && <small>{content.scenario.hint}</small>}
          </div>
        )}
        {content.personas.map((persona) => (
          <div className="person" key={persona.name}>
            <span className={`avatar ${persona.avatar}`}>{persona.initials}</span>
            <div>
              <b>{persona.name}</b>
              <small>{persona.summary}</small>
            </div>
          </div>
        ))}
        <small>{content.footer}</small>
        <div className="buttons">
          <button type="button" onClick={() => onStart('PREPARER')}>
            Start as Sarah
          </button>
          <button type="button" className="primary" onClick={() => onStart('APPROVER')}>
            Explore as David
          </button>
        </div>
      </div>
    </Modal>
  );
}
