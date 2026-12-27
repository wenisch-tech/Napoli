import type { Box } from './layout';
import type { Point } from './batch';

const clamp = (value: number, low: number, high: number) => (low > high ? (low + high) / 2 : Math.min(high, Math.max(low, value)));

/** Control points of a smooth connector from the edge of one box to the edge of another. */
export function control(from: Box, to: Box): [Point, Point, Point, Point] {
  const gapX = Math.max(to.x - (from.x + from.w), from.x - (to.x + to.w));
  const gapY = Math.max(to.y - (from.y + from.h), from.y - (to.y + to.h));
  const inset = 14;
  if (gapY > gapX) {
    const down = to.y > from.y ? 1 : -1;
    const start: Point = [clamp(to.x + to.w / 2, from.x + inset, from.x + from.w - inset), down > 0 ? from.y + from.h : from.y];
    const end: Point = [clamp(from.x + from.w / 2, to.x + inset, to.x + to.w - inset), down > 0 ? to.y : to.y + to.h];
    const reach = Math.max(24, Math.abs(end[1] - start[1]) / 2) * down;
    return [start, [start[0], start[1] + reach], [end[0], end[1] - reach], end];
  }
  const right = to.x > from.x ? 1 : -1;
  const start: Point = [right > 0 ? from.x + from.w : from.x, clamp(to.y + to.h / 2, from.y + inset, from.y + from.h - inset)];
  const end: Point = [right > 0 ? to.x : to.x + to.w, clamp(from.y + from.h / 2, to.y + inset, to.y + to.h - inset)];
  const reach = Math.max(24, Math.abs(end[0] - start[0]) / 2) * right;
  return [start, [start[0] + reach, start[1]], [end[0] - reach, end[1]], end];
}

/**
 * The same path moved to the right of its direction, so that the two directions between a pair run
 * side by side instead of on top of each other.
 */
export function beside(points: Point[], distance: number): Point[] {
  return points.map(([x, y], i) => {
    const before = points[Math.max(0, i - 1)]!;
    const after = points[Math.min(points.length - 1, i + 1)]!;
    const length = Math.hypot(after[0] - before[0], after[1] - before[1]) || 1;
    return [x - ((after[1] - before[1]) / length) * distance, y + ((after[0] - before[0]) / length) * distance];
  });
}

/** The connector as a list of points along the curve. */
export function connector(from: Box, to: Box, steps = 28): Point[] {
  const [a, b, c, d] = control(from, to);
  return Array.from({ length: steps + 1 }, (_, i) => {
    const t = i / steps;
    const u = 1 - t;
    const at = (axis: 0 | 1) => u * u * u * a[axis] + 3 * u * u * t * b[axis] + 3 * u * t * t * c[axis] + t * t * t * d[axis];
    return [at(0), at(1)];
  });
}
