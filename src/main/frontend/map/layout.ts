import type { Gateway, NamespaceSummary, Overview, WorkloadName } from '../types';

export const TILE_W = 188;
export const TILE_H = 116;
export const TILE_GAP = 32;
export const LANE = 10;
const PAD = 20;
const PAD_BOTTOM = 44;
export const HEAD = 152;
const CORRIDOR = 80;
const MIN_ROOM = 340;
const BARE_ROOM = 280;
const MAX_COLUMNS = 3;
export const MAX_TILES = 18;

export interface Box { x: number; y: number; w: number; h: number }
export interface TileBox extends Box { workload: WorkloadName }
export interface RoomBox extends Box {
  namespace: NamespaceSummary;
  tiles: TileBox[];
  hidden: number;
  /** y of the corridors above and below the row this room stands in */
  above: number;
  below: number;
}
export interface GatewayBox extends Box { gateway: Gateway }

export interface Floor {
  internet: Box;
  gateways: GatewayBox[];
  rooms: RoomBox[];
  /** x of the rightmost vertical line left of the rooms; further ones run to its left */
  trunk: number;
  /** y of the lane along which traffic returns to the internet */
  exitLane: number;
  bounds: Box;
}

function room(namespace: NamespaceSummary, workloads: boolean): RoomBox {
  if (!workloads) {
    // A namespace on its own needs no more than its heading.
    return { namespace, tiles: [], hidden: 0, x: 0, y: 0, w: BARE_ROOM, h: HEAD + 12, above: 0, below: 0 };
  }
  const shown = Math.min(namespace.workloads.length, MAX_TILES);
  const columns = Math.min(MAX_COLUMNS, Math.max(1, Math.ceil(Math.sqrt(shown))));
  const rows = Math.ceil(shown / columns);
  const w = Math.max(MIN_ROOM, 2 * PAD + columns * TILE_W + (columns - 1) * TILE_GAP);
  const h = HEAD + PAD_BOTTOM + rows * TILE_H + Math.max(0, rows - 1) * TILE_GAP;
  return { namespace, tiles: [], hidden: namespace.workloads.length - shown, x: 0, y: 0, w, h, above: 0, below: 0 };
}

function placeTiles(box: RoomBox): void {
  const columns = Math.max(1, Math.floor((box.w - 2 * PAD + TILE_GAP) / (TILE_W + TILE_GAP)));
  box.tiles = box.namespace.workloads.slice(0, MAX_TILES).map((workload, i) => ({
    workload,
    x: box.x + PAD + (i % columns) * (TILE_W + TILE_GAP),
    y: box.y + HEAD + Math.floor(i / columns) * (TILE_H + TILE_GAP),
    w: TILE_W,
    h: TILE_H
  }));
}

/** Sets the rooms in rows no wider than the shelf and returns the extent they take. */
function shelve(rooms: RoomBox[], left: number, shelf: number): { right: number; bottom: number } {
  let x = 0;
  let y = CORRIDOR;
  let row: RoomBox[] = [];
  let right = left;
  const closeRow = () => {
    const height = Math.max(0, ...row.map(r => r.h));
    for (const r of row) {
      r.above = y - CORRIDOR / 2;
      r.below = y + height + CORRIDOR / 2;
    }
    y += height + CORRIDOR;
    row = [];
    x = 0;
  };
  for (const box of rooms) {
    if (row.length > 0 && x + box.w > shelf) closeRow();
    box.x = left + x;
    box.y = y;
    x += box.w + CORRIDOR;
    right = Math.max(right, box.x + box.w);
    row.push(box);
  }
  closeRow();
  return { right, bottom: y - CORRIDOR };
}

/**
 * Rooms in rows, reachable ones first so that the ways in from the gateways are short. The row width
 * is the one that lets the whole plan be drawn largest in a viewport of the given shape.
 *
 * @param trunks how many separate vertical lines have to run left of the rooms
 * @param workloads whether rooms show what is in them
 */
export function layout(overview: Overview, namespaces: NamespaceSummary[], aspect: number, trunks: number,
                       workloads = true): Floor {
  const linked = new Set(overview.links.flatMap(l => [l.from, l.to]));
  const rank = (n: NamespaceSummary) => (n.internetIn ? 0 : linked.has(`ns:${n.name}`) ? 1 : 2);
  const rooms = [...namespaces].sort((a, b) => rank(a) - rank(b) || a.name.localeCompare(b.name)).map(n => room(n, workloads));

  const gatewayX = 190;
  const gatewayW = 220;
  const trunk = gatewayX + gatewayW + 40 + Math.max(1, trunks) * LANE;
  const left = trunk + 30;
  const gateways = overview.gateways.map((gateway, i) => ({ gateway, x: gatewayX, y: CORRIDOR + i * 132, w: gatewayW, h: 100 }));
  const gatewaysBottom = Math.max(0, ...gateways.map(g => g.y + g.h));

  const widest = Math.max(...rooms.map(r => r.w));
  const total = rooms.reduce((sum, r) => sum + r.w + CORRIDOR, 0);
  let shelf = widest;
  let best = 0;
  for (let i = 0; i <= 40; i++) {
    const candidate = widest + ((total - widest) * i) / 40;
    const extent = shelve(rooms, left, candidate);
    const scale = Math.min((aspect * 1000) / (extent.right + 40), 1000 / (Math.max(extent.bottom, gatewaysBottom) + 100));
    if (scale > best * 1.01) {
      best = scale;
      shelf = candidate;
    }
  }
  const extent = shelve(rooms, left, shelf);
  if (workloads) rooms.forEach(placeTiles);

  const contentBottom = Math.max(extent.bottom, gatewaysBottom, 420);
  const exitLane = contentBottom + 56;
  const internet = { x: 0, y: CORRIDOR, w: 130, h: contentBottom - CORRIDOR };
  return { internet, gateways, rooms, trunk, exitLane, bounds: { x: -10, y: 30, w: extent.right + 30, h: exitLane + 2 * LANE - 30 } };
}
