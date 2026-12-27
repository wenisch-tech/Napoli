import { Ban, CircleCheck, CircleDashed, CircleHelp } from 'lucide';
import { h, icon } from './dom';
import type { State } from './types';

export const STATE_LABEL: Record<State, string> = {
  ALLOWED: 'Allowed',
  LIMITED: 'Limited',
  BLOCKED: 'Blocked',
  UNKNOWN: 'Unknown'
};

const STATE_ICON = { ALLOWED: CircleCheck, LIMITED: CircleDashed, BLOCKED: Ban, UNKNOWN: CircleHelp };

/** A state shown with its own shape and word, never colour alone. */
export function badge(state: State, text: string = STATE_LABEL[state]): HTMLElement {
  return h('span', { class: `badge state-${state.toLowerCase()}` }, icon(STATE_ICON[state]), text);
}

export function mark(state: State, label: string): HTMLElement {
  return h('span', { class: `mark state-${state.toLowerCase()}`, title: label }, icon(STATE_ICON[state], label));
}
