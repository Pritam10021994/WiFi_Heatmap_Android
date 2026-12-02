/**
 * ONT WiFi Heatmap – Google Sheets + Drive backend (Apps Script Web App)
 * ---------------------------------------------------------------------
 * The Android app POSTs JSON here when the tester taps "Sync to server".
 * This script:
 *   • writes one row per heatmap to   Test_Sessions   (master index, 1 row / test)
 *   • writes one row per point to     RSSI_Readings   (long format, easy pivots)
 *   • upserts one row per ONT build   ONT_Registry    (model + firmware + band history)
 *   • keeps                           Dashboard, ONT_History (dropdown lookup), Users, Sync_Log
 *   • stores in Drive  ONT_WiFi_Heatmaps/<ONT model>/<firmware>/
 *        <ont_model>_<ont_Firmware>_<WiFi_Tech>_<Date>.jpg   (heatmap)
 *        …_layout.jpg (uploaded floor plan)   …_raw.json (full unstructured session dump)
 *
 * Setup: see apps-script/README.md (≈3 minutes).
 */

// ===== configuration ==========================================================
var API_KEY = 'MARQUIS-ONT-HEATMAP';        // must match Settings → API key in the app
var ROOT_FOLDER_NAME = 'ONT_WiFi_Heatmaps';
var MAX_USERS = 5;
var PASS_COVERAGE = 80;                      // % of floor area ≥ −67 dBm for PASS
var MARGINAL_COVERAGE = 60;

var SHEETS = {
  DASH: 'Dashboard',
  SESSIONS: 'Test_Sessions',
  READINGS: 'RSSI_Readings',
  REGISTRY: 'ONT_Registry',
  HISTORY: 'ONT_History',
  USERS: 'Users',
  LOG: 'Sync_Log',
  CD_RUNS: 'CD_Runs',
  CD_ITER: 'CD_Iterations'
};

var SESSION_HEADERS = [
  'Session ID', 'Test Date', 'ONT Model', 'ONT Firmware', 'WiFi Tech', 'Channel', 'Freq (MHz)', 'Ch Width (MHz)',
  'WiFi Standard', 'SSID', 'BSSID', 'ONT Serial', 'Site / Location', 'Tester', 'Phone Model', 'Phone Firmware',
  'Test Start', 'Test End', 'Points', 'Avg RSSI (dBm)', 'Min RSSI', 'Max RSSI', 'Coverage ≥-67 (%)', 'Coverage ≥-75 (%)',
  'Path-loss n', 'Wall loss (dB)', 'Verdict', 'Heatmap', 'Drive Folder', 'Raw JSON', 'Synced At', 'Notes',
  'Avg DL (Mbps)', 'Avg UL (Mbps)', 'Throughput server', 'DL Heatmap', 'UL Heatmap'
];

var READING_HEADERS = [
  'Session ID', 'ONT Model', 'ONT Firmware', 'WiFi Tech', 'Test Date', 'Point', 'X (norm)', 'Y (norm)',
  'Avg RSSI', 'Min', 'Max', 'Median', 'Std Dev', 'Samples', 'Quality', 'Avg Link (Mbps)', 'Channel', 'Freq (MHz)',
  'BSSID', 'Roamed', 'Captured At', 'Cell RAT', 'Cell PCI', 'Cell RSRP', 'Cell RSRQ', 'Cell SINR',
  'DL (Mbps)', 'UL (Mbps)', 'Throughput error', 'Ping (ms)', 'Jitter (ms)'
];

var REGISTRY_HEADERS = [
  'Key', 'ONT Model', 'ONT Firmware', 'WiFi Tech', 'First Tested', 'Last Tested', 'Tests', 'Best Coverage ≥-67 (%)',
  'Latest Coverage ≥-67 (%)', 'Latest Avg RSSI', 'Latest Verdict', 'Latest Heatmap'
];

var USER_HEADERS = ['User ID', 'Password', 'Role (admin/tester)', 'Active (TRUE/FALSE)', 'Notes'];
var LOG_HEADERS = ['Timestamp', 'Action', 'Session ID', 'Tester', 'Result', 'Message'];

