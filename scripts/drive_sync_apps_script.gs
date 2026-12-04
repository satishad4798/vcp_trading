/**
 * Google Apps Script Web App: Zero-OAuth Bridge for VCP Trading (Android -> Google Drive -> Mac)
 *
 * Setup (1-time, ~60 seconds):
 * 1. Go to https://script.google.com/ with the SAME Google account signed in on your Mac Google Drive.
 * 2. Click "New project", paste this entire file, and replace SYNC_SECRET below with any password/secret you choose.
 * 3. Click "Deploy" -> "New deployment":
 *    - Select type: "Web app"
 *    - Execute as: "Me"
 *    - Who has access: "Anyone" (requests are still protected by SYNC_SECRET)
 * 4. Click "Deploy", authorize Drive access when prompted, and copy the Web App URL (ending in /exec).
 * 5. Open the VCP Android App -> Settings -> Google Drive Auto-Sync, paste the Web App URL and your SYNC_SECRET.
 */

const FOLDER_NAME = "VCP_Sync";
const SYNC_SECRET = "CHANGE_ME_TO_YOUR_SECRET"; // Must match the secret entered in Android Settings

function getOrCreateSyncFolder_() {
  const folders = DriveApp.getFoldersByName(FOLDER_NAME);
  if (folders.hasNext()) {
    return folders.next();
  }
  return DriveApp.createFolder(FOLDER_NAME);
}

function jsonResponse_(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}

function doGet(e) {
  const secret = (e && e.parameter && e.parameter.secret) ? e.parameter.secret : "";
  if (secret !== SYNC_SECRET) {
    return jsonResponse_({ ok: false, error: "Unauthorized: invalid secret" });
  }
  const folder = getOrCreateSyncFolder_();
  const files = [];
  const it = folder.getFiles();
  while (it.hasNext()) {
    const f = it.next();
    files.push({
      name: f.getName(),
      size: f.getSize(),
      updated: f.getLastUpdated().toISOString()
    });
  }
  return jsonResponse_({
    ok: true,
    service: "vcp-drive-sync",
    folder: FOLDER_NAME,
    files: files
  });
}

function doPost(e) {
  try {
    if (!e || !e.postData || !e.postData.contents) {
      return jsonResponse_({ ok: false, error: "Empty request body" });
    }
    const payload = JSON.parse(e.postData.contents);
    if (payload.secret !== SYNC_SECRET) {
      return jsonResponse_({ ok: false, error: "Unauthorized: invalid secret" });
    }

    const folder = getOrCreateSyncFolder_();
    const filename = payload.filename || "paper.db";
    const bytes = Utilities.base64Decode(payload.content_b64 || "");
    if (!bytes || bytes.length < 100) {
      return jsonResponse_({ ok: false, error: "Invalid or empty database payload" });
    }

    // Remove previous snapshots of the same filename to prevent "paper (1).db" duplicates on Drive Desktop
    const existing = folder.getFilesByName(filename);
    while (existing.hasNext()) {
      existing.next().setTrashed(true);
    }

    const blob = Utilities.newBlob(bytes, "application/x-sqlite3", filename);
    const saved = folder.createFile(blob);

    // Write companion sync metadata JSON so Mac Webview knows exact mobile export timestamp
    const meta = payload.meta || {};
    meta.synced_at_utc = new Date().toISOString();
    meta.size_bytes = saved.getSize();
    const metaName = "sync_meta.json";
    const oldMeta = folder.getFilesByName(metaName);
    while (oldMeta.hasNext()) {
      oldMeta.next().setTrashed(true);
    }
    folder.createFile(metaName, JSON.stringify(meta, null, 2), MimeType.PLAIN_TEXT);

    return jsonResponse_({
      ok: true,
      filename: saved.getName(),
      size_bytes: saved.getSize(),
      updated_at: meta.synced_at_utc
    });
  } catch (err) {
    return jsonResponse_({ ok: false, error: String(err) });
  }
}
