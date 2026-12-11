const assert = require('node:assert/strict');
const { before, beforeEach, after, test } = require('node:test');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { once } = require('node:events');
const express = require('express');
const cookieParser = require('cookie-parser');
const jwt = require('jsonwebtoken');
const AdmZip = require('adm-zip');

// Exercise the real HTTP routers, JWT middleware, controllers, and filesystem.
// Only the SQL Server connection and storage location are replaced. Never use
// the repository's data/bin directories or an existing user's database.
const sandbox = fs.mkdtempSync(path.join(os.tmpdir(), 'android-data-auth-'));
const DATA_ROOT = path.join(sandbox, 'data');
const BIN_ROOT = path.join(sandbox, 'bin');
const users = [{ id: 1, username: 'alice' }, { id: 2, username: 'bob' }, { id: 3, username: 'carol' }];
let shares = [];
let queries = [];
let databaseUnavailable = false;
const findUser = name => users.find(user => user.username === String(name).toLowerCase());

const pool = {
  request() {
    const inputs = {};
    return {
      input(name, ...args) { inputs[name] = args.at(-1); return this; },
      async query(text) {
        queries.push({ text, inputs });
        if (databaseUnavailable) throw new Error('PRIVATE_DATABASE_ERROR');
        const sql = text.replace(/\s+/g, ' ').trim();
        if (sql === 'SELECT id FROM users WHERE username = @username') {
          const user = findUser(inputs.username);
          return { recordset: user ? [{ id: user.id }] : [] };
        }
        if (sql === 'SELECT username FROM users WHERE id = @id') {
          const user = users.find(user => user.id === inputs.id);
          return { recordset: user ? [{ username: user.username }] : [] };
        }
        if (sql.startsWith('SELECT sf.permission, o.username AS ownerUsername')) {
          const owner = findUser(inputs.owner);
          const target = findUser(inputs.target);
          return { recordset: shares.filter(share => share.owner_id === owner?.id
            && share.target_id === target?.id && share.file_path === inputs.file_path)
            .map(share => ({ permission: share.permission, ownerUsername: owner.username })) };
        }
        if (sql.startsWith('IF NOT EXISTS')) {
          const existing = shares.find(share => share.owner_id === inputs.owner_id
            && share.target_id === inputs.target_id && share.file_path === inputs.file_path);
          if (existing) existing.permission = inputs.permission;
          else shares.push({ ...inputs });
          return { recordset: [], rowsAffected: [1] };
        }
        if (sql.startsWith('DELETE FROM share_file')) {
          const oldLength = shares.length;
          shares = shares.filter(share => !(share.owner_id === inputs.owner_id
            && share.target_id === inputs.target_id && share.file_path === inputs.file_path));
          return { recordset: [], rowsAffected: [oldLength - shares.length] };
        }
        if (sql.startsWith('UPDATE share_file SET file_path')) {
          const share = shares.find(share => share.owner_id === inputs.owner_id
            && share.target_id === inputs.target_id && share.file_path === inputs.old_file_path);
          if (share) share.file_path = inputs.new_file_path;
          return { recordset: [], rowsAffected: [share ? 1 : 0] };
        }
        if (sql.includes('WHERE sf.owner_id = @owner_id')) {
          return { recordset: shares.filter(share => share.owner_id === inputs.owner_id
            && (!inputs.file_path || share.file_path === inputs.file_path))
            .map(share => ({ ...share, targetUsername: users.find(user => user.id === share.target_id).username })) };
        }
        if (sql.includes('WHERE sf.target_id = @target_id')) {
          return { recordset: shares.filter(share => share.target_id === inputs.target_id)
            .map(share => ({ ...share, ownerUsername: users.find(user => user.id === share.owner_id).username })) };
        }
        throw new Error(`Unexpected SQL in authorization test: ${sql}`);
      },
    };
  },
};

