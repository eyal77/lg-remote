// Drives the real server against a fake TV. Run: node test.mjs
import assert from 'node:assert';
import http from 'node:http';
import { createHash } from 'node:crypto';
import { spawn } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const seen = [];
let socketHost = '127.0.0.1';
const fake = http.createServer();
fake.on('upgrade', (req, sock) => {
  const accept = createHash('sha1').update(req.headers['sec-websocket-key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
  sock.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`);
  sock.on('error', () => {});
  const send = (o) => {
    const b = Buffer.from(JSON.stringify(o));
    sock.write(Buffer.concat([b.length < 126 ? Buffer.from([0x81, b.length]) : Buffer.from([0x81, 126, b.length >> 8, b.length & 255]), b]));
  };
  let buf = Buffer.alloc(0);
  sock.on('data', (d) => {
    buf = Buffer.concat([buf, d]);
    while (buf.length >= 6) {
      let len = buf[1] & 127, at = 2;
      if (len === 126) { len = buf.readUInt16BE(2); at = 4; }
      if (buf.length < at + 4 + len) return;
      const mask = buf.subarray(at, at + 4);
      const text = Buffer.from(buf.subarray(at + 4, at + 4 + len).map((x, i) => x ^ mask[i % 4])).toString();
      const op = buf[0] & 15;
      buf = buf.subarray(at + 4 + len);
      if (op === 8) return sock.end(Buffer.from([0x88, 0]));
      if (req.url === '/buttons') { seen.push(text); continue; }
      const m = JSON.parse(text);
      seen.push(m);
      if (m.type === 'register') {
        send({ id: m.id, type: 'response', payload: { pairingType: 'PROMPT' } });
        send({ id: m.id, type: 'registered', payload: { 'client-key': 'KEY1' } });
        continue;
      }
      const payload = { returnValue: true };
      if (m.uri.endsWith('getPointerInputSocket')) payload.socketPath = `ws://${socketHost}:${fake.address().port}/buttons`;
      if (m.uri.endsWith('listLaunchPoints')) payload.launchPoints = [{ id: 'netflix', title: 'Netflix', extra: 1 }];
      if (m.uri.endsWith('getExternalInputList')) payload.devices = [{ id: 'HDMI_1', label: 'HDMI 1' }];
      send({ id: m.id, type: 'response', payload });
    }
  });
});
await new Promise((r) => fake.listen(0, '127.0.0.1', r));

const dir = mkdtempSync(join(tmpdir(), 'lg-'));
const port = 18090;
const child = spawn(process.execPath, ['server.mjs'], {
  cwd: import.meta.dirname, stdio: ['ignore', 'pipe', 'inherit'],
  env: { ...process.env, PORT: port, KEY_FILE: join(dir, 'key'), TV_URLS: `ws://127.0.0.1:1,ws://127.0.0.1:${fake.address().port}/` },
});
const api = async (action, value, type = 'application/json') => {
  const r = await fetch(`http://127.0.0.1:${port}/api`, { method: 'POST', headers: { 'content-type': type }, body: JSON.stringify({ action, value }) });
  return [r.status, await r.json()];
};
const until = async (f) => { for (let i = 0; i < 100 && !f(); i++) await new Promise((r) => setTimeout(r, 20)); assert(f(), 'timed out'); };
const registers = () => seen.filter((m) => m.type === 'register');

try {
  await new Promise((r, j) => { child.stdout.once('data', r); child.once('exit', () => j(new Error('server died'))); });
  assert.equal((await fetch(`http://127.0.0.1:${port}/`)).status, 200);

  // Falls back to the second URL, pairs once for concurrent presses, saves the key.
  const both = await Promise.all([api('button', 'UP'), api('button', 'ENTER')]);
  assert.deepEqual(both, [[200, {}], [200, {}]]);
  await until(() => seen.includes('type:button\nname:UP\n\n') && seen.includes('type:button\nname:ENTER\n\n'));
  assert.equal(registers().length, 1);
  assert.deepEqual(JSON.parse(readFileSync(join(dir, 'key'), 'utf8')), { url: `ws://127.0.0.1:${fake.address().port}/`, key: 'KEY1' });

  assert.deepEqual((await api('list'))[1], { apps: [{ id: 'netflix', title: 'Netflix' }], inputs: [{ id: 'HDMI_1', title: 'HDMI 1' }] });
  await api('launch', 'netflix');
  await api('input', 'HDMI_1');
  assert(seen.some((m) => m.uri === 'ssap://system.launcher/launch' && m.payload.id === 'netflix'));
  assert(seen.some((m) => m.uri === 'ssap://tv/switchInput' && m.payload.inputId === 'HDMI_1'));

  // Rejects bad input.
  assert.equal((await api('button', 'UP\n\ntype:click'))[0], 502);
  assert.equal((await api('constructor'))[0], 400);
  assert.equal((await api('button', 'UP', 'text/plain'))[0], 415);

  // Rejects domain names in Host (DNS rebinding), accepts localhost and IPs.
  const statusFor = (host) => new Promise((r, j) => http.get({ host: '127.0.0.1', port, headers: { host } }, (res) => { res.resume(); r(res.statusCode); }).on('error', j));
  assert.deepEqual(await Promise.all(['evil.example:18090', 'localhost:18090', '192.168.1.183:8090', '[::1]:8090'].map(statusFor)), [403, 200, 200, 200]);

  // Reconnects after power off, reusing the key.
  assert.equal((await api('off'))[0], 200);
  assert.equal((await api('button', 'HOME'))[0], 200);
  assert.equal(registers().length, 2);
  assert.equal(registers()[1].payload['client-key'], 'KEY1');

  // Refuses a button socket on another host.
  await api('off');
  socketHost = 'localhost';
  assert.match((await api('button', 'HOME'))[1].error, /unexpected address/);
  console.log('ok');
} finally {
  child.kill();
  fake.close(); fake.closeAllConnections();
  rmSync(dir, { recursive: true, force: true });
}
