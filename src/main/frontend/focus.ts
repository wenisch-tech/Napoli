import { ArrowLeft } from 'lucide';
import { h, icon, replace } from './dom';
import { matchesText } from './filter';
import { kindIcon, kindOf } from './icons';
import { badge, STATE_LABEL } from './states';
import type { Focus, Link, Neighbour, Overview, State } from './types';
import { wayList } from './waychain';

export interface Crumb { id: string; name: string }

export interface FocusHandlers {
  focus(id: string): void;
  explain(from: string, to: string): void;
  /** The pointer rests on a line, at this place on the screen; null when it has left. */
  lineHover(links: Link[] | null, x?: number, y?: number): void;
  /** Goes back the given number of steps; the map is the first. */
  back(steps: number): void;
}

const SVG = 'http://www.w3.org/2000/svg';
const ORDER: State[] = ['BLOCKED', 'UNKNOWN', 'LIMITED', 'ALLOWED'];

export const TYPE_LABEL: Record<Focus['type'], string> = {
  workload: 'Workload',
  namespace: 'Namespace',
  gateway: 'On a way in',
  internet: 'Outside the cluster'
};

/** The way here, starting at the map or layers, with a Back button. */
export function crumbs(trail: Crumb[], back: (steps: number) => void, root = 'Map'): HTMLElement {
  const entries = [{ id: '', name: root }, ...trail];
  return h('nav', { class: 'crumbs', 'aria-label': 'Path' },
    h('button', { type: 'button', class: 'button small', onclick: () => back(1) }, icon(ArrowLeft), 'Back'),
    h('ol', {}, entries.map((crumb, i) => h('li', {},
      i === entries.length - 1
        ? h('span', { 'aria-current': 'page' }, crumb.name)
        : h('button', { type: 'button', class: 'link', onclick: () => back(entries.length - 1 - i) }, crumb.name)))));
}

/** The selected item in the middle, who can reach it on the left, what it can reach on the right. */
export class FocusView {
  private readonly observer = new ResizeObserver(() => this.wire());
  private columns: HTMLElement | null = null;
  private current = '';
  private readonly showBlocked = { in: false, out: false };
  private query = '';

  constructor(readonly element: HTMLElement, private readonly handlers: FocusHandlers) {
    element.addEventListener('scroll', () => this.wire(), { passive: true });
  }

  /** Keeps the neighbours the query names. Naming the open item itself keeps them all. */
  filter(query: string): void {
    this.query = query;
    const columns = this.columns;
    if (!columns) return;
    const all = !query || matchesText(query, columns.querySelector('.subject h1')!.textContent!);
    for (const item of columns.querySelectorAll<HTMLElement>('.neighbour')) {
      item.hidden = !all && !matchesText(query, item.querySelector('.go')!.textContent!);
    }
    this.wire();
  }

  message(text: string, trail: Crumb[], root: string): void {
    this.observer.disconnect();
    this.columns = null;
    this.current = '';
    replace(this.element, crumbs(trail, this.handlers.back, root), h('p', { class: 'muted', role: 'status' }, text));
  }

  show(focus: Focus, overview: Overview | null, trail: Crumb[], root: string): void {
    if (focus.id !== this.current) {
      this.showBlocked.in = this.showBlocked.out = false;
      this.element.scrollTop = 0;
    }
    this.current = focus.id;
    this.observer.disconnect();
    const subject = h('div', { class: 'subject' },
      focus.type === 'workload' && kindIcon(kindOf(focus.id)),
      h('h1', {}, focus.name),
      h('p', { class: 'muted' }, TYPE_LABEL[focus.type],
        focus.type === 'workload' ? ` in ${focus.namespace}` : ''));
    this.columns = h('div', { class: 'columns' },
      this.column(focus, 'in'), subject, this.column(focus, 'out'));
    replace(this.element, crumbs(trail, this.handlers.back, root), this.columns,
      wayList(focus.ways, overview, this.handlers.focus) || '');
    this.observer.observe(this.columns);
    this.filter(this.query);
  }

  private column(focus: Focus, side: 'in' | 'out'): HTMLElement {
    const all = side === 'in' ? focus.inbound : focus.outbound;
    const open = all.filter(n => n.state !== 'BLOCKED');
    const blocked = all.filter(n => n.state === 'BLOCKED');
    const item = (n: Neighbour) => this.item(focus, n, side);
    const none = side === 'in'
      ? 'Nothing Napoli can see may reach this.'
      : 'This may not reach anything Napoli can see.';
    const title = side === 'in' ? 'Can reach it' : 'It can reach';
    const hidden = h('ul', { hidden: !this.showBlocked[side] }, this.showBlocked[side] && blocked.map(item));
    const toggle = h('button', {
      type: 'button', class: 'button small more-blocked', 'aria-expanded': String(this.showBlocked[side]),
      onclick: () => {
        this.showBlocked[side] = !this.showBlocked[side];
        hidden.hidden = !this.showBlocked[side];
        replace(hidden, this.showBlocked[side] && blocked.map(item));
        toggle.setAttribute('aria-expanded', String(this.showBlocked[side]));
        toggle.textContent = `${this.showBlocked[side] ? 'Hide' : 'Show'} ${blocked.length} blocked`;
        this.filter(this.query);
      }
    }, `${this.showBlocked[side] ? 'Hide' : 'Show'} ${blocked.length} blocked`);
    return h('section', { class: 'column', 'data-side': side, 'aria-label': title },
      h('h2', {}, title),
      open.length ? h('ul', {}, open.map(item)) : h('p', { class: 'muted' }, none),
      blocked.length > 0 && toggle,
      blocked.length > 0 && hidden);
  }

