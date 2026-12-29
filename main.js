// TuneCloud для компьютера (22.12, владелец: «кнопка Установить — как у других программ»). Окно с ТЕМ ЖЕ плеером, что значок на экране
// (/app, компьютерная версия — music-desk.jsx): сама программа почти не меняется, плеер обновляется с сервера сам.
// Безопасность: страница — без доступа к компьютеру (contextIsolation, sandbox, без node); в окне открывается ТОЛЬКО наш сервер,
// остальное (Telegram, оплата, ссылки) — в браузере / приложении Telegram.
// 23.12 (владелец: «продумай защиты, сделай как правильно»): разрешения — только самому плееру (не рекламе в рамке), реклама сама
// ничего не открывает (openFromPage), <webview> — никогда, «предохранители» Electron (package.json electronFuses: программу нельзя запустить как node / подложить ей код /
// подменить её файлы), проверка новой версии раз в сутки (старый Chromium внутри — дыры; ставит человек сам, со страницы выпусков).
const { app, BrowserWindow, Menu, shell, nativeTheme, session, dialog, net, protocol } = require("electron");
const fs = require("node:fs");
const path = require("node:path");
const { pathToFileURL } = require("node:url");

const ORIGIN = "https://tune-cloud.uk";
const OLD_ORIGIN = "https://tune-cloud-1.fly.dev"; // до 0.9.0; отключён 29.12.2026 — только забрать вход (moveFromOld)
const START = `${ORIGIN}/app`;
const OFFLINE = path.join(__dirname, "offline.html");
const OFFLINE_URL = pathToFileURL(OFFLINE).href;
// по нему плеер узнаёт программу (не показывает «Установить», home-mode.js isDesktopApp)
app.userAgentFallback = `${app.userAgentFallback.replace(/ (TuneCloud|Electron)\/\S+/g, "")} TuneCloudDesktop/${app.getVersion()}`;
nativeTheme.themeSource = "dark";

const ours = (url) => {
  try {
    return new URL(url).origin === ORIGIN;
  } catch {
    return false;
  }
};
const openOutside = (url) => {
  if (/^(https?|tg|mailto):/i.test(url)) shell.openExternal(url).catch(() => {});
};
// 23.12 (проверка безопасности): рамки рекламы — внутри окна плеера, их window.open приходит в тот же обработчик. В Electron нет
// блокировщика всплывающих окон: вредная реклама могла бы САМА открывать в браузере сайты и окна Telegram (tg://proxy…), даже при
// свёрнутом окне. Своё (плеер) узнаём по адресу-источнику (у плеера Referrer-Policy strict-origin-when-cross-origin, bot.js) — как было;
// чужое — только http(s), только когда окно перед человеком, и не чаще раза в 5 с.
let adOpenAt = 0;
const AD_OPEN_GAP_MS = 5000;
function openFromPage(url, referrer) {
  if (ours(referrer)) {
    if (ours(url)) win?.loadURL(url);
    else openOutside(url);
    return;
  }
  if (!/^https?:/i.test(url) || !win || !win.isVisible() || !win.isFocused()) return;
  if (Date.now() - adOpenAt < AD_OPEN_GAP_MS) return;
  adOpenAt = Date.now();
  openOutside(url);
}

// размер и место окна — как закрыли
const stateFile = () => path.join(app.getPath("userData"), "window.json");
function loadBounds() {
  try {
    const b = JSON.parse(fs.readFileSync(stateFile(), "utf8"));
    if (b.width >= 1024 && b.height >= 640) return b;
  } catch {
    /* первый запуск */
  }
  return { width: 1280, height: 820 };
}
function saveBounds(win) {
  try {
    if (!win.isDestroyed() && !win.isMinimized() && !win.isFullScreen()) fs.writeFileSync(stateFile(), JSON.stringify(win.getNormalBounds()));
  } catch {
    /* не страшно */
  }
}

let win = null;
let quitting = false;

