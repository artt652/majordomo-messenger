'use strict';
// One engine in its worker: "tts" (sanoTTS) or "stt" (TinyASR). The files come from the app.
const read = async name => {
  const r = await fetch('/files/' + name);
  if (!r.ok) throw new Error(name + ': HTTP ' + r.status);
  return r.arrayBuffer();
};
// relaxed SIMD where WebView has it; both give the same speech
async function pick(plain, relaxed) {
  const code = await read(relaxed);
  if (WebAssembly.validate(code)) return [code, 'relaxed SIMD'];
  const other = await read(plain);
  if (WebAssembly.validate(other)) return [other, 'SIMD'];
  throw new Error('SIMD');
}
const TTS_SECONDS = 30, TTS_RATE = 22050, TTS_IDS = 1024, RATE = 16000;

async function tts() {
  const [code, kind] = await pick('voice.wasm', 'voice-relaxed.wasm');
  importScripts('/files/snt_g2p.js');
  const [data, dict] = await Promise.all(['snt_g2p.data', 'ru_dict'].map(read));
  const g2p = await SaanoG2P({ locateFile: name => '/files/' + name, getPreloadedPackage: () => data, print() {}, printErr() {} });
  g2p.FS_createDataFile('/espeak', 'ru_dict', new Uint8Array(dict), true, true, true);
  const rc = g2p.cwrap('snt_g2p_set_voice', 'number', ['string', 'number'])('ru', 10);
  if (rc !== 0) throw new Error('voice ' + rc);
  const module = new WebAssembly.Module(code), imports = {};
  for (const i of WebAssembly.Module.imports(module)) (imports[i.module] ??= {})[i.name] = () => 0; // only a closing of files
  const x = new WebAssembly.Instance(module, imports).exports;
  if (x._initialize) x._initialize();
  const put = bytes => { const p = x.malloc(bytes.length); if (!p) throw new Error('memory'); new Uint8Array(x.memory.buffer).set(bytes, p); return p; };
  const front = put(widen(await read('front_f16.bin'), 568)), dec = put(widen(await read('dec_f16.bin'), 416));
  const out = x.malloc(TTS_RATE * TTS_SECONDS * 4);
  return {
    kind, memory: () => x.memory.buffer.byteLength + g2p.HEAPU8.length,
    run(text) {
      const size = g2p.lengthBytesUTF8(text) + 1, t = g2p._malloc(size), i = g2p._malloc(TTS_IDS * 4);
      g2p.stringToUTF8(text, t, size);
      const n = g2p._snt_g2p_text_to_ids(t, i, TTS_IDS);
      const ids = n > 0 ? new Uint8Array(g2p.HEAPU8.buffer, i, n * 4).slice() : null;
      g2p._free(t); g2p._free(i);
      if (!ids) throw new Error('phonemes ' + n);
      const p = put(ids), k = x.snt_voice_synthesize(front, dec, p, n, 1, out, TTS_RATE * TTS_SECONDS);
      x.free(p);
      if (k < 0) throw new Error('voice ' + k);
      return { samples: new Float32Array(x.memory.buffer, out, k).slice(), rate: TTS_RATE };
    }
  };
}
// half precision after a header -> float32, as the engine reads it
function widen(buffer, head) {
  const from = new DataView(buffer, head), n = (buffer.byteLength - head) / 2;
  const bytes = new Uint8Array(head + n * 4), to = new DataView(bytes.buffer, head);
  bytes.set(new Uint8Array(buffer, 0, head));
  for (let i = 0; i < n; i++) {
    const b = from.getUint16(i * 2, true), e = (b >> 10) & 31, f = b & 1023, s = b & 32768 ? -1 : 1;
    to.setFloat32(i * 4, e === 0 ? s * f * 2 ** -24 : e === 31 ? (f ? NaN : s * Infinity) : s * 2 ** (e - 25) * (1024 + f), true);
  }
  return bytes;
}

async function stt() {
  const [code, kind] = await pick('tinyasr.wasm', 'tinyasr-relaxed.wasm');
  const x = new WebAssembly.Instance(new WebAssembly.Module(code), { env: { now: () => performance.now() / 1000 } }).exports;
  const put = bytes => { const p = x.tinyasr_alloc(bytes.length); new Uint8Array(x.memory.buffer).set(bytes, p); return p; };
  const text = p => { const m = new Uint8Array(x.memory.buffer); let e = p; while (m[e]) e++; return new TextDecoder().decode(m.slice(p, e)); };
  const error = x.tinyasr_alloc(256), lang = put(new TextEncoder().encode('ru\0'));
  let model = new Uint8Array(await read('model.tzf'));
  const vad = new Uint8Array(await read('vad.onnx')), pm = put(model), size = model.length, pv = put(vad);
  model = null;
  const m = x.tinyasr_load(pm, size, pv, vad.length, error, 256);
  x.tinyasr_dealloc(pm, size); x.tinyasr_dealloc(pv, vad.length);
  if (!m) throw new Error(text(error));
  return {
    kind, memory: () => x.memory.buffer.byteLength,
    run(samples) {
      const f = x.tinyasr_file_new(m, lang, 0, error, 256), words = [];
      if (!f) throw new Error(text(error));
      const drain = () => { for (let p; (p = x.tinyasr_file_next(f));) words.push(...JSON.parse(text(p))); };
      for (let from = 0; from < samples.length; from += RATE * 5) {
        const piece = samples.subarray(from, from + RATE * 5), p = x.tinyasr_alloc(piece.length * 4);
        new Float32Array(x.memory.buffer, p, piece.length).set(piece);
        x.tinyasr_file_push(f, p, piece.length);
        x.tinyasr_dealloc(p, piece.length * 4);
        drain();
      }
      x.tinyasr_file_finish(f); drain(); x.tinyasr_file_free(f);
      return { text: words.map(w => (w.join ? '' : ' ') + w.text).join('').trim() };
    }
  };
}

let engine = null;
onmessage = async ({ data }) => {
  const start = performance.now();
  try {
    let result = {};
    if (data.load) engine = await (data.load === 'tts' ? tts() : stt());
    else result = engine.run(data.input);
    const time = performance.now() - start;
    postMessage({ id: data.id, time, at: Date.now(), kind: engine.kind, memory: engine.memory(), ...result }, result.samples ? [result.samples.buffer] : []);
  } catch (e) { postMessage({ id: data.id, error: String(e && e.message || e) }); }
};
