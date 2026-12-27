import { Mesh, MeshBasicMaterial, PerspectiveCamera, PlaneGeometry, Spherical, Vector3 } from 'three';
import type { Link } from '../types';
import type { Floor, RoomBox } from './layout';
import { QUIET_ABOVE } from './palette';
import { type SceneHandlers, SceneView, type Slab } from './scene';

const reducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches;
const ease = (t: number) => 1 - (1 - t) ** 3;
const mix = (a: number, b: number, t: number) => a + (b - a) * t;

/**
 * The floor plan seen as a building: namespaces on the ground, the gateways on a floor above the
 * rooms they lead to, the internet on top.
 */
export class SpaceView extends SceneView {
  protected readonly camera = new PerspectiveCamera(35, 1, 20, 100000);
  private level = 300;
  private animation = 0;

  constructor(host: HTMLElement, handlers: SceneHandlers) {
    super(host, handlers, 'Cluster in layers. Arrow keys turn, plus and minus zoom, 0 resets the view.');
    this.lift = 1;
    this.start();
    this.controls.maxPolarAngle = Math.PI * 0.47;
  }

  protected rise(): number {
    return Math.max(0.04, this.lift);
  }

  protected override labelsShown(): boolean {
    return this.lift > 0.6;
  }

  protected override floorGap(): number {
    return this.level;
  }

  protected arch(from: Vector3, to: Vector3): number {
    return Math.min(this.level * 0.8, 70 + from.distanceTo(to) * 0.18) * this.lift;
  }

  protected nearEnough(room: RoomBox): boolean {
    return this.lift >= 1 && this.camera.position.distanceTo(this.controls.target) <= 2200
      && new Vector3(room.x + room.w / 2, 0, room.y + room.h / 2).distanceTo(this.controls.target) < 900;
  }

  // ---- entering and leaving -------------------------------------------------------------

  /** Rises from the flat plan: the camera tips over as the layers move apart. */
  override enter(): void {
    super.enter();
    if (!reducedMotion()) this.animate(0, 1);
  }

  /** Settles back to the flat plan, then hands over to the map. */
  leave(done: () => void): void {
    if (reducedMotion() || !this.floor) done();
    else this.animate(this.lift, 0, done);
  }

  private animate(from: number, to: number, done?: () => void): void {
    cancelAnimationFrame(this.animation);
    const target = this.controls.target.clone();
    const tilted = new Spherical().setFromVector3(this.camera.position.clone().sub(target));
    const home = tilted.phi > 0.05 ? tilted : new Spherical(tilted.radius, 0.95, -0.3);
    const start = performance.now();
    this.controls.enabled = false;
    const step = (now: number) => {
      const progress = Math.min(1, (now - start) / 700);
      const t = mix(from, to, ease(progress));
      this.setLift(t);
      const view = new Spherical(home.radius, mix(0.001, home.phi, t), home.theta * t);
      this.camera.position.setFromSpherical(view).add(target);
      this.camera.lookAt(target);
      this.render();
      if (progress < 1) {
        this.animation = requestAnimationFrame(step);
        return;
      }
      this.controls.enabled = true;
      if (done) {
        // Leave the camera as it was, for the next visit.
        this.camera.position.setFromSpherical(home).add(target);
        this.camera.lookAt(target);
        this.lift = 1;
        done();
      } else {
        this.controls.update();
      }
    };
    step(start);
  }

