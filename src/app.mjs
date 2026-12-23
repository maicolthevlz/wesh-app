import {openWebProfile} from './core/web-profile.mjs';
import {createZonesView} from './core/zones-view.mjs';
import {createGuestView} from './core/guest-view.mjs';
import {createPocketView} from './core/pocket-view.mjs';
import {createSafeView} from './core/safe-view.mjs';
import {createChatView} from './core/chat-view.mjs';
import {createAccountView} from './core/account-view.mjs';
import {createLinkView} from './core/link-view.mjs';
import {createPowerView} from './core/power-view.mjs';
import {createBackupView} from './core/backup-view.mjs';
import {createEverywhereView} from './core/everywhere-view.mjs';
import {normalizeAlias} from './core/profile.mjs';
import {pairingPrompt, peopleRows, radarSummary, transportLines} from './core/nexus-model.mjs';
import {RADAR_NOTE, nodeDetail, radarNodes} from './core/radar-model.mjs';
import {ONBOARDING_KEY, VISIBILITY_KEY, needsOnboarding, readVisibility} from './core/onboarding-model.mjs';
import {createOnboardingView} from './core/onboarding-view.mjs';
import {QA_BUILD} from './release-policy.mjs';
import {scanCode, showCode} from './core/qr-view.mjs';

const platform = globalThis.Capacitor;
const native = platform?.getPlatform?.() === 'android';
const plugins = native ? (platform.Plugins ?? {}) : {};
const radios = native ? [
  {id: 'wifi', name: 'Wi-Fi Direct', plugin: plugins.WeshDiscovery},
  {id: 'ble', name: 'Bluetooth LE', plugin: plugins.WeshBluetooth}
].filter(radio => radio.plugin) : [];
const profilePlugin = native ? plugins.WeshProfile : null;

const chatBridge = native ? plugins.WeshChat : null;
const wifiBridge = native ? plugins.WeshDiscovery : null;
const bleBridge = native ? plugins.WeshBluetooth : null;
const accountBridge = native ? plugins.WeshAccount : null;
const adsBridge = native ? plugins.WeshAds : null;
const nexusBridge = native ? plugins.WeshNexus : null;
const accountView = createAccountView(accountBridge, adsBridge, chatBridge);
const linkView = plugins.WeshLink ? createLinkView(plugins.WeshLink) : null;
const powerView = plugins.WeshPower ? createPowerView(plugins.WeshPower) : null;
const backupView = plugins.WeshBackup ? createBackupView(plugins.WeshBackup) : null;
const everywhereView = plugins.WeshEverywhere ? createEverywhereView(plugins.WeshEverywhere) : null;
const zonesBridge = native ? plugins.WeshZones : null;
const zonesView = zonesBridge ? createZonesView(zonesBridge, chatBridge, {
  openChat: value => openChatTab(value),
  guest: plugins.WeshGuest ? createGuestView(plugins.WeshGuest) : null,
  pocket: plugins.WeshPocket ? createPocketView(plugins.WeshPocket, chatBridge) : null,
  safe: plugins.WeshSafe ? createSafeView(plugins.WeshSafe, chatBridge, {openChat: value => openChatTab(value)}) : null
}) : null;
const chatView = chatBridge ? createChatView(chatBridge, wifiBridge, value => { state.continuous = value; sessionChanged(value); renderStatus(); }, bleBridge, accountBridge, plugins.WeshLink, plugins.WeshEverywhere) : null;

const state = {
  tab: 'radar', link: {}, bleLink: {}, continuous: null, radio: radios[0]?.id, profile: null, saveInProgress: false, peers: [],
  scan: 'idle', bleState: null, measurement: '', busy: false, error: '', profileError: '',
  // Nexus 2.0 radar: people, the automatic Bluetooth search and the pending introduction.
  people: [], nexus: false, bluetooth: 'ok', bleAuto: 'idle', connecting: '', session: null, pairingAnswered: false,
  // WESH Optical: the contact code scanned last, expected at the next pairing for ten minutes.
  expected: null, notice: '',
  // Radar 2.0: the person picked on the radar, and who has already been seen (for the arrival pulse).
  radarPick: '',
  // Onboarding: the radar waits until the first-run flow is answered. Visibility is the person's choice.
  onboarding: true, nexusUnsupported: false, visibility: readVisibility(stored(VISIBILITY_KEY))
};
function stored(key) { try { return localStorage.getItem(key); } catch { return null; } }
const radarSeen = new Set();
const profileStore = native
  ? (profilePlugin ? Promise.resolve(profilePlugin) : Promise.reject(new Error('El puente de perfil Android no está disponible.')))
  : openWebProfile();

const selectedRadio = () => radios.find(radio => radio.id === state.radio);
const logo = LOGO.replace('aria-label="MESH"', 'aria-label="WESH"');
const tabs = [['radar', 'radar', 'Radar'], ['tu', 'tu', 'Tú']];
if (chatView) tabs.splice(1, 0, ['chat', 'chat', 'Chats']);
if (zonesView) tabs.splice(tabs.length - 1, 0, ['zones', 'grid', 'Zonas']);

