(() => {
  'use strict';

  const state = {
    cameras: [],
    selectedId: null,
    baseUrl: null,
    streamCameraId: null,
    streamEnabled: false,
    pollTimer: null,
    formMessageTimer: null,
  };

  const $ = (id) => document.getElementById(id);

  const els = {
    bootScreen: $('boot-screen'),
    bootDisplay: $('boot-display'),
    loginView: $('login-view'),
    loginForm: $('login-form'),
    loginButton: $('login-button'),
    accessKey: $('access-key'),
    loginError: $('login-error'),
    appView: $('app-view'),
    logoutButton: $('logout-button'),
    serverAddress: $('server-address'),
    cameraCount: $('camera-count'),
    cameraList: $('camera-list'),
    emptyState: $('empty-state'),
    cameraView: $('camera-view'),
    cameraTitle: $('camera-title'),
    cameraMeta: $('camera-meta'),
    liveBadge: $('live-badge'),
    stream: $('stream'),
    screenMessage: $('screen-message'),
    cameraUrl: $('camera-url'),
    copyUrl: $('copy-url'),
    settingsForm: $('settings-form'),
    saveButton: $('save-button'),
    formMessage: $('form-message'),
    fields: {
      name: $('field-name'),
      yaw: $('field-yaw'),
      pitch: $('field-pitch'),
      fov: $('field-fov'),
      viewDistance: $('field-view'),
      width: $('field-width'),
      height: $('field-height'),
      fps: $('field-fps'),
      enabled: $('field-enabled'),
    },
  };

  const ACCESS_KEY_HELP = 'Enter the 16-digit access key from config/cctv-logger.json.';

  class AuthError extends Error {}

  // -------------------------------------------------------------------
  // Boot intro: Foxen Studio ASCII, glitch, then FOXEN STUDIO.
  // -------------------------------------------------------------------

  function playBootIntro() {
    const screen = els.bootScreen;
    const display = els.bootDisplay;
    if (!screen || !display) {
      return;
    }
    const reduceMotion = window.matchMedia
      && window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    if (reduceMotion) {
      screen.remove();
      return;
    }

    const fox = display.textContent.replace(/^\n+/, '').replace(/\s+$/, '');
    const noise = '01XØ#_$@%.- ';
    display.textContent = fox;

    window.setTimeout(() => {
      let ticks = 0;
      const glitch = window.setInterval(() => {
        if (ticks < 6) {
          display.textContent = fox.split('').map((char) => {
            if (char === ' ' || char === '\n') {
              return char;
            }
            return Math.random() < 0.5 ? noise[Math.floor(Math.random() * noise.length)] : char;
          }).join('');
          display.style.color = Math.random() < 0.5 ? '#00ff41' : 'rgba(255, 255, 255, 0.4)';
          ticks++;
          return;
        }
        window.clearInterval(glitch);
        display.textContent = 'FOXEN STUDIO';
        display.classList.add('title');
        window.setTimeout(() => {
          screen.classList.add('done');
          window.setTimeout(() => screen.remove(), 450);
        }, 650);
      }, 40);
    }, 700);
  }

  async function api(path, options = {}) {
    const init = {
      method: options.method || 'GET',
      credentials: 'same-origin',
      cache: 'no-store',
      headers: {},
    };
    if (options.body !== undefined) {
      init.headers['Content-Type'] = 'application/json';
      init.body = JSON.stringify(options.body);
    }

    let response;
    try {
      response = await fetch(path, init);
    } catch (error) {
      throw new Error('Cannot reach the Minecraft server. Check that it is running and on the same network.');
    }

    let data = null;
    const contentType = response.headers.get('content-type') || '';
    if (contentType.includes('application/json')) {
      try {
        data = await response.json();
      } catch (error) {
        data = null;
      }
    }

    if (response.status === 401) {
      throw new AuthError((data && data.error) || 'Sign in required.');
    }
    if (!response.ok) {
      throw new Error((data && data.error) || `Request failed (${response.status}).`);
    }
    return data;
  }

  function showLogin(message) {
    stopStream();
    stopPolling();
    state.selectedId = null;
    els.appView.classList.add('hidden');
    els.loginView.classList.remove('hidden');
    els.loginError.textContent = message || '';
    els.loginError.classList.toggle('hidden', !message);
    els.accessKey.value = '';
    els.loginButton.disabled = false;
    els.loginButton.textContent = '> AUTHENTICATE';
    els.accessKey.focus();
  }

  function showApp() {
    els.loginView.classList.add('hidden');
    els.appView.classList.remove('hidden');
    if (!state.pollTimer) {
      state.pollTimer = window.setInterval(() => {
        loadCameras().catch((error) => {
          if (error instanceof AuthError) {
            showLogin('Your session expired. Sign in again.');
          }
        });
      }, 2500);
    }
  }

  function stopPolling() {
    if (state.pollTimer) {
      window.clearInterval(state.pollTimer);
      state.pollTimer = null;
    }
  }

  function selectedCamera() {
    return state.cameras.find((camera) => camera.id === state.selectedId) || null;
  }

  async function loadCameras() {
    const data = await api('/api/cameras');
    state.baseUrl = data.baseUrl || null;
    state.cameras = Array.isArray(data.cameras) ? data.cameras : [];
    els.serverAddress.textContent = state.baseUrl ? state.baseUrl.replace(/^https?:\/\//, '') : '';
    els.serverAddress.title = state.baseUrl || '';

    const params = new URLSearchParams(window.location.search);
    const requested = params.get('camera');
    let nextId = state.selectedId || requested;
    if (!state.cameras.some((camera) => camera.id === nextId)) {
      nextId = state.cameras.length ? state.cameras[0].id : null;
    }
    const selectionChanged = nextId !== state.selectedId;
    state.selectedId = nextId;
    renderList();
    renderSelection(selectionChanged);
  }

  function renderList() {
    els.cameraCount.textContent = String(state.cameras.length);
    els.cameraList.replaceChildren();

    for (const camera of state.cameras) {
      const item = document.createElement('li');
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'camera-item' + (camera.id === state.selectedId ? ' active' : '');
      button.setAttribute('aria-current', camera.id === state.selectedId ? 'true' : 'false');
      button.addEventListener('click', () => selectCamera(camera.id));

      const dot = document.createElement('span');
      dot.className = 'status-dot' + (camera.enabled ? '' : ' offline');
      dot.setAttribute('aria-hidden', 'true');

      const text = document.createElement('span');
      text.className = 'cam-text';

      const name = document.createElement('span');
      name.className = 'cam-name';
      name.textContent = camera.name;

      const sub = document.createElement('span');
      sub.className = 'cam-sub';
      sub.textContent = `${camera.shortId} · ${camera.width}×${camera.height}`;

      text.append(name, sub);
      button.append(dot, text);
      item.append(button);
      els.cameraList.append(item);
    }
  }

  function selectCamera(id) {
    if (state.selectedId === id) {
      return;
    }
    state.selectedId = id;
    try {
      window.history.replaceState(null, '', `/?camera=${encodeURIComponent(id)}`);
    } catch (error) {
      // Keep the selected camera even if history is unavailable.
    }
    renderList();
    renderSelection(true);
  }

  function renderSelection(selectionChanged) {
    const camera = selectedCamera();
    if (!camera) {
      els.cameraView.classList.add('hidden');
      els.emptyState.classList.remove('hidden');
      stopStream();
      return;
    }

    els.emptyState.classList.add('hidden');
    els.cameraView.classList.remove('hidden');

    els.cameraTitle.textContent = camera.name;
    const dimension = String(camera.dimension || '').replace(/^minecraft:/, '');
    els.cameraMeta.textContent = `${dimension} · ${camera.x}, ${camera.y}, ${camera.z} · ID ${camera.shortId}`;

    if (camera.url) {
      els.cameraUrl.href = camera.url;
      els.cameraUrl.textContent = camera.url;
      els.cameraUrl.classList.remove('disabled');
      els.cameraUrl.removeAttribute('aria-disabled');
    } else {
      els.cameraUrl.removeAttribute('href');
      els.cameraUrl.textContent = '(web server offline)';
      els.cameraUrl.classList.add('disabled');
      els.cameraUrl.setAttribute('aria-disabled', 'true');
    }
    els.copyUrl.disabled = !camera.url;

    const isOffline = !camera.enabled;
    els.liveBadge.textContent = isOffline ? 'OFFLINE' : 'LIVE';
    els.liveBadge.classList.toggle('offline', isOffline);

    if (selectionChanged) {
      fillForm(camera);
    }
    syncStream(camera);
  }

  function fillForm(camera) {
    els.settingsForm.dataset.cameraId = camera.id;
    els.fields.name.value = camera.name;
    els.fields.yaw.value = camera.yaw;
    els.fields.pitch.value = camera.pitch;
    els.fields.fov.value = camera.fov;
    els.fields.viewDistance.value = camera.viewDistance;
    els.fields.width.value = camera.width;
    els.fields.height.value = camera.height;
    els.fields.fps.value = camera.fps;
    els.fields.enabled.checked = Boolean(camera.enabled);
    setFormMessage('', '');
  }

  function setFormMessage(text, kind) {
    if (state.formMessageTimer) {
      window.clearTimeout(state.formMessageTimer);
      state.formMessageTimer = null;
    }
    els.formMessage.textContent = text;
    els.formMessage.className = 'form-message' + (kind ? ` ${kind}` : '');
    if (text && kind === 'ok') {
      state.formMessageTimer = window.setTimeout(() => {
        els.formMessage.textContent = '';
        els.formMessage.className = 'form-message';
      }, 4000);
    }
  }

  function showScreenMessage(text) {
    els.screenMessage.textContent = text;
    els.screenMessage.classList.remove('hidden');
  }

  function hideScreenMessage() {
    els.screenMessage.classList.add('hidden');
    els.screenMessage.textContent = '';
  }

  function stopStream() {
    state.streamCameraId = null;
    state.streamEnabled = false;
    els.stream.removeAttribute('src');
    els.stream.classList.add('hidden');
    hideScreenMessage();
  }

  function startStream(camera) {
    state.streamCameraId = camera.id;
    state.streamEnabled = true;
    els.stream.classList.remove('hidden');
    showScreenMessage('Connecting to camera…');
    els.stream.src = `${camera.streamUrl}?t=${Date.now()}`;
  }

  function syncStream(camera) {
    if (!camera.enabled) {
      stopStream();
      showScreenMessage('This camera is disabled. Enable it below to resume the feed.');
      return;
    }
    if (state.streamCameraId === camera.id && state.streamEnabled) {
      return;
    }
    startStream(camera);
  }

  async function handleLogin(event) {
    event.preventDefault();
    const key = els.accessKey.value.replace(/\D/g, '');
    if (key.length !== 16) {
      els.loginError.textContent = ACCESS_KEY_HELP;
      els.loginError.classList.remove('hidden');
      els.accessKey.focus();
      return;
    }

    els.loginError.classList.add('hidden');
    els.loginButton.disabled = true;
    els.loginButton.textContent = 'AUTHENTICATING…';
    try {
      await api('/api/login', { method: 'POST', body: { key } });
      els.accessKey.value = '';
      showApp();
      await loadCameras();
    } catch (error) {
      els.loginError.textContent = error.message || 'Sign in failed.';
      els.loginError.classList.remove('hidden');
      els.accessKey.select();
    } finally {
      els.loginButton.disabled = false;
      els.loginButton.textContent = '> AUTHENTICATE';
    }
  }

  async function handleLogout() {
    try {
      await api('/api/logout', { method: 'POST' });
    } catch (error) {
      // The local session is cleared either way.
    }
    showLogin('');
  }

  async function handleSave(event) {
    event.preventDefault();
    const cameraId = els.settingsForm.dataset.cameraId;
    if (!cameraId) {
      return;
    }
    if (!els.settingsForm.checkValidity()) {
      els.settingsForm.reportValidity();
      return;
    }

    const payload = {
      name: els.fields.name.value.trim(),
      yaw: Number(els.fields.yaw.value),
      pitch: Number(els.fields.pitch.value),
      fov: Number(els.fields.fov.value),
      viewDistance: Number(els.fields.viewDistance.value),
      width: Number(els.fields.width.value),
      height: Number(els.fields.height.value),
      fps: Number(els.fields.fps.value),
      enabled: els.fields.enabled.checked,
    };

    if (!payload.name) {
      setFormMessage('Name cannot be empty.', 'error');
      els.fields.name.focus();
      return;
    }

    els.saveButton.disabled = true;
    els.saveButton.textContent = 'SAVING…';
    setFormMessage('', '');
    try {
      const updated = await api(`/api/cameras/${encodeURIComponent(cameraId)}/config`, {
        method: 'POST',
        body: payload,
      });
      const index = state.cameras.findIndex((camera) => camera.id === cameraId);
      if (index >= 0) {
        state.cameras[index] = updated;
      }
      if (state.selectedId === cameraId) {
        els.cameraTitle.textContent = updated.name;
        fillForm(updated);
        els.liveBadge.textContent = updated.enabled ? 'LIVE' : 'OFFLINE';
        els.liveBadge.classList.toggle('offline', !updated.enabled);
        setFormMessage('Saved.', 'ok');
        syncStream(updated);
      }
      renderList();
    } catch (error) {
      if (error instanceof AuthError) {
        showLogin('Your session expired. Sign in again.');
        return;
      }
      setFormMessage(error.message || 'Could not save settings.', 'error');
    } finally {
      els.saveButton.disabled = false;
      els.saveButton.textContent = '> SAVE SETTINGS';
    }
  }

  async function copyAddress() {
    const camera = selectedCamera();
    if (!camera || !camera.url) {
      return;
    }
    const original = els.copyUrl.textContent;
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(camera.url);
      } else {
        const area = document.createElement('textarea');
        area.value = camera.url;
        area.setAttribute('readonly', '');
        area.style.position = 'fixed';
        area.style.opacity = '0';
        document.body.append(area);
        area.select();
        const copied = document.execCommand('copy');
        area.remove();
        if (!copied) {
          throw new Error('Copy failed');
        }
      }
      els.copyUrl.textContent = 'copied';
    } catch (error) {
      els.copyUrl.textContent = 'select and copy';
    }
    window.setTimeout(() => {
      els.copyUrl.textContent = original;
    }, 1800);
  }

  async function bootstrap() {
    try {
      await loadCameras();
      showApp();
    } catch (error) {
      showLogin(error instanceof AuthError ? '' : (error.message || 'Could not load cameras.'));
    }
  }

  els.loginForm.addEventListener('submit', handleLogin);
  els.logoutButton.addEventListener('click', handleLogout);
  els.settingsForm.addEventListener('submit', handleSave);
  els.copyUrl.addEventListener('click', copyAddress);

  els.stream.addEventListener('load', () => {
    if (state.streamEnabled) {
      hideScreenMessage();
    }
  });

  els.stream.addEventListener('error', () => {
    if (state.streamCameraId) {
      const camera = selectedCamera();
      state.streamCameraId = null;
      state.streamEnabled = false;
      els.stream.classList.add('hidden');
      els.stream.removeAttribute('src');
      if (camera && camera.enabled) {
        showScreenMessage('Live feed unavailable. Retrying…');
      }
    }
  });

  playBootIntro();
  bootstrap();
})();
