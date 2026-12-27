/** The plain-language form of a NetworkPolicy. */
import { Plus, X } from 'lucide';
import { h, icon, replace } from '../dom';
import type { Intent, Peer, PolicyOptions, Port, Rule } from '../types';

const NAME_LABEL = 'kubernetes.io/metadata.name';
const PRIVATE = ['10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16'];

type Labels = Record<string, string>;
type PeerKind = 'pods' | 'namespace' | 'internet' | 'block' | 'anyone';

export const peer = (kind: Peer['kind'], more: Partial<Peer> = {}): Peer =>
  ({ kind, namespaceLabels: {}, podLabels: {}, cidr: null, except: [], ...more });
const internet = () => peer('BLOCK', { cidr: '0.0.0.0/0', except: [...PRIVATE] });

const isInternet = (p: Peer) => p.kind === 'BLOCK' && p.cidr === '0.0.0.0/0' && PRIVATE.every(r => p.except.includes(r));
const empty = (labels: Labels) => Object.keys(labels).length === 0;
const text = (labels: Labels) => Object.entries(labels).map(([k, v]) => `${k}=${v}`).join(', ');
const parse = (value: string): Labels => Object.fromEntries(value.split(',').map(part => part.trim()).filter(Boolean)
  .map(part => {
    const at = part.indexOf('=');
    return at < 0 ? [part, ''] : [part.slice(0, at).trim(), part.slice(at + 1).trim()];
  }));
const matches = (selector: Labels, labels: Labels) => Object.entries(selector).every(([k, v]) => labels[k] === v);
const same = (a: Labels, b: Labels) => Object.keys(a).length === Object.keys(b).length && matches(a, b);

/** The labels that pick out a workload, the conventional ones where it has them. */
export function selectorFor(labels: Labels): Labels {
  const pick = (...keys: string[]) => Object.fromEntries(keys.filter(k => k in labels).map(k => [k, labels[k]!]));
  if ('app.kubernetes.io/name' in labels) return pick('app.kubernetes.io/name', 'app.kubernetes.io/instance', 'app.kubernetes.io/component');
  if ('app' in labels) return pick('app');
  if ('k8s-app' in labels) return pick('k8s-app');
  return labels;
}

export class PolicyForm {
  readonly element = h('div', { class: 'policy-form' });
  private intent: Intent | null = null;
  /** Name and namespace are what identify an existing policy. */
  private fixed = false;
  /** Fields whose labels are typed rather than picked, so that typing does not switch the control. */
  private typed = new WeakMap<object, Set<string>>();
  private counter = 0;

  constructor(private readonly options: PolicyOptions, private readonly changed: () => void) {
  }

  get value(): Intent | null {
    return this.intent;
  }

  set(intent: Intent, fixed: boolean): void {
    this.intent = intent;
    this.fixed = fixed;
    this.render();
  }

  /** Shows why there is no form. */
  unavailable(reasons: string[]): void {
    this.intent = null;
    replace(this.element,
      h('h3', {}, 'The form cannot hold this policy'),
      h('p', { class: 'muted' }, 'Edit it as YAML. Nothing is lost that way.'),
      h('ul', { class: 'plain' }, reasons.map(r => h('li', {}, r))));
  }

  /** A change that adds or removes controls. */
  private rebuild(): void {
    this.render();
    this.changed();
  }

  private render(): void {
    const intent = this.intent;
    if (!intent) return;
    const focused = (document.activeElement as HTMLElement | null)?.dataset?.key;
    this.counter = 0;
    const name = this.input('Name', intent.name, value => {
      intent.name = value;
    });
    const namespace = this.select('Namespace', this.options.namespaces.map(n => [n.name, n.name]), intent.namespace, value => {
      intent.namespace = value;
      this.rebuild();
    });
    name.disabled = namespace.disabled = this.fixed;
    replace(this.element,
      h('div', { class: 'form-row' }, this.field('Name', name), this.field('Namespace', namespace)),
      this.appliesTo(intent),
      this.direction(intent, 'ingress'),
      this.direction(intent, 'egress'));
    if (focused) this.element.querySelector<HTMLElement>(`[data-key="${focused}"]`)?.focus();
  }

