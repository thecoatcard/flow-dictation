/* Other windows (overlay, answer card, sign-in) have no theme picker. They read the palette the settings window saved and
   follow it. Plain dark, light and system keep following the native theme, so nothing changes for them. */
(function () {
  var KEY = 'flow_dictation_theme';
  var TYPES = {
    'coatcard-dark': 'dark',
    'coatcard-light': 'light',
    'dark-modern-like': 'dark',
    'solarized-dark-like': 'dark',
    'monokai-like': 'dark',
    'high-contrast': 'dark'
  };
  function apply() {
    var id = null;
    try { id = localStorage.getItem(KEY); } catch (e) { /* storage unavailable */ }
    var root = document.documentElement;
    root.classList.remove('theme-dark', 'theme-light');
    if (!id || !Object.prototype.hasOwnProperty.call(TYPES, id)) { delete root.dataset.palette; return; }
    root.dataset.palette = id;
    root.classList.add(TYPES[id] === 'light' ? 'theme-light' : 'theme-dark');
  }
  apply();
  window.addEventListener('storage', function (e) { if (e.key === KEY) apply(); });
})();
