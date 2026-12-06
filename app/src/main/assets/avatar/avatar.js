/*
 * Avatar controller. One API for three renderers:
 *   - "builtin": the SVG android girl in index.html (no download, works offline)
 *   - "live2d" : any Cubism 3/4/5 model (*.model3.json), via pixi-live2d-display
 *   - "vrm"    : any VRM 0.x / 1.0 model (*.vrm), via three-vrm
 *
 * Kotlin drives it with:
 *   Avatar.load({type, url})       switch renderer / model
 *   Avatar.setExpression(name)     neutral|happy|sad|surprised|shy|thinking|pouty|excited|sleepy|love
 *   Avatar.setSpeaking(bool)       lip-sync while text-to-speech is talking
 * Events go back through window.AndroidAvatar.onEvent(json) when it exists.
 */
(function () {
  'use strict';

  const CUBISM_CORE_URL = 'https://cubism.live2d.com/sdk-web/cubismcore/live2dcubismcore.min.js';
  const $ = (id) => document.getElementById(id);
  const statusEl = $('status');

  function emit(type, data) {
    try {
      if (window.AndroidAvatar) window.AndroidAvatar.onEvent(JSON.stringify({ type, ...(data || {}) }));
    } catch (e) { /* ignore */ }
  }
  function showStatus(text) {
    statusEl.textContent = text;
    statusEl.style.display = text ? 'block' : 'none';
  }
  function loadScript(src) {
    return new Promise((resolve, reject) => {
      const s = document.createElement('script');
      s.src = src; s.onload = resolve; s.onerror = () => reject(new Error('Could not load ' + src));
      document.head.appendChild(s);
    });
  }

  // Shared animation state every renderer reads.
  const state = {
    expression: 'neutral',
    speaking: false,
    mouth: 0,          // 0..1 smoothed mouth openness
    mouthTarget: 0,
    blink: 1,          // 1 open, 0 closed
    nextBlink: performance.now() + 2500,
    lookX: 0, lookY: 0, lookTX: 0, lookTY: 0, nextLook: 0,
    pokeUntil: 0,
  };

  const EXPRESSIONS = {
    //            brow  eyeOpen happyEyes blush mouth     hearts
    neutral:   { brow: 0,  eye: 1,   happy: 0, blush: .25, mouth: 'smile', hearts: 0 },
    happy:     { brow: -3, eye: 1,   happy: 1, blush: .45, mouth: 'cat',   hearts: 0 },
    excited:   { brow: -5, eye: 1.08,happy: 0, blush: .55, mouth: 'open',  hearts: 0 },
    sad:       { brow: 5,  eye: .8,  happy: 0, blush: .15, mouth: 'frown', hearts: 0 },
    surprised: { brow: -8, eye: 1.15,happy: 0, blush: .2,  mouth: 'o',     hearts: 0 },
    shy:       { brow: 2,  eye: .85, happy: 0, blush: 1,   mouth: 'smile', hearts: 0 },
    thinking:  { brow: 3,  eye: .9,  happy: 0, blush: .2,  mouth: 'frown', hearts: 0, lookUp: true },
    pouty:     { brow: 6,  eye: .85, happy: 0, blush: .6,  mouth: 'frown', hearts: 0, angry: true },
    sleepy:    { brow: 2,  eye: .45, happy: 0, blush: .2,  mouth: 'smile', hearts: 0 },
    love:      { brow: -2, eye: 1,   happy: 0, blush: .9,  mouth: 'cat',   hearts: 1 },
  };

  // ---------------------------------------------------------------- built-in
  const builtin = {
    el: $('builtin'),
    start() { this.el.style.display = 'block'; },
    stop() { this.el.style.display = 'none'; },
    frame(t) {
      const ex = EXPRESSIONS[state.expression] || EXPRESSIONS.neutral;
      const breathe = Math.sin(t / 900);
      const sway = Math.sin(t / 2300) * 1.6 + (state.pokeUntil > t ? Math.sin(t / 40) * 3 : 0);

      $('body').setAttribute('transform', `translate(0 ${breathe * 1.5})`);
      $('head').setAttribute('transform', `rotate(${sway} 200 290) translate(0 ${breathe * 2.2})`);
      $('hairBack').setAttribute('transform', `rotate(${sway * 0.5} 200 150) translate(0 ${breathe * 2})`);
      $('tailL').setAttribute('transform', `rotate(${Math.sin(t / 900) * 1.2} 140 180)`);
      $('tailR').setAttribute('transform', `rotate(${-Math.sin(t / 960) * 1.2} 260 180)`);
      $('ahoge').setAttribute('transform', `rotate(${Math.sin(t / 260) * (state.speaking ? 6 : 2)} 206 78)`);
      $('coreGlow').setAttribute('r', String(20 + Math.sin(t / 500) * 3 + (state.speaking ? state.mouth * 7 : 0)));
      const pod = 0.55 + 0.45 * Math.abs(Math.sin(t / (state.speaking ? 180 : 1200)));
      $('podLightL').setAttribute('opacity', pod); $('podLightR').setAttribute('opacity', pod);
      $('antennaTipL').setAttribute('opacity', pod);

      // eyes: blink + gaze
      const open = Math.max(0.05, state.blink * ex.eye);
      const gy = ex.lookUp ? -5 : state.lookY;
      for (const side of ['L', 'R']) {
        const cx = side === 'L' ? 165 : 235;
        $('eyeOpen' + side).setAttribute('transform',
          `translate(${cx} 205) scale(1 ${ex.happy ? 0.01 : open}) translate(${-cx} -205)`);
        $('eyeOpen' + side).setAttribute('opacity', ex.happy || ex.hearts ? 0 : 1);
        $('iris' + side).setAttribute('transform', `translate(${state.lookX} ${gy})`);
        $('eyeHappy' + side).setAttribute('opacity', ex.happy ? 1 : 0);
      }
      $('hearts').setAttribute('opacity', ex.hearts);
      $('hearts').setAttribute('transform', `translate(200 212) scale(${1 + Math.sin(t / 200) * 0.08}) translate(-200 -212)`);

      // brows
      const b = ex.brow;
      const tilt = ex.angry ? 6 : 0;
      $('browL').setAttribute('transform', `translate(0 ${b}) rotate(${tilt} 163 166)`);
      $('browR').setAttribute('transform', `translate(0 ${b}) rotate(${-tilt} 237 166)`);
      $('blush').setAttribute('opacity', ex.blush);

      // mouth: talking overrides the resting shape
      const talking = state.speaking && state.mouth > 0.08;
      const shape = talking ? 'open' : ex.mouth;
      $('mouthSmile').setAttribute('opacity', shape === 'smile' ? 1 : 0);
      $('mouthFrown').setAttribute('opacity', shape === 'frown' ? 1 : 0);
      $('mouthCat').setAttribute('opacity', shape === 'cat' ? 1 : 0);
      const mo = $('mouthOpen');
      if (shape === 'open' || shape === 'o') {
        const amount = talking ? state.mouth : (shape === 'o' ? 0.7 : 0.5);
        mo.setAttribute('opacity', 1);
        mo.setAttribute('rx', shape === 'o' ? 6 + amount * 2 : 8 + amount * 4);
        mo.setAttribute('ry', 1 + amount * 9);
      } else {
        mo.setAttribute('opacity', 0);
      }
    },
  };
  builtin.el.addEventListener('pointerdown', () => { state.pokeUntil = performance.now() + 500; emit('poke'); });

  // ---------------------------------------------------------------- Live2D
  const live2d = {
    app: null, model: null,
    async start(url) {
      showStatus('Loading Live2D model…');
      if (!window.Live2DCubismCore) {
        try { await loadScript('/models/live2dcubismcore.min.js'); } catch (e) { /* not imported */ }
      }
      if (!window.Live2DCubismCore) await loadScript(CUBISM_CORE_URL);
      if (!window.AvatarLive2D) await loadScript('lib/live2d-bundle.js');
      const { PIXI, Live2DModel } = window.AvatarLive2D;
      const host = $('canvasHost');
      this.app = new PIXI.Application({ backgroundAlpha: 0, resizeTo: host, antialias: true, autoDensity: true, resolution: window.devicePixelRatio || 1 });
      host.appendChild(this.app.view);
      this.model = await Live2DModel.from(url, { autoInteract: false });
      this.app.stage.addChild(this.model);
      this.fit();
      window.addEventListener('resize', () => this.fit());
      this.app.view.addEventListener('pointerdown', (e) => {
        this.model.tap(e.offsetX, e.offsetY); emit('poke');
        try { this.model.motion('TapBody'); } catch (err) { /* model may not have it */ }
      });
      showStatus('');
    },
    fit() {
      if (!this.model || !this.app) return;
      const w = this.app.renderer.width / this.app.renderer.resolution;
      const h = this.app.renderer.height / this.app.renderer.resolution;
      const m = this.model;
      m.scale.set(1);
      const scale = Math.min(w / m.width, (h * 1.9) / m.height);
      m.scale.set(scale);
      m.x = (w - m.width) / 2;
      m.y = h * 0.02;
    },
    stop() {
      if (this.app) { this.app.destroy(true, { children: true }); this.app = null; this.model = null; }
    },
    setExpression(name) {
      if (!this.model) return;
      try { this.model.expression(name); } catch (e) { /* model may not define it */ }
    },
    frame() {
      if (!this.model) return;
      const core = this.model.internalModel && this.model.internalModel.coreModel;
      if (core && core.setParameterValueById) {
        core.setParameterValueById('ParamMouthOpenY', state.speaking ? state.mouth : 0);
      }
    },
  };

  // ---------------------------------------------------------------- VRM
  const vrm = {
    renderer: null, scene: null, camera: null, vrm: null, clock: null,
    async start(url) {
      showStatus('Loading VRM model…');
      if (!window.AvatarVRM) await loadScript('lib/vrm-bundle.js');
      const { THREE, GLTFLoader, VRMLoaderPlugin, VRMUtils } = window.AvatarVRM;
      const host = $('canvasHost');
      this.renderer = new THREE.WebGLRenderer({ alpha: true, antialias: true });
      this.renderer.setPixelRatio(window.devicePixelRatio || 1);
      this.renderer.setSize(host.clientWidth, host.clientHeight);
      host.appendChild(this.renderer.domElement);
      this.scene = new THREE.Scene();
      this.camera = new THREE.PerspectiveCamera(28, host.clientWidth / host.clientHeight, 0.1, 20);
      this.camera.position.set(0, 1.35, 1.6);
      this.camera.lookAt(0, 1.3, 0);
      const light = new THREE.DirectionalLight(0xffffff, Math.PI);
      light.position.set(1, 1, 1);
      this.scene.add(light, new THREE.AmbientLight(0xffffff, 0.6));
      this.clock = new THREE.Clock();

      const loader = new GLTFLoader();
      loader.register((parser) => new VRMLoaderPlugin(parser));
      const gltf = await loader.loadAsync(url);
      const v = gltf.userData.vrm;
      VRMUtils.removeUnnecessaryVertices(gltf.scene);
      VRMUtils.combineSkeletons ? VRMUtils.combineSkeletons(gltf.scene) : null;
      VRMUtils.rotateVRM0(v);
      this.scene.add(v.scene);
      this.vrm = v;
      // Frame the head and shoulders.
      const head = v.humanoid && v.humanoid.getNormalizedBoneNode('head');
      if (head) {
        const p = new THREE.Vector3(); head.getWorldPosition(p);
        this.camera.position.set(0, p.y - 0.02, 1.25);
        this.camera.lookAt(0, p.y - 0.08, 0);
      }
      window.addEventListener('resize', () => {
        const w = host.clientWidth, h = host.clientHeight;
        this.renderer.setSize(w, h); this.camera.aspect = w / h; this.camera.updateProjectionMatrix();
      });
      this.renderer.domElement.addEventListener('pointerdown', () => { state.pokeUntil = performance.now() + 500; emit('poke'); });
      showStatus('');
    },
    stop() {
      if (this.renderer) {
        this.renderer.dispose();
        this.renderer.domElement.remove();
        this.renderer = null; this.vrm = null;
      }
    },
    frame(t) {
      if (!this.vrm) return;
      const v = this.vrm;
      const dt = this.clock.getDelta();
      const em = v.expressionManager;
      if (em) {
        const ex = state.expression;
        const set = (k, val) => { try { em.setValue(k, val); } catch (e) { /* missing preset */ } };
        set('happy', ex === 'happy' || ex === 'excited' || ex === 'love' ? 1 : 0);
        set('sad', ex === 'sad' ? 1 : 0);
        set('angry', ex === 'pouty' ? 0.7 : 0);
        set('surprised', ex === 'surprised' ? 1 : 0);
        set('relaxed', ex === 'sleepy' || ex === 'shy' ? 0.8 : 0);
        set('aa', state.speaking ? state.mouth : 0);
        set('blink', ex === 'happy' ? 0 : 1 - state.blink);
      }
      const h = v.humanoid;
      if (h) {
        const bone = (n) => h.getNormalizedBoneNode(n);
        const la = bone('leftUpperArm'), ra = bone('rightUpperArm');
        if (la) la.rotation.z = -1.15; // relax out of the T-pose
        if (ra) ra.rotation.z = 1.15;
        const neck = bone('neck');
        if (neck) {
          neck.rotation.y = Math.sin(t / 2300) * 0.08 + state.lookX * 0.02;
          neck.rotation.z = Math.sin(t / 3100) * 0.04 + (state.pokeUntil > t ? Math.sin(t / 40) * 0.05 : 0);
        }
        const spine = bone('spine');
        if (spine) spine.rotation.x = Math.sin(t / 900) * 0.015;
      }
      v.update(dt);
      this.renderer.render(this.scene, this.camera);
    },
  };

  // ---------------------------------------------------------------- loop
  let active = builtin;
  function tick(t) {
    // blink
    if (t > state.nextBlink) {
      const phase = (t - state.nextBlink) / 140;
      if (phase < 1) state.blink = 1 - phase; else if (phase < 2) state.blink = phase - 1;
      else { state.blink = 1; state.nextBlink = t + 2000 + Math.random() * 4000; }
    }
    // gaze wanders a little
    if (t > state.nextLook) {
      state.lookTX = (Math.random() - 0.5) * 6; state.lookTY = (Math.random() - 0.5) * 3;
      state.nextLook = t + 1200 + Math.random() * 2500;
    }
    state.lookX += (state.lookTX - state.lookX) * 0.08;
    state.lookY += (state.lookTY - state.lookY) * 0.08;
    // lip-sync: a cheap syllable-like flapping while speaking
    if (state.speaking) {
      if (Math.random() < 0.18) state.mouthTarget = 0.25 + Math.random() * 0.75;
      if (Math.random() < 0.08) state.mouthTarget = 0.05;
    } else {
      state.mouthTarget = 0;
    }
    state.mouth += (state.mouthTarget - state.mouth) * 0.35;
    try { active.frame(t); } catch (e) { /* keep the loop alive */ }
    requestAnimationFrame(tick);
  }
  requestAnimationFrame(tick);

  window.Avatar = {
    async load(opts) {
      const type = (opts && opts.type) || 'builtin';
      try {
        if (active !== builtin) active.stop();
        builtin.stop();
        if (type === 'live2d') { active = live2d; await live2d.start(opts.url); }
        else if (type === 'vrm') { active = vrm; await vrm.start(opts.url); }
        else { active = builtin; builtin.start(); }
        emit('loaded', { avatarType: type });
      } catch (e) {
        showStatus('');
        emit('error', { message: String(e && e.message || e) });
        try { active.stop(); } catch (ignored) { /* already stopped */ }
        active = builtin; builtin.start();
      }
    },
    setExpression(name) {
      state.expression = EXPRESSIONS[name] ? name : 'neutral';
      if (active === live2d) live2d.setExpression(name);
    },
    setSpeaking(on) { state.speaking = !!on; },
  };

  emit('ready');
})();
