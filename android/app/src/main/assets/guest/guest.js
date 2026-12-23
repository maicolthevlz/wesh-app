'use strict';
// WESH guest portal. Text from the room is always inserted as text, never as HTML.
(() => {
  const app = document.getElementById('app');
  const status = document.getElementById('status');
  let state = null, socket = null, timer = 0, version = -1;
  const say = text => { status.textContent = text || ''; };
  const el = (tag, props = {}, ...children) => {
    const node = document.createElement(tag);
    for (const [key, value] of Object.entries(props)) {
      if (key === 'class') node.className = value;
      else if (key === 'style') node.style.cssText = value; // CSSOM, allowed by the portal's CSP
      else if (key.startsWith('on')) node.addEventListener(key.slice(2), value);
      else if (value === true) node.setAttribute(key, '');
      else if (value !== false && value != null) node.setAttribute(key, value);
    }
    for (const child of children.flat()) if (child != null) node.append(child.nodeType ? child : String(child));
    return node;
  };
  const time = value => new Date(value).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'});
  const size = bytes => bytes < 1024 ? `${bytes} B` : bytes < 1048576 ? `${Math.round(bytes / 1024)} KB` : `${(bytes / 1048576).toFixed(1)} MB`;

  async function post(path, data) {
    const response = await fetch(path, {method: 'POST', credentials: 'same-origin',
      headers: {'Content-Type': 'application/x-www-form-urlencoded'}, body: new URLSearchParams(data)});
    const body = await response.json().catch(() => ({}));
    if (!response.ok) { if (response.status === 401) showJoin(); throw new Error(body.error || 'No se pudo enviar.'); }
    return body;
  }

  async function load() {
    const response = await fetch('/api/state', {credentials: 'same-origin'});
    if (response.status === 401) return showJoin();
    if (response.status === 410) { stopLive(); app.replaceChildren(el('div', {class: 'card'}, el('h1', {}, 'La sala terminó'), el('p', {class: 'mut'}, 'Gracias por participar.'))); return; }
    if (!response.ok) throw new Error('No se pudo cargar la sala.');
    state = await response.json();
    version = state.version;
    paint();
    live();
  }

  function showJoin() {
    stopLive();
    const form = el('form', {class: 'card', onsubmit: async event => {
      event.preventDefault();
      const button = form.querySelector('button');
      button.disabled = true;
      try { await post('/api/join', {name: form.querySelector('#name').value.trim(), pin: form.querySelector('#pin').value.trim()}); say(''); await load(); }
      catch (error) { say(error.message); button.disabled = false; }
    }},
      el('h1', {}, 'Entrar a la sala'),
      el('label', {for: 'name'}, 'Tu nombre'), el('input', {id: 'name', name: 'name', maxlength: 40, required: true, autocomplete: 'nickname'}),
      el('label', {for: 'pin'}, 'Código de 6 dígitos que muestra quien abrió la sala'),
      el('input', {id: 'pin', name: 'pin', inputmode: 'numeric', pattern: '[0-9]{6}', maxlength: 6, required: true, autocomplete: 'off'}),
      el('button', {type: 'submit'}, 'Entrar'));
    app.replaceChildren(form);
  }

  function paint() {
    const active = document.activeElement;
    const keep = active && active.id && active.value != null ? {id: active.id, value: active.value} : null;
    document.getElementById('room').textContent = state.room;
    document.getElementById('you').textContent = state.you;
    const parts = [];
    if (state.announcements.length) parts.push(el('section', {class: 'card'}, el('h2', {}, 'Anuncios'),
      state.announcements.map(item => el('p', {}, item.text, el('br'), el('span', {class: 'mut'}, time(item.time))))));
    for (const poll of state.polls) {
      const total = poll.votes.reduce((a, b) => a + b, 0);
      parts.push(el('section', {class: 'card'}, el('h2', {}, poll.question),
        el('p', {class: 'mut'}, poll.closed ? 'Encuesta cerrada' : 'Toca una opción para votar. Quien abrió la sala ve los totales.'),
        poll.options.map((option, index) => el('div', {},
          el('button', {class: 'q', type: 'button', 'aria-pressed': String(poll.mine === index), disabled: poll.closed,
            onclick: () => post('/api/vote', {poll: poll.id, option: index}).then(load).catch(error => say(error.message))},
            `${option} · ${poll.votes[index]}`),
          el('div', {class: 'bar'}, el('i', {style: `width:${total ? Math.round(poll.votes[index] * 100 / total) : 0}%`}))))));
    }
    for (const form of state.forms) {
      const node = el('form', {class: 'card', onsubmit: event => {
        event.preventDefault();
        const data = {form: form.id};
        form.questions.forEach((_, index) => { data[`a${index}`] = node.elements[`a${index}`].value; });
        post('/api/form', data).then(() => { say('Respuesta enviada.'); return load(); }).catch(error => say(error.message));
      }}, el('h2', {}, form.title), form.answered ? el('p', {class: 'mut'}, 'Ya respondiste. Puedes enviar de nuevo para cambiar tus respuestas.') : null,
        form.questions.map((question, index) => [el('label', {for: `f-${form.id}-${index}`}, question),
          el('input', {id: `f-${form.id}-${index}`, name: `a${index}`, maxlength: 500})]),
        el('button', {type: 'submit'}, 'Enviar'));
      parts.push(node);
    }
    if (state.files.length) parts.push(el('section', {class: 'card'}, el('h2', {}, 'Archivos'),
      el('p', {class: 'mut'}, 'Se descargan a tu teléfono. Ábrelos solo si confías en quien los compartió.'),
      state.files.map(file => el('a', {href: `/api/file?id=${encodeURIComponent(file.id)}`, download: file.name}, `${file.name} · ${size(file.size)}`))));
    const list = el('div', {class: 'msgs'}, state.messages.length ? state.messages.map(message => el('div', {class: message.host ? 'msg h' : 'msg'},
      el('b', {}, message.author), ' ', el('span', {class: 'mut'}, time(message.time)), el('br'), message.text)) : el('p', {class: 'mut'}, 'Todavía no hay mensajes.'));
    const chat = el('form', {class: 'card', onsubmit: event => {
      event.preventDefault();
      const input = chat.querySelector('input');
      const text = input.value.trim();
      if (!text) return;
      post('/api/message', {text}).then(() => { input.value = ''; return load(); }).catch(error => say(error.message));
    }}, el('h2', {}, 'Chat de la sala'), list,
      el('div', {class: 'row'}, el('input', {id: 'chat-text', maxlength: 500, placeholder: 'Escribe a la sala', 'aria-label': 'Mensaje'}), el('button', {type: 'submit'}, 'Enviar')));
    parts.push(chat);
    parts.push(el('button', {class: 'q', type: 'button', onclick: () => post('/api/leave', {}).then(showJoin).catch(() => showJoin())}, 'Salir de la sala'));
    app.replaceChildren(...parts);
    list.scrollTop = list.scrollHeight;
    if (keep) { const node = document.getElementById(keep.id); if (node) { node.value = keep.value; node.focus(); } }
  }

  function live() {
    if (socket || timer) return;
    try {
      socket = new WebSocket(`ws://${location.host}/api/live`);
      socket.onmessage = event => { try { if (JSON.parse(event.data).version !== version) load().catch(() => {}); } catch {} };
      socket.onclose = () => { socket = null; if (!timer) timer = setInterval(() => load().catch(() => {}), 5000); };
    } catch { timer = setInterval(() => load().catch(() => {}), 5000); }
  }

  function stopLive() {
    if (socket) { socket.onclose = null; socket.close(); socket = null; }
    clearInterval(timer); timer = 0;
  }

  load().catch(error => { say(error.message); showJoin(); });
})();
