import { h } from './dom';

const LINE = /^(\s*(?:- )*)((?:"[^"]*"|'[^']*'|[^\s#'"][^:#]*?):(?=\s|$))?(\s*)(.*)$/;

function value(text: string): Node | string {
  if (text === '') return '';
  if (text.startsWith('#')) return h('span', { class: 'y-comment' }, text);
  if (/^(true|false|null|~|-?\d+(\.\d+)?|\{\}|\[\])$/.test(text)) return h('span', { class: 'y-literal' }, text);
  return h('span', { class: 'y-string' }, text);
}

/** Colours a manifest line by line. Text is only ever added as text, never as markup. */
export function highlightYaml(source: string): HTMLElement {
  const lines = source.replace(/\n$/, '').split('\n').flatMap(line => {
    const [, indent = '', key = '', space = '', rest = ''] = LINE.exec(line) ?? ['', '', '', '', line];
    return [indent, key && h('span', { class: 'y-key' }, key), space, value(rest), '\n'];
  });
  return h('pre', { class: 'yaml', tabindex: '0' }, h('code', {}, lines.filter(l => l !== '')));
}
