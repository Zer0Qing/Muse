import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { createMuseNodeServer } from '../server.mjs';

const bearer = 'browser-profile-test-bearer';
const profileKey = 'ab'.repeat(32);
const otherKey = 'cd'.repeat(32);
const access = '12'.repeat(32);
const origin = 'https://example.test';
const home = async (t) => {
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'muse-browser-profile-'));
  t.after(() => fs.rm(directory, { recursive: true, force: true }));
  return directory;
};

function fixtures() {
  const contexts = [];
  const cookie = (domain, name, secure = true) => ({
    domain, name, secure, value: 'test-secret-' + name, path: '/', expires: -1, httpOnly: true, sameSite: 'Lax',
  });
  const storage = {
    cookies: [
      cookie('example.test', 'host'),
      cookie('.example.test', 'shared-domain'),
      cookie('other.test', 'other-site'),
      cookie('example.test', 'insecure', false),
      { ...cookie('example.test', 'partitioned'), partitionKey: 'https://test.test' },
    ],
    origins: [
      { origin, localStorage: [{ name: 'authorization', value: 'test-secret-host-storage' }] },
      { origin: 'https://other.test', localStorage: [{ name: 'authorization', value: 'test-secret-other-storage' }] },
    ],
  };
  const browser = {
    async newContext(options) {
      const context = {
        options,
        pageUrl: 'about:blank',
        async route(_, handler) { context.routeHandler = handler; },
        async routeWebSocket(_, handler) { context.wsRouteHandler = handler; },
        async storageState() { return storage; },
        async close() { context.closed = true; },
        async newPage() {
          return {
            async goto(url) { context.pageUrl = url; },
            url() { return context.pageUrl; },
            async title() { return 'Test sign-in'; },
            isClosed() { return false; },
            async screenshot() { return Buffer.from('test'); },
          };
        },
      };
      contexts.push(context);
      return context;
    },
  };
  return { contexts, browser };
}

async function node(t, homeDir, enabled = true) {
  const app = createMuseNodeServer({ homeDir, token: bearer, browserProfilesEnabled: enabled });
  const fixture = fixtures();
  app.ensureBrowser = async () => fixture.browser;
  const { port } = await app.start(0);
  t.after(() => app.stop());
  return { app, port, contexts: fixture.contexts, base: 'http://127.0.0.1:' + port };
}

