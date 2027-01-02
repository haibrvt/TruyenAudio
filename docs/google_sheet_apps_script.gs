/**
 * Google Apps Script cho TruyenAudio (tương thích ngược 100% với bảng Devices cũ).
 *
 * Cách cài đặt / cập nhật trên Google Sheet hiện tại của bạn:
 * 1. Mở Google Sheet đang dùng -> Tiện ích mở rộng (Extensions) -> Apps Script.
 * 2. Dán toàn bộ nội dung file này thay thế code cũ -> bấm Lưu (Ctrl+S).
 * 3. (Tuỳ chọn) Nếu muốn bảo mật API ghi kho truyện, vào Cài đặt dự án (Project Settings)
 *    -> Thuộc tính tập lệnh (Script Properties) -> thêm `SYNC_TOKEN` khớp với GitHub Secret `CATALOG_SYNC_TOKEN`.
 * 4. Bấm Triển khai (Deploy) -> Quản lý các bản triển khai (Manage deployments)
 *    -> biểu tượng Bút chì (Edit) -> Phiên bản: "Phiên bản mới" (New version) -> Triển khai (Deploy).
 *    (Giữ nguyên URL Web App cũ, KHÔNG cần đổi secret TELEMETRY_URL trên GitHub!)
 */

var DEVICES_SHEET = "Devices";
var CATALOG_META_SHEET = "Catalog_Meta";
var CATALOG_GENRES_SHEET = "Catalog_Genres";
var CATALOG_ITEMS_SHEET = "Catalog_Items";
var CATALOG_GENRES_TMP = "Catalog_Genres_Tmp";
var CATALOG_ITEMS_TMP = "Catalog_Items_Tmp";
var ACTIVE_WINDOW_MS = 3 * 24 * 60 * 60 * 1000;

function jsonResponse(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}

function getOrCreateSheet(ss, name, headers, hidden) {
  var sheet = ss.getSheetByName(name);
  if (!sheet) {
    sheet = ss.insertSheet(name);
  }
  if (headers && sheet.getLastRow() === 0) {
    sheet.getRange(1, 1, 1, headers.length).setValues([headers]);
    sheet.getRange(1, 1, 1, headers.length).setFontWeight("bold");
  }
  if (hidden) {
    try { sheet.hideSheet(); } catch (e) {}
  }
  return sheet;
}

function resetSheetWithHeaders(ss, name, headers, hidden) {
  var sheet = ss.getSheetByName(name);
  if (!sheet) {
    sheet = ss.insertSheet(name);
  } else {
    sheet.clearContents();
  }
  sheet.getRange(1, 1, 1, headers.length).setValues([headers]);
  sheet.getRange(1, 1, 1, headers.length).setFontWeight("bold");
  if (hidden) {
    try { sheet.hideSheet(); } catch (e) {}
  }
  return sheet;
}

function doGet(e) {
  var action = (e && e.parameter && e.parameter.action) ? String(e.parameter.action).trim() : "";
  if (action === "catalog") {
    var srcFilter = (e && e.parameter && e.parameter.source) ? String(e.parameter.source).trim() : "";
    return jsonResponse(readCatalogJson(srcFilter));
  }
  if (action === "catalog_meta") {
    return jsonResponse(readCatalogMetaJson());
  }
  return jsonResponse(readDeviceStats());
}

function doPost(e) {
  var body = {};
  try {
    var raw = (e && e.postData && e.postData.contents) ? e.postData.contents : "{}";
    body = JSON.parse(raw);
  } catch (err) {
    return jsonResponse({ ok: false, error: "Invalid JSON" });
  }

  var action = body.action ? String(body.action).trim() : "";
  if (action === "sync_begin" || action === "sync_chunk" || action === "sync_commit") {
    return handleCatalogSync(action, body);
  }

  // Mặc định: giữ nguyên API thống kê thiết bị cũ
  return jsonResponse(upsertDeviceHeartbeat(body));
}

function checkSyncToken(body) {
  var expected = "";
  try {
    expected = PropertiesService.getScriptProperties().getProperty("SYNC_TOKEN") || "";
  } catch (err) {
    expected = "";
  }
  if (!expected) return true;
  return String(body.token || "") === expected;
}

