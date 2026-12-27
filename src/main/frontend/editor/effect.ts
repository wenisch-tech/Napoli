/** What a change would do, in words, and the question asked before it is made. */
import { h, replace } from '../dom';
import { badge, STATE_LABEL } from '../states';
import type { Overview, PolicyEffect, Rule, State } from '../types';

const SHOWN = 30;
const WORD = { OPENS: 'Opens', CLOSES: 'Closes', CHANGES: 'Changes' };

function end(id: string, overview: Overview | null): string {
  if (id === 'internet') return 'internet';
  if (id.startsWith('ns:')) return `namespace ${id.slice(3)}`;
  if (id.startsWith('w:')) {
    const [namespace, , name] = id.slice(2).split('/');
    return `${namespace}/${name}`;
  }
  return overview?.gateways.find(g => g.id === id)?.name ?? id;
}

function verdict(state: State, ports: string): string {
  if (state === 'BLOCKED') return 'blocked';
  // Every port, but not for every pod on the way.
  if (state === 'LIMITED' && ports === 'all ports') return 'open for some pods only';
  return `${STATE_LABEL[state].toLowerCase()}${ports ? ` (${ports})` : ''}`;
}

export function summary(effect: PolicyEffect): string {
  if (effect.total === 0) return 'No connection between what runs now would change.';
  const count = (kind: string) => effect.changes.filter(c => c.effect === kind).length;
  const parts = (['CLOSES', 'OPENS', 'CHANGES'] as const).filter(k => count(k) > 0)
    .map(k => `${WORD[k].toLowerCase()} ${count(k)}`);
  const sentence = parts.join(', ').replace(/, ([^,]*)$/, ' and $1');
  return `${sentence.charAt(0).toUpperCase()}${sentence.slice(1)} ${effect.total === 1 ? 'connection' : 'connections'}`
    + (effect.total > effect.changes.length ? ` (${effect.total} in all).` : '.');
}

/** @param fix adds the rule a warning suggests; absent where the form cannot be used */
export function effectView(effect: PolicyEffect, overview: Overview | null, fix?: (rule: Rule) => void): HTMLElement[] {
  return [
    h('p', {}, h('strong', {}, summary(effect))),
    ...effect.warnings.map(w => h('div', { class: 'notice warning' }, h('span', {}, w.text),
      w.fix && fix && h('button', { type: 'button', class: 'button small', onclick: () => fix(w.fix!) }, 'Add that rule'))),
    h('ul', { class: 'plain changes' }, effect.changes.slice(0, SHOWN).map(c => h('li', {},
      badge(c.after, WORD[c.effect]),
      h('span', {}, `${end(c.from, overview)} to ${end(c.to, overview)}`),
      h('span', { class: 'muted' }, `${verdict(c.before, c.beforePorts)}, then ${verdict(c.after, c.afterPorts)}`)))),
    ...(effect.changes.length > SHOWN ? [h('p', { class: 'muted' }, `And ${effect.total - SHOWN} more.`)] : [])
  ];
}

/** A question on top of whatever is open. Resolves to false when dismissed. */
export function confirmAction(title: string, action: string, ...content: (Node | string | false)[]): Promise<boolean> {
  return new Promise(resolve => {
    const dialog = h('dialog', { class: 'question', 'aria-label': title });
    const done = (answer: boolean) => {
      dialog.close();
      dialog.remove();
      resolve(answer);
    };
    dialog.addEventListener('cancel', event => {
      event.preventDefault();
      done(false);
    });
    const cancel = h('button', { type: 'button', class: 'button', onclick: () => done(false) }, 'Cancel');
    replace(dialog, h('h2', {}, title), h('div', { class: 'question-body' }, content),
      h('div', { class: 'actions' }, cancel, h('button', { type: 'button', class: 'button primary', onclick: () => done(true) }, action)));
    document.body.append(dialog);
    dialog.showModal();
    // Enter must not apply a change by accident.
    cancel.focus();
  });
}
