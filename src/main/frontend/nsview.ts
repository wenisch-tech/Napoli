import { DoorOpen, Cloud, Layers } from 'lucide';
import { h, icon, replace } from './dom';
import { matchesKind, matchesText } from './filter';
import { kindIcon } from './icons';
import { type Crumb, crumbs } from './focus';
import { control } from './map/curve';
import type { Box } from './map/plan';
import { badge, STATE_LABEL } from './states';
import type { Focus, Link, NamespaceDetail, Neighbour, Overview, State, Workload } from './types';
import { wayList } from './waychain';

export interface NamespaceHandlers {
  focus(id: string): void;
  explain(from: string, to: string): void;
  /** The pointer rests on a line, at this place on the screen; null when it has left. */
  lineHover(links: Link[] | null, x?: number, y?: number): void;
  back(steps: number): void;
}

/** Something outside the namespace, or several namespaces that behave exactly alike. */
interface Outside {
  key: string;
  ids: string[];
  name: string;
  kind: 'gateway' | 'internet' | 'namespace' | 'group';
  links: Link[];
}

interface Words { names: string[]; kind: string }

interface Wire { from: string; to: string; state: State; ports: string; explain: [string, string] }

/** A drawn line, and everything whose pointing at should bring it out. */
interface Drawn extends Wire { ends: string[] }

const SVG = 'http://www.w3.org/2000/svg';
/** Stands for the namespace as a whole at one end of a line. */
const ROOM = 'room';
/** With more boxes than this on one side, lines stop at the wall instead of crossing the room. */
const BUSY = 6;
/** This many namespaces that behave alike are drawn as one. */
const GROUP = 4;
const ORDER: State[] = ['BLOCKED', 'UNKNOWN', 'LIMITED', 'ALLOWED'];

function combine(states: State[]): State {
  const distinct = new Set(states);
  if (distinct.size === 1) return states[0]!;
  return distinct.has('ALLOWED') || distinct.has('LIMITED') ? 'LIMITED' : 'UNKNOWN';
}

/** Drawn as a room: its workloads inside, whatever reaches them on the left, what they reach on the right. */
export class NamespaceView {
  private readonly observer = new ResizeObserver(() => this.wire());
  private flow: HTMLElement | null = null;
  /** Every connection, as listed in the table. */
  private rows: Wire[] = [];
  private wires: Drawn[] = [];
  private active: string | null = null;
  /** Workload ids, set when all of them reach each other and no lines are drawn between them. */
  private meshed: string[] = [];
  private pending = 0;
  private query = '';
  private name = '';
  /** The names of the objects on ways in. */
  private nodes = new Map<string, string>();
  /** What each box can be found by. */
  private words = new Map<string, Words>();

  constructor(private readonly element: HTMLElement, private readonly handlers: NamespaceHandlers) {
    // The workloads stay in view while a long list scrolls past, so their lines move with them.
    element.addEventListener('scroll', () => {
      if (!this.flow?.classList.contains('busy') || this.pending) return;
      this.pending = requestAnimationFrame(() => {
        this.pending = 0;
        this.wire();
      });
    }, { passive: true });
  }

  close(): void {
    this.observer.disconnect();
    this.flow = null;
    this.active = null;
  }

