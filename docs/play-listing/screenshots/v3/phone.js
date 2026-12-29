// Draws a phone the way the app looks on one: generic chat, mail and notes screens, a generic keyboard, and the
// app's own floating bubble and recorder. 1 px = 1 dp; callers scale the whole phone. Android leaves the bubble and
// recorder out of screenshots, so they are drawn here from docs/mockups/android-onboarding-demo-v1 (same bars,
// colours, sizes and spacing: 48 dp bubble 12 dp from the edge, 36 dp above the keyboard; 232 x 60 dp recorder).
const BAR = ['#ff2a40', '#ff8c00', '#ffd700', '#adff2f', '#00fa9a', '#00ffff', '#1e90ff', '#4169e1', '#8a2be2'];
const LIPS = [
  [24, 97.2, 20, 0], [48, 78.75, 32, 1], [72, 56.36, 48, 2], [96, 76.04, 36, 3], [120, 94.43, 24, 4], [144, 76.04, 36, 5], [168, 56.36, 48, 6], [192, 78.75, 32, 7], [216, 97.2, 20, 8],
  [24, 138.8, 20, 7], [48, 132.35, 36, 6], [72, 125.96, 48, 5], [96, 133.64, 60, 4], [120, 140.03, 68, 3], [144, 133.64, 60, 2], [168, 125.96, 48, 1], [192, 132.35, 36, 0], [216, 138.8, 20, 8]];
export const lips = (size) => `<svg width="${size}" height="${size}" viewBox="0 0 256 256" style="display:block">${LIPS.map(([x, y, h, c]) => `<rect x="${x}" y="${y}" width="14" height="${h}" rx="5" fill="${BAR[c]}"/>`).join('')}</svg>`;
export const bubble = () => `<div class="bubble">${lips(38)}</div>`;
const RAIL = [.22, .48, .85, .6, .34, .2, .42, .75, 1, .64, .31];
export const recorder = (clock = '0:04', levels = RAIL) => `<div class="rec"><span class="clk">${clock}</span>
<svg width="66" height="22" viewBox="0 0 66 22"><defs><linearGradient id="rg" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2="66" y2="0">${BAR.map((c, i) => `<stop offset="${i * 12.5}%" stop-color="${c}"/>`).join('')}</linearGradient></defs>
${levels.map((l, i) => { const h = Math.max(.14, l) * 22; return `<rect x="${i * 6.4}" y="${(22 - h) / 2}" width="2.6" height="${h}" rx="1.3" fill="url(#rg)"/>`; }).join('')}</svg>
<i class="act no"><svg viewBox="0 0 20 20"><path d="M5 5L15 15M15 5L5 15"/></svg></i><i class="act ok"><svg viewBox="0 0 20 20"><path d="M4 10L8 14L16 6"/></svg></i></div>`;

const ICON = {
  plane: '<svg width="15" height="15" viewBox="0 0 24 24" fill="currentColor"><path d="M21 16v-2l-8-5V3.5a1.5 1.5 0 0 0-3 0V9l-8 5v2l8-2.500V19l-2 1.500V22l3.500-1 3.500 1v-1.500L13 19v-5.500z"/></svg>',
  wifi: '<svg width="15" height="15" viewBox="0 0 24 24" fill="currentColor"><path d="M12 21L24 6.500C19.500 2.800 15.500 2 12 2S4.500 2.800 0 6.500z"/></svg>',
  cell: '<svg width="14" height="14" viewBox="0 0 24 24" fill="currentColor"><path d="M2 22h20V2z"/></svg>',
  batt: '<svg width="11" height="16" viewBox="0 0 12 20" fill="currentColor"><path d="M4 0h4v2h3a1 1 0 0 1 1 1v16a1 1 0 0 1-1 1H1a1 1 0 0 1-1-1V3a1 1 0 0 1 1-1h3z"/></svg>',
};
export const status = (air) => `<div class="stat"><b>9:41</b><span>${air ? ICON.plane : ICON.wifi + ICON.cell}${ICON.batt}</span></div>`;
const keys = (s, cls = '') => `<div class="kr ${cls}">${s.map((k) => { const [t, c] = Array.isArray(k) ? k : [k, '']; return `<span class="${c}">${t}</span>`; }).join('')}</div>`;
export const keyboard = () => `<div class="kb"><div class="kt"><i>▦</i><i>☺</i><i style="font:700 11px Jakarta;letter-spacing:1px">GIF</i><i>⚙</i><i>⋯</i></div>
${keys([...'QWERTYUIOP'])}${keys([...'ASDFGHJKL'], 'in')}${keys([['⇧', 'fn w'], ...'ZXCVBNM', ['⌫', 'fn w']])}${keys([['?123', 'fn w'], [',', 'fn'], ['', 'sp'], ['.', 'fn'], ['↵', 'fn w go']])}</div>`;
const words = (t, caret = true) => `<span class="words">${t}</span>${caret ? '<i class="caret"></i>' : ''}`;

