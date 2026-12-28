/**
 * What the isometric view and the layers have in common: the floor plan built as rooms with walls,
 * workloads as blocks with pods on them, labels over the picture, and the lines between.
 */
import {
  AmbientLight, BoxGeometry, CanvasTexture, Color, ConeGeometry, DirectionalLight, Group, InstancedMesh, Mesh,
  MeshBasicMaterial, MeshLambertMaterial, Object3D, OrthographicCamera, type PerspectiveCamera, PlaneGeometry,
  Raycaster, Scene, SRGBColorSpace, Vector2, Vector3, WebGLRenderer
} from 'three';
import { OrbitControls } from 'three/examples/jsm/controls/OrbitControls.js';
import { Line2 } from 'three/examples/jsm/lines/Line2.js';
import { LineGeometry } from 'three/examples/jsm/lines/LineGeometry.js';
import { LineMaterial } from 'three/examples/jsm/lines/LineMaterial.js';
import { Cloud, Maximize, Minus, Plus } from 'lucide';
import { h, icon, replace } from '../dom';
import { iconUrl, kindIcon } from '../icons';
import { podId, workloadOf } from '../ids';
import { mark, STATE_LABEL } from '../states';
import { describe, onWays, tagText, touches, type Trace } from '../trace';
import type { Gateway, Link, NamespaceDetail, State } from '../types';
import { isClosed, LEVEL_ICON } from '../ways';
import { animate, marks, reducedMotion } from './flow';
import { faded, type Palette, palette, stateColor } from './palette';
import { between, type Box, type Floor, type Line as PlanLine, moved, type Point, type RoomBox, type ServiceBox, type TileBox, unsure } from './plan';
import { chipsOf, ease, TURN } from './view';

export interface SceneHandlers {
  select(id: string | null): void;
  hover(id: string | null): void;
  /** A line was chosen; several connections can lie on top of each other. */
  explain(links: Link[]): void;
  /** The pointer rests on a line, at this place on the screen; null when it has left. */
  lineHover(links: Link[] | null, x?: number, y?: number): void;
  detail(namespace: string): Promise<NamespaceDetail>;
}

interface Spec { owner: string; namespace: string; color: keyof Palette; x: number; y: number; z: number; w: number; h: number; d: number }
/** A box that is not part of a room: where its middle is, and its size. */
export interface Slab { centre: Vector3; w: number; h: number; d: number }
interface Label {
  element: HTMLElement; id: string; at: () => Vector3; priority: number; room?: RoomBox; tile?: TileBox;
  service?: ServiceBox;
  /** The stretch of the plan its box has to itself; a longer name is cut short. */
  width?: number;
  /** Which of the places around its box it was last put in. */
  place?: number;
}
/** Where the camera stands. */
interface View { position: Vector3; target: Vector3; zoom: number }

export const WALL = { ALL: { thick: 18, high: 64 }, SOME: { thick: 11, high: 44 }, NONE: { thick: 5, high: 14 } };
const DOOR = 24;
/** However small its box is on the screen, this much of a name stays. */
const NAME = 68;
/** With no more boxes on the ways in than this, every one is named, crowded or not. */
const FEW = 12;
export const TILE_HIGH = 26;
const UP = new Vector3(0, 1, 0);
/** Between the marks on a line, and how fast they go, in units of the plan. */
const SPACING = 110;
const SPEED = 60;
/** No more marks than this, whatever the size of the cluster. */
const MARKS = 2000;
/** The lines that lie on the floor. */
const GROUND = 6;
/** How thick the boxes of the way in are once lifted. */
const SLAB = 20;

/** A connection as it is drawn. */
interface Path { of: PlanLine; points: Vector3[]; color: Color; width: number; line: Line2; closed: boolean }
const POD = 18;
const ICON = 52;

const mix = (a: number, b: number, t: number) => a + (b - a) * t;

const textures = new Map<string, CanvasTexture>();

/** The icon of a kind as a picture that can be laid on a block. */
function texture(kind: string, loaded: () => void): CanvasTexture {
  const url = iconUrl(kind);
  let result = textures.get(url);
  if (!result) {
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = 128;
    const created = new CanvasTexture(canvas);
    created.colorSpace = SRGBColorSpace;
    const image = new Image();
    image.onload = () => {
      canvas.getContext('2d')!.drawImage(image, 0, 0, 128, 128);
      created.needsUpdate = true;
      loaded();
    };
    image.src = url;
    textures.set(url, created);
    result = created;
  }
  return result;
}

export abstract class SceneView {
  protected abstract readonly camera: PerspectiveCamera | OrthographicCamera;
  protected controls!: OrbitControls;
  protected readonly renderer = new WebGLRenderer({ antialias: true, alpha: true });
  protected readonly labels = h('div', { class: 'space-labels' });
  /** What is drawn: the plan itself, or a moment on the way to it. */
  protected floor: Floor | null = null;
  private plan: Floor | null = null;
  private turning = 0;
  protected colors = palette();
  protected trace: Trace | null = null;
  private dimming = false;
  /** 0 keeps everything on the floor; 1 lifts the ways in and the outside to their own heights. */
  protected lift = 1;
  protected framed = false;

  private readonly scene = new Scene();
  private readonly surface: HTMLElement;
  private readonly readout = h('p', { class: 'readout', role: 'status', hidden: true });
  protected readonly building = new Group();
  private readonly links = new Group();
  /** The marks that travel along the lines. */
  private readonly marker = new InstancedMesh(new ConeGeometry(6, 15, 8), new MeshBasicMaterial(), MARKS);
  private paths: Path[] = [];
  private hovered = new Set<PlanLine>();
  private readonly cube = new BoxGeometry(1, 1, 1);
  private readonly cone = new ConeGeometry(9, 24, 10);
  private readonly sheet = new PlaneGeometry(1, 1).rotateX(-Math.PI / 2);
  /** The boxes outside the rooms: flat on the plan, and how high each is lifted. */
  private readonly slabs = new Map<string, { box: Box; h: number; up: number }>();