function legacyRows(radio) {
  return state.peers.map(({id, name, coded, connectable}, index) => {
    const candidate = esc(name || `Dispositivo ${index + 1}`);
    const contents = `<span class="glyph">${gl(name || '?')}</span><span class="tx"><b>${candidate}</b><span class="sub">${radio.name} · identidad sin verificar</span>${coded ? '<span class="sub">Anuncio de largo alcance detectado</span>' : ''}</span>`;
    return radio.id === 'wifi' && wifiBridge?.connectPeer && !state.link.connected
      ? `<button class="row" data-wifi-peer="${esc(id)}" ${state.busy ? 'disabled' : ''}>${contents}${ic('go')}</button>`
      : `<div class="row">${contents}${radio.id === 'ble' && connectable && radio.plugin.measurePeer
        ? `<div class="bt">${bleBridge?.connectPeer && !state.bleLink.connected ? `<button class="btn p" data-ble-connect="${esc(id)}" ${state.busy ? 'disabled' : ''}>Conectar</button><button class="btn q" data-ble-connect="${esc(id)}" data-force-gatt="true" ${state.busy ? 'disabled' : ''}>GATT</button>` : ''}
          <button class="btn q" type="button" data-ble-probe="${esc(id)}" ${state.busy ? 'disabled' : ''}>Medir enlace</button></div>` : ''}</div>`;
  }).join('');
}

function peopleList() {
  const rows = peopleRows(state.people);
  if (!rows.length) return '<p class="pad mut">Todavía no hay nadie cerca. Pide a la otra persona que abra Radar en WESH.</p>';
  return rows.map(row => {
    const contents = `<span class="glyph">${gl(row.name)}</span><span class="tx"><b>${esc(row.name)}</b><span class="sub">${esc(row.subtitle)}</span></span>`;
    const waiting = state.connecting === row.key;
    return row.canConnect
      ? `<button class="row" data-person="${esc(row.key)}" ${state.connecting ? 'disabled' : ''} aria-label="${esc(`${row.action}: ${row.name}`)}">${contents}<span class="sm mut">${waiting ? 'Conectando…' : esc(row.action)}</span></button>`
      : `<div class="row">${contents}</div>`;
  }).join('');
}

/** How Always On reaches contacts with WESH closed, in plain words. */
function alwaysOnRadios(bluetooth) {
  return {
    ready: 'Con la app cerrada te encuentran por Wi-Fi y Bluetooth.',
    permission: 'Con la app cerrada solo te encuentran por Wi-Fi. Abre Radar y permite Bluetooth para sumar Bluetooth.',
    android: 'En esta versión de Android, con la app cerrada solo te encuentran por Wi-Fi.'
  }[bluetooth] || '';
}

async function renderAlwaysOn() {
  const box = $('#always-on-summary');
  if (!box || !chatBridge?.getAlwaysOn) return;
  let value;
  try { value = await chatBridge.getAlwaysOn(); } catch { return; }
  if (!value.supported) return;
  const count = (value.contacts || []).length;
  box.hidden = false;
  box.innerHTML = `<h2>Siempre conectado</h2>
    <p class="mut sm">${value.enabled
      ? `WESH mantiene ${count === 1 ? 'a 1 contacto' : `a ${count} contactos`} al alcance aunque cierres la app. Puedes dejar fuera a alguien desde su chat.`
      : 'Pausado. Tus contactos solo te encuentran con WESH abierta.'}</p>
    ${value.enabled && value.bluetooth ? `<p class="mut sm" id="always-on-radios">${alwaysOnRadios(value.bluetooth)}</p>` : ''}
    <button class="btn ${value.enabled ? 'q' : 'p'}" type="button" id="always-on-toggle" data-enabled="${value.enabled}">${value.enabled ? 'Pausar para todos' : 'Activar Siempre conectado'}</button>`;
}

/** The one-time Always On consent on the Radar, for anyone who skipped it in the onboarding. */
async function renderAlwaysOnConsent() {
  const box = $('#always-on-consent');
  if (!box || !chatBridge?.getAlwaysOn) return;
  let value;
  try { value = await chatBridge.getAlwaysOn(); } catch { return; }
  box.hidden = !value.supported || value.decided;
}

function renderStatus() {
  const radio = selectedRadio();
  const status = state.continuous?.continuous
    ? ({authenticated: 'Conectado', limited: 'Conexión limitada', retrying: 'Recuperando conexión',
      listening: 'Disponible para tus contactos', connecting: 'Conectando', pairing: 'Comparando código'}[state.continuous.status]
      || 'Buscando a tu contacto')
    : state.nexus || state.scan === 'active' ? 'Buscando personas cercanas' : 'Red local';
  $('#net').innerHTML = logo + `<span id="netst">${ic('noweb')}<span><b>${status}</b><small>${state.continuous?.continuous ? 'WESH activo' : native ? 'Android' : 'Modo web'}</small></span></span>`;
  renderPairing();
  if (state.tab !== 'radar') return;
  const count = nexusBridge ? peopleRows(state.people).length : state.peers.length;
  $('#peers').innerHTML = nexusBridge ? peopleList()
    : count && radio ? legacyRows(radio) : '<p class="pad mut">Aún no se han detectado dispositivos.</p>';
  if (nexusBridge) renderRadarNodes();
  else {
    const beaconCount = Math.min(count, 12);
    $('#beacons').innerHTML = Array.from({length: beaconCount}, (_, index) => {
      const angle = 2 * Math.PI * index / beaconCount - Math.PI / 2;
      const x = 50 + 25 * Math.cos(angle);
      const y = 50 + 25 * Math.sin(angle);
      return `<span class="radar-beacon" style="left:${x}%;top:${y}%"></span>`;
    }).join('');
  }
  $('#scan-summary').textContent = nexusBridge
    ? radarSummary({active: state.nexus, count, bluetooth: state.bluetooth})
    : radio ? (count ? `${count} ${count === 1 ? 'dispositivo detectado' : 'dispositivos detectados'}` : 'Dispositivos cercanos')
    : 'Descubrimiento disponible en Android';
  $('#scan-error').textContent = state.error || (expectedContact() ? state.notice : '') || (count ? RADAR_NOTE
    : nexusBridge && state.nexus ? 'Pide a la otra persona que abra WESH en su teléfono, cerca de ti o en tu misma red Wi-Fi.' : '');
  const permit = $('#nexus-permit');
  if (permit) permit.hidden = state.bluetooth !== 'denied';
  renderAdvanced(radio);
}

