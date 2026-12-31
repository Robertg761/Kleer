(() => {
  const cfg = window.KLEER;
  const sb = window.supabase.createClient(cfg.supabaseUrl, cfg.publishableKey, { auth: { persistSession: false } });
  const tvCode = (new URLSearchParams(location.search).get("code") || "").toUpperCase().replace(/[^A-Z0-9]/g, "");
  const $ = (id) => document.getElementById(id);
  const show = (id) => ["email-step", "code-step", "done"].forEach((x) => ($(x).hidden = x !== id));
  const fail = (msg) => ($("error").textContent = msg);
  const unavailable = "Kleer's account service didn't answer. Try again in a minute.";
  function authError(error, verifying) {
    if (error?.status === 429) return "Too many attempts. Wait a while and try again.";
    if (!(error?.status >= 400 && error.status < 500)) return unavailable;
    if (verifying) {
      if (error.code === "otp_expired" || (error.status === 403 && !error.code))
        return "That code is invalid or expired. Enter the full code from the latest email or get a new one.";
    } else {
      if (error.code === "email_address_not_authorized") return "Kleer can't send sign-in emails to this address yet.";
      if (error.code === "email_address_invalid" || (!error.code && [400, 422].includes(error.status)))
        return "Check your email address and try again.";
    }
    return unavailable;
  }

  $("tvcode").textContent = tvCode || "missing";
  if (!tvCode) {
    show(null);
    return fail("This link has no TV code. Scan the QR code on your TV again.");
  }

  function onSubmit(id, submit) {
    const form = $(id);
    form.addEventListener("submit", async (event) => {
      event.preventDefault();
      if (form.hidden || form.querySelector("button[type=submit]").disabled) return;
      fail("");
      for (const field of form.elements) field.disabled = true;
      try { await submit(); }
      catch { fail(unavailable); }
      finally { for (const field of form.elements) field.disabled = false; }
    });
  }

  let email;
  onSubmit("email-step", async () => {
    email = $("email").value.trim();
    const { error } = await sb.auth.signInWithOtp({ email, options: { shouldCreateUser: true } });
    if (error) return fail(authError(error, false));
    $("code").value = "";
    show("code-step"); $("code").focus();
  });

  $("change-email").addEventListener("click", () => {
    fail(""); $("code").value = "";
    show("email-step"); $("email").focus();
  });

  onSubmit("code-step", async () => {
    const token = $("code").value.normalize("NFKC").replace(/[\s-]/g, "")
      .replace(/[٠-٩۰-۹]/g, (digit) => "٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹".indexOf(digit) % 10);
    if (!/^\d{6,10}$/.test(token)) return fail("Enter the full sign-in code from your email.");
    const { data, error } = await sb.auth.verifyOtp({ email, token, type: "email" });
    if (error || !data?.session?.access_token) return fail(authError(error, true));

    // Verification already consumed the email code, even if the TV approval fails.
    $("code").value = "";
    const res = await fetch(cfg.supabaseUrl + "/functions/v1/kleer/tv/approve", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ code: tvCode, accessToken: data.session.access_token }),
    }).then((r) => r.json()).catch(() => null);
    if (res?.error?.code === 3) {
      show(null);
      return fail("This TV code has expired. Start the sign-in on your TV again.");
    }
    if (!res?.result?.success) {
      show("email-step");
      return fail("Your code worked. Check your TV. If it's still waiting, request a new code.");
    }
    show("done");
  });
})();
