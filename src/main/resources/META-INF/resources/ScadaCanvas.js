/**
 * SVG-движок мнемосхем SCADA. Custom Element БЕЗ импортов: файл читается
 * с classpath и исполняется через executeJs (Vite его не видит).
 *
 * Инварианты:
 *  F1  blink-класс на ГЕОМЕТРИИ, не на <g>: presentation-атрибут fill у потомка
 *      перекрывает наследование. fill задан CSS-правилом .geo.
 *  F2  звук — из payload.sound (агрегат сервера по всем фигурам).
 *  F5  подложка — <image href="data:...">: SVG внутри image не исполняет скрипты.
 *  D4  общая фаза мигания: --scada-phase от performance.now().
 *
 * Редактор:
 *  - locked-фигура: без хэндлов и переноса, курсор default;
 *  - unlocked: 8 хэндлов с *-resize, центр — move / crosshair при переносе;
 *  - подложка unlocked: тянется ВМЕСТЕ со всеми фигурами (группа #content);
 *  - ПКМ: меню фигуры (в т.ч. тренд/история — доступны и наблюдателю)
 *    и меню подложки (только в конструкторе).
 *
 * Тема меняет только хром (фон холста, меню). Цвета фигур и тревог НЕ трогает —
 * ISA-101: насыщенный цвет закреплён за отклонениями.
 */