/**
 * Radar 2.0: each person is a button on the radar, placed by signal band and a stable angle. A new
 * arrival pulses once. Picking someone opens a small sheet with what WESH knows and one action.
 */
function renderRadarNodes() {
  const box = $('#beacons');
  if (!box) return;
  const nodes = radarNodes(state.people, {connecting: state.connecting, seen: radarSeen});
  if (state.radarPick && !nodes.some(node => node.key === state.radarPick)) state.radarPick = '';
  box.innerHTML = nodes.map(node => `<button type="button" class="rnode ${node.kind}${node.fresh ? ' fresh' : ''}${node.busy ? ' busy' : ''}${node.lan ? ' lan' : ''}"
      data-radar-node="${esc(node.key)}" aria-pressed="${state.radarPick === node.key}" style="--x:${node.x};--y:${node.y}"
      aria-label="${esc(`${node.name}. ${node.subtitle}`)}"><span class="g">${gl(node.name)}</span><span class="l">${esc(node.name)}</span></button>`).join('');
  nodes.forEach(node => radarSeen.add(node.key));
  const sheet = $('#radar-sheet');
  if (!sheet) return;
  const detail = nodeDetail(nodes.find(node => node.key === state.radarPick));
  sheet.hidden = !detail;
  sheet.innerHTML = detail ? `<div class="rline"><span class="glyph">${gl(detail.title)}</span><div class="tx"><b>${esc(detail.title)}</b>
      ${detail.lines.map(line => `<span class="sub mut sm">${esc(line)}</span>`).join('')}</div>
      <button class="ico" type="button" data-radar-close aria-label="Cerrar">${ic('x')}</button></div>
      ${detail.action ? `<button class="btn p full" type="button" data-person="${esc(detail.action.key)}" ${state.connecting ? 'disabled' : ''}>${esc(detail.action.label)}</button>` : ''}` : '';
}

/** Advanced diagnostics: the manual radios, kept for laboratory work and support. */
function renderAdvanced(radio) {
  const legacy = $('#legacy-peers');
  if (legacy) {
    legacy.innerHTML = state.peers.length && radio ? legacyRows(radio) : '<p class="mut sm">Sin dispositivos en la búsqueda manual.</p>';
    $('#legacy-summary').textContent = state.peers.length
      ? `${state.peers.length} ${state.peers.length === 1 ? 'dispositivo detectado' : 'dispositivos detectados'}` : 'Búsqueda manual por tecnología';
  }
  const link = $('#wifi-link');
  if (link) link.hidden = !state.link.connected;
  const bluetoothLink = $('#bluetooth-link');
  if (bluetoothLink) {
    bluetoothLink.hidden = !state.bleLink.connected || Boolean(nexusBridge && state.session?.status === 'authenticated');
    const label = bluetoothLink.querySelector('#ble-link-kind');
    if (label) label.textContent = state.bleLink.connected ? `Enlace: ${state.bleLink.kind || 'Bluetooth'} · verifica identidad en Chats` : '';
  }
  const rangeDetails = $('#range-details');
  if (rangeDetails) {
    rangeDetails.hidden = radio?.id !== 'ble';
    const info = state.bleState;
    $('#range-capabilities').textContent = info?.active
      ? [
        `PHY Coded compatible: ${info.codedSupported ? 'Sí' : 'No'}`,
        `PHY 2M compatible: ${info.twoMSupported ? 'Sí' : 'No'}`,
        `Anuncio convencional activo: ${info.legacyAdvertising ? 'Sí' : 'No'}`,
        `Anuncio extendido activo: ${info.extendedAdvertising ? 'Sí' : 'No'}`,
        `Escaneo extendido: ${info.extendedScan ? 'Sí' : 'No'}`,
        ...state.peers.filter(peer => Number.isFinite(peer.rssi)).map((peer, index) =>
          `Dispositivo ${index + 1}: ${peer.rssi} dBm${peer.coded ? ' · Coded observado' : ''}`)
      ].join('\n')
      : 'Iniciá una búsqueda Bluetooth para consultar las capacidades.';
    $('#range-measurement').textContent = state.measurement;
  }
  const scan = $('#scan');
  if (scan) {
    scan.disabled = state.busy;
    $('#radio').disabled = state.busy || state.scan === 'active';
    scan.textContent = state.busy ? 'Esperando a Android…'
      : state.scan === 'active' ? 'Detener búsqueda' : 'Buscar dispositivos';
  }
}

function expectedContact() {
  if (state.expected && state.expected.until < Date.now()) state.expected = null;
  return state.expected?.fingerprint || '';
}