// ПЕРЕЕЗД НА СВОЙ АДРЕС (29.12, 0.9.0): вход и настройки браузер хранит отдельно для каждого адреса — без переноса человек вошёл бы
// заново. Один раз, до первого окна: пустая страница «старого» адреса (отдаём сами, в интернет не ходим — работает и когда старый
// адрес отключён, и без сети) → память → пустая страница нового → память туда. Человек уже вошёл на новом — не трогаем. Скачанные песни
// зашифрованы ключом, который не вынуть, — докачаются сами (поэтому tc.offMeta, учёт файлов, не переносим); старые потом стираем.
const movedFile = () => path.join(app.getPath("userData"), "moved.json");
let moving = false;
async function moveFromOld() {
  if (fs.existsSync(movedFile())) return null;
  const done = () => fs.writeFileSync(movedFile(), JSON.stringify({ to: ORIGIN }));
  if (!fs.existsSync(path.join(app.getPath("userData"), "Local Storage"))) return done(), null; // первая установка
  moving = true;
  const blank = '<!doctype html><meta charset="utf-8"><title>TuneCloud</title>';
  const tmp = new BrowserWindow({ show: false, webPreferences: { contextIsolation: true, sandbox: true, nodeIntegration: false } });
  let timer;
  protocol.handle("https", () => new Response(blank, { headers: { "content-type": "text/html" } }));
  const work = async () => {
    const js = (code) => tmp.webContents.executeJavaScript(code);
    await tmp.loadURL(`${OLD_ORIGIN}/tc-move`);
    const data = await js('JSON.stringify(Object.entries(localStorage).filter(([k]) => k !== "tc.offMeta"))');
    await tmp.loadURL(`${ORIGIN}/tc-move`);
    const ok = await js(`(() => {
      const d = ${data};
      if (!localStorage.getItem("tc.homeToken")) for (const [k, v] of d) localStorage.setItem(k, v);
      return d.every(([k]) => localStorage.getItem(k) !== null) || !!localStorage.getItem("tc.homeToken");
    })()`);
    if (!ok) return;
    session.defaultSession.flushStorageData();
    done();
    await session.defaultSession.clearStorageData({ origin: OLD_ORIGIN });
  };
  try {
    await Promise.race([work(), new Promise((_, no) => (timer = setTimeout(() => no(new Error("долго")), 10_000)))]);
  } catch {
    /* не вышло — войдёт заново; следующий запуск попробует ещё раз */
  } finally {
    clearTimeout(timer);
    protocol.unhandle("https");
    moving = false;
  }
  return tmp; // закрыть ПОСЛЕ открытия главного окна: без окон Windows завершила бы программу
}

function createWindow() {
  if (moving) return;
  const b = loadBounds();
  win = new BrowserWindow({
    ...b,
    minWidth: 1024, // меньше — плеер переходит в вид телефона
    minHeight: 640,
    title: "TuneCloud",
    backgroundColor: "#000000",
    show: false,
    autoHideMenuBar: true,
    webPreferences: {
      contextIsolation: true,
      sandbox: true,
      nodeIntegration: false,
      backgroundThrottling: false, // свернул окно — следующая песня включается вовремя
      spellcheck: false,
    },
  });
  win.once("ready-to-show", () => win.show());
  win.on("page-title-updated", (e) => e.preventDefault());
  win.webContents.setVisualZoomLevelLimits(1, 1).catch(() => {}); // окно закрыли раньше, чем страница успела — не ошибка

  // чужие адреса — наружу; свои окна-вкладки (window.open на наш сервер) — тоже в этом окне не плодим; реклама — с ограничениями
  win.webContents.setWindowOpenHandler(({ url, referrer }) => {
    openFromPage(url, referrer?.url || "");
    return { action: "deny" };
  });
  win.webContents.on("will-navigate", (e, url) => {
    if (ours(url) || url.split("?")[0] === OFFLINE_URL) return;
    e.preventDefault();
    openOutside(url);
  });
  // нет интернета и плеер ещё ни разу не открывался — своя страница «Нет интернета» с повтором
  win.webContents.on("did-fail-load", (_e, code, _desc, url, isMain) => {
    if (isMain && code !== -3 && ours(url)) win.loadFile(OFFLINE, { query: { to: url } });
  });

  // Mac: закрыл окно — музыка играет дальше, как в Spotify; совсем выйти — ⌘Q
  win.on("close", (e) => {
    saveBounds(win);
    if (process.platform === "darwin" && !quitting) {
      e.preventDefault();
      win.hide();
    }
  });
  win.on("closed", () => (win = null));
  win.loadURL(START);
}

