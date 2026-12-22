// TuneCloud для компьютера (22.12, владелец: «кнопка Установить — как у других программ»). Окно с ТЕМ ЖЕ плеером, что значок на экране
// (/app, компьютерная версия — music-desk.jsx): сама программа почти не меняется, плеер обновляется с сервера сам.
// Безопасность: страница — без доступа к компьютеру (contextIsolation, sandbox, без node); в окне открывается ТОЛЬКО наш сервер,
// остальное (Telegram, оплата, ссылки) — в браузере / приложении Telegram.
const { app, BrowserWindow, Menu, shell, nativeTheme, session } = require("electron");
const fs = require("node:fs");
const path = require("node:path");
const { pathToFileURL } = require("node:url");

const ORIGIN = "https://tune-cloud-1.fly.dev";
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

function createWindow() {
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
  win.webContents.setVisualZoomLevelLimits(1, 1);

  // чужие адреса — наружу; свои окна-вкладки (window.open на наш сервер) — тоже в этом окне не плодим
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (ours(url)) win.loadURL(url);
    else openOutside(url);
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
  app.whenReady().then(() => {
    // странице — только то, что нужно плееру: не гасить экран с текстом, копировать ссылку, весь экран
    const allow = new Set(["clipboard-sanitized-write", "fullscreen", "screen-wake-lock"]);
    session.defaultSession.setPermissionRequestHandler((wc, perm, cb) => cb(allow.has(perm) && ours(wc.getURL())));
    session.defaultSession.setPermissionCheckHandler((wc, perm) => allow.has(perm) && !!wc && ours(wc.getURL()));
    session.defaultSession.on("will-download", (e) => e.preventDefault()); // файлов не даём (invariants «ЗАГРУЗКИ»)
    menu();
    createWindow();
  });
  app.on("activate", () => (win ? win.show() : createWindow()));
  app.on("before-quit", () => (quitting = true));
  app.on("window-all-closed", () => {
    if (process.platform !== "darwin") app.quit();
  });
}