  show(focus: Focus, detail: NamespaceDetail, overview: Overview, trail: Crumb[], root: string): void {
    this.close();
    const summary = overview.namespaces.find(n => n.name === detail.name);
    const workloads = detail.workloads;
    const names = new Map(workloads.map(w => [w.id, w.name]));
    this.name = detail.name;
    this.nodes = new Map(overview.gateways.map(g => [g.id, g.name]));
    const inward = this.outside('in', detail.external.filter(l => names.has(l.to)), l => l.from, l => l.to);
    const outward = this.outside('out', detail.external.filter(l => names.has(l.from)), l => l.to, l => l.from);

    const n = workloads.length;
    const everything = n > 1 && detail.links.length === n * (n - 1) && detail.links.every(l => l.state === 'ALLOWED');
    const inner = everything ? [] : detail.links;

    const wire = (from: string, to: string, l: Link): Wire => ({ from, to, state: l.state, ports: l.ports, explain: [l.from, l.to] });
    const between = inner.map(l => wire(l.from, l.to, l));
    this.rows = [
      ...inward.flatMap(o => o.links.map(l => wire(o.key, l.to, l))),
      ...between,
      ...outward.flatMap(o => o.links.map(l => wire(l.from, o.key, l)))
    ];
    this.words = new Map([
      ...workloads.map((w): [string, Words] => [w.id, { names: [w.name, ...w.pods.map(p => p.name)], kind: w.kind }]),
      ...[...inward, ...outward].map((o): [string, Words] => [o.key, { names: [o.name, ...o.ids.map(id => id.replace(/^ns:/, ''))], kind: '' }])
    ]);
    const busy = inward.length > BUSY || outward.length > BUSY;
    this.meshed = everything ? workloads.map(w => w.id) : [];
    const drawn = (w: Wire, ends = [w.from, w.to]): Drawn => ({ ...w, ends });
    // One line to the wall stands for a box's connections when there are many boxes, or when every
    // workload is treated the same.
    const toWall = (o: Outside, own: (l: Link) => string, into: boolean): Drawn[] => {
      const states = o.links.map(l => l.state);
      const whole = busy || (n > 1 && new Set(o.links.map(own)).size === n && new Set(states).size === 1);
      if (!whole) return o.links.map(l => drawn(into ? wire(o.key, l.to, l) : wire(l.from, o.key, l)));
      const line = into ? wire(o.key, ROOM, o.links[0]!) : wire(ROOM, o.key, o.links[0]!);
      return [drawn({ ...line, state: combine(states) }, [o.key, ...o.links.map(own)])];
    };
    this.wires = [
      ...inward.flatMap(o => toWall(o, l => l.to, true)),
      ...between.map(w => drawn(w)),
      ...outward.flatMap(o => toWall(o, l => l.from, false))
    ];

    const room = h('section', { class: `ns-room walls-${summary?.ingress ?? 'NONE'}`, 'aria-label': `Workloads in ${detail.name}` },
      h('div', { class: 'ns-inside' },
        n === 0
          ? h('p', { class: 'muted' }, 'No running pods.')
          : this.layers(detail, inward).map(row => h('div', { class: 'ns-row' }, row.map(w => this.card(w, detail)))),
        everything && h('p', { class: 'ns-note' }, 'Every workload here can reach every other one.'),
        n > 1 && detail.links.length === 0 && h('p', { class: 'ns-note' }, 'The workloads here cannot reach each other.')));

    this.flow = h('div', { class: busy ? 'ns-flow busy' : 'ns-flow' },
      this.side('Comes in from', inward, names, 'Nothing can reach these workloads from outside the namespace.',
        focus.inbound, id => [id, focus.id], n),
      room,
      this.side('Goes out to', outward, names, 'These workloads can reach nothing outside the namespace.',
        focus.outbound, id => [focus.id, id], n));

    this.element.scrollTop = 0;
    replace(this.element,
      crumbs(trail, this.handlers.back, root),
      h('header', { class: 'ns-head' }, h('h1', {}, detail.name), h('p', {}, this.sentence(detail, overview)),
        busy && h('p', {}, 'Lines stop at the wall here. Point at a box or a workload to see which belong together.')),
      this.flow,
      wayList(focus.ways, overview, this.handlers.focus) || '',
      this.table([...inward, ...outward], names, everything));
    this.observer.observe(this.flow);
    this.filter(this.query);
  }

  /**
   * Keeps the boxes the query names and whatever they connect to. Naming the namespace itself keeps
   * everything.
   */
  filter(query: string): void {
    this.query = query;
    const flow = this.flow;
    if (!flow) return;
    const all = !query || matchesText(query, this.name);
    const named = new Set([...this.words].filter(([, w]) => all || matchesText(query, ...w.names) || matchesKind(query, w.kind)).map(([key]) => key));
    const kept = new Set(named);
    for (const row of this.rows) {
      if (named.has(row.from)) kept.add(row.to);
      if (named.has(row.to)) kept.add(row.from);
    }
    for (const node of flow.querySelectorAll<HTMLElement>('[data-node]')) {
      node.hidden = !kept.has(node.dataset.node!);
    }
    this.element.querySelectorAll<HTMLElement>('.ns-table tbody tr').forEach((tr, i) => {
      const row = this.rows[i]!;
      tr.hidden = !named.has(row.from) && !named.has(row.to);
    });
    this.wire();
  }

