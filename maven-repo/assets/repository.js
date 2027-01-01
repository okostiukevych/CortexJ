(() => {
  const byId = id => document.getElementById(id);
  const menu = byId('navigation');
  const toggle = byId('toggle');
  function showMenu(open) {
    menu.classList.toggle('open', open);
    toggle.setAttribute('aria-expanded', String(open));
  }
  toggle.onclick = () => showMenu(!menu.classList.contains('open'));
  document.addEventListener('click', event => {
    if (!toggle.contains(event.target)) showMenu(false);
  });
  document.addEventListener('keydown', event => {
    if (event.key === 'Escape' && menu.classList.contains('open')) {
      showMenu(false);
      toggle.focus();
    }
  });

  let timeout;
  function notify(message) {
    byId('notice').textContent = message;
    clearTimeout(timeout);
    timeout = setTimeout(() => byId('notice').textContent = '', 2000);
  }
  document.addEventListener('click', async event => {
    const button = event.target.closest('button[data-copy]');
    if (!button) return;
    const value = button.dataset.coordinate || byId(button.dataset.copy).textContent;
    try {
      await navigator.clipboard.writeText(value);
      const icon = button.querySelector('use');
      icon.setAttribute('href', '#check');
      setTimeout(() => icon.setAttribute('href', '#copy'), 1600);
      notify(button.dataset.coordinate ? 'Coordinate copied' : 'Copied to clipboard');
    } catch {
      window.prompt('Copy this text', value);
    }
  });

  const address = byId('address').textContent;
  const snippet = byId('snippet');
  const xml = snippet.textContent;
  const formats = byId('formats').querySelectorAll('button');
  let format = 'maven';
  function updateSnippet() {
    const java = byId('jdk').querySelector(':checked').value;
    const starter = 'cortexj-starter-java' + java;
    const isMaven = format === 'maven';
    const filename = isMaven ? 'pom.xml' : format === 'kotlin' ? 'build.gradle.kts' : 'build.gradle';
    const text = isMaven ? xml.replace('cortexj-starter-java21', starter) : format === 'groovy' ?
`repositories {
    mavenCentral()
    maven { url = uri("${address}") }
}

dependencies {
    implementation platform("io.cortexj:cortexj-bom:${catalog.bom.version}")
    implementation "io.cortexj:${starter}"
}` :
`repositories {
    mavenCentral()
    maven { url = uri("${address}") }
}

dependencies {
    implementation(platform("io.cortexj:cortexj-bom:${catalog.bom.version}"))
    implementation("io.cortexj:${starter}")
}`;
    snippet.replaceChildren();
    for (const token of text.split(/(<\/?[A-Za-z]+>|"[^"]+"|\b(?:repositories|mavenCentral|maven|dependencies|implementation|platform|uri)\b)/g)) {
      if (token.trim() === '') {
        snippet.append(token);
        continue;
      }
      const span = document.createElement('span');
      span.className = token.startsWith('<') || (!isMaven && /^\w+$/.test(token)) ? 'tag' : 'value';
      span.textContent = token;
      snippet.append(span);
    }
    byId('filename').textContent = filename;
    byId('starter').textContent = starter;
    byId('hint').textContent = isMaven ?
      'Merge the sections into your pom.xml. Keep existing repositories and dependencies.' :
      'Merge these blocks into ' + filename + '. If repositories are centralized, put the repository in dependencyResolutionManagement in your settings file.';
    for (const tab of formats) tab.setAttribute('aria-pressed', String(tab.dataset.format === format));
    snippet.parentElement.scrollLeft = 0;
  }
  for (const tab of formats) tab.onclick = () => {
    format = tab.dataset.format;
    updateSnippet();
  };
  byId('jdk').onchange = updateSnippet;
  updateSnippet();

  const labels = {
    runtime: 'Runtime', data: 'Data', experiments: 'Experiments', lab: 'Lab & Notebook',
    tensor: 'Tensor & Autograd', research: 'Research & NN', train: 'Train & PEFT',
    eval: 'Eval', bom: 'BOM', parent: 'Parent'
  };
  const filter = byId('track');
  const search = byId('search');
  const rows = byId('rows');
  const first = ['bom', 'starter-java8', 'starter-java11', 'starter-java17', 'starter-java21', 'starter-java25', 'cli', 'cli-parquet'];
  const priority = name => first.includes(name) ? first.indexOf(name) : first.length;
  const artifacts = [];
  for (const [track, {version, modules}] of Object.entries(catalog)) {
    const label = labels[track];
    filter.add(new Option(label, track));
    for (const name of modules) {
      const id = 'cortexj-' + name;
      const coordinate = 'io.cortexj:' + id + ':' + version;
      artifacts.push({track, name, id, version, coordinate, keywords: (coordinate + ' ' + label).toLowerCase()});
    }
  }
  artifacts.sort((a,b) => priority(a.name) - priority(b.name) || a.id.localeCompare(b.id));
  function rowFor({id, track, version, coordinate}) {
    const row = document.createElement('tr');
    const cell = row.insertCell();
    cell.innerHTML = '<div class="name"><svg aria-hidden="true"><use href="#box"/></svg><code></code><button data-copy=""><svg aria-hidden="true"><use href="#copy"/></svg></button></div>';
    cell.querySelector('code').textContent = id;
    const copy = cell.querySelector('button');
    copy.dataset.coordinate = coordinate;
    copy.title = 'Copy ' + coordinate;
    copy.setAttribute('aria-label', copy.title);
    row.insertCell().textContent = labels[track];
    row.insertCell().textContent = version;
    const files = document.createElement('div');
    files.className = 'files';
    row.insertCell().append(files);
    for (const ext of ['pom','jar']) {
      if (ext === 'jar' && (track === 'parent' || track === 'bom')) continue;
      const link = document.createElement('a');
      link.href = `io/cortexj/${id}/${version}/${id}-${version}.${ext}`;
      link.download = '';
      link.setAttribute('aria-label', 'Download ' + id + ' ' + ext.toUpperCase());
      link.innerHTML = '<svg aria-hidden="true"><use href="#down"/></svg>' + ext.toUpperCase();
      files.append(link);
    }
    return row;
  }
  const more = byId('more');
  let results;
  function appendRows(amount) {
    const start = rows.rows.length;
    for (const item of results.slice(start, start + amount)) rows.append(rowFor(item));
    const remaining = results.length - rows.rows.length;
    more.hidden = remaining === 0;
    more.textContent = `Show ${Math.min(remaining, 16)} more`;
  }
  function updateResults() {
    const words = search.value.trim().toLowerCase().split(/\s+/);
    results = artifacts.filter(a => (!filter.value || a.track === filter.value) &&
      words.every(word => a.keywords.includes(word)));
    rows.replaceChildren();
    byId('total').textContent = `${results.length} of ${artifacts.length} artifacts`;
    byId('empty').hidden = results.length !== 0;
    appendRows(8);
  }
  search.oninput = filter.onchange = updateResults;
  more.onclick = () => {
    const start = rows.rows.length;
    appendRows(16);
    rows.rows[start].querySelector('button').focus({preventScroll:true});
    rows.rows[start].scrollIntoView({block:'nearest'});
  };
  byId('reset').onclick = () => {
    filter.value = search.value = '';
    updateResults();
    search.focus();
  };
  updateResults();
  byId('browser').hidden = false;
})();