// Test Case 3 – Wi-Fi connect / disconnect (one row per device run, one row per iteration)
var CD_RUN_HEADERS = [
  'Run ID', 'Device ID', 'Device', 'Model', 'Android', 'Phone firmware', 'Tester', 'Source', 'SSID', 'Band', 'Channel',
  'BSSID', 'Client MAC', 'Baseline RSSI', 'Start', 'End', 'Planned', 'Done', 'Pass', 'Fail', 'Success %',
  'Avg auto-connect (ms)', 'Min auto-connect (ms)', 'Max auto-connect (ms)', 'Avg IPv4 (ms)', 'Avg IPv6 (ms)',
  'Avg ping4 (ms)', 'Avg ping6 (ms)', 'Ping4 loss %', 'Ping6 loss %', 'Most common failure', 'Config', 'Status', 'Raw JSON', 'Synced At',
  // v4 (appended so older rows stay aligned)
  'ONT model', 'ONT firmware', 'ONT serial', 'Auto-connect pass/fail', 'IPv4 address pass/fail', 'IPv4 ping pass/fail',
  'IPv6 address pass/fail', 'IPv6 ping pass/fail', 'Lower-layer logs', 'Report PDF', 'Log file',
  'Root causes'
];
// must match CdExport.ITERATION_HEADERS in the Android protocol module (the app also sends them)
var CD_ITER_HEADERS = [
  'Device', 'Device ID', 'Model', 'Run ID', 'Source', 'Iteration', 'Started', 'Result', 'Fail stage', 'Reason', 'Warnings',
  'OFF confirm (ms)', 'OFF held (s)', 'Radio ON (ms)', 'Auto-connect (ms)', 'IPv4 (ms from ON)', 'IPv4 (ms after assoc)',
  'IPv6 (ms from ON)', 'IPv6 (ms after assoc)', 'Validated (ms)', 'SSID', 'BSSID', 'Band', 'Channel', 'RSSI', 'Link (Mbps)',
  'Client MAC', 'IPv4', 'IPv6 (global)', 'Gateway', 'DNS', 'DHCP server', 'Lease (s)',
  'Ping4 target', 'Ping4 sent', 'Ping4 recv', 'Ping4 loss %', 'Ping4 min', 'Ping4 avg', 'Ping4 max', 'Ping4 first reply (ms)', 'Ping4 total (ms)', 'Ping4 reason',
  'Ping6 target', 'Ping6 sent', 'Ping6 recv', 'Ping6 loss %', 'Ping6 min', 'Ping6 avg', 'Ping6 max', 'Ping6 first reply (ms)', 'Ping6 total (ms)', 'Ping6 reason',
  'Timeline', 'Lower-layer cause', 'Lower-layer log lines',
  // v5 – root-cause engine
  'Root cause code', 'Root cause', 'Root-cause category', 'Root-cause owner', 'Root-cause confidence', 'Root-cause evidence', 'Recommended fix',
  'Assoc BSSID'
];

// ===== entry points ===========================================================

function doGet() {
  return json_({ ok: true, message: 'ONT WiFi Heatmap backend is running', sheet: ss_().getUrl() });
}

function doPost(e) {
  var body;
  try {
    body = JSON.parse(e.postData.contents);
  } catch (err) {
    return json_({ ok: false, message: 'Bad JSON: ' + err });
  }
  if (body.apiKey !== API_KEY) return json_({ ok: false, message: 'Invalid API key' });

  try {
    ensureSetup_();
    switch (body.action) {
      case 'ping':
        return json_({ ok: true, message: 'Connected to "' + ss_().getName() + '"' });
      case 'users':
        return json_({ ok: true, users: listUsers_() });
      case 'sync':
        return json_(syncSession_(body));
      case 'sync_cd':
        return json_(syncCd_(body));
      default:
        return json_({ ok: false, message: 'Unknown action ' + body.action });
    }
  } catch (err) {
    log_(body.action, body.sessionId, '', 'ERROR', String(err && err.stack || err));
    return json_({ ok: false, message: String(err) });
  }
}

/** Run once from the editor (▶ setup) to build all tabs, formatting and the Drive folder. */
function setup() {
  ensureSetup_(true);
  SpreadsheetApp.getUi && Logger.log('Setup complete: ' + ss_().getUrl());
}

// ===== sync ===================================================================

