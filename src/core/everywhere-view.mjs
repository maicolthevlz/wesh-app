import {MAX_NOTE_BYTES, noteBytes, noteTitle, ownDevicesLine} from './everywhere-model.mjs';

// WESH Everywhere, under Tú: which verified contacts are this person's other devices, notes kept in
// step with them, and the clipboard sent on an explicit tap.

export function createEverywhereView(bridge) {
  let target = null, data = null, status = '', busy = false, open = false, editing = '', onToggle = null;

  function render() {
    if (!target) return;
    const devices = data?.devices || [];
    const notes = data?.notes || [];
    const own = devices.filter(device => device.own && !device.blocked);
    const current = notes.find(note => note.id === editing);
    target.innerHTML = `<details ${open ? 'open' : ''}><summary class="sec">Mis dispositivos y notas</summary>
      <p class="mut sm">Si tienes WESH en otro teléfono o tablet, verifícalo como a cualquier contacto y márcalo aquí como tuyo. Hazlo en los dos. Tus notas se mantienen iguales en ambos y puedes enviarte archivos desde su chat.</p>
      <p class="sm">${esc(ownDevicesLine(devices))}</p>
      ${devices.length ? `<div class="stack">${devices.map(device => `<label class="checkline"><input type="checkbox" data-every="own" data-fingerprint="${esc(device.fingerprint)}" ${device.own ? 'checked' : ''} ${device.blocked ? 'disabled' : ''}> ${esc(device.alias)} es mi dispositivo</label>`).join('')}</div>`
        : '<p class="mut sm">No tienes contactos verificados todavía.</p>'}
      ${own.length ? `<p class="mut sm">El portapapeles solo se lee cuando tocas el botón, y solo se envía al dispositivo que elijas.</p>
        <div class="row">${own.map(device => `<button class="btn q" type="button" data-every="clip" data-fingerprint="${esc(device.fingerprint)}" ${busy ? 'disabled' : ''}>Enviar portapapeles a ${esc(device.alias)}</button>`).join('')}</div>` : ''}
      <h3 class="sec">Notas</h3>
      <form id="every-note" class="stack">
        <label class="sm" for="every-text">${current ? 'Editar nota' : 'Nueva nota'}</label>
        <textarea id="every-text" rows="4" maxlength="3800" required>${esc(current?.text || '')}</textarea>
        <div class="row"><button class="btn p" type="submit" ${busy ? 'disabled' : ''}>${current ? 'Guardar cambios' : 'Guardar nota'}</button>
        ${current ? '<button class="btn q" type="button" data-every="cancel">Cancelar</button>' : ''}</div>
      </form>
      ${notes.length ? `<div class="stack">${notes.map(note => `<div class="row"><span class="tx">${esc(noteTitle(note.text))}</span>
        <button class="btn q sm" type="button" data-every="edit" data-id="${esc(note.id)}">Editar</button>
        <button class="btn d sm" type="button" data-every="remove" data-id="${esc(note.id)}">Borrar</button></div>`).join('')}</div>`
        : '<p class="mut sm">Todavía no tienes notas.</p>'}
      <p class="sm" role="status">${esc(status)}</p></details>`;
  }

  async function refresh() {
    data = await bridge.state();
    render();
  }

  async function run(work) {
    if (busy) return;
    busy = true; render();
    try { status = await work(); }
    catch (error) { status = error?.message || 'No se pudo completar.'; }
    finally { busy = false; await refresh().catch(() => render()); }
  }

  return {
    async mount(element) {
      target = element;
      target.onsubmit = event => {
        event.preventDefault();
        if (event.target.id !== 'every-note') return;
        const text = event.target.querySelector('#every-text').value;
        if (!text.trim()) { status = 'La nota está vacía.'; render(); return; }
        if (noteBytes(text) > MAX_NOTE_BYTES) { status = 'La nota es demasiado larga.'; render(); return; }
        run(async () => {
          await bridge.saveNote({id: editing || undefined, text});
          editing = '';
          return 'Nota guardada.';
        });
      };
      target.onclick = event => {
        const button = event.target.closest('[data-every]');
        if (!button) return;
        const kind = button.dataset.every;
        if (kind === 'edit') { editing = button.dataset.id; render(); target.querySelector('#every-text')?.focus(); }
        if (kind === 'cancel') { editing = ''; render(); }
        if (kind === 'remove' && confirm('¿Borrar esta nota? También se borrará en tus otros dispositivos.')) {
          run(async () => { await bridge.removeNote({id: button.dataset.id}); if (editing === button.dataset.id) editing = ''; return 'Nota borrada.'; });
        }
        if (kind === 'clip') run(async () => { await bridge.sendClipboard({fingerprint: button.dataset.fingerprint}); return 'Portapapeles enviado.'; });
      };
      target.onchange = event => {
        if (event.target.dataset?.every !== 'own') return;
        const own = event.target.checked;
        run(async () => {
          const result = await bridge.setOwn({fingerprint: event.target.dataset.fingerprint, own});
          return own ? `Marcado como tu dispositivo. Se le enviaron ${result?.sent || 0} notas.` : 'Ya no se tratará como tu dispositivo.';
        });
      };
      onToggle = event => {
        open = event.target.open;
        if (open) refresh().catch(() => {});
      };
      target.addEventListener('toggle', onToggle, true);
      render();
    },
    unmount() {
      if (target) { target.onsubmit = target.onclick = target.onchange = null; target.removeEventListener('toggle', onToggle, true); }
      target = null;
    }
  };
}
