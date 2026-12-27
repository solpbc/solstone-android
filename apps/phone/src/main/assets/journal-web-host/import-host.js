// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

// Installed at document start in frames on the journal's origin. Only the top journal document
// gets the host; the app also refuses any message that does not come from the main frame.
((contract, auth, exportContract, tileContract, tilesOnInit, origin, bridgeName) => {
  if (window !== window.top || location.origin !== origin) return;
  const bridge = window[bridgeName];
  if (!bridge) return;
  let sequence = 0;
  const pending = new Map();
  const tileTypes = tileContract && tileContract.version === contract.version && tileContract.capability === contract.capability
    ? [tileContract.open]
    : [];
  let tilesOn = tilesOnInit === true && tileTypes.length > 0;
  bridge.onmessage = event => {
    let answer;
    try { answer = JSON.parse(event.data); } catch (_) { return; }
    if (answer && answer.control === 'tilesAvailability' && typeof answer.on === 'boolean') {
      tilesOn = answer.on === true && tileTypes.length > 0;
      return;
    }
    if (answer && typeof answer.event === 'string' && answer.detail) {
      window.dispatchEvent(new CustomEvent(answer.event, {detail: answer.detail}));
      return;
    }
    const waiting = pending.get(answer?.seq);
    if (!waiting) return;
    pending.delete(answer.seq);
    waiting(answer.body);
  };
  const post = (message, context) => new Promise(resolve => {
    const seq = ++sequence;
    pending.set(seq, resolve);
    bridge.postMessage(JSON.stringify({seq, message, context}));
  });
  const authTypes = auth && auth.version === contract.version && auth.capability === contract.capability
    ? [auth.prepare, auth.authorize, auth.cancel]
    : [];
  const exportTypes = exportContract && exportContract.version === contract.version && exportContract.capability === contract.capability
    ? [
        exportContract.start,
        exportContract.status,
        exportContract.pause,
        exportContract.resume,
        exportContract.cancel,
        exportContract.reveal,
        exportContract.deviceSpace,
      ]
    : [];
  const dashboard = window.solstoneDashboardPort;
  const words = __CONTINUITY_CONTRACT__;
  let continuity = __CONTINUITY_STATE__;
  if (continuity) {
    Object.freeze(continuity);
    document.addEventListener('play', event => {
      if (continuity.visibility !== 'visible' && event.target instanceof HTMLMediaElement) event.target.pause();
    }, true);
  }
  const continuityTypes = dashboard && continuity ? [words.ready, words.settled, words.wake] : [];
  const dashboardTypes = dashboard ? ['dashboardLock.policy', 'dashboardLock.lock', 'dashboardLock.openSettings'] : [];
  const backContract = __BACK_CONTRACT__;
  const backTypes = dashboard && backContract && backContract.version === contract.version && backContract.capability === contract.capability
    ? [backContract.state]
    : [];
  if (dashboard) dashboard.onmessage = event => {
    const lock = window.solDashboardLock;
    if (event.data === 'screenLocked') {
      if (lock) {
        lock.deviceScreenLocked();
        dashboard.postMessage(JSON.stringify({type:'dashboardLock.pinCovered', id:String(++sequence), version:1}));
      }
    }
    else {
      const data = JSON.parse(event.data);
      if (data.continuity && continuity && data.continuity.session === continuity.session) {
        continuity = Object.freeze(data.continuity);
        window.dispatchEvent(new CustomEvent(words.event, {detail:continuity}));
        if (continuity.visibility === 'visible' && items.size && !timer) timer = setTimeout(update, 0);
      } else lock?.deviceState(data);
    }
  };
  if (dashboard) {
    // The app's open tile follows this page's lock: it learns when the page is covered (a hidden page
    // counts as covered) and the owner's activity, counted as the page counts it.
    const coveredNow = () => document.hidden || (window.solDashboardLock
      ? window.solDashboardLock.covered === true
      : document.documentElement.hasAttribute('data-dashboard-covered'));
    let reported;
    const reportCover = () => {
      const covered = coveredNow();
      if (covered === reported) return;
      reported = covered;
      dashboard.postMessage(JSON.stringify({type:'dashboardLock.covered', covered, id:String(++sequence), version:1}));
    };
    let lastActivity = 0;
    const activity = event => {
      if (!event.isTrusted || coveredNow()) return;
      const now = Date.now();
      if (Math.abs(now - lastActivity) < 1000) return;
      lastActivity = now;
      dashboard.postMessage(JSON.stringify({type:'dashboardLock.activity', id:String(++sequence), version:1}));
    };
    for (const kind of ['pointerdown', 'keydown', 'wheel', 'touchstart', 'click']) {
      window.addEventListener(kind, activity, {capture:true, passive:true});
    }
    if (document.documentElement) {
      new MutationObserver(reportCover).observe(document.documentElement, {attributes:true, attributeFilter:['data-dashboard-covered']});
    }
    for (const kind of ['sol-dashboard-locked', 'sol-dashboard-unlocked', 'pageshow', 'pagehide']) window.addEventListener(kind, reportCover);
    document.addEventListener('visibilitychange', reportCover);
    // The page really locked (lock now, the device deadline, another tab's lock), not just covered: the
    // app closes an open tile, as its own lock does. The page dispatches it itself, so it isn't trusted.
    window.addEventListener('sol-dashboard-lock-engaged', () => {
      dashboard.postMessage(JSON.stringify({type:'dashboardLock.engaged', id:String(++sequence), version:1}));
    });
    // Once more at these two, in case the app learned of this document after its first report.
    const restate = () => { reported = undefined; reportCover(); };
    document.addEventListener('DOMContentLoaded', restate);
    window.addEventListener('load', restate);
    // The sheet resets its own admission even if the page's PIN cover never changed.
    if (continuity) window.addEventListener(words.event, () => {
      if (continuity.visibility === 'visible') restate();
    });
    if (backTypes.length) {
      window.addEventListener('pageshow', event => {
        if (event.persisted) {
          dashboard.postMessage(JSON.stringify({type:'back.persisted', id:String(++sequence), version:1}));
        }
      });
    }
  }
  const items = new Map();
  let timer;
  async function update() {
    if (continuity && continuity.visibility !== 'visible') { timer = undefined; return; }
    let hasFast = false;
    for (const [item, record] of items) {
      try {
        const status = await post({type:'host.status', item});
        const serial = JSON.stringify(status);
        if (record.last !== serial) {
          record.last = serial;
          window.dispatchEvent(new CustomEvent(contract.event, {detail:{
            ...status, type:contract.status, item, name:record.name, id:record.id,
          }}));
        }
        const waitingForReview = status.state === 'attention' && status.review_required === true;
        if (waitingForReview) {
          record.slow = true;
        } else if (['attention', 'delivered', 'gone'].includes(status.state)) {
          items.delete(item);
        } else {
          record.slow = false;
          hasFast = true;
        }
      } catch (_) { /* Read the status again while the document is open. */ hasFast = true; }
    }
    timer = items.size ? setTimeout(update, hasFast ? 400 : 2000) : undefined;
  }
  const baseTypes = Object.freeze([contract.pick, ...authTypes, ...exportTypes, ...dashboardTypes, ...continuityTypes, ...backTypes]);
  const withTileTypes = Object.freeze([...baseTypes, ...tileTypes]);
  const isObject = value => typeof value === 'object' && value !== null && !Array.isArray(value);
  Object.defineProperty(window, contract.capability, {value:Object.freeze({
    version:contract.version,
    get continuity() { return continuity; },
    get types() { return tilesOn ? withTileTypes : baseTypes; },
    async send(message) {
      if (!message || typeof message.id !== 'string' || typeof message.type !== 'string') throw new TypeError();
      if (continuityTypes.includes(message.type)) {
        dashboard.postMessage(JSON.stringify(message));
        if (message.type === words.ready) return continuity;
        if (message.type === words.wake) return {accepted:continuity.visibility === 'visible', restored:false};
        return {};
      }
      if (backTypes.includes(message.type)) {
        dashboard.postMessage(JSON.stringify(message));
        return {};
      }
      if (dashboardTypes.includes(message.type)) {
        dashboard.postMessage(JSON.stringify(message));
        return;
      }
      if (authTypes.includes(message.type) || exportTypes.includes(message.type)) return await post(message, null);
      if (tileTypes.includes(message.type)) {
        if (!tilesOn) return {type:contract.unsupported, id:message.id};
        return await post({type:message.type, id:message.id, tileId:message.tileId}, null);
      }
      if (message.type !== contract.pick) return {type:contract.unsupported, id:message.id};
      const request = {type:message.type, id:message.id, area:message.area, multiple:message.multiple,
        accept:Array.isArray(message.accept) ? message.accept.filter(entry => typeof entry === 'string') : null};
      const reply = await post(request, isObject(message.context) ? JSON.stringify(message.context) : null);
      for (const item of reply.items || []) items.set(item.item, {id:message.id, name:item.name});
      if (items.size && !timer) timer = setTimeout(update, 0);
      return reply;
    }
  })});
  const attachHost = () => {
    try { bridge.postMessage(JSON.stringify({seq: 0, message: {type: 'host.attach'}, context: null})); } catch (_) {}
  };
  attachHost();
  document.addEventListener('DOMContentLoaded', attachHost);
  window.addEventListener('load', attachHost);
  window.addEventListener('pageshow', attachHost);
})(__CONTRACT__, __AUTH_CONTRACT__, __EXPORT_CONTRACT__, __TILE_CONTRACT__, __TILES_ON__, __ORIGIN__, __BRIDGE__);
