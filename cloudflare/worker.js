const MINI = "https://api.minimoth.dev";
const GOOGLE_OAUTH = "https://oauth2.googleapis.com/token";
const FIREBASE_LOOKUP = "https://identitytoolkit.googleapis.com/v1/accounts:lookup";
const FIRESTORE = "https://firestore.googleapis.com/v1";

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" }
  });
}
function b64url(bytes) {
  let s = "";
  for (const b of new Uint8Array(bytes)) s += String.fromCharCode(b);
  return btoa(s).replace(/=/g, "").replace(/\+/g, "-").replace(/\//g, "_");
}
function b64urlText(value) {
  return b64url(new TextEncoder().encode(value));
}
async function sha256(value) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return [...new Uint8Array(digest)].map(x => x.toString(16).padStart(2, "0")).join("");
}
function pemToDer(pem) {
  const body = pem.replace(/-----BEGIN PRIVATE KEY-----|-----END PRIVATE KEY-----|\s/g, "");
  const raw = atob(body);
  return Uint8Array.from(raw, c => c.charCodeAt(0));
}
async function signJwt(claims, privateKeyPem) {
  const header = b64urlText(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const payload = b64urlText(JSON.stringify(claims));
  const input = new TextEncoder().encode(header + "." + payload);
  const key = await crypto.subtle.importKey(
    "pkcs8", pemToDer(privateKeyPem),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]
  );
  const signature = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, input);
  return header + "." + payload + "." + b64url(signature);
}
async function googleAccessToken(env, scopes) {
  const sa = JSON.parse(env.FIREBASE_SERVICE_ACCOUNT_JSON);
  const now = Math.floor(Date.now() / 1000);
  const assertion = await signJwt({
    iss: sa.client_email,
    scope: scopes.join(" "),
    aud: GOOGLE_OAUTH,
    iat: now,
    exp: now + 3600
  }, sa.private_key);
  const body = new URLSearchParams({
    grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
    assertion
  });
  const response = await fetch(GOOGLE_OAUTH, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body
  });
  const result = await response.json();
  if (!response.ok || !result.access_token) throw new Error("GOOGLE_TOKEN_FAILED");
  return result.access_token;
}
async function createFirebaseCustomToken(uid, env) {
  const sa = JSON.parse(env.FIREBASE_SERVICE_ACCOUNT_JSON);
  const now = Math.floor(Date.now() / 1000);
  return signJwt({
    iss: sa.client_email,
    sub: sa.client_email,
    aud: "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit",
    iat: now,
    exp: now + 3600,
    uid
  }, sa.private_key);
}
async function firestoreRequest(env, path, method, token, body) {
  const url = `${FIRESTORE}/projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents/${path}`;
  const response = await fetch(url, {
    method,
    headers: {
      authorization: "Bearer " + token,
      "content-type": "application/json"
    },
    body: body ? JSON.stringify(body) : undefined
  });
  if (response.status === 404) return null;
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error("FIRESTORE_" + response.status);
  return data;
}
async function getPhoneLink(env, phone, token) {
  const key = await sha256(phone);
  return firestoreRequest(env, "phoneLinks/" + key, "GET", token);
}
async function createPhoneLinkIfAbsent(env, phone, uid, token) {
  const key = await sha256(phone);
  const name = `projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents/phoneLinks/${key}`;
  const response = await fetch(
    `${FIRESTORE}/projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents:commit`,
    {
      method: "POST",
      headers: { authorization: "Bearer " + token, "content-type": "application/json" },
      body: JSON.stringify({
        writes: [{
          update: {
            name,
            fields: {
              uid: { stringValue: uid },
              phoneNumber: { stringValue: phone },
              verifiedAt: { timestampValue: new Date().toISOString() }
            }
          },
          currentDocument: { exists: false }
        }]
      })
    }
  );
  if (response.status === 409 || response.status === 400) {
    // A concurrent request may have created the mapping after our initial read.
    const current = await getPhoneLink(env, phone, token);
    if (current?.fields?.uid?.stringValue === uid) return current;
    throw new Error("PHONE_ALREADY_LINKED");
  }
  if (!response.ok) throw new Error("FIRESTORE_" + response.status);
  return response.json();
}
async function reserveOtpSend(env, phone, token) {
  const key = await sha256(phone);
  const path = "otpRateLimits/" + key;
  const current = await firestoreRequest(env, path, "GET", token);
  const now = Date.now();
  const lastSent = Date.parse(current?.fields?.lastSentAt?.timestampValue || "");
  if (Number.isFinite(lastSent) && now - lastSent < 30_000) {
    return Math.max(1, Math.ceil((30_000 - (now - lastSent)) / 1000));
  }
  const name = `projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents/${path}`;
  const fields = {
    phoneHash: { stringValue: key },
    lastSentAt: { timestampValue: new Date(now).toISOString() }
  };
  const write = {
    update: { name, fields },
    ...(current?.updateTime
      ? { currentDocument: { updateTime: current.updateTime } }
      : { currentDocument: { exists: false } })
  };
  const response = await fetch(
    `${FIRESTORE}/projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents:commit`,
    {
      method: "POST",
      headers: { authorization: "Bearer " + token, "content-type": "application/json" },
      body: JSON.stringify({ writes: [write] })
    }
  );
  if (!response.ok) return 30;
  return 0;
}
async function verifyExistingFirebaseUser(idToken, env) {
  const response = await fetch(FIREBASE_LOOKUP + "?key=" + encodeURIComponent(env.FIREBASE_WEB_API_KEY), {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ idToken })
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok || !data.users?.length) throw new Error("INVALID_FIREBASE_SESSION");
  const user = data.users[0];
  if (user.email && user.emailVerified !== true) throw new Error("EMAIL_NOT_VERIFIED");
  return user.localId;
}
async function verifyBearerUid(request, env) {
  const auth = request.headers.get("authorization") || "";
  if (!auth.startsWith("Bearer ")) throw new Error("UNAUTHORIZED");
  return verifyExistingFirebaseUser(auth.slice(7), env);
}
async function mediaUpload(request, env) {
  if (!env.RCC_MEDIA) return json({ error: "MEDIA_BUCKET_NOT_CONFIGURED" }, 503);
  const uid = await verifyBearerUid(request, env);
  const body = await request.json();
  const kind = String(body.kind || "");
  const mime = String(body.mimeType || "");
  const encoded = String(body.data || "");
  if (!mime.startsWith("image/") || !encoded || encoded.length > 7_000_000)
    return json({ error: "INVALID_IMAGE" }, 400);
  const raw = atob(encoded);
  if (raw.length > 5 * 1024 * 1024) return json({ error: "IMAGE_TOO_LARGE" }, 413);
  const bytes = Uint8Array.from(raw, c => c.charCodeAt(0));
  let key;
  if (kind === "profile") {
    key = `profilePhotos/${uid}/${crypto.randomUUID()}`;
  } else if (kind === "chat") {
    const chatId = String(body.chatId || "");
    if (!chatId) return json({ error: "CHAT_REQUIRED" }, 400);
    const token = await googleAccessToken(env, ["https://www.googleapis.com/auth/datastore"]);
    const chat = await firestoreRequest(env, "chats/" + encodeURIComponent(chatId), "GET", token);
    const participants = chat?.fields?.participants?.arrayValue?.values?.map(v => v.stringValue) || [];
    if (!participants.includes(uid) || participants.length !== 2) return json({ error: "CHAT_FORBIDDEN" }, 403);
    const other = participants.find(x => x !== uid);
    const blockedByMe = await firestoreRequest(env, `users/${uid}/blocked/${other}`, "GET", token);
    const blockedMe = await firestoreRequest(env, `users/${other}/blocked/${uid}`, "GET", token);
    if (blockedByMe || blockedMe) return json({ error: "CHAT_BLOCKED" }, 403);
    key = `chatPhotos/${chatId}/${uid}/${crypto.randomUUID()}`;
  } else return json({ error: "INVALID_MEDIA_KIND" }, 400);
  await env.RCC_MEDIA.put(key, bytes, { httpMetadata: { contentType: mime } });
  return json({ ok: true, key });
}
async function verifyAndPromoteMatch(request, env) {
  const uid = await verifyBearerUid(request, env);
  const body = await request.json();
  const matchId = String(body.matchId || "");
  const inviteId = String(body.inviteId || "");
  if (!matchId || !inviteId || matchId.includes("/") || inviteId.includes("/"))
    return json({ error: "INVALID_MATCH_REFERENCE" }, 400);
  const token = await googleAccessToken(env, ["https://www.googleapis.com/auth/datastore"]);
  const invite = await firestoreRequest(env, "matchInvites/" + inviteId, "GET", token);
  if (!invite) return json({ error: "MATCH_INVITE_NOT_FOUND" }, 404);
  const fields = invite.fields || {};
  const expiresAt = Date.parse(fields.expiresAt?.timestampValue || "");
  const confirmedAt = Date.parse(fields.confirmedAt?.timestampValue || "");
  if (fields.status?.stringValue !== "CONFIRMED" ||
      fields.createdBy?.stringValue !== uid ||
      !fields.confirmedBy?.stringValue ||
      fields.confirmedBy.stringValue !== fields.invitedCaptainUid?.stringValue ||
      !Number.isFinite(expiresAt) || !Number.isFinite(confirmedAt) || confirmedAt > expiresAt)
    return json({ error: "MATCH_NOT_CONFIRMED_BY_ASSIGNED_CAPTAIN_OR_EXPIRED" }, 403);
  const match = await firestoreRequest(env, "matches/" + matchId, "GET", token);
  if (!match) return json({ error: "SCORECARD_NOT_FOUND" }, 404);
  const mf = match.fields || {};
  if (mf.ownerUid?.stringValue !== uid ||
      mf.createdBy?.stringValue !== uid ||
      mf.finalizedBy?.stringValue !== uid ||
      mf.status?.stringValue !== "FINALIZED" ||
      mf.matchInviteId?.stringValue !== inviteId ||
      mf.matchType?.stringValue !== fields.matchType?.stringValue)
    return json({ error: "SCORECARD_NOT_ELIGIBLE" }, 403);
  if (mf.matchCategory?.stringValue === "OFFICIAL" &&
      mf.countsTowardOfficialStats?.booleanValue === true)
    return json({ ok: true, alreadyVerified: true });
  const base = `${FIRESTORE}/projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents`;
  const auditId = crypto.randomUUID();
  const matchName = `${base}/matches/${encodeURIComponent(matchId)}`;
  const auditName = `${base}/matchAudit/${auditId}`;
  const commit = await fetch(`${base}:commit`, {
    method: "POST",
    headers: { authorization: "Bearer " + token, "content-type": "application/json" },
    body: JSON.stringify({
      writes: [
        {
          update: {
            name: matchName,
            fields: {
              matchCategory: { stringValue: "OFFICIAL" },
              countsTowardOfficialStats: { booleanValue: true },
              verifiedBy: { stringValue: uid },
              verifiedAt: { timestampValue: new Date().toISOString() }
            }
          },
          updateMask: { fieldPaths: ["matchCategory", "countsTowardOfficialStats", "verifiedBy", "verifiedAt"] },
          currentDocument: { updateTime: match.updateTime }
        },
        {
          update: {
            name: auditName,
            fields: {
              matchId: { stringValue: matchId },
              action: { stringValue: "QR_VERIFY" },
              actorUid: { stringValue: uid },
              confirmedBy: { stringValue: fields.confirmedBy.stringValue },
              reason: { stringValue: "Assigned opposing captain confirmed the one-time match QR" },
              timestamp: { timestampValue: new Date().toISOString() }
            }
          },
          currentDocument: { exists: false }
        }
      ]
    })
  });
  if (!commit.ok) return json({ error: "SCORECARD_AND_AUDIT_COMMIT_FAILED" }, 409);
  return json({ ok: true, official: true });
}
async function notifyChat(request, env) {
  const senderUid = await verifyBearerUid(request, env);
  const body = await request.json();
  const chatId = String(body.chatId || "");
  const preview = String(body.preview || "Sent a photo").slice(0, 120);
  if (!chatId) return json({ error: "CHAT_REQUIRED" }, 400);
  const adminToken = await googleAccessToken(env, ["https://www.googleapis.com/auth/datastore"]);
  const messageId = String(body.messageId || "");
  if (!messageId || messageId.includes("/")) return json({ error: "MESSAGE_REQUIRED" }, 400);
  const chat = await firestoreRequest(env, "chats/" + encodeURIComponent(chatId), "GET", adminToken);
  const participants = chat?.fields?.participants?.arrayValue?.values?.map(v => v.stringValue) || [];
  if (participants.length !== 2 || !participants.includes(senderUid)) return json({ error: "CHAT_FORBIDDEN" }, 403);
  const message = await firestoreRequest(env, "chats/" + encodeURIComponent(chatId) + "/messages/" + encodeURIComponent(messageId), "GET", adminToken);
  if (!message || message.fields?.senderUid?.stringValue !== senderUid ||
      !(message.fields?.text?.stringValue || message.fields?.photoKey?.stringValue))
    return json({ error: "MESSAGE_NOT_FOUND_OR_NOT_OWNED" }, 403);
  const recipientUid = participants.find(x => x !== senderUid);
  const blockedBySender = await firestoreRequest(env, `users/${senderUid}/blocked/${recipientUid}`, "GET", adminToken);
  const blockedSender = await firestoreRequest(env, `users/${recipientUid}/blocked/${senderUid}`, "GET", adminToken);
  if (blockedBySender || blockedSender) return json({ ok: true, sent: 0 });
  const tokenUrl = `${FIRESTORE}/projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents/users/${recipientUid}/deviceTokens?pageSize=100`;
  const tokenResponse = await fetch(tokenUrl, { headers: { authorization: "Bearer " + adminToken } });
  const tokenData = await tokenResponse.json().catch(() => ({}));
  if (!tokenResponse.ok) throw new Error("DEVICE_TOKEN_LOOKUP_FAILED");
  const deviceTokens = (tokenData.documents || []).map(d => d.fields?.token?.stringValue).filter(Boolean);
  if (!deviceTokens.length) return json({ ok: true, sent: 0 });
  const fcmToken = await googleAccessToken(env, ["https://www.googleapis.com/auth/firebase.messaging"]);
  let sent = 0;
  for (const deviceToken of deviceTokens) {
    const response = await fetch(`https://fcm.googleapis.com/v1/projects/${env.FIREBASE_PROJECT_ID}/messages:send`, {
      method: "POST",
      headers: { authorization: "Bearer " + fcmToken, "content-type": "application/json" },
      body: JSON.stringify({ message: {
        token: deviceToken,
        notification: { title: "RCC message", body: preview },
        data: { type: "chat", chatId }
      }})
    });
    if (response.ok) sent++;
  }
  return json({ ok: true, sent });
}
async function mediaDelete(request, env) {
  if (!env.RCC_MEDIA) return json({ error: "MEDIA_BUCKET_NOT_CONFIGURED" }, 503);
  const uid = await verifyBearerUid(request, env);
  const body = await request.json();
  const key = String(body.key || "");
  if (!key || key.includes("..") || key.startsWith("/")) return json({ error: "INVALID_MEDIA_KEY" }, 400);
  if (key.startsWith("profilePhotos/")) {
    if (!key.startsWith(`profilePhotos/${uid}/`)) return json({ error: "MEDIA_FORBIDDEN" }, 403);
  } else if (key.startsWith("chatPhotos/")) {
    const parts = key.split("/");
    const chatId = parts[1] || "";
    if (parts.length !== 4 || parts[2] !== uid) return json({ error: "MEDIA_FORBIDDEN" }, 403);
    const token = await googleAccessToken(env, ["https://www.googleapis.com/auth/datastore"]);
    const chat = await firestoreRequest(env, "chats/" + encodeURIComponent(chatId), "GET", token);
    const participants = chat?.fields?.participants?.arrayValue?.values?.map(v => v.stringValue) || [];
    if (!participants.includes(uid)) return json({ error: "CHAT_FORBIDDEN" }, 403);
  } else return json({ error: "INVALID_MEDIA_KEY" }, 400);
  await env.RCC_MEDIA.delete(key);
  return json({ ok: true });
}
async function mediaGet(request, env) {
  if (!env.RCC_MEDIA) return json({ error: "MEDIA_BUCKET_NOT_CONFIGURED" }, 503);
  const uid = await verifyBearerUid(request, env);
  const key = new URL(request.url).searchParams.get("key") || "";
  if (!key || key.includes("..") || key.startsWith("/")) return json({ error: "INVALID_MEDIA_KEY" }, 400);
  if (key.startsWith("profilePhotos/")) {
    // RCC players are signed in before accessing profile media.
  } else if (key.startsWith("chatPhotos/")) {
    const chatId = key.split("/")[1] || "";
    const token = await googleAccessToken(env, ["https://www.googleapis.com/auth/datastore"]);
    const chat = await firestoreRequest(env, "chats/" + encodeURIComponent(chatId), "GET", token);
    const participants = chat?.fields?.participants?.arrayValue?.values?.map(v => v.stringValue) || [];
    if (!participants.includes(uid)) return json({ error: "CHAT_FORBIDDEN" }, 403);
  } else return json({ error: "INVALID_MEDIA_KEY" }, 400);
  const object = await env.RCC_MEDIA.get(key);
  if (!object) return json({ error: "MEDIA_NOT_FOUND" }, 404);
  const headers = new Headers({
    "content-type": object.httpMetadata?.contentType || "application/octet-stream",
    "cache-control": "private, max-age=300",
    "x-content-type-options": "nosniff"
  });
  return new Response(object.body, { headers });
}
async function handle(request, env) {
  if (request.method === "OPTIONS") {
    return new Response(null, { status: 204, headers: corsHeaders(env) });
  }
  const url = new URL(request.url);
  if (url.pathname === "/media/upload" && request.method === "POST") {
    try { return await mediaUpload(request, env); }
    catch (error) {
      const code = String(error?.message || "");
      return json({ error: code === "UNAUTHORIZED" ? code : "MEDIA_UPLOAD_FAILED" }, code === "UNAUTHORIZED" ? 401 : 500);
    }
  }
  if (url.pathname === "/match/verify" && request.method === "POST") {
    try { return await verifyAndPromoteMatch(request, env); }
    catch (error) {
      const code = String(error?.message || "");
      return json({ error: code === "UNAUTHORIZED" ? code : "MATCH_VERIFICATION_FAILED" }, code === "UNAUTHORIZED" ? 401 : 500);
    }
  }
  if (url.pathname === "/notify/chat" && request.method === "POST") {
    try { return await notifyChat(request, env); }
    catch (error) {
      const code = String(error?.message || "");
      return json({ error: code === "UNAUTHORIZED" ? code : "NOTIFICATION_FAILED" }, code === "UNAUTHORIZED" ? 401 : 500);
    }
  }
  if (url.pathname === "/media/delete" && request.method === "POST") {
    try { return await mediaDelete(request, env); }
    catch (error) {
      const code = String(error?.message || "");
      return json({ error: code === "UNAUTHORIZED" ? code : "MEDIA_DELETE_FAILED" }, code === "UNAUTHORIZED" ? 401 : 500);
    }
  }
  if (url.pathname === "/media/get" && request.method === "GET") {
    try { return await mediaGet(request, env); }
    catch (error) {
      const code = String(error?.message || "");
      return json({ error: code === "UNAUTHORIZED" ? code : "MEDIA_READ_FAILED" }, code === "UNAUTHORIZED" ? 401 : 500);
    }
  }
  if (request.method !== "POST" || !["/auth/send", "/auth/verify"].includes(url.pathname)) {
    return json({ error: "NOT_FOUND" }, 404);
  }
  let body;
  try { body = await request.json(); } catch { return json({ error: "INVALID_JSON" }, 400); }
  const phone = String(body.phone || "").replace(/\s/g, "");
  if (!/^\+91[6-9][0-9]{9}$/.test(phone)) return json({ error: "INVALID_PHONE" }, 400);

  if (url.pathname === "/auth/send") {
    let retryAfter = 0;
    try {
      const adminToken = await googleAccessToken(env, ["https://www.googleapis.com/auth/datastore"]);
      retryAfter = await reserveOtpSend(env, phone, adminToken);
    } catch {
      return json({ error: "OTP_RATE_LIMIT_CHECK_FAILED" }, 503);
    }
    if (retryAfter > 0) return json({ error: "OTP_RATE_LIMITED", retryAfterSeconds: retryAfter }, 429);
    const response = await fetch(MINI + "/v1/otp/send", {
      method: "POST",
      headers: { "X-Api-Key": env.MINIMOTH_API_KEY, "content-type": "application/json" },
      body: JSON.stringify({ phone })
    });
    const result = await response.json().catch(() => ({}));
    if (!response.ok) return json({ error: result.code || "OTP_SEND_FAILED" }, response.status);
    return json({ ok: true, otpId: result.otp_id || null });
  }

  const code = String(body.code || "");
  if (!/^\d{6}$/.test(code)) return json({ error: "INVALID_OTP_CODE" }, 400);
  const verifyResponse = await fetch(MINI + "/v1/otp/verify", {
    method: "POST",
    headers: { "X-Api-Key": env.MINIMOTH_API_KEY, "content-type": "application/json" },
    body: JSON.stringify({ phone, code })
  });
  const verifyResult = await verifyResponse.json().catch(() => ({}));
  if (!verifyResponse.ok) return json({ error: verifyResult.code || "OTP_VERIFY_FAILED" }, verifyResponse.status);

  try {
    const adminToken = await googleAccessToken(env, ["https://www.googleapis.com/auth/datastore"]);
    const existingLink = await getPhoneLink(env, phone, adminToken);
    let uid;
    if (body.firebaseIdToken) {
      uid = await verifyExistingFirebaseUser(String(body.firebaseIdToken), env);
      const linkedUid = existingLink?.fields?.uid?.stringValue;
      if (linkedUid && linkedUid !== uid) return json({ error: "PHONE_ALREADY_LINKED" }, 409);
    } else if (existingLink?.fields?.uid?.stringValue) {
      uid = existingLink.fields.uid.stringValue;
    } else {
      uid = "rcc_phone_" + await sha256(phone);
    }
    if (!existingLink) await createPhoneLinkIfAbsent(env, phone, uid, adminToken);
    const customToken = await createFirebaseCustomToken(uid, env);
    return json({ customToken, uid, phoneNumber: phone });
  } catch (error) {
    const message = String(error?.message || "AUTH_BACKEND_FAILED");
    const safe = ["INVALID_FIREBASE_SESSION", "EMAIL_NOT_VERIFIED", "PHONE_ALREADY_LINKED"].includes(message) ? message : "AUTH_BACKEND_FAILED";
    const status = safe === "PHONE_ALREADY_LINKED" ? 409 : safe === "INVALID_FIREBASE_SESSION" ? 401 : safe === "EMAIL_NOT_VERIFIED" ? 403 : 500;
    return json({ error: safe }, status);
  }
}
function corsHeaders(env) {
  return {
    "access-control-allow-origin": env.ALLOWED_ORIGIN || "*",
    "access-control-allow-methods": "GET, POST, OPTIONS",
    "access-control-allow-headers": "content-type",
    "access-control-max-age": "86400"
  };
}
export default {
  async fetch(request, env) {
    try {
      const response = await handle(request, env);
      const headers = new Headers(response.headers);
      for (const [key, value] of Object.entries(corsHeaders(env))) headers.set(key, value);
      return new Response(response.body, { status: response.status, headers });
    } catch {
      return json({ error: "SERVER_ERROR" }, 500);
    }
  }
};