  private selected: string | null = null;
  private found = new Set<string>();
  private matches: Set<string> | null = null;
  private solids: InstancedMesh | null = null;
  private specs: Spec[] = [];
  private readonly blocks = new Map<string, Mesh>();
  private readonly pods = new Map<string, Mesh>();
  private icons: { mesh: Mesh; namespace: string }[] = [];
  private items: Label[] = [];
  private readonly details = new Set<string>();
  private frame = 0;
  private down: [number, number] | null = null;

  constructor(protected readonly host: HTMLElement, protected readonly handlers: SceneHandlers, description: string) {
    this.surface = h('div', { class: 'map-surface', tabindex: '0', 'aria-label': description });
    this.renderer.setPixelRatio(window.devicePixelRatio);
    this.renderer.domElement.setAttribute('aria-hidden', 'true');
    const sun = new DirectionalLight(0xffffff, 1.5);
    sun.position.set(-0.4, 1, 0.7);
    this.scene.add(new AmbientLight(0xffffff, 2.2), sun, this.building, this.links);
    this.surface.append(this.renderer.domElement, this.labels);
    this.marker.frustumCulled = false;
    this.marker.renderOrder = 3;
    this.marker.count = 0;
    this.scene.add(this.marker);
    animate(seconds => {
      if (!this.host.clientWidth || !this.paths.length) return;
      this.paintMarks(seconds);
      this.renderer.render(this.scene, this.camera);
    });
  }

  /** Called by the subclass once its camera exists. */
  protected start(): void {
    // The controls sit on the canvas so that they never capture presses meant for a label.
    this.controls = new OrbitControls(this.camera, this.renderer.domElement);
    this.controls.zoomToCursor = true;
    this.controls.addEventListener('change', () => {
      this.draw();
      this.loadPods();
    });
    const control = (label: string, symbol: typeof Plus, run: () => void) =>
      h('button', { type: 'button', class: 'icon-button', 'aria-label': label, title: label, onclick: run }, icon(symbol));
    this.host.append(this.surface, h('div', { class: 'map-zoom' },
      control('Zoom in', Plus, () => this.zoom(1.3)),
      control('Zoom out', Minus, () => this.zoom(1 / 1.3)),
      control('Reset the view', Maximize, () => this.reset())), this.readout);
    this.listen();
    new ResizeObserver(() => this.resize()).observe(this.host);
    window.addEventListener('napoli:theme', () => {
      this.colors = palette();
      this.build();
    });
  }

  // ---- what the two views do differently -----------------------------------------------

  /** How much higher each level of the way in stands than the one it leads to. */
  protected abstract step(floor: Floor): number;
  /** Height of walls and blocks, as a share of full height. */
  protected abstract rise(): number;
  /** Whether a room is seen closely enough for its pods to be worth fetching. */
  protected abstract nearEnough(room: RoomBox): boolean;
  protected abstract zoom(factor: number): void;
  /** Frames the whole floor. */
  abstract reset(): void;
  /** Handles a key press on the picture; false if the key means nothing here. */
  protected abstract key(key: string): boolean;
  protected abstract sizeCamera(width: number, height: number): void;
  protected labelsShown(): boolean { return true; }

  // ---- what the application asks --------------------------------------------------------

  /**
   * @param refit frame the picture again
   * @param turn let what was there travel to where it stands now
   */
  show(floor: Floor | null, refit = false, turn = false): void {
    cancelAnimationFrame(this.turning);
    const from = this.floor;
    const changed = !floor || !this.plan || moved(this.plan, floor);
    this.plan = floor;
    this.trace = null;
    this.dimming = false;
    this.readout.hidden = true;
    this.hovered.clear();
    if (changed) this.details.clear();
    if (turn && changed && floor && from && this.framed && this.host.clientWidth && !reducedMotion()) {
      this.travel(from, floor, refit);
      return;
    }
    this.floor = floor;
    this.build();
    if (refit && this.framed) this.reset();
  }

  private travel(from: Floor, to: Floor, refit: boolean): void {
    const here = this.view();
    let goal: View | null = null;
    if (refit) {
      this.floor = to;
      this.build();
      this.reset();
      goal = this.view();
      this.look(here);
    }
    const start = performance.now();
    const step = (now: number) => {
      const t = ease(Math.min(1, (now - start) / TURN));
      this.floor = t < 1 ? between(from, to, t) : to;
      if (goal) {
        this.look({
          position: here.position.clone().lerp(goal.position, t), target: here.target.clone().lerp(goal.target, t),
          zoom: here.zoom + (goal.zoom - here.zoom) * t
        });
      }
      this.build();
      // Drawn now: a drawing asked for later would be withdrawn by the next step before it happened.
      cancelAnimationFrame(this.frame);
      this.render();
      if (t < 1) this.turning = requestAnimationFrame(step);
    };
    // What is drawn and what it was built from stay the same thing until the first step.
    this.floor = from;
    this.build();
    this.turning = requestAnimationFrame(step);
  }

  private view(): View {
    return { position: this.camera.position.clone(), target: this.controls.target.clone(), zoom: this.camera.zoom };
  }

  private look(view: View): void {
    this.camera.position.copy(view.position);
    this.controls.target.copy(view.target);
    this.camera.zoom = view.zoom;
    this.camera.updateProjectionMatrix();
    this.controls.update();
  }