(function () {
    if (customElements.get('scada-canvas')) return;

    const CSS = `
    :host{display:block;width:100%;height:100%;overflow:hidden;position:relative;
          user-select:none;
          --chrome:#20262e; --menu-bg:#2b333d; --menu-fg:#eceff1;
          --menu-hover:#37424f; --menu-line:#3d4854; --sel:#00e5ff}
    :host([theme="light"]){--chrome:#dfe6ee; --menu-bg:#ffffff; --menu-fg:#16212c;
          --menu-hover:#e8f0fa; --menu-line:#d4dde7; --sel:#0b6e99}
    :host{background:var(--chrome)}
    #host{width:100%;height:100%}
    svg{width:100%;height:100%;display:block;cursor:grab}
    svg.panning{cursor:grabbing}
    :host(.dragging) svg{cursor:crosshair}
    .geo{fill:var(--fill,#90A4AE);stroke:var(--stroke,#263238);stroke-width:var(--sw,2)}
    .geo-line{fill:none}
    .geo-text{fill:var(--fill,#37474F);stroke:none;font:600 14px sans-serif}
    .lbl{fill:#10202b;font:600 12px sans-serif;text-anchor:middle;
         dominant-baseline:central;pointer-events:none}
    .live{fill:#0d47a1;font:700 12px monospace;text-anchor:middle;pointer-events:none}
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
    :host(.editor) .shape.free{cursor:move}
    :host(.editor) .shape.locked{cursor:default}
    .sel{fill:none;stroke:var(--sel);stroke-width:1.5;stroke-dasharray:5 4;pointer-events:none}
    .preview{fill:none;stroke:var(--sel);stroke-width:1;stroke-dasharray:3 3;pointer-events:none}
    .h{fill:var(--sel);stroke:#00363d;stroke-width:1}
    .h-nw,.h-se{cursor:nwse-resize}
    .h-ne,.h-sw{cursor:nesw-resize}
    .h-n,.h-s{cursor:ns-resize}
    .h-e,.h-w{cursor:ew-resize}
    .empty{fill:#90a4ae;font:14px sans-serif;text-anchor:middle}
    .menu{position:absolute;z-index:50;min-width:210px;padding:4px;
          background:var(--menu-bg);color:var(--menu-fg);
          border:1px solid var(--menu-line);border-radius:8px;
          box-shadow:0 12px 30px rgba(0,0,0,.35);
          font:13px/1.4 system-ui,Segoe UI,Roboto,sans-serif}
    .mi{padding:6px 10px;border-radius:5px;cursor:pointer;white-space:nowrap}
    .mi:hover{background:var(--menu-hover)}
    .mi.off{opacity:.4;cursor:default}
    .mi.off:hover{background:transparent}
    .sep{height:1px;margin:4px 2px;background:var(--menu-line)}
  `;

    const esc = s => String(s == null ? '' : s)
        .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;').replace(/'/g, '&apos;');

    const HANDLES = ['nw', 'n', 'ne', 'e', 'se', 's', 'sw', 'w'];

    class ScadaCanvas extends HTMLElement {

        constructor() {
            super();
            this.attachShadow({ mode: 'open' });
            this._screen = null;
            this._states = new Map();
            this._editor = false;
            this._selected = null;
            this._muted = false;
            this._canPaste = false;
            this._scale = 1; this._panX = 0; this._panY = 0;
            this._drag = null; this._pan = null; this._menu = null;
            this._audio = null; this._nodes = null; this._sound = 'NONE';
            this.shadowRoot.innerHTML = '<style>' + CSS + '</style><div id="host"></div>';
            this.addEventListener('pointerdown', e => {
                if (this._menu && !e.composedPath().includes(this._menu)) this._closeMenu();
            });
            this.addEventListener('keydown', e => { if (e.key === 'Escape') this._closeMenu(); });
        }

        connectedCallback() {
            this.style.setProperty('--scada-phase', (-(performance.now() % 1000)) + 'ms');
            this._render();
            this._applyAll();
        }

        disconnectedCallback() {
            this._stopSound();
            this._closeMenu();
            if (this._audio) {
                try { this._audio.close(); } catch (e) { /* уже закрыт */ }
                this._audio = null;
            }
        }

        // ---------------- API из Java ----------------

        setScreen(dto) {
            this._screen = dto;
            this._states.clear();
            this._scale = 1; this._panX = 0; this._panY = 0;
            this._closeMenu();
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
            this._editor = !!on;
            this.classList.toggle('editor', this._editor);
            this._closeMenu();
            this._render();
            this._applyAll();
        }

        setMuted(m) { this._muted = !!m; this._setSound(this._sound); }
        setCanPaste(v) { this._canPaste = !!v; }
        setTheme(t) { this.setAttribute('theme', t === 'light' ? 'light' : 'dark'); }
        select(id) { this._selected = id || null; this._render(); this._applyAll(); }

        fit() { this._scale = 1; this._panX = 0; this._panY = 0; this._transform(); }

        unlockAudio() {
            if (!this._audio) {
                const C = window.AudioContext || window.webkitAudioContext;
                if (!C) return false;
                this._audio = new C();
            }
            if (this._audio.state === 'suspended') this._audio.resume();
            const o = this._audio.createOscillator(), g = this._audio.createGain();
            o.frequency.value = 880; g.gain.value = 0.06;
            o.connect(g); g.connect(this._audio.destination);
            o.start(); o.stop(this._audio.currentTime + 0.08);
            this._setSound(this._sound);
            return true;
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
                + '<g id="content" transform="translate(' + bx + ' ' + by + ')">'
                + (d.backgroundImageUri
                    ? '<image href="' + esc(d.backgroundImageUri) + '" x="0" y="0"'
                    + ' width="' + d.width + '" height="' + d.height + '"'
                    + ' preserveAspectRatio="none"></image>'
                    : '')
                + shapes.map(s => this._shape(s)).join('')
                + (this._editor && this._selected ? this._selection() : '')
                + '</g></g></svg>';
            this._bindSvg();
            this._bindShapes();
            this._transform();
        }

        _shape(s) {
            const style = '--fill:' + esc(s.defaultFill)
                + ';--stroke:' + esc(s.defaultStroke) + ';--sw:' + (s.strokeWidth || 1);
            const label = s.type === 'GROUP_BOX'
                ? (s.label ? '<text class="grp-lbl" x="' + (s.x + 8) + '" y="' + (s.y + 6) + '">'
                    + esc(s.label) + '</text>' : '')
                : (s.label ? '<text class="lbl" x="' + (s.x + s.width / 2) + '" y="'
                    + (s.y + s.height / 2) + '">' + esc(s.label) + '</text>' : '');
            const live = s.showLiveValue
                ? '<text class="live" data-live="1" x="' + (s.x + s.width / 2) + '" y="'
                + (s.y + s.height + 14) + '"></text>'
                : '';
            const cls = 'shape ' + (s.locked ? 'locked' : 'free');
            return '<g class="' + cls + '" data-sid="' + esc(s.id) + '" style="' + style + '">'
                + this._geo(s) + label + live
                + '<title>' + esc(s.tooltip || s.label || s.id) + '</title></g>';
        }

        _geo(s) {
            switch (s.type) {
                case 'CIRCLE':
                case 'ELLIPSE':
                    return '<ellipse class="geo" cx="' + (s.x + s.width / 2) + '" cy="'
                        + (s.y + s.height / 2) + '" rx="' + (s.width / 2) + '" ry="'
                        + (s.height / 2) + '"></ellipse>';
                case 'POLYGON':
                    return '<polygon class="geo" points="' + esc(s.points || '') + '"></polygon>';
                case 'POLYLINE':
                case 'LINE':
                    return '<polyline class="geo geo-line" points="' + esc(s.points || '') + '"></polyline>';
                case 'TEXT':
                    return '<text class="geo-text" x="' + s.x + '" y="' + (s.y + 14) + '">'
                        + esc(s.label || '') + '</text>';
                default:
                    return '<rect class="geo" x="' + s.x + '" y="' + s.y + '" width="' + s.width
                        + '" height="' + s.height + '" rx="' + (s.type === 'GROUP_BOX' ? 6 : 2) + '"></rect>';
            }
        }

        /** Рамка выделения + 8 хэндлов (только для незафиксированной фигуры). */
        _selection() {
            const s = this._shapeById(this._selected);
            if (!s) return '';
            let out = '<rect class="sel" x="' + (s.x - 3) + '" y="' + (s.y - 3) + '" width="'
                + (s.width + 6) + '" height="' + (s.height + 6) + '"></rect>';
            if (s.locked) return out;
            for (const dir of HANDLES) {
                const p = this._handlePos(s, dir);
                out += '<rect class="h h-' + dir + '" data-dir="' + dir + '" x="' + (p.x - 5)
                    + '" y="' + (p.y - 5) + '" width="10" height="10"></rect>';
            }
            return out;
        }

        _handlePos(s, dir) {
            const cx = s.x + s.width / 2, cy = s.y + s.height / 2;
            const l = s.x, r = s.x + s.width, t = s.y, b = s.y + s.height;
            switch (dir) {
                case 'nw': return { x: l, y: t };
                case 'n':  return { x: cx, y: t };
                case 'ne': return { x: r, y: t };
                case 'e':  return { x: r, y: cy };
                case 'se': return { x: r, y: b };
                case 's':  return { x: cx, y: b };
                case 'sw': return { x: l, y: b };
                default:   return { x: l, y: cy };
            }
        }

        _shapeById(id) {
            return ((this._screen && this._screen.shapes) || []).find(x => x.id === id) || null;
        }

        _q(sid) {
            return this.shadowRoot.querySelector('g[data-sid="' + CSS.escape(sid) + '"]');
        }

        _applyAll() { for (const st of this._states.values()) this._applyOne(st); }

        _applyOne(st) {
            const g = this._q(st.id);
            if (!g) return;
            const geo = g.querySelector('.geo, .geo-text');
            if (geo) {
                geo.style.setProperty('--fill', st.orphan ? 'url(#scada-hatch)' : st.fillColor);
                geo.style.setProperty('--stroke', st.strokeColor);
                if (st.fillAltColor) geo.style.setProperty('--fill-alt', st.fillAltColor);
                if (st.strokeAltColor) geo.style.setProperty('--stroke-alt', st.strokeAltColor);
                geo.classList.toggle('blink-fill', !st.orphan && !!st.fillBlink);
                geo.classList.toggle('blink-stroke', !st.orphan && !!st.strokeBlink);
                geo.classList.toggle('orphan', !!st.orphan);
            }
            const live = g.querySelector('text[data-live]');
            if (live) live.textContent = st.liveText == null ? '' : st.liveText;
            const title = g.querySelector('title');
            if (title && st.orphanReason) title.textContent = st.orphanReason;
        }

        // ---------------- ввод ----------------

        _bindSvg() {
            const svg = this.shadowRoot.getElementById('svg');
            if (!svg) return;
            svg.addEventListener('pointerdown', e => this._bgDown(e));
            svg.addEventListener('pointermove', e => this._move(e));
            svg.addEventListener('pointerup', () => this._up());
            svg.addEventListener('pointercancel', () => this._up());
            svg.addEventListener('pointerleave', () => this._up());
            svg.addEventListener('wheel', e => this._wheel(e), { passive: false });
            svg.addEventListener('contextmenu', e => this._context(e));
        }

        _bindShapes() {
            this.shadowRoot.querySelectorAll('g.shape').forEach(g => {
                const s = this._shapeById(g.getAttribute('data-sid'));
                if (s) g.addEventListener('pointerdown', e => this._shapeDown(e, s));
            });
            this.shadowRoot.querySelectorAll('rect[data-dir]').forEach(h => {
                const s = this._shapeById(this._selected);
                if (s) {
                    h.addEventListener('pointerdown',
                        e => this._handleDown(e, s, h.getAttribute('data-dir')));
                }
            });
        }

        _units(e) {
            const svg = this.shadowRoot.getElementById('svg');
            const r = svg.getBoundingClientRect(), d = this._screen;
            return { x: (e.clientX - r.left) / r.width * d.width,
                y: (e.clientY - r.top) / r.height * d.height };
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
            if (e.button === 2) return;                 // ПКМ — только меню
            this._closeMenu();
            if (e.target.closest('g.shape') || e.target.closest('rect[data-dir]')) return;
            const d = this._screen;
            if (this._editor && d && d.backgroundLocked === false) {
                // Подложка свободна: тянем чертёж вместе со всеми фигурами
                this._drag = { mode: 'bg', p: this._units(e) };
                this.classList.add('dragging');
                return;
            }
            this._pan = { p: this._units(e), x: this._panX, y: this._panY };
            this.shadowRoot.getElementById('svg').classList.add('panning');
        }

        _shapeDown(e, s) {
            if (e.button === 2) return;
            this._closeMenu();
            if (!this._editor) {
                if (s.navigateToScreenCode) {
                    this._emit('screen-navigate', { code: s.navigateToScreenCode });
                } else {
                    this._emit('shape-click', { id: s.id });
                }
                return;
            }
            e.stopPropagation();
            this._selected = s.id;
            this._emit('shape-selected', { id: s.id });
            if (!s.locked) {
                this._drag = { s: s, p: this._units(e), mode: 'move' };
                this.classList.add('dragging');
            }
            this._render();
            this._applyAll();
        }

        _handleDown(e, s, dir) {
            if (e.button === 2) return;
            e.stopPropagation();
            this._closeMenu();
            this._drag = { s: s, p: this._units(e), mode: 'resize', dir: dir };
            this.classList.add('dragging');
        }

        _move(e) {
            if (this._pan) {
                const p = this._units(e);
                this._panX = this._pan.x + (p.x - this._pan.p.x);
                this._panY = this._pan.y + (p.y - this._pan.p.y);
                this._transform();
                return;
            }
            if (!this._drag) return;
            const p = this._units(e);
            const snap = v => Math.round(v / 10) * 10;
            const dx = snap(p.x - this._drag.p.x), dy = snap(p.y - this._drag.p.y);

            if (this._drag.mode === 'bg') {
                const c = this.shadowRoot.getElementById('content');
                const d = this._screen;
                if (c) c.setAttribute('transform',
                    'translate(' + ((d.backgroundX || 0) + dx) + ' ' + ((d.backgroundY || 0) + dy) + ')');
                this._drag.result = { dx: dx, dy: dy };
                return;
            }
            const s = this._drag.s;
            if (this._drag.mode === 'move') {
                const g = this._q(s.id);
                if (g) g.setAttribute('transform', 'translate(' + dx + ' ' + dy + ')');
                this._drag.result = { x: s.x + dx, y: s.y + dy, width: s.width, height: s.height };
                return;
            }
            // resize: превью новых границ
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
            el.setAttribute('width', r.width); el.setAttribute('height', r.height);
        }

        _up() {
            const svg = this.shadowRoot.getElementById('svg');
            if (svg) svg.classList.remove('panning');
            this.classList.remove('dragging');
            this._pan = null;
            const pv = this.shadowRoot.getElementById('preview');
            if (pv) pv.remove();
            const drag = this._drag;
            this._drag = null;
            if (!drag || !drag.result) return;
            if (drag.mode === 'bg') {
                if (drag.result.dx !== 0 || drag.result.dy !== 0) {
                    this._emit('bg-moved', drag.result);
                } else {
                    this._render(); this._applyAll();
                }
                return;
            }
            const g = this._q(drag.s.id);
            if (g) g.removeAttribute('transform');
            this._emit('shape-moved', Object.assign({ id: drag.s.id }, drag.result));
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

        _shapeMenu(s, x, y) {
            const items = [];
            if (this._editor) {
                items.push({ label: s.locked ? 'Редактировать' : 'Зафиксировать',
                    run: () => this._emit('shape-action',
                        { id: s.id, action: s.locked ? 'edit' : 'lock' }) });
                items.push({ label: 'Дублировать (copy_)',
                    run: () => this._emit('shape-action', { id: s.id, action: 'duplicate' }) });
                items.push({ label: 'Вырезать',
                    run: () => this._emit('shape-action', { id: s.id, action: 'cut' }) });
                items.push({ label: 'Свойства…',
                    run: () => this._emit('shape-action', { id: s.id, action: 'properties' }) });
                items.push({ sep: true });
            }
            // Тренд/история доступны и наблюдателю: это просмотр, не правка
            items.push({ label: 'Тренд позиции (live)',
                run: () => this._emit('shape-action', { id: s.id, action: 'trend' }) });
            items.push({ label: 'История позиции (архив)',
                run: () => this._emit('shape-action', { id: s.id, action: 'history' }) });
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
            const items = [
                { label: 'Установить подложку…',
                    run: () => this._emit('bg-action', { action: 'set' }) },
                { label: 'Удалить подложку', enabled: !!d.backgroundImageUri,
                    run: () => this._emit('bg-action', { action: 'delete' }) },
                { label: 'Цвет подложки…',
                    run: () => this._emit('bg-action', { action: 'color' }) },
                { sep: true },
                { label: d.backgroundLocked === false ? 'Зафиксировать подложку' : 'Переместить подложку',
                    run: () => this._emit('bg-action',
                        { action: d.backgroundLocked === false ? 'lock' : 'move' }) },
                { sep: true },
                { label: 'Вставить фигуру', enabled: this._canPaste,
                    run: () => this._emit('bg-action', { action: 'paste' }) }
            ];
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
                b.className = 'mi' + (it.enabled === false ? ' off' : '');
                b.textContent = it.label;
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

        // ---------------- звук (Web Audio, без JS-таймеров) ----------------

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
            this._nodes = { type: this._sound, osc: osc, amp: amp, lfo: lfo, lfoGain: lfoGain };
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