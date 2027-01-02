'use strict';
const T = JSON.parse(Speech.texts()), $ = id => document.getElementById(id);
const t = (key, ...values) => { let i = 0; return T[key].replace(/%s/g, () => values[i++]); };
const num = (x, digits = 1) => x.toLocaleString('ru', { maximumFractionDigits: digits });
const mb = x => num(x / 1048576, 0);
document.title = T.title;
for (const e of document.querySelectorAll('[data-t]')) e.textContent = T[e.dataset.t];
$('back').ariaLabel = T.back;
$('back').onclick = () => Speech.close();
$('text').value = T.example;
$('text').ariaLabel = T.say;
const report = {}; // parts of the report by section

// --- the device
const relaxed = WebAssembly.validate(new Uint8Array([0,97,115,109,1,0,0,0,1,5,1,96,0,1,123,3,2,1,0,10,15,1,13,0,65,1,253,15,65,2,253,15,253,128,2,11]));
{
  const d = JSON.parse(Speech.device());
  report.device = t('device', d.model, d.android, d.chip, d.abi, navigator.hardwareConcurrency, num(d.memory / 1073741824), d.webview,
    relaxed ? T.yes : T.no, self.crossOriginIsolated && typeof SharedArrayBuffer === 'function' ? T.yes : T.no, d.version);
  $('device').textContent = report.device;
}

// --- the files
let packs = [];
const ready = id => packs.some(p => p.id === id && p.ready);
function speechPacks() {
  packs = JSON.parse(Speech.packs());
  const any = packs.some(p => p.loading);
  $('packs').replaceChildren(...packs.map(p => {
    const box = document.createElement('div'), title = document.createElement('div'), row = document.createElement('div');
    box.className = 'pack'; row.className = 'row';
    title.textContent = T['pack_' + p.id] + ' · ' + t('mb', mb(p.size)) + (p.ready ? ' · ' + T.pack_ready : '');
    box.append(title);
    if (p.loading) { const bar = document.createElement('progress'); bar.max = p.size; bar.value = p.done; bar.ariaLabel = title.textContent; box.append(bar); }
    if (p.error) { const e = document.createElement('div'); e.className = 'out error'; e.textContent = p.error; box.append(e); }
    const b = document.createElement('button'); b.type = 'button';
    if (p.loading) { b.textContent = T.pack_stop; b.onclick = () => Speech.stop(); }
    else if (p.ready) { b.textContent = T.pack_remove; b.disabled = busy; b.onclick = () => { drop(p.id); Speech.remove(p.id); }; }
    else { b.textContent = T.pack_load; b.className = 'main'; b.disabled = any; b.onclick = () => Speech.load(p.id); }
    row.append(b); box.append(row);
    return box;
  }));
  buttons();
}
let busy = false, recorder = null, longStop = null;
function buttons() {
  const tts = ready('tts'), stt = ready('stt');
  $('speed').disabled = busy || !tts && !stt;
  $('say').disabled = busy || !tts;
  $('listen').disabled = busy && !recorder || !stt;
  $('long').disabled = busy && !longStop || !tts || !stt;
}
// one thing at a time: two at once would spoil the time of each other
async function work(out, job) {
  busy = true; speechPacks();
  $(out).classList.remove('error');
  try { await job(text => { $(out).textContent = text; }); } catch (e) { $(out).classList.add('error'); $(out).textContent = t('failed', e.message || e); }
  busy = false; speechPacks();
}

// --- the engines
const engines = {};
function call(id, message, transfer) {
  const e = engines[id];
  return new Promise((resolve, reject) => {
    e.waits.set(++e.last, { resolve, reject });
    e.worker.postMessage({ id: e.last, ...message }, transfer || []);
  });
}
async function engine(id) {
  if (engines[id]) return engines[id].info;
  const e = engines[id] = { worker: new Worker('engine.js'), waits: new Map(), last: 0 };
  e.worker.onmessage = ({ data }) => { const w = e.waits.get(data.id); e.waits.delete(data.id); if (!w) return; data.error ? w.reject(new Error(data.error)) : w.resolve(data); };
  e.worker.onerror = m => { m.preventDefault(); for (const w of e.waits.values()) w.reject(new Error(m.message || 'worker')); drop(id); };
  try { return e.info = await call(id, { load: id }); } catch (x) { drop(id); throw x; }
}
function drop(id) { if (engines[id]) { engines[id].worker.terminate(); delete engines[id]; } }