  enter(): void {
    this.resize();
    if (!this.framed) {
      this.framed = true;
      this.reset();
    }
    this.loadPods();
    this.draw();
  }

  /** Dims the rooms that are not in the set; null shows all of them equally. */
  highlight(matches: Set<string> | null): void {
    this.matches = matches;
    this.repaint();
  }

  /** Marks the items the search named. */
  mark(found: Set<string>): void {
    this.found = found;
    this.markLabels();
    this.draw();
  }

  /** Marks the chosen item; with reveal, turns the view to it. */
  select(id: string | null, reveal = false): void {
    this.selected = id;
    this.paintPods();
    this.paintSolids();
    this.markLabels();
    if (id && reveal) {
      const at = this.anchor(workloadOf(id));
      // What is already in the picture stays where it is.
      const seen = at?.clone().project(this.camera);
      if (at && (Math.abs(seen!.x) > 0.85 || Math.abs(seen!.y) > 0.85)) {
        const move = at.clone().sub(this.controls.target).setY(0);
        this.camera.position.add(move);
        this.controls.target.add(move);
        this.controls.update();
      }
    }
    this.draw();
  }

  /** As on the map. */
  showTrace(trace: Trace | null, dim = true): void {
    this.trace = trace;
    this.dimming = dim && !!trace && !!this.anchor(trace.id);
    this.readout.hidden = !trace || !dim;
    if (trace) this.readout.textContent = describe(trace, 0);
    this.repaint();
    this.connect();
  }

  protected setLift(t: number): void {
    this.lift = t;
    this.paintSolids();
    this.placeBlocks();
    this.connect();
  }

  // ---- building -------------------------------------------------------------------------

  private build(): void {
    this.disposeGroup(this.building);
    this.blocks.clear();
    this.pods.clear();
    this.slabs.clear();
    this.icons = [];
    this.solids = null;
    this.specs = [];
    this.items = [];
    replace(this.labels);
    const floor = this.floor;
    if (!floor) {
      this.disposeGroup(this.links);
      this.paths = [];
      this.marker.count = 0;
      this.draw();
      return;
    }
    const step = this.step(floor);
    this.slabs.set('internet', { box: floor.outside, h: SLAB, up: step * (floor.depth + 1) });
    for (const node of floor.nodes) this.slabs.set(node.id, { box: node, h: SLAB, up: step * (floor.depth - node.level) });
    for (const peer of floor.peers) this.slabs.set(peer.id, { box: peer, h: 14, up: 7 });
    for (const group of floor.groups) this.slabs.set(`group:${group.side}`, { box: group, h: 3, up: -1.5 });
    for (const room of floor.rooms) {
      for (const service of room.services) this.slabs.set(service.id, { box: service, h: 18, up: 9 });
    }
    this.furnish(floor);
    this.solids = new InstancedMesh(this.cube, new MeshLambertMaterial(), this.specs.length);
    this.solids.frustumCulled = false;
    this.building.add(this.solids);

    const nodes = new Map<string, Gateway | null>([...floor.nodes.map(n => [n.id, n.node] as const),
      ...floor.rooms.flatMap(r => r.services.map(s => [s.id, s.node] as const))]);
    for (const id of this.slabs.keys()) {
      const node = nodes.get(id) ?? undefined;
      const color = new Color(id === 'internet' ? this.colors.outside : id.startsWith('group:') ? this.colors.room : this.colors.gate);
      if (node && node.level !== 'SERVICE') color.lerp(new Color(this.colors.wallSoft), unsure(node) ? 0.2 : 0.75);
      if (isClosed(node)) color.lerp(new Color(this.colors.bg), 0.45);
      const mesh = new Mesh(this.cube, new MeshLambertMaterial({ color }));
      mesh.userData.id = id.startsWith('group:') || (floor.nodes.some(n => n.id === id && !n.node)) ? undefined : id;
      this.blocks.set(id, mesh);
      this.building.add(mesh);
    }
    for (const room of floor.rooms) {
      for (const tile of room.tiles) {
        if (tile.h < 80) continue;
        const mesh = new Mesh(this.sheet, new MeshBasicMaterial({ map: texture(tile.workload.kind, () => this.draw()), transparent: true }));
        mesh.scale.set(ICON, 1, ICON);
        mesh.userData.id = tile.workload.id;
        // The far right corner, clear of the name in the middle and the pods along the front.
        mesh.position.set(tile.x + tile.w - 36, 0, tile.y + 34);
        this.icons.push({ mesh, namespace: room.namespace.name });
        this.building.add(mesh);
      }
    }
    this.paintSolids();
    this.placeBlocks();
    this.label(floor);
    this.connect();
    this.loadPods();
  }