function handleCatalogSync(action, body) {
  if (!checkSyncToken(body)) {
    return jsonResponse({ ok: false, syncAccepted: false, error: "Unauthorized" });
  }

  var lock = LockService.getScriptLock();
  try {
    lock.waitLock(30000);
  } catch (err) {
    return jsonResponse({ ok: false, syncAccepted: false, error: "Busy" });
  }

  try {
    var ss = SpreadsheetApp.getActiveSpreadsheet();
    var props = PropertiesService.getScriptProperties();

    if (action === "sync_begin") {
      resetSheetWithHeaders(ss, CATALOG_GENRES_TMP, ["source", "slug", "name", "count"], true);
      resetSheetWithHeaders(
        ss,
        CATALOG_ITEMS_TMP,
        ["source", "url", "title", "coverUrl", "isFull", "chapterCountText", "genreLabel", "genreSlugs"],
        true
      );
      props.setProperty("STAGING_SYNC_ID", String(body.syncId || ""));
      return jsonResponse({ ok: true, syncAccepted: true, step: "begin" });
    }

    if (action === "sync_chunk") {
      var stagedId = props.getProperty("STAGING_SYNC_ID") || "";
      if (body.syncId && stagedId && String(body.syncId) !== stagedId) {
        return jsonResponse({ ok: false, syncAccepted: false, error: "SyncId mismatch" });
      }
      var srcKey = String(body.source || "").trim();
      if (!srcKey) {
        return jsonResponse({ ok: false, syncAccepted: false, error: "Missing source" });
      }

      if (Array.isArray(body.genres) && body.genres.length > 0) {
        var gSheet = getOrCreateSheet(ss, CATALOG_GENRES_TMP, ["source", "slug", "name", "count"], true);
        var gRows = body.genres.map(function (g) {
          return [srcKey, String(g.slug || ""), String(g.name || ""), Number(g.count || 0)];
        });
        gSheet.getRange(gSheet.getLastRow() + 1, 1, gRows.length, 4).setValues(gRows);
      }

      var addedItems = 0;
      if (Array.isArray(body.items) && body.items.length > 0) {
        var iSheet = getOrCreateSheet(
          ss,
          CATALOG_ITEMS_TMP,
          ["source", "url", "title", "coverUrl", "isFull", "chapterCountText", "genreLabel", "genreSlugs"],
          true
        );
        var iRows = body.items.map(function (it) {
          var slugsCsv = Array.isArray(it.gs) ? it.gs.join(",") : String(it.gs || "");
          return [
            srcKey,
            String(it.u || ""),
            String(it.t || ""),
            String(it.c || ""),
            it.f ? 1 : 0,
            String(it.ch || ""),
            String(it.g || ""),
            slugsCsv
          ];
        });
        iSheet.getRange(iSheet.getLastRow() + 1, 1, iRows.length, 8).setValues(iRows);
        addedItems = iRows.length;
      }

      return jsonResponse({ ok: true, syncAccepted: true, addedItems: addedItems });
    }

    if (action === "sync_commit") {
      var gTmp = ss.getSheetByName(CATALOG_GENRES_TMP);
      var iTmp = ss.getSheetByName(CATALOG_ITEMS_TMP);

      var gFinal = resetSheetWithHeaders(ss, CATALOG_GENRES_SHEET, ["source", "slug", "name", "count"], false);
      if (gTmp && gTmp.getLastRow() > 1) {
        var gVals = gTmp.getRange(2, 1, gTmp.getLastRow() - 1, 4).getValues();
        gFinal.getRange(2, 1, gVals.length, 4).setValues(gVals);
      }

      var iFinal = resetSheetWithHeaders(
        ss,
        CATALOG_ITEMS_SHEET,
        ["source", "url", "title", "coverUrl", "isFull", "chapterCountText", "genreLabel", "genreSlugs"],
        false
      );
      var committedCount = 0;
      if (iTmp && iTmp.getLastRow() > 1) {
        var iVals = iTmp.getRange(2, 1, iTmp.getLastRow() - 1, 8).getValues();
        iFinal.getRange(2, 1, iVals.length, 8).setValues(iVals);
        committedCount = iVals.length;
      }

      var metaSheet = resetSheetWithHeaders(ss, CATALOG_META_SHEET, ["key", "value"], false);
      var metaRows = [
        ["schemaVersion", "1"],
        ["updatedAt", String(body.updatedAt || new Date().toISOString())],
        ["updatedAtDisplay", String(body.updatedAtDisplay || "")],
        ["totalStories", String(committedCount || body.totalStories || 0)],
        ["sourceCounts", JSON.stringify(body.sourceCounts || {})]
      ];
      metaSheet.getRange(2, 1, metaRows.length, 2).setValues(metaRows);

      if (gTmp) gTmp.clearContents();
      if (iTmp) iTmp.clearContents();
      props.deleteProperty("STAGING_SYNC_ID");

      return jsonResponse({ ok: true, syncAccepted: true, committed: true, totalStories: committedCount });
    }

    return jsonResponse({ ok: false, syncAccepted: false, error: "Unknown action" });
  } finally {
    lock.releaseLock();
  }
}

function readCatalogMetaJson() {
  var ss = SpreadsheetApp.getActiveSpreadsheet();
  var metaSheet = ss.getSheetByName(CATALOG_META_SHEET);
  if (!metaSheet || metaSheet.getLastRow() < 2) {
    return { ok: false, totalStories: 0 };
  }
  var rows = metaSheet.getRange(2, 1, metaSheet.getLastRow() - 1, 2).getValues();
  var map = {};
  for (var i = 0; i < rows.length; i++) {
    map[String(rows[i][0] || "")] = String(rows[i][1] || "");
  }
  var counts = {};
  try { counts = JSON.parse(map.sourceCounts || "{}"); } catch (e) {}
  return {
    ok: Number(map.totalStories || 0) > 0,
    schemaVersion: Number(map.schemaVersion || 1),
    updatedAt: map.updatedAt || "",
    updatedAtDisplay: map.updatedAtDisplay || "",
    totalStories: Number(map.totalStories || 0),
    sourceCounts: counts
  };
}

