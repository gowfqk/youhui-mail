import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const read = (relativePath) => readFileSync(new URL(relativePath, import.meta.url), 'utf8');
const stylesheet = read('../public/style.css');

test('settings, scheduled mail and logout are outside the scrolling sidebar list', () => {
  const sidebar = read('../public/index.html').match(/<aside id="sidebar"[^>]*>([\s\S]*?)<\/aside>/)?.[1];
  const sections = sidebar?.match(/<div class="sidebar-scroll">([\s\S]*?)<div class="sidebar-footer">([\s\S]*)/);
  assert.ok(sections, 'sidebar needs a scrolling list and a separate footer');
  const [, list, footer] = sections;
  for (const id of ['accountNav', 'customFolderNav', 'addAccountQuick']) assert.ok(list.includes(`id="${id}"`));
  for (const id of ['manageAccountsButton', 'scheduledNavButton', 'logoutButton']) {
    assert.ok(footer.includes(`id="${id}"`));
    assert.ok(!list.includes(`id="${id}"`));
  }
});

test('sidebar reserves space for its footer at all widths and can scroll in a short viewport', () => {
  assert.match(stylesheet, /\.sidebar-scroll\s*\{[^}]*flex:\s*1\s+1\s+auto;[^}]*overflow-y:\s*auto/);
  assert.match(stylesheet, /\.sidebar-footer\s*\{[^}]*flex-shrink:\s*0/);
  assert.match(stylesheet, /\.sidebar\s*\{[^}]*height:\s*100dvh;[^}]*overflow-y:\s*auto/);
  assert.match(stylesheet, /\.app-shell \.sidebar\{[^}]*env\(safe-area-inset-bottom\)/);
  const theme = read('../public/redesign-theme.css');
  assert.doesNotMatch(stylesheet + theme, /\.(?:account-nav|custom-folder-nav|custom-folder-list)\s*\{[^}]*overflow(?:-y)?:\s*(?:auto|scroll)/,
    'account and custom folder rows should scroll with the list, not in nested scroll containers');
});
