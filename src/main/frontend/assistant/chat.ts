/**
 * The assistant: a button at the bottom right and the window it opens. The server holds the
 * conversation; this shows it and passes on what the person writes and decides.
 */
import { Bot, Send, Settings, Square, SquarePen, X } from 'lucide';
import { api, ApiError, events } from '../api';
import { h, icon, replace } from '../dom';
import { summary } from '../editor/effect';
import { kindIcon } from '../icons';
import type { AssistantState, ChatEntry, Proposal } from '../types';
import { markdown } from './markdown';
import { review, type ReviewHandlers, target } from './review';
import { remembered, restore, settingsView } from './settings';

export interface AssistantHandlers extends Omit<ReviewHandlers, 'settled'> {
  /** What is chosen on the map or in focus, with the words for it. */
  nameOf(id: string): string;
}

const STATUS: Record<Proposal['status'], string> = {
  PENDING: '', APPLYING: 'Being applied', APPLIED: 'Applied', DENIED: 'Denied',
  REPLACED: 'Replaced by a newer proposal', OUTDATED: 'Out of date: the policy changed'
};

const EXAMPLES = ['Which namespaces can reach the internet?', 'Which workloads have no restriction at all?'];

function button(name: string, glyph: Parameters<typeof icon>[0], action: () => void, cls = 'icon-button'): HTMLButtonElement {
  return h('button', { type: 'button', class: cls, 'aria-label': name, title: name, onclick: action }, icon(glyph));
}

export class Assistant {
  private readonly toggle = button('Open the assistant', Bot, () => void (this.window.hidden ? this.open() : this.close()), 'chat-toggle');
  private readonly model = h('span', { class: 'muted model' });
  private readonly fresh = button('New chat', SquarePen, () => void this.clear());
  private readonly gear = button('Endpoint settings', Settings, () => this.showSettings(!this.settings));
  private readonly log = h('div', { class: 'chat-log' });
  private readonly status = h('p', { class: 'sr-only', role: 'status' });
  private readonly chip = h('div', { class: 'chat-chip' });
  private readonly input = h('textarea', { rows: '2', 'aria-label': 'Message to the assistant', placeholder: 'Ask about the cluster, or for a policy' });
  private readonly send = button('Send', Send, () => void this.ask(), 'button primary chat-send');
  private readonly stop = button('Stop the answer', Square, () => void this.halt(), 'button chat-send');
  private readonly compose = h('div', { class: 'chat-compose' }, this.chip, h('div', { class: 'chat-input' }, this.input, this.send, this.stop));
  private readonly window = h('section', { class: 'chat', role: 'dialog', 'aria-label': 'Assistant', hidden: true },
    h('header', {}, h('h2', {}, 'Assistant'), this.model, this.fresh, this.gear, button('Close the assistant', X, () => this.close())),
    this.log, this.compose, this.status);
  private state: AssistantState | null = null;
  private settings = false;
  private asking = false;
  private selected: string | null = null;
  private dismissed: string | null = null;

