/** Words and symbols for the objects on a way in, shared by every view. */
import { DoorOpen, LogIn, Route, Waypoints } from 'lucide';
import type { Gateway, Level } from './types';

export const LEVEL_NAME: Record<Level, string> = {
  ENTRANCE: 'Entrance', GATEWAY: 'Gateway', ROUTE: 'Route', SERVICE: 'Service'
};

export const LEVEL_ICON = { ENTRANCE: LogIn, GATEWAY: DoorOpen, ROUTE: Route, SERVICE: Waypoints };

/** How far in a level stands: the entrances first, then each gateway and its routes in turn. */
export const depthOf = (node: Gateway) =>
  node.level === 'ENTRANCE' ? 0 : node.level === 'GATEWAY' ? 1 + 2 * node.tier : 2 + 2 * node.tier;

/** A gateway behind another one, and its routes, are called inner. */
export const stepName = (level: Level, tier: number) => (tier ? `Inner ${LEVEL_NAME[level].toLowerCase()}` : LEVEL_NAME[level]);

const TAG_WORDS: Record<string, string> = {
  private: 'private address',
  'not-exposed': 'not exposed',
  unseen: 'entrance not visible',
  unreadable: 'details not readable',
  missing: 'does not exist',
  'not-accepted': 'not accepted',
  outside: 'load balancer outside',
  blocked: 'blocked by policy'
};

export const TAG_HELP: Record<string, string> = {
  private: 'Reachable from your network; from the internet only if something forwards to it.',
  'not-exposed': 'Nothing gives it an address outside the cluster, so it is not a way in.',
  unseen: 'Napoli may not read what leads to it, so whether it can be reached cannot be told.',
  unreadable: 'Something refers to it, but Napoli may not read it.',
  missing: 'Something refers to it, but it is not in the cluster.',
  'not-accepted': 'Its Gateway reports that it has not accepted this route, so nothing arrives through it.',
  outside: 'The address it reports belongs to no Service, so the load balancer is outside the cluster.',
  blocked: 'Network policy stops what would arrive this way.'
};

/** What is notable about an object, in words. */
export const tagWords = (node: Gateway) => node.tags.filter(t => TAG_WORDS[t]).map(t => ({ tag: t, word: TAG_WORDS[t]! }));

/** No way in from outside leads through it. */
export const isClosed = (node: Gateway | undefined) => !!node?.tags.includes('closed');
