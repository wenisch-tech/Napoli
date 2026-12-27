import { DoubleSide, Mesh, MeshBasicMaterial, OrthographicCamera, Scene, WebGLRenderer } from 'three';
import { Cloud, DoorOpen, Maximize, Minus, Plus } from 'lucide';
import { h, icon, replace } from '../dom';
import { kindIcon } from '../icons';
import { podId, workloadOf } from '../ids';
import { mark, STATE_LABEL } from '../states';
import { around, describe, tagText, type Trace, waysIn } from '../trace';
import type { Link, NamespaceDetail, Overview, State, Workload } from '../types';
import { Batch, type Point } from './batch';
import type { FloorRoute } from './iso';
import { beside, connector } from './curve';
import { animate, marks, reducedMotion } from './flow';
import { type Box, type Floor, HEAD, LANE, layout, type RoomBox, TILE_GAP, type TileBox } from './layout';
import { faded, type Palette, palette, QUIET_ABOVE, stateColor } from './palette';

export interface MapHandlers {
  /** An item was chosen; null when the empty floor was. */
  select(id: string | null): void;
  /** One line can stand for several connections; all of them are passed on. */
  explain(links: Link[]): void;
  /** The pointer or keyboard rests on an item, or has left it. */
  hover(id: string | null): void;
  /** The pointer rests on a line, at this place on the screen; null when it has left. */
  lineHover(links: Link[] | null, x?: number, y?: number): void;
  detail(namespace: string): Promise<NamespaceDetail>;
}

interface Route { link: Link; points: Point[] }

const DOOR = 36;
const NEAR = 1.35;
/** Below this the connections inside a room would cross its heading. */
const INNER = 1;
const FAR = 0.36;
/** Below this there is room for a name only. */
const TINY = 0.16;
/** Between the marks on a line, and how fast they go, in pixels on screen. */
const SPACING = 64;
const SPEED = 36;
/** No more marks than this, whatever the size of the cluster. */
const MARKS = 4000;

const keyOf = (link: Link) => `${link.from} ${link.to} ${link.state}`;

export class MapView {
  private readonly renderer: WebGLRenderer;
  private readonly scene = new Scene();
  private readonly camera = new OrthographicCamera(0, 1, 0, -1, -100, 100);
  private readonly mesh: Mesh;
  private readonly labels = h('div', { class: 'map-labels' });
  private readonly surface = h('div', { class: 'map-surface', tabindex: '0', 'aria-label': 'Cluster floor plan. Arrow keys move, plus and minus zoom, 0 shows everything.' });

  private floor: Floor | null = null;
  private overview: Overview | null = null;
  private routes: Route[] = [];
  private innerRoutes: Route[] = [];
  private details = new Map<string, NamespaceDetail>();
  private loading = new Set<string>();
  /** Keys of the connections under the pointer. */
  private hovered = new Set<string>();
  /** The lines marks travel along, as last painted. */
  private flows: { points: Point[]; color: string }[] = [];
  private readonly moving: Mesh;
  private matches: Set<string> | null = null;
  private trace: Trace | null = null;
  /** While the picture is narrowed to the trace: what is left of it. */
  private left: ((id: string) => boolean) | null = null;
  private readonly readout = h('p', { class: 'readout', role: 'status', hidden: true });
  private was: string | null = null;
  private selected: string | null = null;
  private found = new Set<string>();
  /** The curves of the traced item, so that they can be pointed at like other lines. */
  private curves: Route[] = [];
  private scale = 1;
  /** A fit asked for while hidden happens when the map is next shown. */
  private unfitted = false;
  /** Shape of the viewport when last visible; the plan is laid out again while the map is hidden. */
  private aspect = 8 / 7;
  private center: Point = [0, 0];
  private pointers = new Map<number, Point>();
  private dragged = false;
  private frame = 0;
  private colors = palette();

  constructor(private readonly host: HTMLElement, private readonly handlers: MapHandlers) {
    this.renderer = new WebGLRenderer({ antialias: true, alpha: true });
    this.renderer.setPixelRatio(window.devicePixelRatio);
    this.renderer.domElement.setAttribute('aria-hidden', 'true');
    this.mesh = new Mesh(new Batch().build(), new MeshBasicMaterial({ vertexColors: true, side: DoubleSide }));
    this.mesh.frustumCulled = false;
    this.moving = new Mesh(new Batch().build(), this.mesh.material);
    this.moving.frustumCulled = false;
    this.scene.add(this.mesh, this.moving);
    animate(seconds => {
      if (!this.host.clientWidth || !this.flows.length) return;
      this.paintMarks(seconds);
      this.renderer.render(this.scene, this.camera);
    });

    const control = (label: string, symbol: typeof Plus, run: () => void) =>
      h('button', { type: 'button', class: 'icon-button', 'aria-label': label, title: label, onclick: run }, icon(symbol));
    this.surface.append(this.renderer.domElement, this.labels);
    host.append(this.surface, h('div', { class: 'map-zoom' },
      control('Zoom in', Plus, () => this.zoomBy(1.3)),
      control('Zoom out', Minus, () => this.zoomBy(1 / 1.3)),
      control('Show everything', Maximize, () => this.fit())), this.readout);

    this.listen();
    new ResizeObserver(() => this.resize()).observe(host);
    window.addEventListener('napoli:theme', () => {
      this.colors = palette();
      this.draw();
    });
  }

