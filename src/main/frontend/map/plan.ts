/**
 * Where everything stands. Two pictures come from here: the whole cluster, as a tree hanging from the
 * outside (a door for each gateway, its namespaces under it), and one selected thing with only what
 * relates to it.
 */
import { namespaceOf } from '../ids';
import { hops, type Trace } from '../trace';
import type { Gateway, Link, NamespaceSummary, Overview, State, WorkloadName } from '../types';
import { depthOf, isClosed } from '../ways';

export type Point = [number, number];
export interface Box { x: number; y: number; w: number; h: number }
export interface TileBox extends Box { workload: WorkloadName }
export interface ServiceBox extends Box { id: string; name: string; namespace: string; node: Gateway | null }
export interface RoomBox extends Box {
  namespace: NamespaceSummary;
  tiles: TileBox[];
  services: ServiceBox[];
  hidden: number;
  /** Said under the name, such as a second way in. */
  note: string;
}
/** A box on a way in. A door is a gateway together with what exposes it; a heading only names a group. */
export interface NodeBox extends Box {
  id: string;
  node: Gateway | null;
  title: string;
  sub: string;
  /** 0 is nearest the outside. */
  level: number;
}
/** Something that connects to or from the selection, as a small box. */
export interface PeerBox extends Box { id: string; name: string; namespace: string; sub: string; state: State; side: 'in' | 'out' | 'both' }
export interface GroupBox extends Box { word: string; side: 'in' | 'out' | 'both' }
export interface Line {
  /** The connections this stretch stands for. */
  links: Link[];
  points: Point[];
  /** It only says what belongs to what: nothing gets in this way. */
  closed: boolean;
  arrow: boolean;
}
export interface Floor {
  outside: Box;
  nodes: NodeBox[];
  rooms: RoomBox[];
  groups: GroupBox[];
  peers: PeerBox[];
  lines: Line[];
  bounds: Box;
  /** How many levels of boxes stand between the outside and the namespaces. */
  depth: number;
}

/** The room there is to draw in, in pixels on screen. */
export interface Viewport { w: number; h: number }

export const MAX_TILES = 18;
export const TILE_W = 188;
export const TILE_H = 116;
export const SERVICE_H = 44;

const OUTSIDE_H = 48;
const TOP = 46;
const GUTTER = 14;
const INDENT = 22;
const ROOM_W = 180;
const COLUMN_GAP = 24;
const PITCH = GUTTER + INDENT + ROOM_W + COLUMN_GAP;
const ROOM_H = 76;
const NOTE_H = 18;
const DOOR_H = 60;
const GAP = 12;
const BLOCK_GAP = 30;
const SMALL_TILE_H = 40;
const TILE_GAP = 8;
const MAX_COLUMNS = 9;

const OPENNESS: State[] = ['BLOCKED', 'UNKNOWN', 'LIMITED', 'ALLOWED'];
const worst = (a: State, b: State) => (OPENNESS.indexOf(a) <= OPENNESS.indexOf(b) ? a : b);
const best = (a: State, b: State) => (OPENNESS.indexOf(a) >= OPENNESS.indexOf(b) ? a : b);
const link = (from: string, to: string, state: State): Link => ({ from, to, state, ports: '' });
const UNSURE = ['unseen', 'unreadable', 'missing'];
export const unsure = (node: Gateway | null) => !!node?.tags.some(t => UNSURE.includes(t));

function addressLine(node: Gateway): string {
  if (!node.addresses.length) return node.kind;
  const more = node.addresses.length > 1 ? ` +${node.addresses.length - 1}` : '';
  return `${node.addresses[0]}${more}${node.tags.includes('private') ? ' · private' : ''}`;
}

// ---- the whole cluster ----------------------------------------------------------------

interface Reach { state: State; closed: boolean; links: Link[] }

interface Door {
  id: string;
  node: Gateway;
  /** What the outside has to it, if it is exposed at all. */
  entry: Link | null;
  /** The namespaces its routes lead to, and the connections that lead into each. */
  reach: Map<string, Reach>;
  inner: { door: Door; reach: Reach }[];
  parent: Door | null;
}