function replaceModule(relativePath, exports) {
  const filename = require.resolve(relativePath);
  require.cache[filename] = { id: filename, filename, loaded: true, exports };
}
replaceModule('../src/config/storage.ts', { DATA_ROOT, BIN_ROOT });
replaceModule('../src/config/database.ts', { connectDB: async () => pool });
process.env.JWT_SECRET = 'isolated-authorization-test-secret-not-for-production';
const { generateAccessToken } = require('../src/utils/token.ts');
const dataRouter = require('../src/routes/data.routes.ts').default;
const binRouter = require('../src/routes/bin.routes.ts').default;
let server;
let baseUrl;

function removeFixture(directory) {
  const resolved = path.resolve(directory);
  assert.ok(resolved === sandbox || resolved.startsWith(sandbox + path.sep));
  assert.ok(sandbox.startsWith(path.resolve(os.tmpdir()) + path.sep));
  assert.ok(path.basename(sandbox).startsWith('android-data-auth-'));
  fs.rmSync(resolved, { force: true, recursive: true });
}

before(async () => {
  const app = express();
  app.use(cookieParser());
  app.use(express.json());
  app.use('/api/data', dataRouter);
  app.use('/api/bin', binRouter);
  server = app.listen(0, '127.0.0.1');
  await once(server, 'listening');
  baseUrl = `http://127.0.0.1:${server.address().port}`;
});

beforeEach(() => {
  removeFixture(DATA_ROOT);
  removeFixture(BIN_ROOT);
  for (const user of users) {
    fs.mkdirSync(path.join(DATA_ROOT, user.username, 'notes'), { recursive: true });
    fs.mkdirSync(path.join(BIN_ROOT, user.username), { recursive: true });
    fs.writeFileSync(path.join(DATA_ROOT, user.username, 'notes', 'note.txt'), `${user.username} note`);
    fs.writeFileSync(path.join(BIN_ROOT, user.username, '1700000000000-deleted.txt'), `${user.username} deleted`);
  }
  fs.writeFileSync(path.join(DATA_ROOT, 'alice', 'own.txt'), 'alice private');
  fs.writeFileSync(path.join(DATA_ROOT, 'bob', 'secret.txt'), 'bob private');
  shares = [{ owner_id: 2, target_id: 3, file_path: 'secret.txt', permission: 'READ' }];
  queries = [];
  databaseUnavailable = false;
});

after(async () => {
  if (server) await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
  removeFixture(sandbox);
});

async function request(method, endpoint, body, user = 'alice', cookie) {
  const headers = {};
  if (cookie !== undefined) headers.Cookie = cookie;
  else if (user) {
    const account = findUser(user);
    headers.Cookie = `accessToken=${generateAccessToken({ id: account.id, account: account.username })}`;
  }
  if (body !== undefined && !(body instanceof FormData)) headers['Content-Type'] = 'application/json';
  const response = await fetch(baseUrl + endpoint, {
    method, headers, body: body instanceof FormData ? body : body === undefined ? undefined : JSON.stringify(body),
  });
  const bytes = Buffer.from(await response.arrayBuffer());
  return { status: response.status, bytes, text: bytes.toString(),
    json: response.headers.get('content-type')?.includes('application/json') ? JSON.parse(bytes.toString()) : undefined };
}

function snapshot() {
  const files = {};
  const walk = directory => {
    for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
      const absolute = path.join(directory, entry.name);
      files[path.relative(sandbox, absolute)] = entry.isDirectory() ? 'directory' : fs.readFileSync(absolute).toString('base64');
      if (entry.isDirectory()) walk(absolute);
    }
  };
  walk(sandbox);
  return { files, shares: structuredClone(shares) };
}

