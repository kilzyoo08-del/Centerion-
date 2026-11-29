# Подключение Android к Supabase — Centerion

## Уже настроено

- Supabase project ref: `tdqyhptkrmxoohfpfwvs`, region `eu-west-1`, project status `ACTIVE_HEALTHY`.
- Project URL: `https://tdqyhptkrmxoohfpfwvs.supabase.co`.
- Edge Function `centerion`: ACTIVE, version 12, JWT verification enabled.
- Android uses the public `sb_publishable_` key. This key is intended for client applications; no service-role key or runtime token is placed in the APK.
- The old temporary ngrok URL is removed from the Android API client.
- Android creates and refreshes a Supabase anonymous session, then calls `/functions/v1/centerion/v1/chat` with the user's JWT.
- The function scopes memory and conversation queries to the authenticated user.

## One dashboard setting required

The Android client uses anonymous Supabase Auth so the first launch does not ask for email or password. Supabase projects have anonymous sign-ins disabled by default unless enabled.

In Supabase Dashboard:
1. Open Authentication.
2. Open Sign In / Providers (or Auth Providers).
3. Enable **Allow anonymous sign-ins / Anonymous Sign-Ins**.
4. Save the setting.

This is required because the Edge Function has JWT verification enabled and verifies the user through `auth.getUser()`. Do not turn JWT verification off.

Anonymous accounts are device-local in this first version. Clearing app data or changing phones loses access to that anonymous account unless account linking/sign-in is added later.

## Current functionality and honest limitations

- Supabase Auth session: connected from Android.
- Supabase Edge Function API: connected from Android.
- Supabase conversation, settings and memory endpoints: available through the existing function.
- Chat: currently returns `503 model_unavailable` until a language-model runtime is connected. Supabase Edge Functions are the API/server layer, not a host for a multi-gigabyte language model.
- Image and file analysis: not enabled in the current Edge Function; Android shows a clear unavailable message rather than pretending to process uploads.
- Programming kernel: remains unavailable until a runtime/kernel worker is connected.

## Build

After enabling anonymous sign-ins, run the GitHub Actions workflow **Android build** on the merged branch. Download the `centerion-debug-apk` artifact and install it on the Android device.

## Security notes

- The publishable key is public and is not an admin secret.
- Never put Supabase service-role keys, PostHog personal API keys, or Centerion runtime tokens in Android code or APK.
- Keep Edge Function JWT verification enabled.
- Anonymous sign-ins are rate-limited by Supabase; add CAPTCHA/abuse controls before a public release.
