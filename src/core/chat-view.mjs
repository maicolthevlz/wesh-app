import {courierCode, courierLabel} from './courier-model.mjs';
import {SAFE_OK_TEXT, accuracyNote, hasLocation, locationText, safeHeadline} from './safe-model.mjs';
import {openOfflineMap} from './offline-map.mjs';
import {activeOffer, isHttpsUrl, linkDetail, linkHeadline, normalizeUrl, parseLink} from './link-model.mjs';
import {everywhereHeadline, parseEverywhere} from './everywhere-model.mjs';
import {canCancel, canOpen, canPause, canPlay, canPreview, createSpeedMeter, formatDuration, formatSize, isOnce, isOnceImage, isVideo, isVoiceNote, mediaLine} from './media-model.mjs';
import {QUICK_REACTIONS, TIMER_OPTIONS, TYPING_TTL_MS, REPORT_CATEGORIES, callLine, canDeleteForBoth, canReact, canReply, deletedLine, quoteLine, reactionChips, reportDetails, shouldSendTyping, timerLine} from './content-model.mjs';
import {groupFileActions, groupFileLine, groupReceipt, memberLine, memberName, serveCopiesLine, unreachableNote, validateGroup} from './group-model.mjs';
import {QA_BUILD} from '../release-policy.mjs';
import {SCHEDULE_MAX_MS, localInput, scheduleTime} from './schedule-model.mjs';
const snippet = text => { const clean = String(text || '').replace(/\s+/g, ' ').trim(); return clean.length > 90 ? `${clean.slice(0, 89)}…` : clean; };

const GROUP_FILE_LABELS = {open: 'Abrir', release: 'Liberar espacio', pause: 'Pausar', resume: 'Reanudar', download: 'Descargar'};

const statusLabels = {
  idle: 'Sin sesión activa',
  connecting: 'Conectando…',
  listening: 'Disponible para personas cerca',
  pairing: 'Comprobando el código de 6 dígitos…',
  retrying: 'Recuperando conexión…',
  searching: 'Buscando a tu contacto…',
  limited: 'Conexión limitada · activa Wi-Fi',
  authenticated: 'Sesión autenticada · TLS 1.3'
};

