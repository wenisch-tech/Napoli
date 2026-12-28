import { PerspectiveCamera, Spherical, Vector3 } from 'three';
import type { Floor, RoomBox } from './plan';
import { type SceneHandlers, SceneView } from './scene';

const reducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches;
const ease = (t: number) => 1 - (1 - t) ** 3;
const mix = (a: number, b: number, t: number) => a + (b - a) * t;

/** How far the view is tipped from straight above: further, and the levels stand clear of each other. */
const TILT = 0.92;
/**
 * The floor plan seen as a building that can be turned: namespaces on the ground, every door raised over
 * what it leads to, and the outside above them all.
 */
export class SpaceView extends SceneView {
  protected readonly camera = new PerspectiveCamera(35, 1, 20, 100000);
  private animation = 0;

  constructor(host: HTMLElement, handlers: SceneHandlers) {
    super(host, handlers, 'Cluster in layers. Arrow keys turn, plus and minus zoom, 0 resets the view.');
    this.lift = 1;
    this.start();
    this.controls.maxPolarAngle = Math.PI * 0.47;
  }

  protected rise(): number {
    return Math.max(0.04, this.lift * 0.4);
  }

  protected override labelsShown(): boolean {
    return this.lift > 0.6;
  }

  protected step(floor: Floor): number {
    // Higher over a wide plan, so that the levels still part when all of it is in view.
    return Math.min(260, Math.max(140, floor.bounds.w * 0.14));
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
    const home = tilted.phi > 0.05 ? tilted : new Spherical(tilted.radius, TILT, -0.22);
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
      this.camera.position.setFromSpherical(new Spherical(radius, TILT, -0.22)).add(target);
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
