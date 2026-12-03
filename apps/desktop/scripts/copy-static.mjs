import { cpSync } from 'node:fs';

for (const f of [
  'theme.css',
  'palette-boot.js',
  'settings.html',
  'settings.css',
  'login.html',
  'login.css',
  'audio.html',
  'overlay.html',
  'answer.html',
  'audio-worklet.js',
])
  cpSync(`src/${f}`, `dist/${f}`);
