// LDAH controller page v0 (D61).
//
// - Device list from the relay registry (asset tag, class, campaign, online / last-seen,
//   tunnel state).
// - Click a device -> POST /v1/devices/{id}/sessions (session_start) -> the relay returns the
//   ws-scrcpy embed URL; the session chip shows device, elapsed time and End session
//   (session_end).
// - Touch overlay: a transparent layer over the stream. One-finger tap -> input.tap,
//   one-finger drag -> input.swipe. A CSS point inside the video rect maps to device pixels:
//   the ws-scrcpy embed shows the video left of its 3.715rem toolbar at the device aspect
//   ratio, so the video rect inside the iframe follows from the reported display size.
// - The last command result (accepted / denied / latency) shows in the chip.
(function () {
  'use strict';

  var TOKEN_KEY = 'ldah_operator_token';
  var POLL_MS = 1500;
  // ws-scrcpy-web v0.5.13 embed layout: .control-buttons-list is 3.715rem wide (root 16px);
  // the video canvas is right-aligned next to it, capped by the viewport, aspect preserved.
  var TOOLBAR_PX = 3.715 * 16;
  var RESULT_VISIBLE_MS = 10000;
  var TAP_MAX_MOVE_PX = 8;

  var CAMERA_PERMISSION = 'android.permission.CAMERA';

  var state = {
    token: '',
    devices: [],
    session: null,
    lastResult: null,
    pointerStart: null,
    pollTimer: null,
    elapsedTimer: null,
    resultTimer: null,
    // D63 Tools panel: last state block, app list and last command result.
    toolsState: null,
    apps: [],
    appFilter: '',
    toolResult: null,
    // D66: approval requests (Pending approvals screen) and the last decision result.
    approvals: [],
    lastDecision: null,
    // D68: last "Request release" result (202 pending approval).
    releaseResult: null,
  };

  function el(id) {
    return document.getElementById(id);
  }

  function setText(id, text) {
    var node = el(id);
    if (node) node.textContent = text;
  }

  function api(method, path, body) {
    var init = {
      method: method,
      headers: { Authorization: 'Bearer ' + state.token },
      cache: 'no-store',
    };
    if (body !== undefined) {
      init.headers['Content-Type'] = 'application/json';
      init.body = JSON.stringify(body);
    }
    return fetch(path, init)
      .then(function (res) {
        return res.text().then(function (text) {
          var data = null;
          try {
            data = text ? JSON.parse(text) : null;
          } catch (e) {
            data = { raw: text };
          }
          return { status: res.status, ok: res.ok, data: data };
        });
      })
      .catch(function (err) {
        return { status: 0, ok: false, data: { error: String(err && err.message ? err.message : err) } };
      });
  }

  function renderDevices() {
    var list = el('deviceList');
    while (list.firstChild) list.removeChild(list.firstChild);
    state.devices.forEach(function (d) {
      var li = document.createElement('li');
      li.setAttribute('data-device-id', d.device_id);

      var button = document.createElement('button');
      button.type = 'button';
      button.className = 'device';
      button.setAttribute('data-testid', 'device-item');
      button.setAttribute('data-device-id', d.device_id);
      button.disabled = !!state.session;
      var name = document.createElement('span');
      name.textContent = d.asset_tag || d.device_id;
      var tag = document.createElement('span');
      tag.className = 'tag';
      tag.textContent = d.device_id;
      button.appendChild(name);
      button.appendChild(tag);
      button.addEventListener('click', function () {
        openSession(d);
      });
      li.appendChild(button);

      var meta1 = document.createElement('div');
      meta1.className = 'device-meta';
      var online = document.createElement('span');
      online.className = d.online ? 'online' : 'offline';
      online.textContent = d.online ? 'online' : 'offline';
      online.setAttribute('data-testid', 'device-online');
      meta1.appendChild(online);
      var rest = document.createElement('span');
      rest.textContent =
        ' · ' +
        d.device_class +
        ' · ' +
        d.campaign_id +
        ' · last seen ' +
        (d.last_seen || '').replace('T', ' ').replace(/\.\d+Z$/, 'Z') +
        ' · tunnel ' +
        d.tunnel_state;
      meta1.appendChild(rest);
      li.appendChild(meta1);

      var meta2 = document.createElement('div');
      meta2.className = 'device-meta';
      meta2.setAttribute(
        'data-testid',
        'device-meta',
      );
      meta2.textContent =
        'display ' +
        (d.display ? d.display.w + 'x' + d.display.h : 'unknown') +
        ' · session ' +
        (d.session ? d.session.session_id : 'none');
      li.appendChild(meta2);

      list.appendChild(li);
    });
  }

  function refresh() {
    if (!state.token) return Promise.resolve();
    return api('GET', '/v1/devices').then(function (res) {
      if (res.status === 401) {
        showLogin('token rejected');
        return;
      }
      if (res.ok && res.data && Array.isArray(res.data.devices)) {
        state.devices = res.data.devices;
        setText('conn', 'signed in · ' + state.devices.length + ' device(s)');
        renderDevices();
      } else {
        setText('conn', 'registry error: ' + ((res.data && res.data.error) || res.status));
      }
    });
  }

  function showLogin(message) {
    stopPolling();
    state.token = '';
    sessionStorage.removeItem(TOKEN_KEY);
    el('loginErr').textContent = message || '';
    setText('conn', 'not signed in');
  }

  function start() {
    el('loginErr').textContent = '';
    refresh();
    if (!state.pollTimer) {
      state.pollTimer = setInterval(function () {
        if (!state.session) refresh();
      }, POLL_MS);
    }
  }

  function stopPolling() {
    if (state.pollTimer) {
      clearInterval(state.pollTimer);
      state.pollTimer = null;
    }
  }

  function formatElapsed(ms) {
    var total = Math.floor(ms / 1000);
    var mm = Math.floor(total / 60);
    var ss = total % 60;
    return (mm < 10 ? '0' : '') + mm + ':' + (ss < 10 ? '0' : '') + ss;
  }

  function updateElapsed() {
    if (!state.session) return;
    setText('chipElapsed', formatElapsed(Date.now() - state.session.startedAtMs));
  }

  function showResult(result) {
    var chip = el('chipResult');
    var text = result.action;
    if (result.action === 'tap') {
      text += ' (' + result.args.x + ',' + result.args.y + ')';
    } else if (result.action === 'swipe') {
      text +=
        ' (' +
        result.args.x1 +
        ',' +
        result.args.y1 +
        ' -> ' +
        result.args.x2 +
        ',' +
        result.args.y2 +
        ' ' +
        result.args.duration_ms +
        ' ms)';
    }
    var detail = result.status;
    if (result.error_code) detail += ' ' + result.error_code;
    if (result.implementation) detail += ' · ' + result.implementation;
    detail += ' · ' + result.latency_ms + ' ms';
    chip.textContent = text + ': ' + detail;
    chip.className = result.status === 'ok' ? 'ok' : 'denied';
    if (state.resultTimer) clearTimeout(state.resultTimer);
    state.resultTimer = setTimeout(function () {
      chip.textContent = '';
      chip.className = '';
    }, RESULT_VISIBLE_MS);
  }

  function openSession(device) {
    if (state.session) return;
    el('loginErr').textContent = '';
    api('POST', '/v1/devices/' + encodeURIComponent(device.device_id) + '/sessions').then(function (res) {
      if (!res.ok || !res.data || !res.data.session_id) {
        var why = (res.data && (res.data.error_code || res.data.error)) || res.status;
        el('loginErr').textContent = 'session start failed: ' + why;
        return;
      }
      var data = res.data;
      state.session = {
        sessionId: data.session_id,
        deviceId: data.device_id,
        assetTag: data.asset_tag || data.device_id,
        display: data.display,
        tunnelEndpoint: data.tunnel_endpoint,
        wsScrcpyUrl: data.ws_scrcpy_url,
        startedAtMs: Date.now(),
      };
      state.lastResult = null;
      setText('chipDevice', state.session.assetTag + ' · ' + state.session.deviceId);
      setText('chipElapsed', '00:00');
      el('chipResult').textContent = '';
      el('chipResult').className = '';
      el('session').hidden = false;
      if (data.display) {
        el('stage').style.aspectRatio = data.display.w + ' / ' + data.display.h;
      }
      el('stream').src = data.ws_scrcpy_url || 'about:blank';
      if (state.elapsedTimer) clearInterval(state.elapsedTimer);
      state.elapsedTimer = setInterval(updateElapsed, 250);
      renderDevices();
    });
  }

  function endSession() {
    var session = state.session;
    if (!session) return;
    el('endBtn').disabled = true;
    api(
      'DELETE',
      '/v1/devices/' + encodeURIComponent(session.deviceId) + '/sessions/' + encodeURIComponent(session.sessionId),
    ).then(function (res) {
      el('endBtn').disabled = false;
      if (!res.ok && res.status !== 404) {
        el('loginErr').textContent = 'session end failed: ' + ((res.data && res.data.error) || res.status);
        return;
      }
      teardownSession();
      refresh();
    });
  }

  function teardownSession() {
    state.session = null;
    state.lastResult = null;
    state.pointerStart = null;
    if (state.elapsedTimer) {
      clearInterval(state.elapsedTimer);
      state.elapsedTimer = null;
    }
    if (state.resultTimer) {
      clearTimeout(state.resultTimer);
      state.resultTimer = null;
    }
    el('stream').src = 'about:blank';
    el('session').hidden = true;
    el('chipResult').textContent = '';
    el('chipResult').className = '';
    renderDevices();
  }

  // Video rect inside the stage (the iframe fills the stage). Mirrors the ws-scrcpy embed CSS.
  function layout() {
    var session = state.session;
    if (!session || !session.display) return null;
    var dw = session.display.w;
    var dh = session.display.h;
    var stage = el('stage');
    var vw = stage.clientWidth;
    var vh = stage.clientHeight;
    if (!vw || !vh) return null;
    var availW = Math.max(1, vw - TOOLBAR_PX);
    var scale = Math.min(availW / dw, vh / dh);
    var videoW = dw * scale;
    var videoH = dh * scale;
    return {
      vw: vw,
      vh: vh,
      dw: dw,
      dh: dh,
      scale: scale,
      videoX: vw - TOOLBAR_PX - videoW,
      videoY: (vh - videoH) / 2,
    };
  }

  function clamp(value, lo, hi) {
    return Math.max(lo, Math.min(hi, value));
  }

  function mapDeviceToClient(x, y) {
    var l = layout();
    if (!l) return null;
    var rect = el('overlay').getBoundingClientRect();
    return { x: rect.left + l.videoX + x * l.scale, y: rect.top + l.videoY + y * l.scale };
  }

  function clientToDevice(clientX, clientY) {
    var l = layout();
    if (!l) return null;
    var rect = el('overlay').getBoundingClientRect();
    var dx = (clientX - rect.left - l.videoX) / l.scale;
    var dy = (clientY - rect.top - l.videoY) / l.scale;
    return { x: clamp(Math.round(dx), 0, l.dw - 1), y: clamp(Math.round(dy), 0, l.dh - 1) };
  }

  function activeDeviceId() {
    if (state.session) return state.session.deviceId;
    for (var i = 0; i < state.devices.length; i++) {
      if (state.devices[i].online) return state.devices[i].device_id;
    }
    return state.devices.length ? state.devices[0].device_id : null;
  }

  // D63: one operator command (input, state, app, perm) through the relay API.
  function postCommand(deviceId, body) {
    var startedAt = performance.now();
    return api('POST', '/v1/devices/' + encodeURIComponent(deviceId) + '/commands', body).then(function (res) {
      var latency = Math.round(performance.now() - startedAt);
      var data = res.data || {};
      return {
        family: body.family,
        action: body.action,
        args: body.args,
        status: data.status || (res.ok ? 'ok' : 'denied'),
        error_code: data.error_code || (res.ok ? null : data.error || String(res.status)),
        implementation: data.implementation || null,
        duration_ms: typeof data.duration_ms === 'number' ? data.duration_ms : null,
        latency_ms: latency,
        command_id: data.command_id || null,
        payload: data.data || null,
        // D66: a destructive command returns 202 with an approval request id.
        httpStatus: res.status,
        approval_id: data.approval_id || null,
        required_approvals: data.required_approvals || null,
        // D70 B: a command for an offline device returns 202 queued (never assume it ran).
        queued: data.status === 'queued',
        queue_position: data.queue_position || null,
        expires_at: data.expires_at || null,
      };
    });
  }

  // D70 B: follow a queued command (queued -> delivered -> result) through GET /v1/commands/{id}.
  function pollQueuedCommand(commandId) {
    var attempts = 0;
    function tick() {
      attempts += 1;
      api('GET', '/v1/commands/' + encodeURIComponent(commandId)).then(function (res) {
        var current = state.toolResult;
        if (!current || current.command_id !== commandId) return;
        if (!res.ok || !res.data) {
          if (attempts < 120) setTimeout(tick, 2000);
          return;
        }
        var status = res.data.status;
        current.status = status;
        if (status === 'queued' || status === 'delivered') {
          showToolResult(current);
          if (attempts < 120) setTimeout(tick, 1500);
          return;
        }
        current.error_code = res.data.error_code || current.error_code;
        current.implementation = res.data.implementation || current.implementation;
        if (typeof res.data.duration_ms === 'number') current.duration_ms = res.data.duration_ms;
        showToolResult(current);
      });
    }
    setTimeout(tick, 1000);
  }

  function sendInput(action, args) {
    var session = state.session;
    if (!session) return Promise.resolve(null);
    return postCommand(session.deviceId, { family: 'input', action: action, args: args }).then(function (result) {
      result.session_id = session.sessionId;
      state.lastResult = result;
      showResult(result);
      return result;
    });
  }

  function toolLabel(result) {
    var label = result.family + ' ' + result.action;
    if (result.args && result.args.action) label += ' ' + result.args.action;
    if (result.args && result.args.package) label += ' (' + result.args.package + ')';
    if (result.action === 'action' && result.family === 'perm' && result.args) {
      label += ' ' + result.args.permission;
    }
    return label;
  }

  function showToolResult(result) {
    state.toolResult = result;
    var node = el('toolResult');
    if (!node || !result) return;
    var text = toolLabel(result) + ': ' + result.status;
    if (result.error_code) text += ' ' + result.error_code;
    if (result.implementation) text += ' · ' + result.implementation;
    if (result.approval_id) {
      text += ' · approval ' + result.approval_id + ' (' + (result.required_approvals || 2) + ' approvals required)';
    }
    // D70 B: queued commands show their queue position and expiry; never assume they ran.
    if (result.status === 'queued') {
      if (result.queue_position) text += ' · position ' + result.queue_position;
      if (result.expires_at) text += ' · expires ' + result.expires_at;
    }
    if (typeof result.latency_ms === 'number') text += ' · ' + result.latency_ms + ' ms';
    node.textContent = text;
    node.className =
      result.status === 'ok'
        ? 'tool-result ok'
        : result.status === 'pending' || result.status === 'queued' || result.status === 'delivered'
          ? 'tool-result pending'
          : 'tool-result denied';
    if (result.queued && result.command_id && result.status === 'queued' && !result.polling) {
      result.polling = true;
      pollQueuedCommand(result.command_id);
    }
  }

  // D70 A: upload an APK to the relay (bounded size, sha256 recorded) and issue app.install.
  function installApk() {
    var deviceId = activeDeviceId();
    var input = el('apkFile');
    var pkgInput = el('apkPackage');
    if (!deviceId) {
      setText('toolResult', 'no device selected');
      return Promise.resolve(null);
    }
    if (!input || !input.files || input.files.length === 0) {
      var missing = { family: 'app', action: 'install', args: {}, status: 'denied', error_code: 'no_apk_selected', latency_ms: 0 };
      showToolResult(missing);
      return Promise.resolve(null);
    }
    var pkg = (pkgInput && pkgInput.value.trim()) || '';
    var file = input.files[0];
    return file
      .arrayBuffer()
      .then(function (buf) {
        return fetch('/v1/devices/' + encodeURIComponent(deviceId) + '/apk', {
          method: 'POST',
          headers: {
            Authorization: 'Bearer ' + state.token,
            'Content-Type': 'application/vnd.android.package-archive',
          },
          cache: 'no-store',
          body: buf,
        }).then(function (r) {
          return r.text().then(function (t) {
            var d = null;
            try {
              d = t ? JSON.parse(t) : null;
            } catch (e) {
              d = { raw: t };
            }
            return { status: r.status, ok: r.ok, data: d };
          });
        });
      })
      .then(function (res) {
        if (!res.ok || !res.data || !res.data.apk_id) {
          showToolResult({
            family: 'app',
            action: 'install',
            args: { package: pkg },
            status: 'denied',
            error_code: (res.data && res.data.error) || String(res.status),
            latency_ms: 0,
          });
          return null;
        }
        return postCommand(deviceId, {
          family: 'app',
          action: 'install',
          args: { apk_id: res.data.apk_id, package: pkg },
        }).then(function (result) {
          result.uploaded_sha256 = res.data.sha256 || null;
          showToolResult(result);
          return result;
        });
      });
  }

  function renderState() {
    var block = el('stateBlock');
    if (!block) return;
    var s = state.toolsState;
    if (!s) {
      block.textContent = 'state not loaded';
      return;
    }
    var parts = [];
    parts.push('battery ' + (s.battery_percent !== undefined && s.battery_percent !== null ? s.battery_percent + '%' : '?'));
    if (s.charging !== undefined && s.charging !== null) parts.push('charging ' + (s.charging ? 'yes' : 'no'));
    if (s.storage_free_kb !== undefined && s.storage_free_kb !== null) {
      parts.push('storage ' + Math.round(s.storage_free_kb / 1024) + ' MB free / ' + Math.round(s.storage_total_kb / 1024) + ' MB');
    }
    if (s.uptime_sec !== undefined && s.uptime_sec !== null) parts.push('uptime ' + s.uptime_sec + ' s');
    if (s.locked !== undefined && s.locked !== null) parts.push('lock ' + (s.locked ? 'locked' : 'unlocked'));
    if (s.foreground_pkg) parts.push('foreground ' + s.foreground_pkg);
    if (s.display) parts.push('display ' + s.display.w + 'x' + s.display.h);
    block.textContent = parts.join(' · ');
  }

  function loadState() {
    var deviceId = activeDeviceId();
    if (!deviceId) {
      el('toolResult').textContent = 'no device selected';
      return Promise.resolve(null);
    }
    return postCommand(deviceId, { family: 'state', action: 'get', args: {} }).then(function (result) {
      showToolResult(result);
      if (result.status === 'ok' && result.payload) {
        state.toolsState = result.payload;
        renderState();
      }
      return result;
    });
  }

  function renderApps() {
    var list = el('appList');
    if (!list) return;
    while (list.firstChild) list.removeChild(list.firstChild);
    var filter = state.appFilter.trim().toLowerCase();
    state.apps.forEach(function (app) {
      var haystack = (app.package + ' ' + (app.label || '')).toLowerCase();
      if (filter && haystack.indexOf(filter) < 0) return;
      var li = document.createElement('li');
      li.setAttribute('data-package', app.package);

      var pkg = document.createElement('div');
      pkg.className = 'app-pkg';
      pkg.textContent = app.label && app.label !== app.package ? app.label + ' (' + app.package + ')' : app.package;
      li.appendChild(pkg);

      var meta = document.createElement('div');
      meta.className = 'app-meta';
      meta.textContent =
        'version ' +
        (app.version || '?') +
        ' · uid ' +
        (app.uid !== null && app.uid !== undefined ? app.uid : '?') +
        ' · ' +
        (app.enabled === false ? 'disabled' : 'enabled') +
        ' · installed ' +
        (app.installed_at || '?');
      li.appendChild(meta);

      var actions = document.createElement('div');
      actions.className = 'app-actions';
      function addButton(text, handler) {
        var b = document.createElement('button');
        b.type = 'button';
        b.textContent = text;
        b.addEventListener('click', handler);
        actions.appendChild(b);
      }
      addButton('Force stop', function () {
        appAction(app.package, 'force-stop');
      });
      addButton('Clear data', function () {
        appAction(app.package, 'clear-data');
      });
      addButton('Enable', function () {
        appAction(app.package, 'enable');
      });
      addButton('Disable', function () {
        appAction(app.package, 'disable');
      });
      addButton('Grant CAMERA', function () {
        permAction(app.package, CAMERA_PERMISSION, 'grant');
      });
      addButton('Revoke CAMERA', function () {
        permAction(app.package, CAMERA_PERMISSION, 'revoke');
      });
      // D66: destructive action. It opens an approval request (202) and is not sent to the device yet.
      var uninstall = document.createElement('button');
      uninstall.type = 'button';
      uninstall.textContent = 'Uninstall';
      uninstall.className = 'destructive';
      uninstall.setAttribute('data-testid', 'app-uninstall');
      uninstall.addEventListener('click', function () {
        uninstallApp(app.package);
      });
      actions.appendChild(uninstall);
      li.appendChild(actions);
      list.appendChild(li);
    });
  }

  function loadApps() {
    var deviceId = activeDeviceId();
    if (!deviceId) {
      el('toolResult').textContent = 'no device selected';
      return Promise.resolve(null);
    }
    return postCommand(deviceId, { family: 'app', action: 'list', args: {} }).then(function (result) {
      showToolResult(result);
      if (result.status === 'ok' && result.payload && Array.isArray(result.payload.packages)) {
        state.apps = result.payload.packages;
        renderApps();
      }
      return result;
    });
  }

  function appAction(packageName, action) {
    var deviceId = activeDeviceId();
    if (!deviceId) return Promise.resolve(null);
    return postCommand(deviceId, {
      family: 'app',
      action: 'action',
      args: { package: packageName, action: action },
    }).then(function (result) {
      showToolResult(result);
      return result;
    });
  }

  function permAction(packageName, permission, action) {
    var deviceId = activeDeviceId();
    if (!deviceId) return Promise.resolve(null);
    return postCommand(deviceId, {
      family: 'perm',
      action: 'action',
      args: { package: packageName, permission: permission, action: action },
    }).then(function (result) {
      showToolResult(result);
      return result;
    });
  }

  // D66: destructive app.uninstall -> approval request (202 pending). Refreshes the approvals screen.
  function uninstallApp(packageName) {
    var deviceId = activeDeviceId();
    if (!deviceId) return Promise.resolve(null);
    return postCommand(deviceId, {
      family: 'app',
      action: 'uninstall',
      args: { package: packageName },
    }).then(function (result) {
      showToolResult(result);
      loadApprovals();
      return result;
    });
  }

  function renderApprovals() {
    var list = el('approvalList');
    if (!list) return;
    while (list.firstChild) list.removeChild(list.firstChild);
    state.approvals.forEach(function (a) {
      var li = document.createElement('li');
      li.setAttribute('data-approval-id', a.approval_id);
      li.setAttribute('data-status', a.status);
      li.setAttribute('data-testid', 'approval-item');

      var head = document.createElement('div');
      head.className = 'app-pkg';
      head.textContent = a.action + ' · ' + a.status + ' (' + (a.approvals ? a.approvals.length : 0) + '/' + a.required_approvals + ')';
      li.appendChild(head);

      var meta = document.createElement('div');
      meta.className = 'app-meta';
      meta.textContent =
        'requested by ' +
        (a.requested_by_name || a.requested_by) +
        ' · device ' +
        a.device_id +
        ' · ' +
        (a.package || a.action) +
        ' · ' +
        a.approval_id;
      // D68 B: the relay sends release_code only to approver seats (never to the requester).
      if (a.release_code) {
        meta.textContent += ' · release code ' + a.release_code + ' (expires ' + (a.release_code_expires_at || '') + ')';
      }
      li.appendChild(meta);

      if (a.status === 'pending') {
        var actions = document.createElement('div');
        actions.className = 'app-actions';
        function addDecision(text, decision) {
          var b = document.createElement('button');
          b.type = 'button';
          b.textContent = text;
          b.setAttribute('data-testid', 'approval-' + (decision === 'granted' ? 'approve' : 'deny'));
          b.addEventListener('click', function () {
            decideApproval(a.approval_id, decision);
          });
          actions.appendChild(b);
        }
        addDecision('Approve', 'granted');
        addDecision('Deny', 'denied');
        li.appendChild(actions);
      }
      list.appendChild(li);
    });
  }

  function loadApprovals() {
    if (!state.token) return Promise.resolve(null);
    return api('GET', '/v1/approvals').then(function (res) {
      if (res.ok && res.data && Array.isArray(res.data.approvals)) {
        state.approvals = res.data.approvals;
        renderApprovals();
      }
      return res;
    });
  }

  function decideApproval(approvalId, decision) {
    return api('POST', '/v1/approvals/' + encodeURIComponent(approvalId) + '/decisions', { decision: decision }).then(
      function (res) {
        var data = res.data || {};
        var result = {
          approval_id: approvalId,
          decision: decision,
          httpStatus: res.status,
          ok: res.ok,
          status: data.status || (res.ok ? 'ok' : 'denied'),
          error: data.error || null,
          command_status: data.command_status || null,
          error_code: data.error_code || null,
        };
        state.lastDecision = result;
        var node = el('approvalResult');
        if (node) {
          var text = (res.ok ? decision : 'rejected') + ' ' + approvalId;
          if (!res.ok && result.error) text += ': ' + result.error;
          if (res.ok) text += ' · request ' + result.status + ' (' + (data.approvals || 0) + '/' + (data.required_approvals || 2) + ')';
          if (result.command_status) text += ' · command ' + result.command_status;
          if (result.error_code) text += ' ' + result.error_code;
          node.textContent = text;
          node.className = res.ok ? 'tool-result ok' : 'tool-result denied';
        }
        loadApprovals();
        return result;
      },
    );
  }

  // D68 B: controller "Request release" -> approval request (two approvers, same D66 flow).
  function requestRelease() {
    var deviceId = activeDeviceId();
    if (!deviceId) return Promise.resolve(null);
    return api('POST', '/v1/devices/' + encodeURIComponent(deviceId) + '/release').then(function (res) {
      var data = res.data || {};
      var result = {
        httpStatus: res.status,
        status: data.status || (res.ok ? 'ok' : 'denied'),
        approval_id: data.approval_id || null,
        action: data.action || null,
        command: data.command || null,
        required_approvals: data.required_approvals || null,
        error: data.error || null,
        error_code: data.error_code || null,
      };
      state.releaseResult = result;
      var node = el('releaseResult');
      if (node) {
        var text = result.status === 'pending' && result.approval_id
          ? 'release requested: pending approval ' + result.approval_id + ' (' + (result.required_approvals || 2) + ' approvals required)'
          : 'release request failed: ' + (result.error || result.httpStatus);
        node.textContent = text;
        node.className = result.status === 'pending' ? 'tool-result pending' : 'tool-result denied';
      }
      loadApprovals();
      return result;
    });
  }

  function bindOverlay() {
    var overlay = el('overlay');
    overlay.addEventListener('pointerdown', function (e) {
      if (!state.session) return;
      if (e.button !== undefined && e.button !== 0) return;
      try {
        overlay.setPointerCapture(e.pointerId);
      } catch (err) {
        // pointer capture is best effort
      }
      state.pointerStart = { x: e.clientX, y: e.clientY, t: performance.now() };
      e.preventDefault();
    });
    overlay.addEventListener('pointerup', function (e) {
      var start = state.pointerStart;
      state.pointerStart = null;
      if (!start || !state.session) return;
      var dx = e.clientX - start.x;
      var dy = e.clientY - start.y;
      var distance = Math.sqrt(dx * dx + dy * dy);
      var elapsed = performance.now() - start.t;
      if (distance < TAP_MAX_MOVE_PX) {
        var tap = clientToDevice(e.clientX, e.clientY);
        if (tap) sendInput('tap', { x: tap.x, y: tap.y });
      } else {
        var from = clientToDevice(start.x, start.y);
        var to = clientToDevice(e.clientX, e.clientY);
        if (from && to) {
          sendInput('swipe', {
            x1: from.x,
            y1: from.y,
            x2: to.x,
            y2: to.y,
            duration_ms: clamp(Math.round(elapsed), 100, 1500),
          });
        }
      }
      e.preventDefault();
    });
    overlay.addEventListener('pointercancel', function () {
      state.pointerStart = null;
    });
  }

  window.__ldahController = {
    getState: function () {
      return {
        session: state.session
          ? {
              session_id: state.session.sessionId,
              device_id: state.session.deviceId,
              asset_tag: state.session.assetTag,
              display: state.session.display,
              tunnel_endpoint: state.session.tunnelEndpoint,
              ws_scrcpy_url: state.session.wsScrcpyUrl,
            }
          : null,
        lastResult: state.lastResult,
        devices: state.devices,
      };
    },
    // D63 Tools panel hooks.
    getTools: function () {
      return {
        state: state.toolsState,
        apps: state.apps,
        appFilter: state.appFilter,
        toolResult: state.toolResult,
      };
    },
    // D66 approvals screen hooks.
    getApprovals: function () {
      return { approvals: state.approvals, lastDecision: state.lastDecision };
    },
    // D68 release request hook.
    getRelease: function () {
      return { result: state.releaseResult };
    },
    mapDeviceToClient: mapDeviceToClient,
    clientToDevice: clientToDevice,
    layout: layout,
  };

  function init() {
    bindOverlay();
    el('stateBtn').addEventListener('click', function () {
      loadState();
    });
    el('appsBtn').addEventListener('click', function () {
      loadApps();
    });
    el('installBtn').addEventListener('click', function () {
      installApk();
    });
    el('approvalsBtn').addEventListener('click', function () {
      loadApprovals();
    });
    el('releaseBtn').addEventListener('click', function () {
      requestRelease();
    });
    el('appSearch').addEventListener('input', function (e) {
      state.appFilter = e.target.value || '';
      renderApps();
    });
    el('loginBtn').addEventListener('click', function () {
      var token = el('token').value.trim();
      if (!token) {
        el('loginErr').textContent = 'enter the operator token';
        return;
      }
      state.token = token;
      sessionStorage.setItem(TOKEN_KEY, token);
      start();
    });
    el('endBtn').addEventListener('click', function () {
      endSession();
    });
    var saved = sessionStorage.getItem(TOKEN_KEY);
    if (saved) {
      state.token = saved;
      start();
    } else {
      setText('conn', 'not signed in');
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
