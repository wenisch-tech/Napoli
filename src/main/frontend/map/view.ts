/** The plan seen from straight above. */
import { DoubleSide, Mesh, MeshBasicMaterial, OrthographicCamera, Scene, WebGLRenderer } from 'three';
import { Cloud, Maximize, Minus, Plus } from 'lucide';
import { h, icon, replace } from '../dom';
import { kindIcon } from '../icons';
import { podId, workloadOf } from '../ids';
import { mark, STATE_LABEL } from '../states';
import { describe, onWays, tagText, touches, type Trace } from '../trace';
import type { Gateway, Link, NamespaceDetail, State, Workload } from '../types';
import { isClosed, LEVEL_ICON, TAG_HELP, tagWords } from '../ways';
import { Batch, type Point } from './batch';
import { animate, marks, reducedMotion } from './flow';
import { faded, type Palette, palette, stateColor } from './palette';
import { between, type Box, type Floor, type Line, moved, places, type RoomBox, type TileBox, unsure, type Viewport } from './plan';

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

/** Half the width of the gap a line passes through in a wall. */
const DOOR = 11;
const NEAR = 1.35;
const FAR = 0.36;
/** Below this there is room for a name only. */
const TINY = 0.16;
/** Between the marks on a line, and how fast they go, in pixels on screen. */
const SPACING = 64;
const SPEED = 36;
/** No more marks than this, whatever the size of the cluster. */
const MARKS = 4000;
/** How long a picture takes to turn into the next. */
export const TURN = 520;
export const ease = (t: number) => (t < 0.5 ? 4 * t * t * t : 1 - (-2 * t + 2) ** 3 / 2);

/** Everything known about an object, for whoever rests the pointer on it. */
const explained = (node: Gateway) => [`${node.kind} ${node.name}`, ...node.addresses, ...node.hosts,
  ...tagWords(node).map(t => `${t.word}: ${TAG_HELP[t.tag]}`), ...node.details].join('\n');

/** A private address is said with the address itself; only what is out of the ordinary gets a tag. */
export const chipsOf = (node: Gateway | null) => (node ? tagWords(node).filter(t => t.tag !== 'private') : []);

const chips = (node: Gateway | null) => {
  const words = chipsOf(node);
  return words.length > 0 && h('span', { class: 'chips' },
    words.map(t => h('span', { class: `chip chip-${t.tag}` }, t.word)));
};

export class MapView {
  private readonly renderer: WebGLRenderer;
  private readonly scene = new Scene();
  private readonly camera = new OrthographicCamera(0, 1, 0, -1, -100, 100);
  private readonly mesh: Mesh;
  private readonly labels = h('div', { class: 'map-labels' });
  private readonly surface = h('div', { class: 'map-surface', tabindex: '0', 'aria-label': 'Cluster floor plan. Arrow keys move, plus and minus zoom, 0 shows everything.' });

  /** What is drawn: the plan itself, or a moment on the way to it. */
  private floor: Floor | null = null;
  private plan: Floor | null = null;
  private details = new Map<string, NamespaceDetail>();
  private loading = new Set<string>();
  /** The lines under the pointer. */
  private hovered = new Set<Line>();
  /** The lines marks travel along, as last painted. */
  private flows: { points: Point[]; color: string }[] = [];
  private readonly moving: Mesh;
  private matches: Set<string> | null = null;
  private trace: Trace | null = null;
  /** Whether what has nothing to do with the trace stands back. */
  private dimming = false;
  private readonly readout = h('p', { class: 'readout', role: 'status', hidden: true });
  private was: string | null = null;
  private selected: string | null = null;
  private found = new Set<string>();
  private scale = 1;
  /** A fit asked for while hidden happens when the map is next shown. */
  private unfitted = false;
  private center: Point = [0, 0];
  private pointers = new Map<number, Point>();
  private dragged = false;
  private frame = 0;
  private turning = 0;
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

