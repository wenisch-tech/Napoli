/**
 * The policy editor: the form and the YAML of one policy side by side, with what the change would do
 * underneath. The text is what is applied; the form is another way of writing it.
 */
import { Copy, Download, X } from 'lucide';
import { api, ApiError } from '../api';
import { h, icon, replace } from '../dom';
import { kindIcon } from '../icons';
import type { Intent, ListedPolicy, Overview, PolicyEffect, PolicyOptions, PolicySource, Rule } from '../types';
import { confirmAction, effectView } from './effect';
import { PolicyForm, selectorFor } from './form';
import type { Code } from './monaco';

export interface EditorHandlers {
  /** Something in the cluster was changed. */
  applied(message: string): void;
  fail(error: unknown): void;
  overview(): Overview | null;
  cluster(): string;
}

export interface PolicyId { kind: string; namespace: string; name: string }

/** An open policy that already exists. */
interface Original { listed: ListedPolicy; resourceVersion: string }

const where = (p: { namespace: string; name: string }) => p.namespace ? `${p.namespace}/${p.name}` : p.name;

/** Finds what else is needed to address a policy the map only names. */
async function find(id: PolicyId): Promise<ListedPolicy> {
  const listed = (await api<ListedPolicy[]>('/api/policies'))
    .find(p => p.kind === id.kind && p.namespace === id.namespace && p.name === id.name);
  if (!listed) throw new ApiError(`${where(id)} is no longer in the cluster.`, 404);
  if (!listed.writable) throw new ApiError(`Napoli reads ${listed.label} objects but does not change them.`, 400);
  return listed;
}

const query = (p: ListedPolicy) => new URLSearchParams({ apiVersion: p.apiVersion, kind: p.kind, namespace: p.namespace, name: p.name });

/** Asks, showing what would open again, and deletes. */
export async function deletePolicy(id: PolicyId, handlers: EditorHandlers): Promise<boolean> {
  try {
    const listed = await find(id);
    const source = await api<PolicySource>(`/api/policies/source?${query(listed)}`);
    const effect = await api<PolicyEffect>('/api/policies/preview', {
      method: 'POST', body: { delete: { kind: listed.kind, apiVersion: listed.apiVersion, namespace: listed.namespace, name: listed.name } }
    });
    const sure = await confirmAction(`Delete ${listed.label} ${where(listed)}?`, 'Delete policy',
      h('p', {}, `This removes it from the cluster ${handlers.cluster()}. It cannot be undone here.`),
      source.managedBy.length > 0 && h('p', { class: 'notice' },
        `Managed by ${source.managedBy.join(' and ')}, which may create it again.`),
      ...effectView(effect, handlers.overview()));
    if (!sure) return false;
    const target = query(listed);
    target.set('resourceVersion', source.resourceVersion);
    await api(`/api/policies?${target}`, { method: 'DELETE' });
    handlers.applied(`Deleted ${where(listed)}.`);
    return true;
  } catch (error) {
    handlers.fail(error);
    await confirmAction('Nothing was deleted', 'Close', h('p', { class: 'error', role: 'alert' }, (error as Error).message));
    return false;
  }
}

export class PolicyEditor {
  private readonly dialog = h('dialog', { class: 'editor', 'aria-labelledby': 'editor-title' });
  private readonly title = h('h2', { id: 'editor-title' });
  private readonly notes = h('div', { class: 'editor-notes' });
  private readonly formHost = h('div', { class: 'editor-form' });
  private readonly codeHost = h('div', { class: 'editor-code' });
  private readonly problem = h('p', { class: 'error', role: 'alert' });
  private readonly effects = h('section', { class: 'editor-effect', 'aria-live': 'polite', 'aria-label': 'What this change does' });
  private readonly apply = h('button', { type: 'button', class: 'button primary', onclick: () => void this.save() }, 'Create…');
  private readonly remove = h('button', { type: 'button', class: 'button', onclick: () => void this.delete() }, 'Delete…');
  private code: Code | null = null;
  /** The code editor holds the policy that was asked for, not the one before. */
  private ready = false;
  private form: PolicyForm | null = null;
  private original: Original | null = null;
  /** The text as it was opened, to know whether anything would be lost. */
  private opened = '';
  private managedBy: string[] = [];
  /** What the text last said it was. */
  private read: PolicyId = { kind: '', namespace: '', name: '' };
  private timer = 0;
  /** Answers that arrive after something newer was asked are dropped. */
  private turn = 0;
  private session = 0;
  private valid = false;