function syncSession_(b) {
  var lock = LockService.getScriptLock();
  lock.waitLock(30000);
  try {
    var s = b.summary || {};
    var tz = Session.getScriptTimeZone();
    var testStart = parseTs_(s.testStart);
    var testEnd = parseTs_(s.testEnd);
    var verdict = verdict_(Number(s.coverageGood || 0));

    // ---------- Drive
    var folder = ontFolder_(s.ontModel, s.ontFirmware);
    trashPrevious_(folder, b.sessionId);
    var base = safeName_(b.fileBaseName || [s.ontModel, s.ontFirmware, String(s.wifiTech).replace(/\s/g, ''),
      Utilities.formatDate(testStart || new Date(), tz, 'yyyy-MM-dd')].join('_'));
    var heatName = uniqueName_(folder, base, '.jpg', tz);

    var heatFile = null, layoutFile = null, rawFile = null;
    if (b.heatmapJpeg) {
      heatFile = folder.createFile(Utilities.newBlob(Utilities.base64Decode(b.heatmapJpeg), 'image/jpeg', heatName + '.jpg'));
      heatFile.setDescription(b.sessionId);
    }
    if (b.floorPlanJpeg) {
      layoutFile = folder.createFile(Utilities.newBlob(Utilities.base64Decode(b.floorPlanJpeg), 'image/jpeg', heatName + '_layout.jpg'));
      layoutFile.setDescription(b.sessionId);
    }
    if (b.rawJson) {
      rawFile = folder.createFile(Utilities.newBlob(b.rawJson, 'application/json', heatName + '_raw.json'));
      rawFile.setDescription(b.sessionId);
    }
    // Test Case 2 – throughput heatmaps
    var dlFile = null, ulFile = null;
    if (b.heatmapDlJpeg) {
      dlFile = folder.createFile(Utilities.newBlob(Utilities.base64Decode(b.heatmapDlJpeg), 'image/jpeg', heatName + '_DL.jpg'));
      dlFile.setDescription(b.sessionId);
    }
    if (b.heatmapUlJpeg) {
      ulFile = folder.createFile(Utilities.newBlob(Utilities.base64Decode(b.heatmapUlJpeg), 'image/jpeg', heatName + '_UL.jpg'));
      ulFile.setDescription(b.sessionId);
    }

    // ---------- Test_Sessions (upsert by Session ID)
    var sh = sheet_(SHEETS.SESSIONS);
    var row = [
      b.sessionId, testStart ? dateOnly_(testStart) : '', s.ontModel, s.ontFirmware, s.wifiTech, num_(s.channel),
      num_(s.frequencyMhz), num_(s.channelWidthMhz), s.wifiStandard, s.ssid, s.bssid, s.ontSerial, s.site, s.tester,
      s.phoneModel, s.phoneFirmware, testStart || s.testStart, testEnd || s.testEnd, num_(s.points), num_(s.avgRssi),
      num_(s.minRssi), num_(s.maxRssi), num_(s.coverageGood), num_(s.coverageFair), num_(s.pathLossN), num_(s.wallLossDb),
      verdict,
      heatFile ? '=HYPERLINK("' + heatFile.getUrl() + '","' + heatName + '.jpg")' : '',
      '=HYPERLINK("' + folder.getUrl() + '","Open folder")',
      rawFile ? '=HYPERLINK("' + rawFile.getUrl() + '","raw.json")' : '',
      new Date(), s.notes || '',
      num_(s.avgDlMbps), num_(s.avgUlMbps), s.tputServer || '',
      dlFile ? '=HYPERLINK("' + dlFile.getUrl() + '","' + heatName + '_DL.jpg")' : '',
      ulFile ? '=HYPERLINK("' + ulFile.getUrl() + '","' + heatName + '_UL.jpg")' : ''
    ];
    var existing = findRow_(sh, 1, b.sessionId);
    if (existing > 0) sh.getRange(existing, 1, 1, row.length).setValues([row]);
    else sh.appendRow(row);

    // ---------- RSSI_Readings (replace rows of this session)
    var rs = sheet_(SHEETS.READINGS);
    deleteRowsWhere_(rs, 1, b.sessionId);
    var readings = (b.readings || []).map(function (r) {
      return [
        b.sessionId, s.ontModel, s.ontFirmware, s.wifiTech, testStart ? dateOnly_(testStart) : '', num_(r.point),
        num_(r.x), num_(r.y), num_(r.avg), num_(r.min), num_(r.max), num_(r.median), num_(r.std), num_(r.samples),
        r.quality, num_(r.linkMbps), num_(r.channel), num_(r.freq), r.bssid, r.roamed ? 'YES' : '', parseTs_(r.time) || r.time,
        r.cellRat, r.cellPci, r.cellRsrp, r.cellRsrq, r.cellSinr,
        num_(r.dlMbps), num_(r.ulMbps), r.tputError || '', num_(r.pingMs), num_(r.jitterMs)
      ];
    });
    if (readings.length) rs.getRange(rs.getLastRow() + 1, 1, readings.length, READING_HEADERS.length).setValues(readings);

    // ---------- ONT_Registry (one row per model + firmware + band)
    upsertRegistry_(s, testStart, verdict, heatFile, heatName);

    // ---------- History dropdown refresh + log
    refreshHistoryValidation_();
    log_('sync', b.sessionId, s.tester, 'OK', heatName + ' · ' + readings.length + ' readings');

    return {
      ok: true,
      message: 'Saved ' + heatName + '.jpg and ' + readings.length + ' readings',
      heatmapUrl: heatFile ? heatFile.getUrl() : '',
      folderUrl: folder.getUrl(),
      sheetUrl: ss_().getUrl()
    };
  } finally {
    lock.releaseLock();
  }
}

// ===== Test Case 3 sync ======================================================

