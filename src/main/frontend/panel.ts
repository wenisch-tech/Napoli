import { ArrowLeft, ArrowRight, Copy, Download, Pencil, Plus, Trash2 } from 'lucide';
import { api } from './api';
import { h, icon, replace } from './dom';
import { TYPE_LABEL } from './focus';
import { kindIcon, kindOf } from './icons';
import { namespaceOf, podId, podName, workloadOf } from './ids';
import { fromInternet, wayList } from './waychain';
import { LEVEL_NAME, stepName, TAG_HELP, tagWords } from './ways';
import { badge, STATE_LABEL } from './states';
import type {
  Explanation, Focus, Line, Link, NamespaceDetail, NamespaceSummary, Overview, PolicyRef, Side, State
} from './types';
import { highlightYaml } from './yaml';

export interface PanelHandlers {
  /** A name in the panel was chosen. */
  open(id: string): void;
  /** Opens the focus view of an item. */
  details(id: string): void;
  /** Starts a new policy for a namespace or workload. */
  create(from: string): void;
  edit(policy: PolicyRef): void;
  remove(policy: PolicyRef): void;
  fail(error: unknown): void;
}

const EFFECT: Record<Line['effect'], State> = { ALLOW: 'ALLOWED', DENY: 'BLOCKED', LIMIT: 'LIMITED', UNKNOWN: 'UNKNOWN' };
const WALLS = { NONE: 'No workload restricted', SOME: 'Some workloads restricted', ALL: 'All workloads restricted' };

/** "w:ns/Kind/name" and friends, in words. */
export function nameOf(id: string, overview: Overview | null): string {
  if (id === 'internet') return 'Outside';
  if (id.startsWith('ns:')) return id.slice(3);
  if (id.startsWith('w:')) return id.slice(2).split('/').pop()!;
  return overview?.gateways.find(g => g.id === id)?.name ?? id.slice(Math.max(id.lastIndexOf(':'), id.lastIndexOf('/')) + 1);
}

/** The right-hand column: facts about the selection, the reasons behind a verdict, or a manifest. */
export class Panel {
  private base: () => void = () => undefined;
  private token = 0;

  constructor(readonly element: HTMLElement, private readonly handlers: PanelHandlers,
              private readonly overview: () => Overview | null) {
  }

  private render(...children: (Node | false)[]): void {
    this.element.scrollTop = 0;
    replace(this.element, ...children);
  }

  private names(ids: string[]): HTMLElement {
    if (ids.length === 0) return h('p', { class: 'muted' }, 'None.');
    return h('ul', { class: 'names' }, ids.map(id => h('li', {},
      h('button', { type: 'button', class: 'link', onclick: () => this.handlers.open(id) }, nameOf(id, this.overview())))));
  }

  /** What the panel says while nothing is selected. */
  summary(namespaces: NamespaceSummary[]): void {
    this.base = () => this.summary(namespaces);
    this.token++;
    const list = (title: string, test: (n: NamespaceSummary) => boolean) =>
      h('section', {}, h('h3', {}, title), this.names(namespaces.filter(test).map(n => `ns:${n.name}`)));
    this.render(
      h('div', { class: 'head' }, h('h2', {}, 'This cluster'),
        h('p', { class: 'muted' }, 'Select a namespace, a workload or anything on a way in to see who can reach it and why. These lists show what policy permits, not observed traffic.')),
      list('Reachable from outside', n => n.internetIn === 'ALLOWED' || n.internetIn === 'LIMITED'),
      namespaces.some(n => n.internetIn === 'UNKNOWN') && list('Cannot tell whether the outside reaches them', n => n.internetIn === 'UNKNOWN'),
      list('Can reach outside', n => n.pods > 0 && n.internetOut !== 'BLOCKED'),
      list('No policy restricts anything', n => n.pods > 0 && n.ingress === 'NONE' && n.egress === 'NONE'));
  }