/** Gateways with what exposes them folded in, and the namespaces each leads to. */
function doorsOf(overview: Overview): Door[] {
  const nodes = new Map(overview.gateways.map(g => [g.id, g]));
  const next = new Map<string, Link[]>();
  for (const l of overview.links) next.set(l.from, [...(next.get(l.from) ?? []), l]);
  const outside = new Map((next.get('internet') ?? []).map(l => [l.to, l.state]));
  const exposing = new Map<string, Gateway[]>();
  const folded = new Set<string>();
  for (const l of overview.links) {
    const from = nodes.get(l.from);
    if (from?.level === 'ENTRANCE' && nodes.get(l.to)?.level === 'GATEWAY') {
      exposing.set(l.to, [...(exposing.get(l.to) ?? []), from]);
      folded.add(from.id);
    }
  }
  const doors = overview.gateways
    .filter(g => g.level === 'GATEWAY' || (g.level === 'ENTRANCE' && !folded.has(g.id)))
    .map((g): Door => {
      const entrances = exposing.get(g.id) ?? [];
      const ways = [...entrances.flatMap(e => {
        const first = outside.get(e.id);
        return first ? [link('internet', e.id, worst(first, next.get(e.id)?.find(l => l.to === g.id)?.state ?? first))] : [];
      }), ...(outside.has(g.id) ? [link('internet', g.id, outside.get(g.id)!)] : [])];
      return {
        id: g.id,
        node: {
          ...g, addresses: [...new Set([...g.addresses, ...entrances.flatMap(e => e.addresses)])],
          tags: [...new Set([...g.tags, ...entrances.flatMap(e => e.tags)])]
        },
        entry: ways.sort((a, b) => OPENNESS.indexOf(b.state) - OPENNESS.indexOf(a.state))[0] ?? null,
        reach: new Map(), inner: [], parent: null
      };
    });
  const byId = new Map(doors.map(d => [d.id, d]));
  for (const door of doors) {
    const seen = new Map<string, State>();
    const walk = (id: string, state: State, closed: boolean) => {
      for (const l of next.get(id) ?? []) {
        const target = nodes.get(l.to);
        const through = worst(state, l.state);
        const shut = closed || isClosed(target);
        if (target?.level === 'GATEWAY') {
          const child = byId.get(target.id)!;
          const known = door.inner.find(i => i.door === child);
          if (known) known.reach.links.push(l);
          else if (child !== door) door.inner.push({ door: child, reach: { state: through, closed: shut, links: [l] } });
        } else if (target) {
          if (seen.get(l.to) !== through) {
            seen.set(l.to, through);
            walk(l.to, through, shut);
          }
        } else if (/^(ns|w):/.test(l.to)) {
          const namespace = namespaceOf(l.to)!;
          const known = door.reach.get(namespace);
          if (!known || (known.closed && !shut)) door.reach.set(namespace, { state: through, closed: shut, links: [l] });
          else if (known.closed === shut) {
            known.state = best(known.state, through);
            known.links.push(l);
          }
        }
      }
    };
    walk(door.id, 'ALLOWED', isClosed(door.node));
  }
  for (const door of doors) {
    door.inner = door.inner.filter(i => {
      if (i.door.parent || door.parent === i.door) return false;
      i.door.parent = door;
      return true;
    });
  }
  return doors;
}

type Item = { room: NamespaceSummary; note: string; reach: Reach | null }
  | { door: Door; items: Item[]; reach: Reach };
interface Tree { door: Door | null; items: Item[] }

const tilesHigh = (n: NamespaceSummary, workloads: boolean) =>
  (workloads ? Math.min(n.workloads.length, MAX_TILES) * (SMALL_TILE_H + TILE_GAP) : 0);
const heightOf = (item: Item, workloads: boolean): number => ('room' in item
  ? ROOM_H + (item.note ? NOTE_H : 0) + tilesHigh(item.room, workloads)
  : DOOR_H + GAP + item.items.reduce((sum, i) => sum + heightOf(i, workloads) + GAP, -GAP));

/** Every namespace under one door: the innermost, most particular one that opens to it. */
function trees(overview: Overview, namespaces: NamespaceSummary[]): Tree[] {
  const doors = doorsOf(overview);
  const open = (door: Door): boolean => (door.parent ? open(door.parent) : door.entry !== null);
  const deep = (door: Door): number => (door.parent ? 1 + deep(door.parent) : 0);
  const rank = (door: Door, namespace: string) =>
    [door.reach.get(namespace)!.closed || !open(door) ? 1 : 0, -deep(door), door.reach.size];
  const under = new Map<Door, Item[]>();
  const alone: Item[] = [];
  for (const room of [...namespaces].sort((a, b) => a.name.localeCompare(b.name))) {
    const ranked = doors.filter(d => d.reach.has(room.name)).sort((a, b) => {
      const [x, y] = [rank(a, room.name), rank(b, room.name)];
      return x[0]! - y[0]! || x[1]! - y[1]! || x[2]! - y[2]! || a.node.name.localeCompare(b.node.name);
    });
    const first = ranked[0];
    if (!first) {
      alone.push({ room, note: '', reach: null });
      continue;
    }
    const above = (door: Door): boolean => door === first || (!!first.parent && ancestors(first).includes(door));
    const also = ranked.filter(d => !above(d)).map(d => d.node.name);
    under.set(first, [...(under.get(first) ?? []), {
      room, reach: first.reach.get(room.name)!, note: also.length ? `also via ${also.join(', ')}` : ''
    }]);
  }
  const itemsOf = (door: Door): Item[] => [
    ...door.inner.map(({ door: child, reach }) => ({ door: child, items: itemsOf(child), reach })),
    ...(under.get(door) ?? [])
  ];
  const found: Tree[] = doors.filter(d => !d.parent).map(door => ({ door, items: itemsOf(door) }));
  found.sort((a, b) => Number(!a.door!.entry) - Number(!b.door!.entry) || b.items.length - a.items.length
    || a.door!.node.name.localeCompare(b.door!.node.name));
  if (alone.length) found.push({ door: null, items: alone });
  return found;
}

