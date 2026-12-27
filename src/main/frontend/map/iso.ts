import { MOUSE, OrthographicCamera, TOUCH, Vector3 } from 'three';
import type { Link } from '../types';
import type { Floor, RoomBox } from './layout';
import { QUIET_ABOVE } from './palette';
import { type SceneHandlers, SceneView } from './scene';

/** A connection as the flat map routes it, in right angles between the rooms. */
export interface FloorRoute { link: Link; points: [number, number][] }

/** True isometric: the same angle to all three axes. */
const DIRECTION = new Vector3(1, 1, 1).normalize();
/** Walls are low enough to see into every room. */
const RISE = 0.6;
/** With no more rooms than this, every one shows its pods from the start. */
const ALL_PODS = 30;

/** The floor plan on one level, seen at a fixed isometric angle like an architecture diagram. */
export class IsoView extends SceneView {
  protected readonly camera = new OrthographicCamera(-1, 1, 1, -1, -100000, 100000);
  /** The map's lines, laid flat on the floor. */
  routes: FloorRoute[] = [];

  constructor(host: HTMLElement, handlers: SceneHandlers) {
    super(host, handlers, 'Cluster seen isometrically. Arrow keys move, plus and minus zoom, 0 shows everything.');
    this.onTop = true;
    this.start();
    this.controls.enableRotate = false;
    this.controls.mouseButtons = { LEFT: MOUSE.PAN, MIDDLE: MOUSE.DOLLY, RIGHT: MOUSE.PAN };
    this.controls.touches = { ONE: TOUCH.PAN, TWO: TOUCH.DOLLY_PAN };
    this.controls.minZoom = 0.05;
    this.controls.maxZoom = 4;
    // Dragging slides along the floor rather than across the screen.
    this.controls.screenSpacePanning = false;
  }

  protected stack(floor: Floor): void {
    const flat = (x: number, y: number, w: number, d: number, h: number) =>
      ({ centre: new Vector3(x + w / 2, h / 2, y + d / 2), w, h, d });
    const { internet } = floor;
    this.stacked.set('internet', flat(internet.x, internet.y, internet.w, internet.h, 14));
    for (const g of floor.gateways) this.stacked.set(g.gateway.id, flat(g.x, g.y, g.w, g.h, 34));
  }

  protected rise(): number {
    return RISE;
  }

  protected arch(from: Vector3, to: Vector3): number {
    return Math.min(260, 50 + from.distanceTo(to) * 0.1);
  }

  protected baseLines(): { points: Vector3[]; link: Link; fade: number }[] {
    const fade = this.routes.length > QUIET_ABOVE ? 0.55 : 0;
    return this.routes.map(route => ({
      points: distinct(route.points).map(([x, z]) => new Vector3(x, 6, z)), link: route.link, fade
    }));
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

/** Takes repeated points out of a route, so that its dashes and arrow head come out right. */
function distinct(points: [number, number][]): [number, number][] {
  return points.filter((p, i) => i === 0 || Math.hypot(p[0] - points[i - 1]![0], p[1] - points[i - 1]![1]) > 0.5);
}
