import {DEFAULT_ALIAS, HOW_LINES, ONBOARDING_KEY, VISIBILITY_KEY, nextStep, onboardingSteps, permissionLine, previousStep, readVisibility, stepLabel} from './onboarding-model.mjs';
import {normalizeAlias} from './profile.mjs';

// The first-run flow over the whole screen. It never asks for an account; camera, microphone and
// files are asked for later, only when the person uses them. Relaying for others is not offered.

export function createOnboardingView({profileStore, chatBridge, bleBridge, canBeVisible, logo, onDone}) {
  let root = null, step = 'welcome', steps = [], alias = '', error = '', busy = false;
  let nearby = 'prompt', notifications = 'prompt', alwaysOn = {supported: false};
  let visibility = 'nearby', keepContacts = false;

  function screen() {
    switch (step) {
      case 'welcome': return `<div class="ob-hero">${logo}</div>
        <h1 id="ob-title">Bienvenido a WESH</h1>
        <p>Habla con las personas que tienes cerca, con internet o sin él.</p>
        <p class="mut sm">No necesitas cuenta ni número de teléfono.</p>
        <button class="btn p full" type="button" data-ob="next">Empezar</button>`;
      case 'alias': return `<h1 id="ob-title">¿Cómo te llamas en WESH?</h1>
        <p class="mut">Así te verán las personas cerca. Puedes cambiarlo cuando quieras en Tú.</p>
        <form class="stack" data-ob-form="alias"><label for="ob-alias">Alias</label>
        <input type="text" id="ob-alias" required maxlength="18" autocomplete="nickname" value="${esc(alias)}">
        <p class="sm cor" role="alert">${esc(error)}</p>
        <button class="btn p full" type="submit" ${busy ? 'disabled' : ''}>Seguir</button></form>`;
      case 'how': return `<h1 id="ob-title">Así funciona</h1>
        <ul class="ob-list">${HOW_LINES.map(line => `<li>${esc(line)}</li>`).join('')}</ul>
        <button class="btn p full" type="button" data-ob="next">Entendido</button>`;
      case 'permissions': return `<h1 id="ob-title">Permisos</h1>
        <p class="mut">Puedes seguir sin ellos. Cámara, micrófono y archivos se piden solo cuando los uses.</p>
        ${bleBridge?.requestNearby ? permissionRow('nearby', 'Dispositivos cercanos', nearby) : ''}
        ${chatBridge?.enableNotifications ? permissionRow('notifications', 'Avisos de mensajes', notifications) : ''}
        <button class="btn p full" type="button" data-ob="next">Seguir</button>`;
      case 'visibility': return `<h1 id="ob-title">¿Quién puede encontrarte?</h1>
        ${canBeVisible ? `<div class="stack" role="radiogroup" aria-label="Visibilidad">
          ${choice('nearby', 'Personas cerca', 'Mientras WESH está en pantalla, quien esté cerca puede pedirte que compares un código para agregarte.')}
          ${choice('contacts', 'Solo mis contactos', 'Nadie nuevo puede pedirte que lo agregues. Tus contactos te siguen encontrando.')}</div>` : ''}
        ${alwaysOn.supported ? `<label class="checkline ob-check"><input type="checkbox" data-ob="always" ${keepContacts ? 'checked' : ''}> Mantener a mis contactos al alcance con WESH cerrada</label>
          <p class="mut sm">Siempre conectado deja un aviso fijo en Android y usa algo más de batería. Puedes pausarlo en Tú.</p>` : ''}
        <p class="sm cor" role="alert">${esc(error)}</p>
        <button class="btn p full" type="button" data-ob="finish" ${busy ? 'disabled' : ''}>Ir al radar</button>`;
      default: return '';
    }
  }

  function permissionRow(kind, title, value) {
    return `<div class="row ob-perm"><div class="tx"><b>${title}</b><span class="mut sm">${esc(permissionLine(kind, value))}</span></div>
      ${value === 'granted' ? `<span class="ob-ok" aria-label="Permitido">${ic('ok')}</span>`
        : `<button class="btn q" type="button" data-ob-permit="${kind}" ${busy ? 'disabled' : ''}>Permitir</button>`}</div>`;
  }

  function choice(value, title, note) {
    return `<button type="button" class="ob-choice" role="radio" aria-checked="${visibility === value}" data-ob-visible="${value}">
      <b>${title}</b><span class="mut sm">${note}</span></button>`;
  }

  function render() {
    if (!root) return;
    const back = previousStep(step, steps);
    root.innerHTML = `<div class="ob-card" role="dialog" aria-modal="true" aria-labelledby="ob-title">
      <div class="ob-top">${back ? `<button class="ico" type="button" data-ob="back" aria-label="Atrás">${ic('back')}</button>` : '<span></span>'}
      <span class="mut sm">${stepLabel(step, steps)}</span></div>
      <div class="ob-dots" aria-hidden="true">${steps.map(name => `<i class="${name === step ? 'on' : steps.indexOf(name) < steps.indexOf(step) ? 'done' : ''}"></i>`).join('')}</div>
      <div class="ob-body stack">${screen()}</div></div>`;
    const focus = root.querySelector('#ob-alias') || root.querySelector('h1');
    if (focus) { if (focus.tagName === 'H1') focus.tabIndex = -1; focus.focus(); }
  }

  function go(next) {
    error = '';
    if (next === 'radar') return finish();
    step = next;
    if (navigator.vibrate) navigator.vibrate(6);
    render();
  }

  async function finish() {
    try { localStorage.setItem(VISIBILITY_KEY, visibility); localStorage.setItem(ONBOARDING_KEY, 'done'); } catch {}
    root?.remove();
    root = null;
    onDone({visibility});
  }

  async function onClick(event) {
    const action = event.target.closest('[data-ob]')?.dataset.ob;
    if (action === 'next') return go(nextStep(step, steps));
    if (action === 'back') return go(previousStep(step, steps));
    if (action === 'always') { keepContacts = event.target.checked; return; }
    const visible = event.target.closest('[data-ob-visible]');
    if (visible) { visibility = readVisibility(visible.dataset.obVisible); return render(); }
    const permit = event.target.closest('[data-ob-permit]')?.dataset.obPermit;
    if (permit && !busy) {
      busy = true; render();
      try {
        if (permit === 'nearby') nearby = (await bleBridge.requestNearby()).state || 'denied';
        else notifications = (await chatBridge.enableNotifications()).state || 'denied';
      } catch {
        if (permit === 'nearby') nearby = 'denied'; else notifications = 'denied';
      }
      busy = false; render();
      return;
    }
    if (action === 'finish' && !busy) {
      if (alwaysOn.supported) {
        busy = true; render();
        try { await chatBridge.setAlwaysOnEnabled({enabled: keepContacts}); } catch {
          busy = false; error = 'No se pudo guardar Siempre conectado. Inténtalo otra vez.'; render(); return;
        }
        busy = false;
      }
      finish();
    }
  }

  async function onSubmit(event) {
    if (!event.target.matches('[data-ob-form="alias"]')) return;
    event.preventDefault();
    if (busy) return;
    alias = root.querySelector('#ob-alias').value;
    try { normalizeAlias(alias); } catch (problem) { error = problem.message; return render(); }
    busy = true; render();
    try {
      await (await profileStore).setAlias({alias: normalizeAlias(alias)});
      busy = false;
      go(nextStep(step, steps));
    } catch (problem) {
      busy = false; error = problem.message || 'No se pudo guardar el alias.'; render();
    }
  }

  return {
    async open(profile) {
      alias = profile?.alias && profile.alias !== DEFAULT_ALIAS ? profile.alias : '';
      try { alwaysOn = chatBridge?.getAlwaysOn ? await chatBridge.getAlwaysOn() : {supported: false}; } catch { alwaysOn = {supported: false}; }
      try { if (chatBridge?.notificationState) notifications = (await chatBridge.notificationState()).state || 'prompt'; } catch {}
      steps = onboardingSteps({nearby: !!bleBridge?.requestNearby, notifications: !!chatBridge?.enableNotifications,
        visibility: canBeVisible, alwaysOn: !!alwaysOn.supported});
      step = steps[0];
      root = document.createElement('div');
      root.className = 'onboard';
      root.addEventListener('click', onClick);
      root.addEventListener('submit', onSubmit);
      document.body.append(root);
      render();
    }
  };
}