  private furnish(floor: Floor): void {
    // Where a line starts or ends on a wall there is a door in it.
    const ends = floor.lines.filter(l => !l.closed).flatMap(l => [l.points[0]!, l.points[l.points.length - 1]!]);
    for (const room of floor.rooms) {
      const name = room.namespace.name;
      const id = `ns:${name}`;
      const { ingress, egress } = room.namespace;
      const open = ingress === 'NONE' && egress === 'NONE';
      const { thick, high } = WALL[ingress];
      const color: keyof Palette = open ? 'wallSoft' : 'wall';
      const add = (x: number, z: number, w: number, d: number, height: number, tone: keyof Palette, y = 0, owner = id) =>
        this.specs.push({ owner, namespace: name, color: tone, x: x + w / 2, y: y + height / 2, z: z + d / 2, w, h: height, d });

      add(room.x, room.y, room.w, room.h, 3, 'room', -3);
      /** One wall, along x when flat, broken by doors or, for an unprotected room, into dashes. */
      const wall = (flat: boolean, fixed: number, start: number, end: number) => {
        const gaps = ends.filter(p => Math.abs(p[flat ? 1 : 0] - fixed) < 1 && p[flat ? 0 : 1] > start && p[flat ? 0 : 1] < end)
          .map(p => p[flat ? 0 : 1]).sort((a, b) => a - b);
        const spans: [number, number][] = [];
        if (open) for (let v = start; v < end; v += 46) spans.push([v, Math.min(v + 28, end)]);
        else {
          let from = start;
          for (const gap of gaps) {
            if (gap - DOOR / 2 > from) spans.push([from, gap - DOOR / 2]);
            from = Math.max(from, gap + DOOR / 2);
          }
          if (end > from) spans.push([from, end]);
        }
        for (const [a, b] of spans) {
          if (flat) add(a, fixed - thick / 2, b - a, thick, high, color);
          else add(fixed - thick / 2, a, thick, b - a, high, color);
        }
      };
      wall(true, room.y, room.x, room.x + room.w);
      wall(true, room.y + room.h, room.x, room.x + room.w);
      wall(false, room.x, room.y, room.y + room.h);
      wall(false, room.x + room.w, room.y, room.y + room.h);
      for (const tile of room.tiles) add(tile.x, tile.y, tile.w, tile.h, TILE_HIGH, 'tile', 0, tile.workload.id);
    }
  }

  private repaint(): void {
    this.paintSolids();
    this.paintPods();
    this.markLabels();
    this.draw();
  }

  /** Whether a namespace stands back because something else is being traced or filtered. */
  private quiet(namespace: string, involved = this.involved()): boolean {
    return involved ? !involved.has(namespace) : !!this.matches && !this.matches.has(namespace);
  }

  /** Writes size, place and colour of every wall, floor and workload. */
  private paintSolids(): void {
    const solids = this.solids;
    if (!solids) return;
    const dummy = new Object3D();
    const color = new Color();
    const background = new Color(this.colors.bg);
    const rise = this.rise();
    const involved = this.involved();
    this.specs.forEach((spec, i) => {
      const flat = spec.color === 'room';
      dummy.position.set(spec.x, flat ? spec.y : spec.y * rise, spec.z);
      dummy.scale.set(spec.w, flat ? spec.h : spec.h * rise, spec.d);
      dummy.updateMatrix();
      solids.setMatrixAt(i, dummy.matrix);
      color.set(this.colors[spec.color]);
      // Extruded walls carry far more colour than lines on the plan, so they are toned down.
      if (spec.color === 'wall') color.lerp(background, 0.25);
      if (this.quiet(spec.namespace, involved)) color.lerp(background, 0.7);
      if (this.selected === spec.owner || (this.dimming && this.trace?.id === spec.owner)) {
        color.lerp(new Color(this.colors.wall), flat ? 0.08 : 0.6);
      }
      solids.setColorAt(i, color);
    });
    solids.instanceMatrix.needsUpdate = true;
    if (solids.instanceColor) solids.instanceColor.needsUpdate = true;
    solids.computeBoundingSphere();

    for (const { mesh, namespace } of this.icons) {
      mesh.position.y = TILE_HIGH * rise + 1;
      (mesh.material as MeshBasicMaterial).opacity = this.quiet(namespace, involved) ? 0.25 : 1;
    }
    for (const cube of this.pods.values()) cube.position.y = TILE_HIGH * rise + POD / 2;
  }

  /** The namespaces the traced connections touch, or null when nothing is traced. */
  private involved(): Set<string> | null {
    if (!this.trace || !this.dimming) return null;
    const names = new Set<string>();
    for (const id of [this.trace.id, ...this.trace.peers.keys(), ...onWays(this.trace)]) {
      if (id.startsWith('ns:')) names.add(id.slice(3));
      else if (id.startsWith('w:')) names.add(id.slice(2).split('/')[0]!);
    }
    return names;
  }

  /** A box of the flat plan, moved towards its height by the lift. */
  private slabAt(id: string): Slab {
    const { box, h, up } = this.slabs.get(id)!;
    return { centre: new Vector3(box.x + box.w / 2, mix(h / 2, up, this.lift), box.y + box.h / 2), w: box.w, h, d: box.h };
  }

  private placeBlocks(): void {
    for (const [id, mesh] of this.blocks) {
      const slab = this.slabAt(id);
      mesh.position.copy(slab.centre);
      mesh.scale.set(slab.w, slab.h, slab.d);
    }
  }

  // ---- connections ----------------------------------------------------------------------

  protected room(id: string): RoomBox | undefined {
    return this.floor?.rooms.find(r => `ns:${r.namespace.name}` === id);
  }

  /** The point something is found at. */
  protected anchor(id: string): Vector3 | null {
    const floor = this.floor;
    if (!floor) return null;
    if (this.slabs.has(id)) {
      const slab = this.slabAt(id);
      return slab.centre.clone().setY(slab.centre.y + slab.h / 2);
    }
    const rise = this.rise();
    if (id.startsWith('ns:')) {
      const room = this.room(id);
      return room ? new Vector3(room.x + room.w / 2, WALL[room.namespace.ingress].high * rise, room.y + room.h / 2) : null;
    }
    const room = this.room(`ns:${id.slice(2).split('/')[0]}`);
    if (!room) return null;
    const tile = room.tiles.find(t => t.workload.id === id);
    return tile ? new Vector3(tile.x + tile.w / 2, TILE_HIGH * rise, tile.y + tile.h / 2)
      : this.anchor(`ns:${room.namespace.name}`);
  }