  /** The state of the namespace in plain words. */
  private sentence(detail: NamespaceDetail, overview: Overview): string {
    const n = overview.namespaces.find(x => x.name === detail.name);
    if (!n) return '';
    const walls = n.ingress === 'ALL' && n.egress === 'ALL' ? 'Walled in both directions.'
      : n.ingress === 'NONE' && n.egress === 'NONE' ? 'No policy restricts anything here.'
      : n.ingress === 'ALL' ? 'Policy restricts who can reach every workload.'
      : n.egress === 'ALL' ? 'Policy restricts where every workload can connect.'
      : 'Policy restricts some workloads and not others.';
    // Where the ways in start to fan out: the gateways, or the entrances of what needs none.
    const gateways = [...new Set(detail.external.filter(l => l.from.startsWith('gw:')).map(l => this.nodes.get(l.from) ?? l.from))];
    const inward = n.internetIn === null ? 'Nothing outside the cluster has a way in.'
      : n.internetIn === 'BLOCKED' ? 'A way in leads here, but policy blocks it.'
      : n.internetIn === 'UNKNOWN' ? 'Napoli cannot tell whether the outside can reach it.'
      : `Reachable from outside through ${gateways.join(', ')}.`;
    const outward = n.pods === 0 ? ''
      : n.internetOut === 'ALLOWED' ? 'It can reach outside.'
      // The namespace's verdict is also "limited" when its workloads differ, so look at each of them.
      : n.internetOut === 'LIMITED' ? (detail.workloads.every(w => w.internetOut === 'LIMITED') ? 'It can reach only parts of the outside.'
        : detail.workloads.some(w => w.internetOut === 'ALLOWED') ? 'Some of its workloads can reach everything outside, not all of them.'
        : 'Some of its workloads can reach parts of the outside.')
      : n.internetOut === 'BLOCKED' ? 'It cannot reach outside.'
      : 'Napoli cannot tell whether it can reach outside.';
    return `${walls} ${inward} ${outward}`;
  }

  private outside(side: 'in' | 'out', links: Link[], other: (l: Link) => string, own: (l: Link) => string): Outside[] {
    const byId = new Map<string, Link[]>();
    for (const link of links) {
      const id = other(link);
      byId.set(id, [...(byId.get(id) ?? []), link]);
    }
    const alike = new Map<string, string[]>();
    for (const [id, mine] of byId) {
      if (!id.startsWith('ns:')) continue;
      const signature = mine.map(l => `${own(l)} ${l.state} ${l.ports}`).sort().join('|');
      alike.set(signature, [...(alike.get(signature) ?? []), id]);
    }
    const grouped = new Set<string>();
    const result: Outside[] = [];
    for (const ids of alike.values()) {
      if (ids.length < GROUP) continue;
      ids.forEach(id => grouped.add(id));
      result.push({ key: `${side}:group:${ids[0]}`, ids, name: `${ids.length} namespaces`, kind: 'group', links: byId.get(ids[0]!)! });
    }
    for (const [id, mine] of byId) {
      if (grouped.has(id)) continue;
      const kind = id === 'internet' ? 'internet' : id.startsWith('gw:') ? 'gateway' : 'namespace';
      const name = id === 'internet' ? 'Internet' : id.startsWith('ns:') ? id.slice(3) : this.nodes.get(id) ?? id;
      result.push({ key: `${side}:${id}`, ids: [id], name, kind, links: mine });
    }
    const rank = { gateway: 0, internet: 0, namespace: 1, group: 2 };
    return result.sort((a, b) => rank[a.kind] - rank[b.kind] || a.name.localeCompare(b.name));
  }

  /** Rows of the room: what traffic enters first at the top, what it moves on to below. */
  private layers(detail: NamespaceDetail, inward: Outside[]): Workload[][] {
    const doors = new Set(inward.filter(o => o.kind === 'gateway').flatMap(o => o.links.map(l => l.to)));
    const called = new Set(detail.links.map(l => l.to));
    const depth = new Map<string, number>();
    let edge = detail.workloads.map(w => w.id).filter(id => doors.has(id));
    if (!edge.length) edge = detail.workloads.map(w => w.id).filter(id => !called.has(id));
    edge.forEach(id => depth.set(id, 0));
    for (let level = 1; edge.length; level++) {
      edge = detail.links.filter(l => edge.includes(l.from) && !depth.has(l.to)).map(l => l.to);
      edge.forEach(id => depth.set(id, Math.min(level, 3)));
    }
    const rows: Workload[][] = [];
    for (const workload of detail.workloads) {
      (rows[depth.get(workload.id) ?? 0] ??= []).push(workload);
    }
    return rows.filter(Boolean);
  }

  private hoverable(key: string, element: HTMLElement): HTMLElement {
    const on = () => this.emphasise(key);
    const off = () => this.emphasise(null);
    element.dataset.node = key;
    element.addEventListener('pointerenter', on);
    element.addEventListener('pointerleave', off);
    element.addEventListener('focusin', on);
    element.addEventListener('focusout', off);
    return element;
  }

