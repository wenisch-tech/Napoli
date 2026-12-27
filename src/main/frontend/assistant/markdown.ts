/**
 * Just enough Markdown for a chat answer. Everything becomes elements and text nodes, so nothing a model
 * writes is ever read as markup, and there are no links or images that could send anything anywhere.
 */
import { h } from '../dom';

const INLINE = /(`[^`\n]+`|\*\*[^*\n]+\*\*)/;

function inline(text: string): (Node | string)[] {
  return text.split(INLINE).filter(Boolean).map(part => {
    if (part.startsWith('`') && part.endsWith('`') && part.length > 2) return h('code', {}, part.slice(1, -1));
    if (part.startsWith('**') && part.endsWith('**') && part.length > 4) return h('strong', {}, part.slice(2, -2));
    return part;
  });
}

export function markdown(source: string): HTMLElement[] {
  const blocks: HTMLElement[] = [];
  const lines = source.split('\n');
  // The cast keeps the compiler from narrowing this to null inside the loop.
  let list = null as { tag: string; element: HTMLElement } | null;
  let paragraph: string[] = [];
  const flush = () => {
    if (paragraph.length) blocks.push(h('p', {}, inline(paragraph.join(' '))));
    paragraph = [];
  };
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]!;
    if (line.trimStart().startsWith('```')) {
      flush();
      list = null;
      const code: string[] = [];
      while (++i < lines.length && !lines[i]!.trimStart().startsWith('```')) code.push(lines[i]!);
      blocks.push(h('pre', { class: 'yaml', tabindex: '0' }, h('code', {}, code.join('\n'))));
      continue;
    }
    const item = /^\s*([-*]|\d+[.)])\s+(.*)$/.exec(line);
    if (item) {
      flush();
      const tag = /\d/.test(item[1]!) ? 'ol' : 'ul';
      if (list?.tag !== tag) {
        list = { tag, element: h(tag, {}) };
        blocks.push(list.element);
      }
      list.element.append(h('li', {}, inline(item[2]!)));
      continue;
    }
    const heading = /^#{1,6}\s+(.*)$/.exec(line);
    if (heading) {
      flush();
      list = null;
      blocks.push(h('p', {}, h('strong', {}, inline(heading[1]!))));
    } else if (line.trim() === '') {
      flush();
      list = null;
    } else {
      list = null;
      paragraph.push(line.trim());
    }
  }
  flush();
  return blocks;
}