  /** The height of a line where it ends: that of the lifted box whose edge it ends on. */
  private heightAt([x, z]: Point): number {
    const floor = this.floor!;
    for (const [id, box] of [['internet', floor.outside] as const, ...floor.nodes.map(n => [n.id, n] as const)]) {
      if (x >= box.x - 1 && x <= box.x + box.w + 1 && z >= box.y - 1 && z <= box.y + box.h + 1) {
        return Math.max(GROUND, this.slabAt(id).centre.y);
      }
    }
    return GROUND;
  }

  /** A line of the plan carried from height to height: it travels along the floor and climbs at its ends. */
  private raise(points: Point[]): Vector3[] {
    const first = points[0]!;
    const last = points[points.length - 1]!;
    const from = this.heightAt(first);
    const to = this.heightAt(last);
    const at = ([x, z]: Point, y: number) => new Vector3(x, y, z);
    // Between two lifted things it stays up and comes down where it arrives.
    const run = from > GROUND && to > GROUND ? from : GROUND;
    const raised = points.map(p => at(p, run));
    if (from !== run) raised.unshift(at(first, from));
    if (to !== run) raised.push(at(last, to));
    return raised;
  }

  /** Draws the plan's connections. */
  protected connect(): void {
    this.disposeGroup(this.links);
    this.paths = [];
    this.marker.count = 0;
    if (!this.floor) return;
    const onWay = this.dimming && this.trace ? onWays(this.trace) : null;
    for (const line of this.floor.lines) {
      const away = !!onWay && !touches(line.links, this.trace!, onWay);
      this.line(line, this.raise(line.points), line.closed ? 1.2 : onWay && !away ? 3.5 : 2.2, away ? 0.75 : 0);
    }
    this.widen();
    this.paintMarks(performance.now() / 1000);
    this.draw();
  }

  /** Arrow-shaped marks along each line, pointing and moving towards the receiver. */
  private paintMarks(seconds: number): void {
    const travelled = reducedMotion() ? 0 : seconds * SPEED;
    // Without perspective, marks would shrink away as the view is zoomed out.
    const size = this.camera instanceof OrthographicCamera ? Math.min(2.2, Math.max(0.7, 1 / this.camera.zoom)) : 1;
    const dummy = new Object3D();
    const direction = new Vector3();
    let count = 0;
    for (const path of this.paths) {
      // Nothing moves where nothing gets in.
      if (path.closed || (this.hovered.size && !this.hovered.has(path.of))) continue;
      marks(path.points.map(p => [p.x, p.y, p.z]), SPACING * size, travelled * size, 34, (at, to) => {
        if (count >= MARKS) return;
        dummy.position.set(...at);
        dummy.quaternion.setFromUnitVectors(UP, direction.set(...to));
        dummy.scale.setScalar(size);
        dummy.updateMatrix();
        this.marker.setMatrixAt(count, dummy.matrix);
        this.marker.setColorAt(count, path.color);
        count++;
      });
    }
    this.marker.count = count;
    this.marker.instanceMatrix.needsUpdate = true;
    if (this.marker.instanceColor) this.marker.instanceColor.needsUpdate = true;
    const material = this.marker.material as MeshBasicMaterial;
    material.depthTest = false;
    material.transparent = true;
  }

  /** Lines under the pointer are drawn heavier. */
  private widen(): void {
    for (const path of this.paths) {
      path.line.material.linewidth = this.hovered.has(path.of) ? path.width * 2 : path.width;
    }
  }

  private emphasise(lines: PlanLine[]): void {
    if (lines.length === this.hovered.size && lines.every(l => this.hovered.has(l))) return;
    this.hovered = new Set(lines);
    this.widen();
    this.paintMarks(performance.now() / 1000);
    this.draw();
  }

  private line(of: PlanLine, points: Vector3[], width: number, fade: number): void {
    if (points.length < 2) return;
    const state: State = of.links[0]?.state ?? 'ALLOWED';
    const full = of.closed ? this.colors.wallSoft : stateColor(this.colors, state);
    const color = new Color(fade ? faded(this.colors, full, fade) : full);
    const geometry = new LineGeometry();
    geometry.setPositions(points.flatMap(p => [p.x, p.y, p.z]));
    const material = new LineMaterial({
      color: color.getHex(), linewidth: width, depthTest: false, transparent: true,
      dashed: !of.closed && (state === 'LIMITED' || state === 'UNKNOWN'),
      dashSize: state === 'LIMITED' ? 24 : 6, gapSize: state === 'LIMITED' ? 14 : 12
    });
    material.resolution.set(this.host.clientWidth || 1, this.host.clientHeight || 1);
    const line = new Line2(geometry, material);
    line.computeLineDistances();
    line.frustumCulled = false;
    line.renderOrder = 2;
    this.links.add(line);

    if (of.arrow) {
      const tip = points[points.length - 1]!;
      const direction = tip.clone().sub(points[points.length - 2]!).normalize();
      const head = new Mesh(this.cone, new MeshBasicMaterial({ color, depthTest: false, transparent: true }));
      head.position.copy(tip).addScaledVector(direction, -10);
      head.quaternion.setFromUnitVectors(UP, direction);
      head.renderOrder = 2;
      this.links.add(head);
    }
    this.paths.push({ of, points, color, width, line, closed: of.closed });
  }

