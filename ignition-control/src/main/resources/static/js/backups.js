// The Backups page: follow running backups and restores, and reload once they have all finished.
(function () {
  if (!document.querySelector('[data-active="true"]')) { return; }
  var timer = setInterval(function () {
    fetch('/backups/runs', {headers: {'Accept': 'application/json'}})
      .then(function (r) { if (!r.ok) { throw new Error(); } return r.json(); })
      .then(function (runs) {
        var active = 0;
        runs.forEach(function (r) {
          var row = document.querySelector('[data-run="' + r.id + '"]');
          if (r.state === 'QUEUED' || r.state === 'RUNNING') { active++; }
          if (!row) { return; }
          row.querySelector('[data-state]').textContent = r.state.toLowerCase();
          row.querySelector('[data-message]').textContent = r.message;
        });
        // not while a restore form is open and being filled in
        if (!active && !document.querySelector('form.collapse.show')) { clearInterval(timer); location.reload(); }
      })
      .catch(function () { /* the backup carries on without this page */ });
  }, 2000);
})();
