// Passkeys (WebAuthn) in the sign-in page and the account page. Spring Security does the server side: this file only asks the
// browser for a credential and passes it on, as plain fetch calls with the page's CSRF token (it is a script file, not inline
// code, because the content security policy allows no inline scripts). Buttons are found by their data attributes:
//   data-passkey-login   sign in with a passkey        data-passkey-add   register a new one, named by #passkeyLabel
// #ignPasskeyPrompt is the offer to set one up, shown after a password or emailed-link sign-in.
// A browser without WebAuthn gets the buttons hidden (sign-in) or a short note (account).
(function () {
  'use strict';
  var b64 = {
    enc: function (buf) {
      var s = ''; new Uint8Array(buf).forEach(function (x) { s += String.fromCharCode(x); });
      return btoa(s).replace(/=/g, '').replace(/\+/g, '-').replace(/\//g, '_');
    },
    dec: function (str) {
      var s = atob(str.replace(/-/g, '+').replace(/_/g, '/')), out = new Uint8Array(s.length);
      for (var i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
      return out.buffer;
    }
  };
  function meta(name) { var m = document.querySelector('meta[name="' + name + '"]'); return m ? m.content : ''; }
  function post(url, body) {
    var headers = { 'Content-Type': 'application/json' };
    headers[meta('_csrf_header') || 'X-CSRF-TOKEN'] = meta('_csrf');
    return fetch(url, { method: 'POST', headers: headers, credentials: 'same-origin', body: body === undefined ? undefined : JSON.stringify(body) });
  }
  function show(msg) {
    var box = document.getElementById('passkeyError');
    if (!box) { window.alert(msg); return; }
    box.textContent = msg; box.hidden = false;
  }
  function why(e) {
    if (e && e.name === 'NotAllowedError') return 'That was cancelled or timed out. Try again.';
    if (e && e.name === 'InvalidStateError') return 'This device already has a passkey for your account.';
    return (e && e.message) || 'Something went wrong.';
  }

  async function signIn() {
    var o = await post('/webauthn/authenticate/options');
    if (!o.ok) throw new Error('Could not start the passkey sign-in (' + o.status + ').');
    var opts = await o.json();
    var pk = Object.assign({}, opts, {
      challenge: b64.dec(opts.challenge),
      allowCredentials: (opts.allowCredentials || []).map(function (c) { return Object.assign({}, c, { id: b64.dec(c.id) }); })
    });
    var cred = await navigator.credentials.get({ publicKey: pk });
    var r = cred.response;
    var res = await post('/login/webauthn', {
      id: cred.id, rawId: b64.enc(cred.rawId),
      response: {
        authenticatorData: b64.enc(r.authenticatorData), clientDataJSON: b64.enc(r.clientDataJSON), signature: b64.enc(r.signature),
        userHandle: r.userHandle ? b64.enc(r.userHandle) : undefined
      },
      credType: cred.type, clientExtensionResults: cred.getClientExtensionResults(), authenticatorAttachment: cred.authenticatorAttachment
    });
    var done = res.ok ? await res.json() : null;
    if (!done || !done.authenticated) throw new Error('That passkey was not recognised.');
    window.location.href = done.redirectUrl || '/';
  }

  async function register(label) {
    var o = await post('/webauthn/register/options');
    if (!o.ok) throw new Error('Could not start adding a passkey (' + o.status + ').');
    var opts = await o.json();
    var pk = Object.assign({}, opts, {
      user: Object.assign({}, opts.user, { id: b64.dec(opts.user.id) }),
      challenge: b64.dec(opts.challenge),
      excludeCredentials: (opts.excludeCredentials || []).map(function (c) { return Object.assign({}, c, { id: b64.dec(c.id) }); })
    });
    var cred = await navigator.credentials.create({ publicKey: pk });
    var r = cred.response;
    var res = await post('/webauthn/register', {
      publicKey: {
        credential: {
          id: cred.id, rawId: b64.enc(cred.rawId),
          response: {
            attestationObject: b64.enc(r.attestationObject), clientDataJSON: b64.enc(r.clientDataJSON),
            transports: r.getTransports ? r.getTransports() : []
          },
          type: cred.type, clientExtensionResults: cred.getClientExtensionResults(), authenticatorAttachment: cred.authenticatorAttachment
        },
        label: label
      }
    });
    var done = res.ok ? await res.json() : null;
    if (!done || !done.success) throw new Error('The passkey could not be saved.');
    window.location.href = '/account?added';
  }

  function offer(supported) {
    var el = document.getElementById('ignPasskeyPrompt');
    if (!el || !supported) return;
    var modal = new window.bootstrap.Modal(el), setUp = false;
    el.querySelector('[data-passkey-setup]').addEventListener('click', function () { setUp = true; modal.hide(); });
    el.addEventListener('hidden.bs.modal', function () {
      // Answered either way (button or Escape): the server forgets the offer for this sign-in.
      post('/account/passkey-prompt/dismiss').finally(function () { if (setUp) window.location.href = '/account'; });
    });
    modal.show();
  }

  document.addEventListener('DOMContentLoaded', function () {
    var supported = !!(window.PublicKeyCredential && navigator.credentials);
    offer(supported);
    var login = document.querySelector('[data-passkey-login]');
    if (login) {
      if (!supported) { var wrap = document.getElementById('passkeyBlock'); (wrap || login).hidden = true; }
      else login.addEventListener('click', function () {
        login.disabled = true;
        signIn().catch(function (e) { show(why(e)); }).finally(function () { login.disabled = false; });
      });
    }
    var add = document.querySelector('[data-passkey-add]');
    if (add) {
      if (!supported) { add.disabled = true; show('This browser does not support passkeys.'); return; }
      add.addEventListener('click', function () {
        var label = (document.getElementById('passkeyLabel').value || '').trim() || 'Passkey';
        add.disabled = true;
        register(label).catch(function (e) { show(why(e)); add.disabled = false; });
      });
    }
  });
})();