const ancestors = (door: Door): Door[] => (door.parent ? [door.parent, ...ancestors(door.parent)] : []);

/** Cuts a list into columns of about the same height. */
function chunks(items: Item[], count: number, workloads: boolean): Item[][] {
  let left = items.reduce((sum, i) => sum + heightOf(i, workloads) + GAP, 0);
  const result: Item[][] = [];
  let index = 0;
  for (let c = 0; c < count && index < items.length; c++) {
    const target = left / (count - c);
    const chunk: Item[] = [];
    let height = 0;
    while (index < items.length) {
      const next = heightOf(items[index]!, workloads) + GAP;
      if (chunk.length && c < count - 1 && height + next / 2 > target) break;
      chunk.push(items[index++]!);
      height += next;
    }
    left -= height;
    result.push(chunk);
  }
  return result.length ? result : [[]];
}

interface Block { tree: Tree; columns: Item[][]; h: number }

/** The blocks of the trees set next to each other, each where there is most room left. */
function pack(blocks: Block[], count: number): { at: { column: number; y: number }[]; height: number } {
  const filled = new Array<number>(count).fill(0);
  const at = blocks.map(block => {
    let column = 0;
    let y = Infinity;
    for (let i = 0; i + block.columns.length <= count; i++) {
      const top = Math.max(...filled.slice(i, i + block.columns.length));
      if (top < y - 1) {
        y = top;
        column = i;
      }
    }
    filled.fill(y + block.h + BLOCK_GAP, column, column + block.columns.length);
    return { column, y };
  });
  return { at, height: Math.max(...filled) - BLOCK_GAP };
}

/** The split into columns that lets the whole plan be drawn largest. */
function arrange(found: Tree[], viewport: Viewport, workloads: boolean) {
  const step = ROOM_H + GAP;
  const tallest = found.reduce((sum, t) => sum + DOOR_H + t.items.reduce((s, i) => s + heightOf(i, workloads) + GAP, 0), 0);
  let chosen: { blocks: Block[]; count: number; packed: ReturnType<typeof pack>; scale: number } | null = null;
  // At least one try, however little there is to set out.
  for (let limit = 4 * step; limit < Math.max(tallest, 4 * step) + step; limit += step) {
    const blocks = found.map(tree => {
      const total = tree.items.reduce((sum, i) => sum + heightOf(i, workloads) + GAP, 0);
      const columns = chunks(tree.items, Math.min(MAX_COLUMNS, Math.max(1, Math.ceil(total / limit))), workloads);
      const h = DOOR_H + Math.max(0, ...columns.map(c => c.reduce((sum, i) => sum + heightOf(i, workloads) + GAP, 0)));
      return { tree, columns, h };
    });
    const widest = Math.max(1, ...blocks.map(b => b.columns.length));
    for (let count = widest; count <= Math.max(widest, MAX_COLUMNS); count++) {
      const packed = pack(blocks, count);
      const scale = Math.min(1, (viewport.w - 40) / (count * PITCH),
        (viewport.h - 130) / (OUTSIDE_H + TOP + packed.height));
      if (!chosen || scale > chosen.scale * 1.02 || (scale >= chosen.scale && count < chosen.count)) {
        chosen = { blocks, count, packed, scale };
      }
    }
  }
  return chosen!;
}

function room(namespace: NamespaceSummary, x: number, y: number, w: number, note: string, workloads: boolean): RoomBox {
  const head = ROOM_H + (note ? NOTE_H : 0);
  const tiles = workloads ? namespace.workloads.slice(0, MAX_TILES).map((workload, i) => ({
    workload, x: x + 8, y: y + head + i * (SMALL_TILE_H + TILE_GAP), w: w - 16, h: SMALL_TILE_H
  })) : [];
  return {
    namespace, x, y, w, h: head + tilesHigh(namespace, workloads), tiles, services: [],
    hidden: workloads ? Math.max(0, namespace.workloads.length - MAX_TILES) : 0, note
  };
}

/** What the outside can be reached from, by namespace. */
function leaving(overview: Overview): Map<string, State> {
  const found = new Map<string, State>();
  for (const l of overview.links) {
    if (l.to !== 'internet' || !/^(ns|w):/.test(l.from)) continue;
    const namespace = namespaceOf(l.from)!;
    found.set(namespace, best(found.get(namespace) ?? 'BLOCKED', l.state));
  }
  return found;
}