  /** The floor plan as last laid out, which the layered view shares. */
  get plan(): Floor | null {
    return this.floor;
  }

  /** The connections between rooms and gateways, as routed over that plan. */
  get lines(): FloorRoute[] {
    return this.routes;
  }

  show(overview: Overview, includeSystem: boolean, fit: boolean, workloads = true): void {
    const namespaces = overview.namespaces.filter(n => includeSystem || !n.system);
    this.overview = overview;
    this.details.clear();
    this.loading.clear();
    this.innerRoutes = [];
    this.hovered.clear();
    this.trace = null;
    this.left = null;
    this.readout.hidden = true;
    if (namespaces.length === 0) {
      this.floor = null;
      replace(this.labels);
      this.draw();
      return;
    }
    const trunks = new Set(overview.links.filter(l => l.from !== 'internet').map(l => `${l.to} ${l.state}`)).size;
    const room = this.host.clientWidth ? this.host : this.host.parentElement;
    if (room?.clientWidth && room.clientHeight) this.aspect = room.clientWidth / room.clientHeight;
    this.floor = layout(overview, namespaces, this.aspect, trunks, workloads);
    this.routes = this.route(overview, this.floor);
    this.buildLabels();
    this.resize();
    if (fit) this.fit();
    else this.apply();
  }

  /** Dims the rooms that are not in the set; null shows all of them equally. */
  highlight(matches: Set<string> | null): void {
    this.matches = matches;
    this.markLabels();
    this.draw();
  }

  /** Marks the item the person last looked at, so they keep their bearings on the way back. */
  remember(id: string | null): void {
    this.was = id;
    this.markLabels();
  }

  /** Marks the items the search named. */
  mark(found: Set<string>): void {
    this.found = found;
    this.markLabels();
  }

  /** Marks the chosen item; with reveal, brings it into view if it is off screen. */
  select(id: string | null, reveal = false): void {
    this.selected = id;
    this.markLabels();
    if (id && reveal) this.reveal(id);
  }

  private there(id: string): boolean {
    return !this.left || this.left(id);
  }

  /**
   * Draws the connections of one item over the plan. Everything else is quietened, or with `only`,
   * not drawn at all.
   */
  showTrace(trace: Trace | null, only = false): void {
    this.trace = trace && this.boxOf(trace.id) ? trace : null;
    this.left = only && this.trace ? around(this.trace) : null;
    this.markLabels();
    this.readout.hidden = !this.trace;
    if (this.trace) {
      const hidden = [...this.trace.peers.keys()].filter(id => !this.boxOf(id)).length;
      this.readout.textContent = describe(this.trace, hidden);
    }
    this.draw();
  }

  /** Where an item stands on the floor; a workload too many to draw stands for its room. */
  private boxOf(id: string): Box | null {
    const floor = this.floor;
    if (!floor) return null;
    if (id === 'internet') return floor.internet;
    if (id.startsWith('gw:')) return floor.gateways.find(g => g.gateway.id === id) ?? null;
    if (id.startsWith('ns:')) return floor.rooms.find(r => r.namespace.name === id.slice(3)) ?? null;
    const room = floor.rooms.find(r => r.namespace.name === id.slice(2).split('/')[0]);
    return room?.tiles.find(t => t.workload.id === id) ?? room ?? null;
  }

  /** The item under a point of the floor: a workload before its room. */
  private nodeAt([x, y]: Point): string | null {
    const floor = this.floor;
    if (!floor) return null;
    const inside = (b: Box) => x >= b.x && x <= b.x + b.w && y >= b.y && y <= b.y + b.h;
    // What is not drawn is empty floor.
    const room = floor.rooms.find(r => inside(r) && this.there(`ns:${r.namespace.name}`));
    if (room) return room.tiles.find(t => inside(t) && this.there(t.workload.id))?.workload.id ?? `ns:${room.namespace.name}`;
    return floor.gateways.find(g => inside(g) && this.there(g.gateway.id))?.gateway.id
      ?? (inside(floor.internet) && this.there('internet') ? 'internet' : null);
  }

  private markLabels(): void {
    const trace = this.trace;
    // Rooms that hold the traced item or one of its peers stay readable.
    const involved = new Set<string>();
    if (trace) {
      for (const id of [trace.id, ...trace.peers.keys()]) {
        if (id.startsWith('ns:')) involved.add(id.slice(3));
        else if (id.startsWith('w:')) involved.add(id.slice(2).split('/')[0]!);
      }
    }
    for (const label of this.labels.querySelectorAll<HTMLElement>('.label')) {
      const namespace = label.dataset.ns;
      const id = label.dataset.id!;
      const peer = trace?.peers.get(id);
      const traced = id === trace?.id;
      const roomHead = id.startsWith('ns:');
      const quiet = !!trace && !traced && !peer && !(roomHead && involved.has(namespace!))
        && !(namespace && (trace.id === `ns:${namespace}` || trace.peers.has(`ns:${namespace}`)));
      label.hidden = !this.there(id);
      // Narrowed, whatever is still drawn belongs to the selection.
      label.classList.toggle('dim', !this.left && (quiet || (!trace && !!namespace && !!this.matches && !this.matches.has(namespace))));
      label.classList.toggle('was', id === this.was);
      label.classList.toggle('traced', traced);
      label.classList.toggle('selected', id === this.selected);
      label.classList.toggle('found', this.found.has(id));
      label.querySelector(':scope > .tag')?.remove();
      if (peer) label.append(h('span', { class: 'tag' }, tagText(peer)));
    }
    for (const pod of this.labels.querySelectorAll<HTMLElement>('[data-pod]')) {
      pod.classList.toggle('selected', pod.dataset.pod === this.selected);
    }
  }

