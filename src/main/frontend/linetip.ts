import { api } from './api';
import { h, replace } from './dom';
import { namespaceOf } from './ids';
import { nameOf } from './panel';
import { badge } from './states';
import type { Explanation, Link, Overview, Side } from './types';

/** A shared line lists this many of its connections; the panel has all of them. */
const LISTED = 6;
/** Rules shown for each end of one connection. */
const RULES = 3;

/** The card that follows the pointer while it rests on a line. */
export class LineTip {
  private readonly element = h('div', { class: 'line-tip', role: 'tooltip', hidden: true });
  private readonly cache = new Map<string, Explanation>();
  private key = '';
  private timer = 0;
  private at: [number, number] = [0, 0];

  constructor(private readonly overview: () => Overview | null, private readonly subject: () => string | null) {
    document.body.append(this.element);
    window.addEventListener('wheel', () => this.hide(), { capture: true, passive: true });
    window.addEventListener('pointerdown', () => this.hide(), { capture: true });
  }

  /** Forgets what was fetched, for example when the cluster has changed. */
  reset(): void {
    this.cache.clear();
    this.hide();
  }

  hide(): void {
    this.key = '';
    clearTimeout(this.timer);
    this.element.hidden = true;
  }

  /** Shows the connections of the line under the pointer; null when there is none. */
  show(links: Link[] | null, x = 0, y = 0): void {
    if (!links?.length) {
      this.hide();
      return;
    }
    this.at = [x, y];
    const key = links.map(l => `${l.from} ${l.to} ${l.state}`).join('|');
    if (key !== this.key) {
      this.key = key;
      clearTimeout(this.timer);
      if (links.length > 1) this.several(links);
      else this.one(links[0]!);
    }
    this.element.hidden = false;
    this.place();
  }

  private name(id: string): string {
    const name = nameOf(id, this.overview());
    return id.startsWith('w:') ? `${name} (${namespaceOf(id)})` : name;
  }

  private heading(link: Link): HTMLElement {
    return h('strong', {}, `${this.name(link.from)} → ${this.name(link.to)}`);
  }

  private several(links: Link[]): void {
    replace(this.element,
      h('strong', {}, `${links.length} connections share this line`),
      h('ul', {}, links.slice(0, LISTED).map(l => h('li', {},
        h('span', {}, `${this.name(l.from)} → ${this.name(l.to)}`), ' ', badge(l.state),
        l.ports && h('span', { class: 'muted' }, ` ${l.ports}`)))),
      links.length > LISTED && h('p', { class: 'muted' }, `and ${links.length - LISTED} more`),
      h('p', { class: 'muted' }, 'Click to list them all.'));
  }

  private one(link: Link): void {
    const subject = this.subject();
    const direction = subject === link.to ? `Incoming to ${this.name(link.to)}`
      : subject === link.from ? `Outgoing from ${this.name(link.from)}` : null;
    const why = h('div', { class: 'why' }, h('p', { class: 'muted' }, 'Looking up the rules…'));
    replace(this.element,
      direction && h('p', { class: 'muted' }, direction),
      this.heading(link),
      h('p', {}, badge(link.state), link.ports && h('span', { class: 'muted' }, ` ${link.ports}`)),
      why,
      h('p', { class: 'muted' }, 'Click for the full explanation.'));

    const id = `${link.from}|${link.to}`;
    const known = this.cache.get(id);
    if (known) {
      this.rules(why, known);
      return;
    }
    // A short rest, so that crossing lines on the way elsewhere asks nothing.
    this.timer = window.setTimeout(async () => {
      try {
        const query = new URLSearchParams({ from: link.from, to: link.to });
        const explanation = await api<Explanation>(`/api/explain?${query}`);
        this.cache.set(id, explanation);
        if (why.isConnected) {
          this.rules(why, explanation);
          this.place();
        }
      } catch {
        replace(why); // Clicking the line reports what went wrong.
      }
    }, 150);
  }

  private rules(target: HTMLElement, e: Explanation): void {
    const ports = ([['Allowed', e.allowed], ['Limited', e.limited], ['Blocked', e.blocked], ['Unknown', e.unknown]] as const)
      .filter(([, value]) => value);
    const side = (title: string, s: Side) => h('section', {},
      h('h4', {}, title),
      s.lines.length === 0
        ? h('p', {}, 'No policy restricts this side.')
        : h('ul', {}, s.lines.slice(0, RULES).map(line => {
          const policy = line.policy && h('span', { class: 'policy' }, line.policy.name);
          if (policy && (line.text === 'allows' || line.text === 'denies')) {
            return h('li', {}, policy, ` ${line.text} ${line.ports}`);
          }
          // The ports of these are the ones listed above.
          return h('li', {}, line.text.charAt(0).toUpperCase() + line.text.slice(1),
            policy ? ' (' : false, policy, policy ? ')' : false);
        })),
      s.lines.length > RULES && h('p', { class: 'muted' }, `and ${s.lines.length - RULES} more`));
    replace(target,
      ports.length > 0 && h('dl', {}, ports.flatMap(([k, v]) => [h('dt', {}, k), h('dd', {}, v)])),
      !!e.egress && side('Leaving the sender', e.egress),
      !!e.ingress && side('Entering the receiver', e.ingress),
      !e.egress && !e.ingress && e.notes.slice(0, 2).map(note => h('p', {}, note)));
  }

  private place(): void {
    const [x, y] = this.at;
    const { offsetWidth: width, offsetHeight: height } = this.element;
    const left = x + 16 + width > window.innerWidth - 8 ? x - width - 16 : x + 16;
    const top = y + 16 + height > window.innerHeight - 8 ? y - height - 16 : y + 16;
    this.element.style.left = `${Math.max(8, left)}px`;
    this.element.style.top = `${Math.max(8, top)}px`;
  }
}
