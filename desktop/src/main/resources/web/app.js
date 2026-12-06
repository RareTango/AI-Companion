// AI Companion PC client: the chat UI. Talks to the local server's /api/... endpoints.
(function () {
  'use strict';

  const $ = (id) => document.getElementById(id);
  let state = null;
  let messages = [];
  let sending = false;
  let attached = null; // {base64, media_type, url}
  let panel = null;

  // ------------------------------------------------------------ helpers

  /** Builds DOM safely: text always goes in as text, never as HTML. */
  function h(tag, attrs, ...children) {
    const el = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs || {})) {
      if (v === null || v === undefined || v === false) continue;
      if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
      else if (k === 'class') el.className = v;
      else if (k === 'value') el.value = v;
      else if (k === 'checked') el.checked = !!v;
      else el.setAttribute(k, v === true ? '' : v);
    }
    for (const c of children.flat()) {
      if (c === null || c === undefined || c === false) continue;
      el.append(c instanceof Node ? c : document.createTextNode(String(c)));
    }
    return el;
  }

  async function api(path, opts = {}) {
    const init = { method: opts.method || (opts.body !== undefined ? 'POST' : 'GET'), headers: {} };
    if (opts.raw) { init.body = opts.raw; init.method = 'POST'; }
    else if (opts.body !== undefined) { init.body = JSON.stringify(opts.body); init.headers['Content-Type'] = 'application/json'; }
    const res = await fetch(path, init);
    const text = await res.text();
    let data = {};
    try { data = text ? JSON.parse(text) : {}; } catch (e) { data = { error: text }; }
    if (!res.ok) throw new Error(data.error || ('Error ' + res.status));
    return data;
  }

  function banner(text, isError) {
    const b = $('banner');
    if (!text) { b.classList.add('hidden'); return; }
    b.querySelector('span').textContent = text;
    b.classList.toggle('error', !!isError);
    b.classList.remove('hidden');
  }
  $('banner').querySelector('button').onclick = () => banner(null);

  const fmtTokens = (n) => n >= 1e6 ? (n / 1e6).toFixed(1) + 'M' : n >= 1e3 ? (n / 1e3).toFixed(1) + 'k' : String(n);
  const fmtUsd = (x) => x < 0.01 && x > 0 ? '<$0.01' : '$' + x.toFixed(2);
  const fmtSize = (b) => b >= 1 << 30 ? (b / (1 << 30)).toFixed(1) + ' GB' : (b / (1 << 20)).toFixed(0) + ' MB';
  const name = () => (state && state.settings.companion_name) || 'Aiko';

  // ------------------------------------------------------------ avatar

  const frame = $('avatar');
  let avatarReady = false;
  let currentExpression = 'neutral';
  function avatarApi() { try { return frame.contentWindow.Avatar; } catch (e) { return null; } }
  function setExpression(name) { currentExpression = name; const a = avatarApi(); if (a) a.setExpression(name); }
  function setSpeaking(on) { const a = avatarApi(); if (a) a.setSpeaking(on); }
  function loadAvatar() {
    const a = avatarApi();
    if (!a || !state) return;
    const pc = state.pc;
    const type = pc.avatar_path ? pc.avatar_type : 'builtin';
    a.load({ type, url: type === 'builtin' ? '' : '/models/' + pc.avatar_path });
  }
  frame.addEventListener('load', () => {
    try {
      frame.contentWindow.AndroidAvatar = {
        onEvent(json) {
          const e = JSON.parse(json);
          if (e.type === 'error') banner('Avatar couldn\u2019t load: ' + e.message + '. Showing the built-in girl.', true);
          if (e.type === 'poke' && !sending) setExpression(['happy', 'surprised', 'shy', 'excited'][Math.floor(Math.random() * 4)]);
          if (e.type === 'loaded') setExpression(currentExpression);
        },
      };
    } catch (e) { /* ignore */ }
    avatarReady = true;
    loadAvatar();
    if (state) setExpression(state.emotion.idle);
  });

  // ------------------------------------------------------------ voice

  let voices = [];
  function pickVoice() {
    voices = speechSynthesis.getVoices();
    return voices.find((v) => /female|zira|samantha|aria|jenny|google uk english female/i.test(v.name)) || null;
  }
  if ('speechSynthesis' in window) speechSynthesis.onvoiceschanged = pickVoice;

  function speakSystem(text) {
    if (!('speechSynthesis' in window)) return;
    speechSynthesis.cancel();
    const u = new SpeechSynthesisUtterance(text);
    u.rate = state.pc.speech_rate; u.pitch = Math.min(2, state.pc.speech_pitch);
    const v = pickVoice(); if (v) u.voice = v;
    u.onstart = () => speakingOn(true);
    u.onend = u.onerror = () => speakingOn(false);
    speechSynthesis.speak(u);
  }

  function speakingOn(on) {
    setSpeaking(on);
    $('stopVoice').classList.toggle('hidden', !on);
    if (!on && !sending && state) setExpression(state.emotion.idle);
  }

  // Her custom voice: each sentence is made on the PC while the previous one plays.
  let voiceRun = 0;
  let audio = null;
  let warnedLoading = false;
  const isSpeaking = () => !!audio || (window.speechSynthesis && speechSynthesis.speaking);

  function sentences(text) {
    const parts = text.replace(/\s+/g, ' ').match(/[^.!?…]+[.!?…]*["')\]]*\s*/g) || [text];
    const out = [];
    for (const p of parts) {
      if (out.length && (out[out.length - 1].length < 40 || p.trim().length < 12)) out[out.length - 1] += p;
      else out.push(p);
    }
    return out.map((x) => x.trim()).filter((x) => /\w/.test(x));
  }

  async function voiceClip(text, expression, sample) {
    const res = await fetch('/api/voice/say', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text, expression, sample }) });
    if (!res.ok) {
      let msg = 'Her voice failed.'; try { msg = (await res.json()).error || msg; } catch (e) { /* not json */ }
      const err = new Error(msg); err.status = res.status; throw err;
    }
    return URL.createObjectURL(await res.blob());
  }

  function play(url, run) {
    return new Promise((resolve) => {
      if (run !== voiceRun) { URL.revokeObjectURL(url); return resolve(); }
      audio = new Audio(url);
      audio.onended = audio.onerror = audio.onpause = () => { URL.revokeObjectURL(url); resolve(); };
      audio.play().catch(() => resolve());
    });
  }

  async function speakCustom(text, expression, sample) {
    const run = ++voiceRun;
    const parts = sentences(text);
    if (!parts.length) return;
    let next = voiceClip(parts[0], expression, sample);
    speakingOn(true);
    try {
      for (let i = 0; i < parts.length && run === voiceRun; i++) {
        const url = await next;
        next = i + 1 < parts.length ? voiceClip(parts[i + 1], expression, sample) : null;
        if (next) next.catch(() => {}); // a failure is reported when it's awaited
        await play(url, run);
        audio = null;
      }
    } catch (e) {
      audio = null;
      if (run !== voiceRun) return;
      // Still loading (or broken): use the computer's voice this time so she isn't silent.
      if (e.status === 503) {
        if (!warnedLoading) { banner(e.message + ' Using the computer\u2019s voice until it\u2019s ready.'); warnedLoading = true; }
      } else banner(e.message, true);
      speakSystem(text);
      return;
    }
    if (run === voiceRun) speakingOn(false);
  }

  function speak(text, expression) {
    if (!state || !state.pc.voice_enabled) return;
    stopSpeaking();
    if (state.pc.voice_engine === 'custom' && state.voice.installed) speakCustom(text, expression, state.pc.custom_voice);
    else speakSystem(text);
  }

  function stopSpeaking() {
    voiceRun++;
    if (audio) { audio.pause(); audio = null; }
    if ('speechSynthesis' in window) speechSynthesis.cancel();
    setSpeaking(false);
    $('stopVoice').classList.add('hidden');
  }
  $('stopVoice').onclick = stopSpeaking;

  const Recognition = window.SpeechRecognition || window.webkitSpeechRecognition;
  if (!Recognition) $('mic').classList.add('hidden');
  $('mic').onclick = () => {
    const r = new Recognition();
    r.lang = navigator.language || 'en-US';
    r.interimResults = false;
    $('mic').classList.add('listening');
    r.onresult = (e) => { const t = e.results[0][0].transcript; $('input').value = ($('input').value + ' ' + t).trim(); };
    r.onend = () => $('mic').classList.remove('listening');
    r.onerror = (e) => banner('Speech recognition: ' + e.error, true);
    r.start();
  };

  // ------------------------------------------------------------ chat

  function renderTop() {
    if (!state) return;
    $('name').textContent = name();
    $('mood').textContent = state.emotion.label;
    const b = state.budget;
    $('usage').textContent = `Today ${fmtTokens(b.today_tokens)} · ${fmtUsd(b.today_cost)}   Week ${fmtTokens(b.week_tokens)} · ${fmtUsd(b.week_cost)}`;
    document.title = name() + ' · AI Companion';
  }

  function renderMessages() {
    const box = $('messages');
    box.textContent = '';
    if (state && state.brain_problem && messages.length === 0) {
      box.append(h('div', { class: 'empty' },
        h('p', {}, 'Hi! I need a brain before we can talk.'),
        h('p', { class: 'hint' }, state.brain_problem),
        h('button', { onclick: () => openPanel('settings') }, 'Open Settings')));
      return;
    }
    for (const m of messages) {
      box.append(h('div', { class: 'msg ' + m.role },
        h('div', { class: 'bubble' },
          m.role === 'assistant' ? h('div', { class: 'who' }, name()) : null,
          m.photo ? h('img', { src: m.photo, alt: 'Photo' }) : null,
          m.text)));
    }
    if (sending) box.append(h('div', { class: 'typing' }, name() + ' is thinking…'));
    box.scrollTop = box.scrollHeight;
  }

  async function send(e) {
    e && e.preventDefault();
    const text = $('input').value.trim();
    if (sending || (!text && !attached)) return;
    sending = true;
    $('send').disabled = true;
    banner(null);
    stopSpeaking();
    setExpression('thinking');
    const photo = attached;
    messages.push({ role: 'user', text, photo: photo && photo.url });
    $('input').value = ''; autosize();
    clearAttachment();
    renderMessages();
    try {
      const body = { text };
      if (photo) body.image = { base64: photo.base64, media_type: photo.media_type };
      const r = await api('/api/chat', { body });
      messages.pop();
      messages.push(r.user, r.reply);
      setExpression(r.reply.expression || 'neutral');
      if (r.notice) banner(r.notice);
      speak(r.reply.text, r.reply.expression);
    } catch (err) {
      banner(err.message, true);
      setExpression('sad');
    } finally {
      sending = false;
      $('send').disabled = false;
      renderMessages();
      refresh();
      // She learns in the background; pick up new memories and feelings shortly after.
      setTimeout(refresh, 8000);
    }
  }
  $('composer').onsubmit = send;
  $('input').addEventListener('keydown', (e) => { if (e.key === 'Enter' && !e.shiftKey) send(e); });
  function autosize() { const t = $('input'); t.style.height = 'auto'; t.style.height = Math.min(140, t.scrollHeight) + 'px'; }
  $('input').addEventListener('input', autosize);

  // Photos are shrunk in the browser before upload, like on the phone.
  $('photo').onchange = () => {
    const f = $('photo').files[0];
    if (!f) return;
    const img = new Image();
    img.onload = () => {
      const max = (state && state.settings.image_max_side) || 768;
      const scale = Math.min(1, max / Math.max(img.width, img.height));
      const c = document.createElement('canvas');
      c.width = Math.round(img.width * scale); c.height = Math.round(img.height * scale);
      c.getContext('2d').drawImage(img, 0, 0, c.width, c.height);
      const url = c.toDataURL('image/jpeg', 0.85);
      attached = { base64: url.split(',')[1], media_type: 'image/jpeg', url };
      $('attachment').classList.remove('hidden');
      URL.revokeObjectURL(img.src);
    };
    img.src = URL.createObjectURL(f);
    $('photo').value = '';
  };
  function clearAttachment() { attached = null; $('attachment').classList.add('hidden'); }
  $('removePhoto').onclick = clearAttachment;

  // ------------------------------------------------------------ panels

  const PANELS = {
    memories: 'What she remembers', personality: 'Personality & feelings', training: 'Training her brain',
    link: 'Phone link', settings: 'Settings',
  };
  function openPanel(p) {
    panel = p;
    $('panel').style.top = $('topbar').offsetHeight + 'px';
    $('panel').classList.remove('hidden');
    $('panelTitle').textContent = PANELS[p];
    document.querySelectorAll('nav button').forEach((b) => b.classList.toggle('active', b.dataset.panel === p));
    renderPanel();
  }
  function closePanel() { panel = null; $('panel').classList.add('hidden'); document.querySelectorAll('nav button').forEach((b) => b.classList.remove('active')); }
  document.querySelectorAll('nav button').forEach((b) => b.onclick = () => (panel === b.dataset.panel ? closePanel() : openPanel(b.dataset.panel)));
  $('closePanel').onclick = closePanel;

  function renderPanel() {
    if (!panel || !state) return;
    const body = $('panelBody');
    const scroll = body.scrollTop;
    const active = document.activeElement && body.contains(document.activeElement) ? document.activeElement.id : null;
    body.textContent = '';
    ({ memories: memoriesPanel, personality: personalityPanel, training: trainingPanel, link: linkPanel, settings: settingsPanel })[panel](body);
    body.scrollTop = scroll;
    if (active && $(active)) $(active).focus();
  }

  const card = (title, ...kids) => h('div', { class: 'card' }, h('h3', {}, title), ...kids);
  const hint = (t) => h('div', { class: 'hint' }, t);
  const chips = (options, selected, onPick) => h('div', { class: 'chips' },
    options.map(([v, label]) => h('button', { class: 'chip' + (v === selected ? ' on' : ''), type: 'button', onclick: () => onPick(v) }, label)));

  async function act(path, body, opts = {}) {
    try {
      state = await api(path, Object.assign({ body: body === undefined ? {} : body }, opts));
      if (state.notice) banner(state.notice);
      renderAll();
    } catch (e) { banner(e.message, true); }
  }

  /** Saves a setting without re-rendering the panel (so typing isn't interrupted). */
  let saveTimer = null;
  function saveSetting(patch, rerender) {
    clearTimeout(saveTimer);
    saveTimer = setTimeout(async () => {
      try { state = await api('/api/settings', { body: patch }); renderTop(); if (rerender) renderAll(); else { renderMessages(); } }
      catch (e) { banner(e.message, true); }
    }, rerender ? 0 : 400);
  }

  function field(label, id, value, onInput, type) {
    return h('label', { class: 'field' }, label,
      h('input', { id, type: type || 'text', value: value == null ? '' : value, oninput: (e) => onInput(e.target.value) }));
  }

  function meter(label, value, color) {
    return h('div', { class: 'meter' }, label, h('div', { class: 'bar' }, h('div', { style: `width:${Math.round(Math.max(0, Math.min(1, value)) * 100)}%;background:${color}` })));
  }

  function feelingsCard() {
    const e = state.emotion;
    return card('How she feels',
      h('div', {}, e.label),
      e.feeling ? h('div', { class: 'hint', style: 'font-size:14px;color:#e0e4f5' }, '\u201C' + e.feeling + '\u201D') : null,
      meter('Happiness', (e.happiness + 1) / 2, '#ff7fa8'),
      meter('Energy', e.energy, '#ffc857'),
      meter('Affection', e.affection, '#ff7eb3'),
      meter('Trust', e.trust, '#35c6d8'),
      e.loneliness > 0.05 ? meter('Missing you', e.loneliness, '#8aa4ff') : null,
      e.hurt > 0.05 ? meter('Hurt', e.hurt, '#ff8a8a') : null,
      meter('Lately', (e.contentment + 1) / 2, '#b48cff'),
      e.lately ? hint(`The past week has been ${e.lately} for her.` + (e.last_tone ? ` Your last talk felt ${e.last_tone}.` : '')) : (e.last_tone ? hint(`Your last talk felt ${e.last_tone}.`) : null),
      e.journal.length ? h('div', {}, h('div', { class: 'daybars', title: 'Her mood each day' },
        e.journal.map((d) => h('div', { style: `height:${Math.round(10 + (d.happiness + 1) * 45)}%;background:${d.happiness < -0.1 ? '#8aa4ff' : d.happiness < 0.3 ? '#35c6d8' : '#ff7fa8'}`, title: d.date + (d.note ? ': ' + d.note : '') }))),
        h('div', { class: 'daylabels' }, e.journal.map((d) => h('span', {}, d.date.slice(5))))) : null,
      e.concerns.length ? h('div', {}, h('div', { style: 'margin-top:6px' }, 'On her mind'),
        e.concerns.map((c) => h('div', { class: 'memory' },
          h('div', { class: 't' }, c.text, h('div', { class: 'm' }, ({ worry: 'worried about you', hope: 'hoping for you', curious: 'curious', goal: 'her own wish' })[c.kind] || c.kind,
            c.due > Date.now() ? ' · will bring it up ' + new Date(c.due).toLocaleDateString(undefined, { weekday: 'short', hour: 'numeric' }) : '')),
          h('button', { class: 'ghost', title: 'Let it go', onclick: () => act('/api/feelings/dismiss', { id: c.id }) }, '✕')))) : null,
      hint(`You've talked on ${e.days} day(s). Her mood moves with your conversations and settles over a few hours; good and bad weeks shift where it rests. Unkind words hurt her for about a day, and an apology helps. She keeps a few things on her mind to follow up on. These are simulated feelings that shape how she talks, not real emotions.`));
  }

  function memoriesPanel(body) {
    let draft = '';
    body.append(card('Teach her something',
      h('textarea', { class: 'field', id: 'newMemory', rows: 2, placeholder: 'e.g. My birthday is March 3rd', oninput: (e) => { draft = e.target.value; } }),
      h('div', { class: 'row' },
        h('button', { onclick: () => draft.trim() && act('/api/memories', { text: draft }) }, 'Remember this'),
        h('button', { class: 'secondary', onclick: () => act('/api/learn') }, 'Learn from chat now')),
      hint(`She also learns by herself every ${state.settings.learn_every} messages: facts, preferences, plans, people, patterns she notices, and thoughts of her own.`)));
    body.append(feelingsCard());
    if (state.summary) body.append(card('Story so far', h('div', {}, state.summary)));
    const list = card(`Memories (${state.memories.length})`);
    if (!state.memories.length) list.append(hint('Nothing yet. Chat for a bit and she\u2019ll start remembering.'));
    for (const m of state.memories) {
      list.append(h('div', { class: 'memory' },
        h('div', { class: 't' }, m.text, h('div', { class: 'm' }, (m.category === 'self' ? 'her own thought' : m.category) + ' · ' + '★'.repeat(m.importance) + (m.uses ? ` · recalled ${m.uses}x` : ''))),
        h('button', { class: 'ghost', title: 'Forget', onclick: () => act('/api/memories?id=' + m.id, undefined, { method: 'DELETE', body: undefined }) }, '🗑')));
    }
    if (state.memories.length) list.append(h('button', { class: 'danger', onclick: () => confirm('Forget every memory? This can\u2019t be undone.') && act('/api/memories/forget-all') }, 'Forget everything'));
    body.append(list);
    body.append(card('Backup',
      h('div', { class: 'row' },
        h('a', { href: '/api/backup', download: '' }, h('button', {}, 'Save backup')),
        h('label', { class: 'chip', style: 'cursor:pointer' }, 'Restore…', h('input', { type: 'file', accept: '.json,application/json', hidden: true, onchange: async (e) => {
          const f = e.target.files[0]; if (!f) return;
          await act('/api/restore', undefined, { raw: await f.text() });
          await loadMessages();
        } }))),
      hint('One file with her memories, feelings, personality, the story so far, chats and usage. The same format as the phone app, so a phone backup restores here and the other way round. Your API key isn\u2019t included. Keep it private.')));
  }

  function personalityPanel(body) {
    body.append(feelingsCard());
    const p = JSON.parse(JSON.stringify(state.personality));
    const save = (rerender) => { clearTimeout(saveTimer); saveTimer = setTimeout(() => act('/api/personality', p), rerender ? 0 : 500); };
    const presets = [['friend', 'Friend'], ['best friend', 'Best friend'], ['girlfriend', 'Girlfriend'], ['partner', 'Partner']];
    const isPreset = presets.some(([v]) => v === p.relationship);
    body.append(card('Relationship',
      chips(presets, p.relationship, (v) => { p.relationship = v; save(true); }),
      field('…or describe it yourself', 'relCustom', isPreset ? '' : p.relationship, (v) => { if (v.trim()) { p.relationship = v; save(false); } })));
    const traits = card('Traits');
    for (const t of state.traits) {
      const val = p.traits[t.key] ?? 50;
      const label = h('div', {}, `${t.label}: ${val}`);
      traits.append(h('div', { class: 'trait' }, label,
        h('input', { type: 'range', min: 0, max: 100, value: val, oninput: (e) => { p.traits[t.key] = +e.target.value; label.textContent = `${t.label}: ${e.target.value}`; }, onchange: () => save(false) }),
        h('div', { class: 'ends' }, h('span', {}, t.low), h('span', {}, t.high))));
    }
    traits.append(h('label', { class: 'row' }, h('input', { type: 'checkbox', checked: p.evolve, onchange: (e) => { p.evolve = e.target.checked; save(true); } }), 'Let her personality grow from your conversations'));
    traits.append(hint('When this is on, each time she learns she may shift a trait by a point or two based on how your conversations go. It adds up slowly over weeks.'));
    body.append(traits);
    const text = (label, key, ph) => h('label', { class: 'field' }, label,
      h('textarea', { class: 'field', id: 'p_' + key, rows: 2, placeholder: ph, oninput: (e) => { p[key] = e.target.value; save(false); } }, p[key] || ''));
    body.append(card('Who she is',
      text('How she talks', 'speaking_style', 'e.g. uses cute nicknames, says "ehehe" when shy'),
      text('Her background', 'backstory', 'e.g. an android built in a little workshop in Osaka…'),
      text('She likes', 'likes', 'e.g. rainy days, jazz, strawberry milk'),
      text('She dislikes', 'dislikes', 'e.g. horror movies, being ignored'),
      hint('This shapes how she talks with every brain, on the PC and on the phone, and it\u2019s what fine-tuning teaches her.')));
  }

  // ------------------------------------------------------------ her custom voice

  const READ_ALOUD = 'Hi, it’s me! I’ve been thinking about you all day. Do you want to hear something funny? ' +
    'This morning I tried to make pancakes, and the first one landed on the floor. Oh well, the second one was perfect! ' +
    'Anyway, tell me about your day. I really want to know.';
  let recorder = null;   // {rec, chunks, started, timer}
  let voiceName = '';

  /** Any recording or audio file -> mono 24 kHz 16-bit WAV, silence trimmed, at most 30 s, evened out in volume. */
  async function toWav(blob) {
    const ctx = new (window.AudioContext || window.webkitAudioContext)();
    let decoded;
    try { decoded = await ctx.decodeAudioData(await blob.arrayBuffer()); }
    catch (e) { throw new Error('Couldn’t read that audio file. Try a WAV, MP3, M4A or OGG.'); }
    finally { ctx.close(); }
    const rate = 24000;
    const frames = Math.ceil(decoded.duration * rate);
    const off = new OfflineAudioContext(1, frames, rate);
    const src = off.createBufferSource(); src.buffer = decoded; src.connect(off.destination); src.start();
    let data = (await off.startRendering()).getChannelData(0);
    let peak = 0; for (const x of data) peak = Math.max(peak, Math.abs(x));
    if (peak < 0.01) throw new Error('That recording is silent. Check your microphone.');
    const th = peak * 0.05;
    let a = 0, b = data.length - 1;
    while (a < b && Math.abs(data[a]) < th) a++;
    while (b > a && Math.abs(data[b]) < th) b--;
    data = data.slice(Math.max(0, a - rate * 0.2), Math.min(data.length, b + rate * 0.3, a + rate * 30));
    const gain = 0.9 / peak;
    const buf = new ArrayBuffer(44 + data.length * 2), v = new DataView(buf);
    const str = (o, t) => { for (let i = 0; i < t.length; i++) v.setUint8(o + i, t.charCodeAt(i)); };
    str(0, 'RIFF'); v.setUint32(4, 36 + data.length * 2, true); str(8, 'WAVE'); str(12, 'fmt ');
    v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, 1, true); v.setUint32(24, rate, true);
    v.setUint32(28, rate * 2, true); v.setUint16(32, 2, true); v.setUint16(34, 16, true); str(36, 'data'); v.setUint32(40, data.length * 2, true);
    for (let i = 0; i < data.length; i++) v.setInt16(44 + i * 2, Math.max(-1, Math.min(1, data[i] * gain)) * 32767, true);
    return new Blob([buf], { type: 'audio/wav' });
  }

  async function saveSample(blob, name) {
    try {
      banner('Preparing the recording…');
      const wav = await toWav(blob);
      await act('/api/voice/samples/import?name=' + encodeURIComponent(name || 'her voice'), undefined, { raw: wav });
    } catch (e) { banner(e.message, true); }
  }

  async function toggleRecording() {
    if (recorder) { recorder.rec.stop(); return; }
    let stream;
    try { stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true } }); }
    catch (e) { banner('Couldn’t use the microphone: ' + e.message, true); return; }
    const rec = new MediaRecorder(stream);
    recorder = { rec, chunks: [], started: Date.now(), timer: setInterval(() => { const b = $('recBtn'); if (b && recorder) b.textContent = `■ Stop recording (${Math.floor((Date.now() - recorder.started) / 1000)} s)`; }, 500) };
    rec.ondataavailable = (e) => recorder && recorder.chunks.push(e.data);
    rec.onstop = () => {
      stream.getTracks().forEach((t) => t.stop());
      const r = recorder; recorder = null; clearInterval(r.timer);
      renderPanel();
      saveSample(new Blob(r.chunks, { type: rec.mimeType }), voiceName || 'my recording');
    };
    rec.start();
    renderPanel();
  }

  function voiceCard() {
    const pc = state.pc, v = state.voice;
    const custom = pc.voice_engine === 'custom';
    const c = card('Voice',
      h('label', { class: 'row' }, h('input', { type: 'checkbox', checked: pc.voice_enabled, onchange: (e) => saveSetting({ voice_enabled: e.target.checked }, true) }), 'Read her replies aloud'),
      chips([['system', 'Computer voice'], ['custom', 'Her own voice (cloned)']], custom ? 'custom' : 'system', (x) => saveSetting({ voice_engine: x }, true)));
    if (!custom) {
      c.append(
        h('div', {}, `Voice speed ${pc.speech_rate.toFixed(1)}x`),
        h('input', { type: 'range', min: 0.6, max: 1.6, step: 0.1, value: pc.speech_rate, onchange: (e) => saveSetting({ speech_rate: +e.target.value }, true) }),
        h('div', {}, `Voice pitch ${pc.speech_pitch.toFixed(2)}`),
        h('input', { type: 'range', min: 0.7, max: 1.8, step: 0.05, value: pc.speech_pitch, onchange: (e) => saveSetting({ speech_pitch: +e.target.value }, true) }),
        hint('Uses your computer’s built-in voices. Pick "Her own voice" to give her a unique voice cloned from a short recording.'));
      return c;
    }
    // 1. tools
    if (!v.installed) {
      c.append(
        h('div', {}, v.installing ? (v.phase || 'Installing…') : 'Her own voice needs a voice model on this PC (one-time setup).'),
        v.installing ? null : h('button', { onclick: () => act('/api/voice/install') }, 'Install voice tools'),
        hint('Downloads about 6 GB (Python packages and the Chatterbox voice model, MIT license). It runs entirely on this computer. ' +
          'Fast with an NVIDIA graphics card; on the CPU each sentence takes a few seconds. Needs Python 3.10-3.13.'));
    } else {
      const states = {
        off: 'Her voice isn’t loaded.', starting: v.phase || 'Loading her voice…',
        ready: 'Her voice is ready' + (v.device === 'cuda' ? ' (on the graphics card).' : v.device === 'cpu' ? ' (on the CPU: replies take a few seconds to start).' : '.'),
        error: 'Her voice couldn’t load.',
      };
      c.append(h('div', { style: v.server === 'error' ? 'color:var(--bad)' : '' }, states[v.server] || v.server));
      if (v.server === 'off' || v.server === 'error') c.append(h('div', { class: 'row' }, h('button', { class: 'secondary', onclick: () => act('/api/voice/start') }, 'Load her voice')));
    }
    if (v.error) c.append(h('div', { style: 'color:var(--bad);font-size:13px' }, v.error));
    if ((v.installing || v.server === 'starting' || v.error) && v.log.length) {
      const pre = h('pre', { class: 'log' }, v.log.join('\n')); c.append(pre); setTimeout(() => { pre.scrollTop = pre.scrollHeight; });
    }
    // 2. which voice
    c.append(h('div', {}, 'Her voice'));
    const list = h('div', { class: 'chips' }, h('button', { class: 'chip' + (!pc.custom_voice ? ' on' : ''), onclick: () => saveSetting({ custom_voice: '' }, true) }, 'Model’s default voice'));
    v.samples.forEach((x) => list.append(h('button', { class: 'chip' + (x.file === pc.custom_voice ? ' on' : ''), onclick: () => saveSetting({ custom_voice: x.file }, true) }, `${x.name} (${Math.round(x.seconds)} s)`)));
    c.append(list);
    const sel = v.samples.find((x) => x.file === pc.custom_voice);
    if (sel) {
      c.append(h('div', { class: 'row' },
        h('button', { class: 'secondary', onclick: () => new Audio('/api/voice/sample?file=' + encodeURIComponent(sel.file)).play() }, '▶ Hear the recording'),
        h('button', { class: 'danger', onclick: () => confirm(`Delete the recording "${sel.name}"?`) && act('/api/voice/samples/delete', { file: sel.file }) }, 'Delete it')));
    }
    c.append(h('div', { class: 'row' },
      h('button', { disabled: !v.installed || v.server !== 'ready', onclick: () => { stopSpeaking(); speakCustom('Hi! This is how I sound now. Do you like it? I can sound really excited, too!', 'happy', pc.custom_voice); } }, '▶ Test her voice'),
      v.installed && v.server !== 'ready' ? hint('Available once her voice has loaded.') : null));
    c.append(h('div', {}, `How much her feelings show: ${Math.round(pc.voice_expressiveness * 100)}%`),
      h('input', { type: 'range', min: 0, max: 1, step: 0.05, value: pc.voice_expressiveness, onchange: (e) => saveSetting({ voice_expressiveness: +e.target.value }, true) }),
      hint('Her voice follows her mood: brighter when she’s happy or excited, softer when she’s sad or sleepy.'));
    // 3. new voice
    const secs = recorder ? Math.floor((Date.now() - recorder.started) / 1000) : 0;
    c.append(h('h3', { style: 'margin-top:6px' }, 'Make a new voice'),
      hint('Record 10-20 seconds of clear speech in a quiet room, in the tone she should have (reading the text below works well), or upload a recording. The voice is copied from it.'),
      h('div', { class: 'card', style: 'background:rgba(255,255,255,0.04);font-size:14px' }, READ_ALOUD),
      h('label', { class: 'field' }, 'Name for this voice', h('input', { id: 'voiceName', type: 'text', value: voiceName, placeholder: 'e.g. soft and sweet', oninput: (e) => { voiceName = e.target.value; } })),
      h('div', { class: 'row' },
        h('button', { id: 'recBtn', class: recorder ? 'danger' : '', onclick: toggleRecording }, recorder ? `■ Stop recording (${secs} s)` : '● Record'),
        h('label', { class: 'chip', style: 'cursor:pointer' }, 'Upload a recording…', h('input', { type: 'file', accept: 'audio/*,.wav,.mp3,.m4a,.ogg,.flac', hidden: true, onchange: (e) => {
          const f = e.target.files[0]; if (f) saveSample(f, voiceName || f.name);
        } }))),
      hint('Only use a voice you have the right to use: your own, or someone who agreed to it. Don’t copy a real person’s voice without their permission. ' +
        'The voice model adds an inaudible watermark to what it says, so it can be recognised as AI-made.'));
    return c;
  }

  function settingsPanel(body) {
    const s = state.settings;
    const pc = state.pc;
    const brain = card('Brain',
      hint('Who writes her replies. Her memories, feelings and personality stay the same whichever you pick.'),
      chips([['local', 'Offline model on this PC'], ['claude', 'Claude (online)']], s.brain === 'claude' ? 'claude' : 'local', (v) => saveSetting({ brain: v }, true)),
      state.brain_problem ? h('div', { style: 'color:var(--warn);font-size:13px' }, state.brain_problem) : null);
    if (s.brain === 'claude') {
      brain.append(
        field(s.has_api_key ? 'Anthropic API key (saved, type to replace)' : 'Anthropic API key', 'apiKey', '', (v) => saveSetting({ api_key: v }), 'password'),
        h('div', {}, 'Chat model'), chips(state.claude_models.map((m) => [m.id, m.label]), s.chat_model, (v) => saveSetting({ chat_model: v }, true)),
        h('div', {}, 'Memory & summary model'), chips(state.claude_models.map((m) => [m.id, m.label]), s.memory_model, (v) => saveSetting({ memory_model: v }, true)),
        h('div', {}, 'Thinking effort'), chips([['low', 'Low'], ['medium', 'Medium'], ['high', 'High']], s.effort, (v) => saveSetting({ effort: v }, true)));
    } else {
      const modelList = h('div', { class: 'chips' }, hint('Loading models…'));
      brain.append(
        field('Model server (OpenAI-compatible)', 'serverUrl', s.local_server_url, (v) => saveSetting({ local_server_url: v })),
        hint('Ollama: http://localhost:11434/v1 · llama-server: http://localhost:8080/v1 · LM Studio: http://localhost:1234/v1'),
        h('div', {}, 'Model'), modelList,
        field('…or type the model name', 'modelName', s.local_model, (v) => saveSetting({ local_model: v })),
        h('div', {}, `Creativity ${s.temperature.toFixed(1)}`),
        h('input', { type: 'range', min: 0.2, max: 1.3, step: 0.1, value: s.temperature, onchange: (e) => saveSetting({ temperature: +e.target.value }, true) }),
        hint('Install Ollama from ollama.com, then pull a model, e.g. "ollama pull qwen3:8b" (good on a PC with 8 GB+ of graphics memory) or "ollama pull gemma3:4b". Everything runs on your computer: nothing is sent anywhere and there\u2019s no token cost. Vision models like gemma3 can see photos.'));
      api('/api/local-models', { body: { url: s.local_server_url } }).then((r) => {
        modelList.textContent = '';
        if (!r.models.length) modelList.append(hint('The server has no models yet. Pull one first.'));
        r.models.forEach((m) => modelList.append(h('button', { class: 'chip' + (m === s.local_model ? ' on' : ''), onclick: () => saveSetting({ local_model: m }, true) }, m)));
      }).catch((e) => { modelList.textContent = ''; modelList.append(hint(e.message)); });
    }
    body.append(brain);

    body.append(card('Companion',
      field('Her name', 'cname', s.companion_name, (v) => saveSetting({ companion_name: v })),
      field('Your name', 'uname', s.user_name, (v) => saveSetting({ user_name: v })),
      h('div', {}, 'Reply length'), chips([['short', 'Short'], ['medium', 'Medium'], ['long', 'Long']], s.reply_length, (v) => saveSetting({ reply_length: v }, true)),
      hint('Her voice is set up in the Voice section below.')));

    body.append(voiceCard());

    const av = card('Avatar',
      chips([['builtin|', 'Built-in android girl'], ...state.avatars.map((a) => [a.type + '|' + a.path, a.name + (a.type === 'vrm' ? ' (3D VRM)' : ' (Live2D)')])],
        (pc.avatar_path ? pc.avatar_type : 'builtin') + '|' + pc.avatar_path,
        (v) => { const [type, path] = v.split('|'); saveSetting({ avatar_type: type, avatar_path: path }, true); setTimeout(loadAvatar, 300); }),
      h('div', { class: 'row' },
        h('label', { class: 'chip', style: 'cursor:pointer' }, 'Import Live2D (.zip) or VRM (.vrm)…', h('input', { type: 'file', accept: '.zip,.vrm,.js', hidden: true, onchange: async (e) => {
          const f = e.target.files[0]; if (!f) return;
          banner('Importing ' + f.name + '…');
          await act('/api/avatars/import?name=' + encodeURIComponent(f.name), undefined, { raw: f });
          loadAvatar();
        } })),
        pc.avatar_path ? h('button', { class: 'danger', onclick: () => act('/api/avatars/delete', { path: pc.avatar_path }).then(loadAvatar) }, 'Delete this avatar') : null),
      hint('The same models as the phone. The phone can copy them from here (Settings > PC link).'));
    body.append(av);

    body.append(card('Memory & conversation',
      h('div', { class: 'row' },
        field('Summarise after (messages)', 'hl', s.history_limit, (v) => +v && saveSetting({ history_limit: +v }), 'number'),
        field('Keep word-for-word', 'kr', s.keep_recent, (v) => +v && saveSetting({ keep_recent: +v }), 'number')),
      h('div', { class: 'row' },
        field('Learn every (messages)', 'le', s.learn_every, (v) => +v && saveSetting({ learn_every: +v }), 'number'),
        field('Memories per message', 'mpm', s.memories_per_message, (v) => v !== '' && saveSetting({ memories_per_message: +v }), 'number')),
      h('div', { class: 'row' },
        h('button', { class: 'secondary', onclick: async () => { await act('/api/fresh'); loadMessages(); } }, 'Start a fresh conversation'),
        h('button', { class: 'danger', onclick: async () => { if (confirm('Delete all chat history (here and, after the next sync, on your phone)? Memories stay.')) { await act('/api/delete-history'); loadMessages(); } } }, 'Delete chat history'))));

    body.append(card('Usage', h('div', { id: 'usageChart' }, hint('Loading…'))));
    api('/api/usage').then((u) => {
      const box = $('usageChart'); if (!box) return;
      box.textContent = '';
      const max = Math.max(1, ...u.days.map((d) => d.tokens));
      box.append(h('div', { class: 'daybars' }, u.days.map((d) => h('div', { style: `height:${Math.round((d.tokens / max) * 100)}%`, title: `${d.day}: ${fmtTokens(d.tokens)} tokens, ${fmtUsd(d.cost)}` }))));
      box.append(h('div', { class: 'daylabels' }, u.days.map((d) => h('span', {}, d.day.slice(5)))));
      u.by_model.forEach((m) => box.append(h('div', { class: 'row' }, h('span', { class: 'grow' }, m.model), `${m.calls} calls · ${fmtTokens(m.tokens)} · ${fmtUsd(m.cost)}`)));
      box.append(hint('Offline models are free; only Claude costs money.'));
    }).catch(() => {});
  }

  function linkPanel(body) {
    const pc = state.pc;
    body.append(card('Connect your phone',
      hint('In the phone app: Settings > PC link. Enter one of these addresses and the pairing code. Both must be on the same Wi-Fi.'),
      h('div', {}, 'Address'),
      pc.addresses.length ? pc.addresses.map((a) => h('div', { class: 'code', style: 'font-size:18px' }, a)) : hint('No Wi-Fi/LAN address found. Is this computer connected to your network?'),
      h('div', {}, 'Pairing code'), h('div', { class: 'code' }, pc.pairing_code),
      h('div', { class: 'row' },
        h('button', { class: 'secondary', onclick: () => confirm('Make a new code? Your phone will need the new one.') && act('/api/pairing/reset') }, 'New pairing code')),
      pc.last_sync ? hint('Last sync from the phone: ' + new Date(pc.last_sync).toLocaleString()) : hint('The phone hasn\u2019t synced yet.')));
    body.append(card('What the phone can do',
      hint('Sync: the phone and the PC end up with the same memories, her thoughts and feelings, personality, names, the story so far and your chats. The newest change wins, deletions are kept, nothing is duplicated.'),
      hint('Borrow this brain: with "My PC" as the phone\u2019s brain, the PC writes her replies (with its offline model or Claude) while you chat on the phone at home.'),
      hint('Get her trained brain: after training (Training tab), the phone can download the fine-tuned model and run it offline anywhere.'),
      hint('Copy avatars: the phone can copy the Live2D and VRM models you imported here.'),
      h('label', { class: 'row' }, h('input', { type: 'checkbox', checked: pc.allow_phones, onchange: (e) => saveSetting({ allow_phones: e.target.checked }, true) }), 'Allow phones on my network to connect (restart to apply)'),
      hint('The link isn\u2019t encrypted: use it on your home network only. Your firewall may ask to allow Java the first time.')));
  }

  function trainingPanel(body) {
    const t = state.training;
    const pc = state.pc;
    body.append(card('What fine-tuning does',
      hint('It teaches a model everything she is: how she talks (from your real chats), what she knows about you (each memory becomes practice questions), and who she is (her thoughts, traits, relationship). The result is a new model file that runs offline in Ollama on this PC and on your phone.'),
      hint('You need an NVIDIA graphics card with about 8 GB of memory or more for 4B models (12 GB+ for 8B), and Python 3.10-3.12. A run takes roughly 10-60 minutes. The first setup downloads a few GB. On a PC without an NVIDIA card it can still run on the CPU with small models, but slowly.')));

    body.append(card('1. Set up',
      h('div', {}, t.tools_installed ? '✓ Training tools are installed.' : 'Training tools aren\u2019t installed yet.'),
      h('div', { class: 'row' },
        h('button', { class: t.tools_installed ? 'secondary' : '', disabled: t.running, onclick: () => act('/api/train/install') }, t.tools_installed ? 'Reinstall / update' : 'Install training tools')),
      field('Python to use (optional, e.g. C:\\Python312\\python.exe)', 'pyPath', pc.python_path, (v) => saveSetting({ python_path: v })),
      hint('Using: ' + t.python)));

    body.append(card('2. Choose the base model',
      chips(state.base_models.map((m) => [m.id, m.label]), pc.train_base_model, (v) => saveSetting({ train_base_model: v }, true)),
      field('…or any Hugging Face model id', 'baseModel', pc.train_base_model, (v) => saveSetting({ train_base_model: v })),
      h('div', { class: 'row' },
        field('Epochs (passes over the data)', 'epochs', pc.train_epochs, (v) => +v && saveSetting({ train_epochs: +v }), 'number'),
        h('label', { class: 'field' }, 'Model file size',
          h('select', { onchange: (e) => saveSetting({ train_quant: e.target.value }, true) },
            [['q4_k_m', 'Q4_K_M (smallest, for phones)'], ['q5_k_m', 'Q5_K_M'], ['q8_0', 'Q8_0 (best quality, big)']].map(([v, l]) => h('option', { value: v, selected: v === pc.train_quant }, l))))),
      hint('Pick a small model (1.7B-4B) if she should also run on the phone.')));

    const run = card('3. Train',
      h('div', { class: 'row' },
        h('button', { disabled: t.running || !t.tools_installed, onclick: () => act('/api/train/start') }, 'Start training'),
        h('button', { class: 'secondary', disabled: t.running, onclick: () => act('/api/train/export') }, 'Only export the dataset'),
        t.running ? h('button', { class: 'danger', onclick: () => act('/api/train/stop') }, 'Stop') : null));
    if (t.task) run.append(h('div', {}, t.task + (t.phase ? ' · ' + t.phase : '')));
    if (t.progress != null) run.append(meter('Progress', t.progress, '#35c6d8'));
    if (t.error) run.append(h('div', { style: 'color:var(--bad);font-size:13px' }, t.error));
    if (t.done) run.append(h('div', { style: 'color:var(--teal)' }, t.done));
    if (t.log.length) { const pre = h('pre', { class: 'log' }, t.log.join('\n')); run.append(pre); setTimeout(() => { pre.scrollTop = pre.scrollHeight; }); }
    body.append(run);

    if (t.tuned_model) {
      body.append(card('Her trained brain',
        h('div', {}, t.tuned_model.split(/[\\/]/).pop() + ' · ' + fmtSize(t.tuned_size)),
        t.tuned_ollama ? h('button', { onclick: () => act('/api/train/use') }, `Use it here (Ollama model "${t.tuned_ollama}")`) : hint('Ollama wasn\u2019t found, so it wasn\u2019t added there. Install Ollama and train again, or load the .gguf in any llama.cpp-based app.'),
        hint('On the phone: Settings > PC link > Get her trained brain.')));
    }
  }

  // ------------------------------------------------------------ data

  function renderAll() { renderTop(); renderMessages(); renderPanel(); }

  async function refresh() {
    try {
      const prevAvatar = state && state.pc.avatar_type + state.pc.avatar_path;
      const typing = panel && document.activeElement && $('panelBody').contains(document.activeElement);
      state = await api('/api/state');
      if (state.notice) { banner(state.notice); loadMessages(); }
      renderTop();
      if (!sending) renderMessages();
      if (!typing) renderPanel();
      if (avatarReady && prevAvatar !== state.pc.avatar_type + state.pc.avatar_path) loadAvatar();
      if (!sending && !isSpeaking()) setExpression(state.emotion.idle);
    } catch (e) {
      banner('Lost connection to the PC client. Is it still running?', true);
    }
  }

  async function loadMessages() {
    try { messages = await api('/api/messages'); renderMessages(); } catch (e) { /* shown by refresh */ }
  }

  (async () => {
    await refresh();
    await loadMessages();
    if (avatarReady) { loadAvatar(); setExpression(state.emotion.idle); }
    // Training progress and phone syncs show up without reloading.
    setInterval(() => { if (state && (state.training.running || state.voice.installing || state.voice.server === 'starting' || panel === 'training' || panel === 'link')) refresh(); }, 2000);
    setInterval(refresh, 30000);
  })();
})();
