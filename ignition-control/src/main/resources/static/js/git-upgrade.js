// The Forgejo upgrade progress panel (teams page, platform admin). Starting an upgrade opens it; it polls
// the run's steps once a second and shows each one as it happens. OK is enabled only when the run has
// finished (done or failed); pressing it records that the result was seen. A page that loads while an
// upgrade is running, or finished but unseen, reopens the panel.
//
// This file is included inside <main>, but the shell loads bootstrap.bundle.js after the page content, so
// nothing may touch `bootstrap` until the document has finished loading.
(function () {
  function init() {
  var el = document.getElementById('gitUpgradeModal');
  if (!el || !window.bootstrap) { return; }
  var modal = new bootstrap.Modal(el);
  var slug = null, timer = null;
  var $ = function (id) { return document.getElementById(id); };

  var ICON = {
    PENDING: '<i class="bi bi-circle text-body-tertiary"></i>',
    RUNNING: '<span class="spinner-border spinner-border-sm text-primary" role="status"></span>',
    DONE: '<i class="bi bi-check-circle-fill text-success"></i>',
    FAILED: '<i class="bi bi-x-circle-fill text-danger"></i>',
    SKIPPED: '<i class="bi bi-dash-circle text-body-tertiary"></i>'
  };

  function csrf() {
    var i = document.querySelector('input[name="_csrf"]');
    return i ? i.value : '';
  }
  function post(url) {
    var body = new URLSearchParams();
    var t = csrf();
    if (t) { body.set('_csrf', t); }
    return fetch(url, {
      method: 'POST',
      headers: {'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded'},
      body: body
    });
  }
  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return {'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c];
    });
  }

  function render(p) {
    $('ugHeading').textContent = (p.patch ? 'Updating ' : 'Upgrading ') + slug + "'s git";
    $('ugSummary').textContent = p.patch
      ? 'Newest ' + p.to + ' patch. A snapshot is taken first and restored automatically if anything fails.'
      : 'Forgejo ' + p.from + ' → ' + p.to + '. A snapshot is taken first and restored automatically if anything fails.';
    $('ugSteps').innerHTML = p.steps.map(function (s) {
      var cls = s.state === 'RUNNING' ? ' list-group-item-primary' : s.state === 'FAILED' ? ' list-group-item-danger' : '';
      var muted = s.state === 'PENDING' || s.state === 'SKIPPED' ? ' text-body-secondary' : '';
      return '<li class="list-group-item d-flex gap-2 align-items-start' + cls + muted + '">' +
        '<span class="pt-1" style="width:1.25rem">' + (ICON[s.state] || '') + '</span>' +
        '<span class="flex-grow-1"><span>' + esc(s.label) + '</span>' +
        (s.detail ? '<div class="small ' + (s.state === 'FAILED' ? '' : 'text-body-secondary') + '">' + esc(s.detail) + '</div>' : '') +
        '</span></li>';
    }).join('');

    var result = $('ugResult');
    if (p.terminal) {
      var ok = p.state === 'DONE';
      var cancelled = p.state === 'CANCELLED';
      result.className = 'alert mt-3 mb-0 ' + (ok ? 'alert-success' : cancelled ? 'alert-secondary' : 'alert-danger');
      result.textContent = (ok ? 'Done. ' : cancelled ? '' : p.state === 'ROLLED_BACK' ? 'The upgrade failed and the previous version was restored. '
        : p.state === 'ROLLBACK_FAILED' ? 'The upgrade failed and the rollback failed too — this team needs attention. ' : 'The upgrade did not run. ') + p.message;
    } else {
      result.className = 'alert mt-3 mb-0 d-none';
    }
    $('ugOk').disabled = !p.terminal;
    $('ugCancel').classList.toggle('d-none', !p.waiting);
  }

  function poll() {
    fetch('/teams/' + encodeURIComponent(slug) + '/git-upgrade/progress', {headers: {'Accept': 'application/json'}})
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (p) {
        if (!p) { return; }
        render(p);
        if (p.terminal && timer) { clearInterval(timer); timer = null; }
      })
      .catch(function () { /* keep polling */ });
  }

  function open(s) {
    slug = s;
    $('ugSteps').innerHTML = '';
    $('ugResult').className = 'alert mt-3 mb-0 d-none';
    $('ugOk').disabled = true;
    modal.show();
    poll();
    if (timer) { clearInterval(timer); }
    timer = setInterval(poll, 1000);
  }

  $('ugOk').addEventListener('click', function () {
    $('ugOk').disabled = true;
    post('/teams/' + encodeURIComponent(slug) + '/git-upgrade/ack').finally(function () { location.reload(); });
  });
  $('ugCancel').addEventListener('click', function () {
    $('ugCancel').disabled = true;
    post('/teams/' + encodeURIComponent(slug) + '/git-upgrade/abort').then(function () {
      $('ugCancel').disabled = false;
      poll();
    });
  });

  document.querySelectorAll('[data-ug-open]').forEach(function (b) {
    b.addEventListener('click', function () { open(b.dataset.ugOpen); });
  });
  document.querySelectorAll('form[data-upgrade-form]').forEach(function (form) {
    form.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!confirm(form.dataset.confirm)) { return; }
      var teamSlug = form.getAttribute('action').split('/')[2];
      post(form.getAttribute('action') + '/start').then(function (r) {
        return r.json().then(function (j) { return {ok: r.ok && j.ok, j: j}; });
      }).then(function (res) {
        if (res.ok) { open(teamSlug); } else { alert((res.j && res.j.message) || 'could not start the upgrade'); }
      }).catch(function () { alert('could not start the upgrade'); });
    });
  });

  if (el.dataset.open) { open(el.dataset.open); }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
