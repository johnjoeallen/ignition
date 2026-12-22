// Moving a team to another node (teams page, platform admin). "Move…" opens a dialog listing the other nodes;
// picking one asks the server what the move would copy and what is in the way, and only then can it be started.
// The progress panel polls the move's steps, and is where a finished move is confirmed or undone.
// Included inside <main>, ahead of the shell's bootstrap.bundle.js, so nothing runs until the document has loaded.
(function () {
  function init() {
    var el = document.getElementById('moveModal');
    if (!el || !window.bootstrap) { return; }
    var panelEl = document.getElementById('moveProgress');
    document.body.appendChild(el);   // a modal inside the page layout can end up under its own backdrop
    document.body.appendChild(panelEl);
    var modal = new bootstrap.Modal(el);
    var panel = new bootstrap.Modal(panelEl);
    var $ = function (id) { return document.getElementById(id); };
    var form = $('mvForm'), go = $('mvGo'), plan = $('mvPlan');
    var slug = null, timer = null, asked = 0, last = null;

    function esc(s) {
      return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
        return {'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c];
      });
    }
    function url(path) { return '/teams/' + encodeURIComponent(slug) + '/move' + path; }
    function post(path, data) {
      var body = new URLSearchParams(data || {});
      var t = document.querySelector('input[name="_csrf"]');
      if (t) { body.set('_csrf', t.value); }
      return fetch(url(path), {method: 'POST', body: body,
        headers: {'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded'}})
        .then(function (r) {
          return r.json().catch(function () { return {}; }).then(function (j) {
            if (!r.ok) { throw new Error(j.message || 'HTTP ' + r.status); }
          });
        });
    }

    // --- choosing a node ---
    document.querySelectorAll('[data-move-open]').forEach(function (b) {
      b.addEventListener('click', function () {
        var from = b.dataset.moveFrom;
        slug = b.dataset.moveTeam;
        $('mvTeam').textContent = slug;
        $('mvFrom').textContent = from;
        document.querySelectorAll('#mvNodes [data-node]').forEach(function (row) {
          row.classList.toggle('d-none', row.dataset.node === from);   // never offer the node it is already on
          row.querySelector('input').checked = false;
        });
        asked++;
        plan.innerHTML = '';
        go.disabled = true;
        modal.show();
      });
    });

    function list(title, items, cls) {
      return items.length ? '<div class="' + (cls || '') + ' mt-2"><b>' + title + '</b><ul class="mb-0 ps-3">' +
        items.map(function (i) { return '<li>' + esc(i) + '</li>'; }).join('') + '</ul></div>' : '';
    }
    form.addEventListener('change', function () {
      var pick = form.querySelector('input[name=node]:checked');
      if (!pick) { return; }
      var mine = ++asked;
      go.disabled = true;
      plan.innerHTML = '<span class="spinner-border spinner-border-sm"></span> Checking both nodes — nothing is changed…';
      fetch(url('/preflight?node=' + encodeURIComponent(pick.value)), {headers: {'Accept': 'application/json'}})
        .then(function (r) { return r.json().then(function (j) { if (!r.ok) { throw new Error(j.message); } return j; }); })
        .then(function (p) {
          if (mine !== asked) { return; }   // another node was picked meanwhile
          plan.innerHTML = list("Can't move yet", p.blockers, 'text-danger') + list('Know first', p.warnings, 'text-warning-emphasis') +
            list('Copies ' + esc(p.total) + ' (' + esc(p.free) + ' free on ' + esc(p.to) + ')',
              p.volumes.map(function (v) { return v.name + ' — ' + v.size; })) +
            list('Restarts there', p.running) + list('Stays stopped', p.stopped);
          go.disabled = p.blockers.length > 0;
        })
        .catch(function (e) { if (mine === asked) { plan.innerHTML = list("Can't check", [e.message], 'text-danger'); } });
    });
    form.addEventListener('submit', function (e) {
      e.preventDefault();
      go.disabled = true;
      post('', {node: form.querySelector('input[name=node]:checked').value})
        .then(function () { modal.hide(); openPanel(slug); })
        .catch(function (err) { plan.innerHTML = list("Couldn't start", [err.message], 'text-danger'); });
    });

    // --- progress, confirm, go back ---
    var ICON = {
      RUNNING: '<span class="spinner-border spinner-border-sm text-primary" role="status"></span>',
      DONE: '<i class="bi bi-check-circle-fill text-success"></i>',
      WARNING: '<i class="bi bi-exclamation-triangle-fill text-warning"></i>',
      FAILED: '<i class="bi bi-x-circle-fill text-danger"></i>'
    };
    function show(text, kind) {
      $('mpResult').className = 'alert mt-3 mb-0 alert-' + kind;
      $('mpResult').textContent = text;
    }
    function render(p) {
      last = p;
      $('mpTitle').textContent = p.zone + ': ' + p.from + ' → ' + p.to;
      $('mpSteps').innerHTML = p.steps.map(function (s) {
        return '<li class="list-group-item d-flex gap-2"><span style="width:1.25rem">' + (ICON[s.state] || '') + '</span><span>' +
          esc(s.label) + (s.detail ? '<div class="small text-body-secondary text-break">' + esc(s.detail) + '</div>' : '') + '</span></li>';
      }).join('');
      show(p.message, p.active ? 'info' : p.state === 'CONFIRMED' ? 'success' : p.state === 'ROLLBACK_FAILED' ? 'danger'
        : p.state === 'MOVED' && p.message.indexOf('problem') < 0 && p.message.indexOf('failed') < 0 ? 'success' : 'warning');
      $('mpConfirm').classList.toggle('d-none', !p.canConfirm);
      $('mpTeam').textContent = p.zone;
      $('mpKept').textContent = p.kept || '';
      $('mpCancel').classList.toggle('d-none', !p.canCancel);
      $('mpRevert').classList.toggle('d-none', !p.canRevert);
      $('mpRevert').textContent = 'Go back to ' + p.from;
      $('mpRetry').classList.toggle('d-none', !p.canRetry);
    }
    function poll() {
      fetch(url('/progress'), {headers: {'Accept': 'application/json'}})
        .then(function (r) { if (!r.ok) { throw new Error('HTTP ' + r.status); } return r.json(); })
        .then(function (p) {
          render(p);
          if (!p.active) { clearInterval(timer); timer = null; }
        })
        .catch(function (e) { show("Can't load the progress (" + e.message + "). The move carries on without this page.", 'warning'); });
    }
    function openPanel(s) {
      slug = s;
      $('mpSteps').innerHTML = '';
      $('mpName').value = '';
      $('mpDelete').disabled = true;
      panel.show();
      poll();
      clearInterval(timer);
      timer = setInterval(poll, 1500);
    }
    function act(path, data) {
      post(path, data).then(function () { openPanel(slug); }).catch(function (e) { show(e.message, 'danger'); });
    }
    document.querySelectorAll('[data-move-progress]').forEach(function (b) {
      b.addEventListener('click', function (e) { e.preventDefault(); openPanel(b.dataset.moveProgress); });
    });
    $('mpName').addEventListener('input', function () { $('mpDelete').disabled = $('mpName').value.trim() !== slug; });
    $('mpDelete').addEventListener('click', function () { act('/confirm', {name: $('mpName').value.trim()}); });
    $('mpCancel').addEventListener('click', function () { act('/cancel'); });
    $('mpRetry').addEventListener('click', function () { act('/retry'); });
    $('mpRevert').addEventListener('click', function () {
      if (confirm('Go back to ' + last.from + '? The team returns to exactly what it was when it was moved. Anything pushed or saved since '
          + 'then stays only in the copy on ' + last.to + ', which is kept.')) { act('/revert'); }
    });
    panelEl.addEventListener('hidden.bs.modal', function () {
      clearInterval(timer);
      timer = null;
      location.reload();   // the rows show where the team is now
    });
  }
  if (document.readyState === 'loading') { document.addEventListener('DOMContentLoaded', init); } else { init(); }
})();