const ownerOnly = [
  ['POST', '/api/data/list', { username: 'bob', folderPath: '' }],
  ['POST', '/api/data/search', { username: 'bob', keyword: 'secret' }],
  ['POST', '/api/data/folder', { username: 'bob', targetPath: '', folderName: 'injected' }],
  ['POST', '/api/data/move-file', { username: 'bob', sourceFilePath: 'secret.txt', targetFolderPath: 'notes' }],
  ['POST', '/api/data/move-folder', { username: 'bob', sourceFolderPath: 'notes', targetFolderPath: '' }],
  ['DELETE', '/api/data/file', { username: 'bob', filePath: 'secret.txt' }],
  ['DELETE', '/api/data/folder', { username: 'bob', folderPath: 'notes' }],
  ['POST', '/api/data/rename-file', { username: 'bob', filePath: 'secret.txt', newFileName: 'renamed.txt' }],
  ['POST', '/api/data/rename-folder', { username: 'bob', folderPath: 'notes', newFolderName: 'renamed' }],
  ['POST', '/api/data/convert', { username: 'bob', filePath: 'secret.txt', targetFormat: 'pdf' }],
  ['POST', '/api/data/compress', { username: 'bob', targetPath: '', zipName: 'stolen.zip', items: ['secret.txt'] }],
  ['POST', '/api/data/extract', { username: 'bob', filePath: 'secret.zip', extractToPath: '' }],
  ['POST', '/api/data/share', { ownerUsername: 'bob', targetUsername: 'alice', filePath: 'secret.txt', permission: 'WRITE' }],
  ['DELETE', '/api/data/share', { ownerUsername: 'bob', targetUsername: 'carol', filePath: 'secret.txt' }],
  ['PUT', '/api/data/share', { ownerUsername: 'bob', targetUsername: 'carol', oldFilePath: 'secret.txt', newFilePath: 'notes/note.txt' }],
  ['GET', '/api/data/share/by-owner?ownerUsername=bob'],
  ['GET', '/api/data/share/to-me?targetUsername=bob'],
  ['POST', '/api/bin/list', { username: 'bob' }],
  ['POST', '/api/bin/restore', { username: 'bob', fileName: '1700000000000-deleted.txt' }],
  ['DELETE', '/api/bin/file', { username: 'bob', fileName: '1700000000000-deleted.txt' }],
];

const allEndpoints = [...ownerOnly,
  ['POST', '/api/data/upload'],
  ['PUT', '/api/data/file-content', { username: 'bob', filePath: 'secret.txt', content: 'changed' }],
  ['GET', '/api/data/download?username=bob&filePath=secret.txt'],
  ['POST', '/api/data/download', { username: 'bob', filePath: 'secret.txt' }],
  ['GET', '/api/data/file-info?owner=bob&path=secret.txt'],
];

test('authentication matrix includes every data and bin route', () => {
  const registered = [];
  for (const [prefix, router] of [['/api/data', dataRouter], ['/api/bin', binRouter]]) {
    for (const layer of router.stack) {
      if (!layer.route) continue;
      for (const method of Object.keys(layer.route.methods)) registered.push(`${method.toUpperCase()} ${prefix}${layer.route.path}`);
    }
  }
  assert.deepEqual(allEndpoints.map(([method, endpoint]) => `${method} ${endpoint.split('?')[0]}`).sort(), registered.sort());
});

for (const [method, endpoint, body] of allEndpoints) {
  test(`no token is rejected: ${method} ${endpoint}`, async () => {
    const initial = snapshot();
    const response = await request(method, endpoint, body, null);
    assert.equal(response.status, 401, response.text);
    assert.deepEqual(snapshot(), initial);
    assert.equal(queries.length, 0);
  });
}

for (const [method, endpoint, body] of ownerOnly) {
  test(`Alice cannot act as Bob: ${method} ${endpoint}`, async () => {
    const initial = snapshot();
    const response = await request(method, endpoint, body);
    assert.equal(response.status, 403, response.text);
    assert.deepEqual(snapshot(), initial);
    assert.equal(queries.length, 0, 'reject before SQL or filesystem side effects');
  });
}