  /** The lines that pass under the pointer. */
  private linesAt(clientX: number, clientY: number): PlanLine[] {
    const rect = this.renderer.domElement.getBoundingClientRect();
    const x = clientX - rect.left;
    const y = clientY - rect.top;
    const near: { line: PlanLine; distance: number }[] = [];
    for (const path of this.paths) {
      const flat = path.points.map(p => {
        const v = p.clone().project(this.camera);
        return [((v.x + 1) / 2) * rect.width, ((1 - v.y) / 2) * rect.height] as const;
      });
      let distance = Infinity;
      for (let i = 1; i < flat.length; i++) {
        const [ax, ay] = flat[i - 1]!;
        const [bx, by] = flat[i]!;
        const length = (bx - ax) ** 2 + (by - ay) ** 2;
        const t = length === 0 ? 0 : Math.max(0, Math.min(1, ((x - ax) * (bx - ax) + (y - ay) * (by - ay)) / length));
        distance = Math.min(distance, Math.hypot(x - ax - t * (bx - ax), y - ay - t * (by - ay)));
      }
      if (distance < 7) near.push({ line: path.of, distance });
    }
    const closest = Math.min(...near.map(n => n.distance));
    return near.filter(n => n.distance <= closest + 1.5).map(n => n.line);
  }

  private disposeGroup(group: Group): void {
    for (const child of [...group.children]) {
      const mesh = child as Mesh;
      if (mesh.geometry !== this.cube && mesh.geometry !== this.cone && mesh.geometry !== this.sheet) mesh.geometry.dispose();
      (mesh.material as MeshBasicMaterial).dispose();
      group.remove(child);
    }
  }

  // ---- pods -----------------------------------------------------------------------------

  /** Seen closely enough, each workload shows its pods as small blocks. */
  protected loadPods(): void {
    if (!this.floor || this.floor !== this.plan || !this.framed) return;
    for (const room of this.floor.rooms) {
      const name = room.namespace.name;
      if (this.details.has(name) || !room.tiles.some(t => t.h >= 80) || !this.nearEnough(room)) continue;
      this.details.add(name);
      const floor = this.floor;
      this.handlers.detail(name).then(detail => {
        if (floor !== this.floor) return;
        for (const tile of room.tiles) {
          const pods = detail.workloads.find(w => w.id === tile.workload.id)?.pods ?? [];
          pods.slice(0, 12).forEach((pod, i) => {
            const cube = new Mesh(this.cube, new MeshLambertMaterial());
            cube.position.set(tile.x + 22 + (i % 6) * 29, TILE_HIGH * this.rise() + POD / 2, tile.y + tile.h - 24 - Math.floor(i / 6) * 29);
            cube.userData.id = podId(tile.workload.id, pod.name);
            cube.userData.ready = pod.ready;
            this.pods.set(cube.userData.id, cube);
            this.building.add(cube);
          });
        }
        this.paintPods();
        this.draw();
      }).catch(() => this.details.delete(name));
    }
  }

  /** A pod is coloured by whether it is ready; the chosen one stands out. */
  private paintPods(): void {
    for (const [id, cube] of this.pods) {
      const chosen = id === this.selected;
      const material = cube.material as MeshLambertMaterial;
      material.color.set(chosen ? this.colors.wall : cube.userData.ready ? this.colors.ok : this.colors.limited);
      cube.scale.setScalar(chosen ? POD * 1.45 : POD);
    }
  }

  // ---- labels ---------------------------------------------------------------------------

  private label(floor: Floor): void {
    // A name may be as wide as the way to the next box beside it, and twice its own box where none is near.
    const free = (box: Box, others: Box[]) => Math.min(box.w * 2, ...others
      .filter(o => o !== box && Math.abs(o.y - box.y) < 1).map(o => Math.abs(o.x + o.w / 2 - box.x - box.w / 2)));
    const text = (value: string) => h('span', { class: 'text' }, value);
    const button = (id: string, cls: string, ...content: (Node | string)[]) => {
      const element = h('button', { type: 'button', class: `label3 ${cls}`, 'data-id': id, onclick: () => this.handlers.select(id) }, content);
      element.addEventListener('pointerenter', () => this.handlers.hover(id));
      element.addEventListener('pointerleave', () => this.handlers.hover(null));
      element.addEventListener('focus', () => {
        if (element.matches(':focus-visible')) this.handlers.hover(id);
      });
      element.addEventListener('blur', () => this.handlers.hover(null));
      return element;
    };
    const top = (id: string) => () => this.anchor(id)!;
    const sky = button('internet', 'sky', icon(Cloud), h('span', {}, 'Outside'));
    this.items.push({ element: sky, id: 'internet', at: top('internet'), priority: 0 });
    for (const group of floor.groups) {
      this.items.push({
        element: h('div', { class: 'label3 level' }, group.word), id: 'level:' + group.word, priority: 1.2,
        at: () => new Vector3(group.x + group.w / 2, 4, group.y - 22)
      });
    }
    const chips = (node: Parameters<typeof chipsOf>[0]) => chipsOf(node).map(t => h('span', { class: `chip chip-${t.tag}` }, t.word));
    for (const node of floor.nodes) {
      const content = [h('span', { class: 'row' }, node.node ? icon(LEVEL_ICON[node.node.level]) : null, text(node.title)),
        h('span', { class: 'sub' }, node.sub), ...chips(node.node)];
      const element = node.node ? button(node.id, isClosed(node.node) ? 'gate closed' : 'gate', ...content)
        : h('div', { class: 'label3 gate closed plain', 'data-id': node.id }, content);
      element.title = node.node ? `${node.node.kind} ${node.title}` : node.title;
      this.items.push({ element, id: node.id, at: top(node.id), priority: 1.5, width: free(node, floor.nodes) });
    }
    for (const peer of floor.peers) {
      const element = button(peer.id, 'peer3', h('span', { class: 'row' }, text(peer.name), mark(peer.state, STATE_LABEL[peer.state])));
      element.title = peer.name;
      this.items.push({ element, id: peer.id, at: top(peer.id), priority: 2.5, width: free(peer, floor.peers) });
    }
    for (const room of floor.rooms) {
      for (const service of room.services) {
        const content = [h('span', { class: 'row' }, kindIcon('Service', false), text(service.name)), ...chips(service.node)];
        const element = button(service.id, service.node && !isClosed(service.node) ? 'service' : 'service closed', ...content);
        element.title = service.name;
        this.items.push({ element, id: service.id, at: top(service.id), priority: 2.5, service, width: service.w });
      }
      const n = room.namespace;
      const id = `ns:${n.name}`;
      const way = (word: string, state: State | null) => state && h('span', { class: 'way' }, word, mark(state, `${word} outside: ${STATE_LABEL[state]}`));
      const element = button(id, 'room3', h('span', { class: 'name' }, n.name),
        h('span', { class: 'ways' }, way('from', n.internetIn) || '', way('to', n.workloads.length ? n.internetOut : null) || ''));
      element.title = room.note;
      this.items.push({
        element, id, room, priority: 2, width: room.w + 24,
        at: () => new Vector3(room.x + room.w / 2, WALL[n.ingress].high * this.rise(), room.y + Math.min(room.h - 6, 46))
      });
      for (const tile of room.tiles) {
        const name = button(tile.workload.id, 'tile3', h('span', { class: 'name' }, tile.workload.name));
        name.title = tile.workload.name;
        this.items.push({
          element: name, id: tile.workload.id, tile, priority: 3, width: tile.w + 16,
          at: () => new Vector3(tile.x + tile.w / 2, TILE_HIGH * this.rise() + 4, tile.y + tile.h / 2)
        });
      }
    }
    replace(this.labels, this.items.map(i => i.element));
    this.markLabels();
  }