  /** Moves to an item that is off screen, without changing the zoom. */
  private reveal(id: string): void {
    const box = this.boxOf(workloadOf(id));
    if (!box) return;
    const x = box.x + box.w / 2;
    const y = box.y + box.h / 2;
    const offX = Math.abs(x - this.center[0]) > this.host.clientWidth / this.scale / 2 - 40;
    const offY = Math.abs(y - this.center[1]) > this.host.clientHeight / this.scale / 2 - 40;
    if (offX || offY) {
      this.center = [x, y];
      this.apply();
    }
  }

  fit(): void {
    const width = this.host.clientWidth;
    const tall = this.host.clientHeight;
    if (!this.floor || width === 0 || tall === 0) {
      this.unfitted = true;
      return;
    }
    this.unfitted = false;
    const { x, y, w, h: height } = this.floor.bounds;
    // The legend lies over the bottom edge, what names the selection and the options over the top one.
    const below = 52;
    const above = 44;
    this.scale = Math.min(1, (width - 32) / w, (tall - above - below) / height);
    this.center = [x + w / 2, y + height / 2 + (below - above) / 2 / this.scale];
    this.apply();
  }

  // ---- routing --------------------------------------------------------------------------

  private doorIn(room: RoomBox): Point { return [room.x + room.w - 58, room.y]; }
  private doorOut(room: RoomBox): Point { return [room.x + 58, room.y + room.h]; }

  /**
   * Connections run in corridors, in through the top wall and out through the bottom one. Those with
   * the same destination and verdict share one line.
   */
  private route(overview: Overview, floor: Floor): Route[] {
    const rooms = new Map(floor.rooms.map(r => [`ns:${r.namespace.name}`, r]));
    const gates = new Map(floor.gateways.map(g => [g.gateway.id, g]));
    const trunks = new Map<string, number>();
    const corridors = new Map<number, Map<string, number>>();
    const trunkX = (key: string) => {
      if (!trunks.has(key)) trunks.set(key, trunks.size);
      return floor.trunk - trunks.get(key)! * LANE;
    };
    const corridorY = (base: number, key: string) => {
      const used = corridors.get(base) ?? new Map<string, number>();
      corridors.set(base, used);
      if (!used.has(key)) used.set(key, used.size);
      const n = used.get(key)! % 7;
      return base + (n % 2 ? (n + 1) / 2 : -n / 2) * LANE;
    };
    const routes: Route[] = [];
    for (const link of overview.links) {
      let points: Point[] | null = null;
      const key = `${link.to} ${link.state}`;
      const fromRoom = rooms.get(link.from);
      const toRoom = rooms.get(link.to);
      const fromGate = gates.get(link.from);
      const toGate = gates.get(link.to);
      if (link.from === 'internet' && toGate) {
        const y = toGate.y + toGate.h / 2;
        points = [[floor.internet.x + floor.internet.w, y], [toGate.x, y]];
      } else if (fromGate && toRoom) {
        const y = fromGate.y + fromGate.h / 2;
        const [dx, dy] = this.doorIn(toRoom);
        const trunk = trunkX(key);
        const corridor = corridorY(toRoom.above, key);
        points = [[fromGate.x + fromGate.w, y], [trunk, y], [trunk, corridor], [dx, corridor], [dx, dy]];
      } else if (fromRoom && link.to === 'internet') {
        const [dx, dy] = this.doorOut(fromRoom);
        const corridor = corridorY(fromRoom.below, key);
        const trunk = trunkX(key);
        const exit = floor.internet.x + floor.internet.w / 2 + (link.state === 'ALLOWED' ? -LANE : LANE);
        const lane = floor.exitLane + (link.state === 'ALLOWED' ? LANE : -LANE);
        points = [[dx, dy], [dx, corridor], [trunk, corridor], [trunk, lane], [exit, lane],
          [exit, floor.internet.y + floor.internet.h]];
      } else if (fromRoom && toRoom) {
        const [sx, sy] = this.doorOut(fromRoom);
        const [tx, ty] = this.doorIn(toRoom);
        const above = corridorY(toRoom.above, key);
        // The corridor below one row is the corridor above the next.
        if (fromRoom.below === toRoom.above) {
          points = [[sx, sy], [sx, above], [tx, above], [tx, ty]];
        } else {
          const below = corridorY(fromRoom.below, key);
          const trunk = trunkX(key);
          points = [[sx, sy], [sx, below], [trunk, below], [trunk, above], [tx, above], [tx, ty]];
        }
      }
      if (points) routes.push({ link, points });
    }
    return routes;
  }

