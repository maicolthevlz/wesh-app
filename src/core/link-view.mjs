import {formatBytes} from './link-model.mjs';

// WESH Link settings (WESH NEXT Block F), under Tú: this phone can fetch a few web pages for
// contacts its owner chooses, from sites its owner chooses. Off until the owner turns it on.

export function createLinkView(bridge) {
  let target = null, data = null, status = '', busy = false, open = false;

  const say = text => { status = text; const node = target?.querySelector('#link-status'); if (node) node.textContent = text; };

  function choice(name, values, current, label) {
    return `<label for="link-${name}">${label}</label><select id="link-${name}" data-link-setting="${name}">
      ${values.map(value => `<option value="${value}" ${Number(value) === Number(current) ? 'selected' : ''}>${name === 'bytes' ? formatBytes(value) : value}</option>`).join('')}</select>`;
  }

  function render() {
    if (!target) return;
    if (!data) { target.innerHTML = ''; return; }
    const allowed = data.contacts.filter(contact => contact.allowed);
    target.innerHTML = `<details class="stack" id="link-details" ${open ? 'open' : ''}><summary>WESH Link · compartir Internet con tus contactos</summary>
      <p class="mut sm">Si este teléfono tiene Internet, puede traer páginas de los sitios que elijas para los contactos que elijas. Llegan como texto, sin imágenes ni código. Ves cada dirección que te piden.</p>
      <label class="checkline"><input type="checkbox" data-link-setting="enabled" ${data.enabled ? 'checked' : ''} ${data.sites.length ? '' : 'disabled'}> Ofrecer WESH Link</label>
      ${data.sites.length ? '' : '<p class="sm mut">Agrega al menos un sitio para poder activarlo.</p>'}
      <h3 class="sec">Sitios permitidos</h3>
      ${data.sites.map(site => `<div class="row"><span class="tx"><b>${esc(site)}</b><span class="sub">Incluye sus subdominios</span></span>
        <button class="btn q sm end" type="button" data-link="remove-site" data-site="${esc(site)}">Quitar</button></div>`).join('') || '<p class="sm mut">Ninguno todavía.</p>'}
      ${data.sites.length < data.maxSites ? `<form class="stack" id="link-site-form"><label for="link-site">Nuevo sitio</label>
        <input id="link-site" required maxlength="253" autocomplete="off" inputmode="url" placeholder="wikipedia.org">
        <button class="btn q" type="submit">${ic('plus')} Agregar sitio</button></form>` : ''}
      <h3 class="sec">Contactos que pueden usarlo</h3>
      ${data.contacts.map(contact => `<div class="row"><span class="tx"><b>${esc(contact.alias)}</b>
        <span class="sub">${contact.allowed ? `Puede pedir páginas · hoy ${contact.requests} pedidos, ${formatBytes(contact.bytes)}` : 'No puede pedir páginas'}</span></span>
        <button class="btn q sm end" type="button" data-link="contact" data-id="${esc(contact.fingerprint)}" data-allowed="${!contact.allowed}" aria-pressed="${contact.allowed}">${contact.allowed ? 'Quitar' : 'Permitir'}</button></div>`).join('')
        || '<p class="sm mut">Todavía no tienes contactos verificados.</p>'}
      <p class="sm mut">Cuando WESH Link se activa o se apaga, o permites o quitas a alguien mientras está activo, WESH le envía un mensaje a esa persona con los sitios y el límite diario, o avisando que ya no está disponible.</p>
      <h3 class="sec">Límites por contacto</h3>
      ${choice('requests', data.requestChoices, data.dailyRequests, 'Pedidos al día')}
      ${choice('bytes', data.byteChoices, data.dailyBytes, 'Texto al día')}
      <label class="checkline"><input type="checkbox" data-link-setting="unmetered" ${data.unmeteredOnly ? 'checked' : ''}> Solo con Wi-Fi u otra red sin costo por uso</label>
      <p class="mut sm">Los sitios ven la conexión de este teléfono. Solo se usan direcciones https de los sitios de la lista, nunca de tu red local.${allowed.length && !data.enabled ? ' Está apagado, así que nadie recibe páginas.' : ''}</p>
      <p class="sm" id="link-status" role="status">${esc(status)}</p></details>`;
  }

  async function refresh() {
    data = await bridge.state();
    render();
  }

  async function run(action, done) {
    if (busy) return;
    busy = true;
    try {
      await action();
      status = done || '';
      await refresh();
    } catch (error) {
      say(error?.message || 'No se pudo guardar.');
    } finally {
      busy = false;
    }
  }

  async function onChange(event) {
    const setting = event.target.dataset?.linkSetting;
    if (!setting || !data) return;
    const value = event.target.type === 'checkbox' ? event.target.checked : Number(event.target.value);
    const key = {enabled: 'enabled', requests: 'dailyRequests', bytes: 'dailyBytes', unmetered: 'unmeteredOnly'}[setting];
    await run(() => bridge.save({[key]: value}), setting === 'enabled' ? (value ? 'WESH Link activado.' : 'WESH Link apagado.') : 'Guardado.');
  }

  async function onClick(event) {
    const button = event.target.closest('[data-link]');
    if (!button) return;
    if (button.dataset.link === 'remove-site') await run(() => bridge.removeSite({site: button.dataset.site}), 'Sitio quitado.');
    if (button.dataset.link === 'contact') {
      const allowed = button.dataset.allowed === 'true';
      // A contact hears about it only while Link is on.
      await run(() => bridge.setContact({fingerprint: button.dataset.id, allowed, notify: data.enabled}),
        allowed ? (data.enabled ? 'Permitido. Le enviamos un mensaje con los sitios.' : 'Permitido. Recibirá el aviso cuando actives WESH Link.') : 'Quitado.');
    }
  }

  async function onSubmit(event) {
    if (event.target.id !== 'link-site-form') return;
    event.preventDefault();
    const input = event.target.querySelector('#link-site');
    await run(() => bridge.addSite({site: input.value}), 'Sitio agregado.');
  }

  return {
    async mount(element) {
      target = element;
      target.onchange = onChange;
      target.onclick = onClick;
      target.onsubmit = onSubmit;
      target.ontoggle = null;
      target.addEventListener('toggle', event => { if (event.target.id === 'link-details') open = event.target.open; }, true);
      await refresh().catch(() => { target.innerHTML = ''; });
    },
    unmount() {
      if (target) target.onchange = target.onclick = target.onsubmit = null;
      target = null;
    }
  };
}