  constructor(private readonly handlers: AssistantHandlers) {
    this.input.addEventListener('keydown', event => {
      if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
        event.preventDefault();
        void this.ask();
      }
    });
    this.window.addEventListener('keydown', event => {
      if (event.key !== 'Escape') return;
      // Escape must not also clear the map's selection.
      event.stopPropagation();
      this.close();
    });
    this.busy(false);
    document.body.append(this.toggle, this.window);
  }

  /** What "this" means in the next message. */
  context(id: string | null): void {
    if (id === this.selected) return;
    this.selected = id;
    this.dismissed = null;
    this.drawChip();
  }

  private about(): string {
    return this.selected && this.selected !== this.dismissed ? this.selected : '';
  }

  private drawChip(): void {
    const id = this.about();
    replace(this.chip, id && h('span', { class: 'chip' }, h('span', {}, `About ${this.handlers.nameOf(id)}`),
      button('Do not send the selection', X, () => {
        this.dismissed = this.selected;
        this.drawChip();
        this.input.focus();
      }, 'link')));
  }

  private async open(): Promise<void> {
    this.window.hidden = false;
    this.toggle.setAttribute('aria-expanded', 'true');
    this.drawChip();
    if (this.asking) return;
    if (!this.state) replace(this.log, h('p', { class: 'muted' }, 'Reading…'));
    try {
      this.state = await restore(await api<AssistantState>('/api/assistant'));
    } catch (error) {
      this.handlers.fail(error);
      replace(this.log, h('p', { class: 'error', role: 'alert' }, (error as Error).message));
      return;
    }
    // A key that was needed is gone after signing in again.
    this.settings = !this.state.configured || (remembered()?.needsKey === true && !this.state.hasKey && !this.state.provided);
    this.draw();
    if (!this.settings) this.input.focus();
  }

  private close(): void {
    this.window.hidden = true;
    this.toggle.setAttribute('aria-expanded', 'false');
    this.toggle.focus();
  }

  private showSettings(show: boolean): void {
    if (!this.state || this.asking) return;
    this.settings = show || !this.state.configured;
    this.draw();
  }

  private draw(): void {
    const state = this.state!;
    this.model.textContent = state.configured ? state.model : '';
    this.gear.setAttribute('aria-pressed', String(this.settings));
    this.compose.hidden = this.settings;
    this.fresh.hidden = this.settings;
    if (this.settings) {
      replace(this.log, settingsView(state, next => {
        this.state = next;
        this.settings = !next.configured;
        this.draw();
        if (!this.settings) this.input.focus();
      }, this.handlers.fail));
      return;
    }
    replace(this.log, state.entries.length
      ? state.entries.map(e => this.entry(e))
      : h('div', { class: 'chat-empty' },
        h('p', {}, 'Ask how things are connected, or what a policy should allow. The assistant can propose a policy; nothing changes until you accept it.'),
        EXAMPLES.map(text => h('button', { type: 'button', class: 'button small', onclick: () => void this.ask(text) }, text))));
    this.log.scrollTop = this.log.scrollHeight;
  }

  private entry(entry: ChatEntry): HTMLElement {
    switch (entry.kind) {
      case 'user': return h('div', { class: 'said-user' }, h('span', { class: 'sr-only' }, 'You: '), entry.text);
      case 'assistant': return h('div', { class: 'said-assistant' }, h('span', { class: 'sr-only' }, 'Assistant: '), markdown(entry.text));
      case 'proposal': return this.card(entry.proposal!);
      case 'error': return h('p', { class: 'error', role: 'alert' }, entry.text);
      default: return h('p', { class: `said-${entry.kind}` }, entry.text);
    }
  }

  private card(proposal: Proposal): HTMLElement {
    const open = proposal.status === 'PENDING';
    return h('article', { class: open ? 'proposal open' : 'proposal' },
      h('h3', {}, kindIcon('NetworkPolicy', false), `${proposal.create ? 'Create' : 'Change'} ${target(proposal)}`),
      proposal.summary && h('p', {}, proposal.summary),
      h('p', { class: 'muted' }, summary(proposal.effect),
        proposal.effect.warnings.length > 0 && ` ${proposal.effect.warnings.length === 1 ? '1 warning' : `${proposal.effect.warnings.length} warnings`}.`),
      open
        ? h('button', { type: 'button', class: 'button primary small', onclick: () => this.review(proposal) }, 'Review')
        : h('p', { class: 'outcome' }, STATUS[proposal.status]));
  }

  private review(proposal: Proposal): void {
    review(proposal, { ...this.handlers, settled: () => void this.reload() });
  }

  /** The server's account of the chat replaces what was pieced together while it was streaming. */
  private async reload(): Promise<void> {
    try {
      this.state = await api<AssistantState>('/api/assistant');
      if (!this.settings && !this.asking) this.draw();
    } catch (error) {
      this.handlers.fail(error);
    }
  }

  private busy(asking: boolean): void {
    this.asking = asking;
    this.send.hidden = asking;
    this.stop.hidden = !asking;
    this.fresh.disabled = this.gear.disabled = asking;
  }

  private async ask(text = this.input.value.trim()): Promise<void> {
    if (!text || this.asking || !this.state?.configured) return;
    this.busy(true);
    this.input.value = '';
    this.log.querySelector('.chat-empty')?.remove();
    this.status.textContent = 'The assistant is answering.';

    const waiting = h('p', { class: 'said-step waiting' }, 'Thinking…');
    let bubble: HTMLElement | null = null;
    let said = '';
    let frame = 0;
    const add = (element: HTMLElement) => {
      const atEnd = this.log.scrollHeight - this.log.scrollTop - this.log.clientHeight < 40;
      this.log.insertBefore(element, waiting.isConnected ? waiting : null);
      if (atEnd) this.log.scrollTop = this.log.scrollHeight;
    };
    const paint = () => {
      frame = 0;
      if (!bubble) return;
      const atEnd = this.log.scrollHeight - this.log.scrollTop - this.log.clientHeight < 80;
      replace(bubble, h('span', { class: 'sr-only' }, 'Assistant: '), markdown(said));
      if (atEnd) this.log.scrollTop = this.log.scrollHeight;
    };
    const settle = () => {
      cancelAnimationFrame(frame);
      paint();
      bubble = null;
      said = '';
    };

    let started = false;
    add(this.entry({ kind: 'user', text, proposal: null }));
    this.log.append(waiting);
    this.log.scrollTop = this.log.scrollHeight;
    try {
      await events('/api/assistant/messages', { text, selected: this.about() }, (event, data) => {
        const got = data as { delta?: string; text?: string; message?: string };
        if (event === 'start') started = true;
        else if (event === 'text') {
          if (!bubble) {
            bubble = h('div', { class: 'said-assistant' });
            add(bubble);
          }
          said += got.delta ?? '';
          frame ||= requestAnimationFrame(paint);
        } else if (event === 'step') {
          settle();
          add(this.entry({ kind: 'step', text: got.text ?? '', proposal: null }));
        } else if (event === 'proposal') {
          settle();
          add(this.card(data as Proposal));
        } else if (event === 'error') {
          settle();
          add(this.entry({ kind: 'error', text: got.message ?? '', proposal: null }));
        }
      });
      settle();
      this.busy(false);
      await this.reload();
    } catch (error) {
      settle();
      this.busy(false);
      this.handlers.fail(error);
      // A message that was not taken goes back into the box.
      if (!started) this.input.value = text;
      if (started) await this.reload();
      add(this.entry({ kind: 'error', text: (error as ApiError).message, proposal: null }));
      this.log.scrollTop = this.log.scrollHeight;
    } finally {
      waiting.remove();
      this.status.textContent = 'The answer is complete.';
      this.input.focus();
    }
  }

  private async halt(): Promise<void> {
    await api('/api/assistant/stop', { method: 'POST' }).catch(this.handlers.fail);
  }

  private async clear(): Promise<void> {
    try {
      this.state = await api<AssistantState>('/api/assistant/conversation', { method: 'DELETE' });
      this.draw();
      this.input.focus();
    } catch (error) {
      this.handlers.fail(error);
    }
  }
}
