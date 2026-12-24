/*
 * Guided demo player: plays a screen recording as short narrated steps with zoom, spotlights and labels.
 * A demo is data only (see moves/demo.js); how to write one is described in tools/demos/README.md.
 * Everything on screen is a function of the time, so seeking, stepping and video export show the same frames.
 */
(() => {
  const SRC_W = 1920, SRC_H = 1080;      // demo coordinates are pixels of the recording
  const MOVE = 0.9;                      // seconds the camera takes between two zooms
  const FULL = [0, 0, SRC_W];
  const SVG = 'http://www.w3.org/2000/svg';
  const RENDER = new URLSearchParams(location.search).has('render');
  const CALM = matchMedia('(prefers-reduced-motion: reduce)').matches && !RENDER;

  const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
  const ease = (p) => (p < 0.5 ? 4 * p ** 3 : 1 - (-2 * p + 2) ** 3 / 2);
  const ramp = (t, at, length = 0.35) => (CALM ? +(t >= at) : clamp((t - at) / length, 0, 1));
  const clock = (s) => `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, '0')}`;

  function el(tag, cls, parent, text) {
    const node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text !== undefined) node.textContent = text;
    parent?.append(node);
    return node;
  }

  /** Camera rectangle [x, y, width], kept inside the recording; the height follows from 16:9. */
  function fit([x, y, w]) {
    w = clamp(w, 300, SRC_W);
    return [clamp(x, 0, SRC_W - w), clamp(y, 0, SRC_H - (w * SRC_H) / SRC_W), w];
  }

  function mount(root, demo) {
    // ── timeline ──
    let total = 0;
    const cameras = [];
    const scenes = demo.scenes.map((scene, index) => {
      const s = { cues: [], taps: [], clip: null, wait: 0, ...scene, index, start: total };
      total += s.dur;
      s.end = total;
      if (s.clip) for (const c of s.camera ?? [{ at: 0, to: FULL }]) cameras.push({ at: s.start + c.at, to: fit(c.to) });
      return s;
    });
    const sceneAt = (t) => scenes.find((s) => t < s.end) ?? scenes.at(-1);

    // ── DOM ──
    root.classList.add('demo');
    root.classList.toggle('demo-render', RENDER);
    root.tabIndex = -1;
    const frame = el('div', 'demo-frame', root);
    const win = el('div', 'demo-win', frame);
    const layer = el('div', 'demo-layer', win);
    const video = el('video', '', layer);
    Object.assign(video, { muted: true, playsInline: true, preload: 'auto', disablePictureInPicture: true });
    video.setAttribute('aria-hidden', 'true');
    for (const src of [demo.clip].flat()) el('source', '', video).src = src;
    // Export only: headless Chromium may keep showing an older video frame after a seek, so [seek] copies it here.
    const still = RENDER ? el('canvas', '', layer) : null;
    if (still) Object.assign(still, { width: SRC_W, height: SRC_H });
    const svg = document.createElementNS(SVG, 'svg');
    svg.setAttribute('viewBox', `0 0 ${SRC_W} ${SRC_H}`);
    layer.append(svg);
    const labels = el('div', 'demo-labels', win);
    const caption = el('div', 'demo-cap', frame);
    const capStep = el('div', 'demo-cap-step', caption);
    const capTitle = el('div', 'demo-cap-title', caption);
    const capText = el('div', 'demo-cap-text', caption);

    const cards = new Map();
    for (const s of scenes.filter((s) => s.card)) {
      const card = el('div', 'demo-card', frame);
      card.innerHTML = s.card;
      cards.set(s, { card, parts: [...card.querySelectorAll('[data-in]')] });
    }
    const start = el('button', 'demo-start', frame);
    start.type = 'button';
    start.innerHTML = `<span aria-hidden="true"></span>Play the demo <small>${clock(total)}, no sound</small>`;

    const bar = el('div', 'demo-bar', root);
    const button = (label, text, action) => {
      const b = el('button', '', bar, text);
      b.type = 'button';
      b.setAttribute('aria-label', label);
      b.title = label;
      b.onclick = action;
      return b;
    };
    const toggle = button('Play', '', () => setPlaying(!playing));
    toggle.className = 'demo-toggle';
    button('Previous step', '‹', () => step(-1));
    button('Next step', '›', () => step(1));
    const track = el('div', 'demo-track', bar);
    const segments = scenes.map((s) => {
      const b = el('button', '', track);
      b.type = 'button';
      b.style.flexGrow = s.dur;
      b.title = s.title;
      b.setAttribute('aria-label', `Go to: ${s.title}`);
      b.onclick = (e) => {
        const r = b.getBoundingClientRect();
        jump(e.detail === 0 ? s.start : s.start + clamp((e.clientX - r.left) / r.width, 0, 0.98) * s.dur);
      };
      return el('i', '', b);
    });
    const time = el('span', 'demo-time', bar);
    const pauseLabel = el('label', 'demo-pause', bar);
    const pauseEach = el('input', '', pauseLabel);
    pauseEach.type = 'checkbox';
    pauseLabel.append(' Pause after each step');
    if (document.fullscreenEnabled) {
      const full = button('Full screen', '', () => (document.fullscreenElement ? document.exitFullscreen() : root.requestFullscreen()));
      full.innerHTML = '<svg viewBox="0 0 16 16" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M1 5V1h4M11 1h4v4M15 11v4h-4M5 15H1v-4"/></svg>';
    }

    const reveal = () => root.scrollIntoView({ block: 'nearest', behavior: CALM ? 'auto' : 'smooth' });

    // ── written steps next to the player ──
    const list = demo.steps && document.querySelector(demo.steps);
    const items = new Map();
    if (list) {
      for (const s of scenes.filter((s) => s.clip)) {
        const b = el('button', '', el('li', '', list));
        b.type = 'button';
        el('b', '', b, s.title);
        el('span', '', b, s.text);
        b.onclick = () => {
          jump(s.start);
          reveal();
        };
        items.set(s, b);
      }
    }

    // ── state ──
    let now = 0, playing = false, begun = RENDER, last = 0, shown = null, cueNodes = [];

    function cameraAt(t) {
      let current = cameras[0]?.to ?? FULL;
      for (const c of cameras) {
        if (c.at > t) break;
        const p = CALM || c.at === cameras[0].at ? 1 : ease(clamp((t - c.at) / MOVE, 0, 1));
        current = current.map((v, i) => v + (c.to[i] - v) * p);
      }
      return current;
    }

    /** Builds the spotlights, labels and taps of a scene; [draw] then only updates their opacity and position. */
    function enter(s) {
      shown = s;
      svg.replaceChildren();
      labels.replaceChildren();
      const shape = (name, attrs, parent = svg) => {
        const node = document.createElementNS(SVG, name);
        for (const [k, v] of Object.entries(attrs)) node.setAttribute(k, v);
        parent.append(node);
        return node;
      };
      cueNodes = s.cues.map((cue) => {
        const [x, y, width, height] = cue.box;
        const g = shape('g', {});
        // One path with an even-odd hole: everything but the box is dimmed.
        shape('path', { class: 'dim', 'fill-rule': 'evenodd', d: `M0 0H${SRC_W}V${SRC_H}H0ZM${x} ${y}v${height}h${width}v${-height}Z` }, g);
        shape('rect', { class: 'ring', x, y, width, height, rx: 5 }, g);
        return { cue, g, label: cue.label && el('div', 'demo-label', labels, cue.label) };
      });
      s.taps.forEach((tap) => cueNodes.push({ tap, g: shape('circle', { class: 'tap', cx: tap.x, cy: tap.y, r: 10 }) }));

      const steps = scenes.filter((x) => x.clip);
      caption.hidden = win.hidden = !s.clip;
      capStep.textContent = s.clip ? `${steps.indexOf(s) + 1} / ${steps.length}` : '';
      capTitle.textContent = s.title;
      capText.textContent = s.text ?? '';
      for (const [scene, b] of items) b.toggleAttribute('aria-current', scene === s);
    }

    function draw() {
      const s = sceneAt(now);
      if (s !== shown) enter(s);
      const t = now - s.start;
      const [x, y, w] = cameraAt(now);
      const zoom = SRC_W / w;
      layer.style.transform = `translate(${(-x / w) * 100}%, ${(-y / w) * (SRC_W / SRC_H) * 100}%) scale(${zoom})`;

      const W = win.clientWidth, k = W / w;
      svg.style.strokeWidth = Math.max(2, W * 0.0025) / k;
      for (const { cue, tap, g, label } of cueNodes) {
        if (tap) {
          const p = (t - tap.at) / 0.7;
          g.style.opacity = p > 0 && p < 1 ? 1 - p : 0;
          g.setAttribute('r', (8 + 34 * clamp(p, 0, 1)) / Math.sqrt(zoom));
          continue;
        }
        const alpha = Math.min(ramp(t, cue.at ?? 0), 1 - ramp(t, (cue.until ?? s.dur + 1) - 0.35));
        g.style.opacity = alpha;
        if (!label) continue;
        label.style.opacity = alpha;
        if (!alpha) continue;
        const [bx, by, bw, bh] = cue.box;
        const lw = label.offsetWidth, lh = label.offsetHeight, H = win.clientHeight, gap = W * 0.01;
        const left = (bx - x) * k, top = (by - y) * k, right = left + bw * k, bottom = top + bh * k;
        const [px, py] = {
          right: [right + gap, (top + bottom - lh) / 2],
          left: [left - gap - lw, (top + bottom - lh) / 2],
          top: [left, top - gap - lh],
          bottom: [left, bottom + gap],
        }[cue.side ?? 'bottom'];
        label.style.transform = `translate(${clamp(px, gap, W - lw - gap)}px, ${clamp(py, gap, H - lh - gap)}px)`;
      }

      for (const [scene, { card, parts }] of cards) {
        card.hidden = scene !== s;
        if (scene !== s) continue;
        for (const part of parts) {
          const p = begun ? ramp(t, +part.dataset.in, 0.5) : 1;
          part.style.setProperty('--p', p);
          part.style.opacity = p;
        }
      }
      const text = s.clip ? ramp(t, 0, 0.3) : 1;
      capTitle.style.opacity = capText.style.opacity = text;

      segments.forEach((fill, i) => {
        fill.style.width = `${clamp((now - scenes[i].start) / scenes[i].dur, 0, 1) * 100}%`;
      });
      time.textContent = `${clock(now)} / ${clock(total)}`;
      start.hidden = begun;
    }

    /** Where the recording should be: it runs from clip[0] to clip[1] after `wait` seconds, then holds still. */
    function clipTime(s, t) {
      const [from, to] = s.clip;
      return clamp(from + t - s.wait, from, to);
    }

    function syncVideo() {
      const s = sceneAt(now);
      if (!s.clip || video.readyState < 1) return;
      const t = now - s.start, target = clipTime(s, t);
      const running = playing && t >= s.wait && target < s.clip[1];
      const drift = Math.abs(video.currentTime - target);
      if (running && drift < 0.25) {
        if (video.paused) video.play().catch(() => {});
      } else {
        if (!video.paused) video.pause();
        if (drift > 0.02 && !video.seeking) video.currentTime = target;
      }
    }

    function tick(stamp) {
      if (!playing) return;
      const next = Math.min(total, now + Math.min(0.1, (stamp - last) / 1000));
      last = stamp;
      const s = sceneAt(now);
      if (pauseEach.checked && next >= s.end) {
        now = s.end - 0.001;
        setPlaying(false);
        return;
      }
      now = next;
      if (now >= total) {
        setPlaying(false);
        return;
      }
      draw();
      syncVideo();
      requestAnimationFrame(tick);
    }

    function setPlaying(value) {
      if (value) {
        begun = true;
        if (now >= total - 0.01) now = 0;
        else if (pauseEach.checked && sceneAt(now).end - now < 0.01) now = sceneAt(now).end;
      }
      const wasPlaying = playing;
      playing = value;
      toggle.classList.toggle('on', playing);
      toggle.title = playing ? 'Pause' : 'Play';
      toggle.setAttribute('aria-label', toggle.title);
      draw();
      syncVideo();
      if (playing && !wasPlaying) {
        last = performance.now();
        requestAnimationFrame(tick);
      }
    }

    function jump(t) {
      begun = true;
      now = clamp(t, 0, total - 0.01);
      draw();
      syncVideo();
    }

    function step(by) {
      const s = sceneAt(now);
      // "Previous" first returns to the beginning of the current step, like a music player.
      const index = by < 0 && now - s.start > 1.5 ? s.index : s.index + by;
      jump(scenes[clamp(index, 0, scenes.length - 1)].start);
    }

    // A seek that ends late (slow network) may have been overtaken by the clock.
    video.addEventListener('seeked', syncVideo);
    video.addEventListener('loadedmetadata', syncVideo);
    start.onclick = () => { setPlaying(true); toggle.focus({ preventScroll: true }); reveal(); };
    frame.onclick = (e) => { if (begun && !e.target.closest('a, button')) setPlaying(!playing); };
    root.addEventListener('keydown', (e) => {
      if (e.key === 'ArrowRight') step(1);
      else if (e.key === 'ArrowLeft') step(-1);
      else if (e.key === ' ' && e.target.tagName !== 'BUTTON' && e.target.tagName !== 'INPUT') setPlaying(!playing);
      else return;
      e.preventDefault();
    });
    new ResizeObserver(draw).observe(frame);
    draw();

    /** Export hook for tools/demos/shoot.mjs: shows exactly the frame at [t] and resolves when it is painted. */
    async function seek(t) {
      // "seeked" can fire before the new frame is on screen, so wait for the frame itself when the position changes.
      // A late frame of an earlier seek can still arrive, so only a frame of the new position counts.
      const before = video.currentTime;
      let wanted = null, handle = 0;
      const painted = new Promise((r) => {
        const check = (_, frame) => {
          if (wanted !== null && Math.abs(frame.mediaTime - wanted) < 0.05) r();
          else handle = video.requestVideoFrameCallback(check);
        };
        handle = video.requestVideoFrameCallback(check);
      });
      const next = sceneAt(clamp(t, 0, total - 0.01));
      if (next.clip) wanted = clipTime(next, clamp(t, 0, total - 0.01) - next.start);
      jump(t);
      const s = sceneAt(now);
      if (s.clip) {
        const target = clipTime(s, now - s.start);
        const limit = performance.now() + 10000;
        while (video.readyState < 2 || video.seeking || Math.abs(video.currentTime - target) > 0.02) {
          if (performance.now() > limit) throw new Error('The clip did not load or seek; is its codec supported?');
          await new Promise((r) => setTimeout(r, 4));
          syncVideo();
        }
        if (Math.abs(video.currentTime - before) > 0.001) await Promise.race([painted, new Promise((r) => setTimeout(r, 5000))]);
      }
      video.cancelVideoFrameCallback(handle);
      if (s.clip) still?.getContext('2d').drawImage(video, 0, 0, SRC_W, SRC_H);
      await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)));
    }
    return { seek, total, scenes };
  }

  window.InsightDemo = { mount };
})();
