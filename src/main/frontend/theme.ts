/** Dark unless the person chose light. Runs in the head so the page never flashes the wrong theme. */
let stored: string | null = null;
try {
  stored = localStorage.getItem('napoli.theme');
} catch {
  // Storage can be blocked; the default then applies.
}
document.documentElement.dataset.theme = stored === 'light' ? 'light' : 'dark';
