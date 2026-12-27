import { api } from './api';
import { h, replace } from './dom';
import { mark, themeToggle } from './toggle';

interface Options { clusters: { id: string; name: string }[]; allowCustom: boolean; allowSkipTls: boolean }
interface ContextOption { name: string; server: string; problem: string | null; current: boolean }

const CUSTOM = '';

function field(label: string, control: HTMLElement, hint?: string): HTMLElement {
  const id = control.id;
  const hintId = hint ? `${id}-hint` : undefined;
  if (hintId) control.setAttribute('aria-describedby', hintId);
  return h('div', { class: 'field' },
    h('label', { for: id }, label),
    control,
    hint && h('p', { class: 'hint', id: hintId }, hint));
}

async function start(): Promise<void> {
  const root = document.getElementById('login')!;
  let options: Options;
  try {
    options = await api<Options>('/api/session/options');
  } catch (error) {
    replace(root, h('p', { class: 'error', role: 'alert' }, (error as Error).message));
    return;
  }

  let method: 'token' | 'kubeconfig' = 'token';

  const cluster = h('select', { id: 'cluster' },
    options.clusters.map(c => h('option', { value: c.id }, c.name)),
    options.allowCustom && h('option', { value: CUSTOM }, 'Another cluster…'));
  const apiUrl = h('input', { id: 'api-url', type: 'url', placeholder: 'https://api.example.com:6443', autocomplete: 'url' });
  const caData = h('textarea', { id: 'ca', rows: '4', spellcheck: 'false', placeholder: '-----BEGIN CERTIFICATE-----' });
  const skipTls = h('input', { id: 'skip-tls', type: 'checkbox' });
  const token = h('input', { id: 'token', type: 'password', autocomplete: 'off', spellcheck: 'false' });
  const namespaces = h('input', { id: 'namespaces', placeholder: 'shop, payments' });
  const file = h('input', { id: 'file', type: 'file' });
  const kubeconfig = h('textarea', { id: 'kubeconfig', rows: '6', spellcheck: 'false', placeholder: 'apiVersion: v1\nkind: Config' });
  const context = h('select', { id: 'context' });
  const contextHint = h('p', { class: 'hint', role: 'status' });
  const contextField = h('div', { class: 'field', hidden: true }, h('label', { for: 'context' }, 'Context'), context, contextHint);
  const problem = h('p', { class: 'error', role: 'alert', hidden: true });
  const submit = h('button', { type: 'submit', class: 'button primary' }, 'Sign in');

  const custom = h('div', { class: 'group' },
    field('API server URL', apiUrl),
    h('details', {},
      h('summary', {}, 'The certificate is not publicly trusted'),
      field('CA certificate', caData, 'Paste the PEM text, or the certificate-authority-data from a kubeconfig.'),
      options.allowSkipTls && h('label', { class: 'check' }, skipTls, 'Do not verify the certificate (unsafe)')));
  const tokenPane = h('div', { class: 'group', role: 'tabpanel', id: 'pane-token' },
    field('Cluster', cluster),
    custom,
    field('Token', token, 'From "oc whoami -t", or "kubectl create token <service-account>".'));
  const kubePane = h('div', { class: 'group', role: 'tabpanel', id: 'pane-kubeconfig', hidden: true },
    field('Kubeconfig file', file, 'Usually ~/.kube/config. You can paste it below instead.'),
    field('Kubeconfig text', kubeconfig));

  const syncCustom = () => { custom.hidden = cluster.value !== CUSTOM; };
  cluster.addEventListener('change', syncCustom);
  syncCustom();

  const showProblem = (message: string) => {
    problem.textContent = message;
    problem.hidden = !message;
  };

  let contexts: ContextOption[] = [];
  const describeContext = () => {
    const chosen = contexts.find(c => c.name === context.value);
    contextHint.textContent = chosen ? chosen.problem ?? chosen.server : '';
    contextHint.classList.toggle('warn', !!chosen?.problem);
  };
  context.addEventListener('change', describeContext);

  const readContexts = async () => {
    showProblem('');
    contextField.hidden = true;
    contexts = [];
    if (!kubeconfig.value.trim()) return;
    try {
      contexts = await api<ContextOption[]>('/api/session/contexts', { method: 'POST', body: { kubeconfig: kubeconfig.value } });
    } catch (error) {
      showProblem((error as Error).message);
      return;
    }
    replace(context, contexts.map(c => h('option', { value: c.name }, c.problem ? `${c.name} (cannot be used)` : c.name)));
    const preferred = contexts.find(c => c.current && !c.problem) ?? contexts.find(c => !c.problem) ?? contexts[0];
    context.value = preferred?.name ?? '';
    contextField.hidden = false;
    describeContext();
  };
  kubeconfig.addEventListener('change', readContexts);
  file.addEventListener('change', async () => {
    const chosen = file.files?.[0];
    if (!chosen) return;
    if (chosen.size > 1_000_000) {
      showProblem('The kubeconfig is larger than 1 MB.');
      return;
    }
    kubeconfig.value = await chosen.text();
    await readContexts();
  });

  const tabs = (['token', 'kubeconfig'] as const).map(name => h('button', {
    type: 'button', role: 'tab', 'aria-controls': `pane-${name}`, 'aria-selected': String(name === method),
    onclick: () => {
      method = name;
      tabs.forEach((tab, i) => tab.setAttribute('aria-selected', String((i === 0 ? 'token' : 'kubeconfig') === name)));
      tokenPane.hidden = name !== 'token';
      kubePane.hidden = name !== 'kubeconfig';
      contextField.hidden = name !== 'kubeconfig' || contexts.length === 0;
      showProblem('');
    }
  }, name === 'token' ? 'Token' : 'Kubeconfig'));

  const form = h('form', { class: 'login-card', novalidate: true },
    h('div', { class: 'login-head' }, h('h1', { class: 'brand' }, mark(), 'Napoli'), themeToggle()),
    h('p', { class: 'lead' }, 'Sign in with your cluster credentials. You see exactly what they allow.'),
    location.search.includes('expired') && h('p', { class: 'notice' }, 'Your session ended. Sign in again.'),
    h('div', { class: 'segmented', role: 'tablist', 'aria-label': 'Sign-in method' }, tabs),
    tokenPane, kubePane, contextField,
    h('details', {},
      h('summary', {}, 'I can only access some namespaces'),
      field('Your namespaces', namespaces, 'Separate names with commas. Needed when your account cannot list namespaces.')),
    problem,
    submit);

  form.addEventListener('submit', async event => {
    event.preventDefault();
    showProblem('');
    submit.disabled = true;
    submit.textContent = 'Connecting…';
    const body = method === 'token'
      ? {
          method, token: token.value, namespaces: namespaces.value,
          clusterId: cluster.value || null,
          apiUrl: cluster.value ? null : apiUrl.value,
          caData: cluster.value ? null : caData.value,
          skipTlsVerify: !cluster.value && skipTls.checked
        }
      : { method, kubeconfig: kubeconfig.value, context: context.value, namespaces: namespaces.value };
    try {
      await api('/api/session', { method: 'POST', body });
      location.assign('/');
    } catch (error) {
      showProblem((error as Error).message);
      submit.disabled = false;
      submit.textContent = 'Sign in';
    }
  });

  replace(root, form);
}

void start();
