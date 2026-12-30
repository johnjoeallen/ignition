// Minimal markdown editor: toolbar + Write/Preview over a <textarea data-md-editor>.
// No dependencies; rendering escapes HTML, quotes included, first, so it is safe to inject.
// An element with data-md has its text rendered in place.
(function () {
  function esc(s) { return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;'); }
  function inline(s) {
    return esc(s)
      .replace(/`([^`]+)`/g, '<code>$1</code>')
      .replace(/\*\*([^*]+)\*\*/g, '<b>$1</b>')
      .replace(/(^|[^*])\*([^*]+)\*/g, '$1<i>$2</i>')
      .replace(/\[([^\]]+)\]\((https?:\/\/[^)\s]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>');
  }
  function render(md) {
    var out = [], lines = md.split('\n'), i = 0, list = null;
    function close() { if (list) { out.push('</' + list + '>'); list = null; } }
    while (i < lines.length) {
      var l = lines[i], m;
      if (/^```/.test(l)) {
        close(); var code = []; i++;
        while (i < lines.length && !/^```/.test(lines[i])) code.push(lines[i++]);
        i++; out.push('<pre><code>' + esc(code.join('\n')) + '</code></pre>'); continue;
      }
      if ((m = /^(#{1,6})\s+(.*)$/.exec(l))) { close(); out.push('<h' + m[1].length + '>' + inline(m[2]) + '</h' + m[1].length + '>'); }
      else if ((m = /^\s*[-*]\s+(?:\[( |x)\]\s+)?(.*)$/.exec(l))) {
        if (list !== 'ul') { close(); out.push('<ul>'); list = 'ul'; }
        var box = m[1] === undefined ? '' : '<input type="checkbox" disabled' + (m[1] === 'x' ? ' checked' : '') + '> ';
        out.push('<li>' + box + inline(m[2]) + '</li>');
      }
      else if ((m = /^\s*\d+\.\s+(.*)$/.exec(l))) {
        if (list !== 'ol') { close(); out.push('<ol>'); list = 'ol'; }
        out.push('<li>' + inline(m[1]) + '</li>');
      }
      else if ((m = /^>\s?(.*)$/.exec(l))) { close(); out.push('<blockquote class="border-start ps-2 text-body-secondary">' + inline(m[1]) + '</blockquote>'); }
      else if (/^\s*$/.test(l)) { close(); }
      else { close(); out.push('<p class="mb-2">' + inline(l) + '</p>'); }
      i++;
    }
    close();
    return out.join('\n');
  }

  var TOOLS = [
    ['bi-type-bold', 'Bold', '**', '**', 'bold'],
    ['bi-type-italic', 'Italic', '*', '*', 'italic'],
    ['bi-code', 'Code', '`', '`', 'code'],
    ['bi-link-45deg', 'Link', '[', '](https://)', 'text'],
    ['bi-type-h2', 'Heading', '## ', '', 'Heading', true],
    ['bi-list-ul', 'List', '- ', '', 'item', true],
    ['bi-list-check', 'Checklist', '- [ ] ', '', 'task', true],
    ['bi-quote', 'Quote', '> ', '', 'quote', true]
  ];

  function init(ta) {
    var wrap = document.createElement('div');
    wrap.className = 'border rounded';
    var bar = document.createElement('div');
    bar.className = 'd-flex align-items-center gap-1 border-bottom p-1';
    var preview = document.createElement('div');
    preview.className = 'p-2 overflow-auto';
    preview.style.minHeight = ta.getAttribute('rows') ? ta.rows * 1.5 + 'rem' : '12rem';
    preview.hidden = true;

    function mkBtn(html, title, fn) {
      var b = document.createElement('button');
      b.type = 'button'; b.className = 'btn btn-sm btn-outline-secondary border-0';
      b.title = title; b.innerHTML = html; b.addEventListener('click', fn); return b;
    }
    TOOLS.forEach(function (t) {
      bar.appendChild(mkBtn('<i class="bi ' + t[0] + '"></i>', t[1], function () {
        var s = ta.selectionStart, e = ta.selectionEnd, v = ta.value;
        var sel = v.slice(s, e) || t[4];
        if (t[5] && s > 0 && v[s - 1] !== '\n') { t = t.slice(); t[2] = '\n' + t[2]; }
        ta.setRangeText(t[2] + sel + t[3], s, e, 'end');
        ta.focus();
      }));
    });
    var sp = document.createElement('span'); sp.className = 'flex-grow-1'; bar.appendChild(sp);
    var toggle = mkBtn('Preview', 'Toggle preview', function () {
      var show = preview.hidden;
      if (show) preview.innerHTML = ta.value.trim() ? render(ta.value) : '<span class="text-body-secondary">Nothing to preview</span>';
      preview.hidden = !show; ta.hidden = show;
      toggle.textContent = show ? 'Write' : 'Preview';
      bar.querySelectorAll('button').forEach(function (b) { if (b !== toggle) b.disabled = show; });
    });
    bar.appendChild(toggle);

    ta.parentNode.insertBefore(wrap, ta);
    wrap.appendChild(bar); wrap.appendChild(ta); wrap.appendChild(preview);
    ta.classList.add('border-0', 'rounded-0');
    ta.style.resize = 'vertical';
    ta.addEventListener('keydown', function (e) {
      if ((e.ctrlKey || e.metaKey) && (e.key === 'b' || e.key === 'i')) {
        e.preventDefault(); bar.children[e.key === 'b' ? 0 : 1].click();
      }
    });
  }
  document.querySelectorAll('textarea[data-md-editor]').forEach(init);
  document.querySelectorAll('[data-md]').forEach(function (el) {
    el.innerHTML = render(el.textContent.replace(/\r/g, ''));
  });
})();
