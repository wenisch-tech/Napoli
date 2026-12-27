/** Two texts as one, line by line: what stays, what goes and what comes. */
import { h } from '../dom';

type Line = [' ' | '-' | '+', string];

/** The longest common subsequence decides what stayed. Policies are a few hundred lines at most. */
export function lineDiff(before: string, after: string): Line[] {
  const a = before.replace(/\n$/, '').split('\n');
  const b = after.replace(/\n$/, '').split('\n');
  const common = Array.from({ length: a.length + 1 }, () => new Uint16Array(b.length + 1));
  for (let i = a.length - 1; i >= 0; i--) {
    for (let j = b.length - 1; j >= 0; j--) {
      common[i]![j] = a[i] === b[j] ? common[i + 1]![j + 1]! + 1 : Math.max(common[i + 1]![j]!, common[i]![j + 1]!);
    }
  }
  const lines: Line[] = [];
  let i = 0;
  let j = 0;
  while (i < a.length || j < b.length) {
    if (i < a.length && j < b.length && a[i] === b[j]) {
      lines.push([' ', a[i]!]);
      i++;
      j++;
    } else if (j >= b.length || (i < a.length && common[i + 1]![j]! >= common[i]![j + 1]!)) {
      lines.push(['-', a[i++]!]);
    } else {
      lines.push(['+', b[j++]!]);
    }
  }
  return lines;
}

/** Added and removed lines are told apart by their sign and weight, not by the state colours. */
export function diffView(before: string, after: string): HTMLElement {
  const word = { ' ': '', '-': 'Removed: ', '+': 'Added: ' };
  return h('pre', { class: 'yaml diff', tabindex: '0' }, h('code', {}, lineDiff(before, after).map(([sign, text]) =>
    h('span', { class: sign === '+' ? 'added' : sign === '-' ? 'removed' : undefined },
      h('span', { 'aria-hidden': 'true' }, `${sign} `), sign !== ' ' && h('span', { class: 'sr-only' }, word[sign]), text, '\n'))));
}