interface Hanging { to: Box; reach: Reach }

/** A trunk down from a point, with a stub to each thing that hangs on it. */
function trunk(lines: Line[], start: Point[], hanging: Hanging[]) {
  if (!hanging.length) return;
  const x = start[start.length - 1]![0];
  const mid = (b: Box) => b.y + Math.min(b.h / 2, ROOM_H / 2);
  const open = hanging.filter(h => !h.reach.closed);
  const links = (list: Hanging[], state?: State) => list.flatMap(h => h.reach.links.map(l => ({ ...l, state: state ?? l.state })));
  // Coloured as far down as something gets through, grey from there to the last thing hanging on it.
  const reach = open.length ? Math.max(...open.map(h => mid(h.to))) : start[start.length - 1]![1];
  const last = Math.max(...hanging.map(h => mid(h.to)));
  if (open.length) {
    const state = open.map(h => h.reach.state).reduce(best);
    lines.push({ links: links(open, state), points: [...start, [x, reach]], closed: false, arrow: false });
  }
  if (last > reach) {
    lines.push({
      links: links(hanging.filter(h => h.reach.closed)),
      points: open.length ? [[x, reach], [x, last]] : [...start, [x, last]], closed: true, arrow: false
    });
  }
  for (const h of hanging) {
    lines.push({
      links: links([h], h.reach.state), points: [[x, mid(h.to)], [h.to.x, mid(h.to)]], closed: h.reach.closed, arrow: true
    });
  }
}

export function overviewPlan(overview: Overview, namespaces: NamespaceSummary[], viewport: Viewport, workloads: boolean): Floor {
  const found = trees(overview, namespaces);
  const { blocks, count, packed } = arrange(found, viewport, workloads);
  const width = count * PITCH - COLUMN_GAP + GUTTER;
  const top = OUTSIDE_H + TOP;
  const floor: Floor = {
    outside: { x: 0, y: 0, w: width, h: OUTSIDE_H }, nodes: [], rooms: [], groups: [], peers: [], lines: [],
    bounds: { x: -10, y: -10, w: width + 20, h: top + packed.height + 30 }, depth: 1
  };
  const column = (i: number) => i * PITCH + GUTTER;

  const set = (items: Item[], x: number, w: number, y: number, level: number, hanging: Hanging[]) => {
    for (const item of items) {
      if ('room' in item) {
        const box = room(item.room, x, y, w, item.note, workloads);
        floor.rooms.push(box);
        if (item.reach) hanging.push({ to: box, reach: item.reach });
        y += box.h + GAP;
      } else {
        const node = item.door.node;
        const box = { id: item.door.id, node, title: node.name, sub: addressLine(node), level, x, y, w, h: DOOR_H };
        floor.nodes.push(box);
        floor.depth = Math.max(floor.depth, level + 1);
        hanging.push({ to: box, reach: item.reach });
        const inside: Hanging[] = [];
        const end = set(item.items, x + INDENT, w - INDENT, y + DOOR_H + GAP, level + 1, inside);
        trunk(floor.lines, [[x + 8, y + DOOR_H]], inside);
        y = end;
      }
    }
    return y;
  };

  blocks.forEach((block, i) => {
    const { column: first, y: offset } = packed.at[i]!;
    const y = top + offset;
    const door = block.tree.door;
    const head = {
      id: door?.id ?? 'group:alone', node: door?.node ?? null, level: 0,
      title: door?.node.name ?? 'No way in', sub: door ? addressLine(door.node) : 'nothing outside leads here',
      x: column(first), y, w: INDENT + ROOM_W, h: DOOR_H
    };
    floor.nodes.push(head);
    if (door?.entry) {
      const l = [door.entry];
      // Straight down to the top of a column; past what is above it, down the gutter beside it.
      floor.lines.push(offset === 0
        ? { links: l, points: [[head.x + head.w / 2, OUTSIDE_H], [head.x + head.w / 2, y]], closed: false, arrow: true }
        : { links: l, points: [[head.x - 8, OUTSIDE_H], [head.x - 8, y + DOOR_H / 2], [head.x, y + DOOR_H / 2]], closed: false, arrow: true });
    }
    block.columns.forEach((items, j) => {
      const hanging: Hanging[] = [];
      const x = column(first + j);
      set(items, x + INDENT, ROOM_W, y + DOOR_H + GAP, 1, hanging);
      if (!door) return;
      const start: Point[] = j === 0 ? [[x + 8, y + DOOR_H]]
        : [[column(first) + 8, y + DOOR_H + GAP / 2], [x + 8, y + DOOR_H + GAP / 2]];
      trunk(floor.lines, start, hanging);
    });
  });

  // Out again: each column has one straight line back to the outside, on the far side of its rooms.
  const out = leaving(overview);
  for (let i = 0; i < count; i++) {
    const x = column(i) + INDENT + ROOM_W + 9;
    const senders = floor.rooms.filter(r => {
      const state = out.get(r.namespace.name);
      return state && state !== 'BLOCKED' && r.x + r.w > x - 14 && r.x + r.w < x;
    });
    if (!senders.length) continue;
    const mid = (r: RoomBox) => r.y + ROOM_H / 2 + 12;
    const links = senders.map(r => link(`ns:${r.namespace.name}`, 'internet', out.get(r.namespace.name)!));
    senders.forEach((r, n) => floor.lines.push({ links: [links[n]!], points: [[r.x + r.w, mid(r)], [x, mid(r)]], closed: false, arrow: false }));
    const state = links.map(l => l.state).reduce(best);
    floor.lines.push({
      links: links.map(l => ({ ...l, state })), points: [[x, Math.max(...senders.map(mid))], [x, OUTSIDE_H]], closed: false, arrow: true
    });
  }
  return floor;
}

