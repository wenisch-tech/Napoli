/** The code editor. Large, so it is only fetched when a policy is opened. */
import * as monaco from 'monaco-editor/esm/vs/editor/editor.api.js';
import 'monaco-editor/esm/vs/editor/editor.all.js';
import 'monaco-editor/esm/vs/basic-languages/yaml/yaml.contribution.js';
// @ts-expect-error Monaco ships no types for this module.
import { createWebWorker } from 'monaco-editor/esm/vs/common/workers.js';
import { configureMonacoYaml } from 'monaco-yaml';
import { networkPolicySchema } from './schema';

(globalThis as { MonacoEnvironment?: unknown }).MonacoEnvironment = {
  getWorker: (_id: string, label: string) =>
    new Worker(label === 'yaml' ? '/assets/yaml.worker.js' : '/assets/editor.worker.js', { name: label })
};

document.head.append(Object.assign(document.createElement('link'), { rel: 'stylesheet', href: '/assets/monaco.css' }));

// Since 0.55 a language worker is started by a function monaco-yaml does not yet call.
configureMonacoYaml({ ...monaco, editor: { ...monaco.editor, createWebWorker } } as unknown as typeof monaco, {
  enableSchemaRequest: false,
  schemas: [{ uri: 'inmemory://napoli/networkpolicy.json', fileMatch: ['**/networkpolicy-*.yaml'], schema: networkPolicySchema }]
});

function theme(): void {
  const style = getComputedStyle(document.documentElement);
  const color = (name: string) => style.getPropertyValue(name).trim();
  const light = document.documentElement.dataset.theme === 'light';
  monaco.editor.defineTheme('napoli', {
    base: light ? 'vs' : 'vs-dark',
    inherit: true,
    // Plain colours for YAML, matching the manifests shown elsewhere.
    rules: [
      { token: 'type.yaml', foreground: color('--accent').slice(1) },
      { token: 'string.yaml', foreground: color('--ok').slice(1) },
      { token: 'number.yaml', foreground: color('--limited').slice(1) },
      { token: 'keyword.yaml', foreground: color('--limited').slice(1) },
      { token: 'comment.yaml', foreground: color('--muted').slice(1) }
    ],
    colors: {
      'editor.background': color('--bg'),
      'editorGutter.background': color('--bg'),
      'editorLineNumber.foreground': color('--muted'),
      'editorWidget.background': color('--surface'),
      'editorWidget.border': color('--line'),
      focusBorder: color('--accent')
    }
  });
  monaco.editor.setTheme('napoli');
}
window.addEventListener('napoli:theme', theme);

export interface Code {
  get value(): string;
  set value(text: string);
  /** Starts over with another policy, with nothing to undo. */
  reset(text: string): void;
  /** Editors for Kubernetes policies get completion and checks. */
  kind(standard: boolean): void;
}

/**
 * The editor is made once and kept: tearing one down while it still has work queued makes Monaco
 * throw.
 */
export function codeEditor(host: HTMLElement, changed: () => void): Code {
  theme();
  // Which schema applies goes by the model's address, so there is one model for each case.
  const model = (name: string) => monaco.editor.createModel('', 'yaml', monaco.Uri.parse(`inmemory://napoli/${name}.yaml`));
  const models = { standard: model('networkpolicy-1'), other: model('policy-1') };
  let current = models.standard;
  let silent = false;
  const editor = monaco.editor.create(host, {
    model: current,
    automaticLayout: true,
    minimap: { enabled: false },
    scrollBeyondLastLine: false,
    tabSize: 2,
    fontSize: 12.5,
    fontFamily: 'ui-monospace, "Cascadia Code", Menlo, monospace',
    contextmenu: false,
    wordWrap: 'on',
    ariaLabel: 'Policy as YAML',
    quickSuggestions: { other: true, comments: false, strings: true }
  });
  editor.onDidChangeModelContent(() => {
    if (!silent) changed();
  });
  const quietly = (run: () => void) => {
    silent = true;
    run();
    silent = false;
  };
  return {
    get value() {
      return current.getValue();
    },
    set value(text: string) {
      if (text === current.getValue()) return;
      // An edit rather than a new value, so that undo still works after the form wrote something.
      quietly(() => current.pushEditOperations([], [{ range: current.getFullModelRange(), text }], () => null));
    },
    reset(text: string) {
      quietly(() => current.setValue(text));
      editor.setScrollTop(0);
    },
    kind(standard: boolean) {
      const next = standard ? models.standard : models.other;
      if (next === current) return;
      quietly(() => {
        next.setValue(current.getValue());
        current = next;
        editor.setModel(next);
      });
    }
  };
}