  private card(w: Workload, detail: NamespaceDetail): HTMLElement {
    const ready = w.pods.filter(p => p.ready).length;
    const services = detail.services.filter(s => s.workloads.includes(w.id));
    return this.hoverable(w.id, h('button', { type: 'button', class: 'ns-card', onclick: () => this.handlers.focus(w.id) },
      h('span', { class: 'name' }, kindIcon(w.kind, false), w.name),
      h('span', { class: 'sub' }, `${w.kind}, ${ready} of ${w.pods.length} ${w.pods.length === 1 ? 'pod' : 'pods'} ready`),
      services.slice(0, 3).map(s => h('span', { class: 'svc' }, `${s.name}: ${s.ports.join(', ') || 'no ports'}`)),
      h('span', { class: 'sub' }, w.ingressRestricted ? (w.egressRestricted ? 'Restricted in and out' : 'Restricted incoming')
        : w.egressRestricted ? 'Restricted outgoing' : 'Unrestricted'),
      h('span', { class: 'sub' }, 'To outside ', badge(w.internetOut))));
  }

  private side(title: string, items: Outside[], names: Map<string, string>, none: string, neighbours: Neighbour[],
               ends: (id: string) => [string, string], workloads: number): HTMLElement {
    const incoming = title === 'Comes in from';
    const node = (o: Outside) => {
      const targets = [...new Set(o.links.map(l => names.get(incoming ? l.to : l.from)!))];
      const reach = workloads > 1 && targets.length === workloads ? 'every workload'
        : targets.length > 3 ? `${targets.slice(0, 3).join(', ')} and ${targets.length - 3} more` : targets.join(', ');
      const ports = [...new Set(o.links.map(l => l.ports).filter(Boolean))];
      const symbol = o.kind === 'gateway' ? DoorOpen : o.kind === 'internet' ? Cloud : o.kind === 'group' ? Layers : null;
      const content = [
        h('span', { class: 'name' }, symbol && icon(symbol), o.name),
        h('span', { class: 'sub' }, `${incoming ? 'to' : 'from'} ${reach}`),
        ports.length === 1 && h('span', { class: 'sub' }, ports[0]!),
        badge(combine(o.links.map(l => l.state)))
      ];
      if (o.kind !== 'group') {
        return this.hoverable(o.key, h('button', { type: 'button', class: 'ns-outer', onclick: () => this.handlers.focus(o.ids[0]!) }, content));
      }
      return this.hoverable(o.key, h('div', { class: 'ns-outer group' }, content,
        h('details', {}, h('summary', {}, 'Which ones'), h('ul', {}, o.ids.map(id => h('li', {},
          h('button', { type: 'button', class: 'link', onclick: () => this.handlers.focus(id) }, id.slice(3))))))));
    };

    const blocked = neighbours.filter(x => x.state === 'BLOCKED' && x.type === 'namespace');
    return h('section', { class: 'ns-side', 'aria-label': title },
      h('h2', {}, title),
      items.length ? items.map(node) : h('p', { class: 'muted' }, none),
      blocked.length > 0 && h('details', { class: 'blocked-list' },
        h('summary', {}, `${blocked.length} ${blocked.length === 1 ? 'namespace' : 'namespaces'} blocked`),
        h('ul', {}, blocked.map(x => h('li', {}, x.name, ' ',
          h('button', {
            type: 'button', class: 'link', 'aria-label': `Why is ${x.name} blocked?`,
            onclick: () => this.handlers.explain(...ends(x.id))
          }, 'Why?'))))));
  }

  /** The same connections as text, for reading precisely and for those who cannot see the lines. */
  private table(outside: Outside[], names: Map<string, string>, everything: boolean): HTMLElement {
    const label = (key: string) => names.get(key) ?? outside.find(o => o.key === key)?.name ?? key;
    return h('section', { class: 'ns-table' },
      h('h2', {}, 'Every connection'),
      this.rows.length === 0
        ? h('p', { class: 'muted' }, everything ? 'Only between the workloads themselves.' : 'None are permitted.')
        : h('table', {},
            h('thead', {}, h('tr', {}, ['From', 'To', 'Verdict', 'Ports', ''].map(t => h('th', { scope: 'col' }, t)))),
            h('tbody', {}, this.rows.map(w => h('tr', {},
              h('td', {}, label(w.from)),
              h('td', {}, label(w.to)),
              h('td', {}, badge(w.state)),
              h('td', {}, w.ports),
              h('td', {}, h('button', {
                type: 'button', class: 'link', 'aria-label': `Why is ${label(w.from)} to ${label(w.to)} ${STATE_LABEL[w.state].toLowerCase()}?`,
                onclick: () => this.handlers.explain(...w.explain)
              }, 'Why?')))))));
  }