/** What one door, or what exposes it, leads to: the same tree with only that door in it. */
export function doorOverview(overview: Overview, id: string): Overview {
  const down = new Set([id]);
  const up = new Set([id]);
  for (let grown = true; grown;) {
    grown = false;
    for (const l of overview.links) {
      if (down.has(l.from) && l.from.startsWith('gw:') && !down.has(l.to)) {
        down.add(l.to);
        grown = true;
      }
      if (up.has(l.to) && l.from !== 'internet' && !/^(ns|w):/.test(l.from) && !up.has(l.from)) {
        up.add(l.from);
        grown = true;
      }
    }
  }
  const keep = new Set([...down, ...up, 'internet']);
  return {
    ...overview, gateways: overview.gateways.filter(g => keep.has(g.id)),
    links: overview.links.filter(l => keep.has(l.from) && keep.has(l.to) && (l.to !== 'internet' || down.has(l.from)))
  };
}

// ---- one selected thing ---------------------------------------------------------------

const NODE_W = 204;
const ROW = DOOR_H + 32;
const PEER_W = 164;
const PEER_H = 46;
const PEERS_HIGH = 10;
/** More routes than this side by side are drawn as one box. */
const ROUTES_APART = 6;

/** Spreads the boxes of one row, each as near to where it wants to stand as its neighbours allow. */
function spread(wanted: number[], step: number): number[] {
  const runs: { count: number; sum: number }[] = [];
  const start = (run: { count: number; sum: number }) => run.sum / run.count - ((run.count - 1) * step) / 2;
  for (const x of wanted) {
    let run = { count: 1, sum: x };
    for (let before = runs[runs.length - 1]; before && start(before) + before.count * step > start(run); before = runs[runs.length - 1]) {
      runs.pop();
      run = { count: before.count + run.count, sum: before.sum + run.sum };
    }
    runs.push(run);
  }
  return runs.flatMap(run => Array.from({ length: run.count }, (_, i) => start(run) + i * step));
}

/**
 * The selection in the middle, the ways in above it one under the other, who can reach it to the left,
 * what it can reach to the right, and one straight line back out.
 *
 * @param opened the boxes of many routes that have been asked to show each
 */
