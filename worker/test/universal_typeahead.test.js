import test from 'node:test';
import assert from 'node:assert/strict';
import { chromium } from '@playwright/test';
import {
  inspectLiveFormDom,
  hydrateDynamicComboboxOptions,
  planUniversalControls,
  applyUniversalControlActions,
} from '../src/universal_form.js';

/**
 * Typeahead / searchable dropdowns in real Chromium: inspect -> hydrate -> plan -> apply, then read the live DOM.
 * A verified answer typed into an <input role="combobox"> only counts once the widget took a single exact match from
 * the suggestions it actually rendered. A similar suggestion, no suggestion, an ambiguous one or a refused click is a
 * required selection gap, never typed free text reported as filled.
 */

async function runEngine(html, pkgOverrides, readState) {
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage();
    await page.setContent(html);
    const dom = await inspectLiveFormDom(page);
    await hydrateDynamicComboboxOptions(page, dom);
    const pkg = { profileFacts: {}, confirmedAnswers: [], ...pkgOverrides };
    const planned = planUniversalControls(dom, pkg);
    const applied = await applyUniversalControlActions(page, planned, pkg);
    const state = await page.evaluate(readState);
    return { dom, planned, applied, state };
  } finally {
    await browser.close();
  }
}

const gapFor = (applied, questionText) => (applied?.selectionGaps ?? []).filter((g) => g.questionText === questionText);

/**
 * React-Select v5 (AsyncSelect, menuPortalTarget=document.body) markup and behaviour, without React: the input is
 * role="combobox" with aria-autocomplete="list" and gets aria-controls only while the menu is open; the menu is
 * mounted into <body> only while open; suggestions arrive asynchronously after each keystroke (stale responses are
 * dropped); a click on an option sets the single value, the hidden input and clears the typed text; blur clears
 * the typed text and closes the menu.
 */
function reactSelectPage(fields) {
  const markup = fields.map((f, i) => `
  <div class="field">
    <label id="rs-${i}-label" for="react-select-${i}-input">${f.label}</label>
    <div class="rs__container" data-field="${f.name}">
      <span class="rs__a11y" aria-live="polite" aria-atomic="false" aria-relevant="additions text"
            style="position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0);white-space:nowrap"></span>
      <div class="rs__control" style="display:flex;min-width:260px;border:1px solid #ccc;padding:2px 8px">
        <div class="rs__value-container" style="display:grid;flex:1">
          <div class="rs__placeholder" id="react-select-${i}-placeholder" style="grid-area:1/1/2/3;color:#888">Select...</div>
          <div class="rs__input-container" data-value="" style="grid-area:1/1/2/3">
            <input class="rs__input" id="react-select-${i}-input" type="text" role="combobox" aria-autocomplete="list"
                   aria-expanded="false" aria-haspopup="true" aria-required="true"
                   aria-describedby="react-select-${i}-placeholder" autocapitalize="none" autocomplete="off"
                   spellcheck="false" tabindex="0" value="" style="width:100%;border:0;outline:0">
          </div>
        </div>
        <div class="rs__indicators"><span class="rs__indicator-separator"></span>
          <div class="rs__indicator rs__dropdown-indicator" aria-hidden="true">&#9662;</div></div>
      </div>
      <input name="${f.name}" type="hidden" value="">
    </div>
  </div>`).join('');
  return `<!doctype html><html><head><style>
  .rs__menu { position: absolute; background: #fff; border: 1px solid #ccc; min-width: 260px; z-index: 10; }
  .rs__option { padding: 6px 12px; cursor: default; }
  .rs__menu-notice { padding: 6px 12px; color: #999; }
</style></head><body>
<form id="apply" onsubmit="return false">${markup}
  <button type="submit">Submit application</button>
</form>
<script>
  const FIELDS = ${JSON.stringify(fields)};
  document.querySelectorAll('.rs__container').forEach((container, i) => {
    const field = FIELDS[i];
    const input = container.querySelector('input[role="combobox"]');
    const hidden = container.querySelector('input[type="hidden"]');
    const valueContainer = container.querySelector('.rs__value-container');
    const inputContainer = container.querySelector('.rs__input-container');
    const live = container.querySelector('.rs__a11y');
    const listboxId = 'react-select-' + i + '-listbox';
    let menu = null;
    let request = 0;
    let selected = null;
    const closeMenu = () => {
      if (menu) { menu.remove(); menu = null; }
      input.setAttribute('aria-expanded', 'false');
      input.removeAttribute('aria-controls');
    };
    const renderMenu = (content) => {
      if (!menu) {
        menu = document.createElement('div');
        menu.className = 'rs__menu-portal';
        const rect = container.getBoundingClientRect();
        menu.innerHTML = '<div class="rs__menu" style="left:' + rect.left + 'px;top:' + (rect.bottom + window.scrollY) + 'px">'
          + '<div class="rs__menu-list" role="listbox" id="' + listboxId + '"></div></div>';
        document.body.appendChild(menu);
        input.setAttribute('aria-expanded', 'true');
        input.setAttribute('aria-controls', listboxId);
      }
      const list = menu.querySelector('[role="listbox"]');
      list.innerHTML = '';
      if (typeof content === 'string') {
        const notice = document.createElement('div');
        notice.className = 'rs__menu-notice';
        notice.textContent = content;
        list.appendChild(notice);
        return;
      }
      content.forEach((option, n) => {
        const div = document.createElement('div');
        div.className = 'rs__option';
        div.id = 'react-select-' + i + '-option-' + n;
        div.setAttribute('role', 'option');
        div.setAttribute('aria-selected', 'false');
        div.tabIndex = -1;
        div.textContent = option.label;
        div.addEventListener('mousedown', (e) => e.preventDefault());
        div.addEventListener('click', () => {
          selected = option;
          valueContainer.querySelector('.rs__placeholder, .rs__single-value')?.remove();
          const single = document.createElement('div');
          single.className = 'rs__single-value';
          single.style.gridArea = '1/1/2/3';
          single.textContent = option.label;
          valueContainer.insertBefore(single, inputContainer);
          hidden.value = option.value;
          input.value = '';
          inputContainer.dataset.value = '';
          live.textContent = 'option ' + option.label + ', selected.';
          closeMenu();
        });
        list.appendChild(div);
      });
    };
    container.querySelector('.rs__control').addEventListener('mousedown', (e) => {
      if (e.target !== input) e.preventDefault();
      input.focus();
      if (menu) { closeMenu(); return; }
      renderMenu(input.value ? 'Loading...' : 'Type to search');
    });
    input.addEventListener('input', () => {
      inputContainer.dataset.value = input.value;
      const query = input.value.toLowerCase();
      const mine = ++request;
      renderMenu('Loading...');
      setTimeout(() => {
        if (mine !== request || !menu) return;
        const results = field.options.filter((o) => query && o.label.toLowerCase().includes(query));
        renderMenu(results.length ? results : 'No options');
      }, field.latencyMs);
    });
    input.addEventListener('keydown', (e) => { if (e.key === 'Escape') closeMenu(); });
    input.addEventListener('blur', () => {
      input.value = '';
      inputContainer.dataset.value = '';
      request += 1;
      closeMenu();
    });
  });
</script></body></html>`;
}