function syncCd_(b) {
  var lock = LockService.getScriptLock();
  lock.waitLock(30000);
  try {
    var r = b.run || {};
    var tz = Session.getScriptTimeZone();
    var start = parseTs_(r.start);

    // raw JSON → Drive / ONT_WiFi_Heatmaps / ConnectDisconnect / <date>
    var day = Utilities.formatDate(start || new Date(), tz, 'yyyy-MM-dd');
    var folder = child_(child_(rootFolder_(), 'ConnectDisconnect'), day);
    var tag = r.runId + '|' + r.deviceId;
    trashPrevious_(folder, tag);
    var raw = null;
    if (b.rawJson) {
      raw = folder.createFile(Utilities.newBlob(b.rawJson, 'application/json', safeName_(r.deviceName) + '_' + safeName_(r.runId) + '.json'));
      raw.setDescription(tag);
    }
    var base = safeName_(r.deviceName) + '_' + safeName_(r.runId);
    var pdf = null, logf = null;
    if (b.pdfBase64) {
      pdf = folder.createFile(Utilities.newBlob(Utilities.base64Decode(b.pdfBase64), 'application/pdf', base + '_report.pdf'));
      pdf.setDescription(tag);
    }
    if (b.logText) {
      logf = folder.createFile(Utilities.newBlob(b.logText, 'text/plain', base + '_lowerlayer.log'));
      logf.setDescription(tag);
    }

    // CD_Runs (upsert by Run ID + Device ID)
    var sh = sheet_(SHEETS.CD_RUNS);
    var row = [
      r.runId, r.deviceId, r.deviceName, r.deviceModel, r.android, r.firmware, r.tester, r.source, r.ssid, r.band, num_(r.channel),
      r.bssid, r.clientMac, num_(r.baselineRssi), start || r.start, parseTs_(r.end) || r.end, num_(r.planned), num_(r.done),
      num_(r.passed), num_(r.failed), num_(r.successPct), num_(r.avgConnectMs), num_(r.minConnectMs), num_(r.maxConnectMs),
      num_(r.avgIpv4Ms), num_(r.avgIpv6Ms), num_(r.avgPing4Ms), num_(r.avgPing6Ms), num_(r.ping4LossPct), num_(r.ping6LossPct),
      r.topReason || '', r.config || '', r.stoppedReason || '',
      raw ? '=HYPERLINK("' + raw.getUrl() + '","raw.json")' : '', new Date(),
      r.ontModel || '', r.ontFirmware || '', r.ontSerial || '', r.connectRatio || '', r.ipv4Ratio || '', r.ping4Ratio || '',
      r.ipv6Ratio || '', r.ping6Ratio || '', r.logCapture || '',
      pdf ? '=HYPERLINK("' + pdf.getUrl() + '","report.pdf")' : '',
      logf ? '=HYPERLINK("' + logf.getUrl() + '","lowerlayer.log")' : '',
      r.rootCauses || ''
    ];
    if (sh.getLastColumn() < row.length) {
      ensureCols_(sh, row.length);
      sh.getRange(1, 1, 1, CD_RUN_HEADERS.length).setValues([CD_RUN_HEADERS]);
    }
    var at = findRow2_(sh, r.runId, r.deviceId);
    if (at > 0) sh.getRange(at, 1, 1, row.length).setValues([row]);
    else sh.appendRow(row);

    // CD_Iterations (replace rows of this device run)
    var it = sheet_(SHEETS.CD_ITER);
    var headers = b.headers && b.headers.length ? b.headers : CD_ITER_HEADERS;
    if (it.getLastColumn() < headers.length || String(it.getRange(1, 1).getValue()) !== String(headers[0])) {
      ensureCols_(it, headers.length);
      it.getRange(1, 1, 1, headers.length).setValues([headers]);
    }
    deleteRowsWhere2_(it, 4, r.runId, 2, r.deviceId);
    var rows = (b.rows || []).map(function (x) {
      return x.map(function (v, i) {
        if (v === null || v === undefined) return '';
        if (headers[i] === 'Started') return parseTs_(v) || v;
        return v;
      });
    });
    if (rows.length) it.getRange(it.getLastRow() + 1, 1, rows.length, headers.length).setValues(rows);

    log_('sync_cd', r.runId, r.deviceName, 'OK', rows.length + ' iterations · ' + r.successPct + '% pass');
    return { ok: true, message: 'Saved ' + rows.length + ' iterations for ' + r.deviceName, rawUrl: raw ? raw.getUrl() : '',
      pdfUrl: pdf ? pdf.getUrl() : '', logUrl: logf ? logf.getUrl() : '' };
  } finally {
    lock.releaseLock();
  }
}

function findRow2_(sh, v1, v2) {
  var last = sh.getLastRow();
  if (last < 2) return -1;
  var vals = sh.getRange(2, 1, last - 1, 2).getValues();
  for (var i = 0; i < vals.length; i++) if (String(vals[i][0]) === String(v1) && String(vals[i][1]) === String(v2)) return i + 2;
  return -1;
}

function deleteRowsWhere2_(sh, colA, valA, colB, valB) {
  var last = sh.getLastRow();
  if (last < 2) return;
  var a = sh.getRange(2, colA, last - 1, 1).getValues();
  var b = sh.getRange(2, colB, last - 1, 1).getValues();
  for (var i = a.length - 1; i >= 0; i--) {
    if (String(a[i][0]) === String(valA) && String(b[i][0]) === String(valB)) {
      var end = i;
      while (i - 1 >= 0 && String(a[i - 1][0]) === String(valA) && String(b[i - 1][0]) === String(valB)) i--;
      sh.deleteRows(i + 2, end - i + 1);
    }
  }
}

function upsertRegistry_(s, testStart, verdict, heatFile, heatName) {
  var sh = sheet_(SHEETS.REGISTRY);
  var key = [s.ontModel, s.ontFirmware, s.wifiTech].join(' | ');
  var r = findRow_(sh, 1, key);
  var cov = num_(s.coverageGood);
  var link = heatFile ? '=HYPERLINK("' + heatFile.getUrl() + '","' + heatName + '")' : '';
  if (r > 0) {
    var vals = sh.getRange(r, 1, 1, REGISTRY_HEADERS.length).getValues()[0];
    var tests = Number(vals[6] || 0) + 1;
    var best = Math.max(Number(vals[7] || 0), cov || 0);
    var first = vals[4] || testStart;
    sh.getRange(r, 1, 1, REGISTRY_HEADERS.length).setValues([[
      key, s.ontModel, s.ontFirmware, s.wifiTech, first, testStart, tests, best, cov, num_(s.avgRssi), verdict, link
    ]]);
  } else {
    sh.appendRow([key, s.ontModel, s.ontFirmware, s.wifiTech, testStart, testStart, 1, cov, cov, num_(s.avgRssi), verdict, link]);
  }
}