  /** Connections between the workloads of one room, running in the gaps between them. */
  private inner(room: RoomBox, detail: NamespaceDetail): Route[] {
    const tiles = new Map(room.tiles.map(t => [t.workload.id, t]));
    let index = 0;
    return detail.links.flatMap(link => {
      const from = tiles.get(link.from);
      const to = tiles.get(link.to);
      if (!from || !to) return [];
      const shift = ((index++ % 7) - 3) * 4;
      const sx = from.x + from.w / 2 + 40 + shift;
      const tx = to.x + to.w / 2 - 40 + shift;
      const below = from.y + from.h + TILE_GAP / 2 + shift / 2;
      const above = to.y - TILE_GAP / 2 + shift / 2;
      const gutter = to.x - TILE_GAP / 2 + shift;
      const points: Point[] = Math.abs(below - above) < 20
        ? [[sx, from.y + from.h], [sx, below], [tx, below], [tx, to.y]]
        : [[sx, from.y + from.h], [sx, below], [gutter, below], [gutter, above], [tx, above], [tx, to.y]];
      return [{ link, points }];
    });
  }

  // ---- drawing --------------------------------------------------------------------------

  private draw(): void {
    cancelAnimationFrame(this.frame);
    this.frame = requestAnimationFrame(() => {
      const batch = new Batch();
      this.flows = [];
      if (this.floor) this.paint(batch, this.floor);
      this.mesh.geometry.dispose();
      this.mesh.geometry = batch.build();
      this.paintMarks(performance.now() / 1000);
      this.renderer.render(this.scene, this.camera);
    });
  }

  /** Arrow-shaped marks along each line, pointing and moving towards the receiver. */
  private paintMarks(seconds: number): void {
    const batch = new Batch();
    const px = 1 / this.scale;
    const travelled = reducedMotion() ? 0 : seconds * SPEED * px;
    const size = 6 * px;
    let count = 0;
    for (const { points, color } of this.flows) {
      if (count > MARKS) break;
      marks(points.map(([x, y]) => [x, y, 0]), SPACING * px, travelled, 18 * px, ([x, y], [ux, uy]) => {
        count++;
        batch.triangle([x + ux * size, y + uy * size],
          [x - ux * size * 0.6 - uy * size * 0.75, y - uy * size * 0.6 + ux * size * 0.75],
          [x - ux * size * 0.6 + uy * size * 0.75, y - uy * size * 0.6 - ux * size * 0.75], color, 9);
      });
    }
    this.moving.geometry.dispose();
    this.moving.geometry = batch.build();
  }

  private paint(batch: Batch, floor: Floor): void {
    const c = this.colors;
    const px = 1 / this.scale;

    const { internet } = floor;
    if (this.there('internet')) batch.rect(internet.x, internet.y, internet.w, internet.h, c.outside, 0);
    for (const g of floor.gateways) {
      if (!this.there(g.gateway.id)) continue;
      batch.rect(g.x, g.y, g.w, g.h, c.gate, 0);
      this.outline(batch, g, Math.max(2, 1.5 * px), c.wall, 1);
    }

    const incoming = new Set(this.routes.map(r => r.link.to));
    const outgoing = new Set(this.routes.map(r => r.link.from));
    for (const room of floor.rooms) {
      const id = `ns:${room.namespace.name}`;
      if (!this.there(id)) continue;
      batch.rect(room.x, room.y, room.w, room.h, c.room, 0);
      if (room.namespace.incomplete) this.hatch(batch, room, c.hatch, Math.max(1, px), 0.5);
      this.walls(batch, room, incoming.has(id), outgoing.has(id), px);
      for (const tile of room.tiles) {
        if (!this.there(tile.workload.id)) continue;
        batch.rect(tile.x, tile.y, tile.w, tile.h, c.tile, 2);
      }
    }

    if (this.trace) {
      this.paintTrace(batch, this.trace, px);
      return;
    }
    const routes = this.drawn();
    for (const route of routes) {
      const emphasised = this.hovered.has(keyOf(route.link));
      const fade = emphasised ? 0 : this.hovered.size > 0 ? 0.8 : routes.length > QUIET_ABOVE ? 0.55 : 0;
      this.stroke(batch, route, px, emphasised ? 1.8 : 1, fade);
      if (emphasised || this.hovered.size === 0) {
        const color = this.color(route.link.state);
        this.flows.push({ points: route.points, color: fade ? faded(this.colors, color, fade) : color });
      }
    }
  }

  /** The hop from the internet to the gateways that lead to the traced item. */
  private paintWaysIn(batch: Batch, trace: Trace, px: number): void {
    const width = Math.max(3, 2.2 * px);
    for (const gateway of waysIn(trace)) {
      const to = this.boxOf(gateway);
      if (!to) continue;
      const points = connector(this.floor!.internet, to);
      const link: Link = { from: 'internet', to: gateway, state: 'ALLOWED', ports: '' };
      this.curves.push({ link, points });
      const emphasised = this.hovered.has(keyOf(link));
      const color = this.hovered.size && !emphasised ? faded(this.colors, this.color('ALLOWED'), 0.7) : this.color('ALLOWED');
      batch.flow(points, emphasised ? width * 1.8 : width, color, 7);
      this.arrow(batch, points[points.length - 3]!, points[points.length - 1]!, px, color, 8);
      if (emphasised || !this.hovered.size) this.flows.push({ points, color });
    }
  }