const readReactSelects = () => Array.from(document.querySelectorAll('.rs__container')).map((c) => ({
  shown: c.querySelector('.rs__single-value')?.textContent.trim() ?? '',
  value: c.querySelector('input[type="hidden"]').value,
  typed: c.querySelector('input[role="combobox"]').value,
}));

const COUNTRIES = [
  { value: 'US', label: 'United States' },
  { value: 'UM', label: 'United States Minor Outlying Islands' },
  { value: 'GB', label: 'United Kingdom' },
  { value: 'AE', label: 'United Arab Emirates' },
];

test('a React-Select async typeahead selects the one exact suggestion, never a similar one', async () => {
  const { dom, planned, applied, state } = await runEngine(
    reactSelectPage([{ label: 'Country of residence*', name: 'country', latencyMs: 350, options: COUNTRIES }]),
    { confirmedAnswers: [{ questionText: 'Country of residence', answerText: '  united   STATES ' }] },
    readReactSelects,
  );

  const control = dom.controls.find((c) => c.label === 'Country of residence*');
  assert.equal(control?.typeahead, true, 'an <input role="combobox"> is captured as a typeahead, not plain text');
  assert.equal(planned.actions.length, 1);
  assert.deepEqual(state[0], { shown: 'United States', value: 'US', typed: '' },
    'the widget took exactly "United States", not "United States Minor Outlying Islands", and not free text');
  assert.deepEqual(applied.selectionGaps, []);
});

