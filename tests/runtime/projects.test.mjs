import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { parseArgs } from '../../agent/.agents/skills/control-bot/scripts/projects.mjs';
import { parseArgs as scheduleArgs } from '../../agent/.agents/skills/schedule/scripts/schedule.mjs';

const cliPath = fileURLToPath(new URL('../../agent/.agents/skills/control-bot/scripts/projects.mjs', import.meta.url));

async function run(args, socketPath = '') {
  const child = spawn(process.execPath, [cliPath, ...args], {
    env: { ...process.env, PHONE_SOCKET: socketPath, PHONE_OWNER: 'test-conversation' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let stdout = '';
  let stderr = '';
  child.stdout.on('data', chunk => { stdout += chunk; });
  child.stderr.on('data', chunk => { stderr += chunk; });
  const [code] = await once(child, 'close');
  return { code, stdout, stderr };
}

test('project commands send authenticated operations and preserve project names and paths', async t => {
  const socketPath = process.platform === 'win32'
    ? `\\\\.\\pipe\\com.zoffl.android.bot-projects-${randomUUID()}`
    : path.join(os.tmpdir(), `projects-${randomUUID()}.sock`);
  const received = [];
  let project = { id: 'daily-news', name: 'Daily news', folder: 'daily-news', cwd: '/projects/daily-news' };
  const sockets = new Set();
  const server = net.createServer(socket => {
    sockets.add(socket);
    socket.on('close', () => sockets.delete(socket));
    socket.on('error', () => {});
    let input = '';
    socket.on('data', chunk => {
      input += chunk;
      if (!input.includes('\n')) return;
      const payload = JSON.parse(input.split('\n')[0]);
      received.push(payload);
      const result = payload.args.operation === 'create' ? { project }
        : payload.args.operation === 'list' ? { projects: [project] } : { deleted: true, id: project.id };
      socket.end(JSON.stringify({ id: payload.id, ok: true, result }) + '\n');
    });
  });
  server.listen(socketPath);
  await once(server, 'listening');
  t.after(async () => {
    for (const socket of sockets) socket.destroy();
    await new Promise(resolve => server.close(resolve));
  });
  const created = await run(['create', '--name', 'Daily news', '--folder', 'daily-news'], socketPath);
  assert.equal(created.code, 0, created.stdout);
  assert.equal(created.stderr, '');
  assert.deepEqual(JSON.parse(created.stdout).result.project, project);
  const task = scheduleArgs(['add', '--cron', '0 9 * * *', '--cwd', project.cwd, '--pi', 'This is a scheduled invocation. Follow AGENTS.md, read MEMORY.md, perform your task, and update MEMORY.md.']);
  assert.equal(task.args.cwd, project.cwd);
  assert.equal(task.args.action.type, 'pi');
  assert.equal((await run(['list'], socketPath)).code, 0);
  assert.equal((await run(['delete', project.id], socketPath)).code, 0);
  assert.deepEqual(received.map(payload => payload.args), [
    { operation: 'create', name: 'Daily news', folder: 'daily-news' },
    { operation: 'list' },
    { operation: 'delete', id: 'daily-news' },
  ]);
  project = { id: '--bot', name: 'Hyphen', folder: '--bot', cwd: '/projects/--bot' };
  const hyphen = await run(['create', '--name', 'Hyphen', '--folder', '--bot'], socketPath);
  assert.equal(hyphen.code, 0, hyphen.stdout);
  assert.deepEqual(JSON.parse(hyphen.stdout).result.project, project);
  const deleted = await run(['delete', project.id], socketPath);
  assert.equal(deleted.code, 0, deleted.stdout);
  assert.deepEqual(JSON.parse(deleted.stdout).result, { deleted: true, id: '--bot' });
  assert.deepEqual(received.slice(-2).map(payload => payload.args), [
    { operation: 'create', name: 'Hyphen', folder: '--bot' },
    { operation: 'delete', id: '--bot' },
  ]);
  for (const payload of received) {
    assert.equal(payload.owner, 'test-conversation');
    assert.equal(payload.command, 'projects');
    assert.match(payload.id, /^[0-9a-f-]{36}$/);
  }
});

test('project CLI rejects incomplete or unsafe arguments before connecting', async () => {
  for (const args of [
    ['unknown'], ['list', 'extra'], ['create'], ['create', '--name', 'Bot'],
    ['create', '--name', 'Bot', '--folder', ''], ['create', '--name', 'Bot', '--folder'],
    ['create', '--name', 'Bot', '--name', 'Other', '--folder', 'bot'],
    ['create', '--name', 'Bot', '--folder', 'bot', '--other', 'x'],
    ...['.', '..', '../outside', '/projects', 'a/b', 'a\\b', 'a\nb'].map(folder => ['create', '--name', 'Bot', '--folder', folder]),
    ['delete'], ['delete', ''], ['delete', 'one', 'two'],
  ]) assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' }, JSON.stringify(args));
  const invalid = await run(['delete']);
  assert.equal(invalid.code, 2);
  assert.equal(JSON.parse(invalid.stdout).error.code, 'INVALID_ARGUMENT');
  const unavailable = await run(['list']);
  assert.equal(unavailable.code, 1);
  assert.equal(JSON.parse(unavailable.stdout).error.code, 'UNAVAILABLE');
  const help = await run(['--help']);
  assert.equal(help.code, 0);
  assert.match(help.stdout, /projects\.mjs COMMAND/);
});