for (const claim of [null, '', ['alice'], { username: 'alice' }, 1, '../bob']) {
  test(`malformed owner identity is rejected: ${JSON.stringify(claim)}`, async () => {
    const response = await request('POST', '/api/data/list', { username: claim, folderPath: '' });
    assert.equal(response.status, 403, response.text);
  });
}

test('missing client username and case aliases use only the token directory', async () => {
  for (const username of [undefined, 'ALICE', ' alice ']) {
    const response = await request('POST', '/api/data/list', { username, folderPath: '' });
    assert.equal(response.status, 200, response.text);
    assert.equal(response.json.data.username, 'alice');
    assert.deepEqual(response.json.data.files.map(file => file.name), ['own.txt']);
  }
});

test('invalid, expired, or tampered tokens do not authorize access', async () => {
  const expired = jwt.sign({ id: 1, account: 'alice' }, process.env.JWT_SECRET, { expiresIn: -1 });
  const forged = jwt.sign({ id: 2, account: 'bob' }, 'wrong-signing-secret');
  for (const token of ['invalid', expired, forged]) {
    const response = await request('POST', '/api/data/list', { username: 'bob', folderPath: '' }, null, `accessToken=${token}`);
    assert.equal(response.status, 403);
  }
});

test('a signed token without an account cannot fall back to client caller fields', async () => {
  const token = jwt.sign({ id: 1 }, process.env.JWT_SECRET);
  for (const [method, endpoint, body] of [
    ['GET', '/api/data/file-info?owner=bob&path=secret.txt&caller=bob'],
    ['PUT', '/api/data/file-content', { username: 'bob', filePath: 'secret.txt', content: 'changed', callerUsername: 'bob' }],
  ]) {
    const response = await request(method, endpoint, body, null, `accessToken=${token}`);
    assert.equal(response.status, 401, response.text);
  }
  assert.equal(queries.length, 0);
});

test('download, metadata, and content updates reject forged caller identity', async () => {
  const initial = snapshot();
  for (const [method, endpoint, body] of [
    ['GET', '/api/data/download?username=bob&filePath=secret.txt&callerUsername=bob'],
    ['POST', '/api/data/download', { username: 'bob', filePath: 'secret.txt', callerUsername: 'bob' }],
    ['GET', '/api/data/file-info?owner=bob&path=secret.txt&caller=bob'],
    ['PUT', '/api/data/file-content', { username: 'bob', filePath: 'secret.txt', content: 'changed', callerUsername: 'bob' }],
  ]) {
    const response = await request(method, endpoint, body);
    assert.equal(response.status, 403, response.text);
  }
  assert.deepEqual(snapshot(), initial);
});

test('owner share -> READ -> WRITE -> revoke enforces the permission lifecycle', async () => {
  const shareBody = { ownerUsername: 'bob', targetUsername: 'alice', filePath: 'notes/../secret.txt', permission: 'READ' };
  assert.equal((await request('POST', '/api/data/share', shareBody, 'bob')).status, 201);
  const download = await request('GET', '/api/data/download?username=bob&filePath=secret.txt');
  assert.equal(download.status, 200);
  assert.equal(download.text, 'bob private');
  const info = await request('GET', '/api/data/file-info?owner=bob&path=secret.txt');
  assert.equal(info.json.permission, 'READ');
  const writeBody = { username: 'bob', filePath: 'secret.txt', content: 'authorized edit', callerUsername: 'bob' };
  assert.equal((await request('PUT', '/api/data/file-content', writeBody)).status, 403);
  assert.equal(fs.readFileSync(path.join(DATA_ROOT, 'bob', 'secret.txt'), 'utf8'), 'bob private');
  assert.equal((await request('POST', '/api/data/share', { ...shareBody, permission: 'WRITE' }, 'bob')).status, 201);
  assert.equal((await request('PUT', '/api/data/file-content', writeBody)).status, 200);
  assert.equal(fs.readFileSync(path.join(DATA_ROOT, 'bob', 'secret.txt'), 'utf8'), 'authorized edit');
  // WRITE still cannot manage another user's shares or filesystem structure.
  assert.equal((await request('POST', '/api/data/share', shareBody)).status, 403);
  assert.equal((await request('DELETE', '/api/data/file', { username: 'bob', filePath: 'secret.txt' })).status, 403);
  assert.equal((await request('DELETE', '/api/data/share', shareBody, 'bob')).status, 200);
  assert.equal((await request('GET', '/api/data/download?username=bob&filePath=secret.txt')).status, 403);
});