  /** What is chosen on a map, before its focus view is opened. */
  async preview(id: string): Promise<void> {
    const token = ++this.token;
    this.base = () => void this.preview(id);
    try {
      if (id.startsWith('p:')) {
        const detail = await api<NamespaceDetail>(`/api/namespaces/${encodeURIComponent(namespaceOf(id)!)}`);
        if (token === this.token) this.pod(id, detail);
      } else {
        const focus = await api<Focus>(`/api/focus?id=${encodeURIComponent(id)}`);
        if (token === this.token) this.details(focus, { preview: true });
      }
    } catch (error) {
      if (token === this.token) this.render(h('p', { class: 'error', role: 'alert' }, (error as Error).message));
      this.handlers.fail(error);
    }
  }

  private open(id: string): HTMLElement {
    return h('button', { type: 'button', class: 'button primary open-details', onclick: () => this.handlers.details(id) },
      'Details', icon(ArrowRight));
  }

  private pod(id: string, detail: NamespaceDetail): void {
    this.base = () => this.pod(id, detail);
    const workload = detail.workloads.find(w => w.id === workloadOf(id));
    const pod = workload?.pods.find(p => p.name === podName(id));
    if (!workload || !pod) {
      this.render(h('div', { class: 'head' }, h('h2', {}, podName(id)), h('p', { class: 'muted' }, 'This pod no longer exists.')));
      return;
    }
    this.render(
      h('div', { class: 'head' }, h('h2', {}, kindIcon('Pod', false), pod.name), h('p', { class: 'muted' }, `Pod in ${detail.name}`)),
      this.open(id),
      h('dl', { class: 'facts' },
        h('dt', {}, 'State'), h('dd', {}, pod.ready ? 'Ready' : 'Not ready'),
        h('dt', {}, 'Address'), h('dd', {}, pod.ips.join(', ') || 'None'),
        h('dt', {}, 'Ports'), h('dd', {}, workload.ports.join(', ') || 'None declared'),
        h('dt', {}, workload.kind), h('dd', {}, kindIcon(workload.kind, false), ' ',
          h('button', { type: 'button', class: 'link', onclick: () => this.handlers.open(workload.id) }, workload.name)),
        h('dt', {}, 'From outside'), h('dd', {}, fromInternet(workload.internetIn)),
        h('dt', {}, 'To outside'), h('dd', {}, badge(workload.internetOut))),
      h('section', {}, h('h3', {}, 'Policies that select it'), this.policies(workload.policies), this.create(workload.id)));
  }