function resample(samples, from, to) {
  const n = Math.floor(samples.length * to / from), out = new Float32Array(n + to); // half a second of silence on both sides
  for (let i = 0; i < n; i++) { const p = i * from / to, k = Math.floor(p), a = samples[k], b = samples[k + 1] ?? a; out[to / 2 + i] = a + (b - a) * (p - k); }
  return out;
}
const words = s => s.toLowerCase().replace(/ё/g, 'е').replace(/[^\p{L}\p{N}\s]/gu, ' ').trim().replace(/\s+/g, ' ');
const speed = (seconds, ms) => t('times', num(seconds), num(ms / 1000, 2), num(seconds * 1000 / ms));
const phrases = T.phrases.split('|');

// --- speed
$('speed').onclick = () => work('speed-out', async show => {
  const lines = [], add = line => { lines.push(line); show(lines.join('\n')); }, spoken = [];
  if (ready('tts')) {
    drop('tts'); show(T.starting);
    const info = await engine('tts');
    add(t('started_tts', num(info.time / 1000, 2), mb(info.memory), info.kind));
    let seconds = 0, ms = 0;
    for (const phrase of phrases) {
      const r = await call('tts', { input: phrase }), s = r.samples.length / r.rate;
      spoken.push({ phrase, samples: resample(r.samples, r.rate, 16000) }); seconds += s; ms += r.time;
    }
    add(speed(seconds, ms));
  }
  if (ready('stt')) {
    drop('stt'); lines.length || show(T.starting);
    const info = await engine('stt');
    add(t('started_stt', num(info.time / 1000, 2), mb(info.memory), info.kind));
    if (!spoken.length) add(T.no_speech);
    let seconds = 0, ms = 0, same = 0; const wrong = [];
    for (const s of spoken) {
      const length = s.samples.length / 16000, r = await call('stt', { input: s.samples }, [s.samples.buffer]);
      seconds += length; ms += r.time;
      if (words(r.text) === words(s.phrase)) same++; else wrong.push(t('wrong', s.phrase, r.text));
    }
    if (spoken.length) add([speed(seconds, ms), t('same', same, spoken.length), ...wrong].join('\n'));
  }
  report.speed = lines.join('\n');
});

// --- own text
let audio = null;
$('say').onclick = () => {
  audio ??= new AudioContext(); audio.resume();
  work('say-out', async show => {
    show(T.starting);
    await engine('tts');
    const text = $('text').value.trim(), parts = text.match(/[^.!?…\n]+[.!?…]*/g) || [];
    let seconds = 0, ms = 0, first = 0, end = 0;
    for (const part of parts) {
      if (!/[\p{L}\p{N}]/u.test(part)) continue;
      const r = await call('tts', { input: part.trim() }), source = audio.createBufferSource(), buffer = audio.createBuffer(1, r.samples.length, r.rate);
      buffer.copyToChannel(r.samples, 0); source.buffer = buffer; source.connect(audio.destination);
      end = Math.max(end, audio.currentTime + .05); source.start(end); end += buffer.duration + .15;
      seconds += buffer.duration; ms += r.time; first ||= r.time;
      show(t('first', num(first / 1000, 2)) + '\n' + speed(seconds, ms));
    }
    if (!seconds) { show(T.empty); return; }
    report.say = $('say-out').textContent;
  });
};