// ===== users ==================================================================

function listUsers_() {
  var sh = sheet_(SHEETS.USERS);
  var last = sh.getLastRow();
  if (last < 2) return [];
  var rows = sh.getRange(2, 1, last - 1, 4).getValues();
  var out = [];
  rows.forEach(function (r) {
    var id = String(r[0] || '').trim().toLowerCase();
    var pw = String(r[1] || '');
    var active = r[3] === '' || r[3] === true || String(r[3]).toUpperCase() === 'TRUE';
    if (id && pw && active && out.length < MAX_USERS) {
      out.push({ userId: id, passwordHash: hash_(id, pw), role: String(r[2] || 'tester').toLowerCase() === 'admin' ? 'admin' : 'tester' });
    }
  });
  return out;
}

/** Same salted SHA-256 as the Android app (UserStore.hash). */
function hash_(id, pw) {
  var bytes = Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, 'wifiheatmap:' + id + ':' + pw, Utilities.Charset.UTF_8);
  return bytes.map(function (b) { var v = (b < 0 ? b + 256 : b).toString(16); return v.length === 1 ? '0' + v : v; }).join('');
}

// ===== setup & formatting =====================================================

function ensureSetup_(force) {
  var props = PropertiesService.getScriptProperties();
  if (!force && props.getProperty('SETUP_V') === '5') return;
  var ss = ss_();

  var sessions = makeSheet_(SHEETS.SESSIONS, SESSION_HEADERS, '#1E3A8A');
  var readings = makeSheet_(SHEETS.READINGS, READING_HEADERS, '#0E7490');
  var registry = makeSheet_(SHEETS.REGISTRY, REGISTRY_HEADERS, '#065F46');
  var users = makeSheet_(SHEETS.USERS, USER_HEADERS, '#7C2D12');
  makeSheet_(SHEETS.LOG, LOG_HEADERS, '#374151');
  var cdRuns = makeSheet_(SHEETS.CD_RUNS, CD_RUN_HEADERS, '#92400E');
  var cdIter = makeSheet_(SHEETS.CD_ITER, CD_ITER_HEADERS, '#B45309');
  cdRuns.getRange('O2:P').setNumberFormat('yyyy-mm-dd hh:mm:ss');
  cdRuns.getRange('AI2:AI').setNumberFormat('yyyy-mm-dd hh:mm');
  cdIter.getRange('G2:G').setNumberFormat('yyyy-mm-dd hh:mm:ss');
  cdRuns.setConditionalFormatRules([
    SpreadsheetApp.newConditionalFormatRule().whenNumberGreaterThanOrEqualTo(95).setBackground('#D1FAE5').setRanges([cdRuns.getRange('U2:U')]).build(),
    SpreadsheetApp.newConditionalFormatRule().whenNumberLessThan(80).setBackground('#FEE2E2').setRanges([cdRuns.getRange('U2:U')]).build(),
    SpreadsheetApp.newConditionalFormatRule().whenNumberBetween(80, 95).setBackground('#FEF3C7').setRanges([cdRuns.getRange('U2:U')]).build()
  ]);
  cdIter.setConditionalFormatRules([
    SpreadsheetApp.newConditionalFormatRule().whenTextEqualTo('PASS').setBackground('#D1FAE5').setFontColor('#065F46').setRanges([cdIter.getRange('H2:H')]).build(),
    SpreadsheetApp.newConditionalFormatRule().whenTextEqualTo('FAIL').setBackground('#FEE2E2').setFontColor('#991B1B').setRanges([cdIter.getRange('H2:H')]).build()
  ]);
  cdIter.setColumnWidth(10, 360);
  cdIter.setColumnWidth(CD_ITER_HEADERS.length, 480);

  if (users.getLastRow() < 2) {
    users.appendRow(['admin', 'admin@123', 'admin', true, 'Change this password, then Settings → Pull users in the app']);
  }
  users.getRange(2, 4, MAX_USERS, 1).insertCheckboxes();
  users.getRange(MAX_USERS + 3, 1).setValue('Only the first ' + MAX_USERS + ' active users are sent to the app.')
    .setFontColor('#6B7280').setFontStyle('italic');

  // number formats
  sessions.getRange('B2:B').setNumberFormat('yyyy-mm-dd');
  sessions.getRange('Q2:R').setNumberFormat('yyyy-mm-dd hh:mm:ss');
  sessions.getRange('AE2:AE').setNumberFormat('yyyy-mm-dd hh:mm');
  readings.getRange('E2:E').setNumberFormat('yyyy-mm-dd');
  readings.getRange('U2:U').setNumberFormat('yyyy-mm-dd hh:mm:ss');
  registry.getRange('E2:F').setNumberFormat('yyyy-mm-dd hh:mm');

  // conditional formatting: RSSI colour scale + verdict colours
  var rules = [];
  rules.push(rssiScale_(sessions.getRange('T2:V')));
  rules.push(SpreadsheetApp.newConditionalFormatRule().whenTextEqualTo('PASS').setBackground('#D1FAE5').setFontColor('#065F46').setRanges([sessions.getRange('AA2:AA')]).build());
  rules.push(SpreadsheetApp.newConditionalFormatRule().whenTextEqualTo('MARGINAL').setBackground('#FEF3C7').setFontColor('#92400E').setRanges([sessions.getRange('AA2:AA')]).build());
  rules.push(SpreadsheetApp.newConditionalFormatRule().whenTextEqualTo('FAIL').setBackground('#FEE2E2').setFontColor('#991B1B').setRanges([sessions.getRange('AA2:AA')]).build());
  sessions.setConditionalFormatRules(rules);
  readings.setConditionalFormatRules([rssiScale_(readings.getRange('I2:K'))]);
  registry.setConditionalFormatRules([
    SpreadsheetApp.newConditionalFormatRule().whenTextEqualTo('PASS').setBackground('#D1FAE5').setRanges([registry.getRange('K2:K')]).build(),
    SpreadsheetApp.newConditionalFormatRule().whenTextEqualTo('FAIL').setBackground('#FEE2E2').setRanges([registry.getRange('K2:K')]).build()
  ]);
  [[sessions, SESSION_HEADERS], [readings, READING_HEADERS], [cdRuns, CD_RUN_HEADERS], [cdIter, CD_ITER_HEADERS]].forEach(function (p) {
    var f = p[0].getFilter();
    if (f && f.getRange().getNumColumns() < p[1].length) { f.remove(); f = null; }
    if (!f) p[0].getRange(1, 1, Math.max(2, p[0].getMaxRows()), p[1].length).createFilter();
  });

  buildDashboard_();
  buildHistory_();
  rootFolder_();

  // tab order
  [SHEETS.DASH, SHEETS.SESSIONS, SHEETS.HISTORY, SHEETS.REGISTRY, SHEETS.READINGS, SHEETS.CD_RUNS, SHEETS.CD_ITER, SHEETS.USERS, SHEETS.LOG]
    .forEach(function (n, i) { var sh = ss.getSheetByName(n); if (sh) { ss.setActiveSheet(sh); ss.moveActiveSheet(i + 1); } });
  var def = ss.getSheetByName('Sheet1');
  if (def && def.getLastRow() === 0 && ss.getSheets().length > 1) ss.deleteSheet(def);

  props.setProperty('SETUP_V', '5');
}

