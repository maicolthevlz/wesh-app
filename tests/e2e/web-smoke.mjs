import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {resolve, sep} from 'node:path';
import {chromium} from 'playwright';

const dist = resolve('dist');
const origin = 'http://127.0.0.1';
const types = {
  mjs: 'text/javascript', js: 'text/javascript', html: 'text/html', css: 'text/css', woff2: 'font/woff2'
};

// Serve the compiled files in the browser fixture so host HTTP inspection cannot
// inject traffic into the app's no-network assertion.
async function serveBuiltApp(page, remoteRequests) {
  await page.route('**/*', async route => {
    const url = new URL(route.request().url());
    if (url.origin !== origin) {
      remoteRequests.push(url.href);
      return route.abort();
    }
    const file = resolve(dist, '.' + (url.pathname === '/' ? '/index.html' : url.pathname));
    if (!file.startsWith(dist + sep)) return route.fulfill({status: 404});
    try {
      const body = await readFile(file);
      return route.fulfill({body, contentType: types[file.split('.').at(-1)] || 'application/octet-stream'});
    } catch {
      return route.fulfill({status: 404});
    }
  });
}

let browser;
try {
  const executablePath = process.env.WESH_CHROMIUM_PATH;
  browser = await chromium.launch({executablePath, args: executablePath ? ['--no-sandbox'] : []});
  const page = await browser.newPage({viewport: {width: 390, height: 844}});
  const errors = [];
  const remoteRequests = [];
  page.on('pageerror', error => errors.push(error.message));
  await serveBuiltApp(page, remoteRequests);

  await page.goto(origin);
  // First run: welcome, alias and the plain explanation, then the radar. No account is asked for.
  const welcome = page.getByRole('dialog', {name: 'Bienvenido a WESH'});
  await welcome.waitFor();
  await welcome.getByRole('button', {name: 'Empezar'}).click();
  await page.getByLabel('Alias').fill('Sol');
  await page.getByRole('button', {name: 'Seguir'}).click();
  await page.getByRole('button', {name: 'Entendido'}).click();
  await page.getByRole('dialog').waitFor({state: 'detached'});
  await page.reload();
  await page.getByText('Descubrimiento disponible en Android').waitFor();
  assert.equal(await page.getByRole('dialog', {name: 'Bienvenido a WESH'}).count(), 0);
  await page.locator('#mobile-peers #peers').waitFor({state: 'visible'});
  assert.equal(await page.getByRole('button', {name: 'Buscar dispositivos'}).count(), 0);
  assert.equal(await page.locator('#peers .row').count(), 0);
  await page.setViewportSize({width: 1280, height: 820});
  await page.locator('#list #peers').waitFor({state: 'visible'});

  await page.getByRole('button', {name: 'Tú'}).click();
  const alias = page.getByLabel('Alias');
  const fingerprint = page.locator('code');
  await page.getByText('Diagnóstico avanzado · huella completa').click();
  await fingerprint.waitFor();
  const expectedFingerprint = await fingerprint.textContent();
  assert.match(expectedFingerprint, /^[0-9a-f]{64}$/);
  await alias.fill('  Luna  ');
  await page.getByRole('button', {name: 'Guardar alias'}).click();
  await page.getByText('Alias guardado.').waitFor();
  await page.reload();
  await page.getByRole('button', {name: 'Tú'}).click();
  await alias.waitFor();
  assert.equal(await alias.inputValue(), 'Luna');
  assert.equal(await fingerprint.textContent(), expectedFingerprint);
  assert.deepEqual(errors, []);
  assert.deepEqual(remoteRequests, []);
  console.log('Radar móvil y escritorio, persistencia de alias y huella, sin errores ni solicitudes externas.');

  const nativePage = await browser.newPage({viewport: {width: 390, height: 844}});
  await serveBuiltApp(nativePage, remoteRequests);
  // This page covers the radar after the welcome; tests/e2e/web-smoke.mjs runs on a WESH_QA=1 build.
  await nativePage.addInitScript(() => { localStorage.setItem('wesh.onboarding', 'done'); });
  await nativePage.addInitScript(() => {
    const createBridge = (peers, capabilities = {}) => {
      const handlers = {};
      return {
        async addListener(name, listener) { handlers[name] = listener; },
        async startDiscovery() {
          handlers.discoveryStateChanged({active: true, ...capabilities});
          handlers.peersChanged({peers});
        },
        async stopDiscovery() {
          handlers.discoveryStateChanged({active: false});
          handlers.peersChanged({peers: []});
        }
      };
    };
    const chatHandlers = {};
    const nexusHandlers = {};
    window.nexusConnects = [];
    const stranger = {key: 'p:0011223344556677', name: '', contact: false, open: true, connectable: true, signal: 'cerca'};
    const chatMessages = [];
    window.receiveLegacyZoneCopy = () => chatMessages.push({
      id: 'incoming-zone', body: '', outgoing: false, delivered: true, time: Date.now(),
      zone: {name: 'Copia de prueba', includesNotes: false}
    });
    const alwaysOn = {enabled: false, decided: false, excluded: new Set()};
    let chatContacts = [];
    const zones = [];
    let signedIn=false, profile=null, consent=false;
    window.adContexts=[];
    window.adShows=[];
    window.accountRequests=[];
    const email='mock@example.test';

    const peerPin = 'a'.repeat(64);
    window.completeTestDelivery = () => {
      chatMessages[0].delivered = true;
      chatHandlers.chatChanged({fingerprint: peerPin});
    };
    window.Capacitor = {
      getPlatform: () => 'android',
      Plugins: {
        WeshDiscovery: createBridge([{id: 'wifi-peer', name: '<img src=x onerror=alert(1)>'}]),
        WeshBluetooth: {
          ...createBridge([{id: 'ble-peer', name: '', coded: true, rssi: -87, connectable: true}],
            {codedSupported: true, twoMSupported: true, legacyAdvertising: true, extendedScan: true, extendedAdvertising: true}),
          async measurePeer({id}) {
            if (id !== 'ble-peer') throw new Error('Wrong test peer');
            return {txPhy: 3, rxPhy: 1, rssi: -85, preference: 'CODED_S8'};
          }
        },
        WeshAds: {
          async hide(){}, async setContext(context){ window.adContexts.push(context); },
          async getStatus(){return {allowed:false,configured:false,online:false,consent:{granted:consent}};},
          async setConsent({granted}) { consent=granted; },
          async show(v){window.adShows.push(v);return {accepted:false};},
          async addListener(){}
        },
        WeshAccount: {
          async status(){return {configured:true,signedIn,email:signedIn?email:''};},
          async login({email:input,password}){if(input!==email||password!=='demo-password-only')throw Error('test');signedIn=true;window.accountRequests.push('login');},
          async register(){window.accountRequests.push('signup');},
          async verifyEmail(){signedIn=true;window.accountRequests.push('verify');},
          async getProfile(){return {profile};},
          async saveProfile({username,displayName,bio}){profile={username,display_name:displayName,bio};window.accountRequests.push('save');},
          async logout(){signedIn=false;return {revoked:true};},
          async legalVersions(){return {documents:[]};},
          async recovery(){window.accountRequests.push('recovery');},
          async resetPassword(){window.accountRequests.push('reset');}
        },
        WeshProfile: {getProfile: async () => ({alias: 'Prueba', fingerprint: '0'.repeat(64)})},
        WeshNexus: {
          async addListener(name, handler) { nexusHandlers[name] = handler; },
          async start({open}) { return {active: true, open, people: [stranger]}; },
          async stop() {},
          async connect({key}) {
            if (key !== stranger.key) throw new Error('Wrong person');
            window.nexusConnects.push(key);
            setTimeout(() => chatHandlers.sessionChanged({status: 'pairing', code: '482 913', peerAlias: 'Luna', peer: null}), 0);
          },
          async getTransports() {
            return {transports: [{transport: 'LAN', availability: 'AVAILABLE'}, {transport: 'WIFI_AWARE', availability: 'NOT_IMPLEMENTED'}]};
          }
        },
        WeshZones: {
          async listZones() { return {zones}; },
          async createZone({name, description, expiresAt}) {
            zones.push({
              id: 'zone-test', name, description, expiresAt, active: true, role: 'admin',
              notes: [], members: [{fingerprint: 'b'.repeat(64), self: true, role: 'admin', contact: true}],
              requests: [], hidden: [], operations: 0
            });
            return {id: 'zone-test'};
          },
          async getZone({id}) { return zones.find(zone => zone.id === id); },
          async zoneAction({id, type, title, text}) {
            if (type !== 'note') throw new Error('Expected a zone note');
            const zone = zones.find(item => item.id === id);
            zone.notes.push({id: 'note-test', title, text, editor: 'QA', mine: true, updatedAt: Date.now()});
            zone.operations++;
          }
        },
        WeshChat: {
          // Always On 2.0 consent, kept per contact.
          async addListener(name, handler) { chatHandlers[name] = handler; },
          async getState() { return {status: 'idle'}; },
          async listContacts() { return {contacts: chatContacts}; },
          async listMessages() { return {messages: chatMessages}; },
          async startSession(options) {
            if (options.fingerprint !== peerPin || options.host !== '192.168.1.2') throw new Error('Bad pairing');
            chatContacts = [{fingerprint: peerPin, alias: 'Luna', blocked: false}];
            const authenticated = {status: 'authenticated', peer: peerPin};
            chatHandlers.sessionChanged(authenticated);
            return authenticated;
          },
          async sendMessage({body}) {
            chatMessages.push({id: 'test-only', body, outgoing: true, delivered: false, time: Date.now()});
          },
          async importZone({fingerprint, messageId}) {
            if (fingerprint !== peerPin || messageId !== 'incoming-zone') throw new Error('Wrong invitation');
            const inserted = !zones.some(zone => zone.id === 'import-test');
            if (inserted) zones.push({id: 'import-test', name: 'Calle de Ceniza', notes: ''});
            return {id: 'import-test', inserted};
          },
          async confirmPairing({accepted}) {
            if (!accepted) throw new Error('Test only accepts');
            chatContacts = [{fingerprint: peerPin, alias: 'Luna', blocked: false}];
            setTimeout(() => chatHandlers.sessionChanged({status: 'authenticated', peer: peerPin}), 0);
            return {status: 'pairing'};
          },
          async getAlwaysOn() {
            const contacts = alwaysOn.enabled ? chatContacts.map(item => item.fingerprint).filter(fp => !alwaysOn.excluded.has(fp)) : [];
            return {enabled: alwaysOn.enabled, decided: alwaysOn.decided, supported: true, contacts, excluded: [...alwaysOn.excluded], running: contacts.length > 0, bluetooth: 'ready'};
          },
          async setAlwaysOnEnabled({enabled}) {
            Object.assign(alwaysOn, {enabled, decided: true});
            return this.getAlwaysOn();
          },
          async setAlwaysOn({fingerprint, enabled}) {
            if (fingerprint !== peerPin) throw new Error('Unknown contact');
            if (enabled) alwaysOn.excluded.delete(fingerprint); else alwaysOn.excluded.add(fingerprint);
            return this.getAlwaysOn();
          },
          async pauseAlwaysOn() { alwaysOn.enabled = false; return this.getAlwaysOn(); },
          async startContinuous({fingerprint}) {
            if (fingerprint !== peerPin) throw new Error('Unknown contact');
            chatHandlers.sessionChanged({status: 'searching', peer: peerPin, continuous: true});
          },
          async stopSession() {
            const paused = {status: 'idle', continuous: false};
            chatHandlers.sessionChanged(paused);
            return paused;
          }
        }
      }
    };
  });
  nativePage.on('pageerror', error => errors.push(error.message));
  await nativePage.goto(origin);
  // Normal flow: people, no radio selector, no GATT, no addresses, no fingerprints.
  await nativePage.getByText('Teléfono cercano', {exact: true}).first().waitFor();
  await nativePage.getByText('Nuevo · Muy cerca', {exact: true}).waitFor();
  // Radar 2.0: the person is a button on the radar; tapping it opens a sheet with one action.
  await nativePage.locator('#beacons .rnode').click();
  await nativePage.locator('#radar-sheet').waitFor({state: 'visible'});
  await nativePage.locator('[data-radar-close]').click();
  await nativePage.locator('#radar-sheet').waitFor({state: 'hidden'});
  await nativePage.getByText('1 persona cerca', {exact: true}).waitFor();
  const radio = nativePage.getByLabel('Tecnología');
  assert.equal(await radio.isVisible(), false);
  assert.equal(await nativePage.getByRole('button', {name: 'GATT'}).count(), 0);
  // Advanced diagnostics keep the manual radios for laboratory work.
  await nativePage.getByText('Diagnóstico avanzado', {exact: true}).click();
  await nativePage.getByRole('button', {name: 'Ver caminos disponibles'}).click();
  await nativePage.getByText('Wi-Fi Aware: todavía no implementado', {exact: false}).waitFor();
  await nativePage.getByRole('button', {name: 'Buscar dispositivos'}).click();
  await nativePage.getByText('<img src=x onerror=alert(1)>', {exact: true}).waitFor();
  assert.equal(await nativePage.locator('#legacy-peers img').count(), 0);
  assert.equal(await nativePage.locator('#beacons .rnode').count(), 1);
  assert.equal(await radio.isDisabled(), true);
  await nativePage.getByRole('button', {name: 'Detener búsqueda'}).click();
  await radio.selectOption('ble');
  await nativePage.getByRole('button', {name: 'Buscar dispositivos'}).click();
  await nativePage.getByText('Dispositivo 1', {exact: true}).waitFor();
  await nativePage.getByText('Anuncio de largo alcance detectado').waitFor();
  await nativePage.getByRole('button', {name: 'Medir enlace'}).click();
  await nativePage.getByText('Medición de enlace finalizada.').waitFor();
  await nativePage.getByText('PHY TX: LE Coded · RX: LE 1M · RSSI: -85 dBm. Preferencia: CODED_S8.', {exact: true}).waitFor();
  await nativePage.getByRole('button', {name: 'Detener búsqueda'}).click();
  // The beacons on the radar now follow people, not the manual search.
  assert.equal(await nativePage.locator('#beacons .rnode').count(), 1);
  assert.deepEqual(errors, []);
  console.log('Contrato de eventos del radar verificado con un puente de prueba.');
  // Tap a person, compare the six digits, land in the chat.
  await nativePage.getByRole('button', {name: 'Agregar: Teléfono cercano'}).click();
  const dialog = nativePage.getByRole('dialog', {name: 'Comprueba el código'});
  await dialog.waitFor();
  await dialog.getByText('482 913', {exact: true}).waitFor();
  await dialog.getByText('¿Ves estos mismos números en el teléfono de Luna?').waitFor();
  await dialog.getByRole('button', {name: 'Coinciden', exact: true}).click();
  await nativePage.getByText('Sesión autenticada · TLS 1.3').waitFor();
  await nativePage.getByRole('heading', {name: 'Luna'}).waitFor();
  assert.equal(await dialog.count(), 0);
  assert.deepEqual(await nativePage.evaluate(() => window.nexusConnects), ['p:0011223344556677']);
  // Always On 2.0: one consent covers every contact; single contacts can be left out.
  assert.equal(await nativePage.locator('#always-on').count(), 0);
  await nativePage.getByRole('button', {name: 'Radar', exact: true}).click();
  const consentCard = nativePage.getByRole('region', {name: '¿Mantener a tus contactos al alcance?'});
  await consentCard.getByRole('button', {name: 'Activar'}).click();
  await consentCard.waitFor({state: 'hidden'});
  await nativePage.getByRole('button', {name: 'Chats', exact: true}).click();
  await nativePage.getByRole('button', {name: 'Luna', exact: true}).click();
  await nativePage.getByRole('button', {name: 'Siempre conectado con este contacto'}).click();
  await nativePage.getByRole('button', {name: 'Incluir en Siempre conectado'}).waitFor();
  await nativePage.getByRole('button', {name: 'Incluir en Siempre conectado'}).click();
  await nativePage.getByRole('button', {name: 'Siempre conectado con este contacto'}).waitFor();
  // The manual session form still exists, behind advanced diagnostics.
  await nativePage.getByRole('button', {name: 'Todos los chats'}).click();
  await nativePage.getByText('Diagnóstico avanzado · conexión manual').click();
  await nativePage.getByLabel('Huella del otro teléfono').waitFor();
  await nativePage.getByRole('button', {name: 'Luna', exact: true}).click();
  await nativePage.getByRole('textbox', {name: 'Mensaje', exact: true}).fill('<b>hola</b>');
  await nativePage.getByRole('button', {name: 'Enviar mensaje'}).click();
  await nativePage.getByText('Guardado', {exact: true}).waitFor();
  assert.equal(await nativePage.locator('#chat-log b').count(), 0);
  await nativePage.evaluate(() => window.completeTestDelivery());
  await nativePage.getByText('Entregado', {exact: true}).waitFor();
  assert.deepEqual(errors, []);
  // The single-contact continuous button gave way to Always On; pausing everyone lives in Tú.
  assert.equal(await nativePage.getByRole('button', {name: 'Activar conexión continua'}).count(), 0);
  await nativePage.getByRole('button', {name: 'Tú', exact: true}).click();
  await nativePage.getByText('Con la app cerrada te encuentran por Wi-Fi y Bluetooth.').waitFor();
  await nativePage.getByRole('button', {name: 'Pausar para todos'}).click();
  await nativePage.getByRole('button', {name: 'Activar Siempre conectado'}).waitFor();
  await nativePage.getByRole('button', {name: 'Zonas', exact: true}).click();
  await nativePage.getByRole('button', {name: 'Crear', exact: true}).click();
  await nativePage.getByLabel('Nombre', {exact: true}).fill('Calle de Ceniza');
  nativePage.once('dialog', dialog => dialog.accept());
  await nativePage.getByRole('button', {name: 'Crear zona', exact: true}).click();
  await nativePage.getByRole('heading', {name: 'Participantes'}).waitFor();
  await nativePage.getByRole('tab', {name: 'Notas'}).click();
  await nativePage.getByRole('button', {name: 'Nueva nota'}).click();
  await nativePage.getByLabel('Título').fill('Registro de prueba');
  await nativePage.getByLabel('Texto').fill('Nota de prueba');
  await nativePage.getByRole('button', {name: 'Guardar', exact: true}).click();
  await nativePage.getByText('Nota guardada.', {exact: true}).waitFor();
  await nativePage.getByRole('heading', {name: 'Registro de prueba'}).waitFor();
  await nativePage.getByRole('tab', {name: 'Personas'}).click();
  await nativePage.getByRole('tab', {name: 'Notas'}).click();
  await nativePage.getByText('Nota de prueba', {exact: true}).waitFor();
  await nativePage.evaluate(() => window.receiveLegacyZoneCopy());
  await nativePage.getByRole('button', {name: 'Chats', exact: true}).click();
  const saveCopy = nativePage.getByRole('button', {name: 'Guardar en Zonas'});
  await saveCopy.click();
  await nativePage.getByText('Copia guardada en Zonas.', {exact: false}).waitFor();
  await saveCopy.click();
  await nativePage.getByText('Esta copia ya está en Zonas.', {exact: false}).waitFor();
  console.log('Flujos de sesión, recibo, pausa, Zonas 2.0 e importación de copias anteriores verificados con puentes de prueba.');
  await nativePage.getByRole('button',{name:'Tú',exact:true}).click();
  await nativePage.getByRole('button',{name:'Iniciar sesión o registrarse'}).click();
  await nativePage.locator('[data-form=login] input[name=email]').fill('mock@example.test');
  await nativePage.locator('[data-form=login] input[name=password]').fill('demo-password-only');
  await nativePage.getByRole('button',{name:'Mostrar contraseña'}).click();
  assert.equal(await nativePage.locator('[data-form=login] input[name=password]').getAttribute('type'),'text');
  await nativePage.getByRole('button',{name:'Iniciar sesión',exact:true}).click();
  await nativePage.getByText('mock@example.test',{exact:false}).waitFor();
  await nativePage.locator('[data-form=profile] input[name=username]').fill('demo_user');
  await nativePage.locator('[data-form=profile] input[name=displayName]').fill('Demo');
  await nativePage.getByRole('button',{name:'Guardar perfil remoto'}).click();
  await nativePage.getByText('Perfil sincronizado.').waitFor();
  await nativePage.getByRole('button',{name:'Cerrar sesión'}).click();
  await nativePage.getByText('Sesión cerrada.').waitFor();
  await nativePage.getByRole('button',{name:'Ajustes',exact:false}).first().click();
  await nativePage.getByRole('button',{name:'Privacidad y seguridad',exact:false}).click();
  await nativePage.getByRole('button',{name:'Preferencias publicitarias',exact:false}).click();
  await nativePage.getByRole('button',{name:'Retirar consentimiento'}).click();
  await nativePage.getByText('Consentimiento retirado.').waitFor();
  await nativePage.getByRole('button',{name:'Volver a privacidad'}).click();
  await nativePage.getByRole('button',{name:'Documentos legales',exact:false}).click();
  await nativePage.getByRole('button',{name:'Política de privacidad',exact:true}).click();
  await nativePage.frameLocator('iframe[title="Documento legal offline"]').getByRole('heading',{name:'Política de privacidad y tratamiento de datos personales'}).waitFor();
  assert.deepEqual(await nativePage.evaluate(()=>window.adShows),[]);
  assert.deepEqual(await nativePage.evaluate(()=>window.accountRequests),['login','save']);
  assert.deepEqual(errors,[]);
  console.log('Cuenta, privacidad, documentos locales, contraseña y exclusión publicitaria: puentes simulados.');
} finally {
  await browser?.close();
}
