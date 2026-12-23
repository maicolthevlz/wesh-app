(() => {
  'use strict';
  const config = window.WESH_LEGAL || {};
  const name = String(config.controllerName || '').trim();
  const address = String(config.controllerAddress || '').trim();
  const phone = String(config.controllerPhone || '').trim();
  const email = String(config.contactEmail || '').trim();
  const validEmail = /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email);
  const confirmed = config.approvedForPublication === true && name && address && phone && validEmail;
  for (const element of document.querySelectorAll('[data-publication-gate]')) element.hidden = !!confirmed;
  for (const element of document.querySelectorAll('[data-controller]')) {
    element.textContent = name && address && phone ? [name, address, phone].join(' · ') : 'Pendiente de confirmación / To be confirmed';
  }
  for (const element of document.querySelectorAll('[data-contact]')) {
    element.textContent = validEmail ? email : 'Contacto pendiente / Contact to be confirmed';
    if (element instanceof HTMLAnchorElement && validEmail) element.href = 'mailto:' + email;
  }
})();
