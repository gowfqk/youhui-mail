import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { once } from 'node:events';
import { spawn } from 'node:child_process';
import vm from 'node:vm';
import express from 'express';
import Database from 'better-sqlite3';

const ROOT = path.resolve(import.meta.dirname, '..');

function makeCipher() {
  const key = crypto.randomBytes(32);
  return {
    encrypt(value) {
      const iv = crypto.randomBytes(12);
      const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
      const data = Buffer.concat([cipher.update(JSON.stringify(value), 'utf8'), cipher.final()]);
      return Buffer.concat([iv, cipher.getAuthTag(), data]).toString('base64');
    },
    decrypt(value) {
      const all = Buffer.from(value, 'base64');
      const decipher = crypto.createDecipheriv('aes-256-gcm', key, all.subarray(0, 12));
      decipher.setAuthTag(all.subarray(12, 28));
      return JSON.parse(Buffer.concat([decipher.update(all.subarray(28)), decipher.final()]).toString('utf8'));
    }
  };
}

function makeMemoryStorage() {
  const map = new Map();
  return {
    get length() { return map.size; },
    key(index) { return [...map.keys()][index] ?? null; },
    getItem(key) { return map.has(key) ? map.get(key) : null; },
    setItem(key, value) { map.set(String(key), String(value)); },
    removeItem(key) { map.delete(String(key)); }
  };
}

async function waitForServer(port, child) {
  const deadline = Date.now() + 10_000;
  while (Date.now() < deadline) {
    if (child.exitCode !== null) throw new Error(`Server exited early with ${child.exitCode}`);
    try {
      const res = await fetch(`http://127.0.0.1:${port}/api/status`);
      if (res.ok) return;
    } catch {}
    await new Promise((r) => setTimeout(r, 80));
  }
  throw new Error('Timed out waiting for server');
}

function freePort() {
  return 31000 + Math.floor(Math.random() * 15000);
}

test('mail-list-cache retains more than 30 unified inbox messages (up to 150)', async () => {
  const code = fs.readFileSync(path.join(ROOT, 'public/mail-list-cache.js'), 'utf8');
  const context = { Date };
  vm.runInNewContext(code, context);
  const cache = context.YouhuiMailListCache.create(makeMemoryStorage());
  const scope = { accountId: 'all', folder: 'INBOX', page: 1, query: '' };
  const messages = Array.from({ length: 80 }, (_, idx) => ({
    uid: 1000 - idx,
    accountId: idx % 2 ? 'a1' : 'a2',
    subject: `Msg ${idx}`,
    date: new Date(Date.now() - idx * 60_000).toISOString(),
    unread: true,
    flagged: false
  }));
  cache.write(scope, { messages, total: 120, hasMore: true });
  const events = [];
  await cache.load(scope, async () => ({ messages, total: 120, hasMore: true }), (data, source) => {
    events.push({ source, count: data.messages.length });
  });
  assert.equal(events[0].source, 'cache');
  assert.equal(events[0].count, 80);
});

test('UI templates expose new controls without inline styles or scripts', () => {
  const html = fs.readFileSync(path.join(ROOT, 'public/index.html'), 'utf8');
  for (const id of [
    'searchScope', 'selectModeButton', 'batchBar', 'emptyFolderButton',
    'composeBcc', 'saveDraftButton', 'scheduledDialog', 'moveFolderDialog',
    'settingsTabSecurity', 'settingsPanelSecurity', 'passwordChangeForm',
    'sessionsList', 'aiDailyTimeZone', 'translationTargetLang', 'aiClearChatButton',
    'accountEditId', 'accountSignature'
  ]) {
    assert.ok(html.includes(`id="${id}"`), `Missing #${id} in index.html`);
  }
  assert.equal(/\sstyle\s*=/i.test(html), false, 'index.html must not contain inline style=');
  const inlineScripts = [...html.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script>/gi)];
  assert.ok(inlineScripts.every((m) => /\bsrc\s*=/.test(m[1]) && m[2].trim() === ''));
  const appSource = fs.readFileSync(path.join(ROOT, 'public/app.js'), 'utf8');
  assert.ok(appSource.includes('custom-folder-toggle') && appSource.includes('customFolderList'), 'custom folders should be collapsible');
});

