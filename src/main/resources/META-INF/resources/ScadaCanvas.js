/**
 * SVG-движок мнемосхем SCADA. Custom Element БЕЗ импортов: файл читается
 * с classpath и исполняется через executeJs.
 *
 * КРИТИЧЕСКИЕ ИСПРАВЛЕНИЯ:
 *  1. Константа стилей переименована CSS -> STYLES. Прежнее имя затеняло
 *     глобальный window.CSS, поэтому CSS.escape(sid) бросал TypeError inside
 *     _applyOne — цвет фигуры и live-подпись не применялись ВООБЩЕ,
 *     а серверная экспликация продолжала подсвечиваться.
 *  2. pointermove/up/cancel и setPointerCapture — на ХОСТЕ, который не
 *     пересоздаётся. Раньше они висели на <svg>, сносиваемом _render()
 *     прямо в pointerdown: захват терялся, перенос/растягивание срывались.
 *  3. Координаты — getScreenCTM().inverse(): учитывает viewBox, letterbox
 *     от preserveAspectRatio и zoom/pan. Наивное деление на clientWidth
 *     обнуляло малые смещения после snap.
 *  4. Рамка и маркер подложки рисуются и БЕЗ файла подложки — иначе
 *     «Растянуть» было нечем взять.
 *
 * СЕМАНТИКА ФИКСАЦИИ: locked-фигура привязана к подложке/контейнеру и
 * едет вместе с ней; незакреплённая остаётся на месте при сдвиге фона.
 */
