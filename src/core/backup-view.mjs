import {passphraseProblem, summaryLine, restoredLine} from './backup-model.mjs';

// WESH Everywhere, under Tú: an encrypted backup the person saves where they choose, and the way
// back. The passphrase never leaves the phone and WESH can't recover it.

export function createBackupView(bridge) {
  let target = null, summary = null, status = '', busy = false, open = false, onToggle = null;

  function render() {
    if (!target) return;
    target.innerHTML = `<details ${open ? 'open' : ''}><summary class="sec">Copia de seguridad cifrada</summary>
      <p class="mut sm">Guarda tus contactos, el texto de tus chats individuales y tus notas en un archivo cifrado con una frase que solo tú sabes. Tú eliges dónde se guarda; WESH no lo sube a ningún lado.</p>
      <p class="mut sm">No incluye archivos, notas de voz, grupos, zonas ni mensajes temporales. Tus claves privadas nunca salen del teléfono, así que en un teléfono nuevo tendrás que verificar otra vez a cada contacto. Si olvidas la frase, nadie puede abrir la copia.</p>
      <p class="sm">${esc(summaryLine(summary))}</p>
      <form id="backup-create" class="stack">
        <label class="sm" for="backup-pass">Frase de la copia</label>
        <input id="backup-pass" type="password" autocomplete="new-password" minlength="12" maxlength="256" required>
        <label class="sm" for="backup-repeat">Repite la frase</label>
        <input id="backup-repeat" type="password" autocomplete="new-password" minlength="12" maxlength="256" required>
        <button class="btn p" type="submit" ${busy ? 'disabled' : ''}>Crear copia</button>
      </form>
      <form id="backup-restore" class="stack">
        <label class="sm" for="backup-open">Frase de una copia que ya tienes</label>
        <input id="backup-open" type="password" autocomplete="current-password" maxlength="256" required>
        <button class="btn q" type="submit" ${busy ? 'disabled' : ''}>Restaurar copia</button>
      </form>
      <p class="sm" id="backup-status" role="status">${esc(status)}</p></details>`;
  }

  async function run(work) {
    if (busy) return;
    busy = true; render();
    try { status = await work(); }
    catch (error) { status = error?.message || 'No se pudo completar.'; }
    finally { busy = false; render(); }
  }

  return {
    async mount(element) {
      target = element;
      target.onsubmit = event => {
        event.preventDefault();
        const form = event.target;
        if (form.id === 'backup-create') {
          const pass = form.querySelector('#backup-pass').value;
          const problem = passphraseProblem(pass, form.querySelector('#backup-repeat').value);
          if (problem) { status = problem; render(); return; }
          run(async () => {
            const result = await bridge.create({passphrase: pass});
            return result?.saved ? 'Copia guardada. Guarda la frase en un lugar seguro.' : 'No se guardó ninguna copia.';
          });
        }
        if (form.id === 'backup-restore') {
          const pass = form.querySelector('#backup-open').value;
          if (!pass) return;
          run(async () => restoredLine(await bridge.restore({passphrase: pass})));
        }
      };
      // toggle doesn't bubble, so listen while capturing.
      onToggle = event => {
        open = event.target.open;
        if (open && !summary) bridge.summary().then(value => { summary = value; render(); }).catch(() => {});
      };
      target.addEventListener('toggle', onToggle, true);
      render();
    },
    unmount() {
      if (target) { target.onsubmit = null; target.removeEventListener('toggle', onToggle, true); }
      target = null;
    }
  };
}