test('MCP supports non-delete batch manage_email, reply headers on send_email, and get_approval_status', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'youhui-mcp-ext-'));
  const db = new Database(path.join(dir, 'mail.db'));
  const token = 'test-mcp-token-' + crypto.randomUUID();
  db.exec(`
    CREATE TABLE IF NOT EXISTS app_preferences (key TEXT PRIMARY KEY, value TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS accounts (id TEXT PRIMARY KEY, label TEXT NOT NULL, email TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS mcp_approvals (
      id TEXT PRIMARY KEY, kind TEXT NOT NULL CHECK(kind IN ('manage_email', 'send_email')),
      account_id TEXT NOT NULL, payload_encrypted TEXT NOT NULL, created_at INTEGER NOT NULL,
      executing INTEGER NOT NULL DEFAULT 0
    );
  `);
  db.prepare('INSERT INTO app_preferences (key, value) VALUES (?, ?)').run('mcp_token_hash_full_access', crypto.createHash('sha256').update(token).digest('hex'));
  db.prepare('INSERT INTO accounts (id, label, email) VALUES (?, ?, ?)').run('acc-1', 'Work', 'work@example.test');

  const cipher = makeCipher();
  const batchCalls = [];
  const sentEmails = [];
  const { attachMcp } = await import(`${new URL('../mcp-service.js', import.meta.url).href}?t=${Date.now()}`);
  const app = express();
  app.use(express.json());
  attachMcp({
    app,
    auth: (_req, _res, next) => next(),
    db,
    hash: (v) => crypto.createHash('sha256').update(v).digest('hex'),
    encrypt: cipher.encrypt,
    decrypt: cipher.decrypt,
    mapAccount: (row) => row,
    listMailboxes: async () => [],
    fetchMessages: async () => ({ messages: [], total: 0 }),
    getMailDetail: async () => null,
    mutateMessage: async () => {},
    mutateMessagesBatch: async (account, folder, uids, action) => {
      batchCalls.push({ accountId: account.id, folder, uids, action });
      return uids.length;
    },
    sendMessage: async (_acc, payload) => {
      sentEmails.push(payload);
      return { messageId: '<sent@test>', savedToSent: true };
    },
    safeError: (e) => e.message
  });
  const server = app.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const port = server.address().port;
  const callMcp = async (name, args) => {
    const r = await fetch(`http://127.0.0.1:${port}/mcp`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name, arguments: args } })
    });
    const body = await r.json();
    return JSON.parse(body.result.content[0].text);
  };

  try {
    // Non-delete batch manage_email runs immediately
    const batchRes = await callMcp('manage_email', { accountId: 'acc-1', uids: [10, 11], action: 'archive', folder: 'INBOX' });
    assert.equal(batchRes.ok, true);
    assert.equal(batchRes.action, 'archive');
    assert.equal(batchRes.count, 2);
    assert.equal(batchCalls.length, 1);

    // send_email preserves inReplyTo & references through approval + get_approval_status
    const sendQueued = await callMcp('send_email', {
      accountId: 'acc-1', to: 'user@example.test', subject: 'Re: Hi', text: 'Reply text',
      inReplyTo: '<orig@example.test>', references: '<root@example.test> <orig@example.test>'
    });
    assert.equal(sendQueued.pendingConfirmation, true);

    const pendingStatus = await callMcp('get_approval_status', { approvalId: sendQueued.approvalId });
    assert.equal(pendingStatus.status, 'pending');

    const approveRes = await fetch(`http://127.0.0.1:${port}/api/mcp/approvals/${encodeURIComponent(sendQueued.approvalId)}/approve`, { method: 'POST' });
    assert.equal(approveRes.status, 200);
    assert.equal(sentEmails.length, 1);
    assert.equal(sentEmails[0].inReplyTo, '<orig@example.test>');
    assert.equal(sentEmails[0].references, '<root@example.test> <orig@example.test>');

    const doneStatus = await callMcp('get_approval_status', { approvalId: sendQueued.approvalId });
    assert.equal(doneStatus.status, 'approved');
  } finally {
    server.close();
    db.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('AI config timezone and translation endpoint targetLang validation', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'youhui-ai-ext-'));
  const db = new Database(path.join(dir, 'mail.db'));
  db.exec(`
    CREATE TABLE IF NOT EXISTS app_preferences (key TEXT PRIMARY KEY, value TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS accounts (id TEXT PRIMARY KEY, label TEXT NOT NULL, email TEXT NOT NULL);
  `);
  const cipher = makeCipher();
  const { attachAI } = await import(`${new URL('../ai-service.js', import.meta.url).href}?t=${Date.now()}`);
  const app = express();
  app.use(express.json());
  attachAI({
    app,
    auth: (_r, _s, n) => n(),
    db,
    encrypt: cipher.encrypt,
    decrypt: cipher.decrypt,
    mapAccount: (r) => r,
    withFreshAccount: async (_a, fn) => fn(_a),
    makeImap: () => null,
    simpleParser: async () => ({})
  });
  const server = app.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const port = server.address().port;
  try {
    const putCfg = await fetch(`http://127.0.0.1:${port}/api/ai/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        providerName: 'Test', baseUrl: 'https://api.openai.com/v1', model: 'gpt-4o-mini',
        apiKey: 'sk-test-secret-1234', dailySummaryEnabled: false, dailySummaryTime: '09:30',
        dailySummaryTimeZone: 'America/New_York'
      })
    });
    const cfg = await putCfg.json();
    assert.equal(putCfg.status, 200);
    assert.equal(cfg.dailySummaryTimeZone, 'America/New_York');

    const streamUnconfigured = await fetch(`http://127.0.0.1:${port}/api/ai/chat/stream`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ message: '' })
    });
    assert.equal(streamUnconfigured.status, 400);

    const transUnconfigured = await fetch(`http://127.0.0.1:${port}/api/translation/translate`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text: 'Hello', targetLang: 'ja' })
    });
    assert.equal(transUnconfigured.status, 409);
  } finally {
    server.close();
    db.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('Server endpoints: scheduled text/body, signatures, sessions, password change, batch/empty guards', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'youhui-srv-ext-'));
  const port = freePort();
  const child = spawn(process.execPath, [path.join(ROOT, 'server.js')], {
    env: { ...process.env, PORT: String(port), HOST: '127.0.0.1', DATA_DIR: dir },
    stdio: ['ignore', 'pipe', 'pipe']
  });
  let cookie = '';
  const apiFetch = async (urlPath, opts = {}) => {
    const res = await fetch(`http://127.0.0.1:${port}${urlPath}`, {
      ...opts,
      headers: { 'Content-Type': 'application/json', Origin: `http://127.0.0.1:${port}`, ...(cookie ? { Cookie: cookie } : {}), ...(opts.headers || {}) }
    });
    const setCookie = res.headers.get('set-cookie');
    if (setCookie) cookie = setCookie.split(';')[0];
    const data = await res.json().catch(() => ({}));
    return { status: res.status, data };
  };
  try {
    await waitForServer(port, child);
    const setupRes = await apiFetch('/api/setup', { method: 'POST', body: JSON.stringify({ password: 'initial-password-1234' }) });
    assert.equal(setupRes.status, 200);

    // Signatures filter unknown account IDs cleanly and persist valid ones
    const sigPutFiltered = await apiFetch('/api/preferences/signatures', { method: 'PUT', body: JSON.stringify({ signatures: { unknownId: 'ignored' } }) });
    assert.equal(sigPutFiltered.status, 200);
    assert.deepEqual(sigPutFiltered.data.signatures, {});
    const sigGet = await apiFetch('/api/preferences/signatures');
    assert.equal(sigGet.status, 200);

    // Scheduled email validation and CRUD (requires existing accountId in accounts table)
    const missingAcc = await apiFetch('/api/schedule', {
      method: 'POST',
      body: JSON.stringify({ accountId: 'none', to: 'a@b.c', subject: 'Hi', text: 'Body', scheduledAt: Date.now() + 60_000 })
    });
    assert.equal(missingAcc.status, 404);
    const schedList = await apiFetch('/api/scheduled');
    assert.equal(schedList.status, 200);
    assert.deepEqual(schedList.data.scheduled, []);

    // 定时邮件：只有失败记录可重试；不存在或非失败状态返回 409，删除同样拒绝
    const retryMissing = await apiFetch('/api/scheduled/999/retry', { method: 'POST' });
    assert.equal(retryMissing.status, 409);
    const deleteMissing = await apiFetch('/api/scheduled/999', { method: 'DELETE' });
    assert.equal(deleteMissing.status, 404);

    // 草稿必须有有效发件账户
    const draftMissingAcc = await apiFetch('/api/drafts', {
      method: 'POST',
      body: JSON.stringify({ accountId: 'none', to: 'a@b.c', subject: 'Draft', text: 'Body' })
    });
    assert.equal(draftMissingAcc.status, 404);

    // Folder empty guard & batch action guard
    const badEmpty = await apiFetch('/api/folder/empty', { method: 'POST', body: JSON.stringify({ folder: 'INBOX', accountId: 'all' }) });
    assert.equal(badEmpty.status, 400);
    const badBatch = await apiFetch('/api/messages/batch-action', { method: 'POST', body: JSON.stringify({ items: [{ accountId: 'a', folder: 'INBOX', uid: 1 }], action: 'nuke' }) });
    assert.equal(badBatch.status, 400);
    const missingEdit = await apiFetch('/api/accounts/nonexistent', { method: 'PUT', body: JSON.stringify({ label: 'X' }) });
    assert.equal(missingEdit.status, 404);

    // Sessions & password change
    const sessList = await apiFetch('/api/sessions');
    assert.equal(sessList.status, 200);
    assert.ok(sessList.data.sessions.some((s) => s.current === true));

    const pwWrong = await apiFetch('/api/password', {
      method: 'POST', body: JSON.stringify({ currentPassword: 'wrong-password', newPassword: 'updated-password-5678' })
    });
    assert.equal(pwWrong.status, 401);

    const pwOk = await apiFetch('/api/password', {
      method: 'POST', body: JSON.stringify({ currentPassword: 'initial-password-1234', newPassword: 'updated-password-5678', revokeOtherSessions: true })
    });
    assert.equal(pwOk.status, 200);
    assert.equal(pwOk.data.ok, true);

    // Verify new password can log in
    cookie = '';
    const loginNew = await apiFetch('/api/login', { method: 'POST', body: JSON.stringify({ password: 'updated-password-5678' }) });
    assert.equal(loginNew.status, 200);
  } finally {
    child.kill('SIGTERM');
    await Promise.race([once(child, 'exit'), new Promise((r) => setTimeout(r, 1500))]);
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
