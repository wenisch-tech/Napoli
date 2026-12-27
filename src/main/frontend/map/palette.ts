import { Color } from 'three';
import type { State } from '../types';

export interface Palette {
  bg: string; room: string; tile: string; wall: string; wallSoft: string; outside: string; gate: string;
  ok: string; limited: string; blocked: string; unknown: string; hatch: string;
}

/** The colours of the current theme, read from the style sheet. */
export function palette(): Palette {
  const style = getComputedStyle(document.documentElement);
  const value = (name: string) => style.getPropertyValue(name).trim();
  return {
    bg: value('--bg'), room: value('--room'), tile: value('--tile'), wall: value('--wall'), wallSoft: value('--wall-soft'),
    outside: value('--outside'), gate: value('--gate'), ok: value('--ok'), limited: value('--limited'),
    blocked: value('--blocked'), unknown: value('--unknown'), hatch: value('--hatch')
  };
}

export function stateColor(colors: Palette, state: State): string {
  return state === 'ALLOWED' ? colors.ok : state === 'LIMITED' ? colors.limited
    : state === 'BLOCKED' ? colors.blocked : colors.unknown;
}

/** A colour partly faded into the background, for lines that should recede. */
export function faded(colors: Palette, color: string, amount: number): string {
  return `#${new Color(color).lerp(new Color(colors.bg), amount).getHexString()}`;
}

/** With more connections than this, lines are drawn quietly until something is pointed at. */
export const QUIET_ABOVE = 40;
