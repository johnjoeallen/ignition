// Poll /api/version; when the server is running a different build than the one
// this page was rendered from, show the "new version" bar. Checks on load, when
// the tab returns to the front, and every 30 seconds.
(function () {
  var badge = document.querySelector('.ign-sidebar-version[data-version]');
  var bar = document.getElementById('ignUpdate');
  if (!badge || !bar) return;
  var mine = badge.getAttribute('data-version');
  function check() {
    fetch('/api/version', {cache: 'no-store', credentials: 'same-origin'})
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (j) { if (j && j.v && j.v !== mine) bar.hidden = false; })
      .catch(function () {});
  }
  document.getElementById('ignUpdateGo').addEventListener('click', function () { location.reload(); });
  setInterval(function () { if (!document.hidden) check(); }, 30000);
  document.addEventListener('visibilitychange', function () { if (!document.hidden) check(); });
  check();
})();