  /** @param preview offers the focus view; @param pod the pod that was chosen, to mark in the list */
  details(focus: Focus, { preview = false, pod = null }: { preview?: boolean; pod?: string | null } = {}): void {
    this.base = () => this.details(focus, { preview, pod });
    const token = ++this.token;
    const overview = this.overview();
    const facts = (pairs: [string, Node | string | false][]) => h('dl', { class: 'facts' },
      pairs.filter(([, v]) => v !== false).flatMap(([k, v]) => [h('dt', {}, k), h('dd', {}, v as Node | string)]));
    const extra = h('div', { class: 'group' });
    const why = (from: string, to: string, label: string) =>
      h('button', { type: 'button', class: 'button small', onclick: () => this.explain(from, to) }, label);
    const actions: HTMLElement[] = [];

    if (focus.type === 'namespace') {
      const n = overview?.namespaces.find(x => x.name === focus.name);
      if (n) {
        extra.append(facts([
          ['From outside', fromInternet(n.internetIn)],
          ['To outside', n.pods ? badge(n.internetOut) : 'No pods'],
          ['Incoming', WALLS[n.ingress]],
          ['Outgoing', WALLS[n.egress]],
          ['Pods', String(n.pods)]
        ]));
        if (n.incomplete) extra.append(h('p', { class: 'notice' }, 'Some policies here could not be read, so results may be unknown.'));
        if (n.internetIn) actions.push(why('internet', focus.id, 'Why from outside?'));
        if (n.pods) actions.push(why(focus.id, 'internet', 'Why to outside?'));
      }
    } else if (focus.type === 'gateway') {
      const node = overview?.gateways.find(g => g.id === focus.id);
      if (node) {
        const list = (title: string, items: string[]) => items.length > 0
          && h('section', {}, h('h3', {}, title), h('ul', { class: 'plain' }, items.map(x => h('li', {}, x))));
        extra.append(...[
          ...tagWords(node).map(t => h('p', { class: 'notice' }, h('strong', {}, t.word.charAt(0).toUpperCase() + t.word.slice(1)),
            `. ${TAG_HELP[t.tag]}`)),
          list('Addresses', node.addresses),
          list('Host names', node.hosts),
          list(node.level === 'GATEWAY' ? 'Listeners and facts' : node.level === 'ROUTE' ? 'Paths and facts' : 'Ports and facts',
            node.details),
          list('Workloads reached', node.targets.map(t => nameOf(t, overview)))
        ].filter((part): part is HTMLElement => !!part));
        if (focus.inbound.length) actions.push(why('internet', focus.id, 'Why from outside?'));
      }
    } else if (focus.type === 'workload') {
      actions.push(why('internet', focus.id, 'Why from outside?'), why(focus.id, 'internet', 'Why to outside?'));
    } else {
      extra.append(h('p', {}, 'Every address outside the cluster and outside the internal ranges your administrator has set. Napoli does not see firewalls between the cluster and the outside.'));
    }

    const node = focus.type === 'gateway' ? overview?.gateways.find(g => g.id === focus.id) : undefined;
    const what = !node ? TYPE_LABEL[focus.type]
      : `${node.level === 'SERVICE' || (node.kind === LEVEL_NAME[node.level] && !node.tier) ? node.kind
        : `${stepName(node.level, node.tier)}, ${node.kind}`}${node.namespace ? ` in ${node.namespace}` : ''}`;
    // The detail view lists them itself, so beside it they are not said twice.
    const ways = preview && wayList(focus.ways, overview, id => this.handlers.open(id));

    this.render(
      h('div', { class: 'head' }, h('h2', {},
        focus.type === 'workload' && kindIcon(kindOf(focus.id)), focus.type === 'namespace' && kindIcon('Namespace', false),
        node?.name ?? focus.name),
        h('p', { class: 'muted' }, what, focus.type === 'workload' ? ` in ${focus.namespace}` : '')),
      preview && this.open(focus.id),
      actions.length > 0 && h('div', { class: 'actions' }, actions),
      extra,
      ways,
      (focus.type === 'workload' || focus.type === 'namespace') && h('section', {},
        h('h3', {}, 'Policies that select it'), this.policies(focus.policies), this.create(focus.id)));

    if (focus.type === 'workload' || focus.type === 'namespace') {
      api<NamespaceDetail>(`/api/namespaces/${encodeURIComponent(focus.namespace)}`).then(detail => {
        if (token !== this.token) return;
        if (focus.type === 'workload') this.workload(extra, focus, detail, preview, pod);
        else this.services(extra, detail.services);
      }).catch(error => this.handlers.fail(error));
    }
  }

  private services(target: HTMLElement, services: NamespaceDetail['services']): void {
    target.append(h('section', {}, h('h3', {}, 'Services'),
      services.length === 0 ? h('p', { class: 'muted' }, 'None.') : h('ul', { class: 'plain' }, services.map(s =>
        h('li', { class: 'line-item' }, h('strong', {}, kindIcon('Service'), ' ', s.name),
          h('span', { class: 'muted' }, `${s.type}, ${s.ports.join(', ') || 'no ports'}`))))));
  }

