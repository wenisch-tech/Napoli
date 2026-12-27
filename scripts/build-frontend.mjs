import * as esbuild from 'esbuild';
import { copyFile, cp, mkdir } from 'node:fs/promises';

const outdir = 'target/classes/static/assets';
const common = { bundle: true, minify: true, logLevel: 'warning', target: 'es2022' };

const builds = [
  // theme.js runs before the page paints, so it is a plain script of its own.
  { ...common, entryPoints: ['src/main/frontend/theme.ts'], format: 'iife', outfile: `${outdir}/theme.js` },
  {
    ...common,
    // The code editor is an entry of its own, so that it is only fetched when a policy is opened.
    entryPoints: ['src/main/frontend/app.ts', 'src/main/frontend/login.ts', 'src/main/frontend/napoli.css',
      'src/main/frontend/editor/monaco.ts'],
    format: 'esm',
    splitting: true,
    outdir,
    entryNames: '[name]',
    chunkNames: 'chunks/[name]-[hash]',
    assetNames: 'fonts/[name]',
    loader: { '.woff2': 'file', '.woff': 'file', '.ttf': 'file' }
  },
  // Web workers are loaded by address, each as one plain script.
  ...[['editor.worker', 'monaco-editor/esm/vs/editor/editor.worker.js'], ['yaml.worker', 'monaco-yaml/yaml.worker.js']]
    .map(([name, entry]) => ({ ...common, entryPoints: [entry], format: 'iife', outfile: `${outdir}/${name}.js` }))
];

await mkdir(outdir, { recursive: true });
await copyFile('src/main/frontend/favicon.svg', 'target/classes/static/favicon.svg');
await cp('src/main/frontend/icons/k8s', `${outdir}/k8s`, { recursive: true });

if (process.argv.includes('--watch')) {
  const contexts = await Promise.all(builds.map(options => esbuild.context(options)));
  await Promise.all(contexts.map(context => context.watch()));
} else {
  await Promise.all(builds.map(options => esbuild.build(options)));
}
