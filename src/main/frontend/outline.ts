import { ChevronRight, Cloud, Plus } from 'lucide';
import { h, icon, replace } from './dom';
import { kindIcon } from './icons';
import { podId } from './ids';
import type { Match } from './filter';
import { isClosed, LEVEL_ICON } from './ways';
import { mark, STATE_LABEL } from './states';
import type { Gateway, ListedPolicy, NamespaceSummary, Overview, State } from './types';

export const FILTERS = [
  { key: 'exposed', label: 'Reachable from outside', test: (n: NamespaceSummary) => n.internetIn !== null && n.internetIn !== 'BLOCKED' },
  { key: 'egress', label: 'Can reach outside', test: (n: NamespaceSummary) => n.pods > 0 && n.internetOut !== 'BLOCKED' },
  { key: 'open', label: 'Unprotected', test: (n: NamespaceSummary) => n.pods > 0 && n.ingress === 'NONE' && n.egress === 'NONE' }
] as const;

export type FilterKey = typeof FILTERS[number]['key'];

/** Rooms that satisfy every chosen filter. */
export function matching(namespaces: NamespaceSummary[], filters: Set<FilterKey>): NamespaceSummary[] {
  return namespaces.filter(n => FILTERS.every(f => !filters.has(f.key) || f.test(n)));
}

export interface OutlineHandlers {
  focus(id: string): void;
  hover(id: string | null): void;
  filter(filters: Set<FilterKey>): void;
  /** A policy was chosen from the list. */
  policy(policy: ListedPolicy): void;
  /** Start a new policy. */
  create(): void;
}

const keyOf = (p: ListedPolicy) => `${p.kind}/${p.namespace}/${p.name}`;

/** The same facts as the floor plan, as a list that works with a keyboard and a screen reader. */
export class Outline {
  private readonly filters = new Set<FilterKey>();
  /** Namespaces and objects on ways in that were unfolded; everything else starts closed. */
  private readonly opened = new Set<string>();
  private readonly tree = h('nav', { 'aria-label': 'Cluster outline' });
  private overview: Overview | null = null;
  private includeSystem = false;
  private current = '';
  /** Ids named by the search, or null while nothing is typed. */
  private found: Set<string> | null = null;
  private readonly policyList = h('div', { class: 'outline-policies-list' });
  private readonly policyHeading = h('h2', {}, 'Policies');
  private policies: ListedPolicy[] | null = null;
  private query = '';
  private chosenPolicy = '';

  constructor(element: HTMLElement, private readonly handlers: OutlineHandlers) {
    const chips = FILTERS.map(f => {
      const chip = h('button', { type: 'button', class: 'chip', 'aria-pressed': 'false' }, f.label);
      chip.addEventListener('click', () => {
        if (!this.filters.delete(f.key)) this.filters.add(f.key);
        chip.setAttribute('aria-pressed', String(this.filters.has(f.key)));
        this.render();
        this.handlers.filter(this.filters);
      });
      return chip;
    });
    // Policies keep their place at the bottom, however long the list of namespaces is.
    replace(element,
      h('div', { class: 'outline-scroll' },
        h('div', { class: 'filters', role: 'group', 'aria-label': 'Show only' }, chips),
        this.tree),
      h('section', { class: 'outline-policies' },
        h('div', { class: 'outline-policies-head' }, this.policyHeading,
          h('button', { type: 'button', class: 'button small', 'aria-label': 'New policy', onclick: () => this.handlers.create() },
            icon(Plus), 'New')),
        this.policyList));
  }

  setPolicies(policies: ListedPolicy[]): void {
    if (JSON.stringify(policies) === JSON.stringify(this.policies)) return;
    this.policies = policies;
    this.renderPolicies();
  }

  /** How many policies have that in their name. */
  policyHits(query: string): number {
    return this.matchingPolicies(query).length;
  }

  private matchingPolicies(query: string): ListedPolicy[] {
    return (this.policies ?? []).filter(p => !query || `${p.namespace}/${p.name}`.toLowerCase().includes(query));
  }

