// 主题（配色）。普通脚本，放在 <head> 里先执行：页面画出来之前就换好颜色，不会闪一下。
// 前六套是话匣子原有的，后面八套从我另一个 App 搬来。
(() => {
  const THEMES = [
    { id: 'paper', name: '纸白', dark: false, c: { bg: '#f7f7f5', panel: '#ffffff', panel2: '#eeeeea', line: '#e2e2dd', text: '#1f2328', muted: '#6b7280', accent: '#2f6fde', wait: '#c9711d', idle: '#22a06b', off: '#a3a8b0', danger: '#d64545', hover: '#e6e6e1', 'hover-line': '#c9c9c2', sel: '#dfe8fa', strong: '#000000', code: '#f2f2ef', 'code-inline': 'rgba(0,0,0,.06)', toast: '#ffffff', bubble: '#2f6fde' } },
    { id: 'milk', name: '奶茶', dark: false, c: { bg: '#f3ece2', panel: '#fbf7f1', panel2: '#e8dece', line: '#dccfbc', text: '#3b2f25', muted: '#8a7867', accent: '#a8693a', wait: '#c0702a', idle: '#5f9a5a', off: '#b5a594', danger: '#c6493a', hover: '#e0d4c1', 'hover-line': '#c5b49c', sel: '#ead7c4', strong: '#22180f', code: '#efe6d9', 'code-inline': 'rgba(80,50,20,.08)', toast: '#fffdf9', bubble: '#a8693a' } },
    { id: 'mint', name: '薄荷', dark: false, c: { bg: '#edf4f0', panel: '#fafdfb', panel2: '#dcebe3', line: '#cddfd5', text: '#1d2b24', muted: '#5f7a6c', accent: '#2c8a66', wait: '#c47a22', idle: '#2c8a66', off: '#9db3a7', danger: '#cc4b4b', hover: '#d2e4da', 'hover-line': '#abc7b8', sel: '#cbe7da', strong: '#0c1813', code: '#e5efe9', 'code-inline': 'rgba(20,60,40,.07)', toast: '#ffffff', bubble: '#2c8a66' } },
    { id: 'fog', name: '雾蓝', dark: true, c: { bg: '#262d38', panel: '#2e3643', panel2: '#38424f', line: '#434e5d', text: '#e8ecf1', muted: '#a0aab8', accent: '#6cb0ff', wait: '#ffaa5c', idle: '#4fd39a', off: '#6f7a89', danger: '#ff6b6b', hover: '#414c5b', 'hover-line': '#56647a', sel: '#34496a', strong: '#ffffff', code: '#1d232c', 'code-inline': 'rgba(0,0,0,.25)', toast: '#3a4556', bubble: '#4a7fcc' } },
    { id: 'dusk', name: '暮紫', dark: true, c: { bg: '#2a2533', panel: '#332d3e', panel2: '#3e3749', line: '#4b4357', text: '#ece7f3', muted: '#aca2ba', accent: '#b39af5', wait: '#ffad66', idle: '#5fd0a0', off: '#7a7088', danger: '#ff7080', hover: '#483f55', 'hover-line': '#62576f', sel: '#48396a', strong: '#ffffff', code: '#211d29', 'code-inline': 'rgba(0,0,0,.25)', toast: '#4a4258', bubble: '#8a6bd1' } },
    { id: 'night', name: '夜色', dark: true, c: { bg: '#0f1115', panel: '#161920', panel2: '#1c2029', line: '#2a2f3a', text: '#d7dce4', muted: '#8a93a3', accent: '#4ea1ff', wait: '#ff9f43', idle: '#3ecf8e', off: '#59606d', danger: '#ff5d5d', hover: '#232835', 'hover-line': '#3a4150', sel: '#243047', strong: '#ffffff', code: '#0b0d10', 'code-inline': 'rgba(0,0,0,.4)', toast: '#2a3142', bubble: '#2b5fa8' } },
    { id: 'gh-dark', name: 'GitHub 深色', dark: true, c: {
      bg: '#0d1117', panel: '#161b22', panel2: '#21262d', line: '#30363d', text: '#e6edf3', muted: '#7d8590',
      accent: '#2f81f7', wait: '#d29922', idle: '#3fb950', off: '#6e7681', danger: '#f85149',
      hover: '#292e36', 'hover-line': '#484f58', sel: '#1c2b41', strong: '#ffffff', code: '#010409', 'code-inline': 'rgba(110,118,129,.4)', toast: '#30363d', bubble: '#1f6feb' } },
    { id: 'gh-mint', name: 'GitHub 深色·薄荷', dark: true, c: {
      bg: '#0d1117', panel: '#161b22', panel2: '#21262d', line: '#30363d', text: '#e6edf3', muted: '#7d8590',
      accent: '#3ccf9b', wait: '#d29922', idle: '#56d364', off: '#6e7681', danger: '#f85149',
      hover: '#292e36', 'hover-line': '#484f58', sel: '#14342b', strong: '#ffffff', code: '#010409', 'code-inline': 'rgba(110,118,129,.4)', toast: '#30363d', bubble: '#1a7f5e' } },
    { id: 'gh-dimmed', name: 'GitHub 深色柔和', dark: true, c: {
      bg: '#22272e', panel: '#2d333b', panel2: '#373e47', line: '#444c56', text: '#adbac7', muted: '#768390',
      accent: '#539bf5', wait: '#c69026', idle: '#57ab5a', off: '#636e7b', danger: '#e5534b',
      hover: '#3d444d', 'hover-line': '#545d68', sel: '#2e3c51', strong: '#cdd9e5', code: '#1c2128', 'code-inline': 'rgba(99,110,123,.4)', toast: '#444c56', bubble: '#316dca' } },
    { id: 'vsc-dark', name: 'VS Code 深色', dark: true, c: {
      bg: '#1f1f1f', panel: '#181818', panel2: '#2b2b2b', line: '#3c3c3c', text: '#cccccc', muted: '#9d9d9d',
      accent: '#3794ff', wait: '#cca700', idle: '#2ea043', off: '#6e6e6e', danger: '#f14c4c',
      hover: '#333333', 'hover-line': '#555555', sel: '#04395e', strong: '#ffffff', code: '#181818', 'code-inline': 'rgba(0,0,0,.35)', toast: '#313131', bubble: '#0078d4' } },
    { id: 'gh-light', name: 'GitHub 浅色', dark: false, c: {
      bg: '#ffffff', panel: '#f6f8fa', panel2: '#eff2f5', line: '#d0d7de', text: '#1f2328', muted: '#656d76',
      accent: '#0969da', wait: '#bc4c00', idle: '#1a7f37', off: '#8c959f', danger: '#cf222e',
      hover: '#e6eaef', 'hover-line': '#afb8c1', sel: '#ddf4ff', strong: '#000000', code: '#f6f8fa', 'code-inline': 'rgba(175,184,193,.25)', toast: '#ffffff', bubble: '#0969da' } },
    { id: 'vsc-light', name: 'VS Code 浅色', dark: false, c: {
      bg: '#ffffff', panel: '#f8f8f8', panel2: '#efefef', line: '#dcdcdc', text: '#3b3b3b', muted: '#6e6e6e',
      accent: '#005fb8', wait: '#b05a00', idle: '#388a34', off: '#9a9a9a', danger: '#d32f2f',
      hover: '#e4e4e4', 'hover-line': '#c4c4c4', sel: '#dbe8f7', strong: '#000000', code: '#f8f8f8', 'code-inline': 'rgba(0,0,0,.06)', toast: '#ffffff', bubble: '#005fb8' } },
    { id: 'mint2', name: '薄荷清新', dark: false, c: {
      bg: '#f6fbf8', panel: '#edf7f1', panel2: '#e2f1e8', line: '#c9e3d3', text: '#1f3a2e', muted: '#5f7d6e',
      accent: '#178a65', wait: '#c0731a', idle: '#2e9e5b', off: '#9fb5a9', danger: '#d6455d',
      hover: '#dcefe4', 'hover-line': '#a9cfb9', sel: '#d3f0e2', strong: '#0d241a', code: '#eef7f2', 'code-inline': 'rgba(23,138,101,.10)', toast: '#ffffff', bubble: '#178a65' } },
    { id: 'sky', name: '晴空蓝', dark: false, c: {
      bg: '#f7fbff', panel: '#eef5fc', panel2: '#e3eef9', line: '#cbdcee', text: '#1e2f45', muted: '#5d728c',
      accent: '#1f7fc4', wait: '#c0731a', idle: '#2f9e6e', off: '#9eb0c4', danger: '#d9475a',
      hover: '#dde9f6', 'hover-line': '#a9c3de', sel: '#d6eafc', strong: '#0b1a2c', code: '#eff5fb', 'code-inline': 'rgba(31,127,196,.10)', toast: '#ffffff', bubble: '#1f7fc4' } },
  ];
  const DEF = { theme: 'auto', lightTheme: 'paper', darkTheme: 'fog' };
  const byId = (id) => THEMES.find((t) => t.id === id);
  const conf = () => { let c = {}; try { c = JSON.parse(localStorage.getItem('cfg')) || {}; } catch {} return { ...DEF, ...c }; };
  const night = () => (window.Native && window.Native.night ? window.Native.night() : matchMedia('(prefers-color-scheme: dark)').matches);
  function current() {
    const c = conf();
    return byId(c.theme === 'auto' ? (night() ? c.darkTheme : c.lightTheme) : c.theme) || byId(DEF.darkTheme);
  }
  // 安卓那边系统深浅色变化时会调 applyTheme
  window.applyTheme = () => {
    const t = current(), root = document.documentElement;
    for (const [k, v] of Object.entries(t.c)) root.style.setProperty(`--${k}`, v);
    root.style.colorScheme = t.dark ? 'dark' : 'light';
    root.dataset.theme = t.id;
    if (window.Native && window.Native.setTheme) window.Native.setTheme(t.c.bg, !t.dark); // 状态栏、导航栏跟着换
  };
  window.Themes = { all: THEMES, current };
  if (!window.Native) matchMedia('(prefers-color-scheme: dark)').addEventListener('change', window.applyTheme);
  window.applyTheme();
})();
