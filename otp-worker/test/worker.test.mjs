import test from 'node:test';
import assert from 'node:assert/strict';
import worker from '../src/worker.js';

function createMemoryKv() {
  const store = new Map();
  return {
    async get(key) {
      return store.has(key) ? store.get(key) : null;
    },
    async put(key, value) {
      store.set(key, String(value));
    },
    async delete(key) {
      store.delete(key);
    },
    _store: store
  };
}

function makeEnv(overrides = {}) {
  return {
    PAIRINGS: createMemoryKv(),
    RELAY_SIGNING_SECRET: 'test-signing-secret-32-bytes-minimum',
    TELEGRAM_BOT_TOKEN: '123456:TEST_BOT_TOKEN',
    TELEGRAM_BOT_USERNAME: 'SaveGazeOtpBot',
    TELEGRAM_WEBHOOK_SECRET: 'super-secret-webhook-token',
    EMAIL_API_KEY: 'test-email-api-key',
    EMAIL_PROVIDER: 'brevo',
    EMAIL_FROM: 'noreply@example.com',
    EMAIL_FROM_NAME: 'SaveGaze',
    ...overrides
  };
}

function req(path, { method = 'GET', body, headers = {} } = {}) {
  const init = { method, headers: { ...headers } };
  if (body !== undefined) {
    init.body = JSON.stringify(body);
    init.headers['Content-Type'] = 'application/json';
  }
  return new Request(`https://savegaze-otp-relay.focusguard-app.workers.dev${path}`, init);
}

test('GET /health reports unconfigured vs configured flags without leaking secrets', async () => {
  const resUnconf = await worker.fetch(req('/health'), { PAIRINGS: createMemoryKv() });
  assert.equal(resUnconf.status, 200);
  const d1 = await resUnconf.json();
  assert.equal(d1.ok, true);
  assert.equal(d1.service, 'savegaze-otp-relay');
  assert.equal(d1.telegramEnabled, false);
  assert.equal(d1.emailEnabled, false);
  assert.equal(d1.emailFromConfigured, false);
  assert.equal(d1.webhookSecretConfigured, false);

  const resConf = await worker.fetch(req('/health'), makeEnv());
  assert.equal(resConf.status, 200);
  const d2 = await resConf.json();
  assert.equal(d2.ok, true);
  assert.equal(d2.botUsername, 'SaveGazeOtpBot');
  assert.equal(d2.telegramEnabled, true);
  assert.equal(d2.emailEnabled, true);
  assert.equal(d2.emailFromConfigured, true);
  assert.equal(d2.webhookSecretConfigured, true);
  assert.equal(JSON.stringify(d2).includes('TEST_BOT_TOKEN'), false);
});

test('POST /v1/telegram/webhook fails closed when secret missing or invalid', async () => {
  const envNoSecret = makeEnv({ TELEGRAM_WEBHOOK_SECRET: '' });
  const r503 = await worker.fetch(req('/v1/telegram/webhook', { method: 'POST', body: {} }), envNoSecret);
  assert.equal(r503.status, 503);

  const env = makeEnv();
  const r403 = await worker.fetch(
    req('/v1/telegram/webhook', {
      method: 'POST',
      headers: { 'X-Telegram-Bot-Api-Secret-Token': 'wrong-secret' },
      body: {}
    }),
    env
  );
  assert.equal(r403.status, 403);
});

