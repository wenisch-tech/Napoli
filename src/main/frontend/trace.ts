import { api } from './api';
import { namespaceOf, workloadOf } from './ids';
import type { Focus, Link, Neighbour, State, Way } from './types';

/** Who can reach the traced item (`in`) and what it can reach (`out`). */
export interface Peer { in?: State; out?: State }

export interface Trace {
  id: string;
  name: string;
  peers: Map<string, Peer>;
  /** The ways in from outside that lead to or through the item, object by object. */
  ways: Way[];
}

/** One stretch of a way in, drawn as a line of its own. */
export interface Hop extends Link {
  /** It only says what belongs to what: nothing from outside gets in this way. */
  closed: boolean;
}

/** Every object on the traced item's ways in, the item itself among them. */
export const onWays = (trace: Trace) => new Set(trace.ways.flatMap(w => w.nodes));

/** Whether outside traffic reaches the traced item over one of its ways. */
export const fromOutside = (trace: Trace) => trace.ways.some(w => w.nodes[0] === 'internet' && w.state !== 'BLOCKED');

/**
 * The stretches to draw for the traced item's ways. A way that policy stops is in colour up to where
 * its first hop ends and closed after that, so it can be seen how far the traffic gets.
 *
 * @param links the lines of the overview, which say what the first hop of each way permits
 */
export function hops(trace: Trace, links: Link[]): Hop[] {
  const known = new Map(links.map(l => [`${l.from} ${l.to}`, l]));
  const found = new Map<string, Hop>();
  for (const way of trace.ways) {
    const closed = way.nodes[0] !== 'internet';
    way.nodes.slice(1).forEach((to, i) => {
      // A gateway behind a Service is drawn hanging from what names the Service, so that no line turns
      // back out of the rooms.
      const from = way.nodes[i]!.startsWith('gw:svc:') && to.startsWith('gw:gate:') ? way.nodes[i - 1]! : way.nodes[i]!;
      const key = `${from} ${to}`;
      const first = from === 'internet' || (from.startsWith('gw:in:') && to.startsWith('gw:gate:'));
      const passed = closed ? undefined
        : first ? known.get(key)?.state ?? (way.state === 'BLOCKED' ? undefined : way.state)
          : way.state === 'BLOCKED' ? undefined : way.state;
      const state = passed ?? 'ALLOWED';
      const before = found.get(key);
      if (!before || (before.closed && passed)
        || (before.closed === !passed && OPENNESS.indexOf(state) > OPENNESS.indexOf(before.state))) {
        found.set(key, { from, to, state, ports: known.get(key)?.ports ?? '', closed: !passed });
      }
    });
  }
  return [...found.values()];
}

/** Whether a line has something to do with the traced item. */
export function touches(links: Link[], trace: Trace, onWay: Set<string>): boolean {
  return links.some(l => l.from === trace.id || l.to === trace.id
    || (onWay.has(l.to) && (l.from === 'internet' || onWay.has(l.from))));
}

/** Workloads and pods stand in their namespace while only namespaces are drawn. */
export const namespaceId = (id: string) => (/^[wp]:/.test(id) ? `ns:${namespaceOf(id)}` : id);

const OPENNESS: State[] = ['BLOCKED', 'UNKNOWN', 'LIMITED', 'ALLOWED'];
const moreOpen = (a: State | undefined, b: State | undefined) =>
  !a || (b && OPENNESS.indexOf(b) > OPENNESS.indexOf(a)) ? b : a;

/** The same connections between namespaces only: one line each, showing the most open of them. */
export function byNamespace(trace: Trace): Trace {
  const id = namespaceId(trace.id);
  const peers = new Map<string, Peer>();
  for (const [peerId, peer] of trace.peers) {
    const key = namespaceId(peerId);
    if (key === id) continue;
    const known = peers.get(key);
    peers.set(key, { in: moreOpen(known?.in, peer.in), out: moreOpen(known?.out, peer.out) });
  }
  const ways = trace.ways.map(way => ({
    ...way, nodes: way.nodes.map(namespaceId).filter((node, i, all) => node !== all[i - 1])
  }));
  return { id, name: trace.name, peers, ways };
}