  private markLabels(): void {
    const involved = this.involved();
    const onWay = this.trace ? onWays(this.trace) : new Set<string>();
    for (const item of this.items) {
      const id = item.id;
      if (id.startsWith('level:')) continue;
      const namespace = item.room?.namespace.name ?? item.service?.namespace
        ?? (id.startsWith('w:') ? id.slice(2).split('/')[0] : undefined);
      const peer = this.trace?.peers.get(id);
      const traced = id === this.trace?.id;
      const quiet = this.dimming
        ? !traced && !peer && !onWay.has(id) && !(!item.service && namespace && involved!.has(namespace))
        : !!namespace && !!this.matches && !this.matches.has(namespace);
      item.element.classList.toggle('dim', quiet);
      item.element.classList.toggle('traced', traced && this.dimming);
      item.element.classList.toggle('selected', id === this.selected);
      item.element.classList.toggle('found', this.found.has(id));
      item.element.querySelector(':scope > .tag')?.remove();
      // Only while pointing at something: a selection's picture says it by where things stand.
      if (this.dimming && peer && !onWay.has(id) && id !== 'internet') item.element.append(h('span', { class: 'tag' }, tagText(peer)));
    }
  }

  /** Puts each label over its item, dropping those that would be unreadable or collide. */
  private placeLabels(): void {
    const width = this.host.clientWidth;
    const height = this.host.clientHeight;
    const project = (v: Vector3) => {
      const p = v.clone().project(this.camera);
      return { x: ((p.x + 1) / 2) * width, y: ((1 - p.y) / 2) * height, visible: p.z < 1 };
    };
    const span = (x: number, w: number, z: number) => {
      const a = project(new Vector3(x, 0, z));
      const b = project(new Vector3(x + w, 0, z));
      return Math.hypot(b.x - a.x, b.y - a.y);
    };
    const taken: { x: number; y: number; w: number; h: number }[] = [];
    const forced = (item: Label) => item.id === this.selected
      || (this.dimming && (item.id === this.trace?.id || !!this.trace?.peers.has(item.id)));
    // What is pointed at is placed first, so that it does not move away from under the pointer.
    const rank = (item: Label) => (item.id === this.trace?.id || item.id === this.selected ? 2 : Number(forced(item)));
    const order = [...this.items].sort((a, b) => rank(b) - rank(a) || a.priority - b.priority);
    for (const item of order) {
      const at = project(item.at());
      let show = at.visible && this.labelsShown() && at.x > 0 && at.x < width && at.y > 0 && at.y < height + 20;
      if (show && item.service && !forced(item)) show = span(item.service.x, item.service.w, item.service.y) > 70;
      if (show && item.tile && !forced(item)) show = span(item.tile.x, item.tile.w, item.tile.y) > 62;
      // A small screen draws everything smaller, so its rooms are named sooner.
      if (show && item.room && !forced(item)) show = span(item.room.x, item.room.w, item.room.y) > Math.min(52, width / 11);
      item.element.hidden = !show;
      if (!show) continue;
      if (item.width) {
        const half = new Vector3(item.width / 2, 0, 0);
        const centre = item.at();
        const [a, b] = [project(centre.clone().sub(half)), project(centre.clone().add(half))];
        item.element.style.maxWidth = `${Math.max(NAME, Math.floor(Math.hypot(b.x - a.x, b.y - a.y)) - 4)}px`;
      }
      const w = item.element.offsetWidth;
      const h2 = item.element.offsetHeight;
      const hits = (box: { x: number; y: number; w: number; h: number }) =>
        taken.some(o => box.x < o.x + o.w && box.x + box.w > o.x && box.y < o.y + o.h && box.y + box.h > o.y);
      // The names on a way in are few and matter, so under and beside the box are tried as well. Any
      // further off and a name would seem to belong to another floor.
      const gate = item.element.classList.contains('gate');
      const places: [number, number][] = [[at.x - w / 2, at.y - h2]];
      if (gate) places.push([at.x - w / 2, at.y + 10], [at.x - w - 8, at.y - h2 / 2], [at.x + 8, at.y - h2 / 2]);
      else if (item.service) places.push([at.x - w / 2, at.y + 2], [at.x - w - 8, at.y - h2 / 2], [at.x + 8, at.y - h2 / 2]);
      const boxes = places.map(([x, y]) => ({ x, y, w, h: h2 }));
      // What is pointed at stays where it was, if it still can.
      const before = rank(item) === 2 ? boxes[item.place ?? 0] : undefined;
      const box = (before && !hits(before) ? before : boxes.find(candidate => !hits(candidate))) ?? before ?? boxes[0]!;
      // Lines run into these boxes, and an unnamed one looks like a line to nothing.
      if (hits(box) && !forced(item) && !(gate && this.floor!.nodes.length <= FEW)) {
        item.element.hidden = true;
        continue;
      }
      item.place = boxes.indexOf(box);
      taken.push(box);
      item.element.style.transform = `translate(${Math.round(box.x)}px, ${Math.round(box.y)}px)`;
    }
  }

