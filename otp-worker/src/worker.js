// SaveGaze Zero-Setup OTP Relay (Cloudflare Worker — zero external dependencies)
// Holds the app owner's Telegram Bot Token & Email API Key securely in Cloudflare Worker Secrets
// so SaveGaze Android users only enter their email or tap a 1-click Telegram connect link.

const EMAIL_RE = /^[^\s@<>]+@[^\s@<>]+\.[^\s@<>]{2,}$/;
const CHAT_ID_RE = /^-?\d{5,20}$/;
const PAIR_CODE_RE = /^[A-Z0-9]{8,20}$/;
const OTP_CODE_RE = /^\d{6}$/;

const PAIR_ALPHABET = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';
const PAIR_TTL_MS = 600_000;
const MAX_PER_TARGET_HOUR = 8;
const MAX_PER_IP_HOUR = 20;

const ALLOWED_ACTIONS = {
  setup: 'Verify SaveGaze OTP Setup',
  unlock: 'Unlock SaveGaze Settings',
  disable_protection: 'Disable SaveGaze Protection',
  uninstall: 'Disable Uninstall Protection / Device Admin',
  change_settings: 'Change SaveGaze Protection Settings'
};

function logEvent(level, event, fields = {}) {
  const entry = {
    ts: new Date().toISOString(),
    level,
    service: 'savegaze-otp-relay',
    event,
    ...fields
  };
  const line = JSON.stringify(entry);
  if (level === 'error') {
    console.error(line);
  } else if (level === 'warn') {
    console.warn(line);
  } else {
    console.log(line);
  }
}

function jsonResp(status, data) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store'
    }
  });
}

function maskChatId(chatId) {
  const s = String(chatId || '');
  if (!s) return '';
  return s.length <= 4 ? '****' : '****' + s.slice(-4);
}

function maskEmail(email) {
  const s = String(email || '').trim().toLowerCase();
  const at = s.indexOf('@');
  if (at <= 1) return '***';
  return `${s.slice(0, 2)}***${s.slice(at)}`;
}

function randomPairCode(len = 10) {
  const bytes = new Uint8Array(len);
  crypto.getRandomValues(bytes);
  let out = '';
  for (let i = 0; i < len; i++) {
    out += PAIR_ALPHABET[bytes[i] % PAIR_ALPHABET.length];
  }
  return out;
}