function makeSheet_(name, headers, color) {
  var ss = ss_();
  var sh = ss.getSheetByName(name) || ss.insertSheet(name);
  ensureCols_(sh, headers.length);
  sh.getRange(1, 1, 1, headers.length).setValues([headers])
    .setFontWeight('bold').setFontColor('#FFFFFF').setBackground(color).setWrap(true).setVerticalAlignment('middle');
  sh.setFrozenRows(1);
  sh.setRowHeight(1, 36);
  if (sh.getMaxColumns() > headers.length) sh.deleteColumns(headers.length + 1, sh.getMaxColumns() - headers.length);
  sh.setColumnWidths(1, headers.length, 120);
  return sh;
}

function ensureCols_(sh, n) {
  if (sh.getMaxColumns() < n) sh.insertColumnsAfter(sh.getMaxColumns(), n - sh.getMaxColumns());
}

function rssiScale_(range) {
  return SpreadsheetApp.newConditionalFormatRule()
    .setGradientMinpointWithValue('#3B4BDB', SpreadsheetApp.InterpolationType.NUMBER, '-85')
    .setGradientMidpointWithValue('#E9E23C', SpreadsheetApp.InterpolationType.NUMBER, '-67')
    .setGradientMaxpointWithValue('#EF4B4B', SpreadsheetApp.InterpolationType.NUMBER, '-40')
    .setRanges([range]).build();
}

function col_(headers, name) { return colLetter_(headers.indexOf(name) + 1); }

function colLetter_(n) {
  var s = '';
  while (n > 0) { var m = (n - 1) % 26; s = String.fromCharCode(65 + m) + s; n = Math.floor((n - 1) / 26); }
  return s;
}

