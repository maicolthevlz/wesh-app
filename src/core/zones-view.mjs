// WESH Zones 2.0 (WESH NEXT Block E). Everything shown comes from the zone's signed shared log on
// this phone; changes are signed here and reach the other members over their verified sessions.
import {
  ZONE_TABS, roleLabel, canModerate, expiryLabel, zoneSubtitle, eventWhen, pollRows, nextVote,
  parseOptions, answerLabel, rsvpLine, parseLocalTime, listProgress, inviteHint
} from './zone-model.mjs';
import {scanCode, showCode} from './qr-view.mjs';

export function createZonesView(bridge, chat, {openChat, guest, pocket, safe} = {}) {
  let target, zones = [], invites = [], zone = null, selected = null, tab = 'inicio';
  let mode = '', status = '', busy = false, contacts = [], editing = null, listeners = [];
  let refreshTimer = 0, subview = null;

  const say = text => { status = text; const label = target?.querySelector('#zone-status'); if (label) label.textContent = text; };

  function listScreen() {
    return `
      <header class="hd"><h1>Zonas</h1><button class="btn p" data-act="mode" data-mode="create">${ic('plus')} Crear</button></header>
      <div class="pad stack">
        <p class="mut sm">Una zona reúne a tus contactos verificados en notas, listas, encuestas, eventos y un chat.
          Lo que comparten se guarda en el teléfono de cada participante, así que sigue disponible aunque quien la creó no esté.</p>
        ${mode === 'create' ? createForm() : ''}
        ${mode === 'join' ? `<form id="zone-join" class="stack box">
          <label for="zone-code">Código de invitación</label>
          <input id="zone-code" required maxlength="140" placeholder="WESH:Z1:…" autocomplete="off">
          <button class="btn q" type="button" data-act="scan">${ic('foto')} Escanear código QR</button>
          <p class="mut sm">Quien creó la zona recibe tu solicitud y decide. Solo funciona si ya son contactos verificados.</p>
          <button class="btn p" type="submit">Pedir entrar</button></form>`
          : `<button class="btn q" data-act="mode" data-mode="join">${ic('link')} Entrar con un código</button>`}
        ${invites.length ? `<section class="stack" aria-label="Solicitudes enviadas"><h2 class="sec">Esperando respuesta</h2>
          ${invites.map(item => `<div class="row">${ic('wait')}<span class="tx"><b>Solicitud a ${esc(item.adminName)}</b>
            <span class="sub">Se envía cuando estén conectados.</span></span>
            <button class="btn q end" data-act="withdraw" data-id="${esc(item.zone)}">Retirar</button></div>`).join('')}</section>` : ''}
        ${safe ? `<button class="row" data-act="safe">${ic('info')}<span class="tx"><b>WESH Safe</b>
          <span class="sub">SOS, contactos de emergencia y puntos de encuentro</span></span>${ic('go')}</button>` : ''}
        ${pocket ? `<button class="row" data-act="pocket">${ic('disk')}<span class="tx"><b>Pocket</b>
          <span class="sub">Tu biblioteca sin internet: libros, documentos, mapas y cursos</span></span>${ic('go')}</button>` : ''}
        ${guest ? `<button class="row" data-act="guest">${ic('noweb')}<span class="tx"><b>Sala para invitados sin WESH</b>
          <span class="sub">Una red Wi-Fi y una página local para quien no tiene la app</span></span>${ic('go')}</button>` : ''}
        <section class="stack" aria-label="Mis zonas">
          ${zones.length ? zones.map(item => `<button class="row" data-act="open" data-id="${esc(item.id)}">${ic('grid')}
            <span class="tx"><b>${esc(item.name)}</b><span class="sub">${esc(zoneSubtitle(item))}</span>
            ${item.announcement ? `<span class="sub">${ic('info')} ${esc(item.announcement)}</span>` : ''}</span>
            ${item.requests ? `<span class="badge">${item.requests}</span>` : ''}${ic('go')}</button>`).join('')
            : '<p class="empty">Todavía no tienes zonas.</p>'}
        </section>
        <p role="status" id="zone-status">${esc(status)}</p>
      </div>`;
  }

  function createForm() {
    return `<form id="zone-create" class="stack box">
      <label for="zone-name">Nombre</label><input id="zone-name" maxlength="80" required>
      <details><summary>Más opciones</summary><div class="stack">
        <label for="zone-description">Descripción</label><textarea id="zone-description" rows="2" maxlength="500"></textarea>
        <label for="zone-expires">Termina el (opcional, para zonas temporales)</label><input id="zone-expires" type="datetime-local">
      </div></details>
      <p class="mut sm">Empieza privada y solo contigo. Luego invitas a tus contactos verificados.</p>
      <button class="btn p" type="submit">Crear zona</button></form>`;
  }

  function zoneScreen() {
    const ended = zone.ended;
    const writable = zone.active && !ended;
    return `
      <header class="hd"><button class="btn q" data-act="back" aria-label="Volver">${ic('back')}</button>
        <h1>${esc(zone.name)}</h1>
        ${openChat && zone.active ? `<button class="btn q" data-act="chat">${ic('chat')} Chat</button>` : ''}</header>
      <div class="pad stack">
        <p class="mut sm">${esc(roleLabel(zone.role))} · ${zone.members.length === 1 ? 'Solo tú por ahora' : `${zone.members.length} personas`}
          ${zone.expiresAt ? ` · ${esc(expiryLabel(zone.expiresAt))}` : ''}</p>
        ${!zone.active ? '<p class="warn">Ya no participas en esta zona. Conservas lo que llegó a tu teléfono, pero no recibirás cambios.</p>' : ''}
        ${zone.active && ended ? '<p class="warn">Esta zona temporal terminó. Puedes leer lo que quedó, pero ya no se aceptan cambios.</p>' : ''}
        <div class="seg" role="tablist">${ZONE_TABS.map(([key, label]) => `<button role="tab" data-act="tab" data-zone-tab="${key}"
          aria-pressed="${tab === key}">${label}${key === 'personas' && zone.requests.length ? ` (${zone.requests.length})` : ''}</button>`).join('')}</div>
        ${({inicio: homeTab, notas: notesTab, listas: listsTab, encuestas: pollsTab, eventos: eventsTab, personas: peopleTab})[tab](writable)}
        <p role="status" id="zone-status">${esc(status)}</p>
      </div>`;
  }

  const hidden = id => zone.hidden.includes(id);
  const visible = items => items.filter(item => !hidden(item.id) || canModerate(zone.role));
  const hideButton = id => canModerate(zone.role) && zone.active && !zone.ended
    ? `<button class="btn q sm" data-act="hide" data-id="${esc(id)}" data-hidden="${!hidden(id)}">${hidden(id) ? 'Mostrar' : 'Ocultar'}</button>` : '';
  const hiddenTag = id => hidden(id) ? '<span class="badge">Oculto para los demás</span>' : '';

  function homeTab(writable) {
    const mod = canModerate(zone.role) && writable;
    return `${zone.description ? `<p>${esc(zone.description)}</p>` : ''}
      ${mod ? `<form id="zone-announce" class="stack"><label for="announce-text">Nuevo anuncio</label>
        <textarea id="announce-text" rows="2" maxlength="500" required></textarea>
        <button class="btn p" type="submit">${ic('send')} Publicar anuncio</button></form>` : ''}
      <h2 class="sec">Anuncios</h2>
      ${visible(zone.announcements).map(item => `<div class="box stack"><p>${esc(item.text)}</p>
        <p class="mut sm">${esc(item.author)} · ${new Date(item.time).toLocaleString('es')} ${hiddenTag(item.id)}</p>${hideButton(item.id)}</div>`).join('')
        || '<p class="empty">Sin anuncios.</p>'}
      ${zone.role === 'admin' && writable ? `<details><summary>Descripción y fecha de fin</summary><form id="zone-meta" class="stack">
        <label for="meta-name">Nombre</label><input id="meta-name" maxlength="80" required value="${esc(zone.name)}">
        <label for="meta-description">Descripción</label><textarea id="meta-description" rows="2" maxlength="500">${esc(zone.description || '')}</textarea>
        <label for="meta-expires">Termina el (vacío para que no termine)</label>
        <input id="meta-expires" type="datetime-local" value="${zone.expiresAt ? localValue(zone.expiresAt) : ''}">
        <button class="btn p" type="submit">Guardar</button></form></details>` : ''}
      <p class="mut sm">${zone.operations} cambios guardados en este teléfono.</p>
      <button class="btn d q" data-act="forget">${ic('trash')} Quitar la zona de este teléfono</button>`;
  }

  function notesTab(writable) {
    const note = editing && zone.notes.find(item => item.id === editing);
    if (editing && (editing === 'new' || note)) return `<form id="zone-note" class="stack">
      <label for="note-title">Título</label><input id="note-title" maxlength="80" required value="${esc(note?.title || '')}">
      <label for="note-text">Texto</label><textarea id="note-text" rows="10" maxlength="3000">${esc(note?.text || '')}</textarea>
      <div class="bt"><button class="btn p" type="submit">Guardar</button><button class="btn q" type="button" data-act="cancel">Cancelar</button></div></form>`;
    return `${writable ? `<button class="btn p" data-act="edit" data-id="new">${ic('plus')} Nueva nota</button>` : ''}
      ${visible(zone.notes).map(item => `<article class="box stack"><h3>${esc(item.title)}</h3>
        <p style="white-space:pre-wrap">${esc(item.text)}</p>
        <p class="mut sm">Última edición: ${esc(item.editor)} · ${new Date(item.updatedAt).toLocaleString('es')} ${hiddenTag(item.id)}</p>
        ${item.previous ? `<div class="warn stack"><p><b>${esc(item.previous.editor)}</b> editó al mismo tiempo. Su versión quedó aquí:</p>
          <p style="white-space:pre-wrap">${esc(item.previous.text)}</p>
          ${writable ? `<button class="btn q sm" data-act="restore" data-id="${esc(item.id)}">Usar esa versión</button>` : ''}</div>` : ''}
        ${writable ? `<div class="bt"><button class="btn q sm" data-act="edit" data-id="${esc(item.id)}">Editar</button>
          ${item.mine || canModerate(zone.role) ? `<button class="btn q sm d" data-act="remove" data-type="noteRemove" data-key="note" data-id="${esc(item.id)}">Borrar</button>` : ''}
          ${hideButton(item.id)}</div>` : ''}</article>`).join('') || '<p class="empty">Sin notas.</p>'}`;
  }

  function listsTab(writable) {
    return `${writable ? `<form id="zone-list" class="bt"><input id="list-title" maxlength="80" required placeholder="Nueva lista" aria-label="Nombre de la lista">
      <button class="btn p" type="submit">${ic('plus')} Crear</button></form>` : ''}
      ${visible(zone.lists).map(list => `<article class="box stack"><h3>${esc(list.title)}</h3>
        <p class="mut sm">${esc(listProgress(list))} ${hiddenTag(list.id)}</p>
        <div class="opts">${list.items.map(item => `<label class="opt"><input type="checkbox" data-act="toggle" data-id="${esc(item.id)}"
          data-text="${esc(item.text)}" ${item.done ? 'checked' : ''} ${writable ? '' : 'disabled'}>
          <span class="tx">${item.done ? `<s>${esc(item.text)}</s>` : esc(item.text)}<span class="sub">${esc(item.author)}</span></span>
          ${writable ? `<button class="btn q sm end" type="button" data-act="remove" data-type="itemRemove" data-key="item" data-id="${esc(item.id)}" aria-label="Quitar">${ic('x')}</button>` : ''}</label>`).join('')}</div>
        ${writable ? `<form class="bt" data-form="item" data-list="${esc(list.id)}"><input maxlength="500" required placeholder="Agregar" aria-label="Nuevo elemento">
          <button class="btn q" type="submit">${ic('plus')}</button></form>
          ${list.mine || canModerate(zone.role) ? `<button class="btn q sm d" data-act="remove" data-type="listRemove" data-key="list" data-id="${esc(list.id)}">Borrar lista</button>` : ''}` : ''}
      </article>`).join('') || '<p class="empty">Sin listas.</p>'}`;
  }

  function pollsTab(writable) {
    return `${writable ? `<details><summary>Nueva encuesta</summary><form id="zone-poll" class="stack">
      <label for="poll-question">Pregunta</label><input id="poll-question" maxlength="500" required>
      <label for="poll-options">Opciones, una por línea</label><textarea id="poll-options" rows="4" required></textarea>
      <label><input type="checkbox" id="poll-multiple"> Permitir varias respuestas</label>
      <p class="mut sm">Los votos no son anónimos: cada participante ve quién votó qué.</p>
      <button class="btn p" type="submit">Crear encuesta</button></form></details>` : ''}
      ${visible(zone.polls).map(poll => `<article class="box stack"><h3>${esc(poll.question)}</h3>
        <p class="mut sm">${poll.voters} ${poll.voters === 1 ? 'voto' : 'votos'} · ${poll.closed ? 'Cerrada' : poll.multiple ? 'Varias respuestas' : 'Una respuesta'} ${hiddenTag(poll.id)}</p>
        ${pollRows(poll).map(row => `<button class="row" data-act="vote" data-id="${esc(poll.id)}" data-index="${row.index}"
          ${poll.closed || !writable ? 'disabled' : ''} aria-pressed="${row.mine}">${row.mine ? ic('ok') : ''}
          <span class="tx"><b>${esc(row.text)}</b><span class="sub">${row.votes} · ${row.share}%${row.voters.length ? ` · ${esc(row.voters.join(', '))}` : ''}</span>
          <span class="prog"><i style="width:${row.share}%"></i></span></span></button>`).join('')}
        ${writable && !poll.closed && (poll.mine || canModerate(zone.role)) ? `<button class="btn q sm" data-act="remove" data-type="pollClose" data-key="poll" data-id="${esc(poll.id)}">Cerrar encuesta</button>` : ''}
        ${hideButton(poll.id)}</article>`).join('') || '<p class="empty">Sin encuestas.</p>'}`;
  }

  function eventsTab(writable) {
    return `${writable ? `<details><summary>Nuevo evento</summary><form id="zone-event" class="stack">
      <label for="event-title">Qué</label><input id="event-title" maxlength="80" required>
      <label for="event-start">Empieza</label><input id="event-start" type="datetime-local" required>
      <label for="event-end">Termina</label><input id="event-end" type="datetime-local" required>
      <label for="event-place">Dónde (opcional)</label><input id="event-place" maxlength="500">
      <button class="btn p" type="submit">Crear evento</button></form></details>` : ''}
      ${[...visible(zone.events)].sort((a, b) => a.start - b.start).map(event => `<article class="box stack"><h3>${esc(event.title)}</h3>
        <p>${ic('wait')} ${esc(eventWhen(event))}</p>${event.place ? `<p>${ic('pin')} ${esc(event.place)}</p>` : ''}
        <p class="mut sm">${esc(rsvpLine(event))} · Tú: ${esc(answerLabel(event.myAnswer))} ${hiddenTag(event.id)}</p>
        ${writable ? `<div class="seg">${[1, 2, 3].map(answer => `<button data-act="rsvp" data-id="${esc(event.id)}" data-answer="${answer}"
          aria-pressed="${event.myAnswer === answer}">${answerLabel(answer)}</button>`).join('')}</div>
          ${event.mine || canModerate(zone.role) ? `<button class="btn q sm d" data-act="remove" data-type="eventRemove" data-key="event" data-id="${esc(event.id)}">Borrar evento</button>` : ''}` : ''}
        ${hideButton(event.id)}</article>`).join('') || '<p class="empty">Sin eventos.</p>'}`;
  }

  function peopleTab(writable) {
    const admin = zone.role === 'admin' && writable;
    const present = new Set(zone.members.map(member => member.fingerprint));
    const candidates = contacts.filter(contact => !contact.blocked && !present.has(contact.fingerprint));
    return `${zone.requests.length && admin ? `<h2 class="sec">Piden entrar</h2>${zone.requests.map(request => `<div class="row">${ic('tu')}
        <span class="tx"><b>${esc(request.name)}</b><span class="sub">Contacto verificado</span></span>
        <span class="end bt"><button class="btn p sm" data-act="answer" data-id="${esc(request.fingerprint)}" data-accept="true">Aceptar</button>
        <button class="btn q sm" data-act="answer" data-id="${esc(request.fingerprint)}" data-accept="false">Rechazar</button></span></div>`).join('')}` : ''}
      <h2 class="sec">Participantes</h2>
      ${zone.members.map(member => `<div class="row">${ic(member.self ? 'tu' : 'group')}
        <span class="tx"><b>${esc(member.self ? 'Tú' : member.name)}</b><span class="sub">${esc(roleLabel(member.role))}${member.contact ? '' : ' · No es tu contacto'}</span></span>
        ${admin && !member.self ? `<span class="end bt"><button class="btn q sm" data-act="moderator" data-id="${esc(member.fingerprint)}"
            data-on="${member.role !== 'moderator'}">${member.role === 'moderator' ? 'Quitar moderación' : 'Hacer moderador'}</button>
          <button class="btn q sm d" data-act="expel" data-id="${esc(member.fingerprint)}">Expulsar</button></span>` : ''}</div>`).join('')}
      ${admin ? `<h2 class="sec">Invitar</h2>
        ${mode === 'add' ? (candidates.length ? `<form id="zone-add" class="stack"><div class="opts">${candidates.map(contact => `<label class="opt ck">
            <input type="checkbox" value="${esc(contact.fingerprint)}"><span class="tx">${esc(contact.alias)}</span></label>`).join('')}</div>
            <button class="btn p" type="submit">Agregar a la zona</button></form>`
          : '<p class="empty">Todos tus contactos verificados ya están en la zona.</p>')
          : `<button class="btn q" data-act="add">${ic('plus')} Agregar contactos verificados</button>`}` : ''}
      ${zone.active ? `<div class="box stack"><p class="mut sm">${esc(inviteHint(zone))}</p>
        <code style="word-break:break-all">${esc(zone.invite)}</code>
        <div class="bt"><button class="btn q sm" data-act="copy">${ic('doc')} Copiar código</button>
        <button class="btn q sm" data-act="qr">${ic('grid')} Mostrar QR</button></div></div>` : ''}`;
  }

  function localValue(time) {
    const date = new Date(time);
    return new Date(time - date.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
  }

  function render() {
    if (!target || subview) return;
    target.innerHTML = zone ? zoneScreen() : listScreen();
    target.onclick = onClick;
    target.onsubmit = onSubmit;
    target.onchange = onChange;
  }

  async function refresh() {
    const result = await bridge.listZones();
    zones = result.zones || [];
    invites = result.invites || [];
    if (selected) {
      try { zone = await bridge.getZone({id: selected}); }
      catch { zone = null; selected = null; }
    }
    render();
  }

  function scheduleRefresh() {
    if (!target || busy || target.contains(document.activeElement) && /^(INPUT|TEXTAREA)$/.test(document.activeElement.tagName)) return;
    clearTimeout(refreshTimer);
    refreshTimer = setTimeout(() => refresh().catch(() => {}), 400);
  }

  async function act(payload, done = '') {
    busy = true;
    try {
      await bridge.zoneAction({id: selected, ...payload});
      status = done;
      await refresh();
    } catch (error) {
      say(error?.message || 'No se pudo guardar el cambio.');
    } finally {
      busy = false;
    }
  }

  async function run(task, done) {
    busy = true;
    try { await task(); status = done; if (mode === 'add') mode = ''; await refresh(); }
    catch (error) { say(error?.message || 'No se pudo completar.'); }
    finally { busy = false; }
  }

  async function onClick(event) {
    const button = event.target.closest('[data-act]');
    if (!button || busy || button.dataset.act === 'toggle') return;
    const {act: action, id} = button.dataset;
    status = '';
    switch (action) {
      case 'mode': mode = mode === button.dataset.mode ? '' : button.dataset.mode; render();
        target.querySelector(mode === 'create' ? '#zone-name' : '#zone-code')?.focus(); return;
      case 'open': selected = id; tab = 'inicio'; editing = null; mode = ''; await refresh().catch(() => say('No se pudo abrir la zona.')); return;
      case 'back': selected = null; zone = null; editing = null; mode = ''; await refresh().catch(() => render()); return;
      case 'tab': tab = button.dataset.zoneTab; editing = null; mode = ''; render(); return;
      case 'chat': openChat?.({group: zone.id}); return;
      case 'guest':
      case 'safe':
      case 'pocket': openSub(action); return;
      case 'edit': editing = id; render(); target.querySelector('#note-title')?.focus(); return;
      case 'cancel': editing = null; render(); return;
      case 'restore': {
        const note = zone.notes.find(item => item.id === id);
        if (note?.previous) await act({type: 'note', note: id, title: note.title, text: note.previous.text, base: note.version}, 'Versión restaurada.');
        return;
      }
      case 'remove': {
        const labels = {noteRemove: '¿Borrar esta nota para todos?', listRemove: '¿Borrar esta lista para todos?',
          pollClose: '¿Cerrar la encuesta? Nadie podrá votar después.', eventRemove: '¿Borrar este evento para todos?'};
        if (labels[button.dataset.type] && !confirm(labels[button.dataset.type])) return;
        await act({type: button.dataset.type, [button.dataset.key]: id});
        return;
      }
      case 'hide': await act({type: 'hide', target: id, hidden: button.dataset.hidden === 'true'}); return;
      case 'vote': {
        const poll = zone.polls.find(item => item.id === id);
        if (poll) await act({type: 'vote', poll: id, choices: nextVote(poll, Number(button.dataset.index))});
        return;
      }
      case 'rsvp': await act({type: 'rsvp', event: id, answer: Number(button.dataset.answer)}); return;
      case 'moderator': await act({type: 'role', member: id, moderator: button.dataset.on === 'true'}); return;
      case 'add':
        try { contacts = (await chat.listContacts()).contacts || []; mode = 'add'; } catch { say('No se pudieron cargar tus contactos.'); return; }
        render(); return;
      case 'answer': await run(() => bridge.answerRequest({id: selected, requester: id, accept: button.dataset.accept === 'true'}),
        button.dataset.accept === 'true' ? 'Aceptada. Le llegará la zona cuando estén conectados.' : 'Solicitud rechazada.'); return;
      case 'expel':
        if (!confirm('¿Expulsar a esta persona? Conservará lo que ya recibió, pero no recibirá cambios nuevos.')) return;
        await run(() => bridge.expel({id: selected, member: id}), 'Persona expulsada.'); return;
      case 'copy':
        try { await navigator.clipboard.writeText(zone.invite); say('Código copiado.'); } catch { say('No se pudo copiar. Mantén pulsado el código para copiarlo.'); }
        return;
      case 'qr':
        await showCode({title: `Invitación a ${zone.name}`, text: zone.invite,
          hint: 'Quien lo escanee te envía una solicitud y tú decides. Solo funciona si ya son contactos verificados.'});
        return;
      case 'scan':
        // The code only fills the field: joining still waits for "Pedir entrar".
        await scanCode({title: 'Escanear invitación', accept: ['zone'], onResult: result => {
          const input = target.querySelector('#zone-code');
          if (input) { input.value = result.text; input.focus(); }
          say('Código leído. Revisa y toca Pedir entrar.');
        }});
        return;
      case 'withdraw': await run(() => bridge.withdrawInvite({id}), 'Solicitud retirada.'); return;
      case 'forget': {
        if (!confirm('¿Quitar esta zona de tu teléfono? Se borra lo guardado aquí y dejas de participar.')) return;
        const id = selected;
        selected = null; zone = null;
        await run(() => bridge.forgetZone({id}), 'Zona quitada de este teléfono.');
        return;
      }
    }
  }

  async function onChange(event) {
    const box = event.target.closest('[data-act="toggle"]');
    if (!box || busy) return;
    await act({type: 'itemSet', item: box.dataset.id, text: box.dataset.text, done: box.checked});
  }

  async function onSubmit(event) {
    event.preventDefault();
    if (busy) return;
    const form = event.target;
    const value = selector => form.querySelector(selector)?.value ?? '';
    try {
      switch (form.id || form.dataset.form) {
        case 'zone-create': {
          const expires = value('#zone-expires');
          const expiresAt = expires ? parseLocalTime(expires, 'cuándo termina') : 0;
          if (expiresAt && expiresAt <= Date.now()) throw new Error('La fecha de fin ya pasó.');
          const name = value('#zone-name').trim();
          if (!confirm(`¿Crear la zona “${name}”? Empezará privada y solo contigo.`)) return;
          busy = true;
          const {id} = await bridge.createZone({name, description: value('#zone-description').trim(), expiresAt});
          busy = false; mode = ''; selected = id; tab = 'personas'; status = 'Zona creada. Agrega a tus contactos verificados.';
          return void await refresh();
        }
        case 'zone-join': {
          busy = true;
          await bridge.joinZone({code: value('#zone-code').trim()});
          busy = false; mode = ''; status = 'Solicitud guardada. Se enviará cuando estén conectados.';
          return void await refresh();
        }
        case 'zone-announce': return void await act({type: 'announce', text: value('#announce-text').trim()}, 'Anuncio publicado.');
        case 'zone-meta': {
          const expires = value('#meta-expires');
          const expiresAt = expires ? parseLocalTime(expires, 'cuándo termina') : 0;
          const name = value('#meta-name').trim();
          if (name !== zone.name) { busy = true; await bridge.renameZone({id: selected, name}); busy = false; }
          return void await act({type: 'meta', description: value('#meta-description').trim(), expiresAt}, 'Cambios guardados.');
        }
        case 'zone-note': {
          const note = zone.notes.find(item => item.id === editing);
          const payload = {type: 'note', title: value('#note-title').trim(), text: value('#note-text'), base: note?.version || ''};
          if (note) payload.note = note.id;
          editing = null;
          return void await act(payload, 'Nota guardada.');
        }
        case 'zone-list': return void await act({type: 'list', title: value('#list-title').trim()});
        case 'item': return void await act({type: 'item', list: form.dataset.list, text: form.querySelector('input').value.trim()});
        case 'zone-poll': return void await act({type: 'poll', question: value('#poll-question').trim(),
          options: parseOptions(value('#poll-options')), multiple: form.querySelector('#poll-multiple').checked}, 'Encuesta creada.');
        case 'zone-event': {
          const start = parseLocalTime(value('#event-start'), 'cuándo empieza');
          const end = parseLocalTime(value('#event-end'), 'cuándo termina');
          if (end < start) throw new Error('El evento no puede terminar antes de empezar.');
          return void await act({type: 'event', title: value('#event-title').trim(), start, end, place: value('#event-place').trim()}, 'Evento creado.');
        }
        case 'zone-add': {
          const members = [...form.querySelectorAll('input:checked')].map(box => box.value);
          if (!members.length) throw new Error('Elige al menos un contacto.');
          return void await run(() => bridge.addMembers({id: selected, members}), 'Agregados. Recibirán la zona cuando estén conectados.');
        }
      }
    } catch (error) {
      busy = false;
      say(error?.message || 'No se pudo guardar.');
    }
  }

  function openSub(name) {
    const view = {guest, pocket, safe}[name];
    if (!view || !target || subview === view) return;
    if (subview) subview.unmount();
    subview = view;
    target.onclick = target.onsubmit = target.onchange = null;
    view.mount(target, () => { view.unmount(); subview = null; status = ''; render(); refresh().catch(() => {}); });
  }

  return {
    // Opens Guest, Pocket or Safe directly, as a widget or shortcut asks.
    open: openSub,
    mount(element) {
      target = element;
      render();
      refresh().catch(() => say('No se pudieron cargar tus zonas.'));
      if (chat?.addListener) for (const name of ['chatChanged', 'sessionChanged']) {
        Promise.resolve(chat.addListener(name, scheduleRefresh)).then(handle => {
          if (target) listeners.push(handle); else handle?.remove?.();
        }).catch(() => {});
      }
    },
    unmount() {
      if (subview) { subview.unmount(); subview = null; }
      clearTimeout(refreshTimer);
      for (const handle of listeners) handle?.remove?.();
      listeners = [];
      if (target) target.onclick = target.onsubmit = target.onchange = null;
      target = null;
    }
  };
}
