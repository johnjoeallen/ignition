// The team page (platform admin): a finished move to another node is checked here and then confirmed or undone.
// Not a dialog, so the team's apps can be looked at meanwhile. Stays hidden when there is nothing to confirm.
(function () {
  var card = document.getElementById('moveFinish');
  if (!card) { return; }
  var $ = function (id) { return document.getElementById(id); };
  var team = card.dataset.team, form = $('mfForm'), name = $('mfName'), go = $('mfGo');
  var base = '/teams/' + encodeURIComponent(team) + '/move';
  var oldStopped = false, busy = false;

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return {'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c];
    });
  }
  function get(path) {
    return fetch(base + path, {headers: {'Accept': 'application/json'}}).then(function (r) {
      if (r.status === 404) { return null; }
      return r.json().then(function (j) { if (!r.ok) { throw new Error(j.message || 'HTTP ' + r.status); } return j; });
    });
  }
  function post(path) {
    var body = new URLSearchParams(new FormData(form));   // the typed name and the CSRF token
    return fetch(base + path, {method: 'POST', body: body,
      headers: {'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded'}})
      .then(function (r) {
        return r.json().catch(function () { return {}; }).then(function (j) {
          if (!r.ok) { throw new Error(j.message || 'HTTP ' + r.status); }
        });
      });
  }
  function ready() { go.disabled = busy || !oldStopped || name.value.trim() !== team; }
  function item(icon, label, detail) {
    return '<li class="list-group-item d-flex gap-2"><span style="width:1.25rem">' + icon + '</span><span>' + esc(label) +
      (detail ? '<div class="small text-body-secondary text-break">' + esc(detail) + '</div>' : '') + '</span></li>';
  }

  function check() {
    oldStopped = false;
    ready();
    $('mfChecks').innerHTML = item('<span class="spinner-border spinner-border-sm"></span>', 'Checking both nodes and the apps…');
    get('/check').then(function (c) {
      oldStopped = c.oldStopped;
      $('mfChecks').innerHTML = c.items.map(function (i) {
        return item(i.ok ? '<i class="bi bi-check-circle-fill text-success"></i>'
          : '<i class="bi bi-exclamation-triangle-fill text-warning"></i>', i.label, i.detail);
      }).join('');
      ready();
    }).catch(function (e) {
      $('mfChecks').innerHTML = item('<i class="bi bi-x-circle-fill text-danger"></i>', "Can't check", e.message);
    });
  }

  // while the server works on it, say what it says; when it has finished, show the page as it now is
  function follow() {
    get('/progress').then(function (p) {
      if (p && p.active) {
        $('mfMessage').textContent = p.message;
        setTimeout(follow, 1500);
      } else {
        location.reload();
      }
    }).catch(function () { setTimeout(follow, 3000); });
  }
  function act(path) {
    busy = true;
    ready();
    post(path).then(follow).catch(function (e) {
      busy = false;
      ready();
      $('mfMessage').textContent = e.message;
    });
  }

  name.addEventListener('input', ready);
  form.addEventListener('submit', function (e) {
    e.preventDefault();
    if (!go.disabled) { act('/confirm'); }
  });
  $('mfAgain').addEventListener('click', check);

  get('/progress').then(function (p) {
    if (!p || !p.canConfirm) { return; }
    card.classList.remove('d-none');
    $('mfMessage').textContent = p.message;
    $('mfKept').textContent = p.kept;
    if (p.canRevert) {
      $('mfRevert').textContent = 'Go back to ' + p.from;
      $('mfRevert').classList.remove('d-none');
      $('mfRevert').addEventListener('click', function () {
        if (confirm('Go back to ' + p.from + '? The team returns to exactly what it was when it was moved. Anything pushed or saved since '
            + 'then stays only in the copy on ' + p.to + ', which is kept.')) { act('/revert'); }
      });
    }
    check();
  }).catch(function () {});
})();
