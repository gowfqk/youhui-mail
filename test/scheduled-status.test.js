import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn } from 'node:child_process';
import Database from 'better-sqlite3';

const ROOT = path.resolve(import.meta.dirname, '..');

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

function startServer(dir, port) {
  const child = spawn(process.execPath, [path.join(ROOT, 'server.js')], {
    env: { ...process.env, PORT: String(port), HOST: '127.0.0.1', DATA_DIR: dir },
    stdio: ['ignore', 'pipe', 'pipe']
  });
  return child;
}

async function stopServer(child) {
  if (child.exitCode !== null) return;
  child.kill();
  await new Promise((resolve) => {
    const timer = setTimeout(resolve, 3000);
    child.once('exit', () => { clearTimeout(timer); resolve(); });
  });
}

test('启动迁移把重试耗尽的中断定时邮件标记为失败，且可重试', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'youhui-sched-'));
  const port = freePort();
  let child = startServer(dir, port);
  try {
    // 首次启动负责建表
    await waitForServer(port, child);
    await stopServer(child);

    // 构造三类历史记录：旧版重试耗尽（有 sent_at）、发送中崩溃、正常等待
    const db = new Database(path.join(dir, 'mail.sqlite'));
    const now = Date.now();
    db.prepare(`INSERT INTO accounts (id,label,email,provider,imap_host,imap_port,imap_secure,smtp_host,smtp_port,smtp_secure,username,auth_type,credentials,created_at)
      VALUES ('acc','Acc','acc@example.com','custom','imap.example.com',993,1,'smtp.example.com',465,1,'acc@example.com','password','{}',?)`).run(now);
    const insert = db.prepare(`INSERT INTO scheduled_emails
      (account_id,to_addr,cc,bcc,subject,body,in_reply_to,references_header,attachments_encrypted,scheduled_at,created_at,attempts,sent_at)
      VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)`);
    const exhausted = insert.run('acc', 'a@b.c', '', '', 'exhausted', 'x', '', '', '', now - 60_000, now, 3, now - 30_000).lastInsertRowid;
    const crashed = insert.run('acc', 'a@b.c', '', '', 'crashed', 'x', '', '', '', now - 60_000, now, 1, null).lastInsertRowid;
    const pending = insert.run('acc', 'a@b.c', '', '', 'pending', 'x', '', '', '', now + 3600_000, now, 0, null).lastInsertRowid;
    db.prepare("UPDATE scheduled_emails SET status = 'sending' WHERE id = ?").run(crashed);
    db.close();

    child = startServer(dir, port);
    await waitForServer(port, child);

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
    const setup = await apiFetch('/api/setup', { method: 'POST', body: JSON.stringify({ password: 'scheduled-status-pass-1' }) });
    assert.equal(setup.status, 200);

    const list = await apiFetch('/api/scheduled');
    assert.equal(list.status, 200);
    const byId = new Map(list.data.scheduled.map((item) => [item.id, item]));

    const abandoned = byId.get(exhausted);
    assert.equal(abandoned.status, 'failed', '重试耗尽的记录不能显示为已发送');
    assert.equal(abandoned.sentAt, null);
    assert.ok(abandoned.lastError, '失败记录应带失败原因');

    const interrupted = byId.get(crashed);
    assert.equal(interrupted.status, 'failed', '发送中被中断的记录需人工核实后重试');
    assert.match(interrupted.lastError, /中断/);

    assert.equal(byId.get(pending).status, 'pending');

    // 失败记录可重试并回到 pending；等待中的记录不能通过重试接口重置
    const retry = await apiFetch(`/api/scheduled/${exhausted}/retry`, { method: 'POST' });
    assert.equal(retry.status, 200);
    const retryPending = await apiFetch(`/api/scheduled/${pending}/retry`, { method: 'POST' });
    assert.equal(retryPending.status, 409);

    const afterRetry = await apiFetch('/api/scheduled');
    const retried = afterRetry.data.scheduled.find((item) => item.id === exhausted);
    assert.equal(retried.status, 'pending');
    assert.equal(retried.attempts, 0);
    assert.equal(retried.lastError, '');
  } finally {
    await stopServer(child);
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
