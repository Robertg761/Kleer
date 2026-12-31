# Kleer sign-in emails

Kleer's email configuration sends a six-digit **Sign-in code**. The app and TV sign-in page
accept the full [Supabase code length](https://supabase.com/docs/guides/local-development/cli/config#auth.email.otp_length)
of 6–10 digits so a differently configured project can still verify the code.
With email confirmation on, [Supabase uses two templates](https://supabase.com/docs/guides/auth/auth-email-passwordless#enable-email-otp).
**Confirm sign up** handles new or unconfirmed addresses. **Magic link or OTP** handles confirmed addresses.
Both use [the same HTML](templates/sign-in-code.html) with `{{ .Token }}` and no link.

## Check locally

Run from the repository root. The offline preview and tests require only Python 3.11+.
The last command checks the local config and file paths with Supabase CLI 3.8.0.

```sh
python3 supabase/sign_in_email.py
python3 -m unittest discover -s supabase/tests
supabase config validate
```

[Local settings](config.toml) require email confirmation and keep the ten-minute expiry.
Restart an existing local stack with `supabase stop` then `supabase start` to reload
[email templates](https://supabase.com/docs/guides/local-development/customizing-email-templates).
The in-memory service tests bypass Supabase Auth. To test Auth itself, use the **local** API URL,
publishable key (`apikey` header) and Mailpit shown by the CLI. With the local mail catcher running,
POST `{"email":"check@example.invalid","create_user":true}` to `/auth/v1/otp`. Read the code in Mailpit
and POST `{"email":"check@example.invalid","type":"email","token":"<six digits>"}` to `/auth/v1/verify`.
Repeat after the resend interval. Both verification responses should identify the same confirmed account.
Keep session responses private.

To check for truncation, set `otp_length = 8` in a disposable local stack and restart it.
Request a new code. The phone and TV sign-in page should accept all eight digits, including
any leading zeros. Use the latest email. A successful verification consumes the code even
if a later step fails. Restore the six-digit setting after the test.

## Apply to the hosted project

1. Verify the [Kleer project](https://supabase.com/dashboard/project/pgxgnbynuyicdzpbfmlt)
   reference **`pgxgnbynuyicdzpbfmlt`** against the client URL. The local `project_id` is just `kleer`.
   Privately record the current two subjects, bodies and email code length for rollback.
   In [Sign In / Providers](https://supabase.com/dashboard/project/pgxgnbynuyicdzpbfmlt/auth/providers),
   verify email sign-in is enabled and keep **Confirm email** on. Respect existing signup restrictions.
   An active [Send Email hook](https://supabase.com/docs/guides/auth/auth-hooks/send-email-hook) replaces built-in sending. Check its content separately.
2. Check [template eligibility](https://supabase.com/docs/guides/auth/auth-email-templates#editing-email-templates).
   Free projects created on or after June 3, 2026 using the built-in sender can reject edits
   with `entitlement_required`. Set up the approved custom sender below first if this applies.
3. Review the offline preview above. **Do not run `supabase config push`** for this change.
   It can also change signup, confirmation and expiry. Use either method below.

### Dashboard

Set the subject from [config.toml](config.toml) and paste the entire
[HTML file](templates/sign-in-code.html) into both [Confirm sign up](https://supabase.com/dashboard/project/pgxgnbynuyicdzpbfmlt/auth/templates/confirm-sign-up)
and [Magic link or OTP](https://supabase.com/dashboard/project/pgxgnbynuyicdzpbfmlt/auth/templates/magic-link-or-otp).
Set **Email OTP length** to **6** under the Email provider. Save and reopen each setting to verify.

### Management API

Use a short-lived [scoped access token](https://supabase.com/docs/reference/api/introduction)
for this project at the hidden terminal prompt. Keep it out of command lines, files and logs.
[Check](https://supabase.com/docs/reference/api/v1-get-auth-service-config) requires `auth_config_read`.
[Apply](https://supabase.com/docs/reference/api/v1-update-auth-service-config) requires `auth_config_write` and `project_admin_write`.

```sh
python3 supabase/sign_in_email.py --check pgxgnbynuyicdzpbfmlt
```

`--check` exits nonzero on differences or errors. Review any differences in the Dashboard.
If the five fields already match, skip the update. To apply the approved change, patch the five previewed fields and compare the response with this command.

```sh
python3 supabase/sign_in_email.py --apply pgxgnbynuyicdzpbfmlt
```

Run `--check` again to confirm. If a request fails, check access, template eligibility and the saved values before retrying.
Restore the five previous values in the Dashboard if needed. Neither command sends email.

## Check the Site URL separately (#110)

In [URL Configuration](https://supabase.com/dashboard/project/pgxgnbynuyicdzpbfmlt/auth/url-configuration),
replace a localhost fallback only after verifying an owner-controlled production HTTPS destination.
Keep redirects narrowly scoped. [Site URL](https://supabase.com/docs/guides/auth/redirect-urls) affects link-based flows.
Code entry needs no redirect. Changing this URL alone cannot supply a code.

## Set up delivery separately (#76)

[Supabase's built-in sender](https://supabase.com/docs/guides/auth/auth-smtp) is restricted to project team addresses and has a low quota.
The owner must choose a provider, verify the sending domain and From address, and configure SPF, DKIM and DMARC with the provider.
Enable custom SMTP and enter the sender, host, port, username and password directly in [SMTP settings](https://supabase.com/dashboard/project/pgxgnbynuyicdzpbfmlt/auth/smtp).
Review the provider and Auth rate limits. Keep credentials out of the repository.

## Verify delivery and sign-in

With permission, use a controlled external mailbox outside the project team.
Request a fresh code for a **new** Kleer account on a current device. Confirm the message has
six digits and no link, then enter the code and verify sign-in. After the resend interval,
use the **same confirmed address** on the TV sign-in page in a signed-out browser.
Verify a second code arrives, enter it and confirm the TV signs in to the same account.
An already signed-in phone can approve a TV without testing email. Keep addresses, codes and tokens out of issue reports.
