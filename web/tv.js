(() => {
  const cfg = window.KLEER;
  const sb = window.supabase.createClient(cfg.supabaseUrl, cfg.publishableKey, { auth: { persistSession: false } });
  const tvCode = (new URLSearchParams(location.search).get("code") || "").toUpperCase().replace(/[^A-Z0-9]/g, "");
  const $ = (id) => document.getElementById(id);
  const show = (id) => ["email-step", "code-step", "done"].forEach((x) => ($(x).hidden = x !== id));
  const fail = (msg) => ($("error").textContent = msg);
  $("tvcode").textContent = tvCode || "missing";
  if (!tvCode) fail("This link has no TV code. Scan the QR code on your TV again.");

  $("email-step").addEventListener("submit", async (e) => {
    e.preventDefault(); fail("");
    const button = e.submitter; button.disabled = true;
    const { error } = await sb.auth.signInWithOtp({ email: $("email").value.trim(), options: { shouldCreateUser: true } });
    button.disabled = false;
    if (error) return fail("We couldn't send a code to that email. Check it and try again.");
    show("code-step"); $("code").focus();
  });

  $("code-step").addEventListener("submit", async (e) => {
    e.preventDefault(); fail("");
    const button = e.submitter; button.disabled = true;
    const { data, error } = await sb.auth.verifyOtp({ email: $("email").value.trim(), token: $("code").value.trim(), type: "email" });
    if (error || !data.session) { button.disabled = false; return fail("That code didn't work. Check it, or go back and ask for a new one."); }
    const res = await fetch(cfg.supabaseUrl + "/functions/v1/kleer/tv/approve", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ code: tvCode, accessToken: data.session.access_token }),
    }).then((r) => r.json()).catch(() => null);
    button.disabled = false;
    if (!res || !res.result) return fail("This TV code has expired. Start the sign-in on your TV again.");
    show("done");
  });
})();