  private paintTrace(batch: Batch, trace: Trace, px: number): void {
    const own = this.boxOf(trace.id)!;
    this.curves = [];
    const width = Math.max(3, 2.2 * px);
    this.outline(batch, own, Math.max(4, 3 * px), this.colors.wall, 6);
    // Without it the internet would stand there with nothing to say why.
    if (this.left) this.paintWaysIn(batch, trace, px);
    for (const [id, peer] of trace.peers) {
      const other = this.boxOf(id);
      if (!other || other === own) continue;
      for (const [state, from, to, ends] of [[peer.in, other, own, [id, trace.id]], [peer.out, own, other, [trace.id, id]]] as const) {
        if (!state) continue;
        const straight = connector(from, to);
        const points = peer.in && peer.out ? beside(straight, Math.max(6, 5 * px)) : straight;
        const link = { from: ends[0], to: ends[1], state, ports: '' };
        this.curves.push({ link, points });
        const emphasised = this.hovered.has(keyOf(link));
        const color = this.hovered.size && !emphasised ? faded(this.colors, this.color(state), 0.7) : this.color(state);
        const thick = emphasised ? width * 1.8 : width;
        batch.flow(points, thick, color, emphasised ? 8 : 7, this.dash(state, thick, px));
        this.arrow(batch, points[points.length - 3]!, points[points.length - 1]!, px, color, 8);
        if (emphasised || !this.hovered.size) this.flows.push({ points, color });
      }
    }
  }

  private color(state: State): string {
    return stateColor(this.colors, state);
  }

  /** The connections on the floor at this zoom. */
  private drawn(): Route[] {
    return this.scale >= INNER ? [...this.routes, ...this.innerRoutes] : this.routes;
  }

  private dash(state: State, width: number, px: number): [number, number] | undefined {
    return state === 'LIMITED' ? [Math.max(12, 9 * px), Math.max(7, 5 * px)]
      : state === 'UNKNOWN' ? [width, width * 1.8] : undefined;
  }

  private arrow(batch: Batch, before: Point, tip: Point, px: number, color: string, z: number): void {
    const length = Math.hypot(tip[0] - before[0], tip[1] - before[1]) || 1;
    const ux = (tip[0] - before[0]) / length;
    const uy = (tip[1] - before[1]) / length;
    const size = Math.max(11, 8 * px);
    const base: Point = [tip[0] - ux * size, tip[1] - uy * size];
    batch.triangle(tip, [base[0] - uy * size * 0.6, base[1] + ux * size * 0.6],
      [base[0] + uy * size * 0.6, base[1] - ux * size * 0.6], color, z);
  }

  private stroke(batch: Batch, route: Route, px: number, weight: number, fade: number): void {
    const state = route.link.state;
    const color = fade ? faded(this.colors, this.color(state), fade) : this.color(state);
    const width = Math.max(2.5, 1.7 * px) * weight;
    const z = weight > 1 ? 5 : 4;
    batch.path(route.points, width, color, z, this.dash(state, width, px));
    this.arrow(batch, route.points[route.points.length - 2]!, route.points[route.points.length - 1]!, px, color, z);
  }

  private outline(batch: Batch, box: Box, width: number, color: string, z: number): void {
    const { x, y, w, h: height } = box;
    batch.path([[x, y], [x + w, y], [x + w, y + height], [x, y + height], [x, y]], width, color, z);
  }

  /** Heavy walls where incoming traffic is restricted, thin dashed ones where nothing is. */
  private walls(batch: Batch, room: RoomBox, doorIn: boolean, doorOut: boolean, px: number): void {
    const { ingress, egress } = room.namespace;
    const open = ingress === 'NONE' && egress === 'NONE';
    // Minimum widths on screen, capped so that walls never swallow a small room.
    const width = ingress === 'ALL' ? Math.min(28, Math.max(10, 4 * px))
      : open ? Math.min(10, Math.max(2, 1.2 * px)) : Math.min(14, Math.max(5, 2.5 * px));
    const name = room.namespace.name;
    const dim = this.trace
      ? ![this.trace.id, ...this.trace.peers.keys()].some(id => id === `ns:${name}` || id.startsWith(`w:${name}/`))
      : !!this.matches && !this.matches.has(name);
    const color = dim ? this.colors.hatch : open ? this.colors.wallSoft : this.colors.wall;
    const dash: [number, number] | undefined = open ? [Math.max(10, 7 * px), Math.max(8, 6 * px)] : undefined;
    const { x, y, w, h: height } = room;
    const right = x + w;
    const bottom = y + height;
    const [inX] = this.doorIn(room);
    const [outX] = this.doorOut(room);

    const top: Point[][] = doorIn
      ? [[[x, y], [inX - DOOR / 2, y]], [[inX + DOOR / 2, y], [right, y]]]
      : [[[x, y], [right, y]]];
    const low: Point[][] = doorOut
      ? [[[x, bottom], [outX - DOOR / 2, bottom]], [[outX + DOOR / 2, bottom], [right, bottom]]]
      : [[[x, bottom], [right, bottom]]];
    for (const side of [...top, ...low, [[x, y], [x, bottom]] as Point[], [[right, y], [right, bottom]] as Point[]]) {
      batch.path(side, width, color, 1, dash);
    }
    // The door leaf and its swing, as on a floor plan.
    if (doorIn && !open) this.door(batch, [inX - DOOR / 2, y], 1, px, color);
    if (doorOut && !open) this.door(batch, [outX - DOOR / 2, bottom], -1, px, color);
  }