/** Six-digit comparison, on top of any tab. Both phones show it; both people must confirm. */
function renderPairing() {
  let dialog = $('#pairing');
  const prompt = pairingPrompt(state.session, expectedContact());
  if (!prompt) {
    if (dialog) dialog.remove();
    state.pairingAnswered = false;
    return;
  }
  if (!dialog) {
    dialog = document.createElement('div');
    dialog.id = 'pairing';
    dialog.className = 'pairing';
    dialog.setAttribute('role', 'dialog');
    dialog.setAttribute('aria-modal', 'true');
    dialog.setAttribute('aria-labelledby', 'pairing-title');
    document.body.append(dialog);
  }
  const html = `<div class="pairing-card stack"><h2 id="pairing-title">${esc(prompt.title)}</h2>
    <p class="pairing-code" aria-label="Código ${esc(prompt.code.split('').join(' '))}">${esc(prompt.code)}</p>
    <p>${esc(prompt.question)}</p>${prompt.scan ? `<p class="${prompt.scan.ok ? 'sm' : 'cor'}" role="status">${esc(prompt.scan.text)}</p>` : ''}
    <p class="mut sm">${esc(prompt.hint)}</p>
    ${state.pairingAnswered ? '<p role="status">Esperando a la otra persona…</p>'
      : '<div class="bt"><button class="btn p" type="button" data-pair="yes">Coinciden</button><button class="btn q" type="button" data-pair="no">No coinciden</button></div>'}</div>`;
  if (dialog.dataset.html !== html) {
    dialog.innerHTML = html;
    dialog.dataset.html = html;
    dialog.querySelector(prompt.scan?.ok === false ? '[data-pair="no"]' : '[data-pair="yes"]')?.focus();
  }
}

function sessionChanged(value) {
  const previous = state.session;
  state.session = value;
  if (value.status === 'authenticated' && state.connecting && value.peer) {
    state.connecting = '';
    state.error = '';
    if (state.tab !== 'chat' && chatView) {
      viewEvents.abort();
      viewEvents = new AbortController();
      state.tab = 'chat';
      chatView.select(value.peer);
      render();
    }
  }
  if (previous?.status === 'pairing' && value.status !== 'pairing') {
    state.expected = null;
    state.notice = '';
  }
  if (value.status === 'idle' && previous?.status === 'pairing') {
    state.connecting = '';
    state.error = value.detail || 'No se agregó el contacto.';
  }
}

async function startNexus() {
  if (!nexusBridge || state.nexus || state.onboarding) return;
  state.nexus = true;
  try {
    applyPeople(await nexusBridge.start({open: state.visibility === 'nearby'}));
  } catch (error) {
    state.nexus = false;
    state.error = error.message || 'No se pudo iniciar el radar.';
    // Android 9 and older have no automatic radar: the manual search is their way in.
    if (error?.code === 'UNSUPPORTED') {
      state.nexusUnsupported = true;
      const advanced = $('#advanced');
      if (advanced) { advanced.hidden = false; advanced.open = true; advanced.querySelector('summary').textContent = 'Búsqueda manual'; }
    }
  }
  renderStatus();
  startBluetooth();
}

function stopNexus() {
  if (!nexusBridge || !state.nexus) return;
  state.nexus = false;
  state.people = [];
  Promise.resolve(nexusBridge.stop()).catch(() => {});
  if (state.bleAuto === 'running') Promise.resolve(bleBridge?.stopDiscovery()).catch(() => {});
  state.bleAuto = 'idle';
}

/** Bluetooth searches in 45-second windows; the radar starts the next window by itself. */
async function startBluetooth() {
  if (!bleBridge || !state.nexus || state.tab !== 'radar' || state.bleAuto !== 'idle' || state.bleLink.connected) return;
  state.bleAuto = 'running';
  try {
    await bleBridge.startDiscovery();
    state.bluetooth = 'ok';
  } catch (error) {
    state.bleAuto = 'idle';
    if (error?.code === 'PERMISSION_DENIED') state.bluetooth = 'denied';
    else if (error?.code === 'BLUETOOTH_UNAVAILABLE' || error?.code === 'UNSUPPORTED') state.bluetooth = 'off';
    else if (error?.code === 'BUSY') state.bleAuto = 'busy';
  }
  renderStatus();
}

function applyPeople(snapshot) {
  state.people = Array.isArray(snapshot?.people) ? snapshot.people : [];
}