  private renderPolicies(): void {
    if (!this.policies) return;
    const focused = (document.activeElement as HTMLElement | null)?.closest<HTMLElement>('[data-policy]')?.dataset.policy;
    const shown = this.matchingPolicies(this.query);
    this.policyHeading.textContent = this.query ? `Policies (${shown.length} of ${this.policies.length})` : `Policies (${this.policies.length})`;
    replace(this.policyList, shown.length === 0
      ? h('p', { class: 'empty' }, this.query ? 'No policy has that in its name.' : 'None. Without a policy, traffic is permitted.')
      : h('ul', {}, shown.map(p => {
        const key = keyOf(p);
        const where = p.namespace || 'whole cluster';
        return h('li', {}, h('button', {
          type: 'button', class: 'item', 'data-policy': key, 'aria-current': this.chosenPolicy === key && 'true',
          title: `${p.label} ${p.name}, ${where}`,
          onclick: () => {
            this.chosenPolicy = key;
            this.renderPolicies();
            this.handlers.policy(p);
          }
        }, kindIcon('NetworkPolicy'), h('span', { class: 'name' }, p.name), h('span', { class: 'kind' }, where)));
      })));
    if (focused) this.policyList.querySelector<HTMLElement>(`[data-policy="${CSS.escape(focused)}"]`)?.focus();
  }

  /** Whether system namespaces are listed. */
  system(include: boolean): void {
    this.includeSystem = include;
    this.render();
  }

  update(overview: Overview): void {
    this.overview = overview;
    this.render();
  }

  search(matches: Match[] | null, query: string): void {
    this.found = matches && new Set(matches.map(m => m.id));
    this.query = query;
    this.render();
    this.renderPolicies();
  }

  select(id: string): void {
    this.current = id;
    if (this.chosenPolicy) {
      this.chosenPolicy = '';
      this.renderPolicies();
    }
    if (id.startsWith('w:')) this.opened.add(`ns:${id.slice(2).split('/')[0]}`);
    this.render();
  }

  private render(): void {
    const overview = this.overview;
    if (!overview) return;
    const focused = (document.activeElement as HTMLElement | null)?.closest<HTMLElement>('[data-key]')?.dataset.key;

    const found = this.found;
    const all = overview.namespaces.filter(n => found
      ? found.has(`ns:${n.name}`) || n.workloads.some(w => found.has(w.id) || w.pods.some(p => found.has(podId(w.id, p))))
      : this.includeSystem || !n.system);
    const shown = matching(all, this.filters);
    replace(this.tree,
      h('h2', {}, this.filters.size ? `Namespaces (${shown.length} of ${all.length})` : `Namespaces (${all.length})`),
      shown.length === 0
        ? h('p', { class: 'empty' }, found ? 'No namespace matches the search.' : this.filters.size ? 'No namespace matches these filters.' : 'No namespaces to show.')
        : h('ul', {}, shown.map(n => this.namespace(n))),
      h('h2', {}, 'Outside'),
      h('ul', { class: 'ways' },
        (!found || found.has('internet')) && h('li', {}, this.item('internet', 'Outside', icon(Cloud))),
        this.ways(overview)));

    if (focused) this.tree.querySelector<HTMLElement>(`[data-key="${CSS.escape(focused)}"]`)?.focus();
  }

