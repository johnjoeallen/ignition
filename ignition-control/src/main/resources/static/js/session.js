// If the session has expired, a click / form post / background poll ends up at the
// login page (a redirect to /login, or a 401/403 for a signed-out caller). Send the
// browser there instead of leaving the page looking dead or showing the login form
// inside a script's result. Wraps fetch so every caller in the console gets it.
(function () {
  var orig = window.fetch;
  function toLogin() {
    if (location.pathname !== '/login') location.href = '/login';
  }
  window.fetch = function () {
    return orig.apply(this, arguments).then(function (r) {
      var loggedOut = r.status === 401 ||
        (r.redirected && /\/login(\?|$)/.test(new URL(r.url, location.href).pathname + new URL(r.url, location.href).search));
      if (loggedOut) { toLogin(); }
      return r;
    });
  };
})();