  /** Where the internet and each gateway stand once lifted: above what they lead to. */
  protected stack(floor: Floor): void {
    const rooms = floor.rooms;
    const minX = Math.min(...rooms.map(r => r.x));
    const maxX = Math.max(...rooms.map(r => r.x + r.w));
    const minZ = Math.min(...rooms.map(r => r.y));
    const maxZ = Math.max(...rooms.map(r => r.y + r.h));
    this.level = Math.min(1400, Math.max(260, Math.max(maxX - minX, maxZ - minZ) * 0.22));

    const byName = new Map(rooms.map(r => [`ns:${r.namespace.name}`, r]));
    const centre = { x: (minX + maxX) / 2, z: (minZ + maxZ) / 2 };
    const wanted = floor.gateways.map(g => {
      const led = this.overview!.links.filter(l => l.from === g.gateway.id).map(l => byName.get(l.to)).filter((r): r is RoomBox => !!r);
      const average = (f: (r: RoomBox) => number, fallback: number) =>
        led.length ? led.reduce((sum, r) => sum + f(r), 0) / led.length : fallback;
      return { g, x: average(r => r.x + r.w / 2, centre.x), z: average(r => r.y + r.h / 2, centre.z) };
    }).sort((a, b) => a.x - b.x);

    const spacing = 260;
    let previous = -Infinity;
    const placed = wanted.map(item => {
      previous = Math.max(item.x, previous + spacing);
      return { ...item, x: previous };
    });
    const shift = placed.length
      ? placed.reduce((sum, p, i) => sum + wanted[i]!.x - p.x, 0) / placed.length : 0;
    const z = placed.length ? placed.reduce((sum, p) => sum + p.z, 0) / placed.length : centre.z;
    for (const p of placed) {
      this.stacked.set(p.g.gateway.id, { centre: new Vector3(p.x + shift, this.level, z), w: 220, h: 34, d: 110 });
    }
    const spread = placed.length ? placed[placed.length - 1]!.x - placed[0]!.x + 220 : 0;
    this.stacked.set('internet', { centre: new Vector3(centre.x, this.level * 2, z), w: Math.max(520, spread * 0.55), h: 30, d: 200 });
  }

  /** Faint sheets that show which layer is which. */
  protected override addPlates(): void {
    const gates = [...this.stacked].filter(([id]) => id !== 'internet').map(([, slab]) => slab);
    const plate = (slabs: Slab[], y: number, color: string, carries: string[]) => {
      if (!slabs.length) return;
      const minX = Math.min(...slabs.map(s => s.centre.x - s.w / 2)) - 70;
      const maxX = Math.max(...slabs.map(s => s.centre.x + s.w / 2)) + 70;
      const minZ = Math.min(...slabs.map(s => s.centre.z - s.d / 2)) - 70;
      const maxZ = Math.max(...slabs.map(s => s.centre.z + s.d / 2)) + 70;
      const mesh = new Mesh(new PlaneGeometry(maxX - minX, maxZ - minZ),
        new MeshBasicMaterial({ color, transparent: true, opacity: 0.32, depthWrite: false, side: 2 }));
      mesh.rotation.x = -Math.PI / 2;
      mesh.position.set((minX + maxX) / 2, y - 18, (minZ + maxZ) / 2);
      mesh.userData.plate = carries;
      this.building.add(mesh);
    };
    plate(gates, this.level, this.colors.wallSoft, [...this.stacked.keys()].filter(id => id !== 'internet'));
    plate([this.stacked.get('internet')!], this.level * 2, this.colors.wallSoft, ['internet']);
  }

  // ---- connections ----------------------------------------------------------------------

  protected baseLines(): { points: Vector3[]; link: Link; fade: number }[] {
    const links = this.overview!.links;
    const fade = links.length > QUIET_ABOVE ? 0.65 : 0;
    return links.flatMap(link => {
      const points = this.path(link.from, link.to);
      return points ? [{ points, link, fade }] : [];
    });
  }