export function traceOf(focus: Focus): Trace {
  const peers = new Map<string, Peer>();
  const add = (list: Neighbour[], side: 'in' | 'out') => {
    for (const n of list) {
      if (n.state === 'BLOCKED') continue;
      peers.set(n.id, { ...peers.get(n.id), [side]: n.state });
    }
  };
  add(focus.inbound, 'in');
  add(focus.outbound, 'out');
  return { id: focus.id, name: focus.name, peers, ways: focus.ways };
}

/** Fetches the connections of the selected item, or of whatever the pointer rests on. */
export class Tracer {
  private readonly cache = new Map<string, Trace>();
  private timer = 0;
  private wanted: string | null = null;
  private hovered: string | null = null;
  private pinned: string | null = null;
  /** While something is selected, pointing elsewhere changes nothing. */
  private locked = false;

  constructor(private readonly show: (trace: Trace | null) => void) {
  }

  hover(id: string | null): void {
    this.hovered = id;
    // A short pause, so that crossing the map does not light up everything on the way.
    this.update(id ? 90 : 120);
  }

  /**
   * Keeps the connections of an item lit while nothing else is pointed at; with lock, until it is
   * unpinned, wherever the pointer goes.
   */
  pin(id: string | null, lock = false): void {
    this.pinned = id;
    this.locked = lock && !!id;
    this.update(0);
  }

  /** Takes the lines down and forgets what was pointed at. What was fetched is kept. */
  reset(): void {
    this.wanted = this.hovered = this.pinned = null;
    this.locked = false;
    clearTimeout(this.timer);
    this.show(null);
  }

  /** Forgets what was fetched, when the cluster has been read again. */
  forget(): void {
    this.cache.clear();
  }

  private update(delay: number): void {
    const id = this.locked ? this.pinned : this.hovered ?? this.pinned;
    if (id === this.wanted) return;
    this.wanted = id;
    clearTimeout(this.timer);
    // What is already known goes up at once, so that a change of view never draws without it.
    const known = id && !delay ? this.cache.get(id) : undefined;
    if (known) {
      this.show(known);
      return;
    }
    this.timer = window.setTimeout(async () => {
      if (!id) {
        this.show(null);
        return;
      }
      let trace = this.cache.get(id);
      if (!trace) {
        try {
          trace = traceOf(await api<Focus>(`/api/focus?id=${encodeURIComponent(id)}`));
        } catch {
          return; // Hovering must not raise errors; opening the item reports them.
        }
        this.cache.set(id, trace);
      }
      if (this.wanted === id) this.show(trace);
    }, delay);
  }
}

/** One line that says what the highlighted connections are. */
export function describe(trace: Trace, hidden: number): string {
  const onWay = onWays(trace);
  let into = 0;
  let out = 0;
  for (const [id, peer] of trace.peers) {
    // What stands on a way in is the way, not somebody who connects.
    if (peer.in && !id.startsWith('gw:') && id !== 'internet') into++;
    if (peer.out && !(trace.id.startsWith('gw:') && onWay.has(id))) out++;
  }
  const rest = hidden ? ` (${hidden} not shown here)` : '';
  const way = fromOutside(trace) ? 'reachable from outside; ' : '';
  const stopped = !fromOutside(trace) && trace.ways.some(w => w.nodes[0] === 'internet');
  const says = trace.id === 'internet' ? `${out} ways in, ${into} can reach it`
    : trace.id.startsWith('gw:') ? (fromOutside(trace) ? 'reachable from outside'
      : stopped ? 'a way in leads through it, but policy blocks it' : 'no way in from outside leads through it')
      : `${way}${into} can reach it, it can reach ${out}`;
  const grey = trace.ways.some(w => w.state === 'BLOCKED' || w.nodes[0] !== 'internet');
  return `${trace.name}: ${says}${rest}. Marks move from sender to receiver; `
    + `${grey ? 'grey lines carry nothing.' : 'blocked paths are not drawn.'}`;
}

export function tagText(peer: Peer): string {
  return peer.in && peer.out ? 'both ways' : peer.in ? 'can reach it' : 'it can reach';
}
