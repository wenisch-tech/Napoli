/**
 * The marks that travel along a connection from sender to receiver, so that the direction can be
 * read without following the line to its arrow head.
 */

export type XYZ = [number, number, number];

export const reducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches;

/**
 * Visits the places of the marks on a path. They are counted back from its end, so connections
 * that run together into one destination move as one line instead of blurring each other.
 *
 * @param travelled how far the marks have moved since the start of the animation
 * @param margin    kept free at the end, where the arrow head is
 */
export function marks(points: XYZ[], spacing: number, travelled: number, margin: number,
                      visit: (at: XYZ, direction: XYZ) => void): void {
  const lengths = points.slice(1).map((p, i) => Math.hypot(p[0] - points[i]![0], p[1] - points[i]![1], p[2] - points[i]![2]));
  const total = lengths.reduce((sum, l) => sum + l, 0);
  // Distance back from the end; it shrinks as the mark moves on.
  let back = spacing - (travelled % spacing);
  while (back < margin) back += spacing;
  let after = 0;
  for (let i = lengths.length - 1; i >= 0 && back <= total; i--) {
    const length = lengths[i]!;
    const from = points[i]!;
    const to = points[i + 1]!;
    for (; length > 0 && back <= after + length; back += spacing) {
      const t = 1 - (back - after) / length;
      visit([from[0] + (to[0] - from[0]) * t, from[1] + (to[1] - from[1]) * t, from[2] + (to[2] - from[2]) * t],
        [(to[0] - from[0]) / length, (to[1] - from[1]) / length, (to[2] - from[2]) / length]);
    }
    after += length;
  }
}

/** Calls back some thirty times a second, with the seconds passed, while there is something to move. */
export function animate(frame: (seconds: number) => void): void {
  let last = 0;
  const step = (now: number) => {
    requestAnimationFrame(step);
    if (now - last < 32 || reducedMotion()) return;
    last = now;
    frame(now / 1000);
  };
  requestAnimationFrame(step);
}
