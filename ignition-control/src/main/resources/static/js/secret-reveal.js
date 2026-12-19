(function () {
  'use strict';
  // Show one secret's value on request; it hides again after a minute or on a second click.
  function csrf() {
    var i = document.querySelector('input[name="_csrf"]');
    return i ? i.value : '';
  }
  document.addEventListener('click', function (ev) {
    var btn = ev.target.closest('.secret-reveal');
    if (!btn) { return; }
    var cell = btn.parentNode.querySelector('.secret-value');
    if (btn.dataset.shown === '1') { hide(btn, cell); return; }
    var body = new URLSearchParams();
    body.set('scope', btn.dataset.scope);
    body.set('name', btn.dataset.name);
    body.set('_csrf', csrf());
    btn.disabled = true;
    fetch(btn.dataset.url, {method: 'POST', credentials: 'same-origin',
      headers: {'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded'}, body: body})
      .then(function (r) { return r.json().then(function (j) { return {ok: r.ok, j: j}; }); })
      .then(function (res) {
        btn.disabled = false;
        if (!res.ok) { cell.textContent = res.j.error || 'could not read it'; return; }
        cell.textContent = res.j.value;
        btn.dataset.shown = '1';
        btn.innerHTML = '<i class="bi bi-eye-slash"></i>';
        btn._t = setTimeout(function () { hide(btn, cell); }, 60000);
      })
      .catch(function () { btn.disabled = false; cell.textContent = 'could not read it'; });
  });
  function hide(btn, cell) {
    clearTimeout(btn._t);
    cell.textContent = cell.dataset.masked;
    btn.dataset.shown = '0';
    btn.innerHTML = '<i class="bi bi-eye"></i>';
  }
})();
