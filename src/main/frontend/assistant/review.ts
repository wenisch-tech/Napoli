/**
 * Looking at a proposal before answering it: what would be written, what that would change, and the
 * choice. Only the button here applies anything.
 */
import { X } from 'lucide';
import { api, ApiError } from '../api';
import { h, icon, replace } from '../dom';
import { effectView } from '../editor/effect';
import { kindIcon } from '../icons';
import type { AssistantState, Overview, Proposal } from '../types';
import { highlightYaml } from '../yaml';
import { diffView } from './diff';

export interface ReviewHandlers {
  overview(): Overview | null;
  cluster(): string;
  /** Something in the cluster was changed. */
  applied(message: string): void;
  fail(error: unknown): void;
  /** Opens the proposed text in the policy editor. */
  openInEditor(proposal: Proposal): void;
  /** The proposal was answered or has changed. */
  settled(): void;
}

export const target = (p: Proposal) => p.namespace ? `${p.namespace}/${p.name}` : p.name;

export function review(proposal: Proposal, handlers: ReviewHandlers, problem = ''): void {
  const dialog = h('dialog', { class: 'editor review', 'aria-labelledby': 'review-title' });
  const shut = () => {
    dialog.close();
    dialog.remove();
  };
  dialog.addEventListener('cancel', event => {
    event.preventDefault();
    shut();
  });

  const note = h('p', { class: 'error', role: 'alert' }, problem);
  const accept = h('button', { type: 'button', class: 'button primary' }, 'Accept and apply');
  const deny = h('button', { type: 'button', class: 'button' }, 'Deny');
  const cancel = h('button', { type: 'button', class: 'button', onclick: shut }, 'Cancel');
  const open = h('button', {
    type: 'button', class: 'button', onclick: () => {
      shut();
      handlers.openInEditor(proposal);
    }
  }, 'Open in editor');

  const answer = async (request: () => Promise<unknown>, done: () => void) => {
    accept.disabled = deny.disabled = true;
    note.textContent = '';
    try {
      await request();
      shut();
      done();
    } catch (error) {
      handlers.fail(error);
      // The proposal may have been worked out again, or be past answering: show how it stands now.
      const state = await api<AssistantState>('/api/assistant').catch(() => null);
      const now = state?.entries.find(e => e.proposal?.id === proposal.id)?.proposal;
      handlers.settled();
      if (error instanceof ApiError && now?.status === 'PENDING' && now.revision !== proposal.revision) {
        shut();
        review(now, handlers, error.message);
        return;
      }
      note.textContent = (error as Error).message;
      accept.disabled = deny.disabled = now?.status !== 'PENDING';
    }
  };
  const base = `/api/assistant/proposals/${encodeURIComponent(proposal.id)}`;
  accept.addEventListener('click', () => void answer(
    () => api(`${base}/accept`, { method: 'POST', body: { revision: proposal.revision } }),
    () => {
      handlers.settled();
      handlers.applied(`${proposal.create ? 'Created' : 'Changed'} ${target(proposal)}.`);
    }));
  deny.addEventListener('click', () => void answer(() => api(`${base}/deny`, { method: 'POST' }), handlers.settled));

  const verb = proposal.create ? 'Create' : 'Change';
  replace(dialog,
    h('header', { class: 'editor-head' },
      h('h2', { id: 'review-title' }, kindIcon('NetworkPolicy', false), `${verb} ${proposal.label} ${target(proposal)}?`),
      h('button', { type: 'button', class: 'icon-button', 'aria-label': 'Close without answering', title: 'Close', onclick: shut }, icon(X))),
    h('div', { class: 'review-body' },
      h('section', { class: 'review-effect', 'aria-label': 'What this change does' },
        proposal.summary && h('p', { class: 'said' }, h('span', { class: 'muted' }, 'The assistant’s reason: '), proposal.summary),
        proposal.managedBy.length > 0 && h('p', { class: 'notice' },
          `Managed by ${proposal.managedBy.join(' and ')}. A change made here may be undone.`),
        h('h3', {}, 'What this would change'),
        effectView(proposal.effect, handlers.overview()),
        h('p', { class: 'muted' }, `Accepting takes effect in the cluster ${handlers.cluster()} at once.`)),
      h('section', { class: 'review-text', 'aria-label': 'What would be written' },
        h('h3', {}, proposal.create ? 'The new policy' : 'The change to the policy'),
        proposal.before === null ? highlightYaml(proposal.yaml) : diffView(proposal.before, proposal.yaml))),
    note,
    h('footer', { class: 'editor-foot' }, open, cancel, deny, accept));
  document.body.append(dialog);
  dialog.showModal();
  // Enter must not apply a change by accident.
  cancel.focus();
}