function buildDashboard_() {
  var ss = ss_();
  var sh = ss.getSheetByName(SHEETS.DASH) || ss.insertSheet(SHEETS.DASH);
  sh.clear();
  var S = SHEETS.SESSIONS;
  var last = colLetter_(SESSION_HEADERS.length);
  sh.getRange('A1').setValue('ONT WiFi Heatmap – Dashboard').setFontSize(18).setFontWeight('bold').setFontColor('#1E3A8A');
  sh.getRange('A2').setValue('Auto-updates on every sync from the Android app. Thresholds: PASS ≥ ' + PASS_COVERAGE +
    '% area at ≥ −67 dBm, MARGINAL ≥ ' + MARGINAL_COVERAGE + '%.').setFontColor('#6B7280');

  var kpi = [
    ['Heatmaps recorded', '=COUNTA(' + S + '!A2:A)'],
    ['ONT builds tested (model+FW+band)', '=COUNTA(' + SHEETS.REGISTRY + '!A2:A)'],
    ['Avg coverage ≥ −67 dBm (%)', '=IFERROR(ROUND(AVERAGE(' + S + '!' + col_(SESSION_HEADERS, 'Coverage ≥-67 (%)') + '2:' + col_(SESSION_HEADERS, 'Coverage ≥-67 (%)') + '),1),0)'],
    ['PASS / MARGINAL / FAIL', '=COUNTIF(' + S + '!AA2:AA,"PASS")&" / "&COUNTIF(' + S + '!AA2:AA,"MARGINAL")&" / "&COUNTIF(' + S + '!AA2:AA,"FAIL")'],
    ['RSSI readings stored', '=COUNTA(' + SHEETS.READINGS + '!A2:A)'],
    ['Last sync', '=IFERROR(TEXT(MAX(' + S + '!AE2:AE),"yyyy-mm-dd hh:mm"),"—")'],
    ['Avg download / upload (Mbps)', '=IFERROR(ROUND(AVERAGE(' + S + '!AG2:AG),0),"—")&" / "&IFERROR(ROUND(AVERAGE(' + S + '!AH2:AH),0),"—")'],
    ['Connect-disconnect runs (devices)', '=COUNTA(' + SHEETS.CD_RUNS + '!A2:A)'],
    ['Connect-disconnect iterations · pass %', '=COUNTA(' + SHEETS.CD_ITER + '!A2:A)&" · "&IFERROR(ROUND(COUNTIF(' + SHEETS.CD_ITER + '!H2:H,"PASS")/COUNTA(' + SHEETS.CD_ITER + '!H2:H)*100,1),0)&"%"'],
    ['Avg auto-connect (ms)', '=IFERROR(ROUND(AVERAGE(' + SHEETS.CD_ITER + '!O2:O),0),"—")']
  ];
  sh.getRange(4, 1, kpi.length, 2).setValues(kpi);
  sh.getRange(4, 1, kpi.length, 1).setFontColor('#374151');
  sh.getRange(4, 2, kpi.length, 1).setFontWeight('bold').setFontSize(13).setHorizontalAlignment('left');

  // per ONT build summary via QUERY
  var c = function (n) { return col_(SESSION_HEADERS, n); };
  sh.getRange('A17').setValue('Per ONT build (latest first)').setFontWeight('bold').setFontSize(13);
  var q = '=IFERROR(QUERY(' + S + '!A1:' + last + ', "select ' + c('ONT Model') + ', ' + c('ONT Firmware') + ', ' + c('WiFi Tech') +
    ', count(' + c('Session ID') + '), avg(' + c('Avg RSSI (dBm)') + '), avg(' + c('Coverage ≥-67 (%)') + '), max(' + c('Test Start') +
    ') where ' + c('Session ID') + ' is not null group by ' + c('ONT Model') + ', ' + c('ONT Firmware') + ', ' + c('WiFi Tech') +
    ' order by max(' + c('Test Start') + ') desc label count(' + c('Session ID') + ') \'Tests\', avg(' + c('Avg RSSI (dBm)') +
    ') \'Avg RSSI\', avg(' + c('Coverage ≥-67 (%)') + ') \'Avg coverage %\', max(' + c('Test Start') + ') \'Last test\'", 1),"No data yet")';
  sh.getRange('A18').setFormula(q);
  sh.getRange('A18:G18').setFontWeight('bold').setBackground('#E0E7FF');

  sh.getRange('I17').setValue('Latest 10 heatmaps').setFontWeight('bold').setFontSize(13);
  sh.getRange('I18').setFormula('=IFERROR(QUERY(' + S + '!A1:' + last + ', "select ' + c('Test Start') + ', ' + c('ONT Model') + ', ' + c('ONT Firmware') +
    ', ' + c('WiFi Tech') + ', ' + c('Coverage ≥-67 (%)') + ', ' + c('Verdict') + ', ' + c('Tester') + ' where ' + c('Session ID') +
    ' is not null order by ' + c('Test Start') + ' desc limit 10", 1),"No data yet")');
  sh.getRange('I18:O18').setFontWeight('bold').setBackground('#E0E7FF');
  sh.setColumnWidth(1, 260);
  sh.setColumnWidths(2, 14, 120);
  sh.setFrozenRows(2);
}

function buildHistory_() {
  var ss = ss_();
  var sh = ss.getSheetByName(SHEETS.HISTORY) || ss.insertSheet(SHEETS.HISTORY);
  sh.clear();
  var S = SHEETS.SESSIONS;
  var last = colLetter_(SESSION_HEADERS.length);
  sh.getRange('A1').setValue('ONT model').setFontWeight('bold');
  sh.getRange('A2').setValue('Firmware (blank = all)').setFontWeight('bold');
  sh.getRange('A3').setValue('WiFi tech (blank = all)').setFontWeight('bold');
  sh.getRange('B1:B3').setBackground('#FEF9C3');
  sh.getRange('D1').setValue('Pick an ONT model (and optionally firmware / band) to trace every heatmap ever recorded for it.')
    .setFontColor('#6B7280');
  ensureCols_(sh, SESSION_HEADERS.length);
  sh.getRange(5, 1, 1, SESSION_HEADERS.length).setValues([SESSION_HEADERS])
    .setFontWeight('bold').setFontColor('#FFFFFF').setBackground('#1E3A8A');
  var startIdx = SESSION_HEADERS.indexOf('Test Start') + 1;
  sh.getRange('A6').setFormula('=IF($B$1="","Select an ONT model in B1",IFERROR(SORT(FILTER(' + S + '!A2:' + last +
    ',' + S + '!C2:C=$B$1,($B$2="")+(' + S + '!D2:D=$B$2),($B$3="")+(' + S + '!E2:E=$B$3)),' + startIdx + ',FALSE),"No tests for this ONT yet"))');
  sh.setFrozenRows(5);
  sh.setColumnWidth(1, 180);
  refreshHistoryValidation_();
}

