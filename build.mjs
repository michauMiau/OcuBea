// OcuBea WebUI build.
//
// Produces self-contained HTML pages in app/src/main/assets: CSS and bundled JS
// are inlined in every page, so the phone serves each asset without a separate
// <script src> to fetch.
//
//   node build.mjs          build once
//   node build.mjs --watch  rebuild on change
import { build, context, transform } from 'esbuild';
import { readFileSync, writeFileSync, statSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';

const root = dirname(fileURLToPath(import.meta.url));
const assetsDir = resolve(root, 'app/src/main/assets');
const cssFile = resolve(root, 'src/ui.css');
const pages = [
  ['index.html', 'live', 'Live'],
  ['controls.html', 'controls', 'Controls'],
  ['timeline.html', 'timeline', 'Timeline'],
  ['clips.html', 'clips', 'Clips'],
  ['device.html', 'device', 'Device'],
  ['api.html', 'api', 'API'],
  ['performance.html', 'performance', 'Performance'],
];

// A short id of the content actually shipped. Used as the favicon's query
// string so a changed build asks for a URL the browser has never cached,
// rather than relying on it noticing that the bytes behind one URL moved.
const buildId = (css, js) => createHash('sha256').update(css).update(js).digest('hex').slice(0, 8);

const shell = (css, js, v, page, title) => `<!DOCTYPE html>
<html lang="en" data-default-lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<meta name="theme-color" content="#0d1117">
<meta name="ocubea-build" content="${v}">
<title>OcuBea · ${title}</title>
<link rel="icon" type="image/png" href="/favicon.ico">
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&display=swap" rel="stylesheet">
<!-- No query string on the icon, deliberately. A build-id query here means a
     browser treats every build as a brand new URL, so the favicon can never be
     served from cache and the entry grows one dead URL per build. Changing the
     icon then means editing the file, which is the point: the icon is part of
     the app, not a build artefact, and it should look the same on every
     install. Cache-Control on the response is what bounds a stale copy. -->
<style>
${css}
</style>
</head>
<body data-page="${page}">
<div id="root"></div>
<script>
${js}
</script>
</body>
</html>
`;

const options = {
  entryPoints: [resolve(root, 'src/app.jsx')],
  bundle: true,
  minify: true,
  format: 'iife',
  target: 'es2018',
  // The phone is Android 6.0 (API 23); es2018 is well inside its support.
  jsx: 'automatic',
  jsxImportSource: 'preact',
  loader: { '.jsx': 'jsx' },
  write: false,
  logLevel: 'info',
};

async function emit(result) {
  const js = result.outputFiles[0].text;
  const { code: css } = await transform(readFileSync(cssFile, 'utf8'), {
    loader: 'css',
    minify: true,
  });
  const id = buildId(css, js);
  for (const [file, page, title] of pages) {
    const outFile = resolve(assetsDir, file);
    writeFileSync(outFile, shell(css, js, id, page, title));
    const kb = (statSync(outFile).size / 1024).toFixed(1);
    console.log(`${file}  ${kb} kB  (js ${(js.length / 1024).toFixed(1)} kB)`);
  }
}

if (process.argv.includes('--watch')) {
  const ctx = await context(options);
  await ctx.watch();
  // Rebuild on CSS edits too, which esbuild does not track for a plain read.
  const { watch: watchFs } = await import('node:fs');
  let cssTimer = null;
  watchFs(cssFile, () => {
    clearTimeout(cssTimer);
    cssTimer = setTimeout(async () => {
      await emit(await ctx.rebuild());
    }, 60);
  });
  console.log('watching src/ …');
} else {
  await emit(await build(options));
}