test('a typeahead with only similar, or several identical, suggestions is a gap and keeps no typed free text', async () => {
  const { planned, applied, state } = await runEngine(
    reactSelectPage([
      {
        label: 'Current location*',
        name: 'location',
        latencyMs: 250,
        options: [
          { value: 'toronto-on', label: 'Toronto, ON, Canada' },
          { value: 'toronto-oh', label: 'Toronto, OH, USA' },
        ],
      },
      {
        label: 'Preferred office*',
        name: 'office',
        latencyMs: 150,
        options: [
          { value: 'london-uk', label: 'London' },
          { value: 'london-ca', label: 'London' },
          { value: 'londonderry', label: 'Londonderry' },
        ],
      },
    ]),
    {
      profileFacts: { location: 'Toronto' },
      confirmedAnswers: [{ questionText: 'Preferred office', answerText: 'London' }],
    },
    readReactSelects,
  );

  assert.equal(planned.actions.length, 2, 'the verified location fact and the confirmed answer are both attempted');
  assert.deepEqual(state[0], { shown: '', value: '', typed: '' }, 'no similar location was picked and no free text left');
  assert.deepEqual(state[1], { shown: '', value: '', typed: '' }, 'neither identical "London" was picked');

  const location = gapFor(applied, 'Current location*');
  assert.equal(location.length, 1, 'no exact suggestion is a required selection gap');
  assert.equal(location[0].requiredState, 'REQUIRED');
  assert.equal(location[0].category, 'SELECTION_NOT_REFLECTED');
  assert.equal(location[0].questionKey, 'react-select-0-input');
  assert.match(location[0].reason, /OPTION_NOT_FOUND/);
  assert.deepEqual(location[0].options, ['Toronto, ON, Canada', 'Toronto, OH, USA'], 'the gap carries the visible suggestions');

  const office = gapFor(applied, 'Preferred office*');
  assert.equal(office.length, 1, 'two exact suggestions are ambiguous and pick nothing');
  assert.match(office[0].reason, /AMBIGUOUS_OPTION/);
});

/**
 * MUI Autocomplete (v5) markup and behaviour, without React: the input is role="combobox" inside a TextField; the
 * Popper listbox is portalled into <body> only while open and aria-controls points at it only while it has options;
 * options load asynchronously the first time the popup opens and are filtered by the typed text; "No options" is a
 * plain div. clearOnBlur: blur resets the text to the selected option's label, or empties it. With `refuse`, the
 * component is controlled and its value never changes (onChange ignored), so a click on an option only closes it.
 */
