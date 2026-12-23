import {POWER_CHOICES, batteryLine, powerLine, stationNote} from './power-model.mjs';

// Energía, under Tú: one of three plain preferences, and two choices that need prior consent,
// WESH Zero for a critical battery and Station for an old phone on a charger.

export function createPowerView(bridge) {
  let target = null, data = null, status = '', busy = false;

  function render() {
    if (!target || !data) return;
    target.innerHTML = `<h2 class="sec">Energía</h2>
      <div class="seg" role="radiogroup" aria-label="Preferencia de energía">${POWER_CHOICES.map(choice =>
        `<button class="btn ${data.preference === choice.id ? 'p' : 'q'}" type="button" role="radio" aria-checked="${data.preference === choice.id}" data-power="preference" data-value="${choice.id}">${choice.label}</button>`).join('')}</div>
      <p class="mut sm">${esc(POWER_CHOICES.find(choice => choice.id === data.preference)?.note || '')}</p>
      <p class="sm" role="status">${esc(powerLine(data))}${batteryLine(data) ? ` ${esc(batteryLine(data))}.` : ''}</p>
      <label class="checkline"><input type="checkbox" data-power="zero" ${data.zero ? 'checked' : ''}> Usar WESH Zero con batería crítica</label>
      <p class="mut sm">Con 10 % o menos y sin cargador, WESH deja de buscar personas salvo que tengas mensajes por enviar, y cierra las conexiones que no se usan.</p>
      <label class="checkline"><input type="checkbox" data-power="station" ${data.station ? 'checked' : ''}> Usar este teléfono como estación</label>
      <p class="mut sm">Pensado para un teléfono viejo que queda conectado al cargador: mientras carga, mantiene la máxima conectividad con tus contactos de Siempre conectado y entrega los mensajes en cuanto los encuentra. Sin cargador vuelve a tu preferencia. ${esc(stationNote(data))}</p>
      <p class="sm" id="power-status" role="status">${esc(status)}</p>`;
  }

  async function refresh() {
    data = await bridge.state();
    render();
  }

  async function save(change, done) {
    if (busy) return;
    busy = true;
    try {
      await bridge.save(change);
      status = done;
    } catch (error) {
      status = error?.message || 'No se pudo guardar.';
    } finally {
      busy = false;
      await refresh().catch(() => render());
    }
  }

  return {
    async mount(element) {
      target = element;
      target.onclick = event => {
        const button = event.target.closest('[data-power="preference"]');
        if (button) save({preference: button.dataset.value}, 'Guardado.');
      };
      target.onchange = event => {
        const kind = event.target.dataset?.power;
        if (kind === 'zero') save({zero: event.target.checked}, event.target.checked ? 'WESH Zero activado.' : 'WESH Zero desactivado.');
        if (kind === 'station') save({station: event.target.checked}, event.target.checked ? 'Este teléfono será estación mientras cargue.' : 'Ya no es estación.');
      };
      await refresh().catch(() => { target.innerHTML = ''; });
    },
    unmount() {
      if (target) target.onclick = target.onchange = null;
      target = null;
    }
  };
}