function base64UrlEncode(str) {
  const bytes = new TextEncoder().encode(str);
  let bin = '';
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

async function timingSafeEqualStrings(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const enc = new TextEncoder();
  const [hashA, hashB] = await Promise.all([
    crypto.subtle.digest('SHA-256', enc.encode(a)),
    crypto.subtle.digest('SHA-256', enc.encode(b))
  ]);
  const bytesA = new Uint8Array(hashA);
  const bytesB = new Uint8Array(hashB);
  if (typeof crypto.subtle.timingSafeEqual === 'function') {
    return crypto.subtle.timingSafeEqual(bytesA, bytesB);
  }
  let diff = 0;
  for (let i = 0; i < bytesA.length; i++) {
    diff |= bytesA[i] ^ bytesB[i];
  }
  return diff === 0;
}

async function hmacHex(secret, message) {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey(
    'raw',
    enc.encode(String(secret)),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign']
  );
  const sig = await crypto.subtle.sign('HMAC', key, enc.encode(String(message)));
  return Array.from(new Uint8Array(sig))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

async function signPartnerToken(env, chatId) {
  const secret = env.RELAY_SIGNING_SECRET || env.TELEGRAM_BOT_TOKEN;
  if (!secret) throw new Error('Relay signing secret is not configured.');
  const payload = base64UrlEncode(`sg-tg:${chatId}`);
  const mac = await hmacHex(secret, payload);
  return `${payload}.${mac}`;
}

async function verifyPartnerToken(env, chatId, token) {
  const secret = env.RELAY_SIGNING_SECRET || env.TELEGRAM_BOT_TOKEN;
  if (!secret || typeof token !== 'string') return false;
  const parts = token.split('.');
  if (parts.length !== 2) return false;
  const expectedPayload = base64UrlEncode(`sg-tg:${chatId}`);
  const payloadOk = await timingSafeEqualStrings(parts[0], expectedPayload);
  if (!payloadOk) return false;
  const expectedMac = await hmacHex(secret, parts[0]);
  return timingSafeEqualStrings(parts[1], expectedMac);
}

async function checkRateLimit(env, key, limit) {
  if (!env.PAIRINGS) return true;
  const hourBucket = Math.floor(Date.now() / 3_600_000);
  const kvKey = `rl:${hourBucket}:${key}`;
  const cur = Number((await env.PAIRINGS.get(kvKey)) || '0');
  if (cur >= limit) return false;
  await env.PAIRINGS.put(kvKey, String(cur + 1), { expirationTtl: 3700 });
  return true;
}

async function createPendingPair(env, pairCode, now = Date.now()) {
  if (env.DB) {
    await env.DB.prepare(
      'INSERT OR REPLACE INTO pairings (code, status, chat_id, name, username, created_at, paired_at, expires_at) VALUES (?1, ?2, NULL, NULL, NULL, ?3, NULL, ?4)'
    )
      .bind(pairCode, 'pending', now, now + PAIR_TTL_MS)
      .run();
    return;
  }
  await env.PAIRINGS.put(
    `pair:${pairCode}`,
    JSON.stringify({ status: 'pending', createdAt: now }),
    { expirationTtl: 600 }
  );
}

async function markPairConnected(env, code, { chatId, name, username }, now = Date.now()) {
  if (env.DB) {
    const existing = await env.DB.prepare(
      'SELECT code FROM pairings WHERE code = ?1 AND expires_at > ?2'
    )
      .bind(code, now)
      .first();
    if (!existing) return false;
    await env.DB.prepare(
      'UPDATE pairings SET status = ?1, chat_id = ?2, name = ?3, username = ?4, paired_at = ?5, expires_at = ?6 WHERE code = ?7'
    )
      .bind('paired', String(chatId), name, username, now, now + PAIR_TTL_MS, code)
      .run();
    return true;
  }
  if (!env.PAIRINGS) return false;
  const existing = await env.PAIRINGS.get(`pair:${code}`);
  if (!existing) return false;
  const rec = {
    status: 'paired',
    chatId: String(chatId),
    name,
    username,
    pairedAt: now
  };
  await env.PAIRINGS.put(`pair:${code}`, JSON.stringify(rec), { expirationTtl: 600 });
  return true;
}

async function getPairRecord(env, code, now = Date.now()) {
  if (env.DB) {
    const row = await env.DB.prepare(
      'SELECT status, chat_id, name, username FROM pairings WHERE code = ?1 AND expires_at > ?2'
    )
      .bind(code, now)
      .first();
    if (!row) return null;
    return {
      status: row.status,
      chatId: row.chat_id || '',
      name: row.name || 'Telegram User',
      username: row.username || ''
    };
  }
  if (!env.PAIRINGS) return null;
  const raw = await env.PAIRINGS.get(`pair:${code}`);
  if (!raw) return null;
  return JSON.parse(raw);
}

async function resolveBotUsername(env) {
  if (env.TELEGRAM_BOT_USERNAME) {
    return String(env.TELEGRAM_BOT_USERNAME).replace(/^@/, '').trim();
  }
  if (!env.TELEGRAM_BOT_TOKEN) return '';
  try {
    const res = await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/getMe`);
    const data = await res.json();
    if (data && data.ok && data.result && data.result.username) {
      return String(data.result.username);
    }
  } catch {
    // Ignore transient Telegram lookup errors on /health
  }
  return '';
}

async function sendTelegram(env, chatId, text) {
  if (!env.TELEGRAM_BOT_TOKEN) {
    throw new Error('Telegram relay is not configured on savegaze-otp-relay.');
  }
  const res = await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/sendMessage`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ chat_id: String(chatId), text: String(text).slice(0, 3000) })
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok || !data.ok) {
    throw new Error(data.description || `Telegram API error (${res.status})`);
  }
}