export function focusPlan(trace: Trace, overview: Overview, namespaces: NamespaceSummary[], workloads: boolean,
                          opened: ReadonlySet<string> = new Set()): Floor {
  const nodes = new Map(overview.gateways.map(g => [g.id, g]));
  const onItem = /^(ns|w|p):/.test(trace.id);
  const own = onItem ? namespaceOf(trace.id)! : null;
  const chainable = (id: string) => nodes.has(id) && nodes.get(id)!.level !== 'SERVICE';
  const namespaceAt = (id: string) => (/^(ns|w):/.test(id) ? namespaceOf(id)! : nodes.get(id)?.namespace || null);

  // Each way as the boxes it goes through, and the namespace it ends in.
  const steps = new Map(hops(trace, overview.links).map(h => [`${h.from} ${h.to}`, h]));
  const edges = new Map<string, { from: string; to: string; state: State; closed: boolean }>();
  const through = new Set<string>();
  const targets = new Set<string>(own ? [own] : []);
  const services = new Set<string>();
  for (const way of trace.ways) {
    const ids = way.nodes;
    const last = ids[ids.length - 1]!;
    const namespace = namespaceAt(last) ?? [...ids].reverse().map(namespaceAt).find(n => n);
    ids.filter(id => nodes.get(id)?.level === 'SERVICE').forEach(id => services.add(id));
    const chain = ids.filter(id => id === 'internet' || chainable(id));
    const end = namespace && ids.some(id => !chainable(id) && id !== 'internet') ? `ns:${namespace}` : null;
    if (end) targets.add(namespace!);
    const path = end ? [...chain, end] : chain;
    path.slice(1).forEach((to, i) => {
      const from = path[i]!;
      const hop = steps.get(`${from} ${to}`);
      const closed = hop?.closed ?? ids[0] !== 'internet';
      const state = hop?.state ?? (way.state === 'BLOCKED' ? 'ALLOWED' : way.state);
      const known = edges.get(`${from} ${to}`);
      if (!known || (known.closed && !closed) || (known.closed === closed && OPENNESS.indexOf(state) > OPENNESS.indexOf(known.state))) {
        edges.set(`${from} ${to}`, { from, to, state, closed: closed || way.state === 'BLOCKED' && !!end && to === end });
      }
    });
    chain.filter(id => id !== 'internet').forEach(id => through.add(id));
  }
  if (nodes.has(trace.id) && chainable(trace.id)) through.add(trace.id);
  if (nodes.get(trace.id)?.level === 'SERVICE') {
    services.add(trace.id);
    targets.add(nodes.get(trace.id)!.namespace);
  }

  // The boxes, one row for each level.
  const rows = new Map<number, Gateway[]>();
  for (const id of through) {
    const node = nodes.get(id)!;
    rows.set(depthOf(node), [...(rows.get(depthOf(node)) ?? []), node]);
  }
  const order = [...rows].sort(([a], [b]) => a - b).map(([, row]) => row.sort((a, b) => a.name.localeCompare(b.name)));
  const drawnAs = new Map<string, string>();
  const many = order.map(row => {
    if (row.length <= ROUTES_APART || row[0]!.level !== 'ROUTE' || row.some(n => n.id === trace.id)) return row;
    const id = `group:${row[0]!.id}`;
    if (opened.has(id)) return row;
    row.forEach(n => drawnAs.set(n.id, id));
    return [{ ...row[0]!, id, kind: 'Routes', name: `${row.length} routes`, hosts: row.flatMap(n => n.hosts), tags: [], details: row.map(n => n.name) }];
  });
  const as = (id: string) => drawnAs.get(id) ?? id;
  const drawn = [...edges.values()].map(e => ({ ...e, from: as(e.from), to: as(e.to) }))
    .filter((e, i, all) => all.findIndex(o => o.from === e.from && o.to === e.to) === i);

  const byName = new Map(namespaces.map(n => [n.name, n]));
  const floor: Floor = {
    outside: { x: 0, y: 0, w: 0, h: OUTSIDE_H }, nodes: [], rooms: [], groups: [], peers: [], lines: [],
    bounds: { x: 0, y: 0, w: 0, h: 0 }, depth: many.length
  };
  const centres = new Map<string, number>();
  let y = OUTSIDE_H + TOP;
  many.forEach((row, level) => {
    const wanted = row.map(node => {
      const parents = drawn.filter(e => e.to === node.id).map(e => centres.get(e.from)).filter((x): x is number => x !== undefined);
      return { node, x: parents.length ? parents.reduce((a, b) => a + b, 0) / parents.length : 0 };
    }).sort((a, b) => a.x - b.x);
    const xs = spread(wanted.map(w => w.x), NODE_W + 24);
    wanted.forEach(({ node }, i) => {
      centres.set(node.id, xs[i]!);
      floor.nodes.push({
        id: node.id, node, title: node.name, level, x: xs[i]! - NODE_W / 2, y, w: NODE_W, h: DOOR_H,
        sub: node.level === 'ROUTE' ? node.hosts[0] ?? node.kind : addressLine(node)
      });
    });
    y += ROW;
  });
  const roomTop = y;

  // The namespaces the selection is in or leads to, with the Services on the way.
  const main = [...targets].map(name => byName.get(name)).filter((n): n is NamespaceSummary => !!n)
    .sort((a, b) => a.name.localeCompare(b.name));
  const sized = main.map(namespace => {
    const list = [...services].map(id => nodes.get(id)!).filter(s => s.namespace === namespace.name)
      .sort((a, b) => a.name.localeCompare(b.name));
    const tiled = namespace.name === own ? namespace.workloads.slice(0, MAX_TILES) : [];
    const columns = tiled.length > 1 ? Math.min(3, Math.ceil(Math.sqrt(tiled.length))) : 1;
    const w = Math.max(280, tiled.length ? columns * (TILE_W + 16) + 16 : 0);
    const head = 92;
    const serviceRows = list.length;
    const h = head + serviceRows * (SERVICE_H + 10) + Math.ceil(tiled.length / columns) * (TILE_H + 16) + (tiled.length || serviceRows ? 6 : 0);
    return { namespace, list, tiled, columns, w, h, head };
  });
  const total = sized.reduce((sum, r) => sum + r.w + 40, -40);
  let x = -total / 2;
  for (const s of sized) {
    const tilesTop = roomTop + s.head + s.list.length * (SERVICE_H + 10);
    floor.rooms.push({
      namespace: s.namespace, x, y: roomTop, w: s.w, h: s.h, note: '', hidden: Math.max(0, (s.namespace.name === own ? s.namespace.workloads.length : 0) - MAX_TILES),
      services: s.list.map((node, i) => ({
        id: node.id, name: node.name, namespace: node.namespace, node,
        x: x + Math.max(16, (s.w - 320) / 2), y: roomTop + s.head + i * (SERVICE_H + 10), w: Math.min(320, s.w - 32), h: SERVICE_H
      })),
      tiles: s.tiled.map((workload, i) => ({
        workload, x: x + 16 + (i % s.columns) * (TILE_W + 16), y: tilesTop + Math.floor(i / s.columns) * (TILE_H + 16), w: TILE_W, h: TILE_H
      }))
    });
    centres.set(`ns:${s.namespace.name}`, x + s.w / 2);
    x += s.w + 40;
  }

  // Lines of the ways in.
  const boxes = new Map<string, Box>([...floor.nodes.map(n => [n.id, n] as const),
    ...floor.rooms.map(r => [`ns:${r.namespace.name}`, r] as const)]);
  for (const edge of drawn) {
    const to = boxes.get(edge.to);
    const from = boxes.get(edge.from);
    if (!to || (!from && edge.from !== 'internet')) continue;
    const tx = to.x + to.w / 2;
    const links = [link(edge.from, edge.to, edge.state)];
    let points: Point[];
    if (!from) points = [[tx, OUTSIDE_H], [tx, to.y]];
    else {
      const fx = from.x + from.w / 2;
      const at = to.y - 20;
      const into = Math.max(to.x + 30, Math.min(to.x + to.w - 30, fx));
      points = Math.abs(fx - into) < 2 ? [[into, from.y + from.h], [into, to.y]]
        : [[fx, from.y + from.h], [fx, at], [edge.to.startsWith('ns:') ? into : tx, at], [edge.to.startsWith('ns:') ? into : tx, to.y]];
    }
    floor.lines.push({ links, points, closed: edge.closed, arrow: true });
  }

  const centre = floor.rooms.find(r => r.namespace.name === own);
  let chainRight = Math.max(-Infinity, ...floor.nodes.map(n => n.x + n.w));
  if (centre && onItem) {
    // Who else it talks to, apart from what stands on the ways in.
    const peers = new Map<string, { in?: State; out?: State }>();
    for (const [id, peer] of trace.peers) {
      if (!/^(ns|w):/.test(id) || namespaceOf(id) === own) continue;
      const key = workloads ? id : `ns:${namespaceOf(id)!}`;
      const known = peers.get(key) ?? {};
      peers.set(key, {
        in: peer.in ? best(known.in ?? peer.in, peer.in) : known.in,
        out: peer.out ? best(known.out ?? peer.out, peer.out) : known.out
      });
    }
    const sides = { in: [] as [string, State][], out: [] as [string, State][], both: [] as [string, State][] };
    for (const [id, peer] of [...peers].sort(([a], [b]) => a.localeCompare(b))) {
      if (peer.in && peer.out) sides.both.push([id, worst(peer.in, peer.out)]);
      else if (peer.in) sides.in.push([id, peer.in]);
      else if (peer.out) sides.out.push([id, peer.out]);
    }
    const outward = trace.peers.get('internet')?.out ?? leaving(overview).get(own!);
    const outX = outward && outward !== 'BLOCKED' ? Math.max(centre.x + centre.w - 26, chainRight + 24) : null;

    const group = (side: 'in' | 'out' | 'both', word: string, place: (w: number, h: number) => Point) => {
      const list = sides[side];
      if (!list.length) return null;
      const columns = side === 'both' ? Math.min(5, Math.ceil(list.length / 4)) : Math.min(3, Math.ceil(list.length / PEERS_HIGH));
      const w = columns * (PEER_W + 8) + 8;
      const h = 34 + Math.ceil(list.length / columns) * (PEER_H + 8) + 4;
      const [gx, gy] = place(w, h);
      floor.groups.push({ word: `${word} · ${list.length}`, side, x: gx, y: gy, w, h });
      list.forEach(([id, state], i) => {
        const namespace = namespaceOf(id)!;
        floor.peers.push({
          id, side, state, namespace, sub: id.startsWith('w:') ? namespace : '',
          name: id.startsWith('w:') ? id.slice(id.lastIndexOf('/') + 1) : namespace,
          x: gx + 8 + (i % columns) * (PEER_W + 8), y: gy + 34 + Math.floor(i / columns) * (PEER_H + 8), w: PEER_W, h: PEER_H
        });
      });
      return { box: floor.groups[floor.groups.length - 1]!, list };
    };
    const at = centre.y + 46;
    const before = group('in', 'Can reach it', w => [centre.x - 70 - w, centre.y]);
    if (before) {
      const state = before.list.map(([, s]) => s).reduce(best);
      floor.lines.push({
        links: before.list.map(([id]) => link(id, trace.id, state)),
        points: [[before.box.x + before.box.w, at], [centre.x, at]], closed: false, arrow: true
      });
    }
    const after = group('out', 'It can reach', () => [Math.max(centre.x + centre.w, outX ?? 0) + 70, centre.y]);
    if (after) {
      const state = after.list.map(([, s]) => s).reduce(best);
      floor.lines.push({
        links: after.list.map(([id]) => link(trace.id, id, state)),
        points: [[centre.x + centre.w, at], [after.box.x, at]], closed: false, arrow: true
      });
    }
    const two = group('both', 'Both ways', w => [centre.x + centre.w / 2 - w / 2, centre.y + centre.h + 56]);
    if (two) {
      const state = two.list.map(([, s]) => s).reduce(best);
      const cx = centre.x + centre.w / 2;
      floor.lines.push({
        links: two.list.map(([id]) => link(trace.id, id, state)),
        points: [[cx - 14, centre.y + centre.h], [cx - 14, two.box.y]], closed: false, arrow: true
      }, {
        links: two.list.map(([id]) => link(id, trace.id, state)),
        points: [[cx + 14, two.box.y], [cx + 14, centre.y + centre.h]], closed: false, arrow: true
      });
    }
    if (outX !== null) {
      const sx = centre.x + centre.w - 26;
      floor.lines.push({
        links: [link(trace.id, 'internet', outward!)],
        points: outX === sx ? [[sx, centre.y], [sx, OUTSIDE_H]]
          : [[sx, centre.y], [sx, centre.y - 14], [outX, centre.y - 14], [outX, OUTSIDE_H]],
        closed: false, arrow: true
      });
      chainRight = Math.max(chainRight, outX);
    }
  }

  // The outside spans everything under it.
  const all: Box[] = [...floor.nodes, ...floor.rooms, ...floor.groups];
  const left = Math.min(-NODE_W / 2, ...all.map(b => b.x));
  const right = Math.max(NODE_W / 2, chainRight + 12, ...all.map(b => b.x + b.w));
  const bottom = Math.max(roomTop, ...all.map(b => b.y + b.h));
  floor.outside = { x: left, y: 0, w: right - left, h: OUTSIDE_H };
  floor.bounds = { x: left - 10, y: -10, w: right - left + 20, h: bottom + 30 };
  return floor;
}

