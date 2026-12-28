// LG webOS remote. Run: node server.mjs   (env: TV_IP, TV_MAC, PORT)
import http from 'node:http';
import dgram from 'node:dgram';
import { isIP } from 'node:net';
import { readFileSync, writeFileSync } from 'node:fs';

const TV_IP = process.env.TV_IP ?? '192.168.1.215';
const TV_MAC = process.env.TV_MAC ?? '60:AB:14:08:FA:48';
const PORT = Number(process.env.PORT ?? 8090);
const TV_URLS = process.env.TV_URLS?.split(',') ?? [`wss://${TV_IP}:3001`, `ws://${TV_IP}:3000`];
const KEY_FILE = process.env.KEY_FILE ?? new URL('.tv-key', import.meta.url);

// The TV uses a self-signed certificate. This is process-wide, which is OK only
// while the TV is the sole thing this process connects to.
// ponytail: the certificate is not pinned, so someone intercepting LAN traffic could
// pose as the TV and take the pairing key. Pin it with the `ws` package if that matters.
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0';

const BUTTONS = new Set(['UP', 'DOWN', 'LEFT', 'RIGHT', 'ENTER', 'BACK', 'HOME', 'EXIT', 'MENU', 'INFO',
  'VOLUMEUP', 'VOLUMEDOWN', 'MUTE', 'CHANNELUP', 'CHANNELDOWN', 'PLAY', 'PAUSE', 'STOP', 'REWIND',
  'FASTFORWARD', ...'0123456789']);

const PERMISSIONS = ['LAUNCH', 'CONTROL_AUDIO', 'CONTROL_POWER', 'CONTROL_INPUT_TV', 'CONTROL_INPUT_JOYSTICK',
  'CONTROL_INPUT_MEDIA_PLAYBACK', 'CONTROL_MOUSE_AND_KEYBOARD', 'READ_INSTALLED_APPS', 'READ_INPUT_DEVICE_LIST'];

let session; // Promise<{tv, buttons}>, shared by concurrent requests
let lastSeen = 0;

function open(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    const timer = setTimeout(() => { reject(new Error('timeout')); ws.close(); }, 4000);
    ws.onopen = () => { clearTimeout(timer); resolve(ws); };
    ws.onerror = () => { clearTimeout(timer); reject(new Error('connection failed')); };
  });
}

function rpc(ws) {
  const pending = new Map();
  let id = 0;
  ws.onmessage = ({ data }) => {
    const msg = JSON.parse(data);
    const p = pending.get(msg.id);
    // Pairing sends an interim "response" (prompt shown) before "registered".
    if (!p || (p.type === 'register' && msg.type === 'response')) return;
    pending.delete(msg.id);
    clearTimeout(p.timer);
    lastSeen = Date.now();
    if (msg.type === 'error' || msg.payload?.returnValue === false) {
      p.reject(new Error(`TV: ${msg.error ?? msg.payload?.errorText ?? 'request failed'}`));
    } else p.resolve(msg.payload);
  };
  ws.onclose = () => {
    for (const p of pending.values()) { clearTimeout(p.timer); p.reject(new Error('TV closed the connection')); }
    pending.clear();
  };
  return (type, fields, ms = 5000) => new Promise((resolve, reject) => {
    const key = String(++id);
    const timer = setTimeout(() => {
      pending.delete(key);
      ws.close();
      reject(new Error(type === 'register' ? 'Pairing was not accepted on the TV' : 'TV did not answer'));
    }, ms);
    pending.set(key, { type, resolve, reject, timer });
    ws.send(JSON.stringify({ id: key, type, ...fields }));
  });
}