  private path(from: string, to: string): Vector3[] | null {
    const lift = this.lift;
    const out = (room: RoomBox) => new Vector3(room.x + 58, 6 * lift, room.y + room.h);
    const into = (room: RoomBox) => new Vector3(room.x + room.w - 58, 6 * lift, room.y);
    const source = this.room(from);
    const target = this.room(to);
    if (from === 'internet' && this.stacked.has(to)) {
      const sky = this.slabAt('internet');
      const gate = this.slabAt(to);
      const x = Math.min(sky.centre.x + sky.w / 2 - 30, Math.max(sky.centre.x - sky.w / 2 + 30, gate.centre.x));
      return this.arc(new Vector3(x, sky.centre.y - sky.h / 2, sky.centre.z), this.anchor(to)!);
    }
    if (this.stacked.has(from) && target) {
      const gate = this.slabAt(from);
      const start = gate.centre.clone().setY(gate.centre.y - gate.h / 2);
      const end = into(target);
      const bend = Math.max(start.y * 0.45, 90 * lift);
      return this.bezier(start, start.clone().setY(bend), end.clone().setY(bend), end);
    }
    if (source && to === 'internet') {
      const sky = this.slabAt('internet');
      const start = out(source);
      const end = new Vector3(sky.centre.x - sky.w / 2 + 40, sky.centre.y - sky.h / 2, sky.centre.z);
      return this.bezier(start, start.clone().setY(this.level * 0.9 * lift), end.clone().setY(end.y - this.level * 0.5 * lift), end);
    }
    if (source && target) return this.arc(out(source), into(target));
    return null;
  }

  // ---- camera ---------------------------------------------------------------------------

  /** Looks at the whole building from the front left, close enough to fill the view. */
  private frameAll(lift: number): void {
    const floor = this.floor;
    if (!floor) return;
    this.lift = lift;
    const corners = this.corners();
    const target = new Vector3();
    for (const axis of ['x', 'y', 'z'] as const) {
      target[axis] = (Math.min(...corners.map(c => c[axis])) + Math.max(...corners.map(c => c[axis]))) / 2;
    }
    let radius = 4000;
    const view = () => {
      this.camera.position.setFromSpherical(new Spherical(radius, 0.95, -0.3)).add(target);
      this.camera.lookAt(target);
      this.camera.updateMatrixWorld();
    };
    const tan = Math.tan((this.camera.fov * Math.PI) / 360);
    for (let i = 0; i < 8; i++) {
      view();
      const seen = corners.map(c => c.clone().project(this.camera));
      const [left, right] = [Math.min(...seen.map(p => p.x)), Math.max(...seen.map(p => p.x))];
      const [bottom, top] = [Math.min(...seen.map(p => p.y)), Math.max(...seen.map(p => p.y))];
      // Move the middle of the picture to the middle of the view, then step closer or back.
      target.addScaledVector(new Vector3().setFromMatrixColumn(this.camera.matrixWorld, 0), ((left + right) / 2) * radius * tan * this.camera.aspect);
      target.addScaledVector(new Vector3().setFromMatrixColumn(this.camera.matrixWorld, 1), ((bottom + top) / 2) * radius * tan);
      radius *= Math.max(right - left, top - bottom) / 2 / 0.88;
    }
    view();
    this.controls.target.copy(target);
    this.controls.minDistance = 300;
    this.controls.maxDistance = radius * 2.5;
    this.controls.update();
  }

  reset(): void {
    this.frameAll(1);
    this.loadPods();
    this.draw();
  }

  protected zoom(factor: number): void {
    const offset = this.camera.position.clone().sub(this.controls.target).divideScalar(factor);
    offset.clampLength(this.controls.minDistance, this.controls.maxDistance);
    this.camera.position.copy(this.controls.target).add(offset);
    this.controls.update();
  }

  private turn(theta: number, phi: number): void {
    const view = new Spherical().setFromVector3(this.camera.position.clone().sub(this.controls.target));
    view.theta += theta;
    view.phi = Math.min(this.controls.maxPolarAngle, Math.max(0.05, view.phi + phi));
    this.camera.position.setFromSpherical(view).add(this.controls.target);
    this.controls.update();
  }

  protected key(key: string): boolean {
    if (key === 'ArrowLeft') this.turn(-0.12, 0);
    else if (key === 'ArrowRight') this.turn(0.12, 0);
    else if (key === 'ArrowUp') this.turn(0, -0.08);
    else if (key === 'ArrowDown') this.turn(0, 0.08);
    else return false;
    return true;
  }

  protected sizeCamera(width: number, height: number): void {
    this.camera.aspect = width / height;
    this.camera.updateProjectionMatrix();
  }
}