  private door(batch: Batch, hinge: Point, direction: 1 | -1, px: number, color: string): void {
    const width = Math.max(1.5, px);
    const swing: Point[] = Array.from({ length: 9 }, (_, i) => {
      const angle = (i / 8) * (Math.PI / 2);
      return [hinge[0] + Math.cos(angle) * DOOR, hinge[1] + Math.sin(angle) * DOOR * direction];
    });
    batch.path([hinge, [hinge[0], hinge[1] + DOOR * direction]], width * 1.6, color, 3);
    batch.path(swing, width, this.colors.wallSoft, 3);
  }

  private hatch(batch: Batch, box: Box, color: string, width: number, z: number): void {
    const { x, y, w, h: height } = box;
    for (let d = 24; d < w + height; d += 24) {
      const from: Point = d <= w ? [x + d, y] : [x + w, y + d - w];
      const to: Point = d <= height ? [x, y + d] : [x + d - height, y + height];
      batch.segment(from, to, width, color, z);
    }
  }

  // ---- labels ---------------------------------------------------------------------------

  private place(element: HTMLElement, box: Box): HTMLElement {
    element.style.left = `${box.x}px`;
    element.style.top = `${box.y}px`;
    element.style.width = `${box.w}px`;
    element.style.height = `${box.h}px`;
    return element;
  }

  private buildLabels(): void {
    const floor = this.floor!;
    const open = (id: string) => (event: Event) => {
      if (this.dragged) return;
      // A pod listed inside a workload is chosen on its own.
      this.handlers.select((event.target as Element).closest<HTMLElement>('[data-pod]')?.dataset.pod ?? id);
    };
    const internet = this.place(h('button', { type: 'button', class: 'label internet', 'data-id': 'internet', onclick: open('internet') },
      icon(Cloud), h('span', { class: 'title' }, 'Internet')), floor.internet);
    const gateways = floor.gateways.map(g => {
      // A published service is named "namespace/service"; the service name leads.
      const [namespace, service] = g.gateway.id.startsWith('gw:svc:') ? g.gateway.name.split('/') : [];
      const under = g.gateway.hosts.length
        ? g.gateway.hosts[0] + (g.gateway.hosts.length > 1 ? ` +${g.gateway.hosts.length - 1}` : '')
        : namespace ? `in ${namespace}` : g.gateway.kind;
      return this.place(
        h('button', { type: 'button', class: 'label gateway', 'data-id': g.gateway.id,
          title: [g.gateway.name, ...g.gateway.hosts].join('\n'), onclick: open(g.gateway.id) },
          h('span', { class: 'title' }, icon(DoorOpen), service ?? g.gateway.name),
          h('span', { class: 'sub' }, under)), g);
    });

    const rooms = floor.rooms.flatMap(room => {
      const n = room.namespace;
      const way = (label: string, state: State | null, absent: string) => h('span', { class: 'way' },
        label, state ? mark(state, `${label}: ${STATE_LABEL[state]}`) : null,
        h('span', { class: state ? `state-${state.toLowerCase()}` : 'muted' }, state ? STATE_LABEL[state] : absent));
      const header = this.place(
        h('button', { type: 'button', class: 'label room-head', 'data-id': `ns:${n.name}`, 'data-ns': n.name, onclick: open(`ns:${n.name}`) },
          h('span', { class: 'title' }, n.name),
          h('span', { class: 'sub' }, `${n.workloads.length} ${n.workloads.length === 1 ? 'workload' : 'workloads'}, ${n.pods} ${n.pods === 1 ? 'pod' : 'pods'}`,
            room.hidden > 0 ? `, ${room.hidden} not drawn` : ''),
          h('span', { class: 'ways' },
            way('From internet', n.internetIn, 'Not exposed'),
            way('To internet', n.workloads.length ? n.internetOut : null, 'No pods'))),
        { x: room.x, y: room.y, w: room.w, h: HEAD });
      const tiles = room.tiles.map(tile => this.tileLabel(tile, n.name, open(tile.workload.id)));
      return [header, ...tiles];
    });

    replace(this.labels, internet, gateways, rooms);
    this.markLabels();
  }

  private tileLabel(tile: TileBox, namespace: string, open: (event: Event) => void): HTMLElement {
    return this.place(
      h('button', { type: 'button', class: 'label tile', 'data-id': tile.workload.id, 'data-ns': namespace, title: `${tile.workload.kind} ${tile.workload.name}`, onclick: open },
        h('span', { class: 'title' }, kindIcon(tile.workload.kind, false), tile.workload.name),
        h('span', { class: 'sub kind' }, tile.workload.kind)), tile);
  }

