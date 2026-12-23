(() => {
  'use strict';
  const config = window.WESH_LEGAL || {};
  const form = document.querySelector('#delete-form');
  const fields = document.querySelector('#delete-fields');
  const emailField = document.querySelector('#email');
  const passwordField = document.querySelector('#password');
  const confirmation = document.querySelector('#confirm');
  const status = document.querySelector('#delete-status');
  const recoverForm = document.querySelector('#recover-form');
  const recoverFields = document.querySelector('#recover-fields');
  const recoverEmail = document.querySelector('#recover-email');
  const resetForm = document.querySelector('#reset-form');
  const resetFields = document.querySelector('#reset-fields');
  const resetEmail = document.querySelector('#reset-email');
  const resetCode = document.querySelector('#reset-code');
  const resetPassword = document.querySelector('#reset-password');
  const recoverStatus = document.querySelector('#recover-status');
  const unavailable = 'El servicio de eliminación aún no está configurado. / The deletion service is not configured yet.';
  let busy = false;
  let deleted = false;

  function projectOrigin() {
    try {
      const uri = new URL(config.neonApiUrl);
      if (uri.protocol !== 'https:' || uri.username || uri.password ||
          uri.pathname !== '/' || uri.search || uri.hash) return null;
      return uri.origin;
    } catch {
      return null;
    }
  }

  const origin = projectOrigin();
  const available = config.approvedForPublication === true && window.isSecureContext &&
    origin && /\.compute\.[a-z0-9-]+\.[a-z0-9-]+\.aws\.neon\.tech$/.test(new URL(origin).hostname);

  async function request(path, body, bearer, timeoutMs, method = 'POST') {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    const headers = {
      'Content-Type': 'application/json'
    };
    if (bearer) headers['Authorization'] = 'Bearer ' + bearer;
    try {
      const result = await fetch(origin + path, {
        method,
        headers,
        body: JSON.stringify(body),
        cache: 'no-store',
        credentials: 'omit',
        redirect: 'error',
        referrerPolicy: 'no-referrer',
        signal: controller.signal
      });
      const response = await result.json().catch(() => null);
      return { ok: result.ok, status: result.status, response };
    } finally {
      clearTimeout(timer);
    }
  }

  function validToken(token) {
    return typeof token === 'string' && token.length > 0 && token.length <= 8192 && !/\s/.test(token);
  }

  function setBusy(value) {
    busy = value;
    fields.disabled = recoverFields.disabled = resetFields.disabled = value || deleted || !available;
  }

  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    if (!available || busy || deleted || !form.reportValidity() || !confirmation.checked) return;
    setBusy(true);
    const email = emailField.value.trim();
    let password = passwordField.value;
    let accessToken;
    passwordField.value = '';
    status.textContent = 'Verificando cuenta… / Verifying account…';
    try {
      const login = await request('/auth/login', { email, password }, null, 20_000);
      const token = login.response?.session;
      if (!login.ok || !validToken(token)) {
        status.textContent = 'No fue posible autenticar la cuenta. Comprueba los datos o inténtalo más tarde. / Unable to authenticate the account. Check your details or try later.';
        return;
      }
      accessToken = token;
      status.textContent = 'Eliminando cuenta y datos… / Deleting account and data…';
      const result = await request('/delete-account', { password }, accessToken, 60_000);
      if (!result.ok || result.response?.deleted !== true) {
        status.textContent = 'No se pudo confirmar el borrado. Inténtalo nuevamente o contacta con privacidad. / Deletion could not be confirmed. Try again or contact privacy support.';
        return;
      }
      deleted = true;
      form.reset();
      recoverForm.reset();
      resetForm.reset();
      recoverStatus.textContent = '';
      status.textContent = 'Cuenta eliminada correctamente. / Account deleted successfully.';
    } catch {
      status.textContent = 'No se pudo confirmar la operación. Comprueba tu conexión y el estado de tu cuenta antes de repetirla. / The operation could not be confirmed. Check your connection and account status before retrying.';
    } finally {
      // Credentials and access token are never persisted or placed in a URL.
      if (accessToken && !deleted) {
        try { await request('/logout', {}, accessToken, 3000); } catch {}
      }
      accessToken = undefined;
      password = '';
      confirmation.checked = false;
      setBusy(false);
    }
  });
  recoverForm.addEventListener('submit', async event => {
    event.preventDefault();
    if (!available || busy || deleted || !recoverForm.reportValidity()) return;
    setBusy(true);
    const email = recoverEmail.value.trim();
    recoverStatus.textContent = 'Solicitando código… / Requesting code…';
    try {
      const result = await request('/auth/recovery', { email }, null, 20_000);
      if (!result.ok) throw new Error('Recovery request failed');
      resetEmail.value = email;
      recoverStatus.textContent = 'Si la cuenta existe, recibirás un código. / If the account exists, you will receive a code.';
    } catch {
      recoverStatus.textContent = 'No se pudo confirmar la solicitud. Inténtalo más tarde o contacta con privacidad. / Unable to confirm the request. Try later or contact privacy support.';
    } finally {
      setBusy(false);
    }
  });

  resetForm.addEventListener('submit', async event => {
    event.preventDefault();
    if (!available || busy || deleted || !resetForm.reportValidity()) return;
    setBusy(true);
    const email = resetEmail.value.trim();
    let token = resetCode.value;
    let password = resetPassword.value;
    let accessToken;
    resetCode.value = '';
    resetPassword.value = '';
    recoverStatus.textContent = 'Verificando código… / Verifying code…';
    try {
      if (!/^[0-9]{6,10}$/.test(token) || password.length < 12) throw new Error('Invalid recovery input');
      const updated = await request('/auth/reset', { email, code:token, password }, null, 20_000);
      if (!updated.ok) throw new Error('Password update failed');
      emailField.value = email;
      recoverStatus.textContent = 'Contraseña actualizada. Utiliza el formulario de eliminación para continuar. / Password updated. Use the deletion form to continue.';
    } catch {
      recoverStatus.textContent = 'No se pudo confirmar el cambio. Comprueba el código o solicita asistencia. / Unable to confirm the change. Check the code or request assistance.';
    } finally {
      if (accessToken) {
        try { await request('/logout', {}, accessToken, 3000); } catch {}
      }
      accessToken = undefined;
      token = '';
      password = '';
      setBusy(false);
    }
  });
  setBusy(false);
  status.textContent = available
    ? 'Autentícate para confirmar la eliminación. / Authenticate to confirm deletion.'
    : unavailable;
})();
