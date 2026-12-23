// WESH Universal Access (WESH NEXT Block E): the host's side of a guest room for phones without
// WESH. The phone opens its own local Wi-Fi and a small web page; nothing here is end-to-end
// encrypted, and the screen says so.

export function guestSummary(state, now = Date.now()) {
  if (!state?.open) return 'Cerrada';
  const guests = state.guests?.length || 0;
  const minutes = Math.max(0, Math.round((state.endsAt - now) / 60000));
  const left = minutes >= 120 ? `${Math.round(minutes / 60)} h` : `${minutes} min`;
  return `${guests === 1 ? '1 invitado' : `${guests} invitados`} · cierra en ${left}`;
}

export function splitLines(text, max) {
  return String(text || '').split('\n').map(line => line.trim()).filter(Boolean).slice(0, max);
}

export function createGuestView(bridge) {
  let target, state = null, status = '', busy = false, back = null, listener = null, section = 'sala';

  const say = text => { status = text; const node = target?.querySelector('#guest-status'); if (node) node.textContent = text; };

  function closedScreen() {
    return `<div class="stack">
      <p>Abre una sala para personas que no tienen WESH. Tu teléfono crea su propia red Wi-Fi y una página local donde pueden
        chatear en la sala, votar, responder formularios y descargar los archivos que compartas.</p>
      <p class="warn">Es una conexión local sin cifrar de extremo a extremo. No es un chat privado de WESH: quien esté en esa red
        podría ver lo que se envía. Úsala para clases, eventos o avisos, no para datos sensibles.</p>
      <form id="guest-open" class="stack box">
        <label for="guest-name">Nombre de la sala</label><input id="guest-name" maxlength="40" required>
        <label for="guest-minutes">Cerrar después de</label>
        <select id="guest-minutes"><option value="60">1 hora</option><option value="120" selected>2 horas</option>
          <option value="240">4 horas</option><option value="720">12 horas</option></select>
        <p class="mut sm">Android pedirá permiso para dispositivos Wi-Fi cercanos. Mientras la sala esté abierta, tu teléfono no
          usa su Wi-Fi normal para internet. Mantén WESH abierto.</p>
        <button class="btn p" type="submit">Abrir sala</button></form>
      ${state?.error ? `<p class="warn">${esc(state.error)}</p>` : ''}
    </div>`;
  }

  function openScreen() {
    const tabs = [['sala', 'Sala'], ['chat', `Chat (${state.messages.length})`], ['encuestas', 'Encuestas'], ['formularios', 'Formularios'], ['archivos', 'Archivos']];
    return `<div class="stack">
      <div class="box stack">
        <p class="mut sm">Cómo entran las personas invitadas</p>
        <p>1. Conectarse a la red <b>${esc(state.ssid || 'del teléfono')}</b>${state.passphrase ? ` con la clave <b>${esc(state.passphrase)}</b>` : ''}.</p>
        <p>2. Abrir <b>${esc(state.url || '')}</b> en el navegador.</p>
        <p>3. Escribir su nombre y el código <b style="font-size:1.4em;letter-spacing:.15em">${esc(state.pin)}</b>.</p>
        <p class="mut sm">${esc(guestSummary(state))}. Conexión local sin cifrar: no la uses para datos sensibles.</p>
        <button class="btn d" data-guest="stop">Cerrar la sala</button>
      </div>
      <div class="seg">${tabs.map(([key, label]) => `<button data-guest="tab" data-tab="${key}" aria-pressed="${section === key}">${esc(label)}</button>`).join('')}</div>
      ${({sala: roomTab, chat: chatTab, encuestas: pollsTab, formularios: formsTab, archivos: filesTab})[section]()}
    </div>`;
  }

  function roomTab() {
    return `<form id="guest-announce" class="stack"><label for="guest-announce-text">Anuncio para la sala</label>
        <textarea id="guest-announce-text" rows="2" maxlength="500" required></textarea>
        <button class="btn p" type="submit">Publicar</button></form>
      ${state.announcements.map(item => `<div class="box"><p>${esc(item.text)}</p></div>`).join('')}
      <h2 class="sec">Personas en la sala</h2>
      ${state.guests.map(guest => `<div class="row">${ic('tu')}<span class="tx"><b>${esc(guest.name)}</b></span>
        <button class="btn q sm end" data-guest="kick" data-id="${esc(guest.id)}">Sacar</button></div>`).join('') || '<p class="empty">Todavía no entró nadie.</p>'}`;
  }

  function chatTab() {
    return `<div class="stack">${state.messages.map(item => `<div class="box"><p class="mut sm">${esc(item.host ? 'Tú' : item.author)}
        · ${new Date(item.time).toLocaleTimeString('es', {hour: '2-digit', minute: '2-digit'})}</p><p>${esc(item.text)}</p></div>`).join('')
        || '<p class="empty">Sin mensajes.</p>'}</div>
      <form id="guest-message" class="bt"><input id="guest-message-text" maxlength="500" required aria-label="Mensaje a la sala">
        <button class="btn p" type="submit">${ic('send')}</button></form>`;
  }

  function pollsTab() {
    return `<form id="guest-poll" class="stack box"><label for="guest-poll-q">Pregunta</label><input id="guest-poll-q" maxlength="500" required>
        <label for="guest-poll-o">Opciones, una por línea</label><textarea id="guest-poll-o" rows="3" required></textarea>
        <button class="btn p" type="submit">Crear encuesta</button></form>
      ${state.polls.map(poll => `<div class="box stack"><b>${esc(poll.question)}</b>
        ${poll.options.map((option, index) => `<p>${esc(option)}: ${poll.votes[index]}</p>`).join('')}
        <p class="mut sm">${poll.voters} ${poll.voters === 1 ? 'voto' : 'votos'}${poll.closed ? ' · cerrada' : ''}</p>
        ${poll.closed ? '' : `<button class="btn q sm" data-guest="closePoll" data-id="${esc(poll.id)}">Cerrar</button>`}</div>`).join('')}`;
  }

  function formsTab() {
    return `<form id="guest-form" class="stack box"><label for="guest-form-t">Título</label><input id="guest-form-t" maxlength="80" required>
        <label for="guest-form-q">Preguntas, una por línea</label><textarea id="guest-form-q" rows="3" required></textarea>
        <button class="btn p" type="submit">Crear formulario</button></form>
      ${state.forms.map(form => `<div class="box stack"><b>${esc(form.title)}</b>
        <p class="mut sm">${form.answers.length} ${form.answers.length === 1 ? 'respuesta' : 'respuestas'}${form.closed ? ' · cerrado' : ''}</p>
        ${form.answers.map(answer => `<details><summary>${esc(answer.name)}</summary>${form.questions.map((question, index) =>
          `<p><span class="mut sm">${esc(question)}</span><br>${esc(answer.values[index] || '')}</p>`).join('')}</details>`).join('')}
        ${form.closed ? '' : `<button class="btn q sm" data-guest="closeForm" data-id="${esc(form.id)}">Cerrar</button>`}</div>`).join('')}`;
  }

  function filesTab() {
    return `<p class="mut sm">Los archivos se envían desde tu teléfono cuando alguien los descarga. No se copian a ningún servidor.</p>
      <button class="btn p" data-guest="share">${ic('doc')} Compartir un archivo</button>
      ${state.files.map(file => `<div class="row">${ic('doc')}<span class="tx"><b>${esc(file.name)}</b></span>
        <button class="btn q sm end" data-guest="removeFile" data-id="${esc(file.id)}">Quitar</button></div>`).join('')}`;
  }

  function render() {
    if (!target) return;
    target.innerHTML = `<header class="hd"><button class="btn q" data-guest="back" aria-label="Volver">${ic('back')}</button>
      <h1>Sala para invitados</h1></header>
      <div class="pad stack">${state?.open ? openScreen() : closedScreen()}<p role="status" id="guest-status">${esc(status)}</p></div>`;
    target.onclick = onClick;
    target.onsubmit = onSubmit;
  }

  async function call(method, payload = {}, done = '') {
    busy = true;
    try { state = await bridge[method](payload); status = done; render(); }
    catch (error) { say(error?.message || 'No se pudo completar.'); }
    finally { busy = false; }
  }

  async function onClick(event) {
    const button = event.target.closest('[data-guest]');
    if (!button || busy) return;
    const {guest: action, id} = button.dataset;
    if (action === 'back') return back?.();
    if (action === 'tab') { section = button.dataset.tab; render(); return; }
    if (action === 'stop') {
      if (!confirm('¿Cerrar la sala? Las personas invitadas salen y se borra lo que escribieron.')) return;
      return call('stop', {}, 'Sala cerrada.');
    }
    if (action === 'kick') return call('kick', {id});
    if (action === 'closePoll') return call('closePoll', {id});
    if (action === 'closeForm') return call('closeForm', {id});
    if (action === 'removeFile') return call('removeFile', {id});
    if (action === 'share') {
      busy = true;
      try { const result = await bridge.shareFile(); if (result?.open !== undefined) state = result; render(); }
      catch (error) { say(error?.message || 'No se pudo compartir el archivo.'); }
      finally { busy = false; }
    }
  }

  async function onSubmit(event) {
    event.preventDefault();
    if (busy) return;
    const value = selector => target.querySelector(selector)?.value ?? '';
    switch (event.target.id) {
      case 'guest-open': {
        say('Abriendo la red del teléfono…');
        return call('start', {name: value('#guest-name').trim(), minutes: Number(value('#guest-minutes'))});
      }
      case 'guest-announce': return call('announce', {text: value('#guest-announce-text').trim()}, 'Anuncio publicado.');
      case 'guest-message': return call('hostMessage', {text: value('#guest-message-text').trim()});
      case 'guest-poll': {
        const options = splitLines(value('#guest-poll-o'), 12);
        if (options.length < 2) return say('Escribe al menos dos opciones.');
        return call('createPoll', {question: value('#guest-poll-q').trim(), options}, 'Encuesta abierta.');
      }
      case 'guest-form': {
        const questions = splitLines(value('#guest-form-q'), 10);
        if (!questions.length) return say('Escribe al menos una pregunta.');
        return call('createForm', {title: value('#guest-form-t').trim(), questions}, 'Formulario abierto.');
      }
    }
  }

  return {
    async mount(element, onBack) {
      target = element;
      back = onBack;
      render();
      try { state = await bridge.state(); render(); } catch { say('No se pudo leer el estado de la sala.'); }
      if (bridge.addListener && !listener) {
        listener = await Promise.resolve(bridge.addListener('guestChanged', value => {
          const typing = target?.contains(document.activeElement) && /^(INPUT|TEXTAREA|SELECT)$/.test(document.activeElement.tagName);
          state = value;
          if (!typing && !busy) render();
        })).catch(() => null);
      }
    },
    unmount() {
      listener?.remove?.();
      listener = null;
      if (target) target.onclick = target.onsubmit = null;
      target = null;
    }
  };
}
