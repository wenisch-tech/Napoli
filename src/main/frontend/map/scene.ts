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
import { Cloud, DoorOpen, Maximize, Minus, Plus } from 'lucide';
import { h, icon, replace } from '../dom';
import { iconUrl } from '../icons';
import { podId, workloadOf } from '../ids';
import { mark, STATE_LABEL } from '../states';
import { around, describe, tagText, type Trace, waysIn } from '../trace';
import type { Link, NamespaceDetail, Overview, State } from '../types';
import { animate, marks, reducedMotion } from './flow';
import type { Floor, GatewayBox, RoomBox, TileBox } from './layout';
import { faded, type Palette, palette, stateColor } from './palette';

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
/** A box standing for the internet or a gateway: where its middle is, and its size. */
export interface Slab { centre: Vector3; w: number; h: number; d: number }
interface Label { element: HTMLElement; id: string; at: () => Vector3; priority: number; room?: RoomBox; tile?: TileBox }

export const WALL = { ALL: { thick: 18, high: 64 }, SOME: { thick: 11, high: 44 }, NONE: { thick: 5, high: 14 } };
const DOOR = 40;
export const TILE_HIGH = 26;
const UP = new Vector3(0, 1, 0);
/** Between the marks on a line, and how fast they go, in units of the plan. */
const SPACING = 110;
const SPEED = 60;
/** No more marks than this, whatever the size of the cluster. */
const MARKS = 2000;
/** How far the two directions between a pair are moved apart. */
const APART = 7;

const keyOf = (link: Link) => `${link.from} ${link.to} ${link.state}`;