async function request(base, pathname, body, accessHeader) {
  const headers = { Authorization: 'Bearer ' + bearer };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (accessHeader) headers['X-Muse-Browser-Session'] = accessHeader;
  const response = await fetch(base + pathname, {
    method: body === undefined ? 'GET' : 'POST',
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  return { status: response.status, body: await response.json() };
}

function upgrade(port, sid, accessHeader) {
  return new Promise((resolve, reject) => {
    const req = http.request({
      port,
      hostname: '127.0.0.1',
      path: '/browser/' + sid,
      headers: {
        Connection: 'Upgrade',
        Upgrade: 'websocket',
        'Sec-WebSocket-Key': 'dGhlIHNhbXBsZSBub25jZQ==',
        'Sec-WebSocket-Version': '13',
        Authorization: 'Bearer ' + bearer,
        ...(accessHeader ? { 'X-Muse-Browser-Session': accessHeader } : {}),
      },
    });
    req.on('upgrade', (response, socket) => resolve({ status: response.statusCode, socket }));
    req.on('response', (response) => { response.resume(); resolve({ status: response.statusCode }); });
    req.on('error', reject);
    req.end();
  });
}

test('ordinary nodes and ordinary browser opens never enable or restore private profiles', async (t) => {
  const ordinary = await node(t, await home(t), false);
  assert.equal((await request(ordinary.base, '/health')).body.browserProfilesEnabled, false);
  assert.equal((await request(ordinary.base, '/browser/start', { url: origin })).status, 200);
  assert.equal(ordinary.contexts[0].options.storageState, undefined);
  assert.equal((await request(ordinary.base, '/browser/start', {
    url: origin, profileKey, profileMode: 'fresh',
  }, access)).status, 403);
  assert.equal((await request(ordinary.base, '/browser/profiles/forget', { url: origin, profileKey })).status, 403);
});

test('dedicated nodes isolate code and persist only explicitly saved encrypted single-site state', async (t) => {
  const homeDir = await home(t);
  const first = await node(t, homeDir);
  assert.equal((await request(first.base, '/health')).body.browserProfilesEnabled, true);
  for (const route of ['/exec', '/env/ensure', '/files', '/watchers/upsert', '/outbox']) {
    assert.equal((await request(first.base, route, {})).status, 403);
  }
  assert.equal((await request(first.base, '/browser/start', { url: origin })).status, 403);

  const vault = path.join(homeDir, '.muse-node', 'browser-profiles');
  const fresh = await request(first.base, '/browser/start', { url: origin, profileKey, profileMode: 'fresh' }, access);
  assert.equal(fresh.status, 200);
  assert.equal(first.contexts[0].options.storageState, undefined);
  assert.deepEqual(await fs.readdir(vault), []);
  assert.equal((await upgrade(first.port, fresh.body.sid)).status, 404);
  assert.equal((await upgrade(first.port, fresh.body.sid, otherKey)).status, 404);
  const live = await upgrade(first.port, fresh.body.sid, access);
  assert.equal(live.status, 101);
  const save = { url: origin, sid: fresh.body.sid, profileKey };
  assert.equal((await request(first.base, '/browser/profiles/save', save)).status, 404);
  assert.equal((await request(first.base, '/browser/profiles/save', { ...save, url: 'http://example.test' }, access)).status, 400);
  const response = await request(first.base, '/browser/profiles/save', save, access);
  assert.deepEqual(response, { status: 200, body: { ok: true } });
  const files = await fs.readdir(vault);
  assert.equal(files.length, 1);
  const file = path.join(vault, files[0]);
  assert.equal((await fs.stat(file)).mode & 0o777, 0o600);
  assert.equal((await fs.readFile(file)).includes(Buffer.from('test-secret')), false);
  live.socket.destroy();
  await first.app.stop();

  const unsafe = createMuseNodeServer({ homeDir, token: bearer, browserProfilesEnabled: false });
  await assert.rejects(unsafe.start(0), /dedicated browser profile vault/);
  const second = await node(t, homeDir);
  const missing = await request(second.base, '/browser/start', {
    url: origin, profileKey: otherKey, profileMode: 'restore',
  }, access);
  assert.equal(missing.status, 404);
  const restored = await request(second.base, '/browser/start', { url: origin, profileKey, profileMode: 'restore' }, access);
  assert.equal(restored.status, 200);
  assert.equal(JSON.stringify(restored.body).includes('test-secret'), false);
  const restoredContext = second.contexts[0];
  const state = restoredContext.options.storageState;
  assert.deepEqual(state.cookies.map((cookie) => cookie.name), ['host']);
  assert.deepEqual(state.origins.map((item) => item.origin), [origin]);
  assert.equal(restoredContext.options.serviceWorkers, 'block');

  async function checkRequest(url, status, location) {
    const ops = [];
    await restoredContext.routeHandler({
      request: () => ({ url: () => url }),
      abort: async () => { ops.push('abort'); },
      fetch: async (options) => {
        assert.equal(options.maxRedirects, 0);
        ops.push('fetch');
        return { status: () => status, headers: () => ({ location }), dispose: async () => {} };
      },
      fulfill: async () => { ops.push('fulfill'); },
    });
    return ops;
  }
  assert.deepEqual(await checkRequest('https://other.test'), ['abort']);
  assert.deepEqual(await checkRequest(origin + ':12345'), ['abort']);
  assert.deepEqual(await checkRequest(origin, 302, 'https://other.test'), ['fetch', 'abort']);
  assert.deepEqual(await checkRequest(origin, 302, '/elsewhere'), ['fetch', 'abort']);
  assert.deepEqual(await checkRequest(origin, 200), ['fetch', 'fulfill']);

  assert.equal((await request(second.base, '/browser/profiles/forget', { url: origin, profileKey })).status, 200);
  assert.equal(restoredContext.closed, true);
  assert.deepEqual(await fs.readdir(vault), []);
  assert.equal((await request(second.base, '/browser/start', { url: origin, profileKey, profileMode: 'restore' }, access)).status, 404);
});