  private field(label: string, control: HTMLElement): HTMLElement {
    return h('label', { class: 'field' }, h('span', {}, label), control);
  }

  private input(label: string, value: string, set: (value: string) => void, more: Record<string, unknown> = {}): HTMLInputElement {
    const input = h('input', { type: 'text', value, 'aria-label': label, spellcheck: 'false', autocomplete: 'off', 'data-key': `f${++this.counter}`, ...more });
    input.addEventListener('input', () => {
      set(input.value.trim());
      this.changed();
    });
    return input;
  }

  private select(label: string, choices: string[][], value: string, set: (value: string) => void): HTMLSelectElement {
    const select = h('select', { 'aria-label': label, 'data-key': `f${++this.counter}` },
      choices.map(([v, name]) => h('option', { value: v! }, name!)));
    select.value = value;
    select.addEventListener('change', () => set(select.value));
    return select;
  }

  private workloads(namespace: string): { name: string; selector: Labels }[] {
    const seen = new Map<string, Labels>();
    for (const pod of this.options.namespaces.find(n => n.name === namespace)?.pods ?? []) {
      if (!seen.has(pod.workload) && !empty(pod.labels)) seen.set(pod.workload, selectorFor(pod.labels));
    }
    return [...seen].map(([workload, selector]) => ({ name: workload.split('/')[1]!, selector }));
  }

  /**
   * Picks pods: every one, those of a workload, or those with typed labels.
   *
   * @param owner the object that holds the labels, under {@code key}
   */
  private pods<T extends object>(label: string, owner: T, key: keyof T & string, namespace: string | null): HTMLElement {
    const labels = owner[key] as Labels;
    const workloads = namespace ? this.workloads(namespace) : [];
    const typed = this.typed.get(owner)?.has(key);
    const found = typed ? -1 : workloads.findIndex(w => same(w.selector, labels));
    const current = typed || (!empty(labels) && found < 0) ? 'labels' : empty(labels) ? 'all' : `w${found}`;
    const set = (value: Labels) => {
      (owner as Record<string, unknown>)[key] = value;
    };
    const choice = this.select(label, [['all', 'every pod'], ...workloads.map((w, i) => [`w${i}`, w.name]), ['labels', 'pods with these labels']],
      current, value => {
        const names = this.typed.get(owner) ?? new Set<string>();
        this.typed.set(owner, names);
        if (value === 'labels') {
          names.add(key);
        } else {
          names.delete(key);
          set(value === 'all' ? {} : { ...workloads[Number(value.slice(1))]!.selector });
        }
        this.rebuild();
      });
    return h('span', { class: 'picker' }, choice,
      current === 'labels' && this.input(`Labels for ${label.toLowerCase()}`, text(labels), value => set(parse(value)), { placeholder: 'app=web, tier=front' }));
  }

  private appliesTo(intent: Intent): HTMLElement {
    const note = h('p', { class: 'hint' });
    const describe = () => {
      const pods = this.options.namespaces.find(n => n.name === intent.namespace)?.pods ?? [];
      const names = [...new Set(pods.filter(p => matches(intent.pods, p.labels)).map(p => p.workload.split('/')[1]!))];
      note.textContent = names.length === 0 ? 'Matches no pod that runs now.'
        : `Matches ${names.slice(0, 5).join(', ')}${names.length > 5 ? ` and ${names.length - 5} more` : ''}.`;
      note.classList.toggle('warn', names.length === 0);
    };
    describe();
    const section = h('fieldset', {}, h('legend', {}, 'Applies to'),
      this.pods('Applies to', intent, 'pods', intent.namespace), note);
    section.addEventListener('input', describe);
    return section;
  }