// НОВАЯ ВЕРСИЯ ПРОГРАММЫ. Плеер обновляется с сервера сам, а оболочка (Chromium внутри) — только новой установкой. Раз в сутки — спросить
// GitHub, вышла ли новее; вышла — одно окно «Скачать / Позже» (за запуск — один раз). Скачивает и ставит человек сам со страницы выпусков:
// программа без подписи — молча подменять себя ей нельзя.
const RELEASES = "https://github.com/project-maev/tunecloud-desktop/releases/latest";
const LATEST_API = "https://api.github.com/repos/project-maev/tunecloud-desktop/releases/latest";
const newer = (a, b) => {
  const x = String(a).replace(/^v/, "").split(".").map(Number);
  const y = String(b).replace(/^v/, "").split(".").map(Number);
  for (let i = 0; i < 3; i++) if ((x[i] || 0) !== (y[i] || 0)) return (x[i] || 0) > (y[i] || 0);
  return false;
};
let updateAsked = false;
async function checkUpdate() {
  if (updateAsked) return;
  try {
    const r = await net.fetch(LATEST_API, { headers: { accept: "application/vnd.github+json" } });
    if (!r.ok) return;
    const tag = (await r.json())?.tag_name;
    if (!tag || !/^v?\d+\.\d+\.\d+$/.test(tag) || !newer(tag, app.getVersion())) return;
    updateAsked = true;
    const { response } = await dialog.showMessageBox(win || undefined, {
      type: "info",
      buttons: ["Скачать", "Позже"],
      defaultId: 0,
      cancelId: 1,
      message: "Вышла новая версия TuneCloud",
      detail: `Сейчас у вас ${app.getVersion()}, новая — ${tag.replace(/^v/, "")}. Скачайте и установите её поверх — музыка и вход сохранятся.`,
    });
    if (response === 0) shell.openExternal(RELEASES).catch(() => {});
  } catch {
    /* нет сети — спросим завтра */
  }
}

function menu() {
  const mac = process.platform === "darwin";
  const tpl = [
    ...(mac ? [{ role: "appMenu", label: "TuneCloud" }] : []),
    { role: "editMenu" }, // ⌘C/⌘V в поиске
    {
      label: "Вид",
      submenu: [{ role: "reload", label: "Обновить" }, { type: "separator" }, { role: "togglefullscreen", label: "Во весь экран" }],
    },
    { role: "windowMenu" },
  ];
  Menu.setApplicationMenu(Menu.buildFromTemplate(tpl));
}

if (!app.requestSingleInstanceLock()) app.quit();
else {
  app.on("second-instance", () => {
    if (!win) return createWindow();
    if (win.isMinimized()) win.restore();
    win.show();
    win.focus();
  });
  // <webview> (встроенный браузер внутри страницы) — никогда
  app.on("web-contents-created", (_e, wc) => {
    wc.on("will-attach-webview", (e) => e.preventDefault());
  });
  app.whenReady().then(async () => {
    // странице — только то, что нужно плееру: не гасить экран с текстом, копировать ссылку, весь экран. Спрашивает именно плеер (наш
    // адрес), а не реклама в рамке на той же странице: у рамки свой адрес (requestingUrl / requestingOrigin)
    const allow = new Set(["clipboard-sanitized-write", "fullscreen", "screen-wake-lock"]);
    session.defaultSession.setPermissionRequestHandler((wc, perm, cb, details) => cb(allow.has(perm) && ours(details?.requestingUrl || wc.getURL())));
    session.defaultSession.setPermissionCheckHandler((wc, perm, origin) => allow.has(perm) && !!wc && ours(origin || wc.getURL()));
    session.defaultSession.on("will-download", (e) => e.preventDefault()); // файлов не даём (invariants «ЗАГРУЗКИ»)
    menu();
    const tmp = await moveFromOld();
    if (!win) createWindow();
    tmp?.destroy();
    checkUpdate();
    setInterval(checkUpdate, 24 * 3600_000).unref?.();
  });
  app.on("activate", () => (win ? win.show() : createWindow()));
  app.on("before-quit", () => (quitting = true));
  app.on("window-all-closed", () => {
    if (process.platform !== "darwin") app.quit();
  });
}