  // ---- camera and input -----------------------------------------------------------------

  /** The points that have to be in the picture. */
  protected corners(): Vector3[] {
    const corners: Vector3[] = this.floor!.rooms.flatMap(r => [
      new Vector3(r.x, 0, r.y), new Vector3(r.x + r.w, 0, r.y),
      new Vector3(r.x, 0, r.y + r.h), new Vector3(r.x + r.w, 0, r.y + r.h)]);
    for (const id of this.slabs.keys()) {
      const slab = this.slabAt(id);
      corners.push(new Vector3(slab.centre.x - slab.w / 2, slab.centre.y + 30, slab.centre.z - slab.d / 2),
        new Vector3(slab.centre.x + slab.w / 2, slab.centre.y + 30, slab.centre.z + slab.d / 2));
    }
    return corners;
  }

  private resize(): void {
    const width = this.host.clientWidth;
    const height = this.host.clientHeight;
    if (width === 0 || height === 0) return;
    this.renderer.setSize(width, height);
    this.sizeCamera(width, height);
    for (const child of this.links.children) {
      if (child instanceof Line2) child.material.resolution.set(width, height);
    }
    this.draw();
  }

  protected draw(): void {
    cancelAnimationFrame(this.frame);
    this.frame = requestAnimationFrame(() => this.render());
  }

  protected render(): void {
    if (!this.host.clientWidth) return;
    this.renderer.render(this.scene, this.camera);
    this.placeLabels();
  }

  private itemAt(clientX: number, clientY: number): string | null {
    const rect = this.renderer.domElement.getBoundingClientRect();
    const ray = new Raycaster();
    ray.setFromCamera(new Vector2(((clientX - rect.left) / rect.width) * 2 - 1, -((clientY - rect.top) / rect.height) * 2 + 1), this.camera);
    // The ray finds what is hidden too, so that is passed over.
    for (const hit of ray.intersectObjects(this.building.children, false)) {
      const id = hit.object === this.solids && hit.instanceId !== undefined
        ? this.specs[hit.instanceId]!.owner : hit.object.userData.id as string | undefined;
      if (id) return id;
    }
    return null;
  }

  private listen(): void {
    const canvas = this.renderer.domElement;
    canvas.addEventListener('pointerdown', event => {
      this.down = [event.clientX, event.clientY];
    });
    canvas.addEventListener('pointermove', event => {
      if (event.buttons) {
        this.handlers.lineHover(null);
        return;
      }
      const id = this.itemAt(event.clientX, event.clientY);
      // As on the map: a line wins over the room it crosses, anything else wins over a line.
      const lines = !id || id.startsWith('ns:') ? this.linesAt(event.clientX, event.clientY) : [];
      canvas.style.cursor = id || lines.length ? 'pointer' : 'grab';
      this.handlers.hover(lines.length ? null : id);
      this.handlers.lineHover(lines.length ? lines.flatMap(l => l.links) : null, event.clientX, event.clientY);
      this.emphasise(lines);
    });
    canvas.addEventListener('pointerleave', event => {
      this.handlers.lineHover(null);
      this.emphasise([]);
      // Moving onto a label is not leaving the picture.
      if (!this.labels.contains(event.relatedTarget as Node | null)) this.handlers.hover(null);
    });
    canvas.addEventListener('pointerup', event => {
      const start = this.down;
      this.down = null;
      if (!start || event.button !== 0 || Math.hypot(event.clientX - start[0], event.clientY - start[1]) > 5) return;
      const id = this.itemAt(event.clientX, event.clientY);
      const lines = !id || id.startsWith('ns:') ? this.linesAt(event.clientX, event.clientY) : [];
      if (lines.length) this.handlers.explain(lines.flatMap(l => l.links));
      else this.handlers.select(id);
    });
    // The wheel zooms even over a label.
    this.labels.addEventListener('wheel', event => {
      event.preventDefault();
      canvas.dispatchEvent(new WheelEvent('wheel', event));
    }, { passive: false });
    this.surface.addEventListener('keydown', event => {
      if (event.key === '+' || event.key === '=') this.zoom(1.3);
      else if (event.key === '-') this.zoom(1 / 1.3);
      else if (event.key === '0') this.reset();
      else if (!this.key(event.key)) return;
      event.preventDefault();
    });
    this.surface.addEventListener('scroll', () => this.surface.scrollTo(0, 0));
  }
}