  private workload(target: HTMLElement, focus: Focus, detail: NamespaceDetail, preview: boolean, chosen: string | null): void {
    const workload = detail.workloads.find(w => w.id === focus.id);
    if (!workload) return;
    target.append(
      h('dl', { class: 'facts' },
        h('dt', {}, 'Kind'), h('dd', {}, workload.kind),
        h('dt', {}, 'From outside'), h('dd', {}, fromInternet(workload.internetIn)),
        h('dt', {}, 'To outside'), h('dd', {}, badge(workload.internetOut)),
        h('dt', {}, 'Incoming'), h('dd', {}, workload.ingressRestricted ? 'Restricted by policy' : 'Not restricted'),
        h('dt', {}, 'Outgoing'), h('dd', {}, workload.egressRestricted ? 'Restricted by policy' : 'Not restricted'),
        h('dt', {}, 'Ports'), h('dd', {}, workload.ports.join(', ') || 'None declared')),
      h('section', {}, h('h3', {}, 'Pods'), h('ul', { class: 'plain' }, workload.pods.map(p => {
        const id = podId(workload.id, p.name);
        return h('li', { class: id === chosen ? 'line-item chosen' : 'line-item', 'aria-current': id === chosen && 'true' },
          h('span', {}, kindIcon('Pod'), ' ',
            preview ? h('button', { type: 'button', class: 'link', onclick: () => this.handlers.open(id) }, p.name) : p.name),
          h('span', { class: 'muted' }, `${p.ips.join(', ') || 'no address'}, ${p.ready ? 'ready' : 'not ready'}`));
      }))));
    this.services(target, detail.services.filter(s => s.workloads.includes(focus.id)));
  }

  private create(from: string): HTMLElement {
    return h('div', {}, h('button', { type: 'button', class: 'button small', onclick: () => this.handlers.create(from) },
      icon(Plus), 'New policy for it'));
  }

  private policies(policies: PolicyRef[]): HTMLElement {
    if (policies.length === 0) {
      return h('p', { class: 'muted' }, 'None. Without a policy, traffic is permitted.');
    }
    return h('ul', { class: 'plain' }, policies.map(p => h('li', { class: 'line-item' }, this.policyLink(p))));
  }

  private policyLink(policy: PolicyRef): HTMLElement {
    const where = policy.namespace ? `${policy.namespace}/${policy.name}` : policy.name;
    return h('span', {},
      kindIcon('NetworkPolicy', false), ' ',
      h('button', { type: 'button', class: 'link', onclick: () => void this.policy(policy) }, where),
      h('span', { class: 'muted' }, `  ${policy.label}`));
  }

  private back(to: () => void, label = 'Back'): HTMLElement {
    return h('div', {}, h('button', { type: 'button', class: 'button small', onclick: to }, icon(ArrowLeft), label));
  }

  /** Lists the connections that run along one line of the map. */
  connections(links: Link[]): void {
    if (links.length === 1) {
      void this.explain(links[0]!.from, links[0]!.to);
      return;
    }
    this.token++;
    this.render(
      this.back(this.base),
      h('div', { class: 'head' }, h('h2', {}, `${links.length} connections`),
        h('p', { class: 'muted' }, 'They share one line on the map. Choose one to see why.')),
      h('ul', { class: 'plain' }, links.map(l => h('li', { class: 'line-item' },
        h('button', { type: 'button', class: 'link', onclick: () => void this.explain(l.from, l.to) },
          `${nameOf(l.from, this.overview())} to ${nameOf(l.to, this.overview())}`),
        h('span', {}, badge(l.state), l.ports && h('span', { class: 'muted' }, `  ${l.ports}`))))));
    this.current = () => this.connections(links);
  }

  async explain(from: string, to: string): Promise<void> {
    const token = ++this.token;
    this.render(this.back(this.base), h('p', { class: 'muted', role: 'status' }, 'Working out why…'));
    let explanation: Explanation;
    try {
      explanation = await api<Explanation>(`/api/explain?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`);
    } catch (error) {
      if (token === this.token) this.render(this.back(this.base), h('p', { class: 'error', role: 'alert' }, (error as Error).message));
      this.handlers.fail(error);
      return;
    }
    if (token === this.token) this.explanation(explanation);
  }