  /**
   * The ways in as a tree: entrances, what each leads to, and so on down to the Services. What no
   * way in leads to is listed after them.
   */
  private ways(overview: Overview): HTMLElement[] {
    const nodes = new Map(overview.gateways.map(g => [g.id, g]));
    const children = new Map<string, string[]>();
    const led = new Set<string>();
    /** What outside traffic arrives at; with its entrance unreadable, that is the gateway itself. */
    const first = new Set<string>();
    for (const link of overview.links) {
      if (!nodes.has(link.to)) continue;
      if (link.from === 'internet') first.add(link.to);
      else children.set(link.from, [...(children.get(link.from) ?? []), link.to]);
      led.add(link.to);
    }
    const found = this.found;
    const kept = (id: string): boolean => !found || found.has(id) || (children.get(id) ?? []).some(kept);
    const branch = (id: string): HTMLElement => {
      const node = nodes.get(id)!;
      const below = (children.get(id) ?? []).filter(kept).map(c => nodes.get(c)!)
        .sort((a, b) => a.name.localeCompare(b.name)).map(c => c.id);
      // What a search found is always shown.
      const expanded = !!found || this.opened.has(id);
      const button = this.item(id, node.name, node.level === 'SERVICE' ? kindIcon('Service', false) : icon(LEVEL_ICON[node.level]));
      button.title = `${node.kind} ${node.name}`;
      button.classList.toggle('muted', isClosed(node));
      return h('li', {},
        h('div', { class: 'row' },
          below.length ? h('button', {
            type: 'button', class: 'toggle', 'data-key': `t:${id}`, 'aria-expanded': String(expanded),
            'aria-label': `What ${node.name} leads to`,
            onclick: () => {
              if (!this.opened.delete(id)) this.opened.add(id);
              this.render();
            }
          }, icon(ChevronRight)) : h('span', { class: 'toggle' }),
          button),
        expanded && below.length > 0 && h('ul', {}, below.map(branch)));
    };
    const top = (wanted: (node: Gateway) => boolean) => overview.gateways
      .filter(g => wanted(g) && kept(g.id)).sort((a, b) => a.name.localeCompare(b.name)).map(g => branch(g.id));
    return [
      ...top(g => first.has(g.id)),
      ...top(g => !first.has(g.id) && !led.has(g.id))
    ];
  }

  private item(id: string, name: string, ...extra: Node[]): HTMLElement {
    return h('button', {
      type: 'button', class: 'item', 'data-key': id, 'aria-current': this.current === id && 'true',
      onclick: () => this.handlers.focus(id),
      onpointerenter: () => this.handlers.hover(id),
      onpointerleave: () => this.handlers.hover(null)
    }, extra, h('span', { class: 'name', title: name }, name));
  }

  private namespace(n: NamespaceSummary): HTMLElement {
    const found = this.found;
    const named = !found || found.has(`ns:${n.name}`);
    // What the search found inside is shown without having to open anything.
    const hits = n.workloads.filter(w => found && (found.has(w.id) || w.pods.some(p => found.has(podId(w.id, p)))));
    const key = `ns:${n.name}`;
    const open = this.opened.has(key);
    const expanded = hits.length > 0 || (open && named);
    const listed = !found || (open && named) ? n.workloads : hits;
    const flag = (word: string, state: State, label: string) =>
      h('span', { class: 'flag', title: `${label}: ${STATE_LABEL[state]}` }, word, mark(state, `${label}: ${STATE_LABEL[state]}`));
    const button = this.item(`ns:${n.name}`, n.name);
    button.append(h('span', { class: 'flags' },
      n.internetIn && n.internetIn !== 'BLOCKED' && flag('in', n.internetIn, 'From outside'),
      n.pods > 0 && n.internetOut !== 'BLOCKED' && flag('out', n.internetOut, 'To outside'),
      n.pods > 0 && n.ingress === 'NONE' && n.egress === 'NONE' && h('span', { class: 'flag' }, 'open')));
    return h('li', {},
      h('div', { class: 'row' },
        h('button', {
          type: 'button', class: 'toggle', 'data-key': `t:${n.name}`, 'aria-expanded': String(expanded),
          'aria-label': `Workloads in ${n.name}`,
          onclick: () => {
            if (!this.opened.delete(key)) this.opened.add(key);
            this.render();
          }
        }, icon(ChevronRight)),
        button),
      expanded && h('ul', {}, n.workloads.length === 0
        ? h('li', { class: 'empty' }, 'No running pods.')
        : listed.map(w => {
          const pods = found ? w.pods.filter(p => found.has(podId(w.id, p))) : [];
          return h('li', {}, this.item(w.id, w.name, kindIcon(w.kind)),
            pods.length > 0 && h('ul', {}, pods.map(p => h('li', {}, this.item(podId(w.id, p), p, kindIcon('Pod'))))));
        })));
  }
}
