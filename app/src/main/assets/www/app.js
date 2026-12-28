/* 🇩🇪 Übersetzen — UI. The heavy work (Whisper, text reading, translation) runs natively: window.Ad (Kotlin). */
(function () {
  "use strict";
  const $ = (s) => document.querySelector(s);
  const esc = (s) => String(s == null ? "" : s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  const N = window.Ad || null;
  const pref = (k, d) => { try { const v = N ? N.getPref(k, d) : localStorage.getItem("p_" + k); return v == null || v === "" ? d : v; } catch (_) { return d; } };
  const setPref = (k, v) => { try { N ? N.setPref(k, String(v)) : localStorage.setItem("p_" + k, String(v)); } catch (_) {} };
  function toast(m) { const e = $("#toast"); e.textContent = m; e.style.display = "block"; clearTimeout(toast.t); toast.t = setTimeout(() => { e.style.display = "none"; }, 2200); }

  let screenOn = !!(N && N.screenOn && N.screenOn());
  let view = "home", SRC = null, STEP = null, RES = null, ERR = "", playing = false, manual = false;
  const hist = () => { try { return JSON.parse(pref("hist", "[]")) || []; } catch (_) { return []; } };

  // ---------- target language ----------
  function syncTgt() { const t = pref("target", "en"); [...$("#tgt").children].forEach((b) => b.classList.toggle("on", b.dataset.t === t)); }
  $("#tgt").onclick = (e) => {
    const b = e.target.closest("[data-t]"); if (!b) return; setPref("target", b.dataset.t); syncTgt();
    if (RES && RES.de) { RES = null; STEP = { step: "translate", p: -1 }; render(); N && N.translateText(lastDe); }
  };
  let lastDe = "";

  // ---------- screens ----------
  const STEPS = { open: "📂 Opening…", ocr: "📸 Reading the screenshot…", download: "⬇️ Downloading the voice model (once)…", listen: "🎧 Listening to the voice message…",
    trmodel: "⬇️ Downloading the translation model (once)…", translate: "🌍 Translating…", modelready: "✅ Voice model ready" };
  function home() {
    const h = hist();
    return `<div class="how"><div class="em">🎧 📸</div><h2>Share it with Übersetzen</h2><div style="color:var(--ink2)">German voice message or screenshot → English / Arabic</div></div>
      <div class="steps"><div><b>1</b><span>In WhatsApp (or any app) long-press the voice message or screenshot</span></div>
      <div><b>2</b><span>Tap <b style="all:unset;font-weight:700">Share ↗</b></span></div><div><b>3</b><span>Choose <b style="all:unset;font-weight:700">🇩🇪 Übersetzen</b> — done</span></div></div>
      <div class="card scr${screenOn ? " on" : ""}"><div class="scrt"><span class="scri">📱</span><div style="flex:1"><b>Translate other apps</b><div style="color:var(--ink3);font-size:14px">${screenOn
        ? "On — open any German app and tap the 🇩🇪 button. Tap again to close. Long-press to stop."
        : "A 🇩🇪 button floats over every app. Tap it → the German on screen is replaced by your language."}</div></div></div>
        <button class="btn${screenOn ? " ghost" : ""}" id="scr">${screenOn ? "⏹ Stop floating button" : "🇩🇪 Start floating button"}</button></div>
      <div class="picks"><button data-pick="image">${ic("image")}Screenshot</button><button data-pick="audio">${ic("mic")}Voice / audio</button><button data-pick="text">${ic("type")}Type text</button></div>
      ${h.length ? `<div class="card hist"><h3>${ic("history")}Recent</h3>${h.slice(0, 15).map((x, i) => `<button class="h" data-h="${i}"><small>${x.kind === "audio" ? "🎧" : x.kind === "image" ? "📸" : "✍️"} ${esc(x.at)}</small><span>${esc(x.en || x.ar || "")}</span></button>`).join("")}</div>` : ""}`;
  }
  function source() {
    if (!SRC) return "";
    if (SRC.kind === "image" && SRC.thumb) return `<div class="card src"><img src="${esc(SRC.thumb)}" alt=""></div>`;
    if (SRC.kind === "audio") return `<div class="card srcA"><button class="play" id="play">${ic(playing ? "square" : "play")}</button><div><b>🎧 Voice message</b><div style="color:var(--ink3);font-size:14px">${esc(SRC.name)}</div></div></div>`;
    return "";
  }
  function progress() {
    if (!STEP) return "";
    const p = STEP.p, lbl = STEPS[STEP.step] || "…", mb = STEP.step === "download" && STEP.x ? ` (~${STEP.x} MB)` : "";
    return `<div class="card prog"><div class="lbl"><span>${lbl}${mb}</span><span>${p >= 0 ? Math.round(p * 100) + "%" : ""}</span></div><div class="bar${p >= 0 ? "" : " ind"}"><i style="width:${p >= 0 ? Math.round(p * 100) : 35}%"></i></div>
      ${STEP.step === "listen" ? `<div style="color:var(--ink3);font-size:13px;margin-top:8px">Runs on your phone — about as long as the message itself.</div>` : ""}</div>`;
  }
  const tcard = (flag, title, txt, cls, key) => `<div class="card"><h3>${flag} ${title}</h3><div class="big ${cls}">${esc(txt)}</div>
    <div class="acts"><button data-copy="${key}">${ic("copy")}Copy</button><button data-share="${key}">${ic("share-2")}Share</button></div></div>`;
  function result() {
    if (!RES) return "";
    let h = "";
    if (RES.en != null) h += tcard("🇬🇧", "English", RES.en, "", "en");
    if (RES.ar != null) h += tcard("🇸🇦", "العربية", RES.ar, "ar", "ar");
    h += `<div class="card"><details${RES.en == null && RES.ar == null ? " open" : ""}><summary>${ic("chevron-down")}🇩🇪 Original (German)</summary>
      <textarea class="de" id="de" dir="ltr">${esc(RES.de)}</textarea><button class="btn ghost" id="retr">${ic("refresh-cw")} Fix text & translate again</button></details>
      <div class="acts"><button data-copy="de">${ic("copy")}Copy German</button></div></div>`;
    return h;
  }
  function render() {
    let h = "";
    if (view === "home") h = home();
    else if (view === "text") h = `<div class="card"><h3>${ic("type")}German text</h3><textarea class="de" id="de" dir="ltr" placeholder="Text hier einfügen…"></textarea><button class="btn" id="go">${ic("languages")} Translate</button></div><button class="btn ghost" data-home>Back</button>`;
    else {
      h = source() + progress() + (ERR ? `<div class="card err">⚠️ ${esc(ERR)}</div>` : "") + result();
      if (RES || ERR) h += `<button class="btn ghost" data-home>${ic("check")} Done</button>`;
    }
    $("#main").innerHTML = h;
    window.scrollTo(0, view === "work" && RES ? 0 : window.scrollY);
  }

  // ---------- events from Kotlin ----------
  window.App = {
    onSource(j) { SRC = JSON.parse(j); RES = null; ERR = ""; view = "work"; render(); },
    onStep(j) { STEP = JSON.parse(j); if (view !== "work") { view = "work"; ERR = ""; RES = null; } if (STEP.step === "modelready") { STEP = null; toast("✅ Voice model ready"); if (sheetOn()) settings(); } render(); },
    onResult(j) {
      RES = JSON.parse(j); STEP = null; ERR = ""; view = "work"; lastDe = RES.de;
      const at = new Date().toLocaleString([], { day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit" });
      const h = hist(); if (!h[0] || h[0].de !== RES.de || h[0].en !== RES.en || h[0].ar !== RES.ar) { h.unshift({ de: RES.de, en: RES.en, ar: RES.ar, kind: RES.kind, at }); setPref("hist", JSON.stringify(h.slice(0, 30))); }
      render();
    },
    onError(j) { ERR = JSON.parse(j).msg || "Error"; STEP = null; view = "work"; render(); },
    onPlay(on) { playing = !!on; render(); },
    onScreen(on) { if (screenOn === !!on) return; screenOn = !!on; if (view === "home") render(); },
    onUpdate(json) {
      let u = null; try { u = json ? JSON.parse(json) : null; } catch (_) {}
      const cur = N && N.versionCode ? Number(N.versionCode()) : 0;
      if (manual) { toast(u && u.code > cur ? "⬇️ New version 1.0." + u.code + " — installs when you close the app" : "✅ You have the newest version"); if (u && u.code > cur) try { N.installUpdate(u.url); } catch (_) {} }
      manual = false;
    },
    onProgress() {}, onInstallMsg: (m) => toast(m),
    back() { if (sheetOn()) { unsheet(); return true; } if (view !== "home") { goHome(); return true; } return false; },
  };
  function goHome() { view = "home"; SRC = null; STEP = null; RES = null; ERR = ""; render(); }

  document.addEventListener("click", (e) => {
    const t = e.target.closest("button"); if (!t) return;
    if (t.dataset.pick) { if (t.dataset.pick === "text") { view = "text"; render(); setTimeout(() => $("#de") && $("#de").focus(), 50); } else if (N) N.pick(t.dataset.pick); else toast("Only in the app"); return; }
    if (t.hasAttribute("data-home")) return goHome();
    if (t.id === "go" || t.id === "retr") { const v = ($("#de") || {}).value || ""; if (!v.trim()) return; SRC = t.id === "go" ? { kind: "text" } : SRC; lastDe = v; RES = null; ERR = ""; view = "work"; STEP = { step: "translate", p: -1 }; render(); if (N) N.translateText(v); return; }
    if (t.id === "play") { N && N.play(); return; }
    if (t.id === "scr") { if (!N) return toast("Only in the app"); if (screenOn) N.screenStop(); else { toast("Allow screen capture so the app can read the German text"); N.screenStart(); } return; }
    if (t.dataset.copy) { const s = t.dataset.copy === "de" ? (($("#de") || {}).value || RES.de) : RES[t.dataset.copy]; N ? N.copy(s) : navigator.clipboard && navigator.clipboard.writeText(s); toast("Copied ✓"); return; }
    if (t.dataset.share) { const s = RES[t.dataset.share]; N ? N.share(s) : toast(s); return; }
    if (t.dataset.h != null) { const x = hist()[+t.dataset.h]; if (!x) return; RES = Object.assign({}, x); lastDe = x.de; SRC = null; STEP = null; ERR = ""; view = "work"; render(); return; }
  });

  // ---------- settings ----------
  const sheetOn = () => $("#sheet").classList.contains("on");
  function unsheet() { $("#sheet").classList.remove("on"); }
  $("#sheet").onclick = (e) => { if (e.target.id === "sheet") unsheet(); };
  function settings() {
    const q = pref("quality", "base"), has = (m) => (N && N.hasModel ? N.hasModel(m) : false), v = N && N.version ? N.version() : "1.0.dev";
    const opt = (id, name, mb, note) => `<button class="opt${q === id ? " on" : ""}" data-q="${id}"><span style="font-size:24px">${id === "base" ? "⚡" : "🎯"}</span><span style="flex:1"><b>${name}</b><small>${note} · ~${mb} MB · ${has(id) ? "✅ downloaded" : "not downloaded yet"}</small></span></button>`;
    $("#sheetIn").innerHTML = `<h3 style="margin:0 0 6px">⚙️ Settings</h3>
      <div style="font-weight:700;margin-top:10px">🎧 Voice messages</div>
      ${opt("base", "Fast", 160, "good for clear voice notes")}${opt("small", "Accurate", 375, "better for fast or noisy speech, slower")}
      <button class="btn ghost" id="dl">${ic("download")} ${has(q) ? "Model ready ✓" : "Download now (Wi-Fi recommended)"}</button>
      <div style="color:var(--ink3);font-size:13px;margin-top:8px">Speech and translation run on your phone. Voice messages never leave it.</div>
      <div class="set"><span>🔍 Check for update</span><button class="btn ghost" style="width:auto;margin:0;padding:8px 14px" id="upd">Check now</button></div>
      <div class="set"><span>ℹ️ Version</span><b>${esc(v)}</b></div>
      <div class="set"><span>🗑️ Clear recent</span><button class="btn ghost" style="width:auto;margin:0;padding:8px 14px" id="clr">Clear</button></div>
      <div class="credit">Designed by Muhammad Toffaha</div><button class="btn" id="ok">OK</button>`;
    $("#sheet").classList.add("on");
    $("#sheetIn").onclick = (e) => {
      const b = e.target.closest("button"); if (!b) return;
      if (b.dataset.q) { setPref("quality", b.dataset.q); settings(); }
      else if (b.id === "dl") { const qq = pref("quality", "base"); if (!has(qq) && N) { N.downloadModel(qq); unsheet(); } }
      else if (b.id === "upd") { manual = true; toast("Checking…"); try { N.checkUpdate(); } catch (_) { App.onUpdate(""); } }
      else if (b.id === "clr") { setPref("hist", "[]"); toast("Cleared"); if (view === "home") render(); }
      else if (b.id === "ok") unsheet();
    };
  }
  $("#setBtn").innerHTML = ic("settings"); $("#setBtn").onclick = settings;

  syncTgt(); render();
  try { N && N.ready(); } catch (_) {}
  setTimeout(() => { try { N && N.checkUpdate(); } catch (_) {} }, 3000);
})();