test('Telegram full pairing lifecycle and OTP send with signed partnerToken', async () => {
  const env = makeEnv();
  const sentMessages = [];
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    const u = String(url);
    if (u.includes('/sendMessage')) {
      sentMessages.push(JSON.parse(init.body));
      return new Response(JSON.stringify({ ok: true, result: { message_id: 1 } }), { status: 200 });
    }
    throw new Error(`Unexpected fetch: ${u}`);
  };

  try {
    // 1. pair-start
    const rStart = await worker.fetch(req('/v1/telegram/pair-start', { method: 'POST' }), env);
    assert.equal(rStart.status, 200);
    const startData = await rStart.json();
    assert.equal(startData.ok, true);
    assert.match(startData.pairCode, /^[A-Z0-9]{10}$/);
    assert.equal(startData.inviteUrl, `https://t.me/SaveGazeOtpBot?start=${startData.pairCode}`);

    // 2. pair-status before /start -> paired: false
    const rPending = await worker.fetch(req(`/v1/telegram/pair-status?code=${startData.pairCode}`), env);
    assert.equal(rPending.status, 200);
    assert.equal((await rPending.json()).paired, false);

    // 3. Telegram webhook receives /start <pairCode>
    const rHook = await worker.fetch(
      req('/v1/telegram/webhook', {
        method: 'POST',
        headers: { 'X-Telegram-Bot-Api-Secret-Token': env.TELEGRAM_WEBHOOK_SECRET },
        body: {
          message: {
            text: `/start ${startData.pairCode}`,
            chat: { id: 987654321, first_name: 'Ali', username: 'ali_sg' }
          }
        }
      }),
      env
    );
    assert.equal(rHook.status, 200);
    assert.equal(sentMessages.length, 1);
    assert.match(sentMessages[0].text, /Connected to SaveGaze/);

    // 4. pair-status now returns paired: true + signed partnerToken
    const rPaired = await worker.fetch(req(`/v1/telegram/pair-status?code=${startData.pairCode}`), env);
    assert.equal(rPaired.status, 200);
    const pairedData = await rPaired.json();
    assert.equal(pairedData.paired, true);
    assert.equal(pairedData.chatId, '987654321');
    assert.equal(pairedData.username, '@ali_sg');
    assert.ok(pairedData.partnerToken.includes('.'));

    // 5. Reject forged partnerToken
    const rForged = await worker.fetch(
      req('/v1/otp/send', {
        method: 'POST',
        body: {
          provider: 'telegram',
          kind: 'approval_otp',
          action: 'uninstall',
          code: '123456',
          target: '987654321',
          partnerToken: 'forged.token'
        }
      }),
      env
    );
    assert.equal(rForged.status, 403);

    // 6. Accept valid partnerToken
    const rSend = await worker.fetch(
      req('/v1/otp/send', {
        method: 'POST',
        body: {
          provider: 'telegram',
          kind: 'approval_otp',
          action: 'uninstall',
          code: '482910',
          target: '987654321',
          partnerToken: pairedData.partnerToken
        }
      }),
      env
    );
    assert.equal(rSend.status, 200);
    assert.equal(sentMessages.length, 2);
    assert.match(sentMessages[1].text, /SaveGaze Verification Code/);
    assert.match(sentMessages[1].text, /482910/);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test('POST /v1/otp/send Email validates inputs, sends via Brevo & Resend, and enforces per-target rate limit', async () => {
  const emailCalls = [];
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    emailCalls.push({ url: String(url), headers: init.headers, body: JSON.parse(init.body) });
    return new Response(JSON.stringify({ id: 'msg_1' }), { status: 200 });
  };

  try {
    const env = makeEnv();

    // Invalid email -> 400
    const rBadEmail = await worker.fetch(
      req('/v1/otp/send', {
        method: 'POST',
        body: { provider: 'email', kind: 'setup_otp', action: 'setup', code: '123456', target: 'bad-email' }
      }),
      env
    );
    assert.equal(rBadEmail.status, 400);

    // Non-6-digit code -> 400
    const rBadCode = await worker.fetch(
      req('/v1/otp/send', {
        method: 'POST',
        body: { provider: 'email', kind: 'setup_otp', action: 'setup', code: '12ab', target: 'user@example.com' }
      }),
      env
    );
    assert.equal(rBadCode.status, 400);

    // Unknown action -> 400
    const rBadAction = await worker.fetch(
      req('/v1/otp/send', {
        method: 'POST',
        body: { provider: 'email', kind: 'setup_otp', action: 'phishing_custom', code: '123456', target: 'user@example.com' }
      }),
      env
    );
    assert.equal(rBadAction.status, 400);

    // Send 8 emails via Brevo (allowed) -> 9th hits per-target rate limit (429)
    for (let i = 0; i < 8; i++) {
      const rOk = await worker.fetch(
        req('/v1/otp/send', {
          method: 'POST',
          headers: { 'CF-Connecting-IP': `198.51.100.${i}` },
          body: { provider: 'email', kind: 'setup_otp', action: 'setup', code: '654321', target: 'user@example.com' }
        }),
        env
      );
      assert.equal(rOk.status, 200);
    }
    assert.equal(emailCalls[0].url, 'https://api.brevo.com/v3/smtp/email');
    assert.equal(emailCalls[0].body.sender.name, 'SaveGaze');

    const rLimit = await worker.fetch(
      req('/v1/otp/send', {
        method: 'POST',
        headers: { 'CF-Connecting-IP': '198.51.100.99' },
        body: { provider: 'email', kind: 'setup_otp', action: 'setup', code: '654321', target: 'user@example.com' }
      }),
      env
    );
    assert.equal(rLimit.status, 429);

    // Resend provider test
    const resendEnv = makeEnv({ EMAIL_PROVIDER: 'resend', EMAIL_FROM: '' });
    const rResend = await worker.fetch(
      req('/v1/otp/send', {
        method: 'POST',
        body: { provider: 'email', kind: 'approval_otp', action: 'unlock', code: '999000', target: 'other@example.com' }
      }),
      resendEnv
    );
    assert.equal(rResend.status, 200);
    const lastCall = emailCalls[emailCalls.length - 1];
    assert.equal(lastCall.url, 'https://api.resend.com/emails');
    assert.equal(lastCall.body.from, 'SaveGaze <onboarding@resend.dev>');
  } finally {
    globalThis.fetch = origFetch;
  }
});

test('Telegram webhook replies with guidance on bare /start and accepts plain pair code', async () => {
  const env = makeEnv();
  const sentMessages = [];
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    if (String(url).includes('/sendMessage')) {
      sentMessages.push(JSON.parse(init.body));
      return new Response(JSON.stringify({ ok: true, result: { message_id: 2 } }), { status: 200 });
    }
    throw new Error(`Unexpected fetch: ${url}`);
  };

  try {
    const rStart = await worker.fetch(req('/v1/telegram/pair-start', { method: 'POST' }), env);
    const { pairCode } = await rStart.json();

    // Bare /start sends guidance message
    const rBare = await worker.fetch(
      req('/v1/telegram/webhook', {
        method: 'POST',
        headers: { 'X-Telegram-Bot-Api-Secret-Token': env.TELEGRAM_WEBHOOK_SECRET },
        body: { message: { text: '/start', chat: { id: 555666777, first_name: 'Sam' } } }
      }),
      env
    );
    assert.equal(rBare.status, 200);
    assert.equal(sentMessages.length, 1);
    assert.match(sentMessages[0].text, /pairing code/i);

    // Replying with plain code pairs cleanly
    const rPlain = await worker.fetch(
      req('/v1/telegram/webhook', {
        method: 'POST',
        headers: { 'X-Telegram-Bot-Api-Secret-Token': env.TELEGRAM_WEBHOOK_SECRET },
        body: { message: { text: pairCode.toLowerCase(), chat: { id: 555666777, first_name: 'Sam' } } }
      }),
      env
    );
    assert.equal(rPlain.status, 200);
    assert.equal(sentMessages.length, 2);
    assert.match(sentMessages[1].text, /Connected to SaveGaze/);

    const rPaired = await worker.fetch(req(`/v1/telegram/pair-status?code=${pairCode}`), env);
    assert.equal((await rPaired.json()).paired, true);
  } finally {
    globalThis.fetch = origFetch;
  }
});