function readCatalogJson(sourceFilter) {
  var meta = readCatalogMetaJson();
  if (!meta.ok) {
    return { ok: false, schemaVersion: 1, totalStories: 0, sources: {} };
  }

  var ss = SpreadsheetApp.getActiveSpreadsheet();
  var sources = {};

  function ensureSource(key) {
    if (!sources[key]) {
      sources[key] = { total: 0, genres: [], stories: [] };
    }
    return sources[key];
  }

  var gSheet = ss.getSheetByName(CATALOG_GENRES_SHEET);
  if (gSheet && gSheet.getLastRow() > 1) {
    var gRows = gSheet.getRange(2, 1, gSheet.getLastRow() - 1, 4).getValues();
    for (var gi = 0; gi < gRows.length; gi++) {
      var gk = String(gRows[gi][0] || "").trim();
      if (!gk || (sourceFilter && gk !== sourceFilter)) continue;
      ensureSource(gk).genres.push({
        slug: String(gRows[gi][1] || ""),
        name: String(gRows[gi][2] || ""),
        count: Number(gRows[gi][3] || 0)
      });
    }
  }

  var iSheet = ss.getSheetByName(CATALOG_ITEMS_SHEET);
  var totalRead = 0;
  if (iSheet && iSheet.getLastRow() > 1) {
    var iRows = iSheet.getRange(2, 1, iSheet.getLastRow() - 1, 8).getValues();
    for (var ii = 0; ii < iRows.length; ii++) {
      var r = iRows[ii];
      var sk = String(r[0] || "").trim();
      if (!sk || (sourceFilter && sk !== sourceFilter)) continue;
      var slugsStr = String(r[7] || "").trim();
      var slugs = slugsStr ? slugsStr.split(",").filter(function (s) { return s; }) : [];
      ensureSource(sk).stories.push({
        u: String(r[1] || ""),
        t: String(r[2] || ""),
        c: String(r[3] || ""),
        f: Number(r[4] || 0) ? 1 : 0,
        ch: String(r[5] || ""),
        g: String(r[6] || ""),
        gs: slugs
      });
      totalRead++;
    }
  }

  Object.keys(sources).forEach(function (k) {
    sources[k].total = sources[k].stories.length;
  });

  return {
    ok: totalRead > 0,
    schemaVersion: 1,
    updatedAt: meta.updatedAt,
    updatedAtDisplay: meta.updatedAtDisplay,
    totalStories: sourceFilter ? totalRead : meta.totalStories,
    sources: sources
  };
}

function upsertDeviceHeartbeat(body) {
  var deviceId = String(body.deviceId || "").trim();
  if (!deviceId) {
    return readDeviceStats();
  }
  var model = String(body.model || "Android").trim();
  var version = String(body.version || "").trim();
  var nowIso = new Date().toISOString();

  var ss = SpreadsheetApp.getActiveSpreadsheet();
  var sheet = getOrCreateSheet(ss, DEVICES_SHEET, ["deviceId", "model", "version", "firstSeen", "lastSeen"], false);
  var lastRow = sheet.getLastRow();
  var foundRow = -1;
  if (lastRow > 1) {
    var ids = sheet.getRange(2, 1, lastRow - 1, 1).getValues();
    for (var i = 0; i < ids.length; i++) {
      if (String(ids[i][0] || "").trim() === deviceId) {
        foundRow = i + 2;
        break;
      }
    }
  }
  if (foundRow > 0) {
    sheet.getRange(foundRow, 2, 1, 1).setValue(model);
    sheet.getRange(foundRow, 3, 1, 1).setValue(version);
    sheet.getRange(foundRow, 5, 1, 1).setValue(nowIso);
  } else {
    sheet.appendRow([deviceId, model, version, nowIso, nowIso]);
  }
  return readDeviceStats();
}

function readDeviceStats() {
  var ss = SpreadsheetApp.getActiveSpreadsheet();
  var sheet = ss.getSheetByName(DEVICES_SHEET);
  if (!sheet || sheet.getLastRow() < 2) {
    return { ok: true, activeCount: 0, totalCount: 0, activeModels: [] };
  }
  var rows = sheet.getRange(2, 1, sheet.getLastRow() - 1, 5).getValues();
  var nowMs = Date.now();
  var totalCount = 0;
  var activeCount = 0;
  var activeModels = [];
  for (var i = 0; i < rows.length; i++) {
    var id = String(rows[i][0] || "").trim();
    if (!id) continue;
    totalCount++;
    var model = String(rows[i][1] || "Android").trim();
    var lastMs = Date.parse(String(rows[i][4] || ""));
    if (!isNaN(lastMs) && (nowMs - lastMs) <= ACTIVE_WINDOW_MS) {
      activeCount++;
      if (activeModels.indexOf(model) === -1) activeModels.push(model);
    }
  }
  return { ok: true, activeCount: activeCount, totalCount: totalCount, activeModels: activeModels };
}
