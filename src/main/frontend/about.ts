import { BookOpen, GitFork, Info, X } from 'lucide';
import { h, icon } from './dom';

const REPOSITORY = 'https://github.com/wenisch-tech/Napoli';
const DOCUMENTATION = 'https://wenisch-tech.github.io/Napoli/';

/** The info button of the top bar: who made this, under which licence, and where to read more. */
export function aboutButton(): HTMLButtonElement {
  return h('button', { type: 'button', class: 'icon-button', 'aria-label': 'About Napoli', title: 'About Napoli',
    'aria-haspopup': 'dialog', onclick: show }, icon(Info));
}

function show() {
  const link = (href: string, glyph: typeof Info, label: string) =>
    h('li', {}, h('a', { href, target: '_blank', rel: 'noopener noreferrer' }, icon(glyph), h('span', {}, label)));
  const dialog = h('dialog', { class: 'about', 'aria-labelledby': 'about-title' });
  dialog.append(
    h('header', {},
      h('h2', { id: 'about-title' }, 'About Napoli'),
      h('button', { type: 'button', class: 'icon-button', 'aria-label': 'Close', onclick: () => dialog.close() }, icon(X))),
    h('p', {}, 'Napoli is free software, licensed under the GNU Affero General Public License v3.0 (AGPL-3.0).'),
    h('p', {}, 'Developed by Jean-Fabian Wenisch.'),
    h('ul', {},
      link(REPOSITORY, GitFork, 'Source code on GitHub'),
      link(DOCUMENTATION, BookOpen, 'Documentation')));
  // A click that lands on the dialog itself came from the backdrop around it.
  dialog.addEventListener('click', event => {
    if (event.target === dialog) dialog.close();
  });
  dialog.addEventListener('close', () => dialog.remove());
  document.body.append(dialog);
  dialog.showModal();
}
