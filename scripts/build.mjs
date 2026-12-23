import { cp, mkdir, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import { spawnSync } from 'node:child_process';

const modules = (await readdir('src', {recursive: true}))
  .filter(file => file.endsWith('.mjs')).map(file => 'src/' + file);
const scripts = [...modules, 'prototype/js/ui.js', 'src/radar.js'];
for (const script of scripts) {
  const check = spawnSync(process.execPath, ['--check', script], {stdio: 'inherit'});
  if (check.status !== 0) process.exit(1);
}
await rm('dist', {recursive: true, force: true});
await mkdir('dist/js', {recursive: true});
await cp('src', 'dist', {recursive: true});
const qa = process.env.WESH_QA === '1';
await writeFile('dist/release-policy.mjs', `export const QA_BUILD = ${qa};
`);
await writeFile('dist/release-policy.json', JSON.stringify({experimental:qa}));

await cp('public-legal', 'dist/legal', {recursive: true}).catch(error => { if(error.code !== 'ENOENT') throw error; });
await cp('prototype/css', 'dist/css', {recursive: true});
await cp('prototype/js/ui.js', 'dist/js/ui.js');
await cp('src/radar.js','dist/js/radar.js');
// WESH Optical: the QR drawer and reader, served from the app itself (CSP script-src 'self').
await mkdir('dist/vendor', {recursive: true});
await cp('node_modules/qrcode-generator/dist/qrcode.mjs', 'dist/vendor/qrcode.mjs');
await cp('node_modules/jsqr/dist/jsQR.js', 'dist/js/jsQR.js');
await rm('dist/radar.js');
const fonts = [
  {slug: 'hanken-grotesk', family: 'Hanken Grotesk', weights: [400, 600]},
  {slug: 'saira-semi-condensed', family: 'Saira Semi Condensed', weights: [500, 600]}
];
await mkdir('dist/fonts', {recursive: true});
const fontRules = [];
for (const {slug, family, weights} of fonts) {
  const dir = 'node_modules/@fontsource/' + slug;
  await cp(dir + '/LICENSE', `dist/fonts/${slug}-LICENSE.txt`);
  for (const weight of weights) {
    const file = `${slug}-latin-${weight}-normal.woff2`;
    await cp(dir + '/files/' + file, 'dist/fonts/' + file);
    fontRules.push(`@font-face{font-family:"${family}";font-weight:${weight};font-style:normal;font-display:swap;src:url("../fonts/${file}") format("woff2")}`);
  }
}
await writeFile('dist/css/fonts.css', fontRules.join('\n'));
const html = (await readFile('prototype/index.html', 'utf8')).replace(/\r\n/g, '\n');
await writeFile('dist/index.html', html
  .replace('<title>MESH</title>', '<title>WESH</title>')
  .replace('</head>', `<meta http-equiv="Content-Security-Policy" content="default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self'; connect-src 'self'; frame-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'"></head>`)
  .replace(/^<meta name="claude:search".*\n/m, '')
  .replace(/^<link rel="stylesheet" href="https:\/\/fonts.googleapis.com.*\n/m,
    '<link rel="stylesheet" href="css/fonts.css"><link rel="stylesheet" href="wesh.css">\n')
  .replace(/^<(?:div id="wel"|dialog id="sheet"|div id="toast").*\n/gm, '')
  .replace(/<script src="js\/ui.js".*<\/script>/,
    '<script src="js/ui.js"></script><script src="js/radar.js"></script><script type="module" src="app.mjs"></script>'));
