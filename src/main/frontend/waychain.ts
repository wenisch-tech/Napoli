/** The ways in from outside, each written as the objects it passes through. */
import { Cloud } from 'lucide';
import { h, icon } from './dom';
import { kindIcon, kindOf } from './icons';
import { badge } from './states';
import type { Overview, State, Way } from './types';
import { isClosed, LEVEL_ICON, LEVEL_NAME } from './ways';

/** More ways than this are counted, not listed. */
const LISTED = 12;

/** Whether the outside can reach something, saying so when it cannot be told. */
export const fromInternet = (state: State | null): Node | string =>
  state === null ? 'Not exposed' : state === 'UNKNOWN' ? badge(state, 'Cannot tell') : badge(state);

function step(id: string, overview: Overview | null, open: (id: string) => void): HTMLElement {
  if (id === 'internet') return h('li', {}, icon(Cloud), 'Outside');
  const node = overview?.gateways.find(g => g.id === id);
  const name = node?.name ?? (id.startsWith('ns:') ? id.slice(3) : id.slice(id.lastIndexOf('/') + 1));
  const kind = node ? node.level === 'SERVICE' || node.level === 'ROUTE' ? node.kind : LEVEL_NAME[node.level]
    : id.startsWith('ns:') ? 'Namespace' : kindOf(id);
  const symbol = node ? (node.level === 'SERVICE' ? kindIcon('Service', false) : icon(LEVEL_ICON[node.level]))
    : kindIcon(kind, false);
  return h('li', { class: isClosed(node) ? 'closed' : undefined, title: `${kind} ${name}` }, symbol,
    h('button', { type: 'button', class: 'link', onclick: () => open(id) }, name),
    h('span', { class: 'muted' }, kind));
}

/** @returns false when there is no way to show */
export function wayList(ways: Way[], overview: Overview | null, open: (id: string) => void): HTMLElement | false {
  if (!ways.length) return false;
  return h('section', { class: 'way-list' },
    h('h3', {}, ways.length === 1 ? 'Way in' : `Ways in (${ways.length})`),
    ways.slice(0, LISTED).map(way => h('div', { class: 'way-item' },
      way.nodes[0] === 'internet' ? badge(way.state) : h('span', { class: 'muted' }, 'No way in from outside leads this way.'),
      h('ol', { class: 'way-chain' }, way.nodes.map(id => step(id, overview, open))))),
    ways.length > LISTED && h('p', { class: 'muted' }, `and ${ways.length - LISTED} more`));
}
