// The repo page's "actions" column: what CI is doing right now (builds queued or running).
// Polls the server, which answers only what is in flight, and rewrites every cell from that —
// so a cell empties itself the moment its build finishes. If the poll fails the cells are left
// as they were: a hiccup must not look like "nothing is running".
(function () {
  function init() {
    var marker = document.querySelector('[data-ci-url]');
    var cells = document.querySelectorAll('[data-ci-target]');
    if (!marker || !cells.length) return;
    var url = marker.getAttribute('data-ci-url');

    function render(actions) {
      var byTarget = {};
      actions.forEach(function (a) { (byTarget[a.target] = byTarget[a.target] || []).push(a); });
      cells.forEach(function (cell) {
        var mine = byTarget[cell.getAttribute('data-ci-target')] || [];
        cell.textContent = '';                                    // cleared unless something is running
        mine.forEach(function (a) {
          var el = document.createElement(a.url ? 'a' : 'span');
          if (a.url) { el.href = a.url; el.target = '_blank'; el.rel = 'noopener'; }
          el.className = 'd-inline-flex align-items-center gap-2 small me-2' +
              (a.url ? ' text-decoration-none' : '');
          el.title = a.state === 'running' ? 'CI is running' : 'Waiting for a CI runner';
          var spin = document.createElement('span');
          spin.className = a.state === 'running' ? 'spinner-border spinner-border-sm' : 'bi bi-hourglass-split';
          spin.setAttribute('aria-hidden', 'true');
          el.appendChild(spin);
          el.appendChild(document.createTextNode(a.label + (a.state === 'queued' ? ' (queued)' : '')));
          cell.appendChild(el);
        });
      });
    }

    function poll() {
      fetch(url, { headers: { 'Accept': 'application/json' }, credentials: 'same-origin' })
        .then(function (r) { if (!r.ok) throw new Error('ci request failed'); return r.json(); })
        .then(render)
        .catch(function () { /* keep what is shown */ });
    }

    poll();
    window.setInterval(poll, 5000);
    document.addEventListener('visibilitychange', function () { if (!document.hidden) poll(); });
    window.addEventListener('focus', poll);
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init); else init();
})();