async function connect() {
  // The key only goes back to the exact URL that issued it, so wss never downgrades to ws.
  // Delete the key file to pair again, e.g. if a firmware update changes the port.
  let saved;
  try { saved = JSON.parse(readFileSync(KEY_FILE, 'utf8')); } catch { /* not paired yet */ }
  if (!TV_URLS.includes(saved?.url)) saved = undefined;
  let ws, url;
  for (url of saved ? [saved.url] : TV_URLS) {
    try { ws = await open(url); break; } catch { /* try the next port */ }
  }
  if (!ws) throw new Error(`Cannot reach the TV at ${TV_IP}. Is it on, with network control enabled?`);
  try {
    const call = rpc(ws);
    const key = saved?.key;
    const reg = await call('register', { payload: {
      pairingType: 'PROMPT', 'client-key': key,
      manifest: { manifestVersion: 1, permissions: PERMISSIONS },
    } }, 60000);
    if (reg['client-key'] && reg['client-key'] !== key) writeFileSync(KEY_FILE, JSON.stringify({ url, key: reg['client-key'] }), { mode: 0o600 });
    const tv = (uri, payload) => call('request', { uri: `ssap://${uri}`, payload });
    const { socketPath } = await tv('com.webos.service.networkinput/getPointerInputSocket');
    if (new URL(socketPath).hostname !== new URL(url).hostname) throw new Error('TV returned an unexpected address');
    const buttons = await open(socketPath);
    const drop = () => { session = undefined; ws.close(); buttons.close(); };
    ws.addEventListener('close', drop);
    buttons.addEventListener('close', drop);
    return { tv, buttons, drop };
  } catch (e) { ws.close(); throw e; }
}

function getSession() {
  if (!session) {
    const s = connect();
    session = s;
    s.catch(() => { if (session === s) session = undefined; });
  }
  return session;
}

function wake() {
  const mac = Buffer.from(TV_MAC.replace(/[:-]/g, ''), 'hex');
  const packet = Buffer.concat([Buffer.alloc(6, 0xff), ...Array(16).fill(mac)]);
  // ponytail: assumes a /24 network, make the broadcast address configurable if yours differs
  const broadcast = TV_IP.replace(/\d+$/, '255');
  return new Promise((resolve, reject) => {
    const s = dgram.createSocket('udp4');
    s.on('error', (e) => { s.close(); reject(e); });
    s.bind(() => {
      s.setBroadcast(true);
      s.send(packet, 9, broadcast, (e) => { s.close(); e ? reject(e) : resolve(); });
    });
  });
}

const actions = {
  async button(name) {
    if (!BUTTONS.has(name)) throw new Error('Unknown button');
    let s = await getSession();
    // Button presses are never acknowledged, so probe an idle link before trusting it.
    if (Date.now() - lastSeen > 10000) {
      try { await s.tv('audio/getVolume'); } catch { s.drop(); s = await getSession(); }
    }
    s.buttons.send(`type:button\nname:${name}\n\n`);
  },
  on: wake,
  async off() {
    const s = await getSession();
    await s.tv('system/turnOff');
    s.drop();
  },
  async list() {
    const { tv } = await getSession();
    const [apps, inputs] = await Promise.all([
      tv('com.webos.applicationManager/listLaunchPoints'), tv('tv/getExternalInputList')]);
    return {
      apps: apps.launchPoints.map(({ id, title }) => ({ id, title })),
      inputs: inputs.devices.map(({ id, label }) => ({ id, title: label })),
    };
  },
  async launch(id) { await (await getSession()).tv('system.launcher/launch', { id: String(id) }); },
  async input(id) { await (await getSession()).tv('tv/switchInput', { inputId: String(id) }); },
};

http.createServer(async (req, res) => {
  const reply = (code, body) => res.writeHead(code, { 'content-type': 'application/json' }).end(JSON.stringify(body));
  // DNS rebinding needs a domain name in Host, so only accept localhost or a plain IP.
  const host = (req.headers.host ?? '').replace(/:\d+$/, '').replace(/^\[|\]$/g, '');
  if (host !== 'localhost' && !isIP(host)) return reply(403, { error: 'Open the remote by IP address or localhost' });
  if (req.method === 'GET' && req.url === '/') {
    return res.writeHead(200, { 'content-type': 'text/html; charset=utf-8' })
      .end(readFileSync(new URL('index.html', import.meta.url)));
  }
  if (req.method !== 'POST' || req.url !== '/api') return reply(404, { error: 'Not found' });
  // Requiring JSON forces a CORS preflight, so other websites can't drive the TV.
  if (req.headers['content-type'] !== 'application/json') return reply(415, { error: 'JSON only' });
  try {
    let body = '';
    for await (const chunk of req) {
      body += chunk;
      if (body.length > 10000) return reply(413, { error: 'Too large' });
    }
    const { action, value } = JSON.parse(body);
    if (!Object.hasOwn(actions, action)) return reply(400, { error: 'Unknown action' });
    reply(200, (await actions[action](value)) ?? {});
  } catch (e) { reply(502, { error: e.message }); }
}).listen(PORT, () => console.log(`Remote on http://localhost:${PORT} (TV ${TV_IP})`));
