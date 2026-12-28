// 🤖 Übersetzen robot: fake native bridge, drives share → progress → result → history → settings.
const { chromium } = require("playwright");
const path = require("path");
const W = "file://" + path.resolve(__dirname, "../app/src/main/assets/www/index.html");
let fails = 0; const ok = (c, m) => { console.log((c ? "  ✓ " : "  ❌ ") + m); if (!c) fails++; };
(async () => {
  const b = await chromium.launch(); const p = await b.newPage({ viewport: { width: 400, height: 860 } });
  const errs = []; p.on("pageerror", (e) => errs.push(e.message));
  await p.addInitScript(() => {
    const prefs = {}; window.calls = [];
    window.Ad = { getPref: (k, d) => (k in prefs ? prefs[k] : d), setPref: (k, v) => { prefs[k] = v; }, ready: () => calls.push("ready"), pick: (k) => calls.push("pick:" + k),
      translateText: (t) => calls.push("tr:" + t), hasModel: (q) => q === "base", downloadModel: (q) => calls.push("dl:" + q), play: () => calls.push("play"),
      share: (t) => calls.push("share:" + t), screenOn: () => false, screenStart: () => calls.push("screen:start"), screenStop: () => calls.push("screen:stop"), copy: (t) => calls.push("copy:" + t), version: () => "1.0.7", versionCode: () => 7, checkUpdate: () => {}, installUpdate: () => {} };
  });
  await p.goto(W); await p.waitForTimeout(200);
  ok(await p.evaluate(() => calls.includes("ready")), "page tells Kotlin it is ready (runs shared item)");
  ok((await p.textContent("#main")).includes("Share it with Übersetzen"), "home explains sharing");
  await p.click("#scr"); ok(await p.evaluate(() => calls.includes("screen:start")), "start floating button");
  await p.evaluate(() => App.onScreen(true)); ok((await p.textContent("#scr")).includes("Stop") && (await p.textContent(".scr")).includes("tap the 🇩🇪 button"), "floating button state shown");
  await p.click("#scr"); ok(await p.evaluate(() => calls.includes("screen:stop")), "stop floating button"); await p.evaluate(() => App.onScreen(false));
  await p.click('[data-pick="image"]'); ok(await p.evaluate(() => calls.includes("pick:image")), "pick screenshot");

  // 🎧 shared voice message
  await p.evaluate(() => { App.onSource(JSON.stringify({ kind: "audio", name: "PTT-20261228-WA0003.opus", thumb: "" })); App.onStep(JSON.stringify({ step: "listen", p: 0.4, x: "" })); });
  ok((await p.textContent("#main")).includes("Listening") && (await p.textContent(".prog")).includes("40%"), "voice: progress shown");
  await p.click("#play"); ok(await p.evaluate(() => calls.includes("play")), "voice: play button");
  await p.evaluate(() => App.onResult(JSON.stringify({ kind: "audio", de: "Hallo, kannst du morgen um 10 Uhr kommen?", en: "Hello, can you come tomorrow at 10?" })));
  ok((await p.textContent("#main")).includes("Hello, can you come tomorrow at 10?") && !(await p.$(".prog")), "voice: English result");
  await p.click('[data-copy="en"]'); ok(await p.evaluate(() => calls.some((c) => c.startsWith("copy:Hello"))), "copy translation");

  // 🇸🇦 switch to Arabic → re-translate
  await p.click('#tgt [data-t="ar"]'); ok(await p.evaluate(() => calls.includes("tr:Hallo, kannst du morgen um 10 Uhr kommen?")), "switch language re-translates");
  await p.evaluate(() => App.onResult(JSON.stringify({ kind: "audio", de: "Hallo, kannst du morgen um 10 Uhr kommen?", ar: "مرحبا، هل يمكنك المجيء غدا الساعة 10؟" })));
  ok(await p.$(".big.ar"), "Arabic shown right-to-left");

  // 📸 error case
  await p.evaluate(() => App.onError(JSON.stringify({ msg: "Kein Text im Bild gefunden" }))); ok((await p.textContent(".err")).includes("Kein Text"), "errors shown");
  await p.click("[data-home]"); ok((await p.$$(".hist .h")).length === 2, "recent history kept");
  await p.click(".hist .h >> nth=1"); ok((await p.textContent("#main")).includes("Hello, can you come"), "open from history");
  await p.click("[data-home]");

  // ✍️ typed text
  await p.click('[data-pick="text"]'); await p.fill("#de", "Bitte rufen Sie mich zurück."); await p.click("#go");
  ok(await p.evaluate(() => calls.includes("tr:Bitte rufen Sie mich zurück.")), "typed text translated");

  // ⚙️ settings
  await p.click("#setBtn"); const st = await p.textContent("#sheetIn");
  ok(st.includes("Designed by Muhammad Toffaha") && st.includes("1.0.7") && st.includes("✅ downloaded"), "settings: credit, version, model state");
  await p.click('[data-q="small"]'); await p.click("#dl"); ok(await p.evaluate(() => calls.includes("dl:small")), "download accurate model");
  ok(!errs.length, "no JS errors " + errs.join(" | "));
  await p.screenshot({ path: "/tmp/uebersetzen.png" });
  await b.close();
  console.log(fails ? `❌ ${fails} failed` : "✅ robot finished everything"); process.exit(fails ? 1 : 0);
})();