let stopRadar=()=>{};
function render() {
  stopRadar(); stopRadar=()=>{};
  accountView.unmount();
  linkView?.unmount();
  powerView?.unmount();
  backupView?.unmount();
  everywhereView?.unmount();
  if (adsBridge?.setContext) { Promise.resolve(adsBridge.hide()).catch(()=>{}); Promise.resolve(adsBridge.setContext({screen:state.tab==='chat'?'chat_active':state.tab==='tu'?'profile':state.tab})).catch(()=>{}); }
  chatView?.unmount();
  zonesView?.unmount();
  $('#rail').innerHTML = `<div class="brand">${logo}</div>` + tabs.map(([tab, icon, title]) =>
    `<button class="tab" data-tab="${tab}" ${state.tab === tab ? 'aria-current="page"' : ''}>${ic(icon)}${title}</button>`).join('');
  $('#panes').dataset.mode = state.tab === 'radar' ? 'split' : 'full';
  $('#panes').dataset.focus = 'detail';
  if (state.tab === 'radar') {
    $('#list').innerHTML = `<div class="hd"><h1>${nexusBridge ? 'Personas cerca' : 'Dispositivos'}</h1></div>
      ${chatBridge?.getAlwaysOn ? `<section class="pad stack consent-card" id="always-on-consent" aria-labelledby="always-on-title" hidden>
        <h2 id="always-on-title">¿Mantener a tus contactos al alcance?</h2>
        <p class="mut sm">WESH puede seguir buscando a tus contactos con la app cerrada y entregar los mensajes pendientes cuando estén cerca. Usa algo de batería y lo puedes pausar cuando quieras desde Tú o la notificación.</p>
        <div class="row"><button class="btn p" type="button" data-always-on="yes">Activar</button><button class="btn q" type="button" data-always-on="no">Ahora no</button></div>
      </section>` : ''}<div id="peers" aria-live="polite"></div>`;
    renderAlwaysOnConsent();
    const manual = `${radios.length ? `<div class="bt"><label for="radio">Tecnología</label><select id="radio">${radios.map(({id, name}) =>
        `<option value="${id}" ${state.radio === id ? 'selected' : ''}>${name}</option>`).join('')}</select></div>` : ''}
      ${radios.length ? '<div class="rline"><div class="tx"><b id="legacy-summary"></b></div><button class="btn q" id="scan" type="button">Buscar dispositivos</button></div><div id="legacy-peers"></div>' : ''}
      ${chatView ? `<div id="wifi-link" class="bt" hidden><button data-tab="chat" class="btn p">Abrir sesión segura</button>
      <button id="disconnect-wifi" class="btn q">Cerrar grupo Wi-Fi Direct</button></div>` : ''}
      ${bleBridge?.connectPeer ? '<div id="bluetooth-link" class="bt" hidden><span id="ble-link-kind" class="mut sm"></span><button data-tab="chat" class="btn p">Abrir chat seguro</button><button class="btn q" id="disconnect-ble">Desconectar Bluetooth</button></div>' : ''}
      <details id="range-details" hidden><summary>Diagnóstico de alcance</summary>
        <pre id="range-capabilities"></pre><p id="range-measurement" role="status"></p>
        <p class="mut sm">Las mediciones corresponden al enlace Bluetooth. No indican distancia ni entrega de mensajes.</p>
      </details>`;
    $('#detail').innerHTML = `<div class="radar" id="radar" data-radio-visual="1"><canvas aria-hidden="true"></canvas><div class="radar-beacons" id="beacons" ${nexusBridge ? 'role="group" aria-label="Personas en el radar"' : 'aria-hidden="true"'}></div>
      <div class="node me" style="left:50%;top:calc(50% - 8px)"><span class="g" style="padding:6px;border-radius:50%">${gl(state.profile?.alias || '?')}</span><span>Tú</span></div></div>
      <div class="rfoot">
      <section id="radar-sheet" class="radar-sheet" aria-live="polite" hidden></section>
      <div class="rline"><div class="tx"><b id="scan-summary"></b><span class="mut" id="scan-error" role="status"></span></div>
      ${nexusBridge && bleBridge ? '<button class="btn p" id="nexus-permit" type="button" hidden>Permitir Bluetooth</button>' : ''}</div>
      ${nexusBridge ? `<div class="bt qr-actions"><button class="btn q" type="button" id="qr-mine">${ic('grid')} Mi código QR</button>
        <button class="btn q" type="button" id="qr-scan">${ic('foto')} Escanear código</button></div>` : ''}
      <div class="only-n" id="mobile-peers"></div>
      ${nexusBridge ? `<details id="advanced" ${QA_BUILD || state.nexusUnsupported ? '' : 'hidden'}><summary>${state.nexusUnsupported ? 'Búsqueda manual' : 'Diagnóstico avanzado'}</summary>
        <p class="mut sm">Solo para pruebas y soporte. WESH elige solo cómo conectar.</p>
        <button class="btn q" type="button" id="nexus-transports">Ver caminos disponibles</button><pre id="nexus-transport-list"></pre>
        ${manual}</details>` : manual}
      </div>`;
    const peers = $('#peers');
    const consent = $('#always-on-consent');
    const mobilePeers = $('#mobile-peers');
    const media = matchMedia('(min-width: 720px)');
    const showRadarItems = () => {
      const target = media.matches ? $('#list') : mobilePeers;
      if (peers.parentElement === target) return;
      if (consent) target.append(consent);
      target.append(peers);
    };
    showRadarItems();
    media.addEventListener('change', showRadarItems, {signal: viewEvents.signal});
    const unmountRadar = Radar.mount($('#radar'), {isScanning: () => state.nexus || state.scan === 'active'});
    stopRadar = () => { unmountRadar(); stopNexus(); };
    startNexus();
  } else if (state.tab === 'zones') {
    $('#list').innerHTML = '';
    zonesView.mount($('#detail'));
  } else if (state.tab === 'chat') {
    $('#list').innerHTML = '';
    chatView.mount($('#detail'));
  } else {
    $('#list').innerHTML = '';
    const profile = state.profile;
    $('#detail').innerHTML = `<div class="hd"><h1>Identidad local</h1></div><div class="pad stack" style="max-width:560px">
      ${profile ? `<span class="glyph" style="width:100px;height:100px;padding:16px">${gl(profile.alias)}</span>
      <form class="stack" id="profile-form"><label for="alias">Alias</label><input type="text" id="alias" required maxlength="18" autocomplete="off" value="${esc(profile.alias)}">
      <button class="btn p" type="submit" ${state.saveInProgress ? 'disabled' : ''}>Guardar alias</button></form>
      <details id="identity-details"><summary>Diagnóstico avanzado · huella completa</summary><h2>Huella de la clave pública</h2>
      <p class="mut sm">No hace falta copiarla: al agregar a alguien, los dos comparan un código de 6 dígitos.</p>
      <code style="overflow-wrap:anywhere">${esc(profile.fingerprint)}</code></details>`
      : '<p class="mut">Perfil local sin cargar.</p>'}
      ${nexusBridge ? `<section class="stack"><h2>Quién puede encontrarte</h2>
      <label class="checkline"><input type="checkbox" id="visibility-toggle" ${state.visibility === 'nearby' ? 'checked' : ''}> Visible para personas cerca</label>
      <p class="mut sm">${state.visibility === 'nearby' ? 'Mientras WESH está en pantalla, quien esté cerca puede pedirte que compares un código para agregarte.' : 'Nadie nuevo puede pedirte que lo agregues. Tus contactos te siguen encontrando.'}</p></section>` : ''}
      <section id="always-on-summary" class="stack" hidden></section>
      <p id="profile-status" role="status">${esc(state.profileError)}</p>${powerView ? '<section id="power-root" class="stack"></section>' : ''}${linkView ? '<div id="link-root" class="stack"></div>' : ''}${everywhereView ? '<div id="everywhere-root" class="stack"></div>' : ''}${backupView ? '<div id="backup-root" class="stack"></div>' : ''}<div id="account-root"></div></div>`;
    renderAlwaysOn();
    powerView?.mount($('#power-root')).catch(() => {});
    linkView?.mount($('#link-root')).catch(() => {});
    everywhereView?.mount($('#everywhere-root')).catch(() => {});
    backupView?.mount($('#backup-root')).catch(() => {});
    accountView.mount($('#account-root')).catch(()=>{});
  }
  renderStatus();
}