  /** Brings out the lines of one box and quietens the rest. */
  private emphasise(key: string | null): void {
    this.active = key;
    const flow = this.flow;
    if (!flow) return;
    const near = new Set<string>(key ? [key] : []);
    for (const row of this.rows) {
      if (row.from === key) near.add(row.to);
      if (row.to === key) near.add(row.from);
    }
    if (key && this.meshed.includes(key)) this.meshed.forEach(id => near.add(id));
    flow.classList.toggle('tracing', !!key);
    for (const node of flow.querySelectorAll<HTMLElement>('[data-node]')) {
      node.classList.toggle('dim', !!key && !near.has(node.dataset.node!));
    }
    for (const line of flow.querySelectorAll<SVGGElement>('.wires g')) {
      line.classList.toggle('on', !!key && line.dataset.ends!.split(' ').includes(key));
    }
  }

  private wire(): void {
    const flow = this.flow;
    if (!flow) return;
    flow.querySelector(':scope > .wires')?.remove();
    const origin = flow.getBoundingClientRect();
    const boxes = new Map<string, Box>();
    for (const node of flow.querySelectorAll<HTMLElement>('[data-node]:not([hidden])')) {
      const r = node.getBoundingClientRect();
      boxes.set(node.dataset.node!, { x: r.left - origin.left, y: r.top - origin.top, w: r.width, h: r.height });
    }
    const wall = flow.querySelector('.ns-room')!.getBoundingClientRect();
    const svg = document.createElementNS(SVG, 'svg');
    svg.setAttribute('class', 'wires');
    svg.setAttribute('aria-hidden', 'true');
    const pairs = new Set(this.wires.map(w => `${w.from} ${w.to}`));
    for (const w of [...this.wires].sort((a, b) => ORDER.indexOf(a.state) - ORDER.indexOf(b.state))) {
      // The wall is met level with the card at the other end.
      const level = (other: Box | undefined) => other && { x: wall.left - origin.left, y: other.y, w: wall.width, h: other.h };
      const from = w.from === ROOM ? level(boxes.get(w.to)) : boxes.get(w.from);
      const to = w.to === ROOM ? level(boxes.get(w.from)) : boxes.get(w.to);
      if (!from || !to) continue;
      const [a, b, c, d] = control(from, to);
      // The two directions between a pair run side by side rather than on top of each other.
      const shift = pairs.has(`${w.to} ${w.from}`) ? (w.from < w.to ? 8 : -8) : 0;
      const vertical = a[0] === b[0];
      const at = (p: [number, number]) => (vertical ? `${p[0] + shift} ${p[1]}` : `${p[0]} ${p[1] + shift}`);
      const path = `M${at(a)}C${at(b)} ${at(c)} ${at(d)}`;
      const group = document.createElementNS(SVG, 'g');
      group.setAttribute('class', `state-${w.state.toLowerCase()}`);
      group.dataset.ends = w.ends.join(' ');
      const add = (cls: string, shape: string) => {
        const element = document.createElementNS(SVG, 'path');
        element.setAttribute('class', cls);
        element.setAttribute('d', shape);
        group.append(element);
        return element;
      };
      add('line', path);
      add('flow', path);
      const tx = d[0] + (vertical ? shift : 0);
      const ty = d[1] + (vertical ? 0 : shift);
      const dx = Math.sign(d[0] - c[0]);
      const dy = Math.sign(d[1] - c[1]);
      add('head', vertical
        ? `M${tx - 5} ${ty - dy * 8}L${tx} ${ty}L${tx + 5} ${ty - dy * 8}`
        : `M${tx - dx * 8} ${ty - 5}L${tx} ${ty}L${tx - dx * 8} ${ty + 5}`);
      const hit = add('hit', path);
      const [sender, receiver] = w.explain;
      const link: Link = { from: sender, to: receiver, state: w.state, ports: w.ports };
      hit.addEventListener('pointermove', event => this.handlers.lineHover([link], event.clientX, event.clientY));
      hit.addEventListener('pointerleave', () => this.handlers.lineHover(null));
      hit.addEventListener('click', () => this.handlers.explain(...w.explain));
      svg.append(group);
    }
    flow.append(svg);
    if (this.active) this.emphasise(this.active);
  }
}