// ---- between two pictures -------------------------------------------------------------

/** Where everything with an id stands. */
export function places(floor: Floor): Map<string, Box> {
  return new Map<string, Box>([['internet', floor.outside],
    ...floor.peers.map(p => [p.id, p] as const),
    ...floor.nodes.map(n => [n.id, n] as const),
    ...floor.rooms.flatMap(r => [[`ns:${r.namespace.name}`, r] as const,
      ...r.services.map(s => [s.id, s] as const), ...r.tiles.map(t => [t.workload.id, t] as const)])]);
}

/** Whether two pictures differ in where things stand. */
export const moved = (a: Floor, b: Floor) => {
  const before = places(a);
  const after = places(b);
  return before.size !== after.size || [...after].some(([id, box]) => {
    const was = before.get(id);
    return !was || Math.abs(was.x - box.x) + Math.abs(was.y - box.y) > 1;
  });
};

const mix = (a: number, b: number, t: number) => a + (b - a) * t;

/**
 * A picture on the way from one to the other: what is in both travels, what is new comes out of where
 * it belonged. Lines are left out, since they would not meet what is still moving.
 */
export function between(from: Floor, to: Floor, t: number): Floor {
  const old = places(from);
  const at = <T extends Box>(box: T, id: string, fallback?: string): T => {
    const was = old.get(id) ?? (fallback ? old.get(fallback) : undefined);
    return was ? { ...box, x: mix(was.x, box.x, t), y: mix(was.y, box.y, t), w: mix(was.w, box.w, t), h: mix(was.h, box.h, t) } : box;
  };
  return {
    ...to,
    outside: at(to.outside, 'internet'),
    nodes: to.nodes.map(n => at(n, n.id)),
    rooms: to.rooms.map(r => {
      const room = at(r, `ns:${r.namespace.name}`);
      const inside = <T extends Box>(b: T) => ({ ...b, x: b.x + room.x - r.x, y: b.y + room.y - r.y });
      return { ...room, services: r.services.map(inside), tiles: r.tiles.map(inside) };
    }),
    peers: to.peers.map(p => at(p, p.id, `ns:${p.namespace}`)),
    groups: [],
    lines: []
  };
}
