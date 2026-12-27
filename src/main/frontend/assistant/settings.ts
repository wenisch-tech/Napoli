/** Where the model is. The key goes to the server and stays there until sign-out. */
import { api } from '../api';
import { h, replace } from '../dom';
import type { AssistantState } from '../types';

const STORE = 'napoli.assistant';

/** What the browser remembers. Never the key, only whether there was one. */
interface Remembered { baseUrl: string; model: string; needsKey: boolean }

export function remembered(): Remembered | null {
  try {
    const stored = JSON.parse(localStorage.getItem(STORE) ?? 'null') as Remembered | null;
    return stored?.baseUrl && stored.model ? stored : null;
  } catch {
    return null;
  }
}

function remember(value: Remembered | null): void {
  try {
    if (value) localStorage.setItem(STORE, JSON.stringify(value));
    else localStorage.removeItem(STORE);
  } catch {
    // Storage can be blocked; the settings are then typed again next time.
  }
}

const SENT = 'What you write and what the assistant looks up are sent to this endpoint: namespace, workload and pod '
  + 'names, labels, IP addresses and the network policies your account can read. Never Secrets or your cluster '
  + 'credentials.';

export function settingsView(state: AssistantState, saved: (next: AssistantState) => void, fail: (error: unknown) => void): HTMLElement {
  const result = h('p', { class: 'result', role: 'status' });
  const show = (message: string, problem = false) => {
    result.textContent = message;
    result.classList.toggle('error', problem);
  };
  const attempt = async (work: () => Promise<void>) => {
    try {
      await work();
    } catch (error) {
      fail(error);
      show((error as Error).message, true);
    }
  };
  const test = h('button', { type: 'button', class: 'button' }, 'Test connection');

  if (!state.custom) {
    test.addEventListener('click', () => void attempt(async () => {
      show('Asking the model…');
      show((await api<{ message: string }>('/api/assistant/test', { method: 'POST', body: { baseUrl: null, model: null } })).message);
    }));
    return h('div', { class: 'chat-settings' },
      state.configured
        ? h('p', {}, 'Your administrator provides the model: ', h('strong', {}, state.model), ' at ', state.baseUrl)
        : h('p', {}, 'Your administrator has not set up a model for the assistant.'),
      state.configured && h('p', { class: 'muted' }, SENT),
      state.configured && h('div', { class: 'actions' }, test),
      result);
  }

  const before = state.configured && !state.provided ? state : remembered() ?? state;
  const url = h('input', { type: 'text', name: 'baseUrl', autocomplete: 'off', spellcheck: 'false', placeholder: 'https://host/v1', value: before.baseUrl });
  const model = h('input', { type: 'text', name: 'model', autocomplete: 'off', spellcheck: 'false', value: before.model });
  const key = h('input', {
    type: 'password', name: 'apiKey', autocomplete: 'off',
    placeholder: state.hasKey && !state.provided ? 'Entered. Leave empty to keep it.' : 'Leave empty if none is needed'
  });
  // Null keeps the key already entered for this address.
  const entered = () => ({ baseUrl: url.value.trim(), model: model.value.trim(), apiKey: key.value || null });
  // Left as it is, the administrator's endpoint stays theirs, with their key.
  const untouched = () => state.provided && url.value.trim() === state.baseUrl && model.value.trim() === state.model && !key.value;

  test.addEventListener('click', () => void attempt(async () => {
    show('Asking the model…');
    const body = untouched() ? { baseUrl: null, model: null } : entered();
    show((await api<{ message: string }>('/api/assistant/test', { method: 'POST', body })).message);
  }));

  const form = h('form', { class: 'chat-settings' },
    state.provided && h('p', { class: 'muted' }, 'Your administrator provides a model. Saving another one replaces it for you.'),
    h('label', {}, 'Base URL', url, h('span', { class: 'muted' }, 'An OpenAI-compatible API; /chat/completions is added to it.')),
    h('label', {}, 'Model', model, h('span', { class: 'muted' }, 'It must be able to call tools.')),
    h('label', {}, 'API key', key, h('span', { class: 'muted' }, 'Kept in Napoli’s memory until you sign out.')),
    h('p', { class: 'muted' }, SENT),
    h('div', { class: 'actions' },
      h('button', { type: 'submit', class: 'button primary' }, 'Save'), test,
      !state.provided && state.configured && h('button', {
        type: 'button', class: 'link', onclick: () => void attempt(async () => {
          remember(null);
          saved(await api<AssistantState>('/api/assistant/settings', { method: 'DELETE' }));
        })
      }, 'Forget')),
    result);
  form.addEventListener('submit', event => {
    event.preventDefault();
    void attempt(async () => {
      if (untouched()) {
        saved(state);
        return;
      }
      const next = await api<AssistantState>('/api/assistant/settings', { method: 'PUT', body: entered() });
      remember({ baseUrl: next.baseUrl, model: next.model, needsKey: next.hasKey });
      replace(result);
      saved(next);
    });
  });
  return form;
}

/**
 * Brings back the remembered endpoint after signing in again, when it needs no key.
 *
 * @returns the state afterwards
 */
export async function restore(state: AssistantState): Promise<AssistantState> {
  const stored = remembered();
  if (!state.custom || !stored || stored.needsKey || (state.configured && !state.provided)) return state;
  return api<AssistantState>('/api/assistant/settings', { method: 'PUT', body: { baseUrl: stored.baseUrl, model: stored.model, apiKey: '' } })
    .catch(() => state);
}