  private explanation(e: Explanation): void {
    const overview = this.overview();
    const ports = ([['Allowed', e.allowed], ['Limited', e.limited], ['Blocked', e.blocked], ['Unknown', e.unknown]] as const)
      .filter(([, value]) => value);
    const side = (title: string, s: Side) => h('section', { class: 'side' },
      h('div', { class: 'side-head' }, h('h3', {}, title), badge(s.state)),
      h('p', { class: 'muted' }, `${nameOf(s.subject, overview)}, pod ${s.pod}`),
      s.lines.length === 0
        ? h('p', {}, 'No policy restricts this side.')
        : h('ul', { class: 'plain' }, s.lines.map(line => h('li', { class: 'line-item' },
            badge(EFFECT[line.effect], line.effect === 'ALLOW' ? 'Allows' : line.effect === 'DENY' ? 'Blocks' : line.effect === 'LIMIT' ? 'Limits' : 'Unknown'),
            // "allows" on its own only repeats the badge; the policy below says the rest.
            line.text !== 'allows' && line.text !== 'denies' && h('span', {}, line.text.charAt(0).toUpperCase() + line.text.slice(1)),
            line.ports && h('span', { class: 'muted' }, `Ports: ${line.ports}`),
            line.policy && this.policyLink(line.policy),
            line.rule && h('span', { class: 'muted' }, line.rule)))));

    this.render(
      this.back(this.base),
      h('div', { class: 'head' },
        h('h2', {}, `${nameOf(e.from, overview)} to ${nameOf(e.to, overview)}`),
        h('p', {}, badge(e.state)),
        e.visible && h('p', { class: 'muted' }, `Judged by the readable policies alone: ${STATE_LABEL[e.visible].toLowerCase()}.`)),
      ports.length > 0 && h('dl', { class: 'facts' }, ports.flatMap(([k, v]) => [h('dt', {}, k), h('dd', {}, v)])),
      !!e.egress && side('Leaving the sender', e.egress),
      !!e.ingress && side('Entering the receiver', e.ingress),
      h('section', {}, e.notes.map(note => h('p', { class: 'muted' }, note))));
    this.current = () => this.explanation(e);
  }

  private current: () => void = () => undefined;

  /** A policy's text, with what can be done to it. */
  async policy(policy: PolicyRef): Promise<void> {
    const from = this.element.querySelector('.side') ? this.current : this.base;
    const token = ++this.token;
    let yaml: string;
    try {
      const query = new URLSearchParams({ kind: policy.kind, namespace: policy.namespace, name: policy.name });
      yaml = (await api<{ yaml: string }>(`/api/policy?${query}`)).yaml;
    } catch (error) {
      if (token === this.token) this.render(this.back(from), h('p', { class: 'error', role: 'alert' }, (error as Error).message));
      this.handlers.fail(error);
      return;
    }
    if (token !== this.token) return;
    const copy = h('button', { type: 'button', class: 'button small' }, icon(Copy), h('span', {}, 'Copy YAML'));
    copy.addEventListener('click', () => {
      const label = copy.querySelector('span')!;
      (navigator.clipboard?.writeText(yaml) ?? Promise.reject())
        .then(() => { label.textContent = 'Copied'; })
        .catch(() => { label.textContent = 'Copying is blocked here'; });
    });
    this.render(
      this.back(from),
      h('div', { class: 'head' }, h('h2', {}, policy.name),
        h('p', { class: 'muted' }, policy.label, policy.namespace ? ` in ${policy.namespace}` : '')),
      h('div', { class: 'actions' },
        h('button', { type: 'button', class: 'button small', onclick: () => this.handlers.edit(policy) }, icon(Pencil), 'Edit'),
        h('button', { type: 'button', class: 'button small', onclick: () => this.handlers.remove(policy) }, icon(Trash2), 'Delete'),
        copy,
        h('a', {
          class: 'button small', download: `${policy.name}.yaml`,
          href: URL.createObjectURL(new Blob([yaml], { type: 'application/yaml' }))
        }, icon(Download), 'Download')),
      highlightYaml(yaml));
  }
}