  constructor(private readonly handlers: EditorHandlers) {
    const copy = h('button', { type: 'button', class: 'button small' }, icon(Copy), h('span', {}, 'Copy'));
    copy.addEventListener('click', () => {
      const label = copy.querySelector('span')!;
      (navigator.clipboard?.writeText(this.ready ? this.code!.value : '') ?? Promise.reject())
        .then(() => { label.textContent = 'Copied'; })
        .catch(() => { label.textContent = 'Copying is blocked here'; });
      setTimeout(() => { label.textContent = 'Copy'; }, 2500);
    });
    const download = h('a', { class: 'button small', href: '#' }, icon(Download), 'Download');
    download.addEventListener('click', () => {
      download.download = `${this.form?.value?.name || this.original?.listed.name || 'policy'}.yaml`;
      download.href = URL.createObjectURL(new Blob([this.ready ? this.code!.value : ''], { type: 'application/yaml' }));
    });
    this.dialog.append(
      h('header', { class: 'editor-head' }, this.title, h('div', { class: 'actions' }, copy, download,
        h('button', { type: 'button', class: 'icon-button', 'aria-label': 'Close the editor', title: 'Close', onclick: () => void this.close() }, icon(X)))),
      this.notes,
      h('div', { class: 'editor-body' }, this.formHost, h('div', { class: 'editor-side' }, this.codeHost, this.problem), this.effects),
      h('footer', { class: 'editor-foot' }, this.remove, this.apply));
    this.dialog.addEventListener('cancel', event => {
      event.preventDefault();
      void this.close();
    });
    window.addEventListener('beforeunload', event => {
      if (this.dirty) event.preventDefault();
    });
    document.body.append(this.dialog);
  }

  private get dirty(): boolean {
    return this.dialog.open && this.ready && this.code!.value !== this.opened;
  }

  /** A new policy, filled in for the namespace or workload it was started from. */
  async create(from: string | null): Promise<void> {
    await this.start('New network policy', async options => {
      const match = from ? /^(?:ns:|w:)([^/]+)(?:\/[^/]+\/(.+))?$/.exec(from) : null;
      const namespace = options.namespaces.find(n => n.name === match?.[1])?.name ?? options.namespaces[0]?.name ?? 'default';
      const workload = match?.[2];
      const pod = options.namespaces.find(n => n.name === namespace)?.pods.find(p => p.workload.split('/')[1] === workload);
      const intent: Intent = {
        namespace, name: workload ? `${workload}-policy` : 'new-policy',
        pods: pod ? selectorFor(pod.labels) : {}, ingress: { rules: [] }, egress: null
      };
      const { yaml } = await api<{ yaml: string }>('/api/policies/render', { method: 'POST', body: { intent, base: null } });
      return {
        yaml, intent, reasons: [], managedBy: [], resourceVersion: '',
        kind: 'NETWORK_POLICY', apiVersion: 'networking.k8s.io/v1', namespace, name: intent.name
      };
    });
  }

  /** A policy somebody else wrote out, such as the assistant's proposal, to adjust before applying. */
  async draft(yaml: string, create: boolean, id: PolicyId): Promise<void> {
    await this.start(create ? 'New network policy' : `Edit ${where(id)}`, async () => {
      const source = await api<PolicySource>('/api/policies/parse', { method: 'POST', body: { yaml } });
      if (!create) this.original = { listed: await find(source), resourceVersion: source.resourceVersion };
      return source;
    });
  }