let viewEvents = new AbortController();
document.addEventListener('click', async event => {
  const tab = event.target.closest('[data-tab]')?.dataset.tab;
  if (tab && tab !== state.tab) {
    viewEvents.abort();
    viewEvents = new AbortController();
    state.tab = tab;
    render();
    return;
  }
  const pair = event.target.closest('[data-pair]');
  if (pair && chatBridge?.confirmPairing && !state.pairingAnswered) {
    state.pairingAnswered = true;
    renderPairing();
    try {
      await chatBridge.confirmPairing({accepted: pair.dataset.pair === 'yes'});
    } catch (error) {
      state.error = error.message || 'No se pudo confirmar el código.';
    }
    renderStatus();
    return;
  }
  const radarNode = event.target.closest('[data-radar-node]');
  if (radarNode) {
    state.radarPick = state.radarPick === radarNode.dataset.radarNode ? '' : radarNode.dataset.radarNode;
    if (navigator.vibrate && state.radarPick) navigator.vibrate(8);
    renderRadarNodes();
    return;
  }
  if (event.target.closest('[data-radar-close]')) {
    state.radarPick = '';
    renderRadarNodes();
    return;
  }
  if (event.target.closest('#qr-mine') && nexusBridge?.getInvite) {
    try {
      const {invite} = await nexusBridge.getInvite();
      await showCode({title: 'Tu código QR', text: invite,
        hint: 'Muéstralo a quien quieres agregar. Solo lleva tu identificador público: ni tu nombre, ni tu número, ni nada secreto. Igual tendrán que comparar seis números.'});
    } catch (error) {
      state.error = error.message || 'No se pudo mostrar tu código.';
      renderStatus();
    }
    return;
  }
  if (event.target.closest('#qr-scan')) {
    await scanCode({title: 'Escanear código de contacto', accept: ['contact'], onResult: result => {
      state.expected = {fingerprint: result.fingerprint, until: Date.now() + 10 * 60_000};
      state.error = '';
      state.notice = 'Código leído. Toca a esa persona en el radar para conectar; WESH te dirá si es quien mostró el código.';
      renderStatus();
    }});
    return;
  }
  const person = event.target.closest('[data-person]');
  if (person && nexusBridge && !state.connecting) {
    state.connecting = person.dataset.person;
    state.error = '';
    renderStatus();
    try {
      await nexusBridge.connect({key: state.connecting});
    } catch (error) {
      state.connecting = '';
      state.error = error.message || 'No se pudo conectar.';
    }
    renderStatus();
    return;
  }
  if (event.target.id === 'always-on-toggle') {
    event.target.disabled = true;
    try { await chatBridge.setAlwaysOnEnabled({enabled: event.target.dataset.enabled !== 'true'}); } catch {}
    renderAlwaysOn();
    return;
  }
  const consent = event.target.closest('[data-always-on]');
  if (consent) {
    consent.disabled = true;
    try { await chatBridge.setAlwaysOnEnabled({enabled: consent.dataset.alwaysOn === 'yes'}); } catch {}
    renderAlwaysOnConsent();
    return;
  }
  if (event.target.id === 'nexus-permit') {
    state.bluetooth = 'ok';
    state.bleAuto = 'idle';
    startBluetooth();
    return;
  }
  if (event.target.id === 'nexus-transports' && nexusBridge?.getTransports) {
    try {
      const {transports} = await nexusBridge.getTransports();
      $('#nexus-transport-list').textContent = transportLines(transports).join('\n');
    } catch (error) {
      $('#nexus-transport-list').textContent = error.message || 'Sin datos.';
    }
    return;
  }
  const bleTarget = event.target.closest('[data-ble-connect], #disconnect-ble');
  if (bleTarget && !state.busy) {
    state.busy = true;
    state.error = '';
    renderStatus();
    try {
      if (bleTarget.id === 'disconnect-ble') await bleBridge.disconnectPeer();
      else await bleBridge.connectPeer({id: bleTarget.dataset.bleConnect, forceGatt: bleTarget.dataset.forceGatt === 'true'});
    } catch (error) {
      state.error = error.message || 'No se pudo conectar por Bluetooth.';
    } finally {
      state.busy = false;
      renderStatus();
    }
    return;
  }
  const probe = event.target.closest('[data-ble-probe]');
  if (probe && !state.busy) {
    state.busy = true;
    state.error = 'Midiendo el enlace Bluetooth…';
    state.measurement = '';
    renderStatus();
    try {
      const result = await selectedRadio().plugin.measurePeer({id: probe.dataset.bleProbe});
      const phy = value => ({1: 'LE 1M', 2: 'LE 2M', 3: 'LE Coded'}[value] || 'sin lectura');
      state.measurement = `PHY TX: ${phy(result.txPhy)} · RX: ${phy(result.rxPhy)} · RSSI: ${result.rssi ?? 'sin lectura'} dBm. Preferencia: ${result.preference}.`;
      state.error = 'Medición de enlace finalizada.';
      if ($('#range-details')) $('#range-details').open = true;
    } catch (error) {
      state.error = error.message || 'No se pudo medir el enlace.';
    } finally {
      state.busy = false;
      renderStatus();
    }
    return;
  }
  const target = event.target.closest('[data-wifi-peer], #disconnect-wifi');
  if (target && !state.busy) {
    state.busy = true;
    state.error = '';
    renderStatus();
    try {
      if (target.id === 'disconnect-wifi') await wifiBridge.disconnectPeer();
      else {
        await wifiBridge.connectPeer({id: target.dataset.wifiPeer});
        if (!state.link.connected) state.error = 'Invitación solicitada. Confirma la conexión en Android.';
      }
    } catch (error) {
      state.error = error.message;
    } finally {
      state.busy = false;
      renderStatus();
    }
    return;
  }
  const discovery = selectedRadio()?.plugin;
  if (event.target.id !== 'scan' || !discovery || state.busy) return;
  state.busy = true;
  state.error = '';
  renderStatus();
  try {
    await bridgeReady;
    if (state.scan === 'active') {
      await discovery.stopDiscovery();
      state.scan = 'idle';
      state.peers = [];
    } else {
      state.peers = [];
      await discovery.startDiscovery();
    }
  } catch (error) {
    state.scan = 'idle';
    state.peers = [];
    state.error = error.message || 'No se pudo actualizar la búsqueda.';
  } finally {
    state.busy = false;
    renderStatus();
  }
});

