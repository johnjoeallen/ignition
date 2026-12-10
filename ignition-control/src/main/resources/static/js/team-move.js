// "Move…" on a team's control strip opens one shared dialog listing every node except the team's current one.
// Included inside <main>, ahead of the shell's bootstrap.bundle.js, so nothing runs until the document has loaded.
(function () {
  function init() {
    var el = document.getElementById('moveModal');
    if (!el || !window.bootstrap) { return; }
    document.body.appendChild(el);   // a modal inside the page layout can end up under its own backdrop
    var modal = new bootstrap.Modal(el);
    var form = document.getElementById('mvForm');
    var go = document.getElementById('mvGo');

    document.querySelectorAll('[data-move-open]').forEach(function (b) {
      b.addEventListener('click', function () {
        var slug = b.dataset.moveTeam, from = b.dataset.moveFrom;
        document.getElementById('mvTeam').textContent = slug;
        document.getElementById('mvFrom').textContent = from;
        form.setAttribute('action', '/teams/' + encodeURIComponent(slug) + '/move');
        document.querySelectorAll('#mvNodes [data-node]').forEach(function (row) {
          var here = row.dataset.node === from;
          row.classList.toggle('d-none', here);          // never offer the node it is already on
          var radio = row.querySelector('input');
          radio.checked = false;
        });
        go.disabled = true;
        modal.show();
      });
    });
    form.addEventListener('change', function () { go.disabled = !form.querySelector('input[name=node]:checked'); });
  }
  if (document.readyState === 'loading') { document.addEventListener('DOMContentLoaded', init); } else { init(); }
})();
