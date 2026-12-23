import {LIVE_MINUTES, accuracyNote, emergencyContacts, hasLocation, liveLine, locationText, receiptLine, sentSummary} from './safe-model.mjs';
import {openOfflineMap} from './offline-map.mjs';

// WESH Safe screen (WESH NEXT Block F): ask emergency contacts for help, check on them, share
// meeting points and keep optional emergency information. WESH does not replace emergency services.

export function createSafeView(bridge, chat, {openChat} = {}) {
  let target, back = null, data = null, status = '', busy = false;
  let place = null, mode = '', info = null, lastSent = [], receipts = {}, listener = null, refreshTimer = 0;
  let live = null, liveTimer = 0;

  const say = text => { status = text; const node = target?.querySelector('#safe-status'); if (node) node.textContent = text; };

  function contactsSection() {
    const contacts = data?.contacts || [];
    if (!contacts.length) return '<p class="empty">Todavía no tienes contactos verificados. Conecta con alguien desde el Radar primero.</p>';
    return contacts.map(contact => `<div class="row">${ic('tu')}<span class="tx"><b>${esc(contact.alias)}</b>
      <span class="sub">${contact.emergency ? 'Contacto de emergencia' : 'No recibe tus avisos de ayuda'}</span></span>
      <button class="btn q sm end" data-safe="emergency" data-id="${esc(contact.fingerprint)}" aria-pressed="${contact.emergency}">
        ${contact.emergency ? 'Quitar' : 'Añadir'}</button></div>`).join('');
  }

  function placeLine() {
    if (!place) return '';
    return `<p class="sm">${ic('pin')} ${esc(locationText(place))}. ${esc(accuracyNote(place))}
      <button class="btn q sm" type="button" data-safe="drop-place">Quitar ubicación</button></p>`;
  }

  function sentSection() {
    if (!lastSent.length) return '';
    return `<section class="box stack" aria-label="Último aviso"><h2 class="sec">Último aviso</h2>
      ${lastSent.map(item => `<div class="row">${ic(receipts[item.id]?.delivered ? 'ok' : 'wait')}<span class="tx"><b>${esc(item.alias)}</b>
        <span class="sub">${esc(receiptLine(receipts[item.id]))}</span></span>
        <button class="btn q sm end" data-safe="chat" data-id="${esc(item.fingerprint)}">Abrir chat</button></div>`).join('')}
    </section>`;
  }

  function pointsSection() {
    const points = data?.points || [];
    return `${mode === 'point' ? `<form id="safe-point" class="box stack">
        <label for="safe-point-name">Nombre del punto</label><input id="safe-point-name" maxlength="80" required placeholder="Ej.: parque principal, frente a la iglesia">
        <label for="safe-point-note">Indicaciones (opcional)</label><textarea id="safe-point-note" rows="2" maxlength="1000"></textarea>
        ${placeLine() || '<button class="btn q" type="button" data-safe="locate">Usar dónde estoy ahora</button>'}
        <button class="btn p" type="submit">Guardar punto</button>
        <button class="btn q" type="button" data-safe="cancel">Cancelar</button></form>`
      : '<button class="btn q" data-safe="mode" data-mode="point">' + ic('plus') + ' Nuevo punto de encuentro</button>'}
      ${points.map(point => `<article class="box stack"><h3>${esc(point.name)}</h3>
        ${point.note ? `<p>${esc(point.note)}</p>` : ''}
        ${hasLocation(point) ? `<p class="sm mut">${ic('pin')} ${esc(locationText(point))}</p>` : '<p class="sm mut">Sin coordenadas</p>'}
        <div class="bt"><button class="btn q sm" data-safe="send-point" data-id="${esc(point.id)}">Enviar a mis contactos de emergencia</button>
          ${hasLocation(point) ? `<button class="btn q sm" data-safe="map" data-id="${esc(point.id)}">Ver en el mapa</button>
            <button class="btn q sm" data-safe="copy" data-text="${esc(locationText(point))}">Copiar coordenadas</button>` : ''}
          <button class="btn q sm d" data-safe="remove-point" data-id="${esc(point.id)}">Borrar</button></div></article>`).join('')}`;
  }

  function liveSection(count) {
    if (!bridge.startLive) return '';
    if (live?.active) return `<section class="box stack" aria-label="Ubicación en vivo"><h2 class="sec">Ubicación en vivo</h2>
      <p class="sm" id="safe-live-line">${esc(liveLine(live))}</p>
      <p class="mut sm">Cada minuto se actualiza el mismo mensaje cifrado. Llega cuando haya conexión con ellos.</p>
      <button class="btn d" type="button" data-safe="live-stop">Dejar de compartir</button></section>`;
    return `<section class="box stack" aria-label="Ubicación en vivo"><h2 class="sec">Ubicación en vivo</h2>
      <p class="sm">Comparte dónde estás con ${count === 1 ? 'tu contacto' : 'tus contactos'} de emergencia por un rato. Verás un aviso fijo
        mientras dure, se apaga solo y puedes detenerlo cuando quieras.</p>
      <div class="bt">${LIVE_MINUTES.map(minutes => `<button class="btn q" type="button" data-safe="live" data-minutes="${minutes}" ${count ? '' : 'disabled'}>${minutes} min</button>`).join('')}</div></section>`;
  }

  async function refreshLive() {
    clearTimeout(liveTimer);
    if (!bridge.liveState || !target) return;
    const was = Boolean(live?.active);
    try { live = await bridge.liveState(); } catch { live = null; }
    if (Boolean(live?.active) !== was) render();
    else { const line = target?.querySelector('#safe-live-line'); if (line) line.textContent = liveLine(live); }
    if (live?.active) liveTimer = setTimeout(refreshLive, 15000);
  }

  function infoSection() {
    if (mode !== 'info') return `<button class="btn q" data-safe="info">${ic('lock')} ${data?.hasInfo ? 'Ver o cambiar' : 'Escribir'} mi información de emergencia</button>`;
    return `<form id="safe-info" class="box stack">
      <label for="safe-info-text">Mi información de emergencia</label>
      <textarea id="safe-info-text" rows="5" maxlength="1500" placeholder="Ej.: tipo de sangre, alergias, medicamentos, a quién avisar">${esc(info || '')}</textarea>
      <p class="mut sm">Se guarda cifrada solo en este teléfono. Solo sale de aquí si la incluyes en un aviso.</p>
      <button class="btn p" type="submit">Guardar</button>
      <button class="btn q" type="button" data-safe="cancel">Cancelar</button></form>`;
  }

  function render() {
    if (!target) return;
    const emergency = emergencyContacts(data?.contacts);
    const count = emergency.length;
    target.innerHTML = `<header class="hd"><button class="btn q" data-safe="back" aria-label="Volver">${ic('back')}</button><h1>WESH Safe</h1></header>
      <div class="pad stack">
        <p class="warn">WESH no reemplaza a los servicios de emergencia. Si puedes llamar, llama primero al número de emergencias de tu país.</p>
        <section class="box stack" aria-label="Pedir ayuda"><h2 class="sec">Pedir ayuda</h2>
          ${count ? `<p class="sm">Tu aviso va cifrado a ${count === 1 ? esc(emergency[0].alias) : `tus ${count} contactos de emergencia`}.
            Llega cuando haya conexión con ellos o con alguien que lo lleve.</p>`
            : '<p class="sm">Primero elige tus contactos de emergencia, más abajo. Sin ellos, WESH no puede pedir ayuda por ti.</p>'}
          <label for="safe-note">Qué pasa (opcional)</label>
          <textarea id="safe-note" rows="2" maxlength="1000" placeholder="Ej.: estoy en el segundo piso, tengo agua"></textarea>
          ${placeLine() || `<button class="btn q" type="button" data-safe="locate">${ic('pin')} Incluir dónde estoy</button>`}
          ${data?.hasInfo ? '<label class="checkline"><input type="checkbox" id="safe-with-info"> Incluir mi información de emergencia</label>' : ''}
          <button class="btn d full" data-safe="sos" ${count ? '' : 'disabled'}>Enviar SOS</button>
          <div class="bt"><button class="btn q" data-safe="send" data-kind="help" ${count ? '' : 'disabled'}>Necesito ayuda</button>
            <button class="btn q" data-safe="send" data-kind="ok" ${count ? '' : 'disabled'}>Estoy bien</button>
            <button class="btn q" data-safe="send" data-kind="check" ${count ? '' : 'disabled'}>¿Están bien?</button></div>
        </section>
        ${sentSection()}
        ${liveSection(count)}
        <p role="status" id="safe-status">${esc(status)}</p>
        <section class="stack" aria-label="Contactos de emergencia"><h2 class="sec">Contactos de emergencia</h2>${contactsSection()}</section>
        <section class="stack" aria-label="Puntos de encuentro"><h2 class="sec">Puntos de encuentro</h2>${pointsSection()}</section>
        <section class="stack" aria-label="Información de emergencia"><h2 class="sec">Información de emergencia</h2>${infoSection()}</section>
        <p class="mut sm">El mapa sin conexión muestra países, regiones y poblaciones; calles solo si importas un mapa tuyo desde «Calles». Las guías verificadas todavía no están incluidas.</p>
      </div>`;
    target.onclick = onClick;
    target.onsubmit = onSubmit;
  }

  async function load() {
    data = await bridge.state();
    render();
  }

  async function refreshReceipts() {
    if (!lastSent.length || !target) return;
    try {
      const result = await bridge.receipts({items: lastSent.map(({fingerprint, id}) => ({fingerprint, id}))});
      receipts = Object.fromEntries((result.items || []).map(item => [item.id, item]));
      render();
    } catch { /* The last known states stay on screen. */ }
  }

  async function task(work, done) {
    busy = true;
    try { const message = await work(); status = typeof message === 'string' ? message : done; await load(); }
    catch (error) { say(error?.message || 'No se pudo completar.'); }
    finally { busy = false; }
  }

  async function send(kind, extra = {}) {
    const note = kind === 'point' ? '' : (target.querySelector('#safe-note')?.value || '').trim();
    const withInfo = kind !== 'point' && target.querySelector('#safe-with-info')?.checked === true;
    return task(async () => {
      const result = await bridge.send({kind, note, info: withInfo, location: kind === 'point' ? undefined : place || undefined, ...extra});
      lastSent = result.sent || [];
      receipts = {};
      if (kind !== 'point') place = null;
      setTimeout(refreshReceipts, 1500);
      return sentSummary(lastSent);
    }, '');
  }

  async function onClick(event) {
    const button = event.target.closest('[data-safe]');
    if (!button || busy) return;
    const {safe: action, id} = button.dataset;
    switch (action) {
      case 'back': return back?.();
      case 'cancel': mode = ''; info = null; place = null; return render();
      case 'mode': mode = button.dataset.mode; place = null; render(); return target.querySelector('#safe-point-name')?.focus();
      case 'chat': return openChat?.({fingerprint: id});
      case 'emergency': {
        const on = button.getAttribute('aria-pressed') !== 'true';
        return task(() => bridge.setEmergency({fingerprint: id, on}), on ? 'Añadido a tus contactos de emergencia.' : 'Quitado de tus contactos de emergencia.');
      }
      case 'locate':
        busy = true;
        say('Buscando dónde estás. Puede tardar hasta medio minuto.');
        try { place = await bridge.locate(); status = ''; }
        catch (error) { place = null; status = error?.message || 'No se pudo saber dónde estás.'; }
        finally { busy = false; }
        return render();
      case 'drop-place': place = null; return render();
      case 'live': {
        const minutes = Number(button.dataset.minutes);
        const count = emergencyContacts(data?.contacts).length;
        if (!confirm(`¿Compartir dónde estás con ${count === 1 ? 'tu contacto' : `tus ${count} contactos`} de emergencia durante ${minutes} minutos?`)) return;
        busy = true;
        try { live = await bridge.startLive({minutes}); status = 'Compartiendo tu ubicación.'; }
        catch (error) { status = error?.message || 'No se pudo compartir tu ubicación.'; }
        finally { busy = false; }
        render();
        liveTimer = setTimeout(refreshLive, 3000);
        return;
      }
      case 'live-stop':
        try { await bridge.stopLive(); status = 'Dejaste de compartir tu ubicación. Tus contactos reciben un último aviso.'; }
        catch { status = 'No se pudo detener. Usa el botón Detener del aviso.'; }
        live = null;
        return render();
      case 'sos': {
        const count = emergencyContacts(data?.contacts).length;
        if (!confirm(`¿Enviar un SOS a ${count === 1 ? 'tu contacto' : `tus ${count} contactos`} de emergencia?${place ? ' Incluye dónde estás.' : ''}`)) return;
        return send('sos');
      }
      case 'send': return send(button.dataset.kind);
      case 'send-point':
        if (!confirm('¿Enviar este punto de encuentro a tus contactos de emergencia?')) return;
        return send('point', {point: id});
      case 'remove-point':
        if (!confirm('¿Borrar este punto de encuentro?')) return;
        return task(() => bridge.removePoint({id}), 'Punto borrado.');
      case 'map': {
        const point = (data?.points || []).find(item => item.id === button.dataset.id);
        if (hasLocation(point)) openOfflineMap({title: point.name, target: point, locate: bridge.locate ? () => bridge.locate() : null});
        return;
      }
      case 'copy':
        try { await navigator.clipboard.writeText(button.dataset.text); say('Coordenadas copiadas.'); }
        catch { say('No se pudieron copiar.'); }
        return;
      case 'info':
        try { info = (await bridge.readInfo()).info || ''; mode = 'info'; render(); target.querySelector('#safe-info-text')?.focus(); }
        catch { say('No se pudo abrir tu información de emergencia.'); }
        return;
    }
  }

  async function onSubmit(event) {
    event.preventDefault();
    if (busy) return;
    const value = selector => target.querySelector(selector)?.value ?? '';
    switch (event.target.id) {
      case 'safe-point': {
        const name = value('#safe-point-name').trim();
        if (!name) return say('Ponle un nombre al punto.');
        return task(async () => { await bridge.addPoint({name, note: value('#safe-point-note').trim(), location: place || undefined}); mode = ''; place = null; }, 'Punto guardado.');
      }
      case 'safe-info':
        return task(async () => { await bridge.saveInfo({info: value('#safe-info-text')}); mode = ''; info = null; }, 'Información guardada en este teléfono.');
    }
  }

  return {
    async mount(element, onBack) {
      target = element;
      back = onBack;
      render();
      try { await load(); } catch { say('No se pudo abrir WESH Safe.'); }
      refreshLive();
      if (chat?.addListener && !listener) {
        listener = await chat.addListener('chatChanged', () => {
          clearTimeout(refreshTimer);
          refreshTimer = setTimeout(refreshReceipts, 400);
        });
      }
    },
    unmount() {
      clearTimeout(refreshTimer);
      clearTimeout(liveTimer);
      listener?.remove?.();
      listener = null;
      info = null;
      if (target) target.onclick = target.onsubmit = null;
      target = null;
    }
  };
}