function refreshHistoryValidation_() {
  var ss = ss_();
  var sh = ss.getSheetByName(SHEETS.HISTORY);
  var reg = ss.getSheetByName(SHEETS.REGISTRY);
  if (!sh || !reg) return;
  sh.getRange('B1').setDataValidation(SpreadsheetApp.newDataValidation().requireValueInRange(reg.getRange('B2:B'), true).setAllowInvalid(true).build());
  sh.getRange('B2').setDataValidation(SpreadsheetApp.newDataValidation().requireValueInRange(reg.getRange('C2:C'), true).setAllowInvalid(true).build());
  sh.getRange('B3').setDataValidation(SpreadsheetApp.newDataValidation().requireValueInList(['2.4 GHz', '5 GHz'], true).setAllowInvalid(true).build());
}

// ===== Drive helpers ==========================================================

function rootFolder_() {
  var props = PropertiesService.getScriptProperties();
  var id = props.getProperty('ROOT_FOLDER_ID');
  if (id) { try { return DriveApp.getFolderById(id); } catch (e) { /* recreate */ } }
  var it = DriveApp.getFoldersByName(ROOT_FOLDER_NAME);
  var f = it.hasNext() ? it.next() : DriveApp.createFolder(ROOT_FOLDER_NAME);
  props.setProperty('ROOT_FOLDER_ID', f.getId());
  return f;
}

function child_(parent, name) {
  var it = parent.getFoldersByName(name);
  return it.hasNext() ? it.next() : parent.createFolder(name);
}

function ontFolder_(model, fw) {
  return child_(child_(rootFolder_(), safeName_(model || 'Unknown_ONT')), safeName_(fw || 'Unknown_FW'));
}

/** Re-sync replaces the files of the same session instead of duplicating them. */
function trashPrevious_(folder, sessionId) {
  var files = folder.getFiles();
  while (files.hasNext()) {
    var f = files.next();
    if (f.getDescription() === sessionId) f.setTrashed(true);
  }
}

function uniqueName_(folder, base, ext, tz) {
  if (!folder.getFilesByName(base + ext).hasNext()) return base;
  return base + '_' + Utilities.formatDate(new Date(), tz, 'HHmmss');
}

function safeName_(s) {
  return String(s || '').trim().replace(/[^A-Za-z0-9._-]+/g, '-').replace(/^-+|-+$/g, '') || 'NA';
}

// ===== misc helpers ===========================================================

function ss_() {
  var id = PropertiesService.getScriptProperties().getProperty('SHEET_ID');
  return id ? SpreadsheetApp.openById(id) : SpreadsheetApp.getActiveSpreadsheet();
}

function sheet_(name) {
  var sh = ss_().getSheetByName(name);
  if (!sh) { ensureSetup_(true); sh = ss_().getSheetByName(name); }
  return sh;
}

function findRow_(sh, col, value) {
  var last = sh.getLastRow();
  if (last < 2) return -1;
  var vals = sh.getRange(2, col, last - 1, 1).getValues();
  for (var i = 0; i < vals.length; i++) if (String(vals[i][0]) === String(value)) return i + 2;
  return -1;
}

function deleteRowsWhere_(sh, col, value) {
  var last = sh.getLastRow();
  if (last < 2) return;
  var vals = sh.getRange(2, col, last - 1, 1).getValues();
  // delete bottom-up in contiguous blocks
  var i = vals.length - 1;
  while (i >= 0) {
    if (String(vals[i][0]) === String(value)) {
      var end = i;
      while (i - 1 >= 0 && String(vals[i - 1][0]) === String(value)) i--;
      sh.deleteRows(i + 2, end - i + 1);
    }
    i--;
  }
}

function parseTs_(s) {
  if (!s) return null;
  var m = String(s).match(/^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})/);
  if (!m) return null;
  return new Date(+m[1], +m[2] - 1, +m[3], +m[4], +m[5], +m[6]);
}

function dateOnly_(d) { return new Date(d.getFullYear(), d.getMonth(), d.getDate()); }

function num_(v) {
  if (v === null || v === undefined || v === '') return '';
  var n = Number(v);
  return isNaN(n) ? v : n;
}

function verdict_(cov) {
  if (cov >= PASS_COVERAGE) return 'PASS';
  if (cov >= MARGINAL_COVERAGE) return 'MARGINAL';
  return 'FAIL';
}

function log_(action, sessionId, tester, result, msg) {
  try {
    var sh = ss_().getSheetByName(SHEETS.LOG);
    if (sh) sh.appendRow([new Date(), action || '', sessionId || '', tester || '', result, String(msg).slice(0, 500)]);
  } catch (e) { /* ignore */ }
}

function json_(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}
