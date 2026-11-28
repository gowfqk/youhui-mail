import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';

const read = (relativePath) => readFileSync(new URL(relativePath, import.meta.url), 'utf8');
const digest12 = (value) => createHash('sha256').update(value).digest('hex').slice(0, 12);

test('index.html complies with strict CSP without inline scripts or inline style attributes', () => {
  const index = read('../public/index.html');
  const themeInitSource = read('../public/theme-init.js');
  const themeInitName = index.match(/<script src="\/(theme-init-[a-f0-9]{12}\.js)">/)?.[1];

  assert.ok(themeInitName, 'index.html should load hashed external theme-init script');
  assert.equal(themeInitName, `theme-init-${digest12(themeInitSource)}.js`);
  assert.equal(read(`../public/${themeInitName}`), themeInitSource);
  assert.doesNotMatch(index, /<script(?![^>]*\bsrc=)[^>]*>/i, 'no inline <script> tags');
  assert.doesNotMatch(index, /\sstyle\s*=/i, 'no inline style= attributes');
});

test('Service Worker skips OAuth, identity, and MCP endpoints', () => {
  const sw = read('../public/sw.js');
  assert.match(sw, /\/oauth\//);
  assert.match(sw, /\/identity\//);
  assert.match(sw, /'\/mcp'/);
});

test('redesign-theme preserves mobile safe-area insets, prevents iOS zoom, and covers dark mode', () => {
  const theme = read('../public/redesign-theme.css');
  assert.match(theme, /\.app-shell\.mobile-reading \.detail-toolbar\s*\{[^}]*env\(safe-area-inset-top\)/);
  assert.match(theme, /\.app-shell\.mobile-reading \.detail-view\s*\{[^}]*env\(safe-area-inset-bottom\)/);
  assert.match(theme, /font-size:\s*16px !important/);
  assert.match(theme, /\.topbar-pref-btn\s*\{\s*display:\s*none !important;\s*\}/);
  assert.match(theme, /\[data-theme="dark"\] \.compose-header/);
  assert.match(theme, /\[data-theme="dark"\] \.mail-context-menu/);
  assert.match(theme, /\.list-resizer/);
  assert.match(theme, /\.crumb\s*\{\s*flex:\s*0 0 auto/);
});

test('app.js keeps thread view sorted newest-first by default and supports theme sync & compose minimize', () => {
  const app = read('../public/app.js');
  assert.match(app, /Object\.values\(threads\)\.sort\([\s\S]*?\);\s*\r?\n\s*if \(state\.olderFirst\) state\.messages\.reverse\(\);/);
  assert.match(app, /function applyThemePreference\(\)/);
  assert.match(app, /composeMinimizedBar/);
  assert.match(app, /youhui_list_width/);
  assert.match(app, /thread-switcher/);
});