test('sharing lists are bound to the token, and only the owner can update share paths', async () => {
  const mine = await request('GET', '/api/data/share/to-me', undefined, 'carol');
  assert.equal(mine.status, 200);
  assert.equal(mine.json.data.length, 1);
  const owned = await request('GET', '/api/data/share/by-owner', undefined, 'bob');
  assert.equal(owned.status, 200);
  assert.equal(owned.json.data[0].targetUsername, 'carol');
  const update = await request('PUT', '/api/data/share', {
    targetUsername: 'carol', oldFilePath: './secret.txt', newFilePath: 'notes/note.txt',
  }, 'bob');
  assert.equal(update.status, 200, update.text);
  assert.equal((await request('GET', '/api/data/download?username=bob&filePath=secret.txt', undefined, 'carol')).status, 403);
  assert.equal((await request('GET', '/api/data/download?username=bob&filePath=notes%2Fnote.txt', undefined, 'carol')).status, 200);
});

test('shared permission is checked against the canonical path actually opened', async () => {
  shares.push({ owner_id: 2, target_id: 1, file_path: 'notes/note.txt', permission: 'READ' });
  for (const filePath of ['notes/note.txt', './notes/note.txt', 'notes\\note.txt']) {
    const response = await request('GET', `/api/data/download?username=bob&filePath=${encodeURIComponent(filePath)}`);
    assert.equal(response.status, 200, response.text);
    assert.equal(response.text, 'bob note');
  }
  for (const filePath of ['notes/../secret.txt', '../alice/own.txt', 'notes', '.']) {
    const response = await request('GET', `/api/data/download?username=bob&filePath=${encodeURIComponent(filePath)}`);
    assert.equal(response.status, 403, response.text);
  }
  // Even a stale directory share must not grant recursive download access.
  shares.push({ owner_id: 2, target_id: 1, file_path: 'notes', permission: 'READ' });
  assert.equal((await request('GET', '/api/data/download?username=bob&filePath=notes')).status, 403);
});

test('unknown permission values and SQL failures fail closed', async t => {
  shares.push({ owner_id: 2, target_id: 1, file_path: 'secret.txt', permission: 'ADMIN' });
  assert.equal((await request('GET', '/api/data/download?username=bob&filePath=secret.txt')).status, 403);
  databaseUnavailable = true;
  t.mock.method(console, 'error', () => {});
  const response = await request('GET', '/api/data/download?username=bob&filePath=secret.txt');
  assert.equal(response.status, 500);
  assert.ok(!response.text.includes('PRIVATE_DATABASE_ERROR'));
});

function uploadForm(username, targetPath = '') {
  const form = new FormData();
  form.append('username', username);
  form.append('targetPath', targetPath);
  form.append('file', new Blob(['upload contents'], { type: 'text/plain' }), 'uploaded.txt');
  return form;
}

test('cross-user upload is blocked before directory creation or disk writes', async () => {
  const initial = snapshot();
  const response = await request('POST', '/api/data/upload', uploadForm('bob', 'new-directory'));
  assert.equal(response.status, 403, response.text);
  assert.deepEqual(snapshot(), initial);
});