  private direction(intent: Intent, key: 'ingress' | 'egress'): HTMLElement {
    const incoming = key === 'ingress';
    const side = intent[key];
    const radio = (label: string, restricted: boolean) => {
      const input = h('input', { type: 'radio', name: key, 'data-key': `f${++this.counter}` });
      input.checked = !!side === restricted;
      input.addEventListener('change', () => {
        intent[key] = restricted ? { rules: [] } : null;
        this.rebuild();
      });
      return h('label', { class: 'check' }, input, label);
    };
    const add = (label: string, rule: () => Rule) => h('button', {
      type: 'button', class: 'button small', 'data-key': `f${++this.counter}`,
      onclick: () => {
        side!.rules.push(rule());
        this.rebuild();
      }
    }, icon(Plus), label);
    const dns = JSON.stringify(this.options.dns);
    return h('fieldset', {}, h('legend', {}, incoming ? 'Incoming connections' : 'Outgoing connections'),
      radio('This policy does not limit them', false),
      radio('Allow only what is listed here', true),
      !!side && side.rules.length === 0 && h('p', { class: 'nothing' }, incoming ? 'Nothing gets in.' : 'Nothing gets out.'),
      !!side && side.rules.map((rule, i) => this.rule(intent, rule, incoming, () => {
        side.rules.splice(i, 1);
        this.rebuild();
      })),
      !!side && h('div', { class: 'actions' },
        add(incoming ? 'Allow a source' : 'Allow a destination', () => ({ peers: [peer('PODS')], ports: [] })),
        !incoming && !side.rules.some(r => JSON.stringify(r) === dns) && add('Allow name lookups (DNS)', () => JSON.parse(dns) as Rule)));
  }

  private rule(intent: Intent, rule: Rule, incoming: boolean, remove: () => void): HTMLElement {
    const word = incoming ? 'From' : 'To';
    const peers = rule.peers.length === 0
      ? [this.peer(intent, rule, null, incoming)]
      : rule.peers.map((p, i) => this.peer(intent, rule, i, incoming));
    const small = (label: string, run: () => void) => h('button', {
      type: 'button', class: 'button small', 'data-key': `f${++this.counter}`, onclick: () => {
        run();
        this.rebuild();
      }
    }, icon(Plus), label);
    return h('div', { class: 'rule' },
      h('div', { class: 'rule-head' }, h('strong', {}, word),
        h('button', { type: 'button', class: 'link', 'data-key': `f${++this.counter}`, onclick: remove }, 'Remove rule')),
      peers,
      rule.peers.length > 0 && small(incoming ? 'Or from' : 'Or to', () => rule.peers.push(peer('PODS'))),
      h('strong', {}, 'On'),
      rule.ports.length === 0 ? h('p', { class: 'muted' }, 'every port') : rule.ports.map((port, i) => this.port(port, () => {
        rule.ports.splice(i, 1);
        this.rebuild();
      })),
      small(rule.ports.length === 0 ? 'Only on certain ports' : 'Another port', () => rule.ports.push({ protocol: 'TCP', port: '', endPort: null })));
  }