// --- microphone
$('listen').onclick = async () => {
  if (recorder) { recorder.stop(); return; }
  work('listen-out', async show => {
    let stream;
    try { stream = await navigator.mediaDevices.getUserMedia({ audio: true }); } catch (_) { throw new Error(T.no_microphone); }
    const pieces = [];
    recorder = new MediaRecorder(stream);
    recorder.ondataavailable = e => pieces.push(e.data);
    const stopped = new Promise(done => { recorder.onstop = done; });
    recorder.start(); $('listen').textContent = T.listen_stop; buttons(); show(T.listening);
    const limit = setTimeout(() => recorder && recorder.state === 'recording' && recorder.stop(), 60000);
    try { await stopped; } finally { clearTimeout(limit); stream.getTracks().forEach(x => x.stop()); recorder = null; $('listen').textContent = T.listen_do; }
    buttons(); show(T.starting);
    const sound = await new OfflineAudioContext(1, 1, 16000).decodeAudioData(await new Blob(pieces).arrayBuffer());
    await engine('stt');
    const samples = sound.getChannelData(0).slice(), length = samples.length / 16000, r = await call('stt', { input: samples }, [samples.buffer]);
    show((r.text || T.nothing) + '\n\n' + speed(length, r.time));
    report.listen = speed(length, r.time); // the words stay out of the report
  });
};

// --- five minutes of work, also with the app minimized
const MINUTES = 5;
$('long').onclick = () => {
  if (longStop) { longStop(); return; }
  work('long-out', async show => {
    let stop = false, hiddenSince = 0; const hidden = [], runs = [];
    longStop = () => { stop = true; };
    $('long').textContent = T.long_stop; buttons(); show(T.starting); Speech.keepOn(true);
    const change = () => { if (document.hidden) hiddenSince = Date.now(); else if (hiddenSince) { hidden.push([hiddenSince, Date.now()]); hiddenSince = 0; } };
    document.addEventListener('visibilitychange', change);
    const strain = () => JSON.parse(Speech.strain());
    try {
      await engine('tts'); await engine('stt');
      const before = strain(), start = Date.now();
      for (let i = 0; !stop && Date.now() - start < MINUTES * 60000; i++) {
        const a = await call('tts', { input: phrases[i % phrases.length] }), x = resample(a.samples, a.rate, 16000);
        const spoken = a.samples.length / a.rate, heard = x.length / 16000, b = await call('stt', { input: x }, [x.buffer]);
        runs.push({ at: b.at, tts: spoken * 1000 / a.time, stt: heard * 1000 / b.time });
        const s = Math.round((Date.now() - start) / 1000);
        show(t('long_now', Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0'), runs.length, num(strain().temperature)));
      }
      change(); if (document.hidden && hiddenSince) { hidden.push([hiddenSince, Date.now()]); hiddenSince = 0; }
      const after = strain(), lines = [], mean = (list, key) => num(list.reduce((s, r) => s + r[key], 0) / list.length);
      for (let m = 0; m < MINUTES; m++) {
        const list = runs.filter(r => Math.floor((r.at - start) / 60000) === m);
        if (list.length) lines.push(t('long_minute', m + 1, list.length, mean(list, 'tts'), mean(list, 'stt')));
      }
      lines.push(t('long_heat', num(before.temperature), num(after.temperature), before.charge, after.charge, after.plugged ? T.yes : T.no));
      if (after.heat >= 0) lines.push(t('long_throttle', after.heat));
      for (const [a, b] of hidden) {
        const inside = [a, ...runs.map(r => r.at).filter(x => x > a && x < b), b]; let gap = 0;
        for (let k = 1; k < inside.length; k++) gap = Math.max(gap, inside[k] - inside[k - 1]);
        if (b - a > 3000) lines.push(t('long_hidden', num((b - a) / 1000, 0), inside.length - 2, num(gap / 1000)));
      }
      report.long = lines.join('\n'); show(report.long);
    } finally { document.removeEventListener('visibilitychange', change); Speech.keepOn(false); longStop = null; $('long').textContent = T.long_do; }
  });
};

$('copy').onclick = () => Speech.copy([T.title, ...Object.entries(report).map(([key, text]) => (key === 'device' ? '' : T[key] + '\n') + text)].join('\n\n'));
speechPacks();