(function () {
    if (customElements.get('scada-canvas')) return;

    const STYLES = `
    :host{display:block;width:100%;height:100%;overflow:hidden;position:relative;
          user-select:none;touch-action:none;
          --chrome:#10151c; --menu-bg:#232c37; --menu-fg:#e6edf5;
          --menu-hover:#31404f; --menu-line:#3a4756; --sel:#4aa3ff; --hl:#ffb020}
    :host([theme="light"]){--chrome:#dfe6ee; --menu-bg:#ffffff; --menu-fg:#16212c;
          --menu-hover:#e8f0fa; --menu-line:#d4dde7; --sel:#0b6e99; --hl:#d97706}
    :host{background:var(--chrome)}
    #host{width:100%;height:100%}
    svg{width:100%;height:100%;display:block;cursor:default}
    svg.panning{cursor:grabbing}
    .geo{fill:var(--fill,#90A4AE);stroke:var(--stroke,#263238);stroke-width:var(--sw,2)}
    .geo-line{fill:none}
    .geo-text{fill:var(--fill,#37474F);stroke:none;font:600 14px sans-serif}
    .lbl{fill:#10202b;font:600 12px sans-serif;text-anchor:middle;
         dominant-baseline:central;pointer-events:none}
    .live{fill:#0d47a1;font:700 13px var(--lumo-font-family-mono,monospace);
          text-anchor:middle;pointer-events:none;paint-order:stroke;
          stroke:#ffffff;stroke-width:3px;stroke-linejoin:round}
    :host([theme="dark"]) .live{fill:#7cc4ff;stroke:#0d1219}
    .grp-lbl{fill:#263238;font:700 13px sans-serif;dominant-baseline:hanging;
             pointer-events:none}
    @keyframes scada-fill-kf{0%,49.99%{fill:var(--fill)}
                             50%,100%{fill:var(--fill-alt,transparent)}}
    @keyframes scada-stroke-kf{0%,49.99%{stroke:var(--stroke)}
                               50%,100%{stroke:var(--stroke-alt,transparent)}}
    .blink-fill{animation:scada-fill-kf 1s steps(1,end) infinite;
                animation-delay:var(--scada-phase,0ms)}
    .blink-stroke{animation:scada-stroke-kf 1s steps(1,end) infinite;
                  animation-delay:var(--scada-phase,0ms)}
    .orphan{stroke-dasharray:6 4}
    .shape{cursor:pointer}
    :host(.editor) .shape.m-move{cursor:grab}
    :host(.editor.dragging) .shape.m-move{cursor:grabbing}
    :host(.editor) .shape.m-resize{cursor:default}
    :host(.editor) .shape.m-locked{cursor:default}
    .sel{fill:none;stroke:var(--sel);stroke-width:1.5;stroke-dasharray:5 4;pointer-events:none}
    .lock-badge{fill:var(--sel);font:700 11px sans-serif;pointer-events:none}
    .preview{fill:none;stroke:var(--sel);stroke-width:1;stroke-dasharray:3 3;pointer-events:none}
    .h{fill:var(--sel);stroke:#08202e;stroke-width:1}
    .h-nw,.h-se{cursor:nwse-resize}
    .h-ne,.h-sw{cursor:nesw-resize}
    .h-n,.h-s{cursor:ns-resize}
    .h-e,.h-w{cursor:ew-resize}
    @keyframes scada-hl{0%,100%{stroke-opacity:1;stroke-width:3}
                        50%{stroke-opacity:.35;stroke-width:5}}
    .hl{fill:none;stroke:var(--hl);stroke-width:3;stroke-dasharray:9 5;
        pointer-events:none;animation:scada-hl 1.1s ease-in-out infinite}
    .bg-frame{fill:none;stroke:var(--sel);stroke-width:1.5;stroke-dasharray:7 5;
              pointer-events:none;opacity:.75}
    .bg-hit{fill:transparent}
    :host(.editor) .bg-hit.m-move{cursor:grab}
    :host(.editor.dragging) .bg-hit.m-move{cursor:grabbing}
    .empty{fill:#90a4ae;font:14px sans-serif;text-anchor:middle}
    .menu{position:absolute;z-index:60;min-width:224px;padding:4px;
          background:var(--menu-bg);color:var(--menu-fg);
          border:1px solid var(--menu-line);border-radius:9px;
          box-shadow:0 14px 34px rgba(0,0,0,.42);
          font:13px/1.4 system-ui,Segoe UI,Roboto,sans-serif}
    .mi{padding:6px 10px;border-radius:6px;cursor:pointer;white-space:nowrap;
        display:flex;align-items:center;gap:8px}
    .mi:hover{background:var(--menu-hover)}
    .mi.off{opacity:.4;cursor:default}
    .mi.off:hover{background:transparent}
    .mi .dot{width:6px;height:6px;border-radius:50%;background:var(--sel);
             flex:none;opacity:0}
    .mi.on .dot{opacity:1}
    .sep{height:1px;margin:4px 2px;background:var(--menu-line)}
  `;

    const esc = s => String(s == null ? '' : s)
        .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;').replace(/'/g, '&apos;');

    /** escape для селектора: window.CSS недоступен по имени CSS (занято стилями). */
    const cssEscape = s => (window.CSS && window.CSS.escape)
        ? window.CSS.escape(String(s))
        : String(s).replace(/["\\\]\[]/g, '\\$&');

    const HANDLES = ['nw', 'n', 'ne', 'e', 'se', 's', 'sw', 'w'];

    class ScadaCanvas extends HTMLElement {

        constructor() {
            super();
            this.attachShadow({ mode: 'open' });
            this._screen = null;
            this._states = new Map();
            this._modes = new Map();
            this._bgMode = 'locked';
            this._editor = false;
            this._selected = null;
            this._highlight = null;
            this._muted = false;
            this._canPaste = false;
            this._scale = 1; this._panX = 0; this._panY = 0;
            this._drag = null; this._pan = null; this._menu = null;
            this._deferred = null;
            this._audio = null; this._nodes = null; this._sound = 'NONE';
            this._previewNodes = null;
            this.shadowRoot.innerHTML = '<style>' + STYLES + '</style><div id="host"></div>';

            // Слушатели непрерывного жеста — на стабильном предке.
            this.addEventListener('pointermove', e => this._move(e));
            this.addEventListener('pointerup', e => this._up(e));
            this.addEventListener('pointercancel', e => this._up(e));
            this.addEventListener('keydown', e => { if (e.key === 'Escape') this._closeMenu(); });
            this.addEventListener('pointerdown', e => {
                if (this._menu && !e.composedPath().includes(this._menu)) this._closeMenu();
            });
        }

        connectedCallback() {
            this.style.setProperty('--scada-phase', (-(performance.now() % 1000)) + 'ms');
            this._render();
            this._applyAll();
        }

        disconnectedCallback() {
            this._stopSound();
            this._stopPreview();
            this._closeMenu();
            if (this._audio) {
                try { this._audio.close(); } catch (e) { /* уже закрыт */ }
                this._audio = null;
            }
        }

        // ---------------- API из Java ----------------

        setScreen(dto) {
            if (this._drag || this._pan) { this._deferred = { screen: dto }; return; }
            this._applyScreen(dto);
        }

        _applyScreen(dto) {
            this._screen = dto;
            this._states.clear();
            this._scale = 1; this._panX = 0; this._panY = 0;
            this._closeMenu();
            const list = (dto && dto.shapes) || [];
            const alive = new Set(list.map(s => s.id));
            for (const id of Array.from(this._modes.keys())) {
                if (!alive.has(id)) this._modes.delete(id);
            }
            for (const s of list) {
                if (!this._modes.has(s.id)) this._modes.set(s.id, s.locked ? 'locked' : 'move');
                else if (s.locked) this._modes.set(s.id, 'locked');
            }
            this._bgMode = (dto && dto.backgroundLocked === false)
                ? (this._bgMode === 'locked' ? 'move' : this._bgMode)
                : 'locked';
            this._render();
            this._applyAll();
        }

        applyDelta(json) {
            let p;
            try { p = typeof json === 'string' ? JSON.parse(json) : json; } catch (e) { return; }
            if (!p) return;
            for (const st of (p.states || [])) {
                this._states.set(st.id, st);
                this._applyOne(st);
            }
            this._setSound(p.sound || 'NONE');
        }

        setEditorMode(on) {
            if (this._drag || this._pan) { this._deferred = { editor: !!on }; return; }
            this._editor = !!on;
            this.classList.toggle('editor', this._editor);
            this._closeMenu();
            this._render();
            this._applyAll();
        }

        setTheme(t) { this.setAttribute('theme', t === 'light' ? 'light' : 'dark'); }
        setMuted(m) { this._muted = !!m; this._setSound(this._sound); }
        setCanPaste(v) { this._canPaste = !!v; }

        /** Только слой выделения — SVG и слушатели фигур не трогаем. */
        select(id) {
            this._selected = id || null;
            this._paintSelection();
        }

        highlight(id) {
            this._highlight = id || null;
            this._paintHighlight();
        }

        /** Режим правки конкретной фигуры (сервер подтвердил locked). */
        setShapeMode(id, mode) { this._setMode(id, mode); }

        setBgMode(mode) {
            this._bgMode = mode || 'locked';
            this._paintSelection();
        }

        fit() { this._scale = 1; this._panX = 0; this._panY = 0; this._transform(); }

        unlockAudio() {
            this._ensureAudio();
            if (!this._audio) return false;
            const o = this._audio.createOscillator(), g = this._audio.createGain();
            o.frequency.value = 880; g.gain.value = 0.06;
            o.connect(g); g.connect(this._audio.destination);
            o.start(); o.stop(this._audio.currentTime + 0.08);
            this._setSound(this._sound);
            return true;
        }

        /** Прослушивание выбранного звука в инспекторе (1.6 с, независимо от mute). */
        previewSound(type) {
            this._stopPreview();
            if (!type || type === 'NONE') return true;
            if (!this._ensureAudio()) return false;
            const ctx = this._audio;
            const osc = ctx.createOscillator(), amp = ctx.createGain();
            const lfo = ctx.createOscillator(), lfoGain = ctx.createGain();
            let base = 0.06, gated = true;
            switch (type) {
                case 'SIREN_FIRE':
                    osc.type = 'sawtooth'; osc.frequency.value = 700;
                    lfo.type = 'sine'; lfo.frequency.value = 1.6; lfoGain.gain.value = 200;
                    lfo.connect(lfoGain); lfoGain.connect(osc.frequency);
                    base = 0.10; gated = false; break;
                case 'BEEP_GAS':
                    osc.type = 'square'; osc.frequency.value = 850;
                    lfo.type = 'square'; lfo.frequency.value = 2.5; lfoGain.gain.value = 0.05;
                    lfo.connect(lfoGain); lfoGain.connect(amp.gain);
                    base = 0.05; break;
                case 'BEEP_FAULT':
                    osc.type = 'triangle'; osc.frequency.value = 520;
                    lfo.type = 'square'; lfo.frequency.value = 1.4; lfoGain.gain.value = 0.05;
                    lfo.connect(lfoGain); lfoGain.connect(amp.gain);
                    base = 0.05; break;
                default:
                    osc.type = 'sine'; osc.frequency.value = 440;
                    lfo.type = 'square'; lfo.frequency.value = 1; lfoGain.gain.value = 0.04;
                    lfo.connect(lfoGain); lfoGain.connect(amp.gain);
                    base = 0.04;
            }
            amp.gain.value = base;
            osc.connect(amp); amp.connect(ctx.destination);
            const t1 = ctx.currentTime + 1.6;
            osc.start();
            if (gated) lfo.start();
            osc.stop(t1);
            if (gated) lfo.stop(t1);
            this._previewNodes = { osc, amp, lfo, lfoGain };
            return true;
        }

        _ensureAudio() {
            if (!this._audio) {
                const C = window.AudioContext || window.webkitAudioContext;
                if (!C) return false;
                this._audio = new C();
            }
            if (this._audio.state === 'suspended') {
                try { this._audio.resume(); } catch (e) { /* политика autoplay */ }
            }
            return true;
        }

        _stopPreview() {
            if (!this._previewNodes) return;
            const n = this._previewNodes;
            this._previewNodes = null;
            [n.osc, n.lfo].forEach(x => {
                try { x.stop(); } catch (e) { /* уже остановлен */ }
                try { x.disconnect(); } catch (e) { /* уже отключён */ }
            });
            try { n.amp.disconnect(); n.lfoGain.disconnect(); } catch (e) { }
        }

        // ---------------- режимы ----------------

        _mode(id) { return this._modes.get(id) || 'locked'; }

        _setMode(id, mode) {
            if (!id) return;
            this._modes.set(id, mode || 'locked');
            this._selected = id;
            const g = this._q(id);
            if (g) g.setAttribute('class', 'shape m-' + this._mode(id));
            this._paintSelection();
        }

        // ---------------- рендер ----------------

        _render() {
            const host = this.shadowRoot.getElementById('host');
            if (!host) return;
            const d = this._screen;
            if (!d) {
                host.innerHTML = '<svg id="svg"><text class="empty" x="50%" y="50%">'
                    + 'Мнемосхема не выбрана</text></svg>';
                this._bindSvg();
                return;
            }
            const shapes = (d.shapes || []).slice()
                .sort((a, b) => (a.zIndex || 0) - (b.zIndex || 0));
            const bs = d.backgroundScale || 1;
            const bx = d.backgroundX || 0, by = d.backgroundY || 0;
            host.innerHTML =
                '<svg id="svg" viewBox="0 0 ' + d.width + ' ' + d.height + '"'
                + ' preserveAspectRatio="xMidYMid meet">'
                + '<defs><pattern id="scada-hatch" width="8" height="8"'
                + ' patternUnits="userSpaceOnUse" patternTransform="rotate(45)">'
                + '<rect width="8" height="8" fill="#cfd8dc"/>'
                + '<line x1="0" y1="0" x2="0" y2="8" stroke="#78909c" stroke-width="3"/>'
                + '</pattern></defs>'
                + '<g id="viewport">'
                + '<rect id="canvas-bg" x="0" y="0" width="' + d.width + '" height="' + d.height + '"'
                + ' fill="' + esc(d.backgroundColor || '#C0C0C0') + '"></rect>'
                + '<g id="content">'
                + (d.backgroundImageUri
                    ? '<image id="bg-image" href="' + esc(d.backgroundImageUri) + '"'
                    + ' x="' + bx + '" y="' + by + '"'
                    + ' width="' + (d.width * bs) + '" height="' + (d.height * bs) + '"'
                    + ' preserveAspectRatio="none"></image>'
                    : '')
                + shapes.map(s => this._shape(s)).join('')
                + '<g id="sel-layer"></g>'
                + '<g id="hl-layer"></g>'
                + '</g></g></svg>';
            this._bindSvg();
            this._bindShapes();
            this._paintSelection();
            this._paintHighlight();
            this._transform();
        }

        _shape(s) {
            const style = '--fill:' + esc(s.defaultFill)
                + ';--stroke:' + esc(s.defaultStroke) + ';--sw:' + (s.strokeWidth || 1);
            const label = s.type === 'GROUP_BOX'
                ? (s.label ? '<text class="grp-lbl" x="' + (s.x + 8) + '" y="' + (s.y + 6) + '">'
                    + esc(s.label) + '</text>' : '')
                : (s.label && s.type !== 'TEXT'
                    ? '<text class="lbl" x="' + (s.x + s.width / 2) + '" y="'
                    + (s.y + s.height / 2) + '">' + esc(s.label) + '</text>' : '');
            const live = s.showLiveValue
                ? '<text class="live" data-live="1" x="' + (s.x + s.width / 2) + '" y="'
                + (s.y + Math.abs(s.height) + 16) + '">—</text>'
                : '';
            return '<g class="shape m-' + this._mode(s.id) + '" data-sid="' + esc(s.id)
                + '" style="' + style + '">'
                + this._geo(s) + label + live
                + '<title>' + esc(s.tooltip || s.label || s.id) + '</title></g>';
        }

        _geo(s) {
            const x = s.x, y = s.y, w = s.width, h = s.height;
            switch (s.type) {
                case 'CIRCLE':
                case 'ELLIPSE':
                    return '<ellipse class="geo" cx="' + (x + w / 2) + '" cy="' + (y + h / 2)
                        + '" rx="' + Math.abs(w / 2) + '" ry="' + Math.abs(h / 2) + '"></ellipse>';
                case 'POLYGON':
                    return '<polygon class="geo" points="' + esc(s.points || '') + '"></polygon>';
                case 'POLYLINE':
                    return '<polyline class="geo geo-line" points="' + esc(s.points || '') + '"></polyline>';
                case 'LINE':
                    return '<line class="geo geo-line" x1="' + x + '" y1="' + y
                        + '" x2="' + (x + w) + '" y2="' + (y + h) + '"></line>';
                case 'ARC':
                    return '<path class="geo geo-line" d="M ' + x + ' ' + (y + h)
                        + ' A ' + Math.abs(w / 2) + ' ' + Math.abs(h) + ' 0 0 1 '
                        + (x + w) + ' ' + (y + h) + '"></path>';
                case 'TEXT':
                    return '<text class="geo-text" x="' + x + '" y="' + (y + 14) + '">'
                        + esc(s.label || '') + '</text>';
                default:
                    return '<rect class="geo" x="' + x + '" y="' + y + '" width="' + Math.abs(w)
                        + '" height="' + Math.abs(h) + '" rx="' + (s.type === 'GROUP_BOX' ? 6 : 2) + '"></rect>';
            }
        }

        /**
         * Слой выделения: рамка/маркер подложки + рамка/хэндлы фигуры.
         * Перерисовывается точечно, SVG и слушатели фигур переживают.
         */
        _paintSelection() {
            const layer = this.shadowRoot.getElementById('sel-layer');
            if (!layer) return;
            const d = this._screen;
            let out = '';
            if (this._editor && d && this._bgMode !== 'locked') {
                const bs = d.backgroundScale || 1;
                const bx = d.backgroundX || 0, by = d.backgroundY || 0;
                const bw = d.width * bs, bh = d.height * bs;
                // Прозрачная.hit-область: «Переместить» работает и без файла подложки.
                out += '<rect class="bg-hit m-' + this._bgMode + '" data-bghit="1"'
                    + ' x="' + bx + '" y="' + by + '" width="' + bw + '" height="' + bh + '"></rect>'
                    + '<rect class="bg-frame" x="' + bx + '" y="' + by
                    + '" width="' + bw + '" height="' + bh + '"></rect>';
                if (this._bgMode === 'resize') {
                    for (const dir of ['nw', 'ne', 'sw', 'se']) {
                        const p = this._handlePos({ x: bx, y: by, w: bw, h: bh }, dir);
                        out += '<rect class="h h-' + dir + '" data-bgdir="' + dir + '"'
                            + ' x="' + (p.x - 6) + '" y="' + (p.y - 6) + '" width="12" height="12"></rect>';
                    }
                }
            }
            if (this._editor && this._selected) {
                const s = this._shapeById(this._selected);
                if (s) {
                    const b = this._bounds(s);
                    out += '<rect class="sel" x="' + (b.x - 3) + '" y="' + (b.y - 3)
                        + '" width="' + (b.w + 6) + '" height="' + (b.h + 6) + '"></rect>';
                    const mode = this._mode(s.id);
                    if (mode === 'resize') {
                        for (const dir of HANDLES) {
                            const p = this._handlePos(b, dir);
                            out += '<rect class="h h-' + dir + '" data-dir="' + dir + '" x="' + (p.x - 5)
                                + '" y="' + (p.y - 5) + '" width="10" height="10"></rect>';
                        }
                    } else if (mode === 'locked') {
                        out += '<text class="lock-badge" x="' + (b.x + 2) + '" y="' + (b.y - 6) + '">'
                            + '🔒 привязана к подложке</text>';
                    }
                }
            }
            layer.innerHTML = out;
            this._bindHandles();
        }

        _paintHighlight() {
            const layer = this.shadowRoot.getElementById('hl-layer');
            if (!layer) return;
            const s = this._highlight ? this._shapeById(this._highlight) : null;
            if (!s) { layer.innerHTML = ''; return; }
            const b = this._bounds(s);
            layer.innerHTML = '<rect class="hl" x="' + (b.x - 10) + '" y="' + (b.y - 10)
                + '" width="' + (b.w + 20) + '" height="' + (b.h + 20) + '" rx="6"></rect>';
        }

        _bounds(s) {
            return { x: Math.min(s.x, s.x + s.width), y: Math.min(s.y, s.y + s.height),
                w: Math.abs(s.width), h: Math.abs(s.height) };
        }

        _handlePos(b, dir) {
            const cx = b.x + b.w / 2, cy = b.y + b.h / 2;
            const l = b.x, r = b.x + b.w, t = b.y, bt = b.y + b.h;
            switch (dir) {
                case 'nw': return { x: l, y: t };
                case 'n':  return { x: cx, y: t };
                case 'ne': return { x: r, y: t };
                case 'e':  return { x: r, y: cy };
                case 'se': return { x: r, y: bt };
                case 's':  return { x: cx, y: bt };
                case 'sw': return { x: l, y: bt };
                default:   return { x: l, y: cy };
            }
        }

        _shapeById(id) {
            return ((this._screen && this._screen.shapes) || []).find(x => x.id === id) || null;
        }

        _q(sid) {
            return this.shadowRoot.querySelector('g[data-sid="' + cssEscape(sid) + '"]');
        }

        _applyAll() { for (const st of this._states.values()) this._applyOne(st); }

        _applyOne(st) {
            const g = this._q(st.id);
            if (!g) return;
            const geo = g.querySelector('.geo, .geo-text');
            if (geo) {
                geo.style.setProperty('--fill', st.orphan ? 'url(#scada-hatch)' : st.fillColor);
                geo.style.setProperty('--stroke', st.strokeColor);
                geo.style.setProperty('--fill-alt', st.fillAltColor || 'transparent');
                geo.style.setProperty('--stroke-alt', st.strokeAltColor || 'transparent');
                geo.classList.toggle('blink-fill', !st.orphan && !!st.fillBlink);
                geo.classList.toggle('blink-stroke', !st.orphan && !!st.strokeBlink);
                geo.classList.toggle('orphan', !!st.orphan);
            }
            const live = g.querySelector('text[data-live]');
            if (live) live.textContent = st.liveText == null ? '—' : st.liveText;
            const title = g.querySelector('title');
            if (title && st.orphanReason) title.textContent = st.orphanReason;
        }

        // ---------------- ввод ----------------

        _bindSvg() {
            const svg = this.shadowRoot.getElementById('svg');
            if (!svg) return;
            svg.addEventListener('pointerdown', e => this._bgDown(e));
            svg.addEventListener('wheel', e => this._wheel(e), { passive: false });
            svg.addEventListener('contextmenu', e => this._context(e));
        }

        _bindShapes() {
            this.shadowRoot.querySelectorAll('g.shape').forEach(g => {
                const s = this._shapeById(g.getAttribute('data-sid'));
                if (s) g.addEventListener('pointerdown', e => this._shapeDown(e, s));
            });
        }

        _bindHandles() {
            this.shadowRoot.querySelectorAll('rect[data-dir]').forEach(h => {
                const s = this._shapeById(this._selected);
                if (s) {
                    h.addEventListener('pointerdown',
                        e => this._handleDown(e, s, h.getAttribute('data-dir')));
                }
            });
            this.shadowRoot.querySelectorAll('rect[data-bgdir]').forEach(h => {
                h.addEventListener('pointerdown', e => this._bgHandleDown(e, h.getAttribute('data-bgdir')));
            });
            const hit = this.shadowRoot.querySelector('rect[data-bghit]');
            if (hit) hit.addEventListener('pointerdown', e => this._bgHitDown(e));
        }

        /** Точка в системе координат #viewport (где живут фигуры и подложка). */
        _units(e) { return this._map(e, this.shadowRoot.getElementById('viewport')); }

        /** Точка в координатах viewBox — для панорамирования. */
        _svgUnits(e) { return this._map(e, this.shadowRoot.getElementById('svg')); }

        _map(e, el) {
            const svg = this.shadowRoot.getElementById('svg');
            if (!svg || !el) return { x: 0, y: 0 };
            const m = el.getScreenCTM();
            if (m) {
                const p = new DOMPoint(e.clientX, e.clientY).matrixTransform(m.inverse());
                return { x: p.x, y: p.y };
            }
            const r = svg.getBoundingClientRect(), d = this._screen || { width: 1, height: 1 };
            return { x: (e.clientX - r.left) / Math.max(1, r.width) * d.width,
                y: (e.clientY - r.top) / Math.max(1, r.height) * d.height };
        }

        _transform() {
            const vp = this.shadowRoot.getElementById('viewport');
            if (vp) vp.setAttribute('transform',
                'translate(' + this._panX + ' ' + this._panY + ') scale(' + this._scale + ')');
        }

        _wheel(e) {
            e.preventDefault();
            this._scale = Math.max(0.2, Math.min(6, this._scale * (e.deltaY > 0 ? 0.9 : 1.1)));
            this._transform();
        }

        _bgDown(e) {
            if (e.button === 2) return;
            this._closeMenu();
            if (e.target.closest('g.shape') || e.target.closest('rect[data-dir]')
                || e.target.closest('rect[data-bgdir]') || e.target.closest('rect[data-bghit]')) return;
            this._pan = { p: this._svgUnits(e), x: this._panX, y: this._panY };
            this.shadowRoot.getElementById('svg').classList.add('panning');
            this._capture(e);
        }

        _bgHitDown(e) {
            if (e.button === 2 || !this._editor || this._bgMode !== 'move') return;
            e.stopPropagation();
            e.preventDefault();
            this._closeMenu();
            this._drag = { mode: 'bg-move', p: this._units(e) };
            this.classList.add('dragging');
            this._capture(e);
        }

        _bgHandleDown(e, dir) {
            if (e.button === 2) return;
            e.stopPropagation();
            e.preventDefault();
            this._closeMenu();
            this._drag = { mode: 'bg-resize', p: this._units(e), dir: dir,
                start: this._screen.backgroundScale || 1 };
            this.classList.add('dragging');
            this._capture(e);
        }

        _shapeDown(e, s) {
            if (e.button === 2) return;
            this._closeMenu();
            if (!this._editor) {
                this.highlight(s.id);
                if (s.navigateToScreenCode) {
                    this._emit('screen-navigate', { code: s.navigateToScreenCode });
                } else {
                    this._emit('shape-click', { id: s.id });
                }
                return;
            }
            e.stopPropagation();
            e.preventDefault();
            this._selected = s.id;
            this._emit('shape-selected', { id: s.id });
            if (this._mode(s.id) === 'move') {
                this._drag = { s: s, p: this._units(e), mode: 'move' };
                this.classList.add('dragging');
                this._capture(e);
            }
            // БЕЗ _render(): снос SVG убивал захват указателя и цель pointerdown.
            this._paintSelection();
        }

        _handleDown(e, s, dir) {
            if (e.button === 2) return;
            e.stopPropagation();
            e.preventDefault();
            this._closeMenu();
            this._drag = { s: s, p: this._units(e), mode: 'resize', dir: dir };
            this.classList.add('dragging');
            this._capture(e);
        }

        /** Захват на ХОСТЕ: он не пересоздаётся, жест не срывается. */
        _capture(e) {
            if (e.pointerId != null) {
                try { this.setPointerCapture(e.pointerId); } catch (err) { /* не критично */ }
            }
        }

        _move(e) {
            if (this._pan) {
                const p = this._svgUnits(e);
                this._panX = this._pan.x + (p.x - this._pan.p.x);
                this._panY = this._pan.y + (p.y - this._pan.p.y);
                this._transform();
                return;
            }
            if (!this._drag) return;
            e.preventDefault();
            const p = this._units(e);
            const snap = v => Math.round(v / 10) * 10;
            const dx = snap(p.x - this._drag.p.x), dy = snap(p.y - this._drag.p.y);
            const d = this._screen;

            if (this._drag.mode === 'bg-move') {
                const c = this.shadowRoot.getElementById('content');
                if (c) c.setAttribute('transform', 'translate(' + dx + ' ' + dy + ')');
                this._drag.result = { dx: dx, dy: dy };
                return;
            }
            if (this._drag.mode === 'bg-resize') {
                const dir = this._drag.dir || 'se';
                const sign = (dir.indexOf('w') >= 0 || dir.indexOf('n') >= 0) ? -1 : 1;
                const delta = (Math.abs(dx) >= Math.abs(dy) ? dx : dy) * sign;
                const next = Math.max(0.2, Math.min(6, this._drag.start + delta / d.width));
                const rounded = Math.round(next * 100) / 100;
                this._drag.result = { scale: rounded };
                const img = this.shadowRoot.getElementById('bg-image');
                if (img) {
                    img.setAttribute('width', d.width * rounded);
                    img.setAttribute('height', d.height * rounded);
                }
                this._preview({ x: d.backgroundX || 0, y: d.backgroundY || 0,
                    width: d.width * rounded, height: d.height * rounded });
                return;
            }
            const s = this._drag.s;
            if (this._drag.mode === 'move') {
                const g = this._q(s.id);
                if (g) g.setAttribute('transform', 'translate(' + dx + ' ' + dy + ')');
                this._drag.result = { x: s.x + dx, y: s.y + dy, width: s.width, height: s.height };
                return;
            }
            const dir = this._drag.dir;
            let x = s.x, y = s.y, w = s.width, h = s.height;
            if (dir.indexOf('e') >= 0) w = Math.max(10, s.width + dx);
            if (dir.indexOf('s') >= 0) h = Math.max(10, s.height + dy);
            if (dir.indexOf('w') >= 0) { const nw = Math.max(10, s.width - dx); x = s.x + s.width - nw; w = nw; }
            if (dir.indexOf('n') >= 0) { const nh = Math.max(10, s.height - dy); y = s.y + s.height - nh; h = nh; }
            this._drag.result = { x: x, y: y, width: w, height: h };
            this._preview(this._drag.result);
        }

        _preview(r) {
            const c = this.shadowRoot.getElementById('content');
            if (!c) return;
            let el = this.shadowRoot.getElementById('preview');
            if (!el) {
                el = document.createElementNS('http://www.w3.org/2000/svg', 'rect');
                el.setAttribute('id', 'preview');
                el.setAttribute('class', 'preview');
                c.appendChild(el);
            }
            el.setAttribute('x', r.x); el.setAttribute('y', r.y);
            el.setAttribute('width', Math.abs(r.width)); el.setAttribute('height', Math.abs(r.height));
        }

        _up(e) {
            const svg = this.shadowRoot.getElementById('svg');
            if (svg) svg.classList.remove('panning');
            if (e && e.pointerId != null) {
                try { this.releasePointerCapture(e.pointerId); } catch (err) { /* уже снят */ }
            }
            this.classList.remove('dragging');
            this._pan = null;
            const pv = this.shadowRoot.getElementById('preview');
            if (pv) pv.remove();
            const drag = this._drag;
            this._drag = null;

            if (drag && drag.result) {
                const d = this._screen;
                if (drag.mode === 'bg-move') {
                    const c = this.shadowRoot.getElementById('content');
                    if (c) c.removeAttribute('transform');
                    if (drag.result.dx !== 0 || drag.result.dy !== 0) {
                        d.backgroundX = (d.backgroundX || 0) + drag.result.dx;
                        d.backgroundY = (d.backgroundY || 0) + drag.result.dy;
                        // Привязаны к подложке только зафиксированные фигуры.
                        for (const s of (d.shapes || [])) {
                            if (s.locked) { s.x += drag.result.dx; s.y += drag.result.dy; }
                        }
                        this._render(); this._applyAll();
                        this._emit('bg-moved', drag.result);
                    } else { this._paintSelection(); }
                } else if (drag.mode === 'bg-resize') {
                    d.backgroundScale = drag.result.scale;
                    this._render(); this._applyAll();
                    this._emit('bg-resized', drag.result);
                } else {
                    const s = this._shapeById(drag.s.id);
                    if (s) {
                        s.x = drag.result.x; s.y = drag.result.y;
                        s.width = drag.result.width; s.height = drag.result.height;
                    }
                    this._render(); this._applyAll();
                    this._emit('shape-moved', Object.assign({ id: drag.s.id }, drag.result));
                }
            }

            const def = this._deferred;
            this._deferred = null;
            if (def) {
                if (def.screen) this._applyScreen(def.screen);
                if (def.editor !== undefined) this.setEditorMode(def.editor);
            }
        }

        // ---------------- контекстные меню ----------------

        _context(e) {
            e.preventDefault();
            const g = e.target.closest('g.shape');
            if (g) {
                const s = this._shapeById(g.getAttribute('data-sid'));
                if (s) { this._shapeMenu(s, e.clientX, e.clientY); return; }
            }
            this._bgMenu(e.clientX, e.clientY);
        }

        _modeItems(current, emit) {
            const mk = (mode, label) => ({ label: label, on: current === mode, run: () => emit(mode) });
            return [mk('move', 'Переместить'), mk('resize', 'Растянуть'),
                mk('locked', 'Фиксировать (привязать)')];
        }

        _shapeMenu(s, x, y) {
            const items = [];
            if (this._editor) {
                for (const it of this._modeItems(this._mode(s.id), mode => {
                    this._setMode(s.id, mode);
                    this._emit('shape-action', { id: s.id, action: mode });
                })) items.push(it);
                items.push({ sep: true });
                items.push({ label: 'Дублировать (copy_)',
                    run: () => this._emit('shape-action', { id: s.id, action: 'duplicate' }) });
                items.push({ label: 'Вырезать',
                    run: () => this._emit('shape-action', { id: s.id, action: 'cut' }) });
                items.push({ label: 'Свойства…',
                    run: () => this._emit('shape-action', { id: s.id, action: 'properties' }) });
                items.push({ sep: true });
            }
            items.push({ label: 'Тренд позиции (live)',
                run: () => this._emit('shape-action', { id: s.id, action: 'trend' }) });
            items.push({ label: 'История позиции (архив)',
                run: () => this._emit('shape-action', { id: s.id, action: 'history' }) });
            items.push({ label: 'Найти на схеме',
                run: () => { this.highlight(s.id); this._emit('shape-click', { id: s.id }); } });
            if (s.navigateToScreenCode) {
                items.push({ sep: true });
                items.push({ label: 'Перейти: ' + s.navigateToScreenCode,
                    run: () => this._emit('screen-navigate', { code: s.navigateToScreenCode }) });
            }
            this._showMenu(items, x, y);
        }

        _bgMenu(x, y) {
            if (!this._editor) { this._closeMenu(); return; }
            const d = this._screen || {};
            const items = [];
            for (const it of this._modeItems(this._bgMode, mode => {
                this._bgMode = mode;
                this._paintSelection();
                this._emit('bg-action', { action: mode });
            })) items.push(it);
            items.push({ sep: true });
            items.push({ label: 'Установить подложку…',
                run: () => this._emit('bg-action', { action: 'set' }) });
            items.push({ label: 'Удалить подложку', enabled: !!d.backgroundImageUri,
                run: () => this._emit('bg-action', { action: 'delete' }) });
            items.push({ label: 'Цвет подложки…',
                run: () => this._emit('bg-action', { action: 'color' }) });
            items.push({ sep: true });
            items.push({ label: 'Вставить фигуру', enabled: this._canPaste,
                run: () => this._emit('bg-action', { action: 'paste' }) });
            this._showMenu(items, x, y);
        }

        _showMenu(items, cx, cy) {
            this._closeMenu();
            const r = this.getBoundingClientRect();
            const m = document.createElement('div');
            m.className = 'menu';
            m.style.left = Math.max(0, cx - r.left) + 'px';
            m.style.top = Math.max(0, cy - r.top) + 'px';
            for (const it of items) {
                if (it.sep) {
                    const s = document.createElement('div');
                    s.className = 'sep';
                    m.appendChild(s);
                    continue;
                }
                const b = document.createElement('div');
                b.className = 'mi' + (it.enabled === false ? ' off' : '') + (it.on ? ' on' : '');
                const dot = document.createElement('span');
                dot.className = 'dot';
                const tx = document.createElement('span');
                tx.textContent = it.label;
                b.appendChild(dot);
                b.appendChild(tx);
                if (it.enabled !== false) {
                    b.addEventListener('click', ev => {
                        ev.stopPropagation();
                        this._closeMenu();
                        it.run();
                    });
                }
                m.appendChild(b);
            }
            this.shadowRoot.appendChild(m);
            this._menu = m;
            const mb = m.getBoundingClientRect();
            if (mb.right > r.right) m.style.left = Math.max(0, cx - r.left - mb.width) + 'px';
            if (mb.bottom > r.bottom) m.style.top = Math.max(0, cy - r.top - mb.height) + 'px';
        }

        _closeMenu() {
            if (this._menu) { this._menu.remove(); this._menu = null; }
        }

        _emit(name, detail) {
            this.dispatchEvent(new CustomEvent(name, { detail: detail }));
        }

        // ---------------- звук ----------------

        _setSound(type) {
            this._sound = type || 'NONE';
            if (this._muted || this._sound === 'NONE' || !this._audio
                || this._audio.state !== 'running') { this._stopSound(); return; }
            if (this._nodes && this._nodes.type === this._sound) return;
            this._stopSound();
            const ctx = this._audio;
            const osc = ctx.createOscillator(), amp = ctx.createGain();
            const lfo = ctx.createOscillator(), lfoGain = ctx.createGain();
            let base = 0.05, gated = true;
            switch (this._sound) {
                case 'SIREN_FIRE':
                    osc.type = 'sawtooth'; osc.frequency.value = 700;
                    lfo.type = 'sine'; lfo.frequency.value = 1.6; lfoGain.gain.value = 200;
                    lfo.connect(lfoGain); lfoGain.connect(osc.frequency);
                    base = 0.10; gated = false; break;
                case 'BEEP_GAS':
                    osc.type = 'square'; osc.frequency.value = 850;
                    lfo.type = 'square'; lfo.frequency.value = 2.5; lfoGain.gain.value = 0.05;
                    lfo.connect(lfoGain); lfoGain.connect(amp.gain);
                    base = 0.05; break;
                default:
                    osc.type = 'sine'; osc.frequency.value = 440;
                    lfo.type = 'square'; lfo.frequency.value = 1; lfoGain.gain.value = 0.04;
                    lfo.connect(lfoGain); lfoGain.connect(amp.gain);
                    base = 0.04;
            }
            amp.gain.value = base;
            osc.connect(amp); amp.connect(ctx.destination);
            osc.start();
            if (gated) lfo.start();
            this._nodes = { type: this._sound, osc, amp, lfo, lfoGain };
        }

        _stopSound() {
            if (!this._nodes) return;
            [this._nodes.osc, this._nodes.lfo].forEach(n => {
                try { n.stop(); } catch (e) { /* уже остановлен */ }
                try { n.disconnect(); } catch (e) { /* уже отключён */ }
            });
            try { this._nodes.amp.disconnect(); this._nodes.lfoGain.disconnect(); } catch (e) { }
            this._nodes = null;
        }
    }

    customElements.define('scada-canvas', ScadaCanvas);
})();