/** A connection as it is drawn. */
interface Path { link: Link; points: Vector3[]; color: Color; width: number; line: Line2 }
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
  protected floor: Floor | null = null;
  protected overview: Overview | null = null;
  protected colors = palette();
  protected trace: Trace | null = null;
  /** While the picture is narrowed to the trace: what is left of it. */
  protected left: ((id: string) => boolean) | null = null;
  /** Where the internet and the gateways stand. */
  protected readonly stacked = new Map<string, Slab>();
  /** 0 keeps everything on the floor; 1 lifts the gateways and the internet to their own layers. */
  protected lift = 0;
  protected framed = false;
  /** Lines stay visible through walls. */
  protected onTop = false;

  private readonly scene = new Scene();
  private readonly surface: HTMLElement;
  private readonly readout = h('p', { class: 'readout', role: 'status', hidden: true });
  protected readonly building = new Group();
  private readonly links = new Group();
  /** The marks that travel along the lines. */
  private readonly marker = new InstancedMesh(new ConeGeometry(6, 15, 8), new MeshBasicMaterial(), MARKS);
  private paths: Path[] = [];
  private hovered = new Set<string>();
  private readonly cube = new BoxGeometry(1, 1, 1);
  private readonly cone = new ConeGeometry(9, 24, 10);
  private readonly sheet = new PlaneGeometry(1, 1).rotateX(-Math.PI / 2);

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

  /** Says where the internet and each gateway go. */
  protected abstract stack(floor: Floor): void;
  /** Height of walls and blocks, as a share of full height. */
  protected abstract rise(): number;
  /** The connections shown while nothing is traced. */
  protected abstract baseLines(): { points: Vector3[]; link: Link; fade: number }[];
  /** How high a traced connection arches between two points. */
  protected abstract arch(from: Vector3, to: Vector3): number;
  /** Whether a room is seen closely enough for its pods to be worth fetching. */
  protected abstract nearEnough(room: RoomBox): boolean;
  protected abstract zoom(factor: number): void;
  /** Frames the whole floor. */
  abstract reset(): void;
  /** Handles a key press on the picture; false if the key means nothing here. */
  protected abstract key(key: string): boolean;
  protected abstract sizeCamera(width: number, height: number): void;
  protected labelsShown(): boolean { return true; }
  protected addPlates(): void {}

  // ---- what the application asks --------------------------------------------------------

  /** @param refit frame the picture again, when what it holds has been narrowed or widened */
  show(floor: Floor | null, overview: Overview, refit = false): void {
    this.floor = floor;
    this.overview = overview;
    this.trace = null;
    this.left = null;
    this.readout.hidden = true;
    this.details.clear();
    this.build();
    if (refit && this.framed) this.reset();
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
    this.markLabels();
    if (id && reveal) {
      const at = this.anchor(workloadOf(id));
      if (at) {
        const move = at.clone().sub(this.controls.target).setY(0);
        this.camera.position.add(move);
        this.controls.target.add(move);
        this.controls.update();
      }
    }
    this.draw();
  }

  protected there(id: string): boolean {
    return !this.left || this.left(id);
  }

  /** As on the map: the rest is quietened, or with `only`, not drawn at all. */
  showTrace(trace: Trace | null, only = false): void {
    this.trace = trace && this.anchor(trace.id) ? trace : null;
    this.left = only && this.trace ? around(this.trace) : null;
    this.readout.hidden = !this.trace;
    if (this.trace) {
      const hidden = [...this.trace.peers.keys()].filter(id => !this.anchor(id)).length;
      this.readout.textContent = describe(this.trace, hidden);
    }
    this.repaint();
    this.placeBlocks();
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
    this.stacked.clear();
    this.details.clear();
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
    this.stack(floor);
    this.furnish(floor);
    this.solids = new InstancedMesh(this.cube, new MeshLambertMaterial(), this.specs.length);
    this.solids.frustumCulled = false;
    this.building.add(this.solids);

    for (const [id, slab] of this.stacked) {
      const mesh = new Mesh(this.cube, new MeshLambertMaterial({ color: id === 'internet' ? this.colors.outside : this.colors.gate }));
      mesh.userData.id = id;
      mesh.scale.set(slab.w, slab.h, slab.d);
      this.blocks.set(id, mesh);
      this.building.add(mesh);
    }
    for (const room of floor.rooms) {
      for (const tile of room.tiles) {
        const mesh = new Mesh(this.sheet, new MeshBasicMaterial({ map: texture(tile.workload.kind, () => this.draw()), transparent: true }));
        mesh.scale.set(ICON, 1, ICON);
        mesh.userData.id = tile.workload.id;
        // The far right corner, clear of the name in the middle and the pods along the front.
        mesh.position.set(tile.x + tile.w - 36, 0, tile.y + 34);
        this.icons.push({ mesh, namespace: room.namespace.name });
        this.building.add(mesh);
      }
    }
    this.addPlates();
    this.paintSolids();
    this.placeBlocks();
    this.label(floor);
    this.connect();
    this.loadPods();
  }

  private furnish(floor: Floor): void {
    const incoming = new Set(this.overview!.links.map(l => l.to));
    const outgoing = new Set(this.overview!.links.map(l => l.from));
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
      // A wall along x, broken by a door or, for an unprotected room, into dashes.
      const along = (z: number, door: number | null) => {
        const spans: [number, number][] = [];
        if (door !== null && !open) spans.push([room.x, door - DOOR / 2], [door + DOOR / 2, room.x + room.w]);
        else if (open) for (let x = room.x; x < room.x + room.w; x += 56) spans.push([x, Math.min(x + 34, room.x + room.w)]);
        else spans.push([room.x, room.x + room.w]);
        for (const [from, to] of spans) add(from, z - thick / 2, to - from, thick, high, color);
      };
      along(room.y, incoming.has(id) ? room.x + room.w - 58 : null);
      along(room.y + room.h, outgoing.has(id) ? room.x + 58 : null);
      for (const x of [room.x, room.x + room.w]) {
        if (open) for (let z = room.y; z < room.y + room.h; z += 56) add(x - thick / 2, z, thick, Math.min(34, room.y + room.h - z), high, color);
        else add(x - thick / 2, room.y, thick, room.h, high, color);
      }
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
      // Of no size, it is neither seen nor pointed at.
      if (this.there(spec.owner)) dummy.scale.set(spec.w, flat ? spec.h : spec.h * rise, spec.d);
      else dummy.scale.setScalar(0);
      dummy.updateMatrix();
      solids.setMatrixAt(i, dummy.matrix);
      color.set(this.colors[spec.color]);
      // Extruded walls carry far more colour than lines on the plan, so they are toned down.
      if (spec.color === 'wall') color.lerp(background, 0.25);
      if (this.quiet(spec.namespace, involved)) color.lerp(background, 0.7);
      if (this.trace?.id === spec.owner) color.lerp(new Color(this.colors.wall), flat ? 0.05 : 0.6);
      solids.setColorAt(i, color);
    });
    solids.instanceMatrix.needsUpdate = true;
    if (solids.instanceColor) solids.instanceColor.needsUpdate = true;
    solids.computeBoundingSphere();

    for (const { mesh, namespace } of this.icons) {
      mesh.visible = this.there(mesh.userData.id as string);
      mesh.position.y = TILE_HIGH * rise + 1;
      (mesh.material as MeshBasicMaterial).opacity = this.quiet(namespace, involved) ? 0.25 : 1;
    }
    for (const cube of this.pods.values()) cube.position.y = TILE_HIGH * rise + POD / 2;
  }

  /** The namespaces the traced connections touch, or null when nothing is traced. */
  private involved(): Set<string> | null {
    if (!this.trace) return null;
    const names = new Set<string>();
    for (const id of [this.trace.id, ...this.trace.peers.keys()]) {
      if (id.startsWith('ns:')) names.add(id.slice(3));
      else if (id.startsWith('w:')) names.add(id.slice(2).split('/')[0]!);
    }
    return names;
  }

  /** The internet column and gateway boxes of the flat plan, moved towards their layers by the lift. */
  protected slabAt(id: string): Slab {
    const floor = this.floor!;
    const up = this.stacked.get(id)!;
    const flatBox = id === 'internet' ? floor.internet : floor.gateways.find(g => g.gateway.id === id) as GatewayBox;
    const t = this.lift;
    return {
      centre: new Vector3(mix(flatBox.x + flatBox.w / 2, up.centre.x, t), mix(up.h / 2, up.centre.y, t),
        mix(flatBox.y + flatBox.h / 2, up.centre.z, t)),
      w: mix(flatBox.w, up.w, t), h: up.h, d: mix(flatBox.h, up.d, t)
    };
  }

  private placeBlocks(): void {
    for (const [id, mesh] of this.blocks) {
      mesh.visible = this.there(id);
      const slab = this.slabAt(id);
      mesh.position.copy(slab.centre);
      mesh.scale.set(slab.w, slab.h, slab.d);
    }
    for (const child of this.building.children) {
      const carries = child.userData.plate as string[] | undefined;
      if (carries) child.visible = this.lift > 0.95 && carries.some(id => this.there(id));
    }
  }

  // ---- connections ----------------------------------------------------------------------

  protected room(id: string): RoomBox | undefined {
    return this.floor?.rooms.find(r => `ns:${r.namespace.name}` === id);
  }

  /** The point a traced connection starts or ends at. */
  protected anchor(id: string): Vector3 | null {
    const floor = this.floor;
    if (!floor) return null;
    if (this.stacked.has(id)) {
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

  protected bezier(a: Vector3, b: Vector3, c: Vector3, d: Vector3): Vector3[] {
    return Array.from({ length: 33 }, (_, i) => {
      const t = i / 32;
      const u = 1 - t;
      return new Vector3()
        .addScaledVector(a, u * u * u).addScaledVector(b, 3 * u * u * t)
        .addScaledVector(c, 3 * u * t * t).addScaledVector(d, t * t * t);
    });
  }

  /** An arc between items on one layer, an S-curve between layers. */
  protected arc(from: Vector3, to: Vector3): Vector3[] {
    if (this.lift > 0 && Math.abs(from.y - to.y) > this.floorGap() * 0.4) {
      const middle = (from.y + to.y) / 2;
      return this.bezier(from, from.clone().setY(middle), to.clone().setY(middle), to);
    }
    const height = this.arch(from, to);
    return this.bezier(from, from.clone().setY(from.y + height), to.clone().setY(to.y + height), to);
  }

  /** Height between two layers. */
  protected floorGap(): number { return 0; }

  /** Draws the plan's connections, or the traced item's while something is traced. */
  protected connect(): void {
    this.disposeGroup(this.links);
    this.paths = [];
    this.marker.count = 0;
    if (!this.floor || !this.overview) return;
    if (this.trace) {
      const own = this.anchor(this.trace.id)!;
      // As on the map: the way in from outside, when the rest of the picture is gone.
      for (const gateway of this.left ? waysIn(this.trace) : []) {
        const to = this.anchor(gateway);
        if (!to) continue;
        const sky = this.slabAt('internet');
        const from = sky.centre.clone().setY(sky.centre.y - sky.h / 2);
        this.line(this.arc(from, to), { from: 'internet', to: gateway, state: 'ALLOWED', ports: '' }, 3.5, 0);
      }
      for (const [id, peer] of this.trace.peers) {
        const other = this.anchor(id);
        if (!other || other.distanceTo(own) < 1) continue;
        // Seen along the line, each direction keeps to its own side of it.
        const both = !!peer.in && !!peer.out;
        const draw = (from: Vector3, to: Vector3, link: Link) => {
          const points = this.arc(from, to);
          if (both) {
            const aside = new Vector3().crossVectors(UP, to.clone().sub(from));
            if (aside.lengthSq() < 1) aside.set(1, 0, 0);
            aside.setLength(APART);
            points.forEach(p => p.add(aside));
          }
          this.line(points, link, 3.5, 0);
        };
        if (peer.in) draw(other, own, { from: id, to: this.trace.id, state: peer.in, ports: '' });
        if (peer.out) draw(own, other, { from: this.trace.id, to: id, state: peer.out, ports: '' });
      }
    } else {
      for (const { points, link, fade } of this.baseLines()) this.line(points, link, 2, fade);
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
      if (this.hovered.size && !this.hovered.has(keyOf(path.link))) continue;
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
    material.depthTest = !this.onTop;
    material.transparent = this.onTop;
  }

  /** Lines under the pointer are drawn heavier. */
  private widen(): void {
    for (const path of this.paths) {
      path.line.material.linewidth = this.hovered.has(keyOf(path.link)) ? path.width * 2 : path.width;
    }
  }

  private emphasise(keys: string[]): void {
    if (keys.length === this.hovered.size && keys.every(k => this.hovered.has(k))) return;
    this.hovered = new Set(keys);
    this.widen();
    this.paintMarks(performance.now() / 1000);
    this.draw();
  }

  private line(points: Vector3[], link: Link, width: number, fade: number): void {
    const state = link.state;
    const full = stateColor(this.colors, state);
    const color = new Color(fade ? faded(this.colors, full, fade) : full);
    const geometry = new LineGeometry();
    geometry.setPositions(points.flatMap(p => [p.x, p.y, p.z]));
    const material = new LineMaterial({
      color: color.getHex(), linewidth: width, depthTest: !this.onTop, transparent: this.onTop,
      dashed: state === 'LIMITED' || state === 'UNKNOWN',
      dashSize: state === 'LIMITED' ? 24 : 6, gapSize: state === 'LIMITED' ? 14 : 12
    });
    material.resolution.set(this.host.clientWidth || 1, this.host.clientHeight || 1);
    const line = new Line2(geometry, material);
    line.computeLineDistances();
    line.frustumCulled = false;
    line.renderOrder = 2;

    const tip = points[points.length - 1]!;
    const direction = tip.clone().sub(points[Math.max(0, points.length - 3)]!).normalize();
    const head = new Mesh(this.cone, new MeshBasicMaterial({ color, depthTest: !this.onTop, transparent: this.onTop }));
    head.position.copy(tip).addScaledVector(direction, -12);
    head.quaternion.setFromUnitVectors(UP, direction);
    head.renderOrder = 2;
    this.links.add(line, head);
    this.paths.push({ link, points, color, width, line });
  }

  /** The connections whose line passes under the pointer. */
  private linesAt(clientX: number, clientY: number): Link[] {
    // A hovered item's lines vanish as the pointer leaves it, so only a selection's can be pointed at.
    if (this.trace && !(this.selected && this.trace.id === workloadOf(this.selected))) return [];
    const rect = this.renderer.domElement.getBoundingClientRect();
    const x = clientX - rect.left;
    const y = clientY - rect.top;
    const near: { link: Link; distance: number }[] = [];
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
      if (distance < 7) near.push({ link: path.link, distance });
    }
    const closest = Math.min(...near.map(n => n.distance));
    return near.filter(n => n.distance <= closest + 1.5).map(n => n.link);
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
    if (!this.floor || !this.framed) return;
    for (const room of this.floor.rooms) {
      const name = room.namespace.name;
      if (this.details.has(name) || !room.tiles.length || !this.nearEnough(room)) continue;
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
      cube.visible = this.there(id);
      material.color.set(chosen ? this.colors.wall : cube.userData.ready ? this.colors.ok : this.colors.limited);
      cube.scale.setScalar(chosen ? POD * 1.45 : POD);
    }
  }

  // ---- labels ---------------------------------------------------------------------------

  private label(floor: Floor): void {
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
    this.items.push({ element: button('internet', 'sky', icon(Cloud), h('span', {}, 'Internet')), id: 'internet', at: top('internet'), priority: 0 });
    for (const g of floor.gateways) {
      const name = g.gateway.id.startsWith('gw:svc:') ? g.gateway.name.split('/')[1]! : g.gateway.name;
      this.items.push({ element: button(g.gateway.id, 'gate', icon(DoorOpen), h('span', {}, name)), id: g.gateway.id, at: top(g.gateway.id), priority: 1 });
    }
    for (const room of floor.rooms) {
      const n = room.namespace;
      const id = `ns:${n.name}`;
      const way = (word: string, state: State | null) => state && h('span', { class: 'way' }, word, mark(state, `${word} internet: ${STATE_LABEL[state]}`));
      const element = button(id, 'room3', h('span', { class: 'name' }, n.name),
        h('span', { class: 'ways' }, way('from', n.internetIn) || '', way('to', n.workloads.length ? n.internetOut : null) || ''));
      this.items.push({
        element, id, room, priority: 2,
        at: () => new Vector3(room.x + room.w / 2, WALL[n.ingress].high * this.rise(), room.y + 20)
      });
      for (const tile of room.tiles) {
        this.items.push({
          element: button(tile.workload.id, 'tile3', h('span', { class: 'name' }, tile.workload.name)), id: tile.workload.id, tile, priority: 3,
          at: () => new Vector3(tile.x + tile.w / 2, TILE_HIGH * this.rise() + 4, tile.y + tile.h / 2)
        });
      }
    }
    replace(this.labels, this.items.map(i => i.element));
    this.markLabels();
  }

  private markLabels(): void {
    const involved = this.involved();
    for (const item of this.items) {
      const namespace = item.room?.namespace.name ?? (item.id.startsWith('w:') ? item.id.slice(2).split('/')[0] : undefined);
      const peer = this.trace?.peers.get(item.id);
      const traced = item.id === this.trace?.id;
      const quiet = this.trace
        ? !traced && !peer && !(namespace && involved!.has(namespace))
        : !!namespace && !!this.matches && !this.matches.has(namespace);
      // Narrowed, whatever is still drawn belongs to the selection.
      item.element.classList.toggle('dim', quiet && !this.left);
      item.element.classList.toggle('traced', traced);
      item.element.classList.toggle('selected', item.id === this.selected);
      item.element.classList.toggle('found', this.found.has(item.id));
      item.element.querySelector(':scope > .tag')?.remove();
      if (peer) item.element.append(h('span', { class: 'tag' }, tagText(peer)));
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
    const forced = (item: Label) => item.id === this.trace?.id || item.id === this.selected || !!this.trace?.peers.has(item.id);
    const order = [...this.items].sort((a, b) => Number(forced(b)) - Number(forced(a)) || a.priority - b.priority);
    for (const item of order) {
      const at = project(item.at());
      let show = this.there(item.id) && at.visible && this.labelsShown() && at.x > 0 && at.x < width && at.y > 0 && at.y < height + 20;
      if (show && item.tile && !forced(item)) show = span(item.tile.x, item.tile.w, item.tile.y) > 80;
      if (show && item.room && !forced(item)) show = span(item.room.x, item.room.w, item.room.y) > 52;
      item.element.hidden = !show;
      if (!show) continue;
      const w = item.element.offsetWidth;
      const h2 = item.element.offsetHeight;
      const box = { x: at.x - w / 2, y: at.y - h2, w, h: h2 };
      const collides = taken.some(o => box.x < o.x + o.w && box.x + box.w > o.x && box.y < o.y + o.h && box.y + box.h > o.y);
      if (collides && !forced(item)) {
        item.element.hidden = true;
        continue;
      }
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
    for (const id of this.stacked.keys()) {
      const slab = this.slabAt(id);
      corners.push(new Vector3(slab.centre.x - slab.w / 2, slab.centre.y + 60, slab.centre.z - slab.d / 2),
        new Vector3(slab.centre.x + slab.w / 2, slab.centre.y + 60, slab.centre.z + slab.d / 2));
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
      if (id && this.there(id)) return id;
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
      this.handlers.lineHover(lines.length ? lines : null, event.clientX, event.clientY);
      this.emphasise(lines.map(keyOf));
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
      if (lines.length) this.handlers.explain(lines);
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
