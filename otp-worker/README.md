# SaveGaze Zero-Setup OTP Relay (`savegaze-otp-relay`)

Standalone Cloudflare Worker that delivers SaveGaze Email OTP and Telegram OTP without requiring end users to configure SMTP credentials or Telegram Bot tokens.

- **Worker URL:** `https://savegaze-otp-relay.focusguard-app.workers.dev`
- **KV Namespace Binding:** `PAIRINGS` (`SAVEGAZE_PAIRINGS`)
- **Pre-configured Secret:** `RELAY_SIGNING_SECRET` (auto-generated during deployment)

## One-Time Activation Steps

### 1. Create a Telegram Bot
1. Open `@BotFather` in Telegram and run `/newbot`.
2. Copy the new **Bot Token** (`123456789:ABC...`).

### 2. Add Secrets & Sender Variable in Cloudflare
Open **Cloudflare Dashboard → Workers & Pages → `savegaze-otp-relay` → Settings → Variables and Secrets** (or run `npx wrangler secret put <NAME>` inside `otp-worker/`):

| Name | Type | Value |
|------|------|-------|
| `TELEGRAM_BOT_TOKEN` | Secret | Your new `@BotFather` bot token |
| `TELEGRAM_WEBHOOK_SECRET` | Secret | Any random 32+ character alphanumeric string (keep it handy for Step 3) |
| `EMAIL_API_KEY` | Secret | Your Brevo API key (300 free emails/day) or Resend API key |
| `EMAIL_FROM` | Text Variable | Verified sender email address in Brevo (or leave default if using `EMAIL_PROVIDER=resend`) |

*(Optional: Set `EMAIL_PROVIDER` to `resend` if using Resend instead of the default `brevo`.)*

### 3. Register the Telegram Webhook
Run once in PowerShell (replacing `<BOT_TOKEN>` and `<WEBHOOK_SECRET>`):

```powershell
Invoke-RestMethod -Method Post -Uri "https://api.telegram.org/bot<BOT_TOKEN>/setWebhook" -ContentType "application/json" -Body (@{
  url = "https://savegaze-otp-relay.focusguard-app.workers.dev/v1/telegram/webhook"
  secret_token = "<WEBHOOK_SECRET>"
} | ConvertTo-Json)
```

### 4. Verify Health
```powershell
Invoke-RestMethod -Uri "https://savegaze-otp-relay.focusguard-app.workers.dev/health"
```
Confirm `telegramEnabled: true`, `emailEnabled: true`, `emailFromConfigured: true`, `webhookSecretConfigured: true`, and `botUsername` is populated.

## Local Unit Tests
```powershell
node --test test/worker.test.mjs
```
