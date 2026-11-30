package io.zer0.muse.ui.markdown.card

internal object StructuredCardMarkup {
    // Keep model text out of the document source. The script only renders validated data as text nodes.
    fun html(expanded: Boolean): String = """
        <section class="m-shell structured-card ${if (expanded) "expanded" else "compact"}">
          <p class="m-lead summary" dir="auto" hidden></p>
          <p class="m-caption progress" aria-live="polite" hidden></p>
          <div class="entries"></div>
          <p class="m-caption feedback" role="status" hidden></p>
        </section>
        <style>
          .structured-card {font-family:var(--muse-sans);color:var(--muse-fg);padding:var(--muse-s2);}
          .structured-card [hidden] {display:none;}
          .structured-card .summary {margin:0 0 var(--muse-s2);overflow-wrap:anywhere;}
          .structured-card .progress {margin:0 0 var(--muse-s2);}
          .structured-card .comparison-row {border-block-start:1px solid var(--muse-border);padding-block:var(--muse-s2);}
          .structured-card .comparison-row h3 {margin:0 0 var(--muse-s1);}
          .structured-card dl {display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%, 7rem),1fr));gap:var(--muse-s2);margin:0;}
          .structured-card.compact dl {grid-template-columns:repeat(2,minmax(0,1fr));}
          .structured-card .option {min-width:0;padding:var(--muse-s2);border-radius:var(--muse-radius-lg);background:var(--muse-surface-2,var(--muse-surface));}
          .structured-card dt {font-weight:600;color:var(--muse-muted);}
          .structured-card dd {margin:var(--muse-s1) 0 0;}
          .structured-card h3,.structured-card dt,.structured-card dd,.structured-card .item-text {overflow-wrap:anywhere;}
          .structured-card ol {list-style:none;margin:0;padding:0;}
          .structured-card .item {display:flex;align-items:center;gap:var(--muse-s2);min-height:44px;border-block-start:1px solid var(--muse-border);}
          .structured-card .item-text {padding-block:var(--muse-s2);min-width:0;}
          .structured-card .item input {flex:none;accent-color:var(--muse-accent);inline-size:1.25em;block-size:1.25em;margin:0;}
          .structured-card .item input:checked + .item-text .item-label {color:var(--muse-muted);text-decoration:line-through;}
          .structured-card .item-detail {display:block;color:var(--muse-muted);font-size:.875em;margin-top:var(--muse-s1);}
          .structured-card .compact-text {display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:2;overflow:hidden;}
          .structured-card .feedback {color:var(--muse-danger);}
        </style>
        <script>$SCRIPT</script>
    """.trimIndent()

    private const val SCRIPT = """
(() => {
  const root = document.querySelector('.structured-card');
  const summary = root.querySelector('.summary');
  const progress = root.querySelector('.progress');
  const entries = root.querySelector('.entries');
  const feedback = root.querySelector('.feedback');
  const expanded = root.classList.contains('expanded');
  let current = null;
  let displayedData = '';
  const inputs = new Map();
  const text = (tag, value, className = '') => {
    const el = document.createElement(tag);
    el.dir = 'auto';
    el.className = className;
    el.textContent = value;
    return el;
  };
  function renderComparison(data) {
    const rows = expanded ? data.rows : data.rows.slice(0, 2);
    for (const row of rows) {
      const group = document.createElement('section');
      group.className = 'comparison-row';
      group.append(text('h3', row.label, 'm-heading'));
      const options = document.createElement('dl');
      data.options.forEach((name, i) => {
        const option = document.createElement('div');
        option.className = 'option';
        option.append(text('dt', name), text('dd', row.values[i], expanded ? '' : 'compact-text'));
        options.append(option);
      });
      group.append(options);
      entries.append(group);
    }
  }
  function renderChecklist(data) {
    const list = document.createElement('ol');
    for (const item of expanded ? data.items : data.items.slice(0, 3)) {
      const li = document.createElement('li');
      const label = document.createElement('label');
      label.className = 'item';
      const box = document.createElement('input');
      box.type = 'checkbox';
      const copy = document.createElement('span');
      copy.className = 'item-text';
      copy.append(text('span', item.label, expanded ? 'item-label' : 'item-label compact-text'));
      if (expanded && item.detail) copy.append(text('span', item.detail, 'item-detail'));
      box.addEventListener('change', () => {
        const checked = box.checked;
        const saved = typeof MuseChecklist !== 'undefined' && MuseChecklist.setChecked(item.id, checked);
        feedback.hidden = saved;
        feedback.textContent = saved ? '' : current.saveError;
        if (saved) {
          const ids = new Set(current.checked);
          if (checked) ids.add(item.id); else ids.delete(item.id);
          current = {...current, checked: [...ids]};
          updateChecks(current);
        } else {
          box.checked = !checked;
        }
      });
      label.append(box, copy);
      li.append(label);
      list.append(li);
      inputs.set(item.id, box);
    }
    entries.append(list);
  }
  function updateChecks(payload) {
    const checked = new Set(payload.checked);
    const total = payload.data.items.length;
    const done = payload.data.items.filter(item => checked.has(item.id)).length;
    progress.textContent = payload.progress.replace('{done}', done).replace('{total}', total);
    progress.hidden = false;
    for (const [id, box] of inputs) {
      box.checked = checked.has(id);
      box.disabled = !payload.editable;
    }
  }
  function render(payload) {
    if (!payload || !payload.data) return;
    current = payload;
    const data = payload.data;
    const key = JSON.stringify(data);
    if (key !== displayedData) {
      displayedData = key;
      inputs.clear();
      entries.replaceChildren();
      summary.textContent = data.summary || '';
      summary.hidden = !data.summary;
      summary.classList.toggle('compact-text', !expanded && !!data.summary);
      if (data.items) renderChecklist(data); else renderComparison(data);
    }
    if (data.items) updateChecks(payload);
  }
  render(window.muse.getJSON());
  window.muse.data.onChange(render);
})();
"""
}