const APPS = {
  chat: (o) => `<div class="bar"><span class="bk">‹</span><span class="av" style="background:${o.color || '#d97706'}">${o.name[0]}</span><span>${o.name}</span></div>
<div class="msgs">${(o.msgs || []).map((m) => `<div class="m ${m.out ? 'out' : 'inn'}">${m.t}</div>`).join('')}</div>
<div class="field">${o.text ? words(o.text) : `<i class="caret"></i><span class="hint">Message</span>`}</div>`,
  mail: (o) => `<div class="bar mail"><span class="bk">‹</span><span style="margin-left:auto;display:flex;gap:22px;opacity:.75"><svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 11.500l-8.700 8.700a5.600 5.600 0 0 1-7.900-7.900l8.700-8.700a3.700 3.700 0 0 1 5.300 5.300l-8.700 8.700a1.900 1.900 0 0 1-2.700-2.700l8-8"/></svg><i>➤</i><i>⋮</i></span></div>
${o.to ? `<div class="row"><em>To</em><span class="chip">${o.to}</span></div><div class="row"><b>${o.subject}</b></div>` : ''}<div class="bodyt ${o.tight ? 'tight' : ''}">${words(o.html ? o.html.replace(/\n\n/g, '<i class="gap"></i>') : o.text)}</div>`,
  note: (o) => `<div class="bar mail"><span class="bk">‹</span><span style="margin-left:auto;opacity:.75">⋮</span></div><div class="nt">${o.title}</div><div class="bodyt">${words(o.text)}</div>`,
};
// o: {app, theme:'dark'|'light', panel (the app alone, no status bar), air, h (dp between status bar and keyboard), rec:'bubble'|'pill'|'', ...app fields}
export const phone = (o) => `<div class="ph ${o.theme || 'dark'} ${o.off ? 'off' : ''}">${o.panel ? '' : status(o.air)}<div class="area ${o.app}" style="height:${o.h}px">${APPS[o.app](o)}
<div class="dock">${o.rec === 'pill' ? recorder(o.clock) : o.rec === '' ? '' : bubble()}</div></div>${o.kb === false ? '' : keyboard()}</div>`;

export const css = `
.ph{--bg:#14121b;--tx:#f1eef8;--mut:#a29bb3;--line:#2b2738;--in:#2a2636;--out:#5b3fc4;--fld:#231f2f;--kb:#1d1a26;--key:#383444;--fn:#2a2634;width:412px;background:var(--bg);color:var(--tx);font:500 17px/1.35 Jakarta,sans-serif;position:relative;text-align:left}
.ph.light{--bg:#fff;--tx:#17112a;--mut:#6f6781;--line:#ece7f6;--in:#efebf8;--out:#d9ccff;--fld:#f4f1fa;--kb:#e7e3ef;--key:#fff;--fn:#cfc9dc}
.ph i,.ph em{font-style:normal}.stat{height:38px;padding:0 24px;display:flex;align-items:center;justify-content:space-between;font-size:14px}.stat span{display:flex;gap:5px;align-items:center}
.area{position:relative;overflow:hidden}.ph.off{padding-bottom:60px}.bar{height:54px;display:flex;align-items:center;gap:12px;padding:0 18px;font-weight:700;font-size:19px;border-bottom:1px solid var(--line)}.bar.mail{border:0;height:46px}
.bk{font-size:30px;line-height:1;margin-top:-5px;opacity:.8}.av{width:34px;height:34px;border-radius:50%;display:grid;place-items:center;color:#fff;font-size:16px}
.msgs{padding:12px 16px}.m{width:fit-content;max-width:78%;padding:10px 15px;border-radius:20px;margin:0 0 9px;font-size:18px}.m.inn{background:var(--in);border-bottom-left-radius:6px}.m.out{background:var(--out);margin-left:auto;border-bottom-right-radius:6px}
.field{position:absolute;left:14px;right:14px;bottom:12px;min-height:50px;border-radius:25px;background:var(--fld);border:1.5px solid var(--line);box-sizing:border-box;padding:11px 78px 11px 20px;font-size:21px;line-height:1.32;font-weight:600}
.hint{color:var(--mut);font-weight:500}.caret{display:inline-block;width:2px;height:1.1em;background:#8b5cf6;vertical-align:-.18em;margin-left:2px}
.words{white-space:pre-wrap}.words .gap{display:block;height:.55em}.words mark{background:#ded0ff;color:inherit;border-radius:6px;padding:0 .14em;margin:0 -.14em}.row{height:44px;display:flex;align-items:center;gap:12px;padding:0 22px;border-bottom:1px solid var(--line);font-size:17px}.row em{color:var(--mut)}.chip{padding:4px 13px;border-radius:99px;background:var(--in)}
.bodyt{padding:16px 22px;font-size:20px;line-height:1.42}.bodyt.tight{padding:2px 22px;font-size:19px;line-height:1.36}.nt{padding:2px 22px 0;font-weight:800;font-size:27px}
.dock{position:absolute;right:12px;bottom:36px}.bubble{width:48px;height:48px;border-radius:14px;display:grid;place-items:center;background:rgba(19,16,25,.86);box-shadow:0 2px 8px rgba(19,16,25,.35)}
.rec{width:232px;height:60px;border-radius:30px;box-sizing:border-box;padding:0 10px;display:flex;align-items:center;gap:6px;background:rgba(19,16,25,.94);box-shadow:0 4px 16px rgba(19,16,25,.45)}
.clk{width:48px;text-align:center;color:#ece9f4;font:600 15px Jakarta}.act{width:40px;height:40px;border-radius:20px;display:grid;place-items:center;flex:none}.act.no{background:#2a2733}.act.ok{background:#7c3aed}.act svg{width:20px;height:20px;fill:none;stroke:#fff;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
.kb{background:var(--kb);padding:4px 5px 22px}.kt{height:38px;display:flex;justify-content:space-around;align-items:center;color:var(--mut);font-size:17px}
.kr{display:flex;gap:6px;margin-bottom:9px}.kr.in{padding:0 19px}.kr span{flex:1;height:44px;border-radius:7px;background:var(--key);display:grid;place-items:center;font-size:20px}.kr .fn{background:var(--fn);font-size:15px}.kr .w{flex:1.55}.kr .sp{flex:5}.kr .go{background:#7c3aed;color:#fff}
`;
