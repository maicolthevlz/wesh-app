// WESH Pocket (WESH NEXT Block E): the offline library. Items live in the app's private storage;
// the licence the person states decides whether WESH offers to pass an item on.

export function formatSize(bytes) {
  if (!Number.isFinite(bytes) || bytes < 0) return '';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1048576) return `${Math.round(bytes / 1024)} KB`;
  if (bytes < 1073741824) return `${(bytes / 1048576).toFixed(1)} MB`;
  return `${(bytes / 1073741824).toFixed(2)} GB`;
}

/** Complete files posted in a group or zone, newest first, ready to keep in Pocket. */
export function completeFiles(messages) {
  return (messages || []).filter(message => message.file?.state === 'complete')
    .sort((a, b) => b.time - a.time)
    .map(message => ({id: message.id, name: message.body || 'archivo', size: message.file.size}));
}

export function createPocketView(bridge, chat) {
  let target, back = null, data = null, query = '', category = '', status = '', busy = false;
  let adding = '', editing = null, sharing = null, groups = [], groupFiles = null, pickedGroup = '', timer = 0;

  const say = text => { status = text; const node = target?.querySelector('#pocket-status'); if (node) node.textContent = text; };

  function detailsForm(item, submit) {
    const categories = data?.categories || [];
    const licenses = data?.licenses || [];
    return `<label for="pocket-title">Título</label><input id="pocket-title" maxlength="120" value="${esc(item?.title || '')}"
        placeholder="Si lo dejas vacío, se usa el nombre del archivo">
      <label for="pocket-category">Categoría</label><select id="pocket-category" required>
        ${categories.map(c => `<option value="${esc(c.key)}" ${(item?.category || category || 'document') === c.key ? 'selected' : ''}>${esc(c.label)}</option>`).join('')}</select>
      <label for="pocket-license">Licencia</label><select id="pocket-license" required>
        <option value="">Elige la licencia</option>
        ${licenses.map(l => `<option value="${esc(l.key)}" ${item?.license === l.key ? 'selected' : ''}>${esc(l.label)}</option>`).join('')}</select>
      <p class="mut sm">Si no sabes la licencia, elige “No sé la licencia”: el archivo queda solo en tu teléfono.</p>
      <label for="pocket-author">Autor (opcional)</label><input id="pocket-author" maxlength="120" value="${esc(item?.author || '')}">
      <label for="pocket-description">Descripción (opcional)</label><textarea id="pocket-description" rows="2" maxlength="1000">${esc(item?.description || '')}</textarea>
      <button class="btn p" type="submit">${esc(submit)}</button>`;
  }

  function addScreen() {
    if (adding === 'device') return `<form id="pocket-import" class="stack box"><h2 class="sec">Desde este teléfono</h2>
      ${detailsForm(null, 'Elegir archivo y guardar')}
      <button class="btn q" type="button" data-pocket="cancel">Cancelar</button></form>`;
    if (adding === 'group') return `<form id="pocket-group" class="stack box"><h2 class="sec">Desde una zona o grupo</h2>
      <label for="pocket-group-id">Zona o grupo</label><select id="pocket-group-id" data-pocket-change="group">
        <option value="">Elige</option>${groups.map(g => `<option value="${esc(g.id)}" ${pickedGroup === g.id ? 'selected' : ''}>${esc(g.name)}</option>`).join('')}</select>
      ${groupFiles ? (groupFiles.length ? `<label for="pocket-message">Archivo descargado</label><select id="pocket-message" required>
        ${groupFiles.map(f => `<option value="${esc(f.id)}">${esc(f.name)} · ${esc(formatSize(f.size))}</option>`).join('')}</select>
        ${detailsForm(null, 'Guardar en Pocket')}` : '<p class="empty">No hay archivos completos en esa conversación.</p>') : ''}
      <button class="btn q" type="button" data-pocket="cancel">Cancelar</button></form>`;
    return '';
  }

  function itemCard(item) {
    if (editing === item.id) return `<form id="pocket-edit" class="stack box">${detailsForm(item, 'Guardar cambios')}
      <button class="btn q" type="button" data-pocket="cancel">Cancelar</button></form>`;
    return `<article class="box stack"><h3>${esc(item.title)}</h3>
      <p class="mut sm">${esc(item.categoryLabel)} · ${esc(formatSize(item.size))}${item.author ? ` · ${esc(item.author)}` : ''} · ${esc(item.licenseLabel)}</p>
      ${item.description ? `<p>${esc(item.description)}</p>` : ''}
      <p class="mut sm">${esc(item.licenseNote)}</p>
      <div class="bt"><button class="btn q sm" data-pocket="open" data-id="${esc(item.id)}">Abrir con…</button>
        ${item.shareBlocked ? '' : `<button class="btn q sm" data-pocket="share" data-id="${esc(item.id)}">Compartir en una zona</button>`}
        <button class="btn q sm" data-pocket="edit" data-id="${esc(item.id)}">Editar</button>
        <button class="btn q sm d" data-pocket="remove" data-id="${esc(item.id)}">Borrar</button></div>
      ${item.shareBlocked && item.licenseNote !== item.shareBlocked ? `<p class="mut sm">${esc(item.shareBlocked)}</p>` : ''}
      ${sharing === item.id ? `<form id="pocket-share" class="bt" data-id="${esc(item.id)}"><select id="pocket-share-group" required aria-label="Zona">
          <option value="">Elige una zona</option>${groups.filter(g => g.zone).map(g => `<option value="${esc(g.id)}">${esc(g.name)}</option>`).join('')}</select>
        <button class="btn p sm" type="submit">Enviar</button></form>` : ''}
    </article>`;
  }

  function render() {
    if (!target) return;
    const items = data?.items || [];
    const categories = data?.categories || [];
    target.innerHTML = `<header class="hd"><button class="btn q" data-pocket="back" aria-label="Volver">${ic('back')}</button><h1>Pocket</h1></header>
      <div class="pad stack">
        <p class="mut sm">Tu biblioteca sin internet: libros, documentos, mapas, cursos y paquetes guardados en este teléfono.
          ${data ? `${data.total} ${data.total === 1 ? 'elemento' : 'elementos'} · ${esc(formatSize(data.used))} usados · ${esc(formatSize(data.free))} libres` : ''}</p>
        ${adding ? addScreen() : `<div class="bt"><button class="btn p" data-pocket="add-device">${ic('plus')} Desde el teléfono</button>
          <button class="btn q" data-pocket="add-group">${ic('grid')} Desde una zona</button></div>`}
        <input id="pocket-search" type="search" placeholder="Buscar en Pocket" value="${esc(query)}" aria-label="Buscar">
        <div class="seg"><button data-pocket="category" data-key="" aria-pressed="${!category}">Todo</button>
          ${categories.map(c => `<button data-pocket="category" data-key="${esc(c.key)}" aria-pressed="${category === c.key}">${esc(c.label)}${data.counts?.[c.key] ? ` (${data.counts[c.key]})` : ''}</button>`).join('')}</div>
        <section class="stack" id="pocket-items">${items.map(itemCard).join('') || `<p class="empty">${query || category ? 'Nada coincide con tu búsqueda.' : 'Pocket está vacío.'}</p>`}</section>
        <p class="mut sm">Mapas sin conexión (OpenStreetMap) y bibliotecas Kiwix: evaluados, todavía no incluidos. Puedes guardar sus archivos aquí, pero WESH aún no los muestra por dentro.</p>
        <p role="status" id="pocket-status">${esc(status)}</p>
      </div>`;
    target.onclick = onClick;
    target.onsubmit = onSubmit;
    target.onchange = onChange;
    target.oninput = onInput;
  }

  async function load() {
    data = await bridge.list({query, category});
    render();
  }

  async function loadGroups() {
    if (!chat?.listGroups) return;
    groups = ((await chat.listGroups()).groups || []).filter(g => g.active !== false);
  }

  function details() {
    const value = selector => target.querySelector(selector)?.value ?? '';
    return {title: value('#pocket-title').trim(), category: value('#pocket-category'), license: value('#pocket-license'),
      author: value('#pocket-author').trim(), description: value('#pocket-description').trim()};
  }

  async function task(work, done) {
    busy = true;
    try { const message = await work(); status = typeof message === 'string' ? message : done; await load(); }
    catch (error) { say(error?.message || 'No se pudo completar.'); }
    finally { busy = false; }
  }

  async function onClick(event) {
    const button = event.target.closest('[data-pocket]');
    if (!button || busy) return;
    const {pocket: action, id} = button.dataset;
    status = '';
    switch (action) {
      case 'back': return back?.();
      case 'cancel': adding = ''; editing = null; groupFiles = null; pickedGroup = ''; return render();
      case 'add-device': adding = 'device'; return render();
      case 'add-group':
        adding = 'group';
        try { await loadGroups(); } catch { say('No se pudieron cargar tus zonas y grupos.'); }
        return render();
      case 'category': category = button.dataset.key; return load().catch(() => say('No se pudo buscar.'));
      case 'edit': editing = id; return render();
      case 'open': return task(() => bridge.open({id}), '');
      case 'remove':
        if (!confirm('¿Borrar este elemento de Pocket? Se borra el archivo de este teléfono.')) return;
        return task(() => bridge.remove({id}), 'Borrado de Pocket.');
      case 'share':
        try { await loadGroups(); } catch { return say('No se pudieron cargar tus zonas.'); }
        if (!groups.some(g => g.zone)) return say('Todavía no participas en ninguna zona.');
        sharing = sharing === id ? null : id;
        return render();
    }
  }

  async function onChange(event) {
    if (event.target.dataset.pocketChange !== 'group') return;
    pickedGroup = event.target.value;
    groupFiles = null;
    if (pickedGroup) {
      try { groupFiles = completeFiles((await chat.listGroupMessages({group: pickedGroup})).messages); }
      catch { say('No se pudieron leer los archivos de esa conversación.'); }
    }
    render();
  }

  function onInput(event) {
    if (event.target.id !== 'pocket-search') return;
    query = event.target.value;
    clearTimeout(timer);
    timer = setTimeout(async () => {
      try {
        data = await bridge.list({query, category});
        const list = target?.querySelector('#pocket-items');
        if (list) list.innerHTML = data.items.map(itemCard).join('') || '<p class="empty">Nada coincide con tu búsqueda.</p>';
      } catch { say('No se pudo buscar.'); }
    }, 250);
  }

  async function onSubmit(event) {
    event.preventDefault();
    if (busy) return;
    const form = event.target;
    switch (form.id) {
      case 'pocket-import': {
        const values = details();
        if (!values.license) return say('Elige la licencia.');
        return task(async () => { const result = await bridge.importFile(values); if (result?.added) adding = ''; }, 'Guardado en Pocket.');
      }
      case 'pocket-group': {
        const values = details();
        if (!values.license) return say('Elige la licencia.');
        const messageId = target.querySelector('#pocket-message')?.value;
        return task(async () => { await bridge.fromGroup({...values, group: pickedGroup, messageId}); adding = ''; groupFiles = null; }, 'Guardado en Pocket.');
      }
      case 'pocket-edit': {
        const values = details();
        if (!values.license) return say('Elige la licencia.');
        return task(async () => { await bridge.update({...values, id: editing}); editing = null; }, 'Cambios guardados.');
      }
      case 'pocket-share': {
        const group = target.querySelector('#pocket-share-group')?.value;
        if (!group) return say('Elige una zona.');
        return task(async () => {
          const result = await bridge.shareToGroup({id: form.dataset.id, group});
          sharing = null;
          if (result?.unreachable) return `Enviado. ${result.unreachable} ${result.unreachable === 1 ? 'persona no está' : 'personas no están'} en tus contactos y lo recibirán de otros miembros.`;
        }, 'Enviado a la zona. Lo recibirán cuando estén conectados.');
      }
    }
  }

  return {
    async mount(element, onBack) {
      target = element;
      back = onBack;
      render();
      try { await load(); } catch { say('No se pudo abrir Pocket.'); }
    },
    unmount() {
      clearTimeout(timer);
      if (target) target.onclick = target.onsubmit = target.onchange = target.oninput = null;
      target = null;
    }
  };
}
