import { podId, workloadOf } from './ids';
import type { Overview } from './types';

/** Whether any of the words contains the query. An empty query matches everything. */
export const matchesText = (query: string, ...words: string[]) => words.some(w => w.toLowerCase().includes(query));

/** A kind is matched from its start, and only once enough of it is typed: "sta" finds StatefulSets. */
export const matchesKind = (query: string, kind: string) => query.length >= 3 && kind.toLowerCase().startsWith(query);

export interface Match { id: string; name: string }

/** Everything the query names, best first. */
export function search(overview: Overview, query: string): Match[] {
  const found: Match[] = [];
  const add = (id: string, name: string, hit: boolean) => {
    if (hit) found.push({ id, name });
  };
  for (const n of overview.namespaces) add(`ns:${n.name}`, n.name, matchesText(query, n.name));
  for (const n of overview.namespaces) {
    for (const w of n.workloads) add(w.id, w.name, matchesText(query, w.name) || matchesKind(query, w.kind));
  }
  for (const g of overview.gateways) add(g.id, g.name, matchesText(query, g.name, ...g.hosts));
  add('internet', 'Internet', matchesText(query, 'internet'));
  for (const n of overview.namespaces) {
    for (const w of n.workloads) for (const pod of w.pods) add(podId(w.id, pod), pod, matchesText(query, pod));
  }
  const rank = (m: Match) => (m.name.toLowerCase() === query ? 0 : m.name.toLowerCase().startsWith(query) ? 1 : 2);
  return found.sort((a, b) => rank(a) - rank(b));
}

/** "w:namespace/…" and "p:namespace/…" stand in their namespace; other ids are on the map themselves. */
const onMap = (id: string) => (/^[wp]:/.test(id) ? `ns:${id.slice(2).split('/')[0]}` : id);

/**
 * The part of the cluster the matches need: they themselves and what they connect to. For a
 * namespace or gateway those are the lines on the map. A workload has connections of its own, passed
 * in as `peers`; without them its namespace's lines are used. System namespaces that are hidden
 * appear only when they are named.
 */
export function narrow(overview: Overview, matches: Match[], includeSystem: boolean,
                       peers: Map<string, string[]> = new Map()): Overview {
  const named = new Set(matches.map(m => onMap(m.id)));
  const kept = new Set(named);
  const byLines = new Set<string>();
  for (const match of matches) {
    const known = peers.get(workloadOf(match.id));
    if (known) known.forEach(id => kept.add(onMap(id)));
    else byLines.add(onMap(match.id));
  }
  for (const link of overview.links) {
    if (byLines.has(link.from)) kept.add(link.to);
    if (byLines.has(link.to)) kept.add(link.from);
  }
  const namespaces = overview.namespaces.filter(n => kept.has(`ns:${n.name}`) && (includeSystem || !n.system || named.has(`ns:${n.name}`)));
  const gateways = overview.gateways.filter(g => kept.has(g.id));
  const drawn = new Set(['internet', ...namespaces.map(n => `ns:${n.name}`), ...gateways.map(g => g.id)]);
  return { ...overview, namespaces, gateways, links: overview.links.filter(l => drawn.has(l.from) && drawn.has(l.to)) };
}
