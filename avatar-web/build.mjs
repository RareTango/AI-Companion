// Bundles the third-party renderers into plain scripts the WebView can load.
// Run: cd avatar-web && npm install && npm run build
import { build } from 'esbuild';

const out = '../app/src/main/assets/avatar/lib';
const common = { bundle: true, minify: true, format: 'iife', target: ['chrome110'], legalComments: 'none' };

await build({ ...common, entryPoints: ['src/vrm-entry.js'], outfile: `${out}/vrm-bundle.js` });
await build({ ...common, entryPoints: ['src/live2d-entry.js'], outfile: `${out}/live2d-bundle.js` });
console.log('avatar bundles written to', out);