  private fillTiles(room: RoomBox, detail: NamespaceDetail): void {
    for (const tile of room.tiles) {
      const workload: Workload | undefined = detail.workloads.find(w => w.id === tile.workload.id);
      const element = this.labels.querySelector<HTMLElement>(`.tile[data-id="${CSS.escape(tile.workload.id)}"]`);
      if (!workload || !element) continue;
      const services = detail.services.filter(s => s.workloads.includes(workload.id));
      element.append(h('span', { class: 'near' },
        services.slice(0, 2).map(s => h('span', { class: 'line' }, `svc ${s.name}: ${s.ports[0] ?? 'no ports'}`)),
        workload.pods.slice(0, services.length ? 2 : 3).map(p => h('span', { class: 'line pod', 'data-pod': podId(workload.id, p.name), title: p.name },
          kindIcon('Pod'), h('span', { class: p.ready ? 'dot ready' : 'dot', title: p.ready ? 'Ready' : 'Not ready' }),
          `${p.ips[0] ?? 'no address'}  ${p.name.slice(-11)}`)),
        workload.pods.length > (services.length ? 2 : 3) && h('span', { class: 'line' }, `+${workload.pods.length - (services.length ? 2 : 3)} more pods`)));
    }
  }

  /** When zoomed in, loads services and pods for the rooms on screen. */
  private loadVisible(): void {
    if (!this.floor || this.scale < NEAR) return;
    const halfW = this.host.clientWidth / this.scale / 2;
    const halfH = this.host.clientHeight / this.scale / 2;
    for (const room of this.floor.rooms) {
      const name = room.namespace.name;
      const visible = room.x < this.center[0] + halfW && room.x + room.w > this.center[0] - halfW
        && room.y < this.center[1] + halfH && room.y + room.h > this.center[1] - halfH;
      if (!visible || this.details.has(name) || this.loading.has(name) || room.tiles.length === 0) continue;
      this.loading.add(name);
      const overview = this.overview;
      this.handlers.detail(name).then(detail => {
        if (overview !== this.overview) return;
        this.details.set(name, detail);
        this.innerRoutes.push(...this.inner(room, detail));
        this.fillTiles(room, detail);
        this.markLabels();
        this.draw();
      }).catch(() => undefined).finally(() => this.loading.delete(name));
    }
  }

  // ---- camera and input -----------------------------------------------------------------

  private resize(): void {
    const width = this.host.clientWidth;
    const height = this.host.clientHeight;
    if (width === 0 || height === 0) return;
    this.renderer.setSize(width, height);
    if (this.unfitted) this.fit();
    else this.apply();
  }

  private apply(): void {
    const width = this.host.clientWidth;
    const height = this.host.clientHeight;
    const [x, y] = this.center;
    const halfW = width / this.scale / 2;
    const halfH = height / this.scale / 2;
    Object.assign(this.camera, { left: x - halfW, right: x + halfW, top: -y + halfH, bottom: -y - halfH });
    this.camera.updateProjectionMatrix();
    this.labels.style.transform = `translate(${width / 2 - x * this.scale}px, ${height / 2 - y * this.scale}px) scale(${this.scale})`;
    this.labels.style.setProperty('--inv', String(1 / this.scale));
    this.labels.dataset.lod = this.scale >= NEAR ? 'near' : this.scale < TINY ? 'tiny' : this.scale < FAR ? 'far' : 'mid';
    this.draw();
    this.loadVisible();
  }

  private world(clientX: number, clientY: number): Point {
    const rect = this.surface.getBoundingClientRect();
    return [this.center[0] + (clientX - rect.left - rect.width / 2) / this.scale,
      this.center[1] + (clientY - rect.top - rect.height / 2) / this.scale];
  }

  private zoomBy(factor: number, clientX?: number, clientY?: number): void {
    const rect = this.surface.getBoundingClientRect();
    const px = clientX ?? rect.left + rect.width / 2;
    const py = clientY ?? rect.top + rect.height / 2;
    const before = this.world(px, py);
    this.scale = Math.min(2.2, Math.max(0.12, this.scale * factor));
    const after = this.world(px, py);
    this.center = [this.center[0] + before[0] - after[0], this.center[1] + before[1] - after[1]];
    this.apply();
  }

  /** The connections drawn under the pointer: several when they share the line. */
  private pick(point: Point): Route[] {
    const near: { route: Route; distance: number }[] = [];
    // Curves can be pointed at only while they belong to the selection; a hovered item's vanish with the pointer.
    const lines = !this.trace ? this.drawn()
      : this.selected && this.trace.id === workloadOf(this.selected) ? this.curves : [];
    for (const route of lines) {
      let distance = Infinity;
      for (let i = 1; i < route.points.length; i++) {
        const [ax, ay] = route.points[i - 1]!;
        const [bx, by] = route.points[i]!;
        const length = (bx - ax) ** 2 + (by - ay) ** 2;
        const t = length === 0 ? 0 : Math.max(0, Math.min(1, ((point[0] - ax) * (bx - ax) + (point[1] - ay) * (by - ay)) / length));
        distance = Math.min(distance, Math.hypot(point[0] - ax - t * (bx - ax), point[1] - ay - t * (by - ay)));
      }
      if (distance < 7 / this.scale) near.push({ route, distance });
    }
    const closest = Math.min(...near.map(n => n.distance));
    return near.filter(n => n.distance <= closest + 1 / this.scale).map(n => n.route);
  }