  /** The room there is to draw in, for whoever lays the plan out. */
  viewport(): Viewport | null {
    const room = this.host.clientWidth ? this.host : this.host.parentElement;
    return room?.clientWidth && room.clientHeight ? { w: room.clientWidth, h: room.clientHeight } : null;
  }

  /**
   * Draws a plan.
   *
   * @param fit frame it whole
   * @param turn let what was there travel to where it stands now
   */
  show(floor: Floor | null, fit: boolean, turn = false): void {
    cancelAnimationFrame(this.turning);
    const from = this.floor;
    const changed = !floor || !this.plan || moved(this.plan, floor);
    this.plan = floor;
    if (changed) {
      this.details.clear();
      this.loading.clear();
    }
    this.hovered.clear();
    this.trace = null;
    this.readout.hidden = true;
    if (!floor) {
      this.floor = null;
      replace(this.labels);
      this.draw();
      return;
    }
    if (turn && changed && from && this.host.clientWidth && !reducedMotion()) {
      this.travel(from, floor, fit);
      return;
    }
    this.floor = floor;
    this.buildLabels();
    this.resize();
    if (fit) this.fit();
    else this.apply();
  }

  private travel(from: Floor, to: Floor, fit: boolean): void {
    const start = performance.now();
    const center = this.center;
    const scale = this.scale;
    const target = fit ? this.framing(to) : null;
    const step = (now: number) => {
      const t = ease(Math.min(1, (now - start) / TURN));
      this.floor = t < 1 ? between(from, to, t) : to;
      if (target) {
        this.center = [center[0] + (target.center[0] - center[0]) * t, center[1] + (target.center[1] - center[1]) * t];
        this.scale = scale + (target.scale - scale) * t;
      }
      this.buildLabels();
      this.apply();
      // Painted now: a paint asked for later would be withdrawn by the next step before it happened.
      cancelAnimationFrame(this.frame);
      this.paintNow();
      if (t < 1) this.turning = requestAnimationFrame(step);
    };
    this.turning = requestAnimationFrame(step);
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

  /** Says what an item connects to; with `dim`, the rest of the picture stands back. */
  showTrace(trace: Trace | null, dim = true): void {
    this.trace = trace;
    this.dimming = dim && !!trace && !!this.boxOf(trace.id);
    this.markLabels();
    // A selection's own picture is named above it, and the panel says the rest.
    this.readout.hidden = !trace || !dim;
    if (trace) this.readout.textContent = describe(trace, 0);
    this.draw();
  }

  /** Where an item stands on the floor; a workload that is not drawn stands for its room. */
  private boxOf(id: string): Box | null {
    if (!this.floor) return null;
    const all = places(this.floor);
    return all.get(id) ?? (/^[wp]:/.test(id) ? all.get(`ns:${id.slice(2).split('/')[0]}`) ?? null : null);
  }

  /** The item under a point of the floor: what is in a room before the room. */
  private nodeAt([x, y]: Point): string | null {
    const floor = this.floor;
    if (!floor) return null;
    const inside = (b: Box) => x >= b.x && x <= b.x + b.w && y >= b.y && y <= b.y + b.h;
    const peer = floor.peers.find(inside);
    if (peer) return peer.id;
    const room = floor.rooms.find(inside);
    if (room) {
      return room.services.find(inside)?.id ?? room.tiles.find(inside)?.workload.id ?? `ns:${room.namespace.name}`;
    }
    return floor.nodes.find(n => n.node && inside(n))?.id ?? (inside(floor.outside) ? 'internet' : null);
  }

  private markLabels(): void {
    const trace = this.dimming ? this.trace : null;
    const onWay = this.trace ? onWays(this.trace) : new Set<string>();
    for (const label of this.labels.querySelectorAll<HTMLElement>('.label')) {
      const namespace = label.dataset.ns;
      const id = label.dataset.id!;
      const peer = this.trace?.peers.get(id);
      const traced = id === this.trace?.id;
      const related = traced || !!peer || onWay.has(id) || (!!namespace && !!trace
        && [trace.id, ...trace.peers.keys()].some(other => other === `ns:${namespace}` || other.startsWith(`w:${namespace}/`)));
      label.classList.toggle('dim', (!!trace && !related)
        || (!trace && !!namespace && !!this.matches && !this.matches.has(namespace)));
      label.classList.toggle('was', id === this.was);
      label.classList.toggle('traced', traced && this.dimming);
      label.classList.toggle('selected', id === this.selected);
      label.classList.toggle('found', this.found.has(id));
      label.querySelector(':scope > .tag')?.remove();
      // Only while pointing at something: a selection's picture says it by where things stand.
      if (trace && peer && !onWay.has(id) && id !== 'internet') label.append(h('span', { class: 'tag' }, tagText(peer)));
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

  /** Where the camera has to be to hold a plan whole. */
  private framing(floor: Floor): { center: Point; scale: number } {
    const width = this.host.clientWidth;
    const tall = this.host.clientHeight;
    const { x, y, w, h: height } = floor.bounds;
    // The legend lies over the bottom edge, what names the selection and the options over the top one.
    const below = 52;
    // The view options lie over the top right corner, folded away on a narrow screen.
    const above = width > 600 ? 108 : 52;
    const scale = Math.min(1.1, (width - 32) / w, (tall - above - below) / height);
    return { scale, center: [x + w / 2, y + height / 2 + (below - above) / 2 / scale] };
  }

  fit(): void {
    if (!this.floor || !this.host.clientWidth || !this.host.clientHeight) {
      this.unfitted = true;
      return;
    }
    this.unfitted = false;
    ({ center: this.center, scale: this.scale } = this.framing(this.plan!));
    this.apply();
  }

  // ---- drawing --------------------------------------------------------------------------

  private draw(): void {
    cancelAnimationFrame(this.frame);
    this.frame = requestAnimationFrame(() => this.paintNow());
  }

  private paintNow(): void {
    const batch = new Batch();
    this.flows = [];
    if (this.floor) this.paint(batch, this.floor);
    this.mesh.geometry.dispose();
    this.mesh.geometry = batch.build();
    this.paintMarks(performance.now() / 1000);
    this.renderer.render(this.scene, this.camera);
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
    const { outside } = floor;
    batch.rect(outside.x, outside.y, outside.w, outside.h, c.outside, 0);
    for (const n of floor.nodes) {
      if (n.node) this.node(batch, n, n.node, px);
      else this.outline(batch, n, Math.max(1.5, px), c.wallSoft, 2, [10, 7]);
    }
    for (const group of floor.groups) {
      batch.rect(group.x, group.y, group.w, group.h, c.room, 0);
      this.outline(batch, group, Math.max(1.5, px), c.wallSoft, 1);
    }
    for (const peer of floor.peers) batch.rect(peer.x, peer.y, peer.w, peer.h, c.tile, 2);

    for (const room of floor.rooms) {
      batch.rect(room.x, room.y, room.w, room.h, c.room, 0);
      if (room.namespace.incomplete) this.hatch(batch, room, c.hatch, Math.max(1, px), 0.5);
      this.walls(batch, room, floor.lines, px);
      for (const service of room.services) this.node(batch, service, service.node, px);
      for (const tile of room.tiles) batch.rect(tile.x, tile.y, tile.w, tile.h, c.tile, 2);
    }

    const chosen = this.selected ? this.boxOf(workloadOf(this.selected)) : null;
    if (chosen && this.selected !== 'internet') this.outline(batch, chosen, Math.max(3, 2 * px), c.wall, 6);

    const onWay = this.dimming && this.trace ? onWays(this.trace) : null;
    for (const line of floor.lines) {
      const emphasised = this.hovered.has(line);
      const away = this.hovered.size ? !emphasised : !!onWay && !touches(line.links, this.trace!, onWay);
      const full = line.closed ? c.wallSoft : this.color(line.links[0]?.state ?? 'ALLOWED');
      const color = away ? faded(c, full, 0.75) : full;
      this.stroke(batch, line, px, color, emphasised ? 1.8 : onWay && !away ? 1.5 : 1, away ? 3 : emphasised ? 5 : 4);
      // Nothing moves where nothing gets in.
      if (!line.closed && !away) this.flows.push({ points: line.points, color });
    }
  }

  /** A box on a way in; dashed where it is only known of or cannot be seen into. */
  private node(batch: Batch, box: Box, node: Gateway | null, px: number): void {
    const c = this.colors;
    batch.rect(box.x, box.y, box.w, box.h, c.gate, 1);
    this.outline(batch, box, Math.max(2, 1.5 * px), !node || isClosed(node) ? c.wallSoft : c.wall, 2,
      unsure(node) ? [Math.max(10, 7 * px), Math.max(7, 5 * px)] : undefined);
  }

  private color(state: State): string {
    return stateColor(this.colors as Palette, state);
  }

  private stroke(batch: Batch, line: Line, px: number, color: string, weight: number, z: number): void {
    const state = line.links[0]?.state ?? 'ALLOWED';
    const width = Math.max(2.5, 1.7 * px) * weight * (line.closed ? 0.6 : 1);
    const dash: [number, number] | undefined = line.closed ? undefined
      : state === 'LIMITED' ? [Math.max(12, 9 * px), Math.max(7, 5 * px)]
        : state === 'UNKNOWN' ? [width, width * 1.8] : undefined;
    batch.path(line.points, width, color, z, dash);
    if (line.arrow) this.arrow(batch, line.points[line.points.length - 2]!, line.points[line.points.length - 1]!, px, color, z);
  }

  private arrow(batch: Batch, before: Point, tip: Point, px: number, color: string, z: number): void {
    const length = Math.hypot(tip[0] - before[0], tip[1] - before[1]) || 1;
    const ux = (tip[0] - before[0]) / length;
    const uy = (tip[1] - before[1]) / length;
    const size = Math.max(9, 7 * px);
    const base: Point = [tip[0] - ux * size, tip[1] - uy * size];
    batch.triangle(tip, [base[0] - uy * size * 0.6, base[1] + ux * size * 0.6],
      [base[0] + uy * size * 0.6, base[1] - ux * size * 0.6], color, z);
  }

  private outline(batch: Batch, box: Box, width: number, color: string, z: number, dash?: [number, number]): void {
    const { x, y, w, h: height } = box;
    batch.path([[x, y], [x + w, y], [x + w, y + height], [x, y + height], [x, y]], width, color, z, dash);
  }

  /** Heavy walls where incoming traffic is restricted, thin dashed ones where nothing is. */
  private walls(batch: Batch, room: RoomBox, lines: Line[], px: number): void {
    const { ingress, egress } = room.namespace;
    const open = ingress === 'NONE' && egress === 'NONE';
    // Minimum widths on screen, capped so that walls never swallow a small room.
    const width = ingress === 'ALL' ? Math.min(14, Math.max(8, 4 * px))
      : open ? Math.min(6, Math.max(1.5, 1.2 * px)) : Math.min(9, Math.max(4, 2.5 * px));
    const name = room.namespace.name;
    const dim = !this.dimming && !!this.matches && !this.matches.has(name);
    const color = dim ? this.colors.hatch : open ? this.colors.wallSoft : this.colors.wall;
    const dash: [number, number] | undefined = open ? [Math.max(10, 7 * px), Math.max(8, 6 * px)] : undefined;
    const { x, y, w, h: height } = room;
    // Where a line starts or ends on a wall there is a door in it.
    const ends = lines.filter(l => !l.closed).flatMap(l => [l.points[0]!, l.points[l.points.length - 1]!]);
    const sides: [Point, Point][] = [[[x, y], [x + w, y]], [[x, y + height], [x + w, y + height]],
      [[x, y], [x, y + height]], [[x + w, y], [x + w, y + height]]];
    for (const [a, b] of sides) {
      const flat = a[1] === b[1];
      const along = flat ? 0 : 1;
      const across = flat ? 1 : 0;
      const gaps = ends.filter(p => Math.abs(p[across] - a[across]) < 1 && p[along] > a[along] && p[along] < b[along])
        .map(p => p[along]).sort((m, n) => m - n);
      const at = (v: number): Point => (flat ? [v, a[1]] : [a[0], v]);
      let from = a[along];
      for (const gap of gaps) {
        if (gap - DOOR > from) batch.path([at(from), at(gap - DOOR)], width, color, 1, dash);
        from = Math.max(from, gap + DOOR);
      }
      if (b[along] > from) batch.path([at(from), at(b[along])], width, color, 1, dash);
    }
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
    const outside = this.place(
      h('button', { type: 'button', class: 'label internet', 'data-id': 'internet', onclick: open('internet') },
        h('span', { class: 'title' }, icon(Cloud), 'Outside')), floor.outside);
    const heads = floor.groups.map(group => this.place(h('div', { class: 'column-head' }, group.word),
      { x: group.x, y: group.y, w: group.w, h: 30 }));
    const nodes = floor.nodes.map(n => {
      const content = [h('span', { class: 'title' }, n.node ? icon(LEVEL_ICON[n.node.level]) : null, n.title),
        h('span', { class: 'sub' }, n.sub), chips(n.node)];
      if (!n.node) return this.place(h('div', { class: 'label gateway closed heading', 'data-id': n.id }, content), n);
      return this.place(h('button', { type: 'button', class: isClosed(n.node) ? 'label gateway closed' : 'label gateway',
        'data-id': n.id, title: explained(n.node), onclick: open(n.id) }, content), n);
    });
    const peers = floor.peers.map(peer => this.place(
      h('button', { type: 'button', class: 'label peer', 'data-id': peer.id, 'data-ns': peer.namespace, title: peer.name, onclick: open(peer.id) },
        h('span', { class: 'title' }, peer.name, mark(peer.state, STATE_LABEL[peer.state])),
        peer.sub ? h('span', { class: 'sub' }, peer.sub) : null), peer));

    const rooms = floor.rooms.flatMap(room => {
      const n = room.namespace;
      // A room on its own, as a selection shows it, has space for more than the plan of all of them.
      const large = room.w >= 280;
      const way = (label: string, state: State | null, absent: string, word = state && STATE_LABEL[state]) =>
        h('span', { class: 'way' }, label, state ? mark(state, `${label}: ${word}`) : null,
          state ? null : h('span', { class: 'muted' }, absent));
      const header = this.place(
        h('button', { type: 'button', class: 'label room-head', 'data-id': `ns:${n.name}`, 'data-ns': n.name, title: n.name, onclick: open(`ns:${n.name}`) },
          h('span', { class: 'title' }, n.name),
          large ? h('span', { class: 'sub' }, `${n.workloads.length} ${n.workloads.length === 1 ? 'workload' : 'workloads'}, ${n.pods} ${n.pods === 1 ? 'pod' : 'pods'}`,
            room.hidden > 0 ? `, ${room.hidden} not drawn` : '') : null,
          h('span', { class: 'ways' },
            way('From outside', n.internetIn, 'no way', n.internetIn === 'UNKNOWN' ? 'Cannot tell' : undefined),
            way('To outside', n.workloads.length ? n.internetOut : null, 'no pods')),
          room.note ? h('span', { class: 'sub note' }, room.note) : null),
        { x: room.x, y: room.y, w: room.w, h: large ? 92 : room.note ? 94 : 76 });
      const services = room.services.map(service => this.place(
        h('button', { type: 'button', class: service.node && !isClosed(service.node) ? 'label service' : 'label service closed',
          'data-id': service.id, 'data-ns': n.name, title: service.node ? explained(service.node) : service.name, onclick: open(service.id) },
          h('span', { class: 'title' }, kindIcon('Service', false), service.name), chips(service.node)), service));
      const tiles = room.tiles.map(tile => this.tileLabel(tile, n.name, open(tile.workload.id)));
      return [header, ...services, ...tiles];
    });

    replace(this.labels, outside, heads, nodes, rooms, peers);
    for (const room of floor.rooms) {
      const detail = this.details.get(room.namespace.name);
      if (detail) this.fillTiles(room, detail);
    }
    this.markLabels();
  }

  private tileLabel(tile: TileBox, namespace: string, open: (event: Event) => void): HTMLElement {
    return this.place(
      h('button', { type: 'button', class: tile.h < 80 ? 'label tile small' : 'label tile', 'data-id': tile.workload.id, 'data-ns': namespace,
        title: `${tile.workload.kind} ${tile.workload.name}`, onclick: open },
        h('span', { class: 'title' }, kindIcon(tile.workload.kind, false), tile.workload.name),
        h('span', { class: 'sub kind' }, tile.workload.kind)), tile);
  }

  private fillTiles(room: RoomBox, detail: NamespaceDetail): void {
    for (const tile of room.tiles) {
      const workload: Workload | undefined = detail.workloads.find(w => w.id === tile.workload.id);
      const element = this.labels.querySelector<HTMLElement>(`.tile[data-id="${CSS.escape(tile.workload.id)}"]`);
      if (!workload || !element || tile.h < 80 || element.querySelector('.near')) continue;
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
    if (!this.floor || this.floor !== this.plan || this.scale < NEAR * 0.7) return;
    const halfW = this.host.clientWidth / this.scale / 2;
    const halfH = this.host.clientHeight / this.scale / 2;
    for (const room of this.floor.rooms) {
      const name = room.namespace.name;
      const visible = room.x < this.center[0] + halfW && room.x + room.w > this.center[0] - halfW
        && room.y < this.center[1] + halfH && room.y + room.h > this.center[1] - halfH;
      if (!visible || this.details.has(name) || this.loading.has(name) || !room.tiles.some(t => t.h >= 80)) continue;
      this.loading.add(name);
      const floor = this.plan;
      this.handlers.detail(name).then(detail => {
        if (floor !== this.plan) return;
        this.details.set(name, detail);
        this.fillTiles(room, detail);
        this.markLabels();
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
    this.labels.dataset.lod = this.scale >= NEAR * 0.7 ? 'near' : this.scale < TINY ? 'tiny' : this.scale < FAR ? 'far' : 'mid';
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

  /** The lines drawn under the pointer: several when they lie on each other. */
  private pick(point: Point): Line[] {
    const near: { line: Line; distance: number }[] = [];
    for (const line of this.floor?.lines ?? []) {
      let distance = Infinity;
      for (let i = 1; i < line.points.length; i++) {
        const [ax, ay] = line.points[i - 1]!;
        const [bx, by] = line.points[i]!;
        const length = (bx - ax) ** 2 + (by - ay) ** 2;
        const t = length === 0 ? 0 : Math.max(0, Math.min(1, ((point[0] - ax) * (bx - ax) + (point[1] - ay) * (by - ay)) / length));
        distance = Math.min(distance, Math.hypot(point[0] - ax - t * (bx - ax), point[1] - ay - t * (by - ay)));
      }
      if (distance < 7 / this.scale) near.push({ line, distance });
    }
    const closest = Math.min(...near.map(n => n.distance));
    return near.filter(n => n.distance <= closest + 1 / this.scale).map(n => n.line);
  }

  /** Brings out the lines under the pointer. */
  private emphasise(lines: Line[]): void {
    if (lines.length === this.hovered.size && lines.every(l => this.hovered.has(l))) return;
    this.hovered = new Set(lines);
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
        // A line wins over the room it crosses, but a workload, gateway or the outside wins over a line.
        const roomOnly = !node || node.startsWith('ns:');
        const lines = roomOnly ? this.pick(at) : [];
        const links = lines.flatMap(l => l.links);
        this.handlers.hover(links.length ? null : node);
        this.handlers.lineHover(links.length ? links : null, event.clientX, event.clientY);
        surface.style.cursor = lines.length || node ? 'pointer' : '';
        this.emphasise(lines);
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
      const lines = !node || node.startsWith('ns:') ? this.pick(at) : [];
      if (lines.length) this.handlers.explain(lines.flatMap(l => l.links));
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