  async edit(id: PolicyId): Promise<void> {
    await this.start(`Edit ${where(id)}`, async () => {
      const listed = await find(id);
      const source = await api<PolicySource>(`/api/policies/source?${query(listed)}`);
      this.original = { listed, resourceVersion: source.resourceVersion };
      return source;
    });
  }

  private async start(title: string, load: (options: PolicyOptions) => Promise<PolicySource>): Promise<void> {
    if (this.dialog.open) return;
    const session = ++this.session;
    this.original = null;
    this.form = null;
    this.ready = false;
    this.codeHost.style.visibility = 'hidden';
    this.valid = false;
    this.opened = '';
    replace(this.title, kindIcon('NetworkPolicy', false), title);
    replace(this.formHost, h('p', { class: 'muted', role: 'status' }, 'Reading…'));
    replace(this.notes);
    replace(this.effects);
    this.problem.textContent = '';
    this.apply.disabled = true;
    this.apply.textContent = 'Create…';
    this.remove.hidden = true;
    this.dialog.showModal();
    try {
      const [options, monaco] = await Promise.all([api<PolicyOptions>('/api/policies/options'), import('./monaco')]);
      const source = await load(options);
      if (session !== this.session || !this.dialog.open) return;
      this.form = new PolicyForm(options, () => this.fromForm());
      replace(this.formHost, this.form.element);
      this.code ??= monaco.codeEditor(this.codeHost, () => this.fromCode());
      this.code.reset(source.yaml);
      this.codeHost.style.visibility = '';
      this.ready = true;
      this.opened = source.yaml;
      this.remove.hidden = !this.original;
      this.show(source);
      await this.preview();
    } catch (error) {
      this.handlers.fail(error);
      if (session === this.session) replace(this.formHost, h('p', { class: 'error', role: 'alert' }, (error as Error).message));
    }
  }

  /** Whether applying would add a policy rather than replace the one that was opened. */
  private creates(): boolean {
    const o = this.original?.listed;
    return !o || o.kind !== this.read.kind || o.namespace !== this.read.namespace || o.name !== this.read.name;
  }

  /** Brings the form and the notes into line with a text that was read. */
  private show(source: PolicySource): void {
    this.valid = true;
    this.managedBy = source.managedBy;
    this.read = { kind: source.kind, namespace: source.namespace, name: source.name };
    this.code!.kind(source.apiVersion.startsWith('networking.k8s.io/'));
    if (source.intent) {
      if (JSON.stringify(source.intent) !== JSON.stringify(this.form!.value)) this.form!.set(source.intent, !!this.original);
    } else {
      this.form!.unavailable(source.reasons);
    }
    this.describe();
  }

  private describe(): void {
    const creates = this.creates();
    this.apply.textContent = creates ? 'Create…' : 'Apply changes…';
    this.apply.disabled = !this.valid;
    replace(this.notes,
      this.managedBy.length > 0 && h('p', { class: 'notice' },
        `Managed by ${this.managedBy.join(' and ')}. A change made here may be undone, so change it at its source too.`),
      !!this.original && creates && h('p', { class: 'notice' },
        `The name or namespace differs, so this creates a second policy. ${where(this.original.listed)} stays as it is.`));
  }

  private fromForm(): void {
    clearTimeout(this.timer);
    const turn = ++this.turn;
    this.apply.disabled = true;
    this.timer = window.setTimeout(async () => {
      try {
        const { yaml } = await api<{ yaml: string }>('/api/policies/render', {
          method: 'POST', body: { intent: this.form!.value, base: this.code!.value }
        });
        if (turn !== this.turn) return;
        this.code!.value = yaml;
        const { namespace, name } = this.form!.value!;
        this.read = { kind: 'NETWORK_POLICY', namespace, name };
        this.valid = true;
        this.describe();
        await this.preview();
      } catch (error) {
        this.failed(error, turn);
      }
    }, 250);
  }