  private item(focus: Focus, n: Neighbour, side: 'in' | 'out'): HTMLElement {
    const from = side === 'in' ? n.id : focus.id;
    const to = side === 'in' ? focus.id : n.id;
    const detail = [
      n.type === 'workload' ? n.namespace : TYPE_LABEL[n.type].toLowerCase(),
      n.ports
    ].filter(Boolean).join(', ');
    return h('li', {
      class: n.state === 'BLOCKED' ? 'neighbour blocked-item' : 'neighbour',
      'data-state': n.state, 'data-id': n.id, 'data-ports': n.ports
    },
      h('button', { type: 'button', class: 'go', onclick: () => this.handlers.focus(n.id) },
        h('span', { class: 'name' }, n.type === 'workload' && kindIcon(kindOf(n.id)), n.name),
        h('span', { class: 'detail' }, detail),
        badge(n.state),
        n.visible && h('span', { class: 'detail' }, `Readable policies alone say ${STATE_LABEL[n.visible].toLowerCase()}`)),
      h('button', {
        type: 'button', class: 'why', 'aria-label': `Why is ${n.name} ${STATE_LABEL[n.state].toLowerCase()}?`,
        onclick: () => this.handlers.explain(from, to)
      }, 'Why?'));
  }

  /** Draws a right-angled line from each neighbour to the subject, styled by state. */
  private wire(): void {
    const columns = this.columns;
    if (!columns) return;
    columns.querySelector(':scope > .wires')?.remove();
    const svg = document.createElementNS(SVG, 'svg');
    svg.setAttribute('class', 'wires');
    svg.setAttribute('aria-hidden', 'true');
    const origin = columns.getBoundingClientRect();
    const subject = columns.querySelector('.subject')!.getBoundingClientRect();
    const paths: { state: State; element: SVGElement }[] = [];

    for (const side of ['in', 'out'] as const) {
      const items = [...columns.querySelectorAll<HTMLElement>(`[data-side="${side}"] .neighbour:not([hidden])`)];
      items.forEach((item, i) => {
        const state = item.dataset.state as State;
        const box = item.getBoundingClientRect();
        const x1 = (side === 'in' ? box.right : box.left) - origin.left;
        const x2 = (side === 'in' ? subject.left : subject.right) - origin.left;
        const y1 = box.top + box.height / 2 - origin.top;
        const y2 = subject.top - origin.top + ((i + 1) * subject.height) / (items.length + 1);
        const direction = side === 'in' ? 1 : -1;
        const mid = x1 + direction * (14 + (i % 8) * 6);

        const group = document.createElementNS(SVG, 'g');
        group.setAttribute('class', `state-${state.toLowerCase()}`);
        const draw = (d: string) => {
          const path = document.createElementNS(SVG, 'path');
          path.setAttribute('d', d);
          group.append(path);
          return path;
        };
        // Traffic runs towards the subject on the left and away from it on the right.
        const sent = side === 'in' ? `M${x1} ${y1}H${mid}V${y2}H${x2}` : `M${x2} ${y2}H${mid}V${y1}H${x1}`;
        const tipX = side === 'in' ? x2 - 2 : x1 - 2;
        const tipY = side === 'in' ? y2 : y1;
        draw(sent);
        if (state === 'BLOCKED') {
          // Stopped at the wall with a bar.
          draw(`M${tipX - 4} ${tipY - 8}v16`).setAttribute('style', 'stroke-width:4;stroke-dasharray:none');
        } else {
          draw(`M${tipX - 8} ${tipY - 5}L${tipX} ${tipY}L${tipX - 8} ${tipY + 5}`).setAttribute('style', 'stroke-dasharray:none');
          draw(sent).setAttribute('class', 'flow');
        }
        const link: Link = side === 'in'
          ? { from: item.dataset.id!, to: this.current, state, ports: item.dataset.ports! }
          : { from: this.current, to: item.dataset.id!, state, ports: item.dataset.ports! };
        const hit = draw(sent);
        hit.setAttribute('class', 'hit');
        hit.addEventListener('pointermove', event => this.handlers.lineHover([link], event.clientX, event.clientY));
        hit.addEventListener('pointerleave', () => this.handlers.lineHover(null));
        hit.addEventListener('click', () => this.handlers.explain(link.from, link.to));
        paths.push({ state, element: group });
      });
    }
    paths.sort((a, b) => ORDER.indexOf(a.state) - ORDER.indexOf(b.state));
    svg.append(...paths.map(p => p.element));
    columns.prepend(svg);
  }
}