async function sendEmail(env, toEmail, subject, text) {
  if (!env.EMAIL_API_KEY) {
    throw new Error('Email relay is not configured on savegaze-otp-relay.');
  }
  const provider = String(env.EMAIL_PROVIDER || 'brevo').toLowerCase();
  const fromName = String(env.EMAIL_FROM_NAME || 'SaveGaze');
  const fromEmail = String(env.EMAIL_FROM || (provider === 'resend' ? 'onboarding@resend.dev' : '')).trim();

  if (provider === 'resend') {
    const res = await fetch('https://api.resend.com/emails', {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${env.EMAIL_API_KEY}`,
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({
        from: `${fromName} <${fromEmail}>`,
        to: [toEmail],
        subject,
        text
      })
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      throw new Error(data.message || data.error || `Resend error (${res.status})`);
    }
    return;
  }

  if (!fromEmail) {
    throw new Error('EMAIL_FROM is not configured on savegaze-otp-relay.');
  }
  const res = await fetch('https://api.brevo.com/v3/smtp/email', {
    method: 'POST',
    headers: {
      'api-key': env.EMAIL_API_KEY,
      'Content-Type': 'application/json',
      Accept: 'application/json'
    },
    body: JSON.stringify({
      sender: { name: fromName, email: fromEmail },
      to: [{ email: toEmail }],
      subject,
      textContent: text
    })
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    throw new Error(data.message || data.code || `Brevo error (${res.status})`);
  }
}

function buildFixedMessage({ kind, action, code }) {
  const actionLabel = ALLOWED_ACTIONS[action];
  if (kind === 'setup_otp') {
    return {
      subject: 'SaveGaze OTP Setup Verification Code',
      text:
        `[SaveGaze OTP Setup]\n` +
        `Verification Code: ${code}\n` +
        `Valid for: 5 minutes\n\n` +
        `Enter this 6-digit code in SaveGaze to finish verifying your OTP unlock destination.`
    };
  }
  return {
    subject: `SaveGaze 6-Digit Verification Code (${actionLabel})`,
    text:
      `[SaveGaze Verification Code]\n` +
      `Action: ${actionLabel}\n` +
      `Code: ${code}\n` +
      `Valid for: 5 minutes\n\n` +
      `Share or enter this 6-digit code only if you approve this SaveGaze protection change.`
  };
}

export default {
  async fetch(request, env = {}) {
    const url = new URL(request.url);
    const pathname = url.pathname;

    try {
      if (request.method === 'GET' && pathname === '/health') {
        const botUsername = await resolveBotUsername(env);
        const provider = String(env.EMAIL_PROVIDER || 'brevo').toLowerCase();
        return jsonResp(200, {
          ok: true,
          service: 'savegaze-otp-relay',
          botUsername,
          telegramEnabled: Boolean(env.TELEGRAM_BOT_TOKEN),
          emailEnabled: Boolean(env.EMAIL_API_KEY),
          emailFromConfigured: Boolean(env.EMAIL_FROM || provider === 'resend'),
          webhookSecretConfigured: Boolean(env.TELEGRAM_WEBHOOK_SECRET),
          strongPairingStore: Boolean(env.DB)
        });
      }

      if (request.method === 'POST' && pathname === '/v1/telegram/webhook') {
        if (!env.TELEGRAM_WEBHOOK_SECRET) {
          logEvent('warn', 'webhook_secret_missing');
          return jsonResp(503, { error: 'Webhook secret not configured.' });
        }
        const hdr = request.headers.get('X-Telegram-Bot-Api-Secret-Token') || '';
        const secretValid = await timingSafeEqualStrings(hdr, String(env.TELEGRAM_WEBHOOK_SECRET));
        if (!secretValid) {
          logEvent('warn', 'webhook_secret_invalid');
          return jsonResp(403, { error: 'Invalid webhook secret.' });
        }

        const update = await request.json().catch(() => ({}));
        const msg = update && (update.message || update.edited_message);
        const text = String(msg && msg.text ? msg.text : '').trim();
        const chat = msg && msg.chat;
        const startMatch = text.match(/^\/start(?:@\w+)?\s+([A-Za-z0-9]{8,20})$/);
        const bareCodeMatch = !startMatch && text.match(/^([A-Za-z0-9]{8,20})$/);
        const matchedCode = startMatch ? startMatch[1] : (bareCodeMatch ? bareCodeMatch[1] : null);
        if (matchedCode && chat && chat.id && (env.DB || env.PAIRINGS)) {
          const code = matchedCode.toUpperCase();
          const name = [chat.first_name, chat.last_name].filter(Boolean).join(' ').trim() || chat.username || 'Telegram User';
          const updated = await markPairConnected(env, code, {
            chatId: String(chat.id),
            name: name.slice(0, 60),
            username: chat.username ? `@${chat.username}` : ''
          });
          if (updated) {
            logEvent('info', 'telegram_paired', { chatIdMasked: maskChatId(chat.id) });
            await sendTelegram(
              env,
              chat.id,
              'Connected to SaveGaze. Return to SaveGaze to enter your 6-digit code.'
            ).catch(() => {});
          }
        } else if (/^\/start(?:@\w+)?$/.test(text) && chat && chat.id) {
          await sendTelegram(
            env,
            chat.id,
            'Open SaveGaze -> Guard -> Connect Telegram and tap Start from that link, or reply here with the pairing code shown in SaveGaze.'
          ).catch(() => {});
        }
        return jsonResp(200, { ok: true });
      }

      if (request.method === 'POST' && pathname === '/v1/telegram/pair-start') {
        if (!env.TELEGRAM_BOT_TOKEN) {
          return jsonResp(503, { error: 'Telegram relay is not configured on savegaze-otp-relay.' });
        }
        if (!env.DB && !env.PAIRINGS) {
          return jsonResp(503, { error: 'Pairing store is not bound on savegaze-otp-relay.' });
        }
        const ip = request.headers.get('CF-Connecting-IP') || 'unknown';
        if (!(await checkRateLimit(env, `ip:${ip}`, MAX_PER_IP_HOUR))) {
          return jsonResp(429, { error: 'Too many requests. Please try again later.' });
        }
        const botUsername = await resolveBotUsername(env);
        if (!botUsername) {
          return jsonResp(503, { error: 'Could not resolve Telegram bot username.' });
        }
        const pairCode = randomPairCode(10);
        await createPendingPair(env, pairCode);
        logEvent('info', 'telegram_pair_started');
        return jsonResp(200, {
          ok: true,
          pairCode,
          botUsername,
          inviteUrl: `https://t.me/${botUsername}?start=${pairCode}`
        });
      }

      if (request.method === 'GET' && pathname === '/v1/telegram/pair-status') {
        const code = String(url.searchParams.get('code') || '').trim().toUpperCase();
        if (!PAIR_CODE_RE.test(code)) {
          return jsonResp(400, { error: 'Invalid pair code.' });
        }
        if (!env.DB && !env.PAIRINGS) {
          return jsonResp(503, { error: 'Pairing store is not bound on savegaze-otp-relay.' });
        }
        const rec = await getPairRecord(env, code);
        if (!rec) {
          return jsonResp(404, { error: 'Invite link expired. Generate a new invite link.' });
        }
        if (rec.status !== 'paired' || !rec.chatId) {
          return jsonResp(200, { ok: true, paired: false });
        }
        const partnerToken = await signPartnerToken(env, rec.chatId);
        return jsonResp(200, {
          ok: true,
          paired: true,
          chatId: rec.chatId,
          name: rec.name || 'Telegram User',
          username: rec.username || '',
          chatIdMasked: maskChatId(rec.chatId),
          partnerToken
        });
      }

      if (request.method === 'POST' && pathname === '/v1/otp/send') {
        const body = await request.json().catch(() => null);
        if (!body || typeof body !== 'object') {
          return jsonResp(400, { error: 'Invalid JSON payload.' });
        }
        const provider = body.provider === 'email' ? 'email' : (body.provider === 'telegram' ? 'telegram' : '');
        const kind = (body.kind === 'setup_otp' || body.kind === 'approval_otp') ? body.kind : '';
        const action = Object.prototype.hasOwnProperty.call(ALLOWED_ACTIONS, body.action) ? body.action : '';
        const code = String(body.code || '').trim();

        if (!provider || !kind || !action) {
          return jsonResp(400, { error: 'Invalid provider, kind, or action.' });
        }
        if (!OTP_CODE_RE.test(code)) {
          return jsonResp(400, { error: 'Valid 6-digit OTP code is required.' });
        }

        const ip = request.headers.get('CF-Connecting-IP') || 'unknown';
        if (!(await checkRateLimit(env, `ip:${ip}`, MAX_PER_IP_HOUR))) {
          return jsonResp(429, { error: 'Rate limit reached for this IP. Try again later.' });
        }

        const target = String(body.target || '').trim();
        const { subject, text } = buildFixedMessage({ kind, action, code });

        if (provider === 'telegram') {
          if (!CHAT_ID_RE.test(target)) {
            return jsonResp(400, { error: 'Invalid Telegram chat ID.' });
          }
          const okToken = await verifyPartnerToken(env, target, String(body.partnerToken || ''));
          if (!okToken) {
            return jsonResp(403, { error: 'Invalid or missing Telegram partner token. Reconnect Telegram.' });
          }
          if (!(await checkRateLimit(env, `tg:${target}`, MAX_PER_TARGET_HOUR))) {
            return jsonResp(429, { error: 'Too many Telegram codes sent to this chat. Try again in an hour.' });
          }
          await sendTelegram(env, target, text);
          logEvent('info', 'otp_sent', { provider: 'telegram', action, targetMasked: maskChatId(target) });
          return jsonResp(200, { ok: true, provider: 'telegram' });
        }

        const cleanEmail = target.toLowerCase();
        if (!EMAIL_RE.test(cleanEmail) || cleanEmail.length > 254) {
          return jsonResp(400, { error: 'Invalid email address.' });
        }
        if (!(await checkRateLimit(env, `em:${cleanEmail}`, MAX_PER_TARGET_HOUR))) {
          return jsonResp(429, { error: 'Too many emails sent to this address. Try again in an hour.' });
        }
        await sendEmail(env, cleanEmail, subject, text);
        logEvent('info', 'otp_sent', { provider: 'email', action, targetMasked: maskEmail(cleanEmail) });
        return jsonResp(200, { ok: true, provider: 'email' });
      }

      return jsonResp(404, { error: 'Not found' });
    } catch (err) {
      const message = err && err.message ? err.message : 'Relay error';
      logEvent('error', 'request_failed', { pathname, message });
      return jsonResp(502, { error: message });
    }
  }
};