document.addEventListener('change', event => {
  if (event.target.id === 'visibility-toggle') {
    state.visibility = event.target.checked ? 'nearby' : 'contacts';
    try { localStorage.setItem(VISIBILITY_KEY, state.visibility); } catch {}
    render();
    return;
  }
  if (event.target.id !== 'radio' || state.busy || state.scan === 'active') return;
  state.radio = event.target.value;
  state.measurement = '';
  state.bleState = null;
  state.peers = [];
  state.error = '';
  renderStatus();
});

document.addEventListener('submit', async event => {
  if (event.target.id !== 'profile-form') return;
  event.preventDefault();
  if (state.saveInProgress) return;
  const submit = event.target.querySelector('button');
  state.saveInProgress = true;
  submit.disabled = true;
  try {
    const alias = normalizeAlias($('#alias').value);
    state.profile = await (await profileStore).setAlias({alias});
    state.profileError = 'Alias guardado.';
  } catch (error) {
    state.profileError = error.message || 'No se pudo guardar el alias.';
  } finally {
    state.saveInProgress = false;
    const currentSubmit = $('#profile-form button');
    if (currentSubmit) currentSubmit.disabled = false;
    const status = $('#profile-status');
    if (status) status.textContent = state.profileError;
    if (state.tab === 'radar') {
      $('#radar .g').innerHTML = gl(state.profile?.alias || '?');
    }
  }
});

