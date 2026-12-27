import { Moon, Sun } from 'lucide';
import { h, icon, replace } from './dom';

export function themeToggle(): HTMLButtonElement {
  const button = h('button', { class: 'icon-button', type: 'button' });
  const render = () => {
    const light = document.documentElement.dataset.theme === 'light';
    const label = light ? 'Switch to dark mode' : 'Switch to light mode';
    button.setAttribute('aria-label', label);
    button.title = label;
    replace(button, icon(light ? Moon : Sun));
  };
  button.addEventListener('click', () => {
    const next = document.documentElement.dataset.theme === 'light' ? 'dark' : 'light';
    document.documentElement.dataset.theme = next;
    try {
      localStorage.setItem('napoli.theme', next);
    } catch {
      // The choice then lasts for this page only.
    }
    render();
    window.dispatchEvent(new CustomEvent('napoli:theme'));
  });
  render();
  return button;
}

export function mark(): SVGSVGElement {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('class', 'brand-mark');
  svg.setAttribute('aria-hidden', 'true');
  for (const [d, cls] of [['M10 4H4v16h16V4h-5', 'wall'], ['M12.5 1v10', 'door']] as const) {
    const path = document.createElementNS(ns, 'path');
    path.setAttribute('d', d);
    path.setAttribute('class', cls);
    svg.append(path);
  }
  return svg;
}