  private peer(intent: Intent, rule: Rule, index: number | null, incoming: boolean): HTMLElement {
    const current = index === null ? null : rule.peers[index]!;
    const kind: PeerKind = !current ? 'anyone' : current.kind === 'PODS' ? 'pods' : current.kind === 'NAMESPACE' ? 'namespace'
      : isInternet(current) ? 'internet' : 'block';
    const choice = this.select(incoming ? 'Source' : 'Destination', [
      ['pods', `pods in ${intent.namespace}`], ['namespace', 'pods in other namespaces'], ['internet', 'the internet'],
      ['block', 'an address range'], ['anyone', 'anyone']
    ], kind, value => {
      if (value === 'anyone') {
        rule.peers = [];
      } else {
        const next = value === 'pods' ? peer('PODS') : value === 'namespace' ? peer('NAMESPACE')
          : value === 'internet' ? internet() : peer('BLOCK', { cidr: '' });
        if (index === null) rule.peers = [next];
        else rule.peers[index] = next;
      }
      this.rebuild();
    });
    const details: (HTMLElement | false)[] = [];
    if (current?.kind === 'PODS') details.push(this.pods('Which pods', current, 'podLabels', intent.namespace));
    if (current?.kind === 'NAMESPACE') {
      const labels = current.namespaceLabels;
      const typed = this.typed.get(current)?.has('namespaceLabels');
      const one = Object.keys(labels).length === 1 ? labels[NAME_LABEL] : undefined;
      const picked = typed ? 'labels' : empty(labels) ? 'all' : one !== undefined ? `n:${one}` : 'labels';
      const namespaces = this.select('Which namespaces', [['all', 'of every namespace'],
        ...this.options.namespaces.map(n => [`n:${n.name}`, `of ${n.name}`]),
        ...(one !== undefined && !this.options.namespaces.some(n => n.name === one) ? [[`n:${one}`, `of ${one}`]] : []),
        ['labels', 'of namespaces with these labels']], picked, value => {
        const names = this.typed.get(current) ?? new Set<string>();
        this.typed.set(current, names);
        if (value === 'labels') {
          names.add('namespaceLabels');
        } else {
          names.delete('namespaceLabels');
          current.namespaceLabels = value === 'all' ? {} : { [NAME_LABEL]: value.slice(2) };
          current.podLabels = {};
        }
        this.rebuild();
      });
      details.push(namespaces,
        picked === 'labels' && this.input('Namespace labels', text(labels), value => {
          current.namespaceLabels = parse(value);
        }, { placeholder: 'team=data' }),
        this.pods('Which pods', current, 'podLabels', one ?? null));
    }
    if (kind === 'block') {
      details.push(
        this.input('Address range', current!.cidr ?? '', value => {
          current!.cidr = value;
        }, { placeholder: '203.0.113.0/24' }),
        this.input('Except these ranges', current!.except.join(', '), value => {
          current!.except = value.split(',').map(v => v.trim()).filter(Boolean);
        }, { placeholder: 'except (optional)' }));
    }
    if (kind === 'internet') details.push(h('span', { class: 'hint' }, 'every IPv4 address outside the private ranges'));
    if (kind === 'anyone') details.push(h('span', { class: 'hint' }, 'any pod and any address'));
    return h('div', { class: 'peer' }, choice, details,
      index !== null && h('button', {
        type: 'button', class: 'icon-button', 'aria-label': 'Remove', title: 'Remove', 'data-key': `f${++this.counter}`,
        onclick: () => {
          rule.peers.splice(index, 1);
          // A rule with no peers would allow anyone, which removing one must never do.
          if (rule.peers.length === 0) {
            for (const side of [intent.ingress, intent.egress]) {
              const at = side?.rules.indexOf(rule) ?? -1;
              if (at >= 0) side!.rules.splice(at, 1);
            }
          }
          this.rebuild();
        }
      }, icon(X)));
  }

  private port(port: Port, remove: () => void): HTMLElement {
    return h('div', { class: 'peer' },
      this.select('Protocol', [['TCP', 'TCP'], ['UDP', 'UDP'], ['SCTP', 'SCTP']], port.protocol, value => {
        port.protocol = value;
        this.changed();
      }),
      this.input('Port', port.endPort === null ? port.port : `${port.port}-${port.endPort}`, value => {
        const range = /^(\d+)\s*-\s*(\d+)$/.exec(value);
        port.port = range ? range[1]! : value;
        port.endPort = range ? Number(range[2]) : null;
      }, { placeholder: 'number, name or 8000-8100' }),
      h('button', { type: 'button', class: 'icon-button', 'aria-label': 'Remove port', title: 'Remove port', 'data-key': `f${++this.counter}`, onclick: remove }, icon(X)));
  }
}