test('owner upload succeeds, and duplicate late identity fields clean up the upload', async () => {
  const response = await request('POST', '/api/data/upload', uploadForm('ALICE'));
  assert.equal(response.status, 200, response.text);
  assert.equal(fs.readFileSync(path.join(DATA_ROOT, 'alice', 'uploaded.txt'), 'utf8'), 'upload contents');
  const initial = snapshot();
  const duplicate = uploadForm('alice');
  duplicate.append('username', 'bob');
  const rejected = await request('POST', '/api/data/upload', duplicate);
  assert.equal(rejected.status, 403, rejected.text);
  assert.deepEqual(snapshot(), initial);
});

test('owner operations still work and path traversal cannot reach another account', async () => {
  const response = await request('PUT', '/api/data/file-content', { username: 'alice', filePath: 'own.txt', content: 'my edit' });
  assert.equal(response.status, 200);
  assert.equal((await request('GET', '/api/data/download?username=alice&filePath=own.txt')).text, 'my edit');
  assert.equal((await request('POST', '/api/data/folder', { targetPath: '', folderName: 'new-folder' })).status, 201);
  assert.equal((await request('POST', '/api/data/rename-file', { filePath: 'own.txt', newFileName: 'renamed.txt' })).status, 200);
  assert.equal((await request('POST', '/api/data/move-file', { sourceFilePath: 'renamed.txt', targetFolderPath: 'new-folder' })).status, 200);
  assert.equal((await request('POST', '/api/data/compress', { targetPath: '', zipName: 'mine.zip', items: ['notes/note.txt'] })).status, 200);
  assert.equal((await request('POST', '/api/data/extract', { filePath: 'mine.zip', extractToPath: 'extracted' })).status, 200);
  assert.equal(fs.readFileSync(path.join(DATA_ROOT, 'alice', 'extracted', 'note.txt'), 'utf8'), 'alice note');
  for (const endpoint of ['/api/data/list', '/api/data/download']) {
    const denied = await request('POST', endpoint, { username: 'alice', folderPath: '../bob', filePath: '../bob/secret.txt' });
    assert.equal(denied.status, 403, denied.text);
  }
  const rejectedUpload = await request('POST', '/api/data/upload', uploadForm('alice', '../bob'));
  assert.equal(rejectedUpload.status, 400);
  assert.equal(fs.readFileSync(path.join(DATA_ROOT, 'bob', 'secret.txt'), 'utf8'), 'bob private');
});

test('owner bin list, restore, and permanent deletion still work', async () => {
  const listing = await request('POST', '/api/bin/list', {});
  assert.equal(listing.status, 200, listing.text);
  assert.equal(listing.json.data.username, 'alice');
  const restored = await request('POST', '/api/bin/restore', { fileName: '1700000000000-deleted.txt' });
  assert.equal(restored.status, 200, restored.text);
  assert.equal(fs.readFileSync(path.join(DATA_ROOT, 'alice', 'recover', 'deleted.txt'), 'utf8'), 'alice deleted');
  fs.writeFileSync(path.join(BIN_ROOT, 'alice', 'remove.txt'), 'remove');
  assert.equal((await request('DELETE', '/api/bin/file', { fileName: 'remove.txt' })).status, 200);
  assert.ok(!fs.existsSync(path.join(BIN_ROOT, 'alice', 'remove.txt')));
});

test('concurrent downloads of same-named folders never share temporary zip files', async t => {
  const fixedTime = Date.now();
  t.mock.method(Date, 'now', () => fixedTime);
  const accounts = ['alice', 'bob'];
  const responses = await Promise.all(accounts.map(account => request(
    'GET', `/api/data/download?username=${account}&filePath=notes`, undefined, account,
  )));
  responses.forEach((response, index) => {
    assert.equal(response.status, 200, response.text);
    const zip = new AdmZip(response.bytes);
    assert.equal(zip.readAsText('note.txt'), `${accounts[index]} note`);
  });
});
