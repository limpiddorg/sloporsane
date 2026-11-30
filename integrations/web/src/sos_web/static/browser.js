/* Browser-only affordances. Textual owns navigation; File objects never leave this page. */
(() => {
  'use strict';
  const byId = id => document.getElementById(id);
  const files = new Map();
  const picker = byId('file-picker');
  const attach = byId('attach-files');
  const notifications = byId('notifications');
  const testNotification = byId('test-notification');
  const status = byId('browser-status');
  let socket, view, requestedHash, number = 0, draft = null;
  let enabled = false;
  const note = text => { status.textContent = text; };
  const connected = () => socket?.readyState === WebSocket.OPEN;

  function navigate() {
    if (!connected() || requestedHash === location.hash) return;
    requestedHash = location.hash;
    draft = null;
    attach.disabled = true;
    renderFiles();
    socket.send(JSON.stringify(['sos-navigate', {fragment: location.hash, number: ++number}]));
  }
  addEventListener('hashchange', navigate);
  addEventListener('popstate', navigate);

  function renderFiles() {
    const list = byId('attachments');
    list.replaceChildren();
    for (const item of files.get(draft) || []) {
      const card = document.createElement('div');
      card.className = 'attachment';
      if (item.url) {
        const image = document.createElement('img');
        image.src = item.url;
        image.alt = item.file.name;
        image.addEventListener('error', () => image.remove(), {once: true});
        card.append(image);
      }
      const label = document.createElement('span');
      label.textContent = `${item.file.name} (${Math.ceil(item.file.size / 1024)} KiB)`;
      const remove = document.createElement('button');
      remove.textContent = 'Remove';
      remove.setAttribute('aria-label', `Remove ${item.file.name}`);
      remove.onclick = () => {
        if (item.url) URL.revokeObjectURL(item.url);
        files.set(draft, files.get(draft).filter(value => value !== item));
        renderFiles();
      };
      card.append(label, remove);
      list.append(card);
    }
    list.hidden = !list.childElementCount;
  }

  function receive(next) {
    if (next.number !== number) return; // Ignore a view superseded by Back/Forward.
    const changedDraft = draft !== next.draft;
    view = next;
    draft = next.draft;
    requestedHash = next.fragment;
    if (location.hash !== next.fragment) {
      history[next.replace ? 'replaceState' : 'pushState'](null, '', location.pathname + next.fragment);
    }
    document.title = `[${next.status}] ${next.title} · SOS preview`;
    byId('draft-label').textContent = next.draft_label;
    attach.disabled = !draft;
    updateNotifications();
    if (changedDraft) renderFiles();
    note(next.error || 'Local attachments only · cleared on reload · no upload');
  }

  // textual-serve 1.1.3 exposes no browser extension hook. Observe only our socket,
  // consuming our metadata before the unchanged bundled terminal renderer sees it.
  const NativeWebSocket = window.WebSocket;
  window.WebSocket = class extends NativeWebSocket {
    constructor(url, ...args) {
      super(url, ...args);
      const target = new URL(url, location.href);
      if (target.host !== location.host || target.pathname !== '/ws') return;
      socket = this;
      this.addEventListener('open', navigate);
      this.addEventListener('message', event => {
        if (typeof event.data !== 'string') return;
        const envelope = JSON.parse(event.data);
        if (!['sos-view', 'sos-pending'].includes(envelope[0])) return;
        event.stopImmediatePropagation();
        if (envelope[0] === 'sos-pending') {
          if (envelope[1].number === number) {
            draft = null;
            attach.disabled = true;
            renderFiles();
          }
          return;
        }
        receive(envelope[1]);
      });
      this.addEventListener('close', () => {
        draft = null;
        attach.disabled = true;
        testNotification.disabled = true;
        for (const items of files.values()) for (const item of items) if (item.url) URL.revokeObjectURL(item.url);
        files.clear();
        renderFiles();
        document.title = 'Preview ended · SOS';
        note('Preview ended. Local attachments discarded.');
      });
    }
  };

  // The terminal must refit when an attachment tray changes the available height.
  new ResizeObserver(() => {
    if (connected()) window.dispatchEvent(new Event('resize'));
  }).observe(byId('terminal-frame'));

  function addFiles(incoming) {
    if (!connected() || !draft) return note('Open a Discussion or review draft before attaching files.');
    const items = files.get(draft) || [];
    let total = [...files.values()].flat().reduce((sum, item) => sum + item.file.size, 0);
    const errors = [];
    for (const file of incoming) {
      if (items.length >= 10 || file.size > 10 * 1024 * 1024 || total + file.size > 25 * 1024 * 1024) {
        errors.push(file.name);
        continue;
      }
      if (items.some(item => item.file.name === file.name && item.file.size === file.size && item.file.lastModified === file.lastModified)) continue;
      // SVG/HTML and other active formats are listed as files, never embedded.
      const image = ['image/png', 'image/jpeg', 'image/gif', 'image/webp'].includes(file.type);
      items.push({file, url: image ? URL.createObjectURL(file) : null});
      total += file.size;
    }
    files.set(draft, items);
    renderFiles();
    note(errors.length ? `Not added: ${errors.join(', ')}. Limits: 10 files per draft, 10 MiB each, 25 MiB per page.`
                       : 'Local attachments only · cleared on reload · no upload');
  }
  let pickerDraft;
  attach.onclick = () => { pickerDraft = draft; picker.click(); };
  picker.onchange = () => {
    if (draft === pickerDraft) addFiles([...picker.files]);
    else note('The selected draft changed. Please choose the files again.');
    picker.value = '';
  };
  document.addEventListener('dragover', event => {
    if (!event.dataTransfer.types.includes('Files')) return;
    event.preventDefault();
    event.dataTransfer.dropEffect = draft ? 'copy' : 'none';
    byId('browser-tools').classList.add('dragging');
  });
  document.addEventListener('dragleave', event => {
    if (!event.relatedTarget) byId('browser-tools').classList.remove('dragging');
  });
  document.addEventListener('drop', event => {
    if (!event.dataTransfer.types.includes('Files')) return;
    event.preventDefault();
    byId('browser-tools').classList.remove('dragging');
    const entries = [...event.dataTransfer.items];
    if (entries.some(item => item.webkitGetAsEntry?.()?.isDirectory)) return note('Drop files, not folders.');
    addFiles([...event.dataTransfer.files]);
  });

  function updateNotifications() {
    const supported = 'Notification' in window && isSecureContext;
    notifications.disabled = !supported;
    notifications.textContent = !supported ? 'Notifications unavailable' : enabled ? 'Notifications: on' : 'Enable notifications';
    testNotification.disabled = !supported || !enabled || !connected();
  }
  notifications.onclick = async () => {
    if (enabled) enabled = false;
    else {
      try {
        const permission = Notification.permission === 'default' ? await Notification.requestPermission() : Notification.permission;
        enabled = permission === 'granted';
        if (!enabled) note('Notifications are blocked. You can change this in browser site settings.');
      } catch {
        note('Notifications are unavailable in this browser.');
      }
    }
    updateNotifications();
  };
  testNotification.onclick = () => {
    if (!enabled || !connected() || !view || Notification.permission !== 'granted') return;
    try {
      const notification = new Notification('SOS preview · test', {
        body: `${view.title}: this is a test, not a task result.`, tag: 'sos-preview-test',
      });
      notification.onclick = () => { window.focus(); notification.close(); };
      note('Test notification sent. The preview does not run background tasks.');
    } catch {
      note('This browser could not display the notification.');
    }
  };
  updateNotifications();
})();