  /** Brings out the lines under the pointer. */
  private emphasise(keys: string[]): void {
    if (keys.length === this.hovered.size && keys.every(k => this.hovered.has(k))) return;
    this.hovered = new Set(keys);
    this.draw();
  }

  private listen(): void {
    const surface = this.surface;
    surface.addEventListener('wheel', event => {
      event.preventDefault();
      this.zoomBy(Math.exp(-event.deltaY * (event.ctrlKey ? 0.01 : 0.0015)), event.clientX, event.clientY);
    }, { passive: false });

    surface.addEventListener('pointerdown', event => {
      this.pointers.set(event.pointerId, [event.clientX, event.clientY]);
      this.dragged = false;
    });
    surface.addEventListener('pointermove', event => {
      const previous = this.pointers.get(event.pointerId);
      if (!previous) {
        const at = this.world(event.clientX, event.clientY);
        const node = this.nodeAt(at);
        // A line wins over the room it crosses, but a workload, gateway or the internet wins over a line.
        const roomOnly = !node || node.startsWith('ns:');
        const routes = roomOnly ? this.pick(at) : [];
        this.handlers.hover(routes.length ? null : node);
        this.handlers.lineHover(routes.length ? routes.map(r => r.link) : null, event.clientX, event.clientY);
        surface.style.cursor = routes.length || node ? 'pointer' : '';
        this.emphasise(routes.map(r => keyOf(r.link)));
        return;
      }
      const dx = event.clientX - previous[0];
      const dy = event.clientY - previous[1];
      if (!this.dragged && Math.hypot(dx, dy) < 4) return;
      if (!this.dragged) surface.setPointerCapture(event.pointerId);
      this.dragged = true;
      this.handlers.lineHover(null);
      this.pointers.set(event.pointerId, [event.clientX, event.clientY]);
      const others = [...this.pointers.entries()].filter(([id]) => id !== event.pointerId);
      if (others.length > 0) {
        const [ox, oy] = others[0]![1];
        const was = Math.hypot(previous[0] - ox, previous[1] - oy);
        const is = Math.hypot(event.clientX - ox, event.clientY - oy);
        if (was > 0) this.zoomBy(is / was, (event.clientX + ox) / 2, (event.clientY + oy) / 2);
        return;
      }
      this.center = [this.center[0] - dx / this.scale, this.center[1] - dy / this.scale];
      this.apply();
    });
    const release = (event: PointerEvent) => this.pointers.delete(event.pointerId);
    surface.addEventListener('pointerup', release);
    surface.addEventListener('pointercancel', release);
    surface.addEventListener('pointerleave', () => {
      this.handlers.hover(null);
      this.handlers.lineHover(null);
      this.emphasise([]);
    });
    surface.addEventListener('click', event => {
      if (this.dragged || (event.target as HTMLElement).closest('.label')) return;
      const at = this.world(event.clientX, event.clientY);
      const node = this.nodeAt(at);
      const routes = !node || node.startsWith('ns:') ? this.pick(at) : [];
      if (routes.length) this.handlers.explain(routes.map(r => r.link));
      else this.handlers.select(node);
    });
    // Keyboard users get the same highlighting as they move through the items.
    this.labels.addEventListener('focusin', event => {
      const element = event.target as HTMLElement;
      if (element.matches(':focus-visible')) this.handlers.hover(element.dataset.id ?? null);
    });
    this.labels.addEventListener('focusout', () => this.handlers.hover(null));
    surface.addEventListener('keydown', event => {
      const step = 80 / this.scale;
      const moves: Record<string, Point> = { ArrowLeft: [-step, 0], ArrowRight: [step, 0], ArrowUp: [0, -step], ArrowDown: [0, step] };
      if (moves[event.key]) {
        this.center = [this.center[0] + moves[event.key]![0], this.center[1] + moves[event.key]![1]];
        this.apply();
      } else if (event.key === '+' || event.key === '=') this.zoomBy(1.3);
      else if (event.key === '-') this.zoomBy(1 / 1.3);
      else if (event.key === '0') this.fit();
      else return;
      event.preventDefault();
    });
    // Keyboard focus on a label off screen brings it into view without the browser scrolling.
    this.labels.addEventListener('focusin', event => {
      const element = event.target as HTMLElement;
      if (!element.matches(':focus-visible')) return;
      const x = element.offsetLeft + element.offsetWidth / 2;
      const y = element.offsetTop + element.offsetHeight / 2;
      const offX = Math.abs(x - this.center[0]) > this.host.clientWidth / this.scale / 2 - 40;
      const offY = Math.abs(y - this.center[1]) > this.host.clientHeight / this.scale / 2 - 40;
      if (offX || offY) {
        this.center = [x, y];
        this.apply();
      }
    });
    surface.addEventListener('scroll', () => surface.scrollTo(0, 0));
  }
}