export function createChatView(bridge, discovery, onSession, bluetooth, account, linkBridge, everywhereBridge) {
  let meshEnabled = false, radioIndex = 0;
  let root, contacts = [], selected = '', link = {}, bleLink = {}, session = {status: 'idle'};
  let setupError = '', loading = false, epoch = 0;
  let alwaysOn = {enabled: false, contacts: new Set()};
  let groups = [], selectedGroup = '', groupForm = null, groupEpoch = 0;
  let share = null;
  let recording = null;
  // Chats 2.0: the message whose options are open, and a reply or edit in progress for the open chat.
  let menuFor = '', confirmHide = '', replying = null, editing = null, shown = [];
  let showArchived = false, found = null, notices = '';
  // Temporary messages and "escribiendo…" for the open chat. Typing is never stored.
  let timer = 0, typingUntil = 0, typingClock = 0, typingSent = 0;
  // Reporting the open contact: null, or {signedIn, notice}.
  let reporting = null;
  // WESH Live 1: the call as the phone reports it, and when that report arrived (for the clock).
  let call = {phase: 'idle'}, callSeen = Date.now(), callClock = 0, cameraNote = '';
  const measure = createSpeedMeter();
  // Photos and audio show inside the chat. Small previews are kept in memory while WESH is open.
  const previews = new Map();
  const durations = new Map();
  const waves = new Map();
  let previewQueue = Promise.resolve();
  let playing = null, audioSpeed = 1;
  // The attach menu, and whether photos picked for an album are made smaller first.
  let attachMenu = false, compressPhotos = true, scheduling = null;
  // Hold the microphone to record; let go to send, or slide away to throw it out.
  let hold = null;
  const group = () => groups.find(entry => entry.id === selectedGroup);
  const fingerprint = /^[a-f0-9]{64}$/;
  const drafts = new Map();
  const draftClocks = new Map();
  // Unsent text is kept on the phone (sealed like messages) a moment after the person stops typing.
  const keepDraft = (peer, now = false) => {
    if (!bridge.saveDraft || !fingerprint.test(peer || '')) return;
    clearTimeout(draftClocks.get(peer));
    const save = () => { draftClocks.delete(peer); bridge.saveDraft({fingerprint: peer, body: drafts.get(peer) || ''}).catch(() => {}); };
    if (now) save(); else draftClocks.set(peer, setTimeout(save, 700));
  };
  const defaults = {role: 'direct', host: '', pin: ''};
  const contact = () => contacts.find(entry => entry.fingerprint === selected);

  const listen = async () => {
    await bridge.addListener('sessionChanged', value => {
      session = value;
      onSession(value);
      paintSession();
      if (value.status === 'authenticated') refreshContacts();
    });
    await bridge.addListener('chatChanged', ({fingerprint: peer}) => {
      refreshContacts();
      if (peer === selected) refreshMessages();
      refreshGroups().then(() => { if (selectedGroup) refreshGroupMessages(); });
    });
    if (discovery?.getLink) {
      await discovery.addListener('p2pLinkChanged', value => {
        link = value;
        paintSession();
      });
      link = await discovery.getLink();
    }
    if (bluetooth?.getLink) {
      await bluetooth.addListener('bleLinkChanged', value => {
        bleLink = value;
        if (value.connected) {
          defaults.role = 'bluetooth';
          const control = root?.querySelector('#chat-role');
          if (control) control.value = 'bluetooth';
        }
        paintSession();
      });
      bleLink = await bluetooth.getLink();
      if (bleLink.connected) defaults.role = 'bluetooth';
    }
    if (bridge.playAudio) {
      await bridge.addListener('audioChanged', value => {
        playing = value.ended ? null : value;
        paintAudio(value);
      });
    }
    if (bridge.startCall) {
      await bridge.addListener('callChanged', value => { call = value; callSeen = Date.now(); paintCall(); });
      if (bridge.setCallVideo) await bridge.addListener('callVideo', drawVideo);
      try { call = await bridge.callState(); callSeen = Date.now(); } catch {}
    }
    if (bridge.setTyping) {
      await bridge.addListener('typing', ({fingerprint: peer, active}) => {
        if (peer !== selected) return;
        typingUntil = active ? Date.now() + TYPING_TTL_MS : 0;
        paintLive();
      });
    }
    if (bridge.pendingShare) {
      await bridge.addListener('shareReceived', value => { share = value; selected = ''; selectedGroup = ''; groupForm = null; paint(); });
      const waiting = await bridge.pendingShare().catch(() => ({pending: false}));
      if (waiting.pending) share = waiting;
    }
    await refreshAlwaysOn();
    session = await bridge.getState();
    onSession(session);
    paintSession();
    await refreshContacts();
  };

  async function refreshAlwaysOn() {
    if (!bridge.getAlwaysOn) return;
    try {
      const value = await bridge.getAlwaysOn();
      alwaysOn = {enabled: !!value.enabled, contacts: new Set(value.contacts || [])};
    } catch {
      alwaysOn = {enabled: false, contacts: new Set()};
    }
  }

  async function refreshNotices() {
    if (!bridge.notificationState || notices === 'later') return;
    try {
      const {state} = await bridge.notificationState();
      if (state === notices) return;
      notices = state;
      if (root && !selected && !selectedGroup) paint();
    } catch {}
  }

  function mount(container) {
    root = container;
    refreshNotices();
    refreshAlwaysOn().then(() => { if (root === container) paint(); });
    paint();
    refreshContacts();
    refreshGroups();
  }

  function paint() {
    if (!root) return;
    if (selectedGroup || groupForm) return paintGroup();
    const current = contact();
    root.innerHTML = `
      <header class="hd"><h1>Mensajes</h1></header>
      <section class="pad stack call-bar" id="call-bar" role="status" aria-live="polite" hidden></section>
      <section class="call-video" id="call-video" aria-label="Videollamada" hidden>
        <canvas class="remote" id="call-remote" aria-label="Video de tu contacto"></canvas>
        <p class="mut sm call-wait" id="call-wait">Tu contacto no tiene la cámara encendida.</p>
        <canvas class="self" id="call-self" aria-label="Tu cámara" hidden></canvas>
      </section>
      <section class="pad stack chat-setup" id="chat-setup" ${current ? 'hidden' : ''}>
        <details id="manual-session"><summary>Diagnóstico avanzado · conexión manual</summary>
        <p class="mut sm">Para pruebas y soporte. Para agregar a alguien, abre Radar y toca a la persona.</p>
        <form class="stack" id="session-form">
          <label for="chat-role">Conexión local</label>
          <select id="chat-role">
            ${bluetooth?.getLink ? '<option value="bluetooth">Enlace Bluetooth conectado</option>' : ''}
            <option value="direct">Wi-Fi Direct · grupo Android</option>
            <option value="host">Red local · escuchar en este teléfono</option>
            <option value="join">Red local · conectar al otro teléfono</option>
          </select>
          <div class="stack" id="chat-host-field" hidden>
            <label for="chat-host">Dirección IPv4 privada</label>
            <input id="chat-host" inputmode="decimal" autocomplete="off" maxlength="15">
          </div>
          <label for="chat-pin">Huella del otro teléfono</label>
          <input id="chat-pin" type="text" autocapitalize="off" spellcheck="false" autocomplete="off" minlength="64" maxlength="64" required>
          <p class="mut sm">Comparen en persona las huellas que aparecen en Tú. Cada teléfono introduce la huella del otro.</p>
          <div class="bt"><button id="chat-start" class="btn p" type="submit">Iniciar sesión segura</button>
          <button id="chat-stop" class="btn q" data-chat="stop" type="button">Cerrar sesión</button></div>
        </form>
        <p id="chat-link" class="mut sm"></p>
        </details>
        ${QA_BUILD ? `<details><summary>HyperMesh y radio LoRa · laboratorio</summary>
          <p class="mut sm">Retransmisión voluntaria de mensajes cifrados entre contactos verificados. Conecta primero con cada destinatario para intercambiar su clave. Los dos extremos deben activar HyperMesh para recibir confirmaciones por malla.</p>
          <button class="btn" data-chat="mesh-status" type="button">Estado de HyperMesh</button>
          <button class="btn q" data-chat="mesh-toggle" type="button">Cambiar consentimiento</button>
          <p id="mesh-status" class="mut sm" aria-live="polite"></p>
          <p class="mut sm">LoRa: radio Meshtastic externa por USB y puente WESH para PC. Copiá un sobre y usá el puente; pegá aquí el sobre recibido. No requiere enviar mensajes en claro.</p>
          <button class="btn" data-chat="radio-export" type="button">Copiar próximo sobre</button>
          <textarea id="radio-armor" aria-label="Sobre cifrado recibido" placeholder="WESH1:…" rows="3" maxlength="22000"></textarea>
          <button class="btn q" data-chat="radio-import" type="button">Importar sobre recibido</button>
          <p id="radio-status" class="mut sm" aria-live="polite"></p>
        </details>` : ''}
        <details><summary>Diagnóstico local</summary>
          <button class="btn" data-chat="diagnostics" type="button">Actualizar diagnóstico</button>
          <button class="btn q" data-chat="copy-diagnostics" type="button">Copiar diagnóstico</button>
          <pre id="chat-diagnostics" aria-live="polite"></pre>
        </details>
      </section>
      ${share && !current ? `<section class="pad stack" id="share-bar" role="status">
        <p><strong>${esc(share.name)}</strong> · ${esc(formatSize(share.size))}</p>
        <p class="mut sm">${share.tooLarge ? 'Este archivo supera 25 MB y no se puede enviar todavía.' : 'Elige a quién enviarlo.'}</p>
        <button class="btn q" type="button" data-chat="share-cancel">No enviar</button>
      </section>` : ''}
      ${!current && bridge.searchMessages ? `<form class="pad stack" id="chat-search-form" role="search">
        <label class="sm" for="chat-search">Buscar en los mensajes de este teléfono</label>
        <div class="msg-actions"><input id="chat-search" type="search" minlength="2" maxlength="100" placeholder="Palabra o frase">
        <button class="btn" type="submit">Buscar</button><button class="btn q" type="button" data-chat="starred">Destacados</button></div>
      </form>
      <section class="pad stack" id="chat-search-results" aria-live="polite"></section>` : ''}
      ${!current && bridge.enableNotifications && (notices === 'prompt' || notices === 'prompt-with-rationale') ? `<div class="pad stack consent-card" id="notice-card">
        <p class="sm">¿Quieres un aviso cuando llegue un mensaje y WESH no esté abierto? Puedes responder desde el aviso. En la pantalla bloqueada Android oculta el texto si así lo tienes configurado.</p>
        <div class="msg-actions"><button class="btn p" type="button" data-chat="notices-on">Activar avisos</button><button class="btn q" type="button" data-chat="notices-later">Ahora no</button></div></div>` : ''}
      ${!current && notices === 'denied' ? '<p class="pad mut sm">Los avisos de mensajes están apagados. Puedes activarlos en Ajustes de Android, en WESH.</p>' : ''}
      <section class="chat-contacts" id="chat-contacts" aria-label="Contactos"></section>
      ${current ? '<div class="pad"><button class="btn q" type="button" data-chat="back">Todos los chats</button></div>' : ''}
      ${current && bridge.setAlwaysOn && !current.blocked && alwaysOn.enabled ? `
      <div class="pad stack" id="always-on-control">
        <button class="btn" type="button" data-chat="always-on" id="always-on" aria-pressed="${alwaysOn.contacts.has(selected)}">${alwaysOn.contacts.has(selected) ? 'Siempre conectado con este contacto' : 'Incluir en Siempre conectado'}</button>
        <p class="mut sm">${alwaysOn.contacts.has(selected) ? 'WESH lo busca aunque cierres la app. Toca para dejarlo fuera.' : 'Este contacto quedó fuera de Siempre conectado.'}</p>
      </div>` : ''}
      ${current && bridge.startContinuous && !current.blocked && QA_BUILD && !bridge.setAlwaysOn ? `
      <div class="pad stack" id="continuous-control">
        <button class="btn p" type="button" data-chat="continuous" id="chat-continuous"></button>
        <p class="mut sm">WESH puede buscar a este contacto y enviar pendientes en segundo plano. Podés pausarlo cuando quieras.</p>
      </div>` : ''}
      <div class="chat-session pad" role="status" id="chat-session"></div>
      ${current ? `
      <header class="hd"><h2>${esc(current.alias)}${current.muted ? ' · silenciado' : ''}</h2>${bridge.startCall && !current.blocked ? `<button class="ico" type="button" data-chat="call-start" aria-label="Llamar a ${esc(current.alias)}">${ic('phone')}</button>` : ''}${bridge.listMedia ? `<button class="ico" type="button" data-chat="gallery" aria-label="Fotos, audios y archivos">${ic('foto')}</button>` : ''}<button class="btn q" data-chat="block">${current.blocked ? 'Desbloquear' : 'Bloquear'}</button></header>
      <p class="pad mut sm" id="chat-live" aria-live="polite"></p>
      ${bridge.setChatPreference ? `<details class="pad"><summary>Opciones del chat</summary><div class="msg-actions">
        <button class="btn q" type="button" data-chat="archive" data-on="${!current.archived}">${current.archived ? 'Sacar de archivados' : 'Archivar'}</button>
        ${current.muted
          ? '<button class="btn q" type="button" data-chat="mute" data-muted="off">Quitar silencio</button>'
          : '<button class="btn q" type="button" data-chat="mute" data-muted="8h">Silenciar 8 horas</button><button class="btn q" type="button" data-chat="mute" data-muted="week">Silenciar una semana</button><button class="btn q" type="button" data-chat="mute" data-muted="always">Silenciar siempre</button>'}
        <button class="btn q" type="button" data-chat="starred-here">Destacados de este chat</button>
      </div><p class="mut sm">Archivar, silenciar, fijar y destacar solo cambia este teléfono.</p>
      ${bridge.setChatTimer && !current.blocked ? `<p class="sm">Mensajes temporales</p><div class="msg-actions">${TIMER_OPTIONS.map(option =>
        `<button class="btn ${option.seconds === timer ? 'p' : 'q'}" type="button" data-chat="timer" data-seconds="${option.seconds}" aria-pressed="${option.seconds === timer}">${option.label}</button>`).join('')}</div>
      <p class="mut sm">Cambia el tiempo en los dos teléfonos. Cada teléfono borra los mensajes nuevos cuando pasa ese tiempo. No evita capturas de pantalla ni copias.</p>` : ''}
      ${account?.report ? '<div class="msg-actions"><button class="btn q" type="button" data-chat="report-open">Reportar este contacto</button></div>' : ''}</details>` : ''}
      ${reporting ? reportForm(current) : ''}
      <section class="pad stack sm" id="chat-pinned" aria-label="Mensajes fijados"></section>
      <div class="msgs" id="chat-log" role="log" aria-label="Historial"></div>
      ${current.blocked ? '<p class="pad mut">Contacto bloqueado.</p>' : recording?.peer === selected
        ? `<div class="comp" id="voice-bar" role="status"><button class="ico cor" type="button" data-chat="voice-discard" aria-label="Descartar nota de voz">${ic('trash')}</button>
          <div class="rec"><span class="dot"></span><span>Grabando · micrófono activo</span><span id="voice-time">${formatDuration(Date.now() - recording.startedAt, recording.maxMs)}</span></div>
          <button class="btn ${recording.once ? 'p' : 'q'} once" type="button" data-chat="voice-once" aria-pressed="${Boolean(recording.once)}" title="Tu contacto podrá oírla una sola vez">1 vez</button>
          <button class="ico send" type="button" data-chat="voice-send" aria-label="Enviar nota de voz">${ic('send')}</button></div>`
        : `${attachMenu && bridge.sendFile && !editing ? `<div class="pad attach-menu" role="group" aria-label="Adjuntar">
        <button class="btn q" type="button" data-chat="attach-album">${ic('foto')} Fotos y videos</button>
        <button class="btn q" type="button" data-chat="attach-file">${ic('doc')} Archivo</button>
        <button class="btn q" type="button" data-chat="attach-once">${ic('foto')} Foto de una vista</button>
        ${bridge.cancelScheduled ? `<button class="btn q" type="button" data-chat="schedule">${ic('wait')} Programar envío</button>` : ''}
        <label class="sm"><input type="checkbox" id="attach-compress" ${compressPhotos ? 'checked' : ''}> Hacer las fotos más livianas (y quitarles la ubicación)</label></div>` : ''}
      ${replying?.peer === selected ? `<div class="pad sm comp-note" role="status">Respondiendo a: ${replying.thumb ? `<img class="quote-thumb" alt="" src="${replying.thumb}">` : ''}${esc(replying.quote)} <button class="btn q" type="button" data-chat="reply-cancel">No responder</button></div>` : ''}
      ${scheduling?.peer === selected && !editing ? `<div class="pad sm comp-note" role="group" aria-label="Programar envío"><label>Enviar el <input type="datetime-local" id="schedule-at" value="${esc(scheduling.value)}" min="${esc(localInput(Date.now() + 60000))}" max="${esc(localInput(Date.now() + SCHEDULE_MAX_MS))}"></label>
        <span class="mut">Sale cuando haya conexión con esta persona a partir de esa hora.</span> <button class="btn q" type="button" data-chat="schedule-cancel">No programar</button></div>` : ''}
      ${editing?.peer === selected ? `<div class="pad sm comp-note" role="status">Editando tu mensaje <button class="btn q" type="button" data-chat="edit-cancel">No editar</button></div>` : ''}
      <form class="comp" id="message-form">${bridge.sendFile && !editing ? `<button class="ico" type="button" data-chat="attach" aria-label="Adjuntar" aria-expanded="${attachMenu}">${ic('plus')}</button>` : ''}<textarea id="chat-text" aria-label="${editing ? 'Mensaje editado' : 'Mensaje'}" placeholder="${editing ? 'Corrige tu mensaje' : 'Escribe un mensaje'}" required rows="1"></textarea>
      ${bridge.startVoice && !editing ? `<button class="ico" type="button" data-chat="voice-start" aria-label="Grabar nota de voz: toca, o mantén pulsado y suelta para enviar">${ic('mic')}</button>` : ''}
      <button class="ico send" type="submit" aria-label="Enviar mensaje">${ic('send')}</button></form>`}`
      : `<div class="empty"><p>${contacts.length ? 'Elige un contacto para ver la conversación.' : 'Abre Radar y toca a una persona cercana para agregarla y empezar a chatear.'}</p>
        <button class="btn p" type="button" data-tab="radar">Abrir Radar</button></div>`}`;
    const role = root.querySelector('#chat-role');
    role.value = defaults.role;
    root.querySelector('#chat-pin').value = defaults.pin || selected;
    root.querySelector('#chat-host').value = defaults.host;
    const text = root.querySelector('#chat-text');
    if (text) text.value = editing?.peer === selected ? editing.body : drafts.get(selected) || '';
    root.oninput = onInput;
    root.onclick = onClick;
    root.onsubmit = onSubmit;
    root.oncontextmenu = onContextMenu;
    root.onpointerdown = onPointerDown;
    paintContacts();
    paintFound();
    paintSession();
    paintCall();
    refreshMessages();
  }

  const inChat = () => root?.querySelector('#chat-session');

  function paintSession() {
    const label = inChat();
    if (!label) return;
    const active = session.status !== 'idle';
    const continuousButton = root.querySelector('#chat-continuous');
    if (continuousButton) {
      continuousButton.textContent = session.continuous ? 'Pausar conexión continua' : 'Activar conexión continua';
      continuousButton.disabled = loading;
    }
    label.textContent = [statusLabels[session.status], setupError || session.detail].filter(Boolean).join(' · ');
    const liveRole = root.querySelector('#chat-role');
    const direct = liveRole.value === 'direct';
    const ble = liveRole.value === 'bluetooth';
    // Al escuchar, el teléfono usa su propia IPv4 de la Wi-Fi: solo quien conecta escribe la dirección.
    const join = liveRole.value === 'join';
    root.querySelector('#chat-host-field').hidden = !join;
    root.querySelector('#chat-host').required = join;
    root.querySelector('#chat-start').disabled = loading || active || (direct && !link.connected) || (ble && !bleLink.connected);
    root.querySelector('#chat-stop').disabled = loading || !active;
    root.querySelector('#chat-link').textContent = ble
      ? (bleLink.connected ? 'Enlace Bluetooth disponible. Verifica la huella.' : 'Conecta el teléfono desde Radar.') : direct
      ? (link.connected ? 'Grupo Wi-Fi Direct conectado.' : 'Forma primero un grupo desde Radar.')
      : 'Ambos teléfonos deben compartir la misma red local.';
  }

  function paintContacts() {
    const list = root?.querySelector('#chat-contacts');
    if (!list) return;
    const reachable = contacts.filter(row => !row.blocked);
    const archived = contacts.filter(row => row.archived && row.fingerprint !== selected).length;
    const visible = contacts.filter(row => showArchived || !row.archived || row.fingerprint === selected);
    list.innerHTML = visible.map(row => `<button class="btn ${row.fingerprint === selected ? 'p' : ''}" data-chat="contact" data-peer="${esc(row.fingerprint)}">${esc(row.alias)}${row.blocked ? ' · bloqueado' : ''}${row.muted ? ' · silenciado' : ''}${row.archived ? ' · archivado' : ''}${row.fingerprint !== selected && drafts.get(row.fingerprint)?.trim() ? ' · borrador' : ''}</button>`).join('')
      + (archived && !selected ? `<button class="btn q" data-chat="show-archived">${showArchived ? 'Ocultar archivados' : `Archivados (${archived})`}</button>` : '')
      + groups.filter(row => !row.zone || row.id === selectedGroup).map(row => `<button class="btn" data-chat="group" data-group="${esc(row.id)}">${ic(row.zone ? 'grid' : row.channel ? 'canal' : 'group')} ${esc(row.name)}${row.zone ? ' · zona' : ''}${row.active ? '' : ' · ya no estás'}${row.muted ? ' · silenciado' : ''}</button>`).join('')
      + (bridge.createGroup && reachable.length && !selected
        ? '<button class="btn q" data-chat="group-new">Nuevo grupo</button><button class="btn q" data-chat="channel-new">Nuevo canal</button>' : '');
  }

  async function refreshContacts() {
    try {
      const result = await bridge.listContacts();
      const known = Boolean(contact());
      contacts = result.contacts;
      for (const row of contacts) if (row.draft && !drafts.has(row.fingerprint)) {
        drafts.set(row.fingerprint, row.draft);
        const box = row.fingerprint === selected && !editing ? root?.querySelector('#chat-text') : null;
        if (box && !box.value) box.value = row.draft;
      }
      if (!selected && session.status === 'authenticated' && contacts.some(row => row.fingerprint === session.peer)) {
        selected = session.peer;
        if (inChat()) paint();
      } else if (selected && !known && contact() && inChat()) {
        // A contact added a moment ago by the radar: open its conversation as soon as it is stored.
        paint();
      }
      paintContacts();
    } catch (error) {
      setupError = error.message;
      paintSession();
    }
  }

  async function refreshMessages() {
    const log = root?.querySelector('#chat-log');
    if (!log || !selected) return;
    const request = ++epoch;
    try {
      const result = await bridge.listMessages({fingerprint: selected});
      const {messages} = result;
      if (request !== epoch || log !== root?.querySelector('#chat-log')) return;
      timer = Number(result.timer) || 0;
      if (result.typing === false) typingUntil = 0;
      paintLive();
      shown = messages;
      const offer = linkBridge?.request && !contact()?.blocked ? activeOffer(messages) : null;
      const typed = log.querySelector('#link-url');
      const keep = typed ? {value: typed.value, focused: document.activeElement === typed} : null;
      const albums = albumRuns(messages);
      const inAlbum = new Set([...albums.values()].flatMap(run => run.slice(1).map(item => item.id)));
      log.innerHTML = messages.map(message => {
        if (inAlbum.has(message.id)) return '';
        const album = albums.get(message.id);
        const time = new Date(message.time).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'});
        const quoted = message.replyTo ? messages.find(item => item.id === message.replyTo) : null;
        const thumb = quoted && canPreview(quoted) && !isOnceImage(quoted)
          ? `<img class="quote-thumb" alt="" data-preview="${esc(quoted.id)}" src="${previews.get(quoted.id) || ''}">` : '';
        const quote = message.replyTo ? `<span class="sm mut quote">${thumb}${esc(quoteLine(messages, message.replyTo))}</span><br>` : '';
        const content = album ? albumContent(album) : message.deleted
          ? `<em>${esc(deletedLine(message))}</em>`
          : message.media
          ? `${mediaBody(message)}
            ${canOpen(message) && !canPreview(message) && !isOnce(message) && bridge.openFile ? `<br><button class="btn" type="button" data-chat="open-file" data-message="${esc(message.id)}">Abrir</button>` : ''}
            ${canPause(message) && bridge.pauseFile ? `<button class="btn q" type="button" data-chat="pause-file" data-paused="${message.media.state === 'paused'}" data-message="${esc(message.id)}">${message.media.state === 'paused' ? 'Seguir' : 'Pausar'}</button>` : ''}
            ${canCancel(message) && bridge.cancelFile ? `<button class="btn q" type="button" data-chat="cancel-file" data-message="${esc(message.id)}">Cancelar</button>` : ''}`
          : parseLink(message.body)
          ? linkContent(message, parseLink(message.body), offer)
          : parseEverywhere(message.body)
          ? everywhereContent(message, parseEverywhere(message.body))
          : message.safe
          ? `<strong class="${['sos', 'help'].includes(message.safe.kind) ? 'safe-urgent' : ''}">${esc(safeHeadline(message.safe, message.outgoing))}</strong>
            ${message.safe.note ? `<br>${esc(message.safe.note)}` : ''}
            ${hasLocation(message.safe) ? `<br><span class="sm">${ic('pin')} ${esc(locationText(message.safe))}. ${esc(accuracyNote(message.safe))}</span>
              <br><button class="btn q sm" type="button" data-chat="safe-map" data-message="${esc(message.id)}">Ver en el mapa</button>` : ''}
            ${!message.outgoing && message.safe.kind === 'check' && !contact()?.blocked
              ? `<br><button class="btn" type="button" data-chat="safe-ok">Estoy bien</button>` : ''}`
          : message.zone
          ? `<strong>${esc(message.zone.name)}</strong><br>Copia de zona · ${message.zone.includesNotes ? 'con notas' : 'solo nombre'}
            ${!message.outgoing && !contact()?.blocked && bridge.importZone
              ? `<br><button class="btn" type="button" data-chat="import-zone" data-message="${esc(message.id)}">Guardar en Zonas</button>` : ''}`
          : esc(message.body);
        const chips = reactionChips(message.reactions).map(chip =>
          `<span class="chip ${chip.mine ? 'p' : ''}" aria-label="${chip.mine ? 'Tu reacción' : 'Reacción'} ${esc(chip.emoji)}">${esc(chip.emoji)}${chip.count > 1 ? ` ${chip.count}` : ''}</span>`).join('');
        return `<article class="m ${message.outgoing ? 'me' : ''} ${message.outgoing && !message.delivered ? 'wait' : ''}"><div class="bub">${quote}${content}<time>${message.pinned ? 'Fijado · ' : ''}${message.starred ? '★ ' : ''}${esc(time)}${message.edited && !message.deleted ? ' · editado' : ''}</time>${message.scheduledFor ? `<span class="sm scheduled">Programado para ${esc(new Date(message.scheduledFor).toLocaleString([], {dateStyle: 'short', timeStyle: 'short'}))}${bridge.cancelScheduled ? ` <button class="btn q sm" type="button" data-chat="unschedule" data-message="${esc(message.id)}">Cancelar</button>` : ''}</span>` : ''}</div>
          ${chips ? `<div class="reactions">${chips}</div>` : ''}
          ${bridge.deleteMessage ? `<button class="btn q sm" type="button" data-chat="msg-menu" data-message="${esc(message.id)}" aria-expanded="${menuFor === message.id}">Opciones</button>` : ''}
          ${album ? album.filter(item => item.id === menuFor).map(messageMenu).join('') : menuFor === message.id ? messageMenu(message) : ''}
          ${message.outgoing ? `<span class="sm mut chat-receipt" data-courier="${esc(courierCode(message))}">${courierLabel(message)}</span>` : ''}</article>`;
      }).join('') || '<p class="mut">Todavía no hay mensajes.</p>';
      const retyped = keep && log.querySelector('#link-url');
      if (retyped) { retyped.value = keep.value; if (keep.focused) retyped.focus(); }
      log.scrollTop = log.scrollHeight;
      loadPreviews(messages);
      loadWaves(messages);
      paintPinned(request);
    } catch (error) {
      if (request === epoch) log.textContent = error.message;
    }
  }

  // WESH Everywhere: notes and clipboard text between the person's own devices. Copying happens
  // only when the person taps Copiar.
  function everywhereContent(message, info) {
    const headline = `<strong>${esc(everywhereHeadline(info, message.outgoing))}</strong>`;
    if (info.kind !== 'clipboard') return headline;
    const copy = !message.outgoing && everywhereBridge?.copy
      ? `<br><button class="btn" type="button" data-chat="copy-clipboard" data-message="${esc(message.id)}">Copiar</button>` : '';
    return `${headline}<br><span style="white-space:pre-wrap;overflow-wrap:anywhere">${esc(info.text)}</span>${copy}`;
  }

  // WESH Link: a contact's offer shows a small form to ask that phone for one page.
  function linkContent(message, info, offer) {
    const detail = linkDetail(info);
    const form = offer?.id === message.id
      ? `<form class="stack" id="link-form"><label class="sm" for="link-url">Dirección de la página</label>
        <input id="link-url" type="url" inputmode="url" autocomplete="off" required maxlength="2048" placeholder="https://${esc(offer.sites[0])}/">
        <button class="btn p" type="submit">Pedir página</button></form>
        <span class="sm mut">${esc(contact()?.alias || 'Tu contacto')} verá la dirección que pidas. La página llega como texto, sin imágenes ni código.</span>`
      : '';
    return `<strong>${esc(linkHeadline(info, message.outgoing))}</strong>${detail ? `<br><span class="sm" style="overflow-wrap:anywhere">${esc(detail)}</span>` : ''}${form ? `<br>${form}` : ''}`;
  }

  function reportForm(current) {
    if (reporting.notice) return `<div class="pad stack" role="status"><p class="sm">${esc(reporting.notice)}</p>
      <button class="btn q" type="button" data-chat="report-close">Listo</button></div>`;
    if (!reporting.signedIn) return `<div class="pad stack" role="status"><p class="sm">Para enviar un reporte necesitas iniciar sesión en Tú, en Mi cuenta. ${current.blocked ? '' : 'Puedes bloquear a este contacto sin cuenta.'}</p>
      <button class="btn q" type="button" data-chat="report-close">Cerrar</button></div>`;
    return `<form class="pad stack" id="chat-report-form">
      <p class="sm">Se envía a WESH el motivo, lo que escribas y la huella pública de este contacto. No se envía ningún mensaje, nombre ni archivo del chat.</p>
      <label for="report-category">Motivo</label>
      <select id="report-category">${REPORT_CATEGORIES.map(option => `<option value="${option.value}">${option.label}</option>`).join('')}</select>
      <label for="report-text">Qué pasó</label>
      <textarea id="report-text" required maxlength="1900" rows="3"></textarea>
      ${current.blocked ? '' : '<label class="sm"><input type="checkbox" id="report-block"> Bloquear también a este contacto en este teléfono</label>'}
      <p class="mut sm" id="report-error" role="alert"></p>
      <div class="msg-actions"><button class="btn p" type="submit">Enviar reporte</button><button class="btn q" type="button" data-chat="report-close">No reportar</button></div>
    </form>`;
  }

  function paintCall() {
    const bar = root?.querySelector('#call-bar');
    clearTimeout(callClock);
    if (!bar) return;
    const line = callLine(call, Date.now(), callSeen);
    bar.hidden = !line;
    if (!line) { bar.innerHTML = ''; return; }
    const video = call.phase === 'active' && bridge.setCallVideo ? call.video : null;
    const camera = video?.possible
      ? `<button class="btn q" type="button" data-chat="call-camera" data-on="${!video.mine}">${video.mine ? 'Apagar cámara' : 'Encender cámara'}</button>${video.mine ? '<button class="btn q" type="button" data-chat="call-flip">Cambiar cámara</button>' : ''}`
      : '';
    const buttons = call.phase === 'ringing'
      ? '<button class="btn p" type="button" data-chat="call-accept">Contestar</button><button class="btn q" type="button" data-chat="call-end">Rechazar</button>'
      : call.phase === 'calling'
      ? '<button class="btn q" type="button" data-chat="call-end">Cancelar</button>'
      : call.phase === 'active'
      ? `<button class="btn q" type="button" data-chat="call-mute" data-muted="${!call.muted}">${call.muted ? 'Activar micrófono' : 'Silenciar micrófono'}</button>${camera}<button class="btn p" type="button" data-chat="call-end">Colgar</button>`
      : '<button class="btn q" type="button" data-chat="call-dismiss">Entendido</button>';
    if (call.phase !== 'active') cameraNote = '';
    if (call.cameraProblem) cameraNote = call.cameraProblem;
    bar.innerHTML = `<p class="sm">${call.phase === 'active' ? '<span class="dot"></span> ' : ''}${esc(line)}</p>
      ${call.phase === 'ringing' || call.phase === 'calling' ? '<p class="mut sm">Llamada por la conexión Wi-Fi con tu contacto. Sigue aunque salgas de WESH; la cámara se pausa al salir.</p>' : ''}
      ${call.phase === 'active' && cameraNote ? `<p class="mut sm">${esc(cameraNote)}</p>` : ''}
      ${call.phase === 'active' && call.bluetooth ? `<p class="mut sm">${call.codec === 'opus' ? 'Por Bluetooth, sin Wi-Fi ni datos: solo voz, comprimida.' : 'Por Bluetooth: esperando que el otro teléfono acepte voz comprimida…'}</p>` : ''}
      <div class="msg-actions">${buttons}</div>`;
    paintVideo(video);
    if (call.phase === 'active') callClock = setTimeout(paintCall, 1000);
  }

  // Video calls: frames arrive as small JPEGs with the quarter turns that show them upright; this
  // phone's own camera shows mirrored in the corner, as a mirror would.
  function paintVideo(video) {
    const stage = root?.querySelector('#call-video');
    if (!stage) return;
    const on = Boolean(video && (video.mine || video.theirs));
    stage.hidden = !on;
    stage.querySelector('#call-self').hidden = !video?.mine;
    stage.querySelector('#call-remote').hidden = !video?.theirs;
    stage.querySelector('#call-wait').hidden = Boolean(video?.theirs);
  }

  function drawVideo({who, data, turns = 0, stopped} = {}) {
    const canvas = root?.querySelector(who === 'self' ? '#call-self' : '#call-remote');
    if (!canvas) return;
    if (stopped || !data) {
      canvas.getContext('2d')?.clearRect(0, 0, canvas.width, canvas.height);
      if (call?.video) {
        call.video = {...call.video, [who === 'self' ? 'mine' : 'theirs']: false};
        paintVideo(call.video);
      }
      return;
    }
    if (who !== 'self' && call?.video && !call.video.theirs) {
      call.video = {...call.video, theirs: true};
      paintVideo(call.video);
    }
    const image = new Image();
    image.onload = () => {
      const side = turns % 2 === 1;
      const width = side ? image.height : image.width;
      const height = side ? image.width : image.height;
      if (canvas.width !== width) canvas.width = width;
      if (canvas.height !== height) canvas.height = height;
      const pen = canvas.getContext('2d');
      if (!pen) return;
      pen.save();
      pen.translate(width / 2, height / 2);
      if (who === 'self') pen.scale(-1, 1);
      pen.rotate(turns * Math.PI / 2);
      pen.drawImage(image, -image.width / 2, -image.height / 2);
      pen.restore();
    };
    image.src = `data:image/jpeg;base64,${data}`;
  }

  function paintLive() {
    const line = root?.querySelector('#chat-live');
    if (!line) return;
    clearTimeout(typingClock);
    const typing = typingUntil > Date.now();
    line.textContent = [typing ? 'escribiendo…' : '', timerLine(timer)].filter(Boolean).join(' · ');
    line.hidden = !line.textContent;
    if (typing) typingClock = setTimeout(paintLive, typingUntil - Date.now() + 50);
  }

  // Photos and videos show as themselves and open full screen; audio and voice notes play right in
  // the message, with their outline when WESH can read it. Once-only files show only a button.
  function mediaBody(message) {
    const id = esc(message.id);
    const line = `<span class="sm">${esc(mediaLine(message, measure(message)))}</span>`;
    if (isOnceImage(message) && canPreview(message) && bridge.previewImage) {
      return `<button class="btn once-photo" type="button" data-chat="view-image" data-message="${id}">${ic('foto')} Ver foto · una vez</button><br>${line}`;
    }
    if (canPreview(message) && bridge.previewImage) return `${mediaTile(message)}${line}`;
    if (canPlay(message) && bridge.playAudio) {
      const live = playing?.messageId === message.id ? playing : null;
      const fresh = isOnce(message) && !message.outgoing && !live;
      const voice = isVoiceNote(message) || isOnce(message);
      const seek = voice && bridge.audioWaveform
        ? `<div class="wave" data-chat="audio-wave" data-message="${id}" data-wave="${id}" role="slider" aria-label="Posición del audio" aria-valuemin="0" aria-valuemax="${live?.duration || 0}" aria-valuenow="${live?.position || 0}">${waveBars(message.id, live)}</div>`
        : `<input type="range" min="0" step="100" max="${live?.duration || 0}" value="${live?.position || 0}" data-audio-seek="${id}" aria-label="Posición del audio" ${live ? '' : 'disabled'}>`;
      return `<div class="aud" data-audio="${id}"><button class="ico" type="button" data-chat="audio-play" data-message="${id}" aria-label="${live?.playing ? 'Pausar' : 'Reproducir'}">${ic(live?.playing ? 'pause' : 'play')}</button>
        ${seek}
        <span class="sm" data-audio-time="${id}">${live ? `${formatDuration(live.position)} / ${formatDuration(live.duration)}` : '0:00'}</span>
        ${bridge.setAudioSpeed ? `<button class="btn q speed" type="button" data-chat="audio-speed" aria-label="Velocidad ${audioSpeed}x">${String(audioSpeed).replace('.', ',')}x</button>` : ''}</div>
        ${fresh ? `<span class="sm mut">Se borra de este teléfono al empezar a sonar.</span><br>` : ''}${line}`;
    }
    return `<strong>${esc(message.body)}</strong><br>${line}`;
  }

  function mediaTile(message, extra = '') {
    const id = esc(message.id);
    const length = durations.get(message.id);
    return `<button class="media-img${isVideo(message) ? ' vid' : ''}${extra}" type="button" data-chat="view-image" data-message="${id}" aria-label="${isVideo(message) ? 'Ver video' : 'Ver foto'} ${esc(message.body)}"><img alt="" data-preview="${id}" src="${previews.get(message.id) || ''}">${isVideo(message) ? `<span class="play" aria-hidden="true">${ic('play')}</span><span class="dur" data-duration="${id}">${length ? formatDuration(length) : ''}</span>` : ''}</button>`;
  }

  function waveBars(id, live) {
    const bars = waves.get(id);
    if (!bars) return '<span class="wave-empty"></span>';
    const done = live?.duration ? Math.round(bars.length * live.position / live.duration) : 0;
    return bars.map((bar, index) => `<i class="${index < done ? 'on' : ''}" style="height:${Math.max(8, bar)}%"></i>`).join('');
  }

  /** Several photos and videos sent together read as one album. */
  function albumRuns(messages) {
    const runs = new Map();
    let run = [];
    const fits = (message, previous) => canPreview(message) && !isOnce(message) && !message.deleted && !message.replyTo
      && (!previous || (previous.outgoing === message.outgoing && Math.abs(message.time - previous.time) < 120000));
    const close = () => { if (run.length > 1) runs.set(run[0].id, run); run = []; };
    for (const message of messages) {
      if (fits(message, run.at(-1))) run.push(message);
      else { close(); if (fits(message)) run.push(message); }
    }
    close();
    return runs;
  }

  function albumContent(items) {
    return `<div class="album" data-count="${Math.min(items.length, 4)}">${items.map(item => mediaTile(item, ' tile')).join('')}</div>
      <span class="sm">${items.length} ${items.every(isVideo) ? 'videos' : items.some(isVideo) ? 'fotos y videos' : 'fotos'}${items.some(item => item.outgoing && !item.delivered) ? ' · enviando' : ''}</span>`;
  }

  function paintPreview(id, url) {
    const scope = typeof document !== 'undefined' ? document : root;
    scope?.querySelectorAll(`img[data-preview="${id}"]`).forEach(img => { img.src = url; });
    const length = durations.get(id);
    if (length) scope?.querySelectorAll(`[data-duration="${id}"]`).forEach(node => { node.textContent = formatDuration(length); });
  }

  function loadPreviews(messages) {
    if (!bridge.previewImage) return;
    const peer = selected;
    for (const message of messages) {
      if (!canPreview(message) || isOnceImage(message) || previews.has(message.id)) continue;
      previews.set(message.id, '');
      previewQueue = previewQueue.then(() => bridge.previewImage({fingerprint: peer, messageId: message.id}))
        .then(({url, duration}) => {
          previews.set(message.id, url);
          if (duration) durations.set(message.id, duration);
          paintPreview(message.id, url);
        })
        .catch(() => previews.delete(message.id));
    }
  }

  function loadWaves(messages) {
    if (!bridge.audioWaveform) return;
    const peer = selected;
    for (const message of messages) {
      if (!canPlay(message) || !(isVoiceNote(message) || isOnce(message)) || waves.has(message.id)) continue;
      waves.set(message.id, null);
      previewQueue = previewQueue.then(() => bridge.audioWaveform({fingerprint: peer, messageId: message.id}))
        .then(({bars}) => {
          waves.set(message.id, bars);
          const box = root?.querySelector(`[data-wave="${message.id}"]`);
          if (box) box.innerHTML = waveBars(message.id, playing?.messageId === message.id ? playing : null);
        })
        .catch(() => {});
    }
  }

  /**
   * Full-screen viewer for photos and videos, with the next and previous ones of [list]. A once-only
   * photo is shown with screenshots blocked and is gone from this phone as soon as it appears.
   */
  async function openViewer(messageId, list = shown) {
    if (typeof document === 'undefined') return;
    const peer = selected;
    const items = list.filter(item => canPreview(item) && (!isOnceImage(item) || item.id === messageId));
    let index = Math.max(0, items.findIndex(item => item.id === messageId));
    closeViewer();
    const overlay = document.createElement('div');
    overlay.className = 'viewer';
    overlay.setAttribute('role', 'dialog');
    overlay.setAttribute('aria-modal', 'true');
    document.body.append(overlay);
    let secure = false;
    const show = async () => {
      const item = items[index];
      if (!item) return;
      const once = isOnceImage(item);
      overlay.setAttribute('aria-label', isVideo(item) ? 'Video' : 'Foto');
      overlay.innerHTML = `<button class="ico" type="button" data-viewer="close" aria-label="Cerrar">${ic('x')}</button>
        <div class="viewer-stage">${isVideo(item) ? '<p class="mut">Preparando el video…</p>' : `<img alt="" src="${once ? '' : previews.get(item.id) || ''}">`}</div>
        <div class="viewer-bar">
          ${items.length > 1 && !once ? `<button class="ico" type="button" data-viewer="prev" aria-label="Anterior" ${index === 0 ? 'disabled' : ''}>${ic('back')}</button><span class="sm">${index + 1} de ${items.length}</span><button class="ico flip" type="button" data-viewer="next" aria-label="Siguiente" ${index === items.length - 1 ? 'disabled' : ''}>${ic('back')}</button>` : ''}
          ${once ? `<span class="sm">Foto de una vista${item.outgoing ? '' : ' · ya no estará en este teléfono'}</span>`
            : bridge.openFile ? '<button class="btn q" type="button" data-viewer="open">Abrir con otra app</button>' : ''}
        </div>`;
      if (bridge.closeVideo) bridge.closeVideo().catch(() => {});
      try {
        if (isVideo(item) && bridge.openVideo) {
          const {path} = await bridge.openVideo({fingerprint: peer, messageId: item.id});
          const src = globalThis.Capacitor?.convertFileSrc ? globalThis.Capacitor.convertFileSrc(path) : `file://${path}`;
          const stage = overlay.querySelector('.viewer-stage');
          if (stage && items[index] === item) stage.innerHTML = `<video controls autoplay playsinline src="${esc(src)}"></video>`;
        } else {
          if (once && bridge.setSecure) { await bridge.setSecure({on: true}); secure = true; }
          const {url} = await bridge.previewImage({fingerprint: peer, messageId: item.id, full: true});
          const img = overlay.querySelector('img');
          if (img && items[index] === item) img.src = url;
          if (once) refreshMessages();
        }
      } catch (error) {
        const stage = overlay.querySelector('.viewer-stage');
        if (stage) stage.innerHTML = `<p class="mut">${esc(error?.message || 'No se pudo mostrar.')}</p>`;
      }
    };
    overlay.addEventListener('click', event => {
      const action = event.target.closest('[data-viewer]')?.dataset.viewer;
      if (action === 'open') bridge.openFile({fingerprint: peer, messageId: items[index].id}).catch(() => {});
      else if (action === 'prev' && index > 0) { index--; show(); }
      else if (action === 'next' && index < items.length - 1) { index++; show(); }
      else if (action === 'close') closeViewer();
    });
    overlay.closeViewer = () => {
      if (secure && bridge.setSecure) bridge.setSecure({on: false}).catch(() => {});
      if (bridge.closeVideo) bridge.closeVideo().catch(() => {});
    };
    await show();
  }

  function closeViewer() {
    if (typeof document === 'undefined') return;
    const open = document.querySelector('.viewer');
    if (!open) return;
    open.closeViewer?.();
    open.remove();
  }

  /** Every photo, video, audio and file of the open chat, in one place. */
  async function openGallery(tab = 'visual') {
    if (typeof document === 'undefined' || !bridge.listMedia) return;
    const peer = selected;
    document.querySelector('.gallery')?.remove();
    const panel = document.createElement('div');
    panel.className = 'gallery';
    panel.setAttribute('role', 'dialog');
    panel.setAttribute('aria-modal', 'true');
    panel.setAttribute('aria-label', 'Fotos, audios y archivos');
    document.body.append(panel);
    let items = [];
    const paintGallery = () => {
      const visual = items.filter(item => canPreview(item) || isOnceImage(item));
      const sounds = items.filter(item => /^audio\//.test(item.media.mime));
      const others = items.filter(item => !visual.includes(item) && !sounds.includes(item));
      const pick = {visual, sounds, others}[tab];
      const tabs = [['visual', 'Fotos y videos', visual], ['sounds', 'Audios', sounds], ['others', 'Archivos', others]]
        .map(([key, label, list]) => `<button class="btn ${tab === key ? 'p' : 'q'}" type="button" data-g="tab" data-tab="${key}" aria-pressed="${tab === key}">${label} · ${list.length}</button>`).join('');
      const body = !pick.length ? '<p class="mut pad">Nada por aquí todavía.</p>'
        : tab === 'visual' ? `<div class="album gallery-grid">${pick.map(item => isOnceImage(item)
          ? `<span class="media-img tile once-tile">${ic('foto')}<span class="sm">Una vista</span></span>` : mediaTile(item, ' tile')).join('')}</div>`
        : `<div class="stack">${pick.map(item => `<article class="m ${item.outgoing ? 'me' : ''}"><div class="bub">${tab === 'sounds' ? mediaBody(item)
          : `<strong>${esc(item.body)}</strong><br><span class="sm">${esc(mediaLine(item))}</span>${canOpen(item) && bridge.openFile ? `<br><button class="btn" type="button" data-g="open" data-message="${esc(item.id)}">Abrir</button>` : ''}`}
          <time>${esc(new Date(item.time).toLocaleString([], {dateStyle: 'short', timeStyle: 'short'}))}</time></div></article>`).join('')}</div>`;
      panel.innerHTML = `<header class="hd"><h2>Fotos, audios y archivos</h2><button class="ico" type="button" data-g="close" aria-label="Cerrar">${ic('x')}</button></header>
        <div class="pad msg-actions">${tabs}</div><div class="gallery-body">${body}</div>`;
      loadPreviews(visual);
      if (tab === 'sounds') loadWaves(sounds);
    };
    panel.addEventListener('click', async event => {
      const target = event.target.closest('[data-g], [data-chat]');
      if (!target) return;
      const action = target.dataset.g || target.dataset.chat;
      try {
        if (action === 'close') { panel.remove(); return; }
        if (action === 'tab') { tab = target.dataset.tab; paintGallery(); return; }
        if (action === 'open') { await bridge.openFile({fingerprint: peer, messageId: target.dataset.message}); return; }
        if (action === 'view-image') { openViewer(target.dataset.message, items.filter(item => canPreview(item) && !isOnceImage(item))); return; }
        if (action === 'audio-play' || action === 'audio-speed' || action === 'audio-wave') await audioAction(action, target, event);
      } catch (error) {
        setupError = error?.message || 'No se pudo completar.';
        paintSession();
      }
    });
    panel.innerHTML = '<p class="mut pad">Buscando en esta conversación…</p>';
    try {
      items = (await bridge.listMedia({fingerprint: peer})).messages || [];
    } catch {
      items = [];
    }
    paintGallery();
  }

  async function audioAction(action, button, event) {
    const id = button.dataset.message;
    if (action === 'audio-speed') {
      audioSpeed = audioSpeed === 1 ? 1.5 : audioSpeed === 1.5 ? 2 : 1;
      await bridge.setAudioSpeed({speed: audioSpeed});
      const label = `${String(audioSpeed).replace('.', ',')}x`;
      document.querySelectorAll?.('[data-chat="audio-speed"]').forEach(node => { node.textContent = label; node.setAttribute('aria-label', `Velocidad ${audioSpeed}x`); });
      return;
    }
    if (action === 'audio-wave') {
      if (playing?.messageId !== id || !playing.duration) return;
      const box = button.getBoundingClientRect();
      const share = Math.min(1, Math.max(0, (event.clientX - box.left) / box.width));
      await bridge.seekAudio({messageId: id, position: Math.round(share * playing.duration)});
      return;
    }
    if (playing?.messageId === id) await bridge.toggleAudio({messageId: id});
    else await bridge.playAudio({fingerprint: selected, messageId: id, speed: audioSpeed});
  }

  function paintAudio(value) {
    const scope = typeof document !== 'undefined' ? document : root;
    scope?.querySelectorAll(`[data-audio="${value.messageId}"]`).forEach(box => {
      const live = value.ended ? null : value;
      const button = box.querySelector('[data-chat="audio-play"]');
      button.innerHTML = ic(live?.playing ? 'pause' : 'play');
      button.setAttribute('aria-label', live?.playing ? 'Pausar' : 'Reproducir');
      const range = box.querySelector('[data-audio-seek]');
      if (range) {
        range.max = String(live?.duration || 0);
        range.value = String(live?.position || 0);
        range.disabled = !live;
      }
      const wave = box.querySelector('[data-wave]');
      if (wave) {
        wave.innerHTML = waveBars(value.messageId, live);
        wave.setAttribute('aria-valuemax', String(live?.duration || 0));
        wave.setAttribute('aria-valuenow', String(live?.position || 0));
      }
      box.querySelector('[data-audio-time]').textContent = live ? `${formatDuration(live.position)} / ${formatDuration(live.duration)}` : '0:00';
    });
  }

  function stopAudio() {
    closeViewer();
    if (typeof document !== 'undefined') document.querySelector('.gallery')?.remove();
    if (!playing || !bridge.stopAudio) return;
    playing = null;
    bridge.stopAudio().catch(() => {});
  }

  function leaveChat() {
    stopAudio();
    reporting = null;
    sendTyping(false);
    typingUntil = 0;
    timer = 0;
  }

  function sendTyping(active) {
    if (!bridge.setTyping || !selected || contact()?.blocked) return;
    if (!active && !typingSent) return;
    typingSent = active ? Date.now() : 0;
    bridge.setTyping({fingerprint: selected, active}).catch(() => {});
  }

  async function paintPinned(request) {
    const bar = root?.querySelector('#chat-pinned');
    if (!bar || !bridge.searchMessages) return;
    try {
      const {results} = await bridge.searchMessages({fingerprint: selected, only: 'pinned'});
      if (request !== epoch || bar !== root?.querySelector('#chat-pinned')) return;
      bar.innerHTML = results.map(row => `<p class="quote">Fijado: ${esc(snippet(row.body))}</p>`).join('');
    } catch {
      bar.textContent = '';
    }
  }

  function paintFound() {
    const box = root?.querySelector('#chat-search-results');
    if (!box) return;
    if (!found) { box.innerHTML = ''; return; }
    box.innerHTML = `<p class="sm mut">${esc(found.label)}</p>`
      + (found.results.length
        ? found.results.map(row => `<button class="btn q" type="button" data-chat="contact" data-peer="${esc(row.fingerprint)}">${esc(row.alias)} · ${row.outgoing ? 'Tú: ' : ''}${esc(snippet(row.body))}</button>`).join('')
        : '<p class="mut">No hay mensajes que coincidan.</p>')
      + '<button class="btn q" type="button" data-chat="search-clear">Cerrar búsqueda</button>';
  }

  /** A long press (or right click) on a message opens the same options as its Opciones button. */
  function onContextMenu(event) {
    const tile = event.target.closest('.album [data-chat="view-image"]');
    if (tile && bridge.deleteMessage) {
      event.preventDefault();
      menuFor = menuFor === tile.dataset.message ? '' : tile.dataset.message;
      refreshMessages();
      return;
    }
    const opener = event.target.closest('article.m')?.querySelector('[data-chat="msg-menu"]');
    if (!opener || event.target.closest('a, input, textarea, button')) return;
    event.preventDefault();
    if (opener.getAttribute('aria-expanded') === 'true') return;
    if (typeof navigator !== 'undefined' && navigator.vibrate) navigator.vibrate(10);
    opener.click();
  }

  function messageMenu(message) {
    const id = esc(message.id);
    const mine = message.reactions?.me || '';
    const reactions = canReact(message) && bridge.reactToMessage
      ? QUICK_REACTIONS.map(emoji => `<button class="btn ${emoji === mine ? 'p' : 'q'}" type="button" data-chat="react" data-message="${id}" data-emoji="${emoji === mine ? '' : emoji}" aria-label="${emoji === mine ? 'Quitar reacción' : 'Reaccionar con'} ${emoji}">${emoji}</button>`).join('')
      : '';
    return `<div class="msg-menu stack sm" role="group" aria-label="Opciones del mensaje">
      ${reactions ? `<div class="msg-actions">${reactions}</div>` : ''}
      <div class="msg-actions">
        ${canReply(message) ? `<button class="btn q" type="button" data-chat="reply" data-message="${id}">Responder</button>` : ''}
        ${message.canEdit && bridge.editMessage ? `<button class="btn q" type="button" data-chat="edit" data-message="${id}">Editar</button>` : ''}
        ${!message.deleted && bridge.setMessageFlag ? `<button class="btn q" type="button" data-chat="flag" data-flag="pinned" data-on="${!message.pinned}" data-message="${id}">${message.pinned ? 'Desfijar' : 'Fijar'}</button>
          <button class="btn q" type="button" data-chat="flag" data-flag="starred" data-on="${!message.starred}" data-message="${id}">${message.starred ? 'Quitar destacado' : 'Destacar'}</button>` : ''}
        ${canDeleteForBoth(message) ? `<button class="btn q" type="button" data-chat="delete-both" data-message="${id}">Borrar para los dos</button>` : ''}
        ${confirmHide === message.id
          ? `<button class="btn" type="button" data-chat="hide-confirm" data-message="${id}">Sí, borrar de este teléfono</button>`
          : `<button class="btn q" type="button" data-chat="hide" data-message="${id}">Borrar de este teléfono</button>`}
      </div>
      ${canDeleteForBoth(message) ? '<p class="mut sm">Borrar para los dos le pide al otro teléfono que lo borre. Solo se marca como hecho si responde que lo hizo.</p>' : ''}
      ${confirmHide === message.id && message.outgoing && !message.delivered ? '<p class="mut sm">Todavía no se entregó: si lo borras aquí, ya no se enviará.</p>' : ''}
    </div>`;
  }

  async function refreshGroups() {
    if (!bridge.listGroups) return;
    try {
      groups = (await bridge.listGroups()).groups || [];
      if (selectedGroup && !group()) { selectedGroup = ''; if (root) paint(); return; }
      paintContacts();
      const header = root?.querySelector('#group-title');
      if (header && group()) header.textContent = group().name + (group().muted ? ' · silenciado' : '');
    } catch (error) {
      setupError = error.message;
    }
  }

  function paintGroup() {
    const current = group();
    if (groupForm) {
      const editing = groupForm.mode === 'edit' && current;
      const noun = groupForm.channel ? 'canal' : 'grupo';
      const chosen = new Set(editing ? current.members.filter(member => !member.self).map(member => member.fingerprint) : []);
      const options = contacts.filter(row => !row.blocked || chosen.has(row.fingerprint));
      root.innerHTML = `
        <header class="hd"><h1>${editing ? `Editar ${noun}` : `Nuevo ${noun}`}</h1></header>
        <form class="pad stack" id="group-form">
          <label for="group-name">Nombre</label>
          <input id="group-name" maxlength="40" required value="${esc(editing ? current.name : '')}">
          <fieldset class="stack"><legend>${groupForm.channel ? 'Suscriptores' : 'Personas'}</legend>
            ${options.map(row => `<label><input type="checkbox" name="member" value="${esc(row.fingerprint)}" ${chosen.has(row.fingerprint) ? 'checked' : ''}> ${esc(row.alias)}</label>`).join('')}
          </fieldset>
          <p class="mut sm">${groupForm.channel
            ? 'Solo tú publicas. Cada suscriptor ve el canal y tus mensajes, pero no quién más está suscrito.'
            : 'Solo puedes agregar contactos verificados. Cada persona recibe los mensajes de quienes también tiene como contacto.'}</p>
          <p class="mut sm" id="group-error" role="alert">${esc(setupError)}</p>
          <div class="bt"><button class="btn p" type="submit">${editing ? 'Guardar' : `Crear ${noun}`}</button>
          <button class="btn q" type="button" data-chat="group-cancel">Cancelar</button></div>
        </form>`;
    } else if (current) {
      const note = unreachableNote(current);
      root.innerHTML = `
        <header class="hd"><h1 id="group-title">${esc(current.name)}${current.muted ? ' · silenciado' : ''}</h1>
          ${current.admin && current.active ? '<button class="btn q" data-chat="group-edit">Editar</button>' : ''}</header>
        <div class="pad stack">
          <button class="btn q" type="button" data-chat="back">Todos los chats</button>
          <p class="mut sm">${esc(memberLine(current))}</p>
          ${note ? `<p class="mut sm">${esc(note)}</p>` : ''}
          ${current.active ? '' : '<p class="mut sm">Ya no formas parte de este grupo. Puedes leer el historial o borrarlo de este teléfono.</p>'}
          ${current.active ? '' : '<button class="btn q" type="button" data-chat="group-forget">Borrar de este teléfono</button>'}
          ${bridge.setGroupMuted ? `<div class="msg-actions">${current.muted
            ? '<button class="btn q" type="button" data-chat="group-mute" data-muted="off">Quitar silencio</button>'
            : '<button class="btn q" type="button" data-chat="group-mute" data-muted="8h">Silenciar 8 horas</button><button class="btn q" type="button" data-chat="group-mute" data-muted="week">Silenciar una semana</button><button class="btn q" type="button" data-chat="group-mute" data-muted="always">Silenciar siempre</button>'}</div>` : ''}
          ${bridge.setServeCopies && current.active ? `<p class="mut sm">${esc(serveCopiesLine(current))}</p>
          ${current.channel ? '' : `<div class="msg-actions"><button class="btn q" type="button" data-chat="group-serve" data-serve="${current.serveCopies === false ? 'on' : 'off'}">${current.serveCopies === false ? 'Compartir mis copias' : 'Dejar de compartir mis copias'}</button></div>`}` : ''}
        </div>
        <p class="mut sm pad" id="group-error" role="alert"></p>
        <div class="msgs" id="group-log" role="log" aria-label="Historial del grupo"></div>
        ${current.active && current.canPost !== false ? `<form class="comp" id="group-message-form">${bridge.sendGroupFile ? `<button class="ico" type="button" data-chat="group-attach" aria-label="Adjuntar archivo al grupo">${ic('plus')}</button>` : ''}<textarea id="group-text" aria-label="${current.channel ? 'Publicación' : 'Mensaje al grupo'}" placeholder="${current.channel ? 'Publica en tu canal' : 'Escribe al grupo'}" required rows="1"></textarea>
        <button class="ico send" type="submit" aria-label="Enviar al grupo">${ic('send')}</button></form>` : ''}`;
      const text = root.querySelector('#group-text');
      if (text) text.value = drafts.get('group:' + selectedGroup) || '';
      refreshGroupMessages();
    } else {
      selectedGroup = '';
      return paint();
    }
    root.oninput = onInput;
    root.onclick = onClick;
    root.onsubmit = onSubmit;
    root.oncontextmenu = onContextMenu;
    root.onpointerdown = onPointerDown;
  }

  async function refreshGroupMessages() {
    const log = root?.querySelector('#group-log');
    if (!log || !selectedGroup) return;
    const request = ++groupEpoch;
    try {
      const {messages} = await bridge.listGroupMessages({group: selectedGroup});
      if (request !== groupEpoch || log !== root?.querySelector('#group-log')) return;
      log.innerHTML = messages.map(message => {
        const time = new Date(message.time).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'});
        const sender = message.outgoing ? '' : `<strong class="sm">${esc(message.senderAlias || memberName({}))}</strong><br>`;
        const file = message.file ? `<br><span class="sm">${esc(groupFileLine(message.file, message.outgoing))}</span>
          <span class="msg-actions">${groupFileActions(message.file).map(action => `<button class="btn q" type="button" data-chat="gfile-${action}" data-id="${esc(message.id)}" data-root="${esc(message.file.root)}">${esc(GROUP_FILE_LABELS[action])}</button>`).join('')}</span>` : '';
        return `<article class="m ${message.outgoing ? 'me' : ''}"><div class="bub">${sender}${esc(message.body)}${file}<time>${esc(time)}</time></div>
          ${message.outgoing ? `<span class="sm mut chat-receipt">${esc(groupReceipt(message))}</span>` : ''}</article>`;
      }).join('') || '<p class="mut">Todavía no hay mensajes en el grupo.</p>';
      log.scrollTop = log.scrollHeight;
    } catch (error) {
      if (request === groupEpoch) log.textContent = error.message;
    }
  }

  function showGroupError() {
    const line = root?.querySelector('#group-error');
    if (line) line.textContent = setupError;
  }

  function onInput(event) {
    const element = event.target;
    if (element.id === 'attach-compress') { compressPhotos = element.checked; return; }
    if (element.dataset?.audioSeek && bridge.seekAudio) {
      bridge.seekAudio({messageId: element.dataset.audioSeek, position: Number(element.value) || 0}).catch(() => {});
      return;
    }
    if (element.id === 'group-text') drafts.set('group:' + selectedGroup, element.value);
    if (!inChat()) return;
    if (element.id === 'chat-text' && editing?.peer === selected) editing.body = element.value;
    else if (element.id === 'chat-text') { drafts.set(selected, element.value); keepDraft(selected); }
    if (element.id === 'chat-text') {
      if (shouldSendTyping(typingSent, Date.now(), element.value)) sendTyping(true);
      else if (!element.value.trim()) sendTyping(false);
    }
    if (element.id === 'chat-role') {
      defaults.role = element.value;
      paintSession();
    }
    if (element.id === 'chat-host') defaults.host = element.value;
    if (element.id === 'chat-pin') defaults.pin = element.value;
  }

  async function onClick(event) {
    const button = event.target.closest('[data-chat]');
    if (!button) return;
    setupError = '';
    try {
      switch (button.dataset.chat) {
        case 'back':
          leaveChat();
          menuFor = confirmHide = '';
          await finishRecording(false);
          selected = '';
          selectedGroup = '';
          paint();
          break;
        case 'group':
          await finishRecording(false);
          selected = '';
          selectedGroup = button.dataset.group;
          paint();
          break;
        case 'group-mute':
          await bridge.setGroupMuted({group: selectedGroup, muted: button.dataset.muted});
          await refreshGroups();
          paint();
          break;
        case 'group-serve':
          await bridge.setServeCopies({group: selectedGroup, serve: button.dataset.serve === 'on'});
          await refreshGroups();
          paint();
          break;
        case 'group-attach': {
          const address = selectedGroup;
          const result = await bridge.sendGroupFile({group: address});
          if (result?.sent && result.unreachable?.length && address === selectedGroup) {
            setupError = result.unreachable.length === 1
              ? '1 persona del grupo no está en tus contactos: no recibirá el archivo desde tu teléfono.'
              : `${result.unreachable.length} personas del grupo no están en tus contactos: no recibirán el archivo desde tu teléfono.`;
            showGroupError();
          }
          refreshGroupMessages();
          break;
        }
        case 'gfile-open':
          await bridge.openGroupFile({group: selectedGroup, messageId: button.dataset.id});
          break;
        case 'gfile-pause':
        case 'gfile-resume':
        case 'gfile-download':
          await bridge.pauseGroupFile({root: button.dataset.root, paused: button.dataset.chat === 'gfile-pause'});
          refreshGroupMessages();
          break;
        case 'gfile-release':
          await bridge.releaseGroupFile({root: button.dataset.root});
          refreshGroupMessages();
          break;
        case 'group-new':
        case 'channel-new':
          groupForm = {mode: 'create', channel: button.dataset.chat === 'channel-new'};
          paint();
          break;
        case 'group-edit':
          groupForm = {mode: 'edit', channel: Boolean(group()?.channel)};
          paint();
          break;
        case 'group-cancel':
          groupForm = null;
          paint();
          break;
        case 'group-forget':
          await bridge.forgetGroup({group: selectedGroup});
          selectedGroup = '';
          await refreshGroups();
          paint();
          break;
        case 'share-cancel':
          share = null;
          await bridge.clearShare?.();
          paint();
          break;
        case 'contact':
          if (button.dataset.peer !== selected) leaveChat();
          menuFor = confirmHide = '';
          if (recording && recording.peer !== button.dataset.peer) await finishRecording(false);
          if (share && !share.tooLarge) {
            await bridge.sendShared({fingerprint: button.dataset.peer});
            share = null;
          }
          selected = button.dataset.peer;
          defaults.pin = selected;
          paint();
          break;
        case 'attach':
          attachMenu = !attachMenu;
          paint();
          break;
        case 'schedule':
          attachMenu = false;
          scheduling = {peer: selected, value: localInput(Date.now() + 3600000)};
          paint();
          break;
        case 'schedule-cancel':
          scheduling = null;
          paint();
          break;
        case 'unschedule':
          try {
            const result = await bridge.cancelScheduled({fingerprint: selected, id: button.dataset.message});
            if (!result?.cancelled) setupError = 'Ese mensaje ya salió o está saliendo: no se pudo cancelar.';
          } catch (error) {
            setupError = error?.message || 'No se pudo cancelar el envío.';
          }
          await refreshMessages();
          paintSession();
          break;
        case 'attach-file':
        case 'attach-album':
        case 'attach-once': {
          button.disabled = true;
          attachMenu = false;
          try {
            const kind = button.dataset.chat;
            const result = await bridge.sendFile({fingerprint: selected, multiple: kind === 'attach-album',
              once: kind === 'attach-once', compress: kind === 'attach-album' && compressPhotos});
            if (result?.failed) setupError = `${result.failed} de ${result.failed + result.count} no se pudieron adjuntar.`;
            paint();
            if (result?.sent) await refreshMessages();
          } catch (error) {
            setupError = error?.code === 'FILE_TOO_LARGE' ? 'El archivo supera 25 MB.' : (error?.message || 'No se pudo adjuntar el archivo.');
            paintSession();
          } finally {
            button.disabled = false;
          }
          break;
        }
        case 'notices-on': {
          const result = await bridge.enableNotifications();
          notices = result?.state || '';
          paint();
          break;
        }
        case 'notices-later':
          notices = 'later';
          paint();
          break;
        case 'show-archived':
          showArchived = !showArchived;
          paintContacts();
          break;
        case 'archive':
          await bridge.setChatPreference({fingerprint: selected, archived: button.dataset.on === 'true'});
          await refreshContacts();
          paint();
          break;
        case 'timer':
          timer = Number((await bridge.setChatTimer({fingerprint: selected, seconds: Number(button.dataset.seconds)})).timer) || 0;
          paint();
          break;
        case 'mute':
          await bridge.setChatPreference({fingerprint: selected, muted: button.dataset.muted});
          await refreshContacts();
          paint();
          break;
        case 'flag':
          await bridge.setMessageFlag({fingerprint: selected, messageId: button.dataset.message, flag: button.dataset.flag, on: button.dataset.on === 'true'});
          menuFor = '';
          refreshMessages();
          break;
        case 'starred':
        case 'starred-here': {
          const here = button.dataset.chat === 'starred-here';
          const {results} = await bridge.searchMessages({only: 'starred', fingerprint: here ? selected : undefined});
          found = {label: here ? 'Destacados de este chat' : 'Mensajes destacados', results};
          if (here) { await finishRecording(false); selected = ''; paint(); } else paintFound();
          break;
        }
        case 'search-clear':
          found = null;
          paintFound();
          break;
        case 'msg-menu':
          menuFor = menuFor === button.dataset.message ? '' : button.dataset.message;
          confirmHide = '';
          refreshMessages();
          break;
        case 'react':
          await bridge.reactToMessage({fingerprint: selected, messageId: button.dataset.message, emoji: button.dataset.emoji});
          menuFor = '';
          refreshMessages();
          break;
        case 'reply': {
          const target = shown.find(entry => entry.id === button.dataset.message);
          replying = {peer: selected, id: button.dataset.message, quote: quoteLine(shown, button.dataset.message),
            thumb: target && canPreview(target) && !isOnceImage(target) ? previews.get(target.id) || '' : ''};
          editing = null;
          menuFor = '';
          if (target) paint();
          root?.querySelector('#chat-text')?.focus();
          break;
        }
        case 'reply-cancel':
          replying = null;
          paint();
          break;
        case 'edit': {
          const target = shown.find(entry => entry.id === button.dataset.message);
          if (!target) break;
          editing = {peer: selected, id: target.id, body: target.body};
          replying = null;
          menuFor = '';
          paint();
          root?.querySelector('#chat-text')?.focus();
          break;
        }
        case 'edit-cancel':
          editing = null;
          paint();
          break;
        case 'delete-both':
          await bridge.deleteMessage({fingerprint: selected, messageId: button.dataset.message, forEveryone: true});
          menuFor = '';
          refreshMessages();
          break;
        case 'hide':
          confirmHide = button.dataset.message;
          refreshMessages();
          break;
        case 'hide-confirm':
          await bridge.deleteMessage({fingerprint: selected, messageId: button.dataset.message, forEveryone: false});
          menuFor = confirmHide = '';
          if (replying?.id === button.dataset.message) replying = null;
          refreshMessages();
          break;
        case 'voice-start': {
          if (hold?.handled) { hold = null; break; }
          button.disabled = true;
          try {
            const result = await bridge.startVoice({fingerprint: selected});
            if (result?.recording) startRecording(selected, result.maxMs);
          } catch (error) {
            setupError = error?.code === 'PERMISSION_DENIED'
              ? 'Sin permiso del micrófono no se pueden grabar notas de voz. Podés darlo en Ajustes de Android.'
              : (error?.message || 'No se pudo empezar a grabar.');
            paintSession();
          } finally {
            button.disabled = false;
          }
          break;
        }
        case 'voice-send':
        case 'voice-discard':
          await finishRecording(button.dataset.chat === 'voice-send');
          break;
        case 'pause-file':
          await bridge.pauseFile({fingerprint: selected, messageId: button.dataset.message, paused: button.dataset.paused !== 'true'});
          refreshMessages();
          break;
        case 'cancel-file':
          await bridge.cancelFile({fingerprint: selected, messageId: button.dataset.message});
          refreshMessages();
          break;
        case 'open-file':
          await bridge.openFile({fingerprint: selected, messageId: button.dataset.message});
          break;
        case 'view-image':
          openViewer(button.dataset.message);
          break;
        case 'gallery':
          openGallery();
          break;
        case 'audio-play':
        case 'audio-speed':
        case 'audio-wave':
          await audioAction(button.dataset.chat, button, event);
          break;
        case 'voice-once':
          if (recording) { recording.once = !recording.once; paint(); }
          break;
        case 'copy-clipboard': {
          const info = parseEverywhere(shown.find(item => item.id === button.dataset.message)?.body);
          if (info?.kind === 'clipboard') {
            await everywhereBridge.copy({text: info.text});
            button.textContent = 'Copiado';
          }
          break;
        }
        case 'safe-map': {
          const safe = shown.find(item => item.id === button.dataset.message)?.safe;
          if (!hasLocation(safe)) break;
          const locate = globalThis.Capacitor?.Plugins?.WeshSafe?.locate;
          openOfflineMap({title: safeHeadline(safe, false) || 'Ubicación', target: safe,
            locate: locate ? () => globalThis.Capacitor.Plugins.WeshSafe.locate() : null});
          break;
        }
        case 'safe-ok':
          button.disabled = true;
          try {
            await bridge.sendMessage({fingerprint: selected, body: SAFE_OK_TEXT});
            refreshMessages();
          } finally {
            button.disabled = false;
          }
          break;
        case 'import-zone':
          button.disabled = true;
          try {
            const result = await bridge.importZone({fingerprint: selected, messageId: button.dataset.message});
            setupError = result.inserted ? 'Copia guardada en Zonas.' : 'Esta copia ya está en Zonas.';
          } finally {
            button.disabled = false;
          }
          break;
        case 'report-open': {
          let signedIn = false;
          try { signedIn = Boolean((await account.status())?.signedIn); } catch {}
          reporting = {signedIn, notice: ''};
          paint();
          break;
        }
        case 'report-close':
          reporting = null;
          paint();
          break;
        case 'call-start':
          try { call = await bridge.startCall({fingerprint: selected}); }
          catch (problem) { call = {phase: 'idle', reason: problem?.message || 'No se pudo llamar.'}; }
          callSeen = Date.now();
          paintCall();
          break;
        case 'call-accept':
          try { call = await bridge.acceptCall(); }
          catch (problem) { call = {phase: 'idle', reason: problem?.message || 'No se pudo contestar.'}; }
          callSeen = Date.now();
          paintCall();
          break;
        case 'call-end':
          call = await bridge.endCall();
          callSeen = Date.now();
          paintCall();
          break;
        case 'call-camera':
        case 'call-flip': {
          const on = button.dataset.chat === 'call-flip' ? true : button.dataset.on === 'true';
          const front = button.dataset.chat === 'call-flip' ? !(call?.video?.front ?? true) : call?.video?.front ?? true;
          cameraNote = '';
          try { call = await bridge.setCallVideo({on, front}); }
          catch (problem) { cameraNote = problem?.message || 'No se pudo usar la cámara.'; }
          callSeen = Date.now();
          paintCall();
          break;
        }
        case 'call-mute':
          call = await bridge.muteCall({muted: button.dataset.muted === 'true'});
          callSeen = Date.now();
          paintCall();
          break;
        case 'call-dismiss':
          call = {phase: 'idle'};
          paintCall();
          break;
        case 'block':
          await bridge.setBlocked({fingerprint: selected, blocked: !contact().blocked});
          await refreshContacts();
          if (inChat()) paint();
          break;
        case 'mesh-status':
        case 'mesh-toggle': {
          const status = await bridge.getMesh();
          meshEnabled = status.enabled;
          if (button.dataset.chat === 'mesh-toggle') {
            if (!meshEnabled && !confirm('¿Aceptás almacenar y retransmitir sobres cifrados de otros usuarios? Se conservan hasta 7 días.')) break;
            await bridge.setMesh({enabled: !meshEnabled});
            radioIndex = 0;
          }
          const current = await bridge.getMesh();
          meshEnabled = current.enabled;
          root.querySelector('#mesh-status').textContent = `HyperMesh ${meshEnabled ? 'activado' : 'desactivado'} · ${current.queued} sobres almacenados · ${current.bytes} bytes`;
          break;
        }
        case 'radio-export': {
          try {
            const result = await bridge.exportRadio({index: radioIndex});
            root.querySelector('#radio-status').textContent = `Sobre ${radioIndex + 1} de ${result.count} copiado. Aún no entregado.`;
            radioIndex = (radioIndex + 1) % result.count;
          } catch (error) { radioIndex = 0; throw error; }
          break;
        }
        case 'radio-import': {
          const field = root.querySelector('#radio-armor');
          await bridge.importRadio({armor: field.value});
          field.value = '';
          root.querySelector('#radio-status').textContent = 'Sobre aceptado localmente.';
          await refreshMessages();
          break;
        }
        case 'copy-diagnostics':
          await bridge.copyDiagnostics();
          setupError = 'Diagnóstico copiado.';
          break;
        case 'diagnostics': {
          const report = await bridge.getDiagnostics();
          const panel = root?.querySelector('#chat-diagnostics');
          if (panel) panel.textContent = [
            `Android API ${report.androidApi}`,
            `TLS 1.3: ${report.tls13Supported ? 'compatible' : 'no disponible'}`,
            `Wi-Fi: ${report.wifiEnabled ? 'encendido' : 'apagado'} · permiso ${report.wifiPermission ? 'concedido' : 'pendiente'}`,
            `Bluetooth LE: ${report.bleAvailable ? 'compatible' : 'no disponible'} · permiso ${report.blePermission ? 'concedido' : 'pendiente'}`,
            `Pendientes: ${report.pendingMessages}`,
            `Wi-Fi Direct: ${report.wifiDirectGroup ? 'grupo activo' : 'sin grupo'}`,
            `Sesión: ${statusLabels[report.session]}`,
            `Tramas enviadas: ${report.sentFrames}`,
            `Tramas recibidas: ${report.receivedFrames}`,
            `Reconexiones: ${report.reconnects}`
          ].join('\n');
          break;
        }
        case 'always-on': {
          loading = true;
          button.disabled = true;
          try {
            const result = await bridge.setAlwaysOn({fingerprint: selected, enabled: !alwaysOn.contacts.has(selected)});
            alwaysOn = {enabled: !!result.enabled, contacts: new Set(result.contacts || [])};
          } finally {
            loading = false;
          }
          paint();
          break;
        }
        case 'continuous':
          loading = true;
          paintSession();
          try {
            if (session.continuous) session = await bridge.stopSession();
            else await bridge.startContinuous({fingerprint: selected});
          } finally {
            loading = false;
          }
          break;
        case 'stop':
          session = await bridge.stopSession();
          break;
      }
    } catch (error) {
      setupError = error.message;
    }
    paintSession();
    showGroupError();
  }

  async function onSubmit(event) {
    event.preventDefault();
    const form = event.target;
    if (loading) return;
    setupError = '';
    loading = true;
    const submit = form.querySelector('button[type=submit]');
    submit.disabled = true;
    paintSession();
    try {
      if (form.id === 'session-form') {
        const pin = form.querySelector('#chat-pin').value.trim().toLowerCase();
        if (!fingerprint.test(pin)) throw new Error('La huella debe contener 64 caracteres hexadecimales.');
        const role = form.querySelector('#chat-role').value;
        const host = role === 'join' ? form.querySelector('#chat-host').value.trim() : '';
        session = await bridge.startSession({fingerprint: pin, role, host});
      }
      if (form.id === 'group-form') {
        const members = [...form.querySelectorAll('input[name=member]:checked')].map(input => input.value);
        const value = validateGroup(form.querySelector('#group-name').value, members, groupForm?.channel);
        const saved = groupForm?.mode === 'edit'
          ? await bridge.changeGroup({group: selectedGroup, name: value.name, members: value.members})
          : await bridge.createGroup(value);
        groupForm = null;
        selectedGroup = saved.id;
        await refreshGroups();
        paint();
      }
      if (form.id === 'group-message-form') {
        const input = form.querySelector('#group-text');
        const address = selectedGroup;
        const body = input.value;
        await bridge.sendGroupMessage({group: address, body});
        if (drafts.get('group:' + address) === body) {
          drafts.delete('group:' + address);
          if (input.value === body) input.value = '';
        }
        refreshGroupMessages();
      }
      if (form.id === 'chat-report-form') {
        const error = form.querySelector('#report-error');
        let details;
        try { details = reportDetails(selected, form.querySelector('#report-text').value); }
        catch (problem) { error.textContent = problem.message; return; }
        const block = form.querySelector('#report-block')?.checked;
        const peer = selected;
        try { await account.report({category: form.querySelector('#report-category').value, details}); }
        catch (problem) { error.textContent = problem?.message || 'No se pudo enviar el reporte. Revisa la conexión a internet.'; return; }
        if (block) await bridge.setBlocked({fingerprint: peer, blocked: true});
        reporting = {signedIn: true, notice: block ? 'Reporte enviado y contacto bloqueado en este teléfono.' : 'Reporte enviado.'};
        await refreshContacts();
        paint();
        return;
      }
      if (form.id === 'chat-search-form') {
        const query = form.querySelector('#chat-search').value.trim();
        const {results} = await bridge.searchMessages({query});
        found = {label: `Resultados para «${query}»`, results};
        paintFound();
        return;
      }
      if (form.id === 'link-form') {
        const url = normalizeUrl(form.querySelector('#link-url').value);
        if (!isHttpsUrl(url)) throw new Error('Escribe una dirección https:// de uno de los sitios que ofrece.');
        await linkBridge.request({fingerprint: selected, url});
        refreshMessages();
        return;
      }
      if (form.id === 'message-form') {
        sendTyping(false);
        const input = form.querySelector('#chat-text');
        const address = selected;
        const body = input.value;
        if (editing?.peer === address) {
          await bridge.editMessage({fingerprint: address, messageId: editing.id, body});
          editing = null;
          input.value = drafts.get(address) || '';
          paint();
          return;
        }
        const replyTo = replying?.peer === address ? replying.id : undefined;
        let sendAt;
        if (scheduling?.peer === address) {
          sendAt = scheduleTime(form.ownerDocument.querySelector('#schedule-at')?.value);
          if (!sendAt) throw new Error('Elige una hora entre 1 minuto y 30 días desde ahora.');
        }
        await bridge.sendMessage({fingerprint: address, body, replyTo, ...(sendAt ? {sendAt} : {})});
        if (sendAt) { scheduling = null; paint(); }
        if (replyTo && replying?.id === replyTo) { replying = null; paint(); }
        if (drafts.get(address) === body) {
          drafts.delete(address);
          keepDraft(address, true);
          if (input.value === body) input.value = '';
        }
        refreshMessages();
      }
    } catch (error) {
      setupError = error.message;
    } finally {
      loading = false;
      submit.disabled = false;
      paintSession();
      showGroupError();
    }
  }

  // Holding the microphone: recording starts at once; letting go after a moment sends the note,
  // sliding more than 80 px away throws it out, and a quick tap leaves the bar open to finish by hand.
  async function onPointerDown(event) {
    const button = event.target.closest('[data-chat="voice-start"]');
    if (!button || !bridge.startVoice || recording) return;
    const peer = selected;
    hold = {startedAt: Date.now(), x: event.clientX, y: event.clientY, released: false, away: false, handled: true};
    const current = hold;
    const move = moveEvent => {
      current.away = Math.hypot(moveEvent.clientX - current.x, moveEvent.clientY - current.y) > 80;
    };
    const up = () => {
      document.removeEventListener('pointermove', move);
      document.removeEventListener('pointerup', up);
      document.removeEventListener('pointercancel', up);
      current.released = true;
      // The click that follows this release belongs to the hold; a later keyboard press does not.
      setTimeout(() => { if (hold === current) hold = null; }, 400);
      if (!recording || recording.peer !== peer) return;
      if (current.away) finishRecording(false);
      else if (Date.now() - current.startedAt >= 600) finishRecording(true);
    };
    document.addEventListener('pointermove', move);
    document.addEventListener('pointerup', up);
    document.addEventListener('pointercancel', up);
    try {
      const result = await bridge.startVoice({fingerprint: peer});
      if (!result?.recording) return;
      startRecording(peer, result.maxMs);
      // Let go before the microphone opened: keep the bar, so the note isn't cut to nothing.
      if (current.released && current.away) finishRecording(false);
    } catch (error) {
      setupError = error?.code === 'PERMISSION_DENIED'
        ? 'Sin permiso del micrófono no se pueden grabar notas de voz. Podés darlo en Ajustes de Android.'
        : (error?.message || 'No se pudo empezar a grabar.');
      paintSession();
    }
  }

  // Voice notes: the bar shows while the microphone records, with the time running. Android throws the
  // recording away when the app leaves the screen, so a hidden page drops the bar without sending.
  function startRecording(peer, maxMs = 300000) {
    recording = {peer, startedAt: Date.now(), maxMs, timer: setInterval(tickRecording, 500)};
    paint();
  }

  function tickRecording() {
    if (!recording) return;
    const elapsed = Date.now() - recording.startedAt;
    const label = root?.querySelector('#voice-time');
    if (label) label.textContent = formatDuration(elapsed, recording.maxMs);
    if (elapsed >= recording.maxMs) finishRecording(true);
  }

  async function finishRecording(send) {
    if (!recording) return;
    const {peer, timer, once} = recording;
    clearInterval(timer);
    recording = null;
    try {
      const result = await bridge.stopVoice({send, once: Boolean(once)});
      if (send && !result?.sent) setupError = 'La nota de voz fue muy corta y no se envió.';
    } catch (error) {
      setupError = error?.message || 'No se pudo enviar la nota de voz.';
    }
    if (!root) return;
    if (peer === selected) paint();
    if (send) refreshMessages();
  }

  function dropRecording() {
    if (!recording || document.visibilityState !== 'hidden') return;
    clearInterval(recording.timer);
    recording = null;
    if (root) paint();
  }
  if (typeof document !== 'undefined') document.addEventListener('visibilitychange', dropRecording);

  /** Opens a conversation, for example right after the radar connected to that person. */
  function selectGroup(id) {
    if (!/^[0-9a-f-]{36}$/.test(id || '')) return;
    if (recording) finishRecording(false);
    leaveChat();
    selected = '';
    selectedGroup = id;
    refreshGroups().then(() => { if (root) paint(); });
  }

  function select(peer) {
    if (!fingerprint.test(peer || '')) return;
    if (recording && recording.peer !== peer) finishRecording(false);
    if (peer !== selected) leaveChat();
    selected = peer;
    defaults.pin = peer;
    refreshContacts();
    if (root) paint();
  }

  return {mount, listen, select, selectGroup, unmount() {
    finishRecording(false);
    stopAudio();
    sendTyping(false);
    clearTimeout(typingClock);
    clearTimeout(callClock);
    if (root) root.oninput = root.onclick = root.onsubmit = root.oncontextmenu = root.onpointerdown = null;
    root = null;
    epoch++;
  }};
}
