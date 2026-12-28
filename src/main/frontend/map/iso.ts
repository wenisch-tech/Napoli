import { MOUSE, OrthographicCamera, TOUCH, Vector3 } from 'three';
import type { RoomBox } from './plan';
import { type SceneHandlers, SceneView } from './scene';

/** True isometric: the same angle to all three axes. */
const DIRECTION = new Vector3(1, 1, 1).normalize();
/** Walls are low enough to see into every room. */
const RISE = 0.3;
/** How much higher each level of the way in stands than the one it leads to. */
const STEP = 80;
/** With no more rooms than this, every one shows its pods from the start. */
const ALL_PODS = 30;

/** The floor plan seen at a fixed isometric angle like an architecture diagram. */
export class IsoView extends SceneView {
  protected readonly camera = new OrthographicCamera(-1, 1, 1, -1, -100000, 100000);

  constructor(host: HTMLElement, handlers: SceneHandlers) {
    super(host, handlers, 'Cluster seen isometrically. Arrow keys move, plus and minus zoom, 0 shows everything.');
    this.start();
    this.controls.enableRotate = false;
    this.controls.mouseButtons = { LEFT: MOUSE.PAN, MIDDLE: MOUSE.DOLLY, RIGHT: MOUSE.PAN };
    this.controls.touches = { ONE: TOUCH.PAN, TWO: TOUCH.DOLLY_PAN };
    this.controls.minZoom = 0.05;
    this.controls.maxZoom = 4;
    // Dragging slides along the floor rather than across the screen.
    this.controls.screenSpacePanning = false;
  }

  protected step(): number {
    return STEP;
  }

  protected rise(): number {
    return RISE;
  }

  protected nearEnough(room: RoomBox): boolean {
    if ((this.floor?.rooms.length ?? 0) <= ALL_PODS) return true;
    const distance = Math.hypot(room.x + room.w / 2 - this.controls.target.x, room.y + room.h / 2 - this.controls.target.z);
    return this.camera.zoom > 0.6 && distance < 900 / this.camera.zoom;
  }

  reset(): void {
    if (!this.floor || !this.host.clientWidth) return;
    const corners = this.corners();
    const target = new Vector3();
    for (const axis of ['x', 'y', 'z'] as const) {
      target[axis] = (Math.min(...corners.map(c => c[axis])) + Math.max(...corners.map(c => c[axis]))) / 2;
    }
    const look = () => {
      this.camera.position.copy(target).addScaledVector(DIRECTION, 20000);
      this.camera.lookAt(target);
      this.camera.zoom = 1;
      this.camera.updateProjectionMatrix();
      this.camera.updateMatrixWorld();
    };
    look();
    const seen = corners.map(c => c.clone().project(this.camera));
    const [left, right] = [Math.min(...seen.map(p => p.x)), Math.max(...seen.map(p => p.x))];
    const [bottom, top] = [Math.min(...seen.map(p => p.y)), Math.max(...seen.map(p => p.y))];
    // Move the middle of the picture to the middle of the view, then scale it to fill.
    target.addScaledVector(new Vector3().setFromMatrixColumn(this.camera.matrixWorld, 0), ((left + right) / 2) * this.camera.right);
    target.addScaledVector(new Vector3().setFromMatrixColumn(this.camera.matrixWorld, 1), ((bottom + top) / 2) * this.camera.top);
    look();
    this.camera.zoom = Math.min(1.6, 1.8 / Math.max(right - left, top - bottom));
    this.camera.updateProjectionMatrix();
    this.controls.target.copy(target);
    this.controls.update();
    this.loadPods();
    this.draw();
  }

  protected zoom(factor: number): void {
    this.camera.zoom = Math.min(this.controls.maxZoom, Math.max(this.controls.minZoom, this.camera.zoom * factor));
    this.camera.updateProjectionMatrix();
    this.controls.update();
    this.loadPods();
    this.draw();
  }

  protected key(key: string): boolean {
    // Screen directions, as seen from this angle, on the floor.
    const moves: Record<string, [number, number]> = { ArrowLeft: [-1, 1], ArrowRight: [1, -1], ArrowUp: [-1, -1], ArrowDown: [1, 1] };
    const move = moves[key];
    if (!move) return false;
    const step = new Vector3(move[0], 0, move[1]).multiplyScalar(60 / this.camera.zoom);
    this.camera.position.add(step);
    this.controls.target.add(step);
    this.controls.update();
    return true;
  }

  protected sizeCamera(width: number, height: number): void {
    // One unit of the plan is one pixel at zoom 1.
    Object.assign(this.camera, { left: -width / 2, right: width / 2, top: height / 2, bottom: -height / 2 });
    this.camera.updateProjectionMatrix();
  }
}