  private fromCode(): void {
    clearTimeout(this.timer);
    const turn = ++this.turn;
    this.apply.disabled = true;
    this.timer = window.setTimeout(async () => {
      try {
        const source = await api<PolicySource>('/api/policies/parse', { method: 'POST', body: { yaml: this.code!.value } });
        if (turn !== this.turn) return;
        this.formHost.classList.remove('stale');
        this.formHost.inert = false;
        this.show(source);
        await this.preview();
      } catch (error) {
        // Until the text reads again, the form shows what it last understood and takes no input.
        if (turn === this.turn) {
          this.formHost.classList.add('stale');
          this.formHost.inert = true;
        }
        this.failed(error, turn);
      }
    }, 500);
  }

  private failed(error: unknown, turn: number): void {
    this.handlers.fail(error);
    if (turn !== this.turn) return;
    this.valid = false;
    this.apply.disabled = true;
    this.problem.textContent = (error as Error).message;
    replace(this.effects);
  }

  private async preview(): Promise<PolicyEffect | null> {
    const turn = this.turn;
    this.problem.textContent = '';
    try {
      const effect = await api<PolicyEffect>('/api/policies/preview', { method: 'POST', body: { yaml: this.code!.value } });
      if (turn !== this.turn) return null;
      replace(this.effects, h('h3', {}, 'What this would change'),
        ...effectView(effect, this.handlers.overview(), this.form?.value ? rule => this.add(rule) : undefined));
      return effect;
    } catch (error) {
      this.failed(error, turn);
      return null;
    }
  }

  /** Puts a suggested rule into the outgoing side of the form. */
  private add(rule: Rule): void {
    const intent = this.form!.value!;
    intent.egress ??= { rules: [] };
    intent.egress.rules.push(structuredClone(rule));
    this.form!.set(intent, !!this.original);
    this.fromForm();
  }

  private async save(): Promise<void> {
    const effect = await this.preview();
    if (!effect) return;
    const identity = this.read;
    const create = this.creates();
    const sure = await confirmAction(`${create ? 'Create' : 'Change'} ${where(identity)}?`, create ? 'Create policy' : 'Apply changes',
      h('p', {}, `This takes effect in the cluster ${this.handlers.cluster()} at once.`),
      create && !this.code!.value.includes('napoli.wenisch.tech/created-by') && h('p', { class: 'muted' },
        'Napoli adds the label napoli.wenisch.tech/created-by: napoli.'),
      this.managedBy.length > 0 && h('p', { class: 'notice' }, `Managed by ${this.managedBy.join(' and ')}.`),
      ...effectView(effect, this.handlers.overview()));
    if (!sure) return;
    this.apply.disabled = true;
    try {
      await api('/api/policies/apply', { method: 'POST', body: { yaml: this.code!.value, create } });
      this.shut();
      this.handlers.applied(`${create ? 'Created' : 'Changed'} ${where(identity)}.`);
    } catch (error) {
      this.handlers.fail(error);
      this.problem.textContent = (error as Error).message;
      this.apply.disabled = false;
    }
  }

  private async delete(): Promise<void> {
    if (await deletePolicy(this.original!.listed, this.handlers)) this.shut();
  }

  private async close(): Promise<void> {
    if (this.dirty && !await confirmAction('Discard your changes?', 'Discard',
      h('p', {}, 'They have not been applied to the cluster.'))) return;
    this.shut();
  }

  private shut(): void {
    this.ready = false;
    clearTimeout(this.timer);
    this.session++;
    this.turn++;
    this.formHost.classList.remove('stale');
    this.formHost.inert = false;
    this.dialog.close();
  }
}