function muiAutocompletePage({ label, id, options, refuse = false }) {
  return `<!doctype html><html><head><style>
  .MuiAutocomplete-popper { position: absolute; z-index: 1300; background: #fff; box-shadow: 0 2px 6px #0003; min-width: 260px; }
  .MuiAutocomplete-listbox { list-style: none; margin: 0; padding: 8px 0; max-height: 40vh; overflow: auto; }
  .MuiAutocomplete-option { padding: 6px 16px; cursor: pointer; }
  .MuiAutocomplete-noOptions, .MuiAutocomplete-loading { padding: 14px 16px; color: #666; }
  .MuiOutlinedInput-notchedOutline legend { visibility: hidden; height: 11px; padding: 0; }
</style></head><body>
<form onsubmit="return false">
  <div class="MuiAutocomplete-root MuiAutocomplete-hasPopupIcon">
    <div class="MuiFormControl-root MuiTextField-root" style="position:relative;display:inline-flex;flex-direction:column">
      <label class="MuiInputLabel-root MuiInputLabel-formControl" data-shrink="false" for="${id}" id="${id}-label">${label}<span aria-hidden="true" class="MuiInputLabel-asterisk"> *</span></label>
      <div class="MuiInputBase-root MuiOutlinedInput-root MuiAutocomplete-inputRoot" style="display:flex;min-width:260px;border:1px solid #bbb;padding:6px">
        <input aria-invalid="false" autocomplete="off" id="${id}" type="text" class="MuiInputBase-input MuiOutlinedInput-input MuiAutocomplete-input"
               aria-autocomplete="list" aria-expanded="false" autocapitalize="none" spellcheck="false" role="combobox" required value=""
               style="flex:1;border:0;outline:0">
        <div class="MuiAutocomplete-endAdornment">
          <button class="MuiAutocomplete-popupIndicator" tabindex="-1" type="button" aria-label="Open" title="Open">&#9662;</button>
        </div>
        <fieldset aria-hidden="true" class="MuiOutlinedInput-notchedOutline" style="position:absolute;inset:0;margin:0;border:0;pointer-events:none"><legend><span>${label} *</span></legend></fieldset>
      </div>
    </div>
  </div>
  <button type="submit">Submit application</button>
</form>
<script>
  const OPTIONS = ${JSON.stringify(options)};
  const REFUSE = ${JSON.stringify(refuse)};
  const input = document.getElementById(${JSON.stringify(id)});
  const listboxId = input.id + '-listbox';
  let loaded = null;
  let loading = false;
  let popper = null;
  let value = null;
  const close = () => {
    if (popper) { popper.remove(); popper = null; }
    input.setAttribute('aria-expanded', 'false');
    input.removeAttribute('aria-controls');
  };
  const render = () => {
    if (!popper) {
      popper = document.createElement('div');
      popper.className = 'MuiPopper-root MuiAutocomplete-popper';
      popper.setAttribute('role', 'presentation');
      const rect = input.getBoundingClientRect();
      popper.style.left = rect.left + 'px';
      popper.style.top = (rect.bottom + window.scrollY + 8) + 'px';
      document.body.appendChild(popper);
      input.setAttribute('aria-expanded', 'true');
    }
    const paper = '<div class="MuiPaper-root MuiAutocomplete-paper">';
    if (loading) { popper.innerHTML = paper + '<div class="MuiAutocomplete-loading">Loading…</div></div>'; input.removeAttribute('aria-controls'); return; }
    const typed = value && input.value === value.label ? '' : input.value.toLowerCase();
    const shown = (loaded || []).filter((o) => o.label.toLowerCase().includes(typed));
    if (!shown.length) { popper.innerHTML = paper + '<div class="MuiAutocomplete-noOptions">No options</div></div>'; input.removeAttribute('aria-controls'); return; }
    popper.innerHTML = paper + '<ul role="listbox" class="MuiAutocomplete-listbox" id="' + listboxId + '" aria-labelledby="' + input.id + '-label"></ul></div>';
    input.setAttribute('aria-controls', listboxId);
    const ul = popper.querySelector('ul');
    shown.forEach((option, n) => {
      const li = document.createElement('li');
      li.id = input.id + '-option-' + n;
      li.setAttribute('role', 'option');
      li.setAttribute('tabindex', '-1');
      li.dataset.optionIndex = String(n);
      li.setAttribute('aria-disabled', 'false');
      li.setAttribute('aria-selected', String(value === option));
      li.className = 'MuiAutocomplete-option';
      li.textContent = option.label;
      li.addEventListener('click', () => {
        if (!REFUSE) { value = option; input.value = option.label; }
        close();
      });
      ul.appendChild(li);
    });
  };
  const open = () => {
    render();
    if (!loaded && !loading) {
      loading = true;
      render();
      setTimeout(() => { loading = false; loaded = OPTIONS; if (popper) render(); }, 300);
    }
  };
  input.addEventListener('mousedown', () => { if (!popper) open(); });
  input.addEventListener('input', () => { if (!input.value && !REFUSE) value = null; open(); render(); });
  input.addEventListener('keydown', (e) => { if (e.key === 'Escape') close(); });
  input.addEventListener('blur', () => { input.value = value ? value.label : ''; close(); });
  document.querySelector('.MuiAutocomplete-root').addEventListener('mousedown', (e) => { if (e.target !== input) e.preventDefault(); });
</script></body></html>`;
}

const LANGUAGES = [
  { label: 'JavaScript' },
  { label: 'Java' },
  { label: 'TypeScript' },
  { label: 'Kotlin' },
];

const readMui = () => ({ text: document.querySelector('input[role="combobox"]').value });

test('an MUI Autocomplete selects the exact option ("Java", not "JavaScript") and keeps it after blur', async () => {
  const { dom, planned, applied, state } = await runEngine(
    muiAutocompletePage({ label: 'Primary programming language', id: 'lang', options: LANGUAGES }),
    { confirmedAnswers: [{ questionText: 'Primary programming language', answerText: 'java' }] },
    readMui,
  );

  assert.equal(dom.controls.find((c) => c.idAttr === 'lang')?.typeahead, true);
  assert.equal(planned.actions.length, 1);
  assert.deepEqual(state, { text: 'Java' });
  assert.deepEqual(applied.selectionGaps, []);
});

test('an MUI Autocomplete that does not take the clicked option is a gap, though the typed text matched', async () => {
  const { applied, state } = await runEngine(
    muiAutocompletePage({ label: 'Primary programming language', id: 'lang', options: LANGUAGES, refuse: true }),
    { confirmedAnswers: [{ questionText: 'Primary programming language', answerText: 'Kotlin' }] },
    readMui,
  );

  assert.deepEqual(state, { text: '' }, 'the controlled Autocomplete kept no value');
  const gaps = gapFor(applied, 'Primary programming language *');
  assert.equal(gaps.length, 1, 'typed text that equals the answer is not a selection');
  assert.equal(gaps[0].questionKey, 'lang');
  assert.match(gaps[0].reason, /NOT_REFLECTED/);
});