async function listenToDiscovery({id, plugin: discovery}) {
  await discovery.addListener('peersChanged', ({peers}) => {
    if (state.radio !== id || state.scan !== 'active') return;
    state.peers = peers;
    renderStatus();
  });
  await discovery.addListener('discoveryStateChanged', info => {
    const {active} = info;
    if (state.radio !== id) return;
    if (id === 'ble') {
      state.bleState = info;
      if (!active && state.bleAuto !== 'idle') {
        state.bleAuto = 'idle';
        setTimeout(startBluetooth, 1500);
      }
    }
    state.scan = active ? 'active' : 'idle';
    if (!active) state.peers = [];
    renderStatus();
  });
  await discovery.addListener('discoveryError', ({message}) => {
    if (state.radio !== id) return;
    state.scan = 'idle';
    state.peers = [];
    state.error = message;
    renderStatus();
  });
}
render();
const bridgeReady = Promise.all(radios.map(listenToDiscovery));
bridgeReady.catch(error => {
  state.error = error.message || 'No se pudo escuchar el radar Android.';
  renderStatus();
});
profileStore.then(store => store.getProfile()).then(async profile => {
  state.profile = profile;
  if (state.tab === 'tu') render();
  else if (state.tab === 'radar') $('#radar .g').innerHTML = gl(profile.alias);
  await startOnboarding(profile);
}).catch(error => {
  state.profileError = error.message || 'No se pudo abrir el perfil.';
  if (state.tab === 'tu') render();
  endOnboarding();
});

/** The first-run flow (§26). People who already chose an alias and answered Always On skip it. */
async function startOnboarding(profile) {
  let always = {supported: false};
  try { if (chatBridge?.getAlwaysOn) always = await chatBridge.getAlwaysOn(); } catch {}
  if (!needsOnboarding({stored: stored(ONBOARDING_KEY), alias: profile?.alias,
    alwaysOnDecided: !!always.decided, alwaysOnSupported: !!always.supported})) return endOnboarding();
  const view = createOnboardingView({profileStore, chatBridge, bleBridge, canBeVisible: !!nexusBridge, logo,
    onDone: async ({visibility}) => {
      state.visibility = visibility;
      try { state.profile = await (await profileStore).getProfile(); } catch {}
      endOnboarding(true);
    }});
  await view.open(profile);
}

/** Ends the wait. After the flow the person lands on the radar; otherwise their tab stays as it is. */
function endOnboarding(toRadar = false) {
  state.onboarding = false;
  if (!toRadar) { if (state.tab === 'radar') startNexus(); return; }
  viewEvents.abort();
  viewEvents = new AbortController();
  state.tab = 'radar';
  render();
}

if (chatView) {
  chatView.listen().catch(error => {
    state.error = error.message || 'No se pudo iniciar el chat Android.';
    renderStatus();
  });
}
// WESH Drop: a file shared from another app opens Chats so the person can pick who gets it.
if (chatView && chatBridge?.pendingShare) {
  const openChats = () => {
    if (state.tab === 'chat') return;
    viewEvents.abort();
    viewEvents = new AbortController();
    state.tab = 'chat';
    render();
  };
  chatBridge.addListener('shareReceived', openChats);
  chatBridge.pendingShare().then(value => { if (value.pending) openChats(); }).catch(() => {});
}
// WESH Pulse: the widget, the quick settings tile and the app shortcuts open one place.
const pulseBridge = plugins.WeshSafe;
function openTarget(value) {
  const target = value?.target;
  const tab = {chats: chatView && 'chat', radar: 'radar', safe: zonesView && 'zones'}[target];
  if (!tab) return;
  if (state.tab !== tab) {
    viewEvents.abort();
    viewEvents = new AbortController();
    state.tab = tab;
    render();
  }
  if (target === 'safe') zonesView.open('safe');
}
if (pulseBridge?.takeOpen) {
  pulseBridge.addListener('open', openTarget);
  pulseBridge.takeOpen().then(openTarget).catch(() => {});
}
// Chats 2.0: a message notice, or a zone's "Chat" button, opens that conversation in Chats.
function openChatTab(value) {
  if (!chatView) return;
  if (value?.group) chatView.selectGroup(value.group);
  else if (value?.fingerprint) chatView.select(value.fingerprint);
  else return;
  if (state.tab === 'chat') return;
  viewEvents.abort();
  viewEvents = new AbortController();
  state.tab = 'chat';
  render();
}
if (chatView && chatBridge?.pendingChat) {
  const openChat = openChatTab;
  chatBridge.addListener('chatOpened', value => { chatBridge.pendingChat().catch(() => {}); openChat(value); });
  chatBridge.pendingChat().then(openChat).catch(() => {});
  // An incoming call shows in Chats, with that person's conversation open.
  if (chatBridge.startCall) {
    chatBridge.addListener('callChanged', value => { if (value?.phase === 'ringing') openChat(value); });
    // Opened from a call notice (ringing, or a call that went on in the background): show that conversation.
    chatBridge.callState().then(value => { if (value?.phase && value.phase !== 'idle') openChat(value); }).catch(() => {});
  }
}
if (wifiBridge?.getLink) {
  const showLink = value => {
    state.link = value;
    if (value.connected) state.error = '';
    renderStatus();
  };
  wifiBridge.addListener('p2pLinkChanged', showLink).then(() => wifiBridge.getLink())
    .then(showLink).catch(error => { state.error = error.message; renderStatus(); });
}

if (bleBridge?.getLink) {
  const updateBleLink = link => { state.bleLink = link; renderStatus(); };
  bleBridge.addListener('bleLinkChanged', updateBleLink).then(() => bleBridge.getLink())
    .then(updateBleLink).catch(() => {});
}

if (nexusBridge) {
  nexusBridge.addListener('peopleChanged', snapshot => {
    if (!state.nexus) return;
    applyPeople(snapshot);
    renderStatus();
  }).catch(() => {});
  nexusBridge.addListener('connectFailed', ({message}) => {
    state.connecting = '';
    state.error = message || 'No se pudo conectar.';
    renderStatus();
  }).catch(() => {});
}