function createMemoryD1() {
  const rows = new Map();
  return {
    prepare(sql) {
      return {
        bind(...args) {
          return {
            async run() {
              if (sql.startsWith('INSERT OR REPLACE')) {
                const [code, status, created_at, expires_at] = args;
                rows.set(code, { code, status, chat_id: null, name: null, username: null, created_at, paired_at: null, expires_at });
              } else if (sql.startsWith('UPDATE pairings')) {
                const [status, chat_id, name, username, paired_at, expires_at, code] = args;
                const prev = rows.get(code);
                if (prev) rows.set(code, { ...prev, status, chat_id, name, username, paired_at, expires_at });
              }
              return { success: true };
            },
            async first() {
              const [code, now] = args;
              const row = rows.get(code);
              if (!row || row.expires_at <= now) return null;
              return row;
            }
          };
        }
      };
    }
  };
}

test('Telegram pairing uses strongly consistent D1 store when DB binding is present', async () => {
  const env = makeEnv({ DB: createMemoryD1(), PAIRINGS: null });
  const origFetch = globalThis.fetch;
  globalThis.fetch = async () => new Response(JSON.stringify({ ok: true, result: { message_id: 9 } }), { status: 200 });
  try {
    const h = await (await worker.fetch(req('/health'), env)).json();
    assert.equal(h.strongPairingStore, true);

    const { pairCode } = await (await worker.fetch(req('/v1/telegram/pair-start', { method: 'POST' }), env)).json();
    assert.equal((await (await worker.fetch(req(`/v1/telegram/pair-status?code=${pairCode}`), env)).json()).paired, false);

    await worker.fetch(
      req('/v1/telegram/webhook', {
        method: 'POST',
        headers: { 'X-Telegram-Bot-Api-Secret-Token': env.TELEGRAM_WEBHOOK_SECRET },
        body: { message: { text: `/start ${pairCode}`, chat: { id: 1816429466, first_name: 'Mahim', username: 'Mahimtalukder5' } } }
      }),
      env
    );

    const status = await (await worker.fetch(req(`/v1/telegram/pair-status?code=${pairCode}`), env)).json();
    assert.equal(status.paired, true);
    assert.equal(status.chatId, '1816429466');
    assert.equal(status.username, '@Mahimtalukder5');
    assert.ok(status.partnerToken.includes('.'));
  } finally {
    globalThis.fetch = origFetch;
  }
});
