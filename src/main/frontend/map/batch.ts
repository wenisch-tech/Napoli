import { BufferAttribute, BufferGeometry, Color } from 'three';

export type Point = [number, number];

/** Collects flat coloured shapes into one geometry. World y grows downwards, as on the page. */
export class Batch {
  private readonly positions: number[] = [];
  private readonly colors: number[] = [];
  private readonly color = new Color();

  private vertex(x: number, y: number, z: number): void {
    this.positions.push(x, -y, z);
    this.colors.push(this.color.r, this.color.g, this.color.b);
  }

  triangle(a: Point, b: Point, c: Point, color: string, z: number): void {
    this.color.set(color);
    this.vertex(a[0], a[1], z);
    this.vertex(b[0], b[1], z);
    this.vertex(c[0], c[1], z);
  }

  rect(x: number, y: number, w: number, h: number, color: string, z: number): void {
    this.triangle([x, y], [x, y + h], [x + w, y + h], color, z);
    this.triangle([x, y], [x + w, y + h], [x + w, y], color, z);
  }

  segment(from: Point, to: Point, width: number, color: string, z: number): void {
    const dx = to[0] - from[0];
    const dy = to[1] - from[1];
    const length = Math.hypot(dx, dy);
    if (length === 0) return;
    const nx = (-dy / length) * (width / 2);
    const ny = (dx / length) * (width / 2);
    this.triangle([from[0] + nx, from[1] + ny], [from[0] - nx, from[1] - ny], [to[0] - nx, to[1] - ny], color, z);
    this.triangle([from[0] + nx, from[1] + ny], [to[0] - nx, to[1] - ny], [to[0] + nx, to[1] + ny], color, z);
  }

  /**
   * A path of horizontal and vertical stretches, optionally dashed. Dashes are aligned to the world
   * rather than to the path, so connections sharing a stretch stay dashed instead of filling it in.
   */
  path(points: Point[], width: number, color: string, z: number, dash?: [number, number]): void {
    for (let i = 1; i < points.length; i++) {
      const from = points[i - 1]!;
      const to = points[i]!;
      const length = Math.hypot(to[0] - from[0], to[1] - from[1]);
      if (length === 0) continue;
      const at = (d: number): Point => [from[0] + ((to[0] - from[0]) * d) / length, from[1] + ((to[1] - from[1]) * d) / length];
      if (!dash) {
        // Lengthen by half a width so corners close.
        this.segment(at(-width / 2), at(length + width / 2), width, color, z);
        continue;
      }
      const period = dash[0] + dash[1];
      const axis = Math.abs(to[0] - from[0]) > Math.abs(to[1] - from[1]) ? 0 : 1;
      const sign = Math.sign(to[axis] - from[axis]);
      const low = Math.min(from[axis], to[axis]);
      const high = Math.max(from[axis], to[axis]);
      for (let k = Math.floor(low / period) * period; k < high; k += period) {
        const start = Math.max(low, k);
        const end = Math.min(high, k + dash[0]);
        if (end > start) {
          this.segment(at((start - from[axis]) * sign), at((end - from[axis]) * sign), width, color, z);
        }
      }
    }
  }

  /** A path along a curve, the dash pattern running on from piece to piece. */
  flow(points: Point[], width: number, color: string, z: number, dash?: [number, number]): void {
    let phase = 0;
    for (let i = 1; i < points.length; i++) {
      const from = points[i - 1]!;
      const to = points[i]!;
      const length = Math.hypot(to[0] - from[0], to[1] - from[1]);
      if (length === 0) continue;
      if (!dash) {
        this.segment(from, to, width, color, z);
        continue;
      }
      const at = (d: number): Point => [from[0] + ((to[0] - from[0]) * d) / length, from[1] + ((to[1] - from[1]) * d) / length];
      const period = dash[0] + dash[1];
      for (let d = -phase; d < length; d += period) {
        const start = Math.max(0, d);
        const end = Math.min(length, d + dash[0]);
        if (end > start) this.segment(at(start), at(end), width, color, z);
      }
      phase = (phase + length) % period;
    }
  }

  build(): BufferGeometry {
    const geometry = new BufferGeometry();
    geometry.setAttribute('position', new BufferAttribute(new Float32Array(this.positions), 3));
    geometry.setAttribute('color', new BufferAttribute(new Float32Array(this.colors), 3));
    return geometry;
  }
}
