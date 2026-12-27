import { api } from './api';
import { namespaceOf, workloadOf } from './ids';
import type { Focus, Neighbour, State } from './types';

/** Who can reach the traced item (`in`) and what it can reach (`out`). */
export interface Peer { in?: State; out?: State }

export interface Trace { id: string; name: string; peers: Map<string, Peer> }

/** Gateways through which the outside gets to the traced item. */
export const waysIn = (trace: Trace) => [...trace.peers].filter(([id, peer]) => id.startsWith('gw:') && peer.in).map(([id]) => id);

/**
 * What a picture narrowed to a trace still shows: the item, what it connects to, and the namespaces
 * those are in. The way in from outside does not end at the gateway, so the internet stays with it.
 */
export function around(trace: Trace): (id: string) => boolean {
  const items = new Set([trace.id, ...trace.peers.keys()]);
  if (waysIn(trace).length) items.add('internet');
  const holding = new Set([...items].filter(id => id.startsWith('w:')).map(id => `ns:${namespaceOf(id)}`));
  return id => {
    const one = workloadOf(id);
    // A namespace that is related as a whole brings its workloads with it.
    return items.has(one) || holding.has(one) || (one.startsWith('w:') && items.has(`ns:${namespaceOf(one)}`));
  };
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
  return { id, name: trace.name, peers };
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
  return { id: focus.id, name: focus.name, peers };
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
  let into = 0;
  let out = 0;
  for (const peer of trace.peers.values()) {
    if (peer.in) into++;
    if (peer.out) out++;
  }
  const rest = hidden ? ` (${hidden} not shown here)` : '';
  return `${trace.name}: ${into} can reach it, it can reach ${out}${rest}. Marks move from sender to receiver; blocked paths are not drawn.`;
}

export function tagText(peer: Peer): string {
  return peer.in && peer.out ? 'both ways' : peer.in ? 'can reach it' : 'it can reach';
}